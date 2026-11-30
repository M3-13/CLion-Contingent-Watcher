package io.github.m313.contingentwatcher.integration

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import git4idea.config.GitExecutableManager
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import io.github.m313.contingentwatcher.core.CommitInfo
import io.github.m313.contingentwatcher.services.BranchInfo
import io.github.m313.contingentwatcher.services.BranchProvider
import java.io.File
import java.util.concurrent.TimeUnit

/** Branch and commit info from the IDE's Git integration (only loaded when Git4Idea is enabled). */
class GitBranchProvider : BranchProvider {
    private fun info(repo: GitRepository) =
        BranchInfo(repo.root.name, repo.currentBranchName ?: "HEAD", repo.root.path, repo.currentRevision)

    override fun branchInfo(project: Project, file: VirtualFile?): BranchInfo? {
        val mgr = GitRepositoryManager.getInstance(project)
        val repo = file?.let { mgr.getRepositoryForFileQuick(it) } ?: mgr.repositories.firstOrNull() ?: return null
        return info(repo)
    }

    override fun repositories(project: Project): List<BranchInfo> =
        GitRepositoryManager.getInstance(project).repositories.map { info(it) }

    override fun commit(project: Project, rootPath: String, hash: String): CommitInfo? {
        // NUL-separated: hash, parents, author email, commit time (s), author time (s), full message.
        val out = git(project, rootPath, "show", "-s", "--format=%H%x00%P%x00%ae%x00%ct%x00%at%x00%B", hash) ?: return null
        val parts = out.split('\u0000', limit = 6)
        if (parts.size < 6) return null
        val seconds = parts[3].trim().toLongOrNull() ?: parts[4].trim().toLongOrNull()
        return CommitInfo(
            hash = parts[0].trim(),
            message = parts[5].trimEnd(),
            parents = parts[1].trim().split(' ').filter { it.isNotEmpty() },
            authorEmail = parts[2].trim().ifEmpty { null },
            time = seconds?.let { it * 1000 },
        )
    }

    // `git config` reads the repository config, falling back to the global one.
    override fun userEmail(project: Project, rootPath: String): String? =
        git(project, rootPath, "config", "user.email")?.trim()?.ifEmpty { null }

    /** Runs git in the repository root; null on failure or timeout. Output is small (one commit header or value). */
    private fun git(project: Project, rootPath: String, vararg args: String): String? {
        val exe = GitExecutableManager.getInstance().getPathToGit(project)
        val proc = ProcessBuilder(listOf(exe, "--no-pager") + args)
            .directory(File(rootPath))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!proc.waitFor(5, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return null
        }
        if (proc.exitValue() != 0) return null
        return proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
    }
}
