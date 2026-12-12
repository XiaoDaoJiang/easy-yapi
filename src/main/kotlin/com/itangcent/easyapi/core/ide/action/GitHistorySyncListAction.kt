package com.itangcent.easyapi.core.ide.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.components.JBScrollPane
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.VcsLogDataKeys
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidateResolution
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.GitHistoryCandidates
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.core.internal.threading.swing
import com.itangcent.easyapi.core.logging.console
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import javax.swing.JComponent
import javax.swing.JTextArea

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
        val scope = commits.joinToString(if (compare) " → " else "\n") { "${it.root.path} @ ${it.hash.asString()}" }
        project.console.info("Preview Git history for sync list: $scope")
        val path = manifestPath(base)
        object : Task.Backgroundable(project, TITLE, true) {
            override fun run(indicator: ProgressIndicator) = runBlocking {
                if (!DumbModeHelper.waitForSmartModeOrNotify(project)) return@runBlocking
                val stamp = swing {
                    PsiDocumentManager.getInstance(project).commitAllDocuments()
                    workspaceStamp(project)
                }
                val resolution = GitHistoryCandidates(project).resolve(commits, compare, indicator)
                indicator.checkCanceled()
                val approved = swing {
                    !project.isDisposed && GitPreview(project, scope, resolution).showAndGet()
                }
                if (!approved || resolution.candidates.isEmpty()) return@runBlocking
                val result = ControllerApiManifest.append(path, resolution.candidates) {
                    readSync {
                        indicator.checkCanceled()
                        check(stamp == workspaceStamp(project)) { "Workspace changed. Reopen the Git preview." }
                        val manifest = LocalFileSystem.getInstance().findFileByNioFile(path)
                        check(manifest == null || !FileDocumentManager.getInstance().isFileModified(manifest)) {
                            "Save sync-apis.txt and reopen the preview."
                        }
                    }
                }
                check(result.errors.isEmpty()) { result.errors.joinToString("\n") { "Line ${it.lineNumber}: ${it.message}" } }
                check(result.rejection == null) { result.rejection.orEmpty() }
                val message = "Added ${result.appendedSelectors.size} selector(s) to $path"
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

    private fun workspaceStamp(project: Project) =
        PsiModificationTracker.getInstance(project).modificationCount to
            FileDocumentManager.getInstance().unsavedDocuments.associateWith { it.modificationStamp }

    private companion object {
        const val TITLE = "Git History to Sync List"
    }
}

private class GitPreview(project: Project, scope: String, result: ChangedApiCandidateResolution) : DialogWrapper(project) {
    private val text = JTextArea(buildString {
        appendLine(scope)
        appendLine("\nMatched selectors (${result.candidates.size})")
        result.candidates.forEach { appendLine(ControllerApiManifest.format(it.selector)) }
        if (result.warnings.isNotEmpty()) {
            appendLine("\nSkipped")
            result.warnings.forEach { appendLine(it) }
        }
    }, 20, 78).apply {
        isEditable = false
        caretPosition = 0
    }

    init {
        title = "Preview Git History for Sync List"
        setOKButtonText("Append to Sync List")
        init()
        isOKActionEnabled = result.candidates.isNotEmpty()
    }

    override fun createCenterPanel(): JComponent = JBScrollPane(text)
}
