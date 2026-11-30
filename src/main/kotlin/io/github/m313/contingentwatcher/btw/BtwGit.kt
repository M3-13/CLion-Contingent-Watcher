package io.github.m313.contingentwatcher.btw

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/**
 * Uncommitted git changes for btw. Implemented with the IDE's Git integration
 * (see [BtwGit4Idea]), registered only when Git4Idea is enabled.
 */
interface BtwGitSource {
    /**
     * Changes and diffs of the repository that contains `hint` (else the first one).
     * `touched` (absolute paths) get their diffs first. Runs git; call off the EDT.
     */
    fun gitContext(project: Project, hint: VirtualFile?, touched: List<String>, log: (String) -> Unit): GitContext?

    companion object {
        val EP: ExtensionPointName<BtwGitSource> = ExtensionPointName.create("io.github.m313.contingentwatcher.btwGitSource")

        fun gitContext(project: Project, hint: VirtualFile?, touched: List<String>, log: (String) -> Unit): GitContext? =
            EP.extensionList.firstNotNullOfOrNull { runCatching { it.gitContext(project, hint, touched, log) }.getOrNull() }
    }
}
