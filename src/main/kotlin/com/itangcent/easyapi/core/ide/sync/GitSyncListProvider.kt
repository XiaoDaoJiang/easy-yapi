package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vfs.VirtualFile
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.logging.IdeaLog
import java.nio.file.Path

/** Git-specific types stay behind the optional Git4Idea project service. */
internal class GitSyncListProvider(private val project: Project) : GitSyncProvider, IdeaLog {
    /** @requires Background context */
    override suspend fun collect(repository: String?, range: SyncRange): SyncCandidates {
        val root = resolveRoot(repository)
        val history = GitHeadHistory(project, root)
        try {
            val commits = when (range) {
                is SyncRange.Commits -> range.hashes.map(history::commit).distinct()
                is SyncRange.Revisions -> listOf(history.commit(range.from), history.commit(range.to))
                is SyncRange.Recent -> history.resolve(GitHeadRange.Recent(range.count))
                is SyncRange.Since -> history.resolve(GitHeadRange.Since(history.commit(range.from).hash))
                is SyncRange.Branch -> {
                    val branches = history.branches()
                    val ref = branches[range.name] ?: branches.values.singleOrNull { it == range.name }
                        ?: throw SyncListException("GIT_ERROR", "Unknown or ambiguous local branch: ${range.name}")
                    history.resolve(GitHeadRange.Branch(ref, range.name))
                }
            }
            val compare = range !is SyncRange.Commits
            val preview = GitHistoryCandidates(project).resolve(commits, compare, EmptyProgressIndicator())
            val hashes = commits.map { it.hash.asString() }
            val unsaved = read {
                val files = FileDocumentManager.getInstance()
                val vcs = ProjectLevelVcsManager.getInstance(project)
                files.unsavedDocuments.any { files.getFile(it)?.let(vcs::getVcsRootFor) == root }
            }
            val status = if (unsaved) GitWorkspaceStatus.MODIFIED else history.workspaceStatus()
            val scope = SyncListReport.Scope(
                repository = read { root.path },
                baseBranch = (range as? SyncRange.Branch)?.name,
                from = if (compare) hashes.first() else null,
                to = if (compare) hashes.last() else null,
                commits = if (compare) null else hashes,
                workspaceStatus = status.name.lowercase()
            )
            val warnings = preview.warnings.map { "${it.target}: ${it.detail}" }
            return SyncCandidates(preview.choices, warnings, scope)
        } catch (e: VcsException) {
            LOG.warn("Failed to read Git changes for $repository", e)
            throw SyncListException("GIT_ERROR", "Git history unavailable. Check the repository and revisions.")
        } catch (e: IllegalStateException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            LOG.warn("Could not resolve Git history for $repository", e)
            throw SyncListException("GIT_ERROR", e.message ?: "Git history unavailable.")
        }
    }

    private suspend fun resolveRoot(repository: String?): VirtualFile = read {
        val roots = ProjectLevelVcsManager.getInstance(project).allVcsRoots
            .filter { it.vcs?.name == "Git" }.mapNotNull { it.path }.distinct()
        if (repository == null && roots.size > 1) {
            throw SyncListException("REPOSITORY_AMBIGUOUS", "Choose a repository: ${roots.joinToString { it.path }}")
        }
        val requested = repository?.let {
            try {
                Path.of(project.basePath!!).resolve(it).normalize()
            } catch (e: java.nio.file.InvalidPathException) {
                throw SyncListException("INVALID_ARGUMENTS", "Invalid repository path.")
            }
        }
        roots.singleOrNull { requested == null || it.toNioPath().normalize() == requested }
            ?: throw SyncListException("REPOSITORY_NOT_FOUND", "Choose a Git root registered in the current project.")
    }
}
