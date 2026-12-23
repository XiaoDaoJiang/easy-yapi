package com.itangcent.easyapi.core.ide.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.Hash
import com.intellij.vcs.log.VcsLogDataKeys
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.dialog.SyncSelectionContext
import com.itangcent.easyapi.core.ide.dialog.chooseSyncSelectors
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidate
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerApiSelector
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.GitHeadHistory
import com.itangcent.easyapi.core.ide.sync.GitHeadRange
import com.itangcent.easyapi.core.ide.sync.GitHistoryCandidates
import com.itangcent.easyapi.core.ide.sync.GitWorkspaceStatus
import com.itangcent.easyapi.core.ide.sync.ManifestAppendResult
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.existingMethodAliases
import com.itangcent.easyapi.core.ide.sync.withMethodAlias
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.core.internal.threading.swing
import com.itangcent.easyapi.core.logging.console
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class AppendGitCommitsToSyncListAction : GitHistorySyncListAction(Mode.COMMITS)
class CompareGitRevisionsForSyncListAction : GitHistorySyncListAction(Mode.PAIR)
class CompareCommitToHeadForSyncListAction : GitHistorySyncListAction(Mode.SINCE)
class CompareBranchForSyncListAction : GitHistorySyncListAction(Mode.BRANCH)
class CompareRecentForSyncListAction : GitHistorySyncListAction(Mode.RECENT)

/** Previews committed Git changes before appending to the project manifest. */
abstract class GitHistorySyncListAction(private val mode: Mode) : AnAction() {
    enum class Mode { COMMITS, PAIR, SINCE, BRANCH, RECENT }

    private val compare get() = mode != Mode.COMMITS

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun selection(e: AnActionEvent): List<CommitId> {
        val project = e.project ?: return emptyList()
        val commits = e.getData(VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION)?.commits?.toList().orEmpty()
        val roots = commits.map { it.root }.distinct()
        if (mode == Mode.PAIR && (commits.size != 2 || roots.size != 1)) return emptyList()
        if (mode == Mode.SINCE && commits.size != 1) return emptyList()
        val vcs = ProjectLevelVcsManager.getInstance(project)
        return commits.takeIf { readSync { roots.all { vcs.getVcsFor(it)?.name == "Git" } } }.orEmpty()
    }

