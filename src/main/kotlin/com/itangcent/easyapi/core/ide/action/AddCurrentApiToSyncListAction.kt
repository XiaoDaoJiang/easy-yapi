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
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidate
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.dialog.chooseSyncSelectors
import com.itangcent.easyapi.core.ide.sync.ControllerApiSelector
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.collectProjectSyncSelectors
import com.itangcent.easyapi.core.ide.sync.existingMethodAliases
import com.itangcent.easyapi.core.ide.sync.withMethodAlias
import com.itangcent.easyapi.core.ide.sync.resolveSyncChoices
import com.itangcent.easyapi.core.ide.sync.currentApiDeclaration
import com.itangcent.easyapi.core.ide.sync.currentApiSelectors
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.core.internal.threading.swing
import com.itangcent.easyapi.core.logging.console
import com.itangcent.easyapi.core.util.FileType
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

internal sealed interface ApiSyncSelection

internal data class ProjectApiSelection(val roots: List<VirtualFile>) : ApiSyncSelection

/** Identifies the selection at invocation time, even if the user subsequently moves the caret. */
internal data class EditorApiSelection(
    val file: PsiFile,
    val document: Document,
    val caretOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val modificationStamp: Long = document.modificationStamp
) : ApiSyncSelection {
    /** @requires ReadAction context */
    fun isCurrent(): Boolean = file.isValid && document.modificationStamp == modificationStamp &&
        file.viewProvider.document === document
}

/** Captures on-disk and unsaved changes to a source used by the preview. */
private data class PreviewSourceStamp(val url: String, val vfsStamp: Long, val unsavedStamp: Long?) {
    companion object {
        /** @requires ReadAction context */
        fun of(file: VirtualFile): PreviewSourceStamp {
            val manager = FileDocumentManager.getInstance()
            val unsaved = if (manager.isFileModified(file)) manager.getCachedDocument(file)?.modificationStamp else null
            return PreviewSourceStamp(file.url, file.modificationStamp, unsaved)
        }
    }
}

