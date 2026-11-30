package io.github.m313.contingentwatcher.ui

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.content.ContentFactory
import io.github.m313.contingentwatcher.btw.BtwRunner
import io.github.m313.contingentwatcher.btw.BtwSession
import io.github.m313.contingentwatcher.btw.BtwView
import io.github.m313.contingentwatcher.btw.EditorSnapshot
import io.github.m313.contingentwatcher.l10n.L10n
import io.github.m313.contingentwatcher.services.SettingsListener
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent

/**
 * The btw window: a narrow tool window beside the editor for ONE quick side
 * question about the current Copilot session (web/btw.js). A new question
 * replaces the answer; Esc or ✕ closes the window and returns to the chat.
 * The browser is created once per project and kept while the window is hidden.
 */
class BtwPanel(private val project: Project, private val toolWindow: ToolWindow, parent: Disposable) : Disposable, BtwView {
    private val session = BtwSession.getInstance(project)

    @Volatile
    private var ready = false
    private var pendingFocus: String? = null
    private var hasPendingFocus = false
    private var language = L10n.language
    private var wasVisible = toolWindow.isVisible

    private val web = WebPanel(this, script = "btw.js", style = "btw.css", title = L10n.t("btw"), onMessage = ::onMessage)

    val component: JComponent get() = web.component

    init {
        Disposer.register(parent, this)
        session.attach(this)
        val bus = project.messageBus.connect(this)
        bus.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
            override fun stateChanged(toolWindowManager: ToolWindowManager) {
                val visible = !toolWindow.isDisposed && toolWindow.isVisible
                if (visible == wasVisible) return
                wasVisible = visible
                if (visible) session.refreshHeader() else forget()
            }
        })
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            SettingsListener.TOPIC,
            SettingsListener {
                if (language != L10n.language) {
                    language = L10n.language
                    ready = false
                    web.reload()
                }
            },
        )
        session.refreshHeader()
    }

    override fun post(msg: JsonObject) {
        ApplicationManager.getApplication().invokeLater { if (ready && !project.isDisposed) web.post(msg) }
    }

    /** Focuses the input (optionally prefilled). */
    fun focusInput(prefill: String?) {
        if (ready) {
            web.focus()
            web.post(JsonObject().apply {
                addProperty("type", "focus")
                prefill?.let { addProperty("prefill", it) }
            })
        } else {
            pendingFocus = prefill
            hasPendingFocus = true
        }
    }

    private fun initMessage(withFocus: Boolean) = JsonObject().apply {
        addProperty("type", "init")
        add("strings", WebPanel.gson.toJsonTree(strings()))
        add("header", session.header.toJson())
        session.card?.let { add("card", it.toJson()) }
        if (withFocus) add("focus", JsonObject().apply { pendingFocus?.let { addProperty("prefill", it) } })
    }

    /** The window was hidden: stop and forget the question (as closing the VS Code panel does). */
    private fun forget() {
        session.reset()
        if (ready) web.post(initMessage(false))
    }

    private fun onMessage(msg: JsonElement) {
        val o = if (msg.isJsonObject) msg.asJsonObject else return
        when (o.get("type")?.asString) {
            "ready" -> {
                ready = true
                web.post(initMessage(hasPendingFocus))
                if (hasPendingFocus) web.focus()
                hasPendingFocus = false
                pendingFocus = null
            }
            "ask" -> o.get("question")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }?.let { ask(project, it, null) }
            "stop" -> session.stop()
            "copy" -> o.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
            "close" -> close()
            "chooseModel" -> session.chooseModel()
        }
    }

    /** Hides the window and returns the focus to the Copilot chat if it is open, else to the editor. */
    private fun close() {
        val twm = ToolWindowManager.getInstance(project)
        toolWindow.hide(null)
        val chat = COPILOT_CHAT_IDS.firstNotNullOfOrNull { twm.getToolWindow(it) }?.takeIf { it.isAvailable && it.isVisible }
        if (chat != null) chat.activate(null, true) else twm.activateEditorComponent()
    }

    override fun dispose() {
        session.detach(this)
    }

    companion object {
        val KEY: Key<BtwPanel> = Key.create("contingentWatcher.btw")

        /** Tool window ids of the GitHub Copilot plugin's chat (they changed between versions). */
        private val COPILOT_CHAT_IDS = listOf("GitHub Copilot Chat", "Copilot Chat", "GitHub Copilot")

        /** Asks a side question in the btw window of the project. Call on the EDT. */
        fun ask(project: Project?, question: String, editor: EditorSnapshot?) {
            project ?: return
            val snapshot = editor ?: BtwRunner.editorSnapshot(project)
            BtwSession.getInstance(project).ask(question, snapshot, BtwRunner.editorFile(project))
        }

        /** UI strings for the webview (keys are referenced by web/btw.js). */
        fun strings(): Map<String, String> = mapOf(
            "close" to L10n.t("Close (Esc)"),
            "noSession" to L10n.t("No active chat session found"),
            "chooseModel" to L10n.t("Choose model"),
            "modelTitle" to L10n.t("Model for this side question. Click to change."),
            "placeholder" to L10n.t("Ask a side question about this session…"),
            "inputLabel" to L10n.t("Side question"),
            "hint" to L10n.t("Enter to send · Shift+Enter for a new line · Esc to close"),
            "send" to L10n.t("Send"),
            "stop" to L10n.t("Stop"),
            "copy" to L10n.t("Copy"),
            "copyAnswer" to L10n.t("Copy answer"),
            "copyCode" to L10n.t("Copy code"),
            "copied" to L10n.t("Copied"),
            "thinking" to L10n.t("Reading the session…"),
            "stopped" to L10n.t("Stopped."),
            "context" to L10n.t("Context: {0}"),
            "answerReady" to L10n.t("Answer ready"),
            "emptyTitle" to L10n.t("Ask anything about the current session."),
            "emptyBody" to L10n.t("Answered right away from the chat, the agent's changes and your editor. The agent keeps working, and nothing is added to the chat."),
        )
    }
}

class BtwToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.stripeTitle = L10n.t("btw")
        val factory = ContentFactory.getInstance()
        if (!Jcef.isSupported()) {
            toolWindow.contentManager.addContent(
                factory.createContent(com.intellij.ui.components.JBLabel(L10n.t("The btw window needs the IDE's embedded browser (JCEF).")), "", false),
            )
            return
        }
        val content = factory.createContent(null, "", false)
        val panel = BtwPanel(project, toolWindow, content)
        content.component = panel.component
        content.preferredFocusableComponent = panel.component
        content.putUserData(BtwPanel.KEY, panel)
        content.isCloseable = false
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        const val ID = "btw"

        fun panel(project: Project): BtwPanel? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.getUserData(BtwPanel.KEY) }
    }
}
