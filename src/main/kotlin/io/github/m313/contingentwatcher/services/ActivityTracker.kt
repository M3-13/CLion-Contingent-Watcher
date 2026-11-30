package io.github.m313.contingentwatcher.services

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.IdeFrame
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.m313.contingentwatcher.core.ActivityBook
import io.github.m313.contingentwatcher.core.ActivityKey
import io.github.m313.contingentwatcher.core.ActivityState
import io.github.m313.contingentwatcher.core.CommitInfo
import io.github.m313.contingentwatcher.core.ManualTask
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Repository and branch of a file; `commit` is the HEAD commit hash. */
data class BranchInfo(val repoName: String, val branch: String, val rootPath: String, val commit: String?)

/** Implemented by the optional Git integration (Git4Idea). */
interface BranchProvider {
    fun branchInfo(project: Project, file: VirtualFile?): BranchInfo?

    /** All repositories of the project with their current branch and HEAD commit. */
    fun repositories(project: Project): List<BranchInfo> = emptyList()

    /** Details of a commit (runs git; call off the EDT). */
    fun commit(project: Project, rootPath: String, hash: String): CommitInfo? = null

    /** The repository's user.email (falls back to the global git config; runs git, call off the EDT). */
    fun userEmail(project: Project, rootPath: String): String? = null

    companion object {
        val EP: ExtensionPointName<BranchProvider> = ExtensionPointName.create("io.github.m313.contingentwatcher.branchProvider")
    }
}

/**
 * Records active editor time and allowance usage. Per repo+branch an open
 * unit collects the time until the user's next own commit closes it; a
 * manually started task takes all time while it runs. "Active" means the IDE
 * is focused and there was editor activity in the last 5 minutes.
 * Everything stays local.
 */
@Service(Service.Level.APP)
class ActivityTracker : Disposable {
    @Volatile
    private var lastSignal = System.currentTimeMillis()
    private var timer: ScheduledFuture<*>? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val store get() = ContingentStore.instance

    /** In-memory copy of the stored activity state; changed only under the lock. */
    @Volatile
    private var state: ActivityState = store.activity
    private val lock = Any()

