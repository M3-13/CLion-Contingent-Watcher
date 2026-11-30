package io.github.m313.contingentwatcher.btw

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.m313.contingentwatcher.l10n.L10n
import io.github.m313.contingentwatcher.services.ContingentLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The single side question and its answer, as rendered by web/btw.js. */
class BtwCard(val id: String, val question: String) {
    @Volatile var answer: String = ""
    /** thinking | streaming | done | cancelled | error */
    @Volatile var status: String = "thinking"
    /** e.g. "session (6 turns) · diff (4 files) · 3 files · editor". */
    @Volatile var context: String? = null
    @Volatile var model: String? = null
    @Volatile var error: String? = null

    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("question", question)
        addProperty("answer", answer)
        addProperty("status", status)
        context?.let { addProperty("context", it) }
        model?.let { addProperty("model", it) }
        error?.let { addProperty("error", it) }
    }
}

/** Header of the btw window: the working session's title and the model that answers. */
data class BtwHeader(val title: String? = null, val model: String? = null, val modelNote: String? = null) {
    fun toJson(): JsonObject = JsonObject().apply {
        title?.let { addProperty("title", it) }
        model?.let { addProperty("model", it) }
        modelNote?.let { addProperty("modelNote", it) }
    }
}

/** Cancellation of one running answer. */
class BtwCancel {
    private val flag = AtomicBoolean(false)
    private val aborts = CopyOnWriteArrayList<() -> Unit>()
    val isCancelled: Boolean get() = flag.get()

    fun cancel() {
        if (flag.compareAndSet(false, true)) aborts.forEach { runCatching { it() } }
    }

    fun onCancel(abort: () -> Unit) {
        aborts.add(abort)
        if (flag.get()) runCatching { abort() }
    }
}

/** The btw window of a project (posts to web/btw.js). */
interface BtwView {
    fun post(msg: JsonObject)
}

/**
 * One quick side question about the current Copilot session (mirrors
 * src/btw/btwWindow.ts of the VS Code extension): answers right away,
 * independent of a busy agent, and never creates or switches chat sessions.
 * A new question replaces the answer; closing the window forgets it.
 */
@Service(Service.Level.PROJECT)
class BtwSession(private val project: Project) : Disposable {
    @Volatile private var view: BtwView? = null
    @Volatile var header = BtwHeader()
        private set
    @Volatile var card: BtwCard? = null
        private set
    @Volatile private var running: BtwCancel? = null
    /** Model picked in the window; used until the window is closed. */
    @Volatile private var overrideModelId: String? = null
    @Volatile private var sessionModelId: String? = null
    private var seq = 0

    private val log get() = ContingentLog.instance

    fun attach(v: BtwView) {
        view = v
    }

    fun detach(v: BtwView) {
        if (view === v) view = null
    }

    private fun post(msg: JsonObject) {
        if (!project.isDisposed) view?.post(msg)
    }

    private fun postHeader() = post(JsonObject().apply {
        addProperty("type", "header")
        add("header", header.toJson())
    })

    private fun postCard(c: BtwCard) {
        if (card === c) post(JsonObject().apply {
            addProperty("type", "card")
            add("card", c.toJson())
        })
    }

