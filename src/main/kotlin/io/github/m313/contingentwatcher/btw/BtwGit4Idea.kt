package io.github.m313.contingentwatcher.btw

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import git4idea.config.GitExecutableManager
import git4idea.repo.GitRepositoryManager
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Uncommitted changes (against HEAD) via the IDE's Git integration and the
 * configured git executable. Only loaded when Git4Idea is enabled. Read-only.
 */
class BtwGit4Idea : BtwGitSource {
    override fun gitContext(project: Project, hint: VirtualFile?, touched: List<String>, log: (String) -> Unit): GitContext? {
        val mgr = GitRepositoryManager.getInstance(project)
        val repo = hint?.let { mgr.getRepositoryForFileQuick(it) } ?: mgr.repositories.firstOrNull() ?: return null
        val root = File(repo.root.path)
        val git = GitExecutableManager.getInstance().getPathToGit(project)

        val status = run(git, root, "status", "--porcelain=v1", "-z", "--untracked-files=all") ?: return null
        val changes = LinkedHashMap<String, Pair<String, Boolean>>() // path → (status, untracked)
        val entries = status.split('\u0000')
        var i = 0
        while (i < entries.size) {
            val e = entries[i]
            i++
            if (e.length < 4) continue
            val x = e[0]
            val y = e[1]
            val path = e.substring(3)
            // Renames and copies are followed by the original path.
            if (x == 'R' || x == 'C') i++
            if (path in changes) continue
            changes[path] = statusLabel(x, y) to (x == '?' && y == '?')
        }
        if (changes.isEmpty()) return GitContext(repo.currentBranchName, emptyList(), emptyList())

        // Diffs: files the agent touched first, then the rest.
        val touchedSet = touched.map { File(it).absoluteFile.normalize().path }.toSet()
        val ordered = changes.keys.sortedByDescending { File(root, it).absoluteFile.normalize().path in touchedSet }
        val diffs = ArrayList<FileDiff>()
        for (path in ordered.take(MAX_DIFF_FILES)) {
            try {
                val untracked = changes[path]!!.second
                val diff = if (untracked) {
                    val f = File(root, path)
                    if (!f.isFile || f.length() > MAX_UNTRACKED_BYTES) continue
                    val text = f.readText()
                    if (text.contains('\u0000')) continue
                    "(new, untracked file)\n" + text.split(Regex("\r?\n")).take(80).joinToString("\n") { "+$it" }
                } else {
                    run(git, root, "diff", "--no-color", "--no-ext-diff", "HEAD", "--", path) ?: continue
                }
                if (diff.isNotBlank()) {
                    diffs.add(FileDiff(rel(project, root, path), if (diff.length > MAX_DIFF_CHARS) diff.take(MAX_DIFF_CHARS) + "\n… [diff shortened]" else diff))
                }
            } catch (_: Exception) {
                // binary, deleted or unreadable: listed in `changes` only
            }
        }
        log("btw: git: ${changes.size} changed files, ${diffs.size} diffs")
        return GitContext(
            branch = repo.currentBranchName,
            changes = changes.map { (p, s) -> GitChange(rel(project, root, p), s.first) },
            diffs = diffs,
        )
    }

    /** Path relative to the project (like VS Code's asRelativePath), else to the repository. */
    private fun rel(project: Project, root: File, path: String): String {
        val abs = File(root, path).absoluteFile.normalize()
        val base = project.basePath?.let { File(it).absoluteFile.normalize() } ?: return path
        return if (abs.path.startsWith(base.path + File.separator)) abs.relativeTo(base).invariantSeparatorsPath else path
    }

    private fun statusLabel(x: Char, y: Char): String = when {
        x == '?' -> "untracked"
        x == 'A' -> "added (staged)"
        x == 'D' -> "deleted (staged)"
        x == 'R' -> "renamed (staged)"
        x == 'C' -> "copied (staged)"
        x == 'T' || y == 'T' -> "type changed"
        y == 'D' -> "deleted"
        x == 'M' && y == ' ' -> "modified (staged)"
        else -> "modified"
    }

    private fun run(git: String, dir: File, vararg args: String): String? {
        val proc = ProcessBuilder(listOf(git, "-c", "core.quotepath=off") + args)
            .directory(dir)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val out = StringBuilder()
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        if (out.length < MAX_OUTPUT) out.append(buf, 0, minOf(n, MAX_OUTPUT - out.length))
                    }
                }
            } catch (_: Exception) {
            }
        }
        reader.isDaemon = true
        reader.start()
        if (!proc.waitFor(10, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return null
        }
        reader.join(2000)
        return if (proc.exitValue() == 0) out.toString() else null
    }

    companion object {
        private const val MAX_DIFF_FILES = 12
        private const val MAX_DIFF_CHARS = 6000
        private const val MAX_UNTRACKED_BYTES = 512L * 1024
        private const val MAX_OUTPUT = 2 * 1024 * 1024
    }
}
