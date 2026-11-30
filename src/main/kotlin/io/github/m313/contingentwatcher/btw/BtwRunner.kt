package io.github.m313.contingentwatcher.btw

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.lang.LanguageUtil
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.IdeDocumentHistory
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import io.github.m313.contingentwatcher.l10n.L10n
import io.github.m313.contingentwatcher.services.ContingentLog
import io.github.m313.contingentwatcher.services.ContingentSettings
import io.github.m313.contingentwatcher.services.ContingentStore
import io.github.m313.contingentwatcher.services.CopilotTokens
import java.io.File
import java.net.URI

/**
 * Gathers the context for a btw side question, all read-only and local
 * (mirrors src/btw/context.ts and model.ts of the VS Code extension):
 * - the working Copilot chat session (newest local session file with real
 *   turns): recent turns incl. agent actions, title, model, edited files;
 * - uncommitted git changes (IDE Git integration, see [BtwGitSource]);
 * - contents of the files touched most recently (by the agent, else in the IDE);
 * - the selected editor (selection or lines around the caret) and its problems.
 * Never throws; missing parts are left out. Logs contain no content.
 */
object BtwRunner {
    private const val CURSOR_RADIUS = 30
    private const val MAX_EDITOR_CHARS = 8000
    private const val MAX_LINE_CHARS = 400
    private const val MAX_DIAGNOSTICS = 20
    private const val MAX_SESSION_BYTES = 64L * 1024 * 1024
    private const val MAX_SESSION_AGE_MS = 24L * 60 * 60 * 1000
    private const val SESSION_CANDIDATES = 8
    private const val TOUCHED_FILES = 3
    private const val FILE_LINES = 150
    private const val MAX_FILE_CHARS = 7000
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024

    /** Side-question turns are not part of the main conversation. */
    private val SKIP = ChatSessionParse.Options(
        skipAgentIds = listOf("contingentWatcher.btw"),
        skipPrefixes = listOf("/btw", "@btw"),
        maxTurns = 8,
        maxChars = 16000,
        maxCharsPerMessage = 5000,
    )
    private val IGNORED_FILES = setOf("apps.json", "hosts.json", "versions.json", "settings.json")

    private val log get() = ContingentLog.instance

    fun summaryLabels() = SummaryLabels(
        sessionOne = L10n.t("session (1 turn)"),
        sessionMany = L10n.t("session ({0} turns)", "{0}"),
        diffOne = L10n.t("diff (1 file)"),
        diffMany = L10n.t("diff ({0} files)", "{0}"),
        fileOne = L10n.t("1 file"),
        fileMany = L10n.t("{0} files", "{0}"),
        editor = L10n.t("editor"),
        none = L10n.t("none"),
    )

    // ------------------------------------------------------------------ editor

    /** Snapshot of the selected editor (selection, else lines around the caret) and its problems. Call on the EDT. */
    fun editorSnapshot(project: Project?, editorOverride: Editor? = null): EditorSnapshot? {
        project ?: return null
        val editor = editorOverride ?: FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        return ApplicationManager.getApplication().runReadAction<EditorSnapshot?> {
            val doc = editor.document
            val file = FileDocumentManager.getInstance().getFile(doc) ?: return@runReadAction null
            val sel = editor.selectionModel
            val caretLine = doc.getLineNumber(editor.caretModel.offset)
            val kind: String
            val startOffset: Int
            val endOffset: Int
            if (sel.hasSelection()) {
                kind = "selection"
                startOffset = sel.selectionStart
                endOffset = sel.selectionEnd
            } else {
                kind = "cursor"
                if (doc.lineCount == 0) return@runReadAction null
                val start = maxOf(0, caretLine - CURSOR_RADIUS)
                val end = minOf(doc.lineCount - 1, caretLine + CURSOR_RADIUS)
                startOffset = doc.getLineStartOffset(start)
                endOffset = doc.getLineEndOffset(end)
            }
            var text = doc.charsSequence.subSequence(startOffset, endOffset).toString()
            if (kind == "cursor" && text.isBlank()) return@runReadAction null
            text = text.split(Regex("\r?\n")).joinToString("\n") { if (it.length > MAX_LINE_CHARS) it.take(MAX_LINE_CHARS) + " …" else it }
            if (text.length > MAX_EDITOR_CHARS) text = text.take(MAX_EDITOR_CHARS) + "\n… [shortened]"

            val diags = ArrayList<Pair<HighlightInfo, Int>>()
            try {
                DaemonCodeAnalyzerEx.processHighlights(doc, project, HighlightSeverity.WARNING, startOffset, endOffset) { info ->
                    if (info.description != null) diags.add(info to doc.getLineNumber(info.startOffset.coerceIn(0, doc.textLength)))
                    true
                }
            } catch (_: Throwable) {
            }
            val diagnostics = diags
                .sortedWith(compareByDescending<Pair<HighlightInfo, Int>> { it.first.severity }.thenBy { it.second })
                .distinctBy { it.second to it.first.description }
                .take(MAX_DIAGNOSTICS)
                .map { (info, line) ->
                    val msg = info.description ?: ""
                    EditorDiagnostic(
                        line = line + 1,
                        severity = if (info.severity >= HighlightSeverity.ERROR) "error" else "warning",
                        message = if (msg.length > 300) msg.take(300) + "…" else msg,
                        source = info.inspectionToolId,
                    )
                }
            val base = project.guessProjectDir()
            val path = base?.let { VfsUtilCore.getRelativePath(file, it) } ?: file.name
            val language = languageId(file.extension) ?: (LanguageUtil.getFileLanguage(file)?.id ?: file.fileType.name).lowercase()
            EditorSnapshot(
                path = path,
                languageId = language,
                kind = kind,
                startLine = doc.getLineNumber(startOffset) + 1,
                endLine = doc.getLineNumber(endOffset) + 1,
                cursorLine = caretLine + 1,
                text = text,
                diagnostics = diagnostics,
            )
        }
    }

