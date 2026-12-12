package com.itangcent.easyapi.core.ide.action

import com.intellij.notification.NotificationAction
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidate
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ListedApiEndpointResolver
import com.itangcent.easyapi.core.ide.sync.currentApiDeclaration
import com.itangcent.easyapi.core.ide.sync.currentApiSelectors
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.core.internal.threading.swing
import com.itangcent.easyapi.core.logging.console
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Identifies the selection at invocation time, even if the user subsequently moves the caret. */
internal data class EditorApiSelection(
    val file: PsiFile,
    val document: Document,
    val caretOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val modificationStamp: Long = document.modificationStamp
) {
    /** @requires ReadAction context */
    fun isCurrent(): Boolean = file.isValid && document.modificationStamp == modificationStamp &&
        file.viewProvider.document === document
}

/** Adds API declarations selected in the editor to the project's existing sync list. */
class AddCurrentApiToSyncListAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.PSI_FILE)
        e.presentation.isEnabledAndVisible = false
        if (e.place != ActionPlaces.EDITOR_POPUP || e.project == null || editor == null || file !is PsiClassOwner) return
        val label = if (editor.selectionModel.hasSelection()) {
            "$TITLE (selection)"
        } else readSync {
            when (val member = currentApiDeclaration(file, editor.caretModel.offset)) {
                is PsiMethod -> "$TITLE (${member.name})"
                is PsiClass -> "$TITLE (entire ${member.name})"
                else -> null
            }
        }
        if (label != null) {
            e.presentation.text = label
            e.presentation.isEnabledAndVisible = true
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (e.place != ActionPlaces.EDITOR_POPUP) return
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) as? PsiClassOwner ?: return
        val base = project.basePath ?: return NotificationUtils.notifyWarning(project, TITLE, "Project base path is unavailable")
        val path = manifestPath(base)
        val document = editor.document
        PsiDocumentManager.getInstance(project).commitDocument(document)
        val selection = EditorApiSelection(file, document, editor.caretModel.offset,
            editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)
        project.console.info("Add current API to sync list: ${readSync { file.name }} at offset ${selection.caretOffset}")

        object : Task.Backgroundable(project, TITLE, true) {
            override fun run(indicator: ProgressIndicator) = runBlocking {
                appendCurrentApiSelection(project, selection, path, indicator)
            }

            override fun onThrowable(error: Throwable) {
                if (error is ProcessCanceledException || error is CancellationException) return
                project.console.error("Cannot add current API to $path", error)
                NotificationUtils.notifyError(project, TITLE, error.message ?: "Cannot update the sync list", error)
            }
        }.queue()
    }

    internal suspend fun appendCurrentApiSelection(
        project: Project,
        selection: EditorApiSelection,
        path: Path,
        indicator: ProgressIndicator
    ) {
        if (!DumbModeHelper.waitForSmartModeOrNotify(project)) return
        val selectors = read {
            if (!selection.isCurrent()) return@read null
            currentApiSelectors(selection.file, selection.caretOffset, selection.selectionStart, selection.selectionEnd)
        } ?: return NotificationUtils.notifyWarning(project, TITLE, SOURCE_CHANGED)
        val representable = read {
            val facade = JavaPsiFacade.getInstance(project)
            val scope = GlobalSearchScope.projectScope(project)
            // A name shared by several modules must resolve back to the file the user selected.
            selectors.filter {
                facade.findClass(it.className, scope)?.containingFile == selection.file &&
                    ControllerApiManifest.parse(ControllerApiManifest.format(it)).errors.isEmpty()
            }
        }
        val resolution = ListedApiEndpointResolver(project).resolve(representable, indicator)
        resolution.errors.forEach { project.console.warn(it.message) }
        val candidates = representable.filter { it in resolution.matchedSelectors }
            .map { ChangedApiCandidate(it, "Selected in editor") }
        if (candidates.isEmpty()) {
            return NotificationUtils.notifyWarning(project, TITLE,
                "No API from this selection can be added. Select an API method or class declaration in its Controller.")
        }
        fun blockedReason(): String? = readSync {
            indicator.checkCanceled()
            if (!selection.isCurrent()) return@readSync SOURCE_CHANGED
            val manifest = LocalFileSystem.getInstance().findFileByNioFile(path)
            if (manifest != null && FileDocumentManager.getInstance().isFileModified(manifest)) {
                "Save sync-apis.txt before adding APIs."
            } else null
        }
        blockedReason()?.let { return NotificationUtils.notifyWarning(project, TITLE, it) }
        val result = try {
            ControllerApiManifest.append(path, candidates) {
                blockedReason()?.let { throw AppendBlocked(it) }
            }
        } catch (blocked: AppendBlocked) {
            return NotificationUtils.notifyWarning(project, TITLE, blocked.reason)
        }
        if (result.errors.isNotEmpty()) {
            return NotificationUtils.notifyWarning(project, TITLE,
                result.errors.joinToString("\n") { "Line ${it.lineNumber}: ${it.message}" })
        }
        result.rejection?.let { return NotificationUtils.notifyWarning(project, TITLE, it) }
        val subject = candidates.singleOrNull()?.selector?.let(ControllerApiManifest::format)
        val message = when {
            !result.written -> "${subject ?: "Selected APIs"} already covered by the sync list."
            subject != null -> "Added $subject to the sync list."
            else -> "Added ${result.appendedSelectors.size} selector(s); ${candidates.size - result.appendedSelectors.size} already covered."
        }
        val skipped = selectors.size - candidates.size
        val summary = if (skipped == 0) message else "$message Skipped $skipped declaration(s)."
        project.console.info(summary)
        showResult(project, path, if (refreshManifest(path)) summary else "$summary Editor refresh is pending.")
    }

    private suspend fun showResult(project: Project, path: Path, message: String) = swing {
        NotificationUtils.notifyInfoWithConfig(project, TITLE, StringUtil.escapeXmlEntities(message)) {
            addAction(NotificationAction.createSimple("Open Sync List") {
                val file = readSync { LocalFileSystem.getInstance().findFileByNioFile(path) }
                if (file != null) FileEditorManager.getInstance(project).openFile(file, true)
                else NotificationUtils.notifyWarning(project, TITLE, "Sync list file not found: $path")
            })
        }
    }

    private companion object {
        const val TITLE = "Add Current API to Sync List"
        const val SOURCE_CHANGED = "Source changed. Select the API again."
    }

    private class AppendBlocked(val reason: String) : RuntimeException(reason)
}