/** Reviews APIs from the editor or project tree before appending the selected scopes. */
class AddCurrentApiToSyncListAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && selectionFrom(e) != null
    }

    internal fun selectionFrom(e: AnActionEvent): ApiSyncSelection? {
        if (e.place == ActionPlaces.PROJECT_VIEW_POPUP) {
            val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) ?: return null
            val roots = readSync { files.filter { it.isValid && (it.isDirectory || FileType.acceptable(it.name)) } }
            return if (roots.isEmpty()) null else ProjectApiSelection(roots)
        }
        if (e.place != ActionPlaces.EDITOR_POPUP) return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file = e.getData(CommonDataKeys.PSI_FILE) as? PsiClassOwner ?: return null
        val caret = editor.caretModel.offset
        val start = editor.selectionModel.selectionStart
        val end = editor.selectionModel.selectionEnd
        return readSync {
            if (start == end && currentApiDeclaration(file, caret) == null) null
            else EditorApiSelection(file, editor.document, caret, start, end)
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val selection = selectionFrom(e) ?: return
        val base = project.basePath ?: return NotificationUtils.notifyWarning(project, TITLE, "Project base path is unavailable")
        val path = manifestPath(base)
        project.console.info("Review selected APIs from ${e.place} for $path")

        object : Task.Backgroundable(project, TITLE, true) {
            override fun run(indicator: ProgressIndicator) = runBlocking {
                appendSelection(project, selection, path, indicator) { choices, existing ->
                    chooseSyncSelectors(project, choices, existing)
                }
            }

            override fun onThrowable(error: Throwable) {
                if (error is ProcessCanceledException || error is CancellationException) return
                project.console.error("Cannot add selected APIs to $path", error)
                NotificationUtils.notifyError(project, TITLE, error.message ?: "Cannot update the sync list", error)
            }
        }.queue()
    }

    internal suspend fun appendSelection(
        project: Project,
        selection: ApiSyncSelection,
        path: Path,
        indicator: ProgressIndicator,
        choose: (List<SyncControllerChoice>, List<ControllerApiSelector>) -> List<ControllerMethodSelector>?
    ) {
        if (!DumbModeHelper.waitForSmartModeOrNotify(project)) return
        val scanStamp = read { PsiModificationTracker.getInstance(project).modificationCount }
        val sources = mutableMapOf<VirtualFile, PreviewSourceStamp>()
        fun blockedReason(): String? = readSync {
            indicator.checkCanceled()
            if (project.isDisposed || (selection is EditorApiSelection && !selection.isCurrent()) ||
                sources.any { (file, stamp) -> !file.isValid || PreviewSourceStamp.of(file) != stamp }
            ) return@readSync SOURCE_CHANGED
            val manifest = LocalFileSystem.getInstance().findFileByNioFile(path)
            if (manifest != null && FileDocumentManager.getInstance().isFileModified(manifest)) {
                "Save sync-apis.txt before adding APIs."
            } else null
        }
        blockedReason()?.let { return NotificationUtils.notifyWarning(project, TITLE, it) }
        val existing = readSyncListForPreview(project, path, TITLE) ?: return
        val selectors = when (selection) {
            is ProjectApiSelection -> collectProjectSyncSelectors(project, selection.roots, indicator)
            is EditorApiSelection -> read {
                if (!selection.isCurrent()) return@read emptyList()
                val facade = JavaPsiFacade.getInstance(project)
                val scope = GlobalSearchScope.projectScope(project)
                currentApiSelectors(selection.file, selection.caretOffset, selection.selectionStart, selection.selectionEnd)
                    .filter { facade.findClass(it.className, scope)?.containingFile == selection.file }
            }
        }
        val facade = JavaPsiFacade.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)
        for (name in selectors.map { it.className }.distinct()) {
            indicator.checkCanceled()
            read {
                facade.findClass(name, scope)?.containingFile?.virtualFile?.let { file ->
                    sources[file] = PreviewSourceStamp.of(file)
                }
            }
        }
        val choices = resolveSyncChoices(project, selectors, indicator)
        for (controller in choices) {
            indicator.checkCanceled()
            read {
                for (method in controller.methods) {
                    for (endpoint in method.endpoints) {
                        endpoint.sourceMethod?.containingFile?.virtualFile?.let { file ->
                            sources.getOrPut(file) { PreviewSourceStamp.of(file) }
                        }
                    }
                }
            }
        }
        if (read { scanStamp != PsiModificationTracker.getInstance(project).modificationCount }) {
            return NotificationUtils.notifyWarning(project, TITLE, SOURCE_CHANGED)
        }
        blockedReason()?.let { return NotificationUtils.notifyWarning(project, TITLE, it) }
        if (choices.isEmpty()) return NotificationUtils.notifyWarning(project, TITLE, "No APIs in the selected scope.")
        val aliases = read { existingMethodAliases(project, choices) }
        val covered = existing.map { it.withMethodAlias(aliases) }
        val selected = swing { if (project.isDisposed) null else choose(choices, covered) }
        if (selected.isNullOrEmpty()) {
            project.console.info("Sync list preview closed without selecting APIs")
            return
        }
        val candidates = selected.map { ChangedApiCandidate(it, "Selected for sync") }
        blockedReason()?.let { return NotificationUtils.notifyWarning(project, TITLE, it) }
        val result = try {
            ControllerApiManifest.append(path, candidates, aliases) {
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
        project.console.info(message)
        showResult(project, path, if (refreshManifest(path)) message else "$message Editor refresh is pending.")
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
        const val TITLE = "Add Selected APIs to Sync List"
        const val SOURCE_CHANGED = "Workspace changed. Reopen the API selection."
    }

    private class AppendBlocked(val reason: String) : RuntimeException(reason)
}

/** @requires Background context */
internal fun readSyncListForPreview(project: Project, path: Path, title: String): List<ControllerApiSelector>? {
    val content = when {
        Files.notExists(path, NOFOLLOW_LINKS) -> ""
        Files.isRegularFile(path, NOFOLLOW_LINKS) -> Files.readString(path)
        else -> {
            NotificationUtils.notifyWarning(project, title, "Manifest target is not a regular file: $path")
            return null
        }
    }
    val parsed = ControllerApiManifest.parse(content)
    if (parsed.errors.isEmpty()) return parsed.selectors
    NotificationUtils.notifyWarning(project, title, parsed.errors.joinToString("\n") { "Line ${it.lineNumber}: ${it.message}" })
    return null
}
