package com.itangcent.easyapi.core.ide.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.itangcent.easyapi.core.export.ExternalChangeSync
import com.itangcent.easyapi.core.ide.support.NotificationUtils
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.resolveLocalChangesApiCandidates
import com.itangcent.easyapi.core.internal.threading.backgroundAsync
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.logging.IdeaLog
import com.itangcent.easyapi.core.logging.console
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import kotlin.coroutines.resume

class AppendLocalChangesToSyncListAction : AnAction(), IdeaLog {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val basePath = project.basePath ?: run {
            NotificationUtils.notifyWarning(project, TITLE, "Project base path is unavailable")
            return
        }
        val manifestPath = manifestPath(basePath)
        val console = project.console
        console.info("AppendLocalChangesToSyncListAction.actionPerformed: manifest=$manifestPath")

        backgroundAsync {
            try {
                val candidates = resolveLocalChangesApiCandidates(project, TITLE) ?: return@backgroundAsync
                val unsaved = read {
                    val file = LocalFileSystem.getInstance().findFileByNioFile(manifestPath)
                    file != null && FileDocumentManager.getInstance().isFileModified(file)
                }
                if (unsaved) {
                    NotificationUtils.notifyWarning(project, TITLE, "Save sync-apis.txt before appending local changes")
                    return@backgroundAsync
                }
                val result = ControllerApiManifest.append(manifestPath, candidates)
                if (result.errors.isNotEmpty()) {
                    val message = result.errors.joinToString("; ") { "line ${it.lineNumber}: ${it.message}" }
                    console.warn("Sync manifest is invalid: $message")
                    NotificationUtils.notifyWarning(project, TITLE, message)
                    return@backgroundAsync
                }
                result.rejection?.let { message ->
                    console.error("Append local changes to sync list failed: $message")
                    NotificationUtils.notifyError(project, TITLE, message)
                    return@backgroundAsync
                }

                val added = result.appendedSelectors.size
                val skipped = candidates.size - added
                val refreshed = refreshManifest(manifestPath)
                console.info("Sync manifest updated: added=$added, skipped=$skipped")
                val message = "Added $added API selector(s); skipped $skipped covered candidate(s)"
                if (refreshed) {
                    NotificationUtils.notifyInfo(project, TITLE, message)
                } else {
                    NotificationUtils.notifyWarning(project, TITLE, "$message. IntelliJ has not refreshed the sync list view yet.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                console.error("Append local changes to sync list failed", e)
                NotificationUtils.notifyError(project, TITLE, e.message ?: "Unexpected error", e)
            }
        }
    }

    /** @requires Background context with no read action held */
    internal suspend fun refreshManifest(path: Path): Boolean {
        val fileSystem = LocalFileSystem.getInstance()
        val file = fileSystem.refreshAndFindFileByNioFile(path) ?: return false
        // The file watcher may not have reported the disk write yet.
        VfsUtil.markDirty(false, false, file)
        return withTimeoutOrNull(ExternalChangeSync.SYNC_TIMEOUT) {
            suspendCancellableCoroutine { continuation ->
                fileSystem.refreshFiles(listOf(file), true, false) { continuation.resume(true) }
            }
        } ?: false
    }

    internal fun manifestPath(basePath: String): Path =
        Path.of(basePath, MANIFEST_DIRECTORY, MANIFEST_SUBDIRECTORY, MANIFEST_FILE)

    private companion object {
        const val TITLE = "Append Local Changes to Sync List"
        const val MANIFEST_DIRECTORY = ".easyapi"
        const val MANIFEST_SUBDIRECTORY = "sync"
        const val MANIFEST_FILE = "sync-apis.txt"
    }
}