    /** The file of the selected editor (git repository hint). Call on the EDT. */
    fun editorFile(project: Project?): VirtualFile? =
        project?.let { FileEditorManager.getInstance(it).selectedTextEditor }?.let { FileDocumentManager.getInstance().getFile(it.document) }

    /** Markdown fence language from the file extension (CLion reports C/C++ as "ObjectiveC"). */
    private fun languageId(ext: String?): String? = when (ext?.lowercase()) {
        "c", "h" -> "c"
        "cpp", "cc", "cxx", "c++", "hpp", "hh", "hxx", "h++", "ipp", "tpp", "inl", "ixx", "cppm" -> "cpp"
        "m" -> "objective-c"
        "mm" -> "objective-cpp"
        "cu", "cuh" -> "cuda"
        "cmake" -> "cmake"
        "py" -> "python"
        "rs" -> "rust"
        "kt", "kts" -> "kotlin"
        "java" -> "java"
        "js", "mjs", "cjs" -> "javascript"
        "ts", "mts", "cts" -> "typescript"
        "go" -> "go"
        "swift" -> "swift"
        "sh", "bash", "zsh" -> "bash"
        "json" -> "json"
        "yml", "yaml" -> "yaml"
        "md" -> "markdown"
        else -> null
    }

    // ------------------------------------------------------------------ chat session

    /** Folders searched for local chat session files (JSON / JSONL). */
    private fun sessionDirs(): List<File> {
        val out = ArrayList<File>()
        try {
            ContingentSettings.instance.state.btwChatSessionDir.trim().takeIf { it.isNotEmpty() }?.let { out.add(File(it)) }
        } catch (_: Throwable) {
        }
        out.add(CopilotTokens.configDir())
        return out.filter { it.isDirectory }
    }

    private fun listSessionFiles(dir: File): List<File> {
        val out = ArrayList<File>()
        val cutoff = System.currentTimeMillis() - MAX_SESSION_AGE_MS
        dir.walkTopDown().maxDepth(5).onEnter { !it.name.startsWith(".") && it.name != "node_modules" }.forEach { f ->
            if (out.size < 2000 && f.isFile && f.name !in IGNORED_FILES && (f.name.endsWith(".json", true) || f.name.endsWith(".jsonl", true)) && f.lastModified() >= cutoff) {
                out.add(f)
            }
        }
        return out.sortedByDescending { it.lastModified() }
    }

    class FoundSession(val file: File, val info: ChatSessionParse.Info)

    /** The working session: the most recently modified session file with turns besides side questions. */
    fun findWorkingSession(): FoundSession? {
        val files = sessionDirs().flatMap { listSessionFiles(it) }.sortedByDescending { it.lastModified() }
        if (files.isEmpty()) {
            log.info("btw: no local chat sessions found")
            return null
        }
        for (f in files.take(SESSION_CANDIDATES)) {
            if (f.length() > MAX_SESSION_BYTES) {
                log.info("btw: chat session ${f.name} is too large (${f.length() / 1048576} MB), skipped")
                continue
            }
            val text = try {
                f.readText()
            } catch (_: Exception) {
                continue
            }
            val info = ChatSessionParse.parseInfo(text, SKIP)
            if (info != null && ChatSessionParse.isWorkingSession(info)) {
                log.info(
                    "btw: working chat session ${f.name}: ${info.snapshot?.turns?.size} of ${info.snapshot?.totalTurns} turns, " +
                        "${info.touchedFiles.size} touched files" + (info.modelId?.let { ", model $it" } ?: ""),
                )
                return FoundSession(f, info)
            }
        }
        log.info("btw: no working chat session found")
        return null
    }

