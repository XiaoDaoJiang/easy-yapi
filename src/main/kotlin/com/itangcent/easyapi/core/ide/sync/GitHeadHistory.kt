package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.Hash
import com.intellij.vcs.log.impl.HashImpl
import com.itangcent.easyapi.core.logging.console
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler

internal sealed class GitHeadRange(val label: String) {
    class Branch(val ref: String, name: String) : GitHeadRange("Merge base with $name") {
        init {
            require(ref.startsWith("refs/heads/") || ref.startsWith("refs/remotes/"))
        }
    }

    class Recent(val count: Int) : GitHeadRange(if (count == 1) "Last commit" else "Last $count first-parent commits") {
        init {
            require(count > 0) { "Enter a positive number of commits." }
        }
    }

    class Since(val hash: Hash) : GitHeadRange("Selected snapshot")
}

internal enum class GitWorkspaceStatus { CLEAN, MODIFIED, UNKNOWN }

internal class GitHeadHistory(private val project: Project, private val root: VirtualFile) {
    /** @requires Background context */
    fun workspaceStatus(): GitWorkspaceStatus = try {
        val status = git(GitCommand.STATUS, "--porcelain=v1", "--untracked-files=normal")
        if (status.isEmpty()) GitWorkspaceStatus.CLEAN else GitWorkspaceStatus.MODIFIED
    } catch (error: VcsException) {
        project.console.warn("Could not check Git status for the API preview", error)
        GitWorkspaceStatus.UNKNOWN
    }

    /** @requires Background context */
    fun branches(): Map<String, String> {
        val preferred = listOf("refs/remotes/origin/main", "refs/heads/main", "refs/remotes/origin/master", "refs/heads/master")
        val refs = git(GitCommand.FOR_EACH_REF, "--format=%(refname)%09%(symref)", "refs/heads/", "refs/remotes/")
            .lineSequence().filter { it.isNotBlank() && it.substringAfter('\t', "").isEmpty() }
            .map { it.substringBefore('\t') }
            .sortedBy { preferred.indexOf(it).takeIf { rank -> rank >= 0 } ?: preferred.size }
            .toList()
        fun shortName(ref: String) = ref.substringAfter("refs/").substringAfter('/')
        val counts = refs.groupingBy(::shortName).eachCount()
        return refs.associateBy { ref ->
            val name = shortName(ref)
            if (counts[name] == 1) name else "$name (${ref.substringAfter("refs/").substringBefore('/')})"
        }
    }

    /** @requires Background context. Pin HEAD before deriving its ancestor so both hashes refer to one snapshot. */
    fun resolve(range: GitHeadRange): List<CommitId> {
        val head = revision("HEAD", "No HEAD commit available. Commit your changes first.")
        val base = when (range) {
            is GitHeadRange.Since -> range.hash
            is GitHeadRange.Recent -> revision("${head.asString()}~${range.count}",
                "Cannot go back ${range.count} commits. Choose a smaller count or check for shallow history.")
            is GitHeadRange.Branch -> {
                try {
                    HashImpl.build(git(GitCommand.MERGE_BASE, range.ref, head.asString()))
                } catch (cause: VcsException) {
                    throw IllegalStateException("Could not find a common ancestor. Check the base branch and local history.", cause)
                }
            }
        }
        return listOf(CommitId(base, root), CommitId(head, root))
    }

    /** Resolve a validated hexadecimal prefix against Git objects, never an arbitrary ref expression. */
    fun commit(prefix: String): CommitId {
        val match = git(GitCommand.REV_PARSE, "--disambiguate=$prefix").lines().singleOrNull()
        check(!match.isNullOrBlank()) { "Unknown or ambiguous commit: $prefix" }
        val hash = revision("$match^{commit}", "Not a commit: $prefix")
        check(hash.asString() == match) { "Not a commit: $prefix" }
        return CommitId(hash, root)
    }

    private fun revision(ref: String, error: String): Hash = try {
        HashImpl.build(git(GitCommand.REV_PARSE, "--verify", ref))
    } catch (cause: VcsException) {
        throw IllegalStateException(error, cause)
    }

    private fun git(command: GitCommand, vararg args: String): String {
        val handler = GitLineHandler(project, root, command).apply { addParameters(*args) }
        return Git.getInstance().runCommand(handler).getOutputOrThrow().trim()
    }
}