    private fun gitRoots(project: Project) = readSync {
        ProjectLevelVcsManager.getInstance(project).allVcsRoots
            .filter { it.vcs?.name == "Git" }.mapNotNull { it.path }.distinct()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = when (mode) {
            Mode.BRANCH, Mode.RECENT -> e.project?.let { gitRoots(it).isNotEmpty() } == true
            Mode.COMMITS -> {
                val commits = selection(e)
                e.presentation.text = if (commits.size == 1) "Preview APIs in This Commit..." else "Preview APIs in Selected Commits..."
                e.presentation.description = if (commits.size == 1) "Review API changes made in this commit"
                    else "Review changes from each selected commit, even if undone later"
                commits.isNotEmpty()
            }
            else -> selection(e).isNotEmpty()
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val base = project.basePath ?: return
        val path = manifestPath(base)
        val resolve: suspend () -> Scope? = when (mode) {
            Mode.BRANCH, Mode.RECENT -> {
                val roots = gitRoots(project)
                val root = roots.singleOrNull() ?: choose("Repository", readSync { roots.associateBy { it.path } }) ?: return
                suspend { compareToHead(project, root, null) }
            }
            Mode.SINCE -> {
                val commit = selection(e).singleOrNull() ?: return
                suspend { compareToHead(project, commit.root, commit.hash) }
            }
            Mode.COMMITS, Mode.PAIR -> {
                val selected = selection(e)
                if (selected.isEmpty()) return
                val commits = if (mode == Mode.PAIR) chooseDirection(project, selected) ?: return else selected
                suspend { Scope(commits) }
            }
        }
        project.console.info("Preview Git history for sync list: $mode")
        object : Task.Backgroundable(project, TITLE, true) {
            override fun run(indicator: ProgressIndicator) = runBlocking {
                indicator.checkCanceled()
                indicator.text = "Resolving Git revisions..."
                val scope = resolve() ?: return@runBlocking
                indicator.checkCanceled()
                val result = reviewSelection(project, scope.commits, path, indicator, scope.label) { choices, existing, context ->
                    chooseSyncSelectors(project, choices, existing, context)
                } ?: return@runBlocking
                check(result.errors.isEmpty()) { result.errors.joinToString("\n") { "Line ${it.lineNumber}: ${it.message}" } }
                check(result.rejection == null) { result.rejection.orEmpty() }
                val message = if (result.written) "Added ${result.appendedSelectors.size} method(s) to $path"
                    else "Selected methods already covered by the sync list."
                project.console.info(message)
                if (result.written && !refreshManifest(path)) {
                    NotificationUtils.notifyWarning(project, TITLE, "$message. Editor refresh is pending.")
                } else {
                    NotificationUtils.notifyInfo(project, TITLE, message)
                }
            }

            override fun onThrowable(error: Throwable) {
                if (error is ProcessCanceledException || error is CancellationException) return
                project.console.error("Git sync list preview failed for $mode", error)
                NotificationUtils.notifyError(project, TITLE, error.message ?: "Git history unavailable", error)
            }
        }.queue()
    }

    private data class Scope(val commits: List<CommitId>, val label: String? = null)

    /** @requires Background context */
    private suspend fun compareToHead(project: Project, root: VirtualFile, selected: Hash?): Scope? {
        val history = GitHeadHistory(project, root)
        val range = when {
            selected != null -> GitHeadRange.Since(selected)
            mode == Mode.RECENT -> {
                val input = swing {
                    if (project.isDisposed) return@swing null
                    Messages.showInputDialog(project, "How many recent commits?",
                        TITLE, Messages.getQuestionIcon(), "1", object : InputValidator {
                            override fun checkInput(inputString: String) = (inputString.trim().toIntOrNull() ?: 0) > 0
                            override fun canClose(inputString: String) = checkInput(inputString)
                        })
                } ?: return null
                GitHeadRange.Recent(input.trim().toInt())
            }
            else -> {
                val branches = history.branches()
                check(branches.isNotEmpty()) { "No local or remote-tracking branches available." }
                val branch = swing {
                    if (project.isDisposed) return@swing null
                    choose("Choose a base branch to compare with your current branch",
                        branches.mapValues { (name, ref) -> GitHeadRange.Branch(ref, name) })
                } ?: return null
                branch
            }
        }
        return Scope(history.resolve(range), range.label)
    }

    /** @requires EDT */
    private fun <T> choose(message: String, options: Map<String, T>): T? {
        if (options.isEmpty()) return null
        val name = Messages.showEditableChooseDialog(message, TITLE, Messages.getQuestionIcon(),
            options.keys.toTypedArray(), options.keys.first(), object : InputValidator {
                override fun checkInput(inputString: String) = inputString in options
                override fun canClose(inputString: String) = checkInput(inputString)
            }) ?: return null
        return options[name]
    }

    /** @requires EDT */
    private fun chooseDirection(project: Project, selected: List<CommitId>): List<CommitId>? {
        val a = selected[0].hash.toShortString()
        val b = selected[1].hash.toShortString()
        val repository = readSync { selected[0].root.path }
        return when (Messages.showDialog(project, "Choose the direction of the comparison in $repository",
            TITLE, arrayOf("$a → $b", "$b → $a", "Cancel"), 0, Messages.getQuestionIcon())) {
            0 -> selected
            1 -> selected.reversed()
            else -> null
        }
    }

    /** @requires Background context */
    internal suspend fun reviewSelection(
        project: Project,
        commits: List<CommitId>,
        path: Path,
        indicator: ProgressIndicator,
        label: String? = null,
        choose: (List<SyncControllerChoice>, List<ControllerApiSelector>, SyncSelectionContext) -> List<ControllerMethodSelector>?
    ): ManifestAppendResult? {
        val scopeDetails = read {
            commits.joinToString(if (compare) " → " else "\n") { "${it.root.path} @ ${it.hash.asString()}" }
        }
        project.console.info("Git sync list selection: $scopeDetails")
        indicator.text = "Waiting for project indexes..."
        if (!DumbModeHelper.waitForSmartModeOrNotify(project)) return null
        val stamp = swing {
            PsiDocumentManager.getInstance(project).commitAllDocuments()
            workspaceStamp(project)
        }
        fun checkWorkspace() = readSync {
            indicator.checkCanceled()
            check(stamp == workspaceStamp(project)) { "Workspace changed. Reopen the Git preview." }
            val manifest = LocalFileSystem.getInstance().findFileByNioFile(path)
            check(manifest == null || !FileDocumentManager.getInstance().isFileModified(manifest)) {
                "Save sync-apis.txt and reopen the preview."
            }
        }
        checkWorkspace()
        val existing = readSyncListForPreview(project, path, TITLE) ?: return null
        val preview = GitHistoryCandidates(project).resolve(commits, compare, indicator)
        indicator.text = "Checking workspace and sync list..."
        val aliases = read { existingMethodAliases(project, preview.choices) }
        val covered = existing.map { it.withMethodAlias(aliases) }
        val status = workspaceStatus(project, commits.map { it.root }.toSet(), indicator)
        val scope = when {
            label != null -> "$label: ${commits.first().hash.toShortString()} → HEAD (${commits.last().hash.toShortString()})"
            compare -> commits.joinToString(" → ") { it.hash.toShortString() }
            commits.size == 1 -> "Commit ${commits.single().hash.toShortString()}"
            else -> "${commits.size} selected commits"
        }
        val selection = swing {
            if (project.isDisposed) return@swing null
            checkWorkspace()
            indicator.text = "Preview ready · ${preview.choices.sumOf { it.methods.size }} methods"
            indicator.fraction = 1.0
            choose(preview.choices, covered, SyncSelectionContext(scope, preview.warnings, scopeDetails, status))
        }
        if (selection.isNullOrEmpty()) return null
        checkWorkspace()
        val candidates = selection.map { ChangedApiCandidate(it, "Git history") }
        return ControllerApiManifest.append(path, candidates, aliases, ::checkWorkspace)
    }

    /** @requires Background context */
    private suspend fun workspaceStatus(
        project: Project, roots: Set<VirtualFile>, indicator: ProgressIndicator
    ): GitWorkspaceStatus {
        val hasUnsavedChanges = read {
            val vcs = ProjectLevelVcsManager.getInstance(project)
            val files = FileDocumentManager.getInstance()
            files.unsavedDocuments.any { document ->
                files.getFile(document)?.let { vcs.getVcsRootFor(it) in roots } == true
            }
        }
        if (hasUnsavedChanges) return GitWorkspaceStatus.MODIFIED
        var status = GitWorkspaceStatus.CLEAN
        for (root in roots) {
            indicator.checkCanceled()
            when (GitHeadHistory(project, root).workspaceStatus()) {
                GitWorkspaceStatus.MODIFIED -> return GitWorkspaceStatus.MODIFIED
                GitWorkspaceStatus.UNKNOWN -> status = GitWorkspaceStatus.UNKNOWN
                GitWorkspaceStatus.CLEAN -> Unit
            }
        }
        return status
    }

    /** @requires ReadAction context */
    private fun workspaceStamp(project: Project) =
        PsiModificationTracker.getInstance(project).modificationCount to
            FileDocumentManager.getInstance().unsavedDocuments.associateWith { it.modificationStamp }

    private companion object {
        const val TITLE = "Preview API Changes"
    }
}