    data class SessionHeader(val title: String? = null, val modelId: String? = null)

    /** Title and model of the working session (for the window header). Call off the EDT. */
    fun readSessionHeader(): SessionHeader = try {
        findWorkingSession()?.let { SessionHeader(it.info.title, it.info.modelId) } ?: SessionHeader()
    } catch (_: Throwable) {
        SessionHeader()
    }

    class Gathered(val ctx: BtwContext, val modelId: String?)

    /** Collects the context. `editor` is taken on the EDT beforehand. Call off the EDT. */
    fun gatherContext(project: Project?, editor: EditorSnapshot?, editorFile: VirtualFile?): Gathered {
        val includeChat = try {
            ContingentSettings.instance.state.btwIncludeChat
        } catch (_: Throwable) {
            true
        }
        var session: SessionContext? = null
        var modelId: String? = null
        var touched: List<String> = emptyList()
        try {
            findWorkingSession()?.let { found ->
                modelId = found.info.modelId
                touched = found.info.touchedFiles
                val snap = found.info.snapshot
                if (includeChat && snap != null) {
                    session = SessionContext(
                        title = found.info.title,
                        modelId = modelId,
                        turns = snap.turns,
                        totalTurns = snap.totalTurns,
                        ageMinutes = maxOf(0.0, (System.currentTimeMillis() - found.file.lastModified()) / 60000.0),
                    )
                }
            }
        } catch (e: Throwable) {
            log.info("btw: chat session unavailable (${e.message})")
        }
        if (!includeChat) {
            log.info("btw: chat content not used (setting \"Include current chat in btw\" is off)")
            touched = emptyList()
        }
        val touchedPaths = touched.mapNotNull { toPath(it) }.toMutableList()
        // The agent's edits are not readable from this Copilot version: use the files changed in the IDE recently.
        if (touchedPaths.isEmpty() && project != null) touchedPaths += recentlyChangedFiles(project)

        var git: GitContext? = null
        if (project != null) {
            try {
                val hint = editorFile ?: touchedPaths.firstOrNull()?.let { LocalFileSystem.getInstance().findFileByPath(it) }
                git = BtwGitSource.gitContext(project, hint, touchedPaths) { log.info(it) }
            } catch (e: Throwable) {
                log.info("btw: git changes unavailable (${e.message})")
            }
        }
        val files = try {
            touchedFileContents(project, touchedPaths, git)
        } catch (_: Throwable) {
            emptyList()
        }
        val ctx = BtwContext(session = session, git = git, files = files, editor = editor)
        log.info(
            "btw: context: ${session?.turns?.size ?: 0} turns, ${git?.changes?.size ?: 0} changed files, " +
                "${files.size} touched files, editor ${editor?.kind ?: "none"}",
        )
        return Gathered(ctx, modelId)
    }