    init {
        val signal = { lastSignal = System.currentTimeMillis() }
        val multicaster = EditorFactory.getInstance().eventMulticaster
        multicaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (FileDocumentManager.getInstance().getFile(event.document)?.isInLocalFileSystem == true) signal()
            }
        }, this)
        multicaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) = signal()
        }, this)
        multicaster.addSelectionListener(object : SelectionListener {
            override fun selectionChanged(e: SelectionEvent) = signal()
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) = signal()
            },
        )
        // HEAD checks run even while tracking is off, so the known HEADs stay current
        // and turning tracking on later never counts old commits.
        timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        ApplicationManager.getApplication().executeOnPooledThread { runCatching { checkHeads() } }
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    /** Kept for the settings listener; the timer always runs and checks the setting itself. */
    @Suppress("UNUSED_PARAMETER")
    fun setEnabled(enabled: Boolean) {
        fire()
    }

    private val enabled get() = ContingentSettings.instance.state.activityEnabled

    /** The project the user works in: the last focused frame's project. */
    fun currentProject(): Project? =
        IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project?.takeIf { !it.isDisposed }
            ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }

    private fun branchInfo(project: Project): BranchInfo? {
        val file = ApplicationManager.getApplication().runReadAction<VirtualFile?> {
            if (project.isDisposed) null else FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        }
        for (p in BranchProvider.EP.extensionList) {
            try {
                p.branchInfo(project, file)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return headFileBranch(project)
    }

    /** Fallback without the Git plugin: reads .git/HEAD of the project folder. */
    private fun headFileBranch(project: Project): BranchInfo? {
        val base = project.basePath ?: return null
        val head = File(base, ".git/HEAD").takeIf { it.isFile } ?: return null
        val text = runCatching { head.readText().trim() }.getOrNull() ?: return null
        val branch = if (text.startsWith("ref:")) text.removePrefix("ref:").trim().removePrefix("refs/heads/") else "HEAD"
        return BranchInfo(File(base).name, branch, base, if (text.startsWith("ref:")) null else text)
    }

    /** Last key computed off the EDT (Git lookups must not run on the UI thread). */
    @Volatile
    private var cachedKey: ActivityKey? = null

    /** The branch/repo currently worked on. Call off the EDT. */
    fun currentKey(): ActivityKey? {
        val project = currentProject() ?: return null
        val info = branchInfo(project)
        val key = if (info != null) ActivityKey(info.repoName, info.branch) else ActivityKey(project.name)
        if (key != cachedKey) {
            cachedKey = key
            fire()
        }
        return key
    }

    // ------------------------------------------------------------------ commits

    /** Closes open units when HEAD moved because of the user's own commit(s), for every repository. */
    @Synchronized
    private fun checkHeads() {
        val projects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        for (project in projects) {
            for (p in BranchProvider.EP.extensionList) {
                val repos = try {
                    p.repositories(project)
                } catch (_: Throwable) {
                    emptyList()
                }
                for (repo in repos) {
                    try {
                        checkHead(project, p, repo)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun checkHead(project: Project, provider: BranchProvider, repo: BranchInfo) {
        val head = repo.commit ?: return
        val root = repo.rootPath
        val prev = state.heads[root]
        if (head == prev) return
        val now = System.currentTimeMillis()
        // git runs outside the lock; the result is applied to the then-current state.
        val commits = if (enabled && prev != null) {
            ActivityBook.newOwnCommits(prev, head, { h -> provider.commit(project, root, h) }, provider.userEmail(project, root), now)
        } else {
            emptyList()
        }
        val key = ActivityKey(repo.repoName, repo.branch)
        update { s ->
            var next = s
            for (c in commits) next = ActivityBook.closeWithCommit(next, key, c, now)
            ActivityBook.setHead(next, root, head)
        }
    }

    // ------------------------------------------------------------------ time and usage

    private fun tick() {
        try {
            checkHeads()
        } catch (_: Throwable) {
        }
        val now = System.currentTimeMillis()
        if (!enabled || !ActivityBook.countsAsActive(now, lastSignal, ApplicationManager.getApplication().isActive)) return
        val key = currentKey()
        update { ActivityBook.addActiveTime(it, key, now, TICK_MS) }
    }

    /** Attributes newly used allowance to the manual task or the open unit. Call off the EDT. */
    fun recordUsage(delta: Double) {
        val now = System.currentTimeMillis()
        // Only attribute if the user was actually working recently.
        if (!enabled || delta <= 0 || !ActivityBook.attributesUsage(now, lastSignal)) return
        val key = currentKey()
        update { ActivityBook.addUsage(it, key, now, delta) }
    }

    val manualTask: ManualTask? get() = state.manual

    /** Starts a manual task; a running one is finished first. Call off the EDT. */
    fun startTask(name: String) {
        val key = currentKey()
        update { ActivityBook.startManual(it, name, key, System.currentTimeMillis()) }
    }

    /** Finishes the running manual task. Returns it, or null if none was running. */
    fun finishTask(): ManualTask? {
        var finished: ManualTask? = null
        update {
            finished = it.manual
            ActivityBook.finishManual(it, System.currentTimeMillis())
        }
        return finished
    }

    fun clear() {
        // Keep the known HEADs, so the next commit is still detected.
        update { ActivityState(heads = it.heads) }
    }

    /** Changes the state under the lock, stores it and notifies listeners (only if it changed). */
    private fun update(change: (ActivityState) -> ActivityState) {
        val changed = synchronized(lock) {
            val next = change(state)
            if (next == state) {
                false
            } else {
                state = next
                store.activity = next
                true
            }
        }
        if (changed) fire()
    }

    private fun fire() = listeners.forEach { runCatching { it() } }

    /** The state and the current key. Safe on the EDT: uses the cached key and refreshes it in the background. */
    fun snapshot(): Pair<ActivityState, ActivityKey?> {
        val key = cachedKey
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                currentKey()
            } catch (_: Throwable) {
            }
        }
        return state to key
    }

    override fun dispose() {
        timer?.cancel(false)
    }

    companion object {
        private const val TICK_MS = 30_000L

        val instance: ActivityTracker
            get() = ApplicationManager.getApplication().getService(ActivityTracker::class.java)
    }
}