    /** Re-reads the working session's title and the model (off the EDT). */
    fun refreshHeader() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val head = BtwRunner.readSessionHeader()
                sessionModelId = head.modelId
                val found = BtwRunner.findModel(head.modelId, overrideModelId)
                header = BtwHeader(head.title, found?.model?.let { it.name ?: it.id }, found?.let { BtwRunner.sourceLabel(it.source) })
                postHeader()
            } catch (e: Throwable) {
                log.info("btw: header unavailable (${e.message})")
            }
        }
    }

    /** Lets the user pick the model for this window (and remembers it as the fallback). */
    fun chooseModel() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val m = BtwRunner.chooseModel(project, null, overrideModelId) ?: return@executeOnPooledThread
                overrideModelId = m.id
                header = header.copy(model = m.name ?: m.id, modelNote = BtwRunner.sourceLabel("chosen"))
                postHeader()
            } catch (e: Throwable) {
                val message = e.message ?: e.javaClass.simpleName
                ApplicationManager.getApplication().invokeLater {
                    com.intellij.openapi.ui.Messages.showErrorDialog(project, message, L10n.t("btw"))
                }
            }
        }
    }

    fun stop() {
        running?.cancel()
    }

    /** The window was closed: stop and forget the question, the answer and the picked model. */
    fun reset() {
        running?.cancel()
        running = null
        card = null
        overrideModelId = null
    }

    /** Answers one question; replaces the previous card. `editor` and `editorFile` are taken on the EDT. */
    @Synchronized
    fun ask(question: String, editor: EditorSnapshot?, editorFile: VirtualFile?) {
        running?.cancel()
        val cancel = BtwCancel()
        running = cancel
        val c = BtwCard("${java.lang.Long.toString(System.currentTimeMillis(), 36)}-${++seq}", question.trim().take(MAX_QUESTION))
        card = c
        postCard(c)

        val pending = StringBuilder()
        val scheduled = AtomicBoolean(false)
        fun flush() {
            scheduled.set(false)
            val text: String
            val at: Int
            synchronized(pending) {
                if (pending.isEmpty()) return
                text = pending.toString()
                at = c.answer.length - text.length
                pending.setLength(0)
            }
            if (card === c) post(JsonObject().apply {
                addProperty("type", "delta")
                addProperty("id", c.id)
                addProperty("text", text)
                addProperty("at", at)
            })
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val gathered = BtwRunner.gatherContext(project, editor, editorFile)
                gathered.modelId?.let { sessionModelId = it }
                if (cancel.isCancelled) {
                    c.status = "cancelled"
                    return@executeOnPooledThread
                }
                val resolved = BtwRunner.resolveModel(project, sessionModelId, overrideModelId)
                val pick = when (resolved) {
                    is BtwRunner.Resolved.Ok -> resolved.pick
                    is BtwRunner.Resolved.Error -> {
                        c.status = "error"
                        c.error = resolved.message
                        return@executeOnPooledThread
                    }
                    BtwRunner.Resolved.NotChosen -> {
                        c.status = "error"
                        c.error = L10n.t("No model chosen, so btw did not answer. Choose a model and try again.")
                        return@executeOnPooledThread
                    }
                }
                if (cancel.isCancelled) {
                    c.status = "cancelled"
                    return@executeOnPooledThread
                }
                val prompt = BtwPrompt.build(c.question, gathered.ctx)
                val modelName = pick.model.name ?: pick.model.id
                c.context = BtwPrompt.describeSummary(prompt.summary, BtwRunner.summaryLabels())
                c.model = modelName
                c.status = "streaming"
                header = BtwHeader(gathered.ctx.session?.title ?: header.title, modelName, BtwRunner.sourceLabel(pick.source))
                postHeader()
                postCard(c)
                log.info("btw: asking $modelName (${pick.source}) · context: ${c.context}")
                BtwRunner.stream(pick.model, prompt, { fragment ->
                    if (fragment.isNotEmpty()) {
                        synchronized(pending) {
                            c.answer += fragment
                            pending.append(fragment)
                        }
                        if (scheduled.compareAndSet(false, true)) {
                            AppExecutorUtil.getAppScheduledExecutorService().schedule(Runnable { flush() }, DELTA_FLUSH_MS, TimeUnit.MILLISECONDS)
                        }
                    }
                }, cancel)
                c.status = if (cancel.isCancelled) "cancelled" else "done"
            } catch (e: Throwable) {
                if (cancel.isCancelled) {
                    c.status = "cancelled"
                } else {
                    c.status = "error"
                    c.error = e.message ?: e.javaClass.simpleName
                    log.warn("btw: ${c.error}")
                }
            } finally {
                flush()
                if (running === cancel) running = null
                postCard(c)
            }
        }
    }

    override fun dispose() {
        running?.cancel()
        view = null
    }

    companion object {
        private const val MAX_QUESTION = 4000
        private const val DELTA_FLUSH_MS = 40L

        fun getInstance(project: Project): BtwSession = project.getService(BtwSession::class.java)
    }
}