    /** Files edited in the IDE recently, newest first (absolute paths). */
    private fun recentlyChangedFiles(project: Project): List<String> = try {
        ApplicationManager.getApplication().runReadAction<List<String>> {
            IdeDocumentHistory.getInstance(project).changedFiles.asReversed().filter { it.isInLocalFileSystem }.map { it.path }.take(10)
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** An absolute local path for a URI string or path, else null. */
    private fun toPath(ref: String): String? = try {
        when {
            ref.startsWith("file:", ignoreCase = true) -> File(URI(ref)).path
            Regex("^[a-z][\\w+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(ref) -> null
            else -> ref
        }
    } catch (_: Exception) {
        null
    }

    private fun relativePath(project: Project?, path: String): String {
        val base = project?.basePath?.let { File(it).absoluteFile.normalize() } ?: return File(path).name
        val abs = File(path).absoluteFile.normalize()
        return if (abs.path.startsWith(base.path + File.separator)) abs.relativeTo(base).invariantSeparatorsPath else abs.path
    }

    private fun touchedFileContents(project: Project?, touched: List<String>, git: GitContext?): List<FileContent> {
        val out = ArrayList<FileContent>()
        for (p in touched) {
            if (out.size >= TOUCHED_FILES) break
            val f = File(p)
            if (!f.isFile || f.length() > MAX_FILE_BYTES) continue
            val text = try {
                f.readText()
            } catch (_: Exception) {
                continue // deleted or not accessible
            }
            if (text.contains('\u0000')) continue // binary
            val path = relativePath(project, p)
            if (out.any { it.path == path }) continue
            val lines = text.split(Regex("\r?\n"))
            // Around the first changed hunk if the file has a diff, else from the top.
            val hunk = git?.diffs?.firstOrNull { it.path == path }?.diff?.let { BtwPrompt.hunkStart(it) }
            val start = if (hunk != null) maxOf(1, hunk - 20) else 1
            var body = lines.drop(start - 1).take(FILE_LINES).joinToString("\n") { if (it.length > MAX_LINE_CHARS) it.take(MAX_LINE_CHARS) + " …" else it }
            if (body.length > MAX_FILE_CHARS) body = body.take(MAX_FILE_CHARS) + "\n… [shortened]"
            out.add(FileContent(path, languageId(f.extension) ?: f.extension.lowercase(), start, body))
        }
        return out
    }

    // ------------------------------------------------------------------ model

    /** "session": the working session's model; "chosen": picked in the window or chosen once before. */
    data class ModelPick(val model: CopilotModel, val source: String)

    fun sourceLabel(source: String): String =
        if (source == "session") L10n.t("Same model as your session") else L10n.t("Chosen by you")

    private fun noModelsMessage() =
        L10n.t("No Copilot chat models are available. Check that GitHub Copilot is installed and you are signed in.")

    /** Without asking: the override, the session's model or the remembered one. Call off the EDT. */
    fun findModel(sessionModelId: String?, overrideId: String?): ModelPick? {
        val models = try {
            CopilotApi.models()
        } catch (_: Throwable) {
            return null
        }
        overrideId?.let { id -> models.firstOrNull { it.id == id }?.let { return ModelPick(it, "chosen") } }
        ModelMatch.match(models, sessionModelId)?.let { return ModelPick(it, "session") }
        val rem = ContingentStore.instance.btwChosenModel ?: return null
        return (ModelMatch.match(models, rem.first) ?: ModelMatch.match(models, rem.second))?.let { ModelPick(it, "chosen") }
    }

    sealed class Resolved {
        data class Ok(val pick: ModelPick) : Resolved()
        object NotChosen : Resolved()
        data class Error(val message: String) : Resolved()
    }

    /** Like [findModel], but asks once (dialog) if nothing fits. Call off the EDT. */
    fun resolveModel(project: Project?, sessionModelId: String?, overrideId: String?): Resolved {
        val models = try {
            CopilotApi.models()
        } catch (e: Throwable) {
            return Resolved.Error(e.message ?: e.javaClass.simpleName)
        }
        if (models.isEmpty()) return Resolved.Error(noModelsMessage())
        findModel(sessionModelId, overrideId)?.let { return Resolved.Ok(it) }
        log.info(if (sessionModelId != null) "btw: session model $sessionModelId is not available here" else "btw: session model not detected")
        val picked = chooseModel(project, models, overrideId) ?: return Resolved.NotChosen
        return Resolved.Ok(ModelPick(picked, "chosen"))
    }

    private val chooseLock = Any()

    /** Lets the user choose the model for btw and remembers it. Safe to call from any thread (not inside a read action). */
    fun chooseModel(project: Project?, available: List<CopilotModel>? = null, currentId: String? = null): CopilotModel? = synchronized(chooseLock) {
        val models = (available ?: CopilotApi.models()).sortedBy { (it.name ?: it.id).lowercase() }
        if (models.isEmpty()) throw CopilotApi.ApiException(noModelsMessage())
        val current = currentId ?: ContingentStore.instance.btwChosenModel?.first
        val labels = models.map { m ->
            val mult = m.multiplier?.let { if (it == 0.0) " · 0×" else " · ${io.github.m313.contingentwatcher.services.Format.fmt(it)}×" } ?: ""
            (m.name ?: m.id) + mult + if (current == m.id) " (${L10n.t("current")})" else ""
        }
        var index = -1
        // any(): also works while a modal dialog (e.g. the settings) is open.
        ApplicationManager.getApplication().invokeAndWait({
            val dialog = io.github.m313.contingentwatcher.ui.ChooseDialog(
                project,
                L10n.t("Model for btw"),
                L10n.t("Used for side questions; premium models use your allowance."),
                labels,
                maxOf(0, models.indexOfFirst { it.id == current }),
            )
            if (dialog.showAndGet()) index = dialog.selectedIndex
        }, ModalityState.any())
        if (index < 0) return null
        val m = models[index]
        ContingentStore.instance.btwChosenModel = Triple(m.id, m.family, m.name)
        return m
    }

    /** Streams the answer. Throws on errors (with a user-facing message). */
    fun stream(model: CopilotModel, prompt: BtwPromptMessages, onText: (String) -> Unit, cancel: BtwCancel) {
        CopilotApi.stream(
            model,
            listOf(prompt.context, prompt.question),
            onText = onText,
            isCancelled = { cancel.isCancelled },
            register = { abort -> cancel.onCancel(abort) },
        )
    }
}
