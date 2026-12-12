package com.itangcent.easyapi.core.ide.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.VcsLogDataKeys
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.dialog.SyncSelectionContext
import com.itangcent.easyapi.core.ide.dialog.chooseSyncSelectors
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidate
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerApiSelector
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.GitHistoryCandidates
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

class AppendGitCommitsToSyncListAction : GitHistorySyncListAction(false)
class CompareGitRevisionsForSyncListAction : GitHistorySyncListAction(true)

/** Previews selectors from the immutable Git Log selection before appending to the project manifest. */
abstract class GitHistorySyncListAction(private val compare: Boolean) : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun selection(e: AnActionEvent): List<CommitId> {
        val project = e.project ?: return emptyList()
        val commits = e.getData(VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION)?.commits?.toList().orEmpty()
        val roots = commits.map { it.root }.distinct()
        if (compare && (commits.size != 2 || roots.size != 1)) return emptyList()
        val vcs = ProjectLevelVcsManager.getInstance(project)
        return commits.takeIf { readSync { roots.all { vcs.getVcsFor(it)?.name == "Git" } } }.orEmpty()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = selection(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val base = project.basePath ?: return
        val selected = selection(e)
        if (selected.isEmpty()) return
        val commits = if (compare) {
            val a = selected[0].hash.toShortString()
            val b = selected[1].hash.toShortString()
            when (Messages.showDialog(project, "Choose the direction of the comparison in ${selected[0].root.path}",
                TITLE, arrayOf("$a → $b", "$b → $a", "Cancel"), 0, Messages.getQuestionIcon())) {
                0 -> selected
                1 -> selected.reversed()
                else -> return
            }
        } else selected
        val scope = describeScope(commits)
        project.console.info("Preview Git history for sync list: $scope")
        val path = manifestPath(base)
        object : Task.Backgroundable(project, TITLE, true) {
            override fun run(indicator: ProgressIndicator) = runBlocking {
                val result = reviewSelection(project, commits, path, indicator, scope) { choices, existing, context ->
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
                project.console.error("Git sync list preview failed for $scope", error)
                NotificationUtils.notifyError(project, TITLE, error.message ?: "Git history unavailable", error)
            }
        }.queue()
    }

    /** @requires Background context */
    internal suspend fun reviewSelection(
        project: Project,
        commits: List<CommitId>,
        path: Path,
        indicator: ProgressIndicator,
        scopeDetails: String = describeScope(commits),
        choose: (List<SyncControllerChoice>, List<ControllerApiSelector>, SyncSelectionContext) -> List<ControllerMethodSelector>?
    ): ManifestAppendResult? {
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
        val aliases = read { existingMethodAliases(project, preview.choices) }
        val covered = existing.map { it.withMethodAlias(aliases) }
        val scope = when {
            compare -> commits.joinToString(" → ") { it.hash.toShortString() }
            commits.size == 1 -> "Commit ${commits.single().hash.toShortString()}"
            else -> "${commits.size} selected commits"
        }
        val selection = swing {
            if (project.isDisposed) return@swing null
            checkWorkspace()
            choose(preview.choices, covered, SyncSelectionContext(scope, preview.warnings, scopeDetails))
        }
        if (selection.isNullOrEmpty()) return null
        checkWorkspace()
        val candidates = selection.map { ChangedApiCandidate(it, "Git history") }
        return ControllerApiManifest.append(path, candidates, aliases, ::checkWorkspace)
    }

    private fun describeScope(commits: List<CommitId>): String =
        commits.joinToString(if (compare) " → " else "\n") { "${it.root.path} @ ${it.hash.asString()}" }

    /** @requires ReadAction context */
    private fun workspaceStamp(project: Project) =
        PsiModificationTracker.getInstance(project).modificationCount to
            FileDocumentManager.getInstance().unsavedDocuments.associateWith { it.modificationStamp }

    private companion object {
        const val TITLE = "Git History to Sync List"
    }
}
