package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.util.PsiModificationTracker
import com.itangcent.easyapi.core.export.ExternalChangeSync
import com.itangcent.easyapi.core.export.SyncOutcome
import com.itangcent.easyapi.core.export.httpMetadata
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.ide.DumbModeHelper
import com.itangcent.easyapi.core.ide.action.manifestPath
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.core.logging.IdeaLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class SyncListException(val code: String, message: String) : Exception(message)

internal data class SyncListReport(
    val source: String,
    val action: String,
    val scope: Scope,
    val manifest: Manifest,
    val items: List<Item>,
    val appendedSelectors: List<String>,
    val warnings: List<String>
) {
    val summary = Summary(items.size, items.sumOf { it.endpoints.size }, items.count { it.alreadyListed }, appendedSelectors.size)

    data class Scope(
        val repository: String? = null,
        val baseBranch: String? = null,
        val from: String? = null,
        val to: String? = null,
        val commits: List<String>? = null,
        val workspaceStatus: String? = null,
        val definitions: String = "workspace"
    )

    data class Manifest(val path: String, val exists: Boolean, val written: Boolean)
    data class Summary(val methods: Int, val endpoints: Int, val alreadyListed: Int, val added: Int)
    data class Item(val selector: String, val alreadyListed: Boolean, val endpoints: List<Route>)
    data class Route(val name: String?, val method: String?, val path: String)
}

internal data class SyncCandidates(
    val choices: List<SyncControllerChoice>,
    val warnings: List<String>,
    val scope: SyncListReport.Scope = SyncListReport.Scope()
)

/** Registered only when the optional Git4Idea plugin is available. */
internal interface GitSyncProvider {
    suspend fun collect(repository: String?, range: SyncRange): SyncCandidates
}

internal sealed interface SyncRange {
    data class Commits(val hashes: List<String>) : SyncRange
    data class Revisions(val from: String, val to: String) : SyncRange
    data class Since(val from: String) : SyncRange
    data class Branch(val name: String) : SyncRange
    data class Recent(val count: Int) : SyncRange
}

/** Resolves the same choices as the sync list actions, without prompts or notifications. */
internal class SyncListService(
    private val project: Project,
    private val path: Path = manifestPath(project.basePath
        ?: throw SyncListException("PROJECT_NOT_FOUND", "The project has no base directory."))
) : IdeaLog {

    /** @requires Background context, outside a read action */
    suspend fun execute(
        source: String?,
        action: String? = null,
        repository: String? = null,
        baseBranch: String? = null,
        commits: List<String>? = null,
        from: String? = null,
        to: String? = null,
        count: Int? = null,
        selectors: List<String>? = null
    ): SyncListReport {
        val operation = action ?: "preview"
        if (operation != "preview" && operation != "append") invalid("action must be preview or append")
        if (selectors != null && (operation != "append" || selectors.isEmpty() || selectors.any { it.isBlank() })) {
            invalid("selectors must be a nonempty subset of preview signatures for append")
        }
        if (repository != null && (repository.isBlank() || source == "local_changes")) {
            invalid("repository must name a Git root for a Git source")
        }
        if (source == null) invalid("source is required")
        val range = parseRange(source, baseBranch, commits, from, to, count)
        try {
            val sync = ExternalChangeSync.getInstance(project)
            when (val synced = sync.sync(listOf(path))) {
                is SyncOutcome.UnsavedInIde -> throw SyncListException("UNSAVED_IN_IDE", "Save ${synced.files.joinToString()} first.")
                SyncOutcome.TimedOut -> throw SyncListException("SYNC_TIMEOUT", "The IDE did not finish refreshing files.")
                SyncOutcome.Synced -> Unit
            }
            DumbModeHelper.waitForSmartMode(project, DumbModeHelper.USER_ACTION_WAIT_TIMEOUT)
            val stamp = read { workspaceStamp(project) }
            val indexing = DumbService.getInstance(project).modificationTracker
            val version = indexing.modificationCount
            fun checkWorkspace() = readSync {
                if (DumbModeHelper.isDumb(project) || version != indexing.modificationCount) {
                    throw SyncListException("INDEX_NOT_READY", "Retry after indexing finishes.")
                }
                val manifest = LocalFileSystem.getInstance().findFileByNioFile(path)
                if (manifest != null && FileDocumentManager.getInstance().isFileModified(manifest)) {
                    throw SyncListException("UNSAVED_IN_IDE", "Save sync-apis.txt before continuing.")
                }
                if (stamp != workspaceStamp(project)) {
                    throw SyncListException("TARGETS_CHANGED", "Workspace changed. Preview again.")
                }
            }
            val existing = readManifest()
            val candidates = if (range == null) {
                localChanges()
            } else {
                val provider = project.getService(GitSyncProvider::class.java)
                    ?: throw SyncListException("GIT_UNAVAILABLE", "Enable the Git plugin to use this source.")
                provider.collect(repository, range)
            }
            val warnings = candidates.warnings.toMutableList()
            val aliases = read { existingMethodAliases(project, candidates.choices) }
            val covered = existing.map { it.withMethodAlias(aliases) }
            val choices = candidates.choices.flatMap { it.methods }
            val available = choices.mapNotNull { choice ->
                val selector = choice.selector
                if (selector == null) {
                    warnings += "Cannot represent routes in the sync list: ${choice.endpoints.joinToString { it.path }}"
                    null
                } else ControllerApiManifest.format(selector) to choice
            }.toMap()
            val selected = selectors?.toSet() ?: available.keys
            if (!available.keys.containsAll(selected)) {
                throw SyncListException("TARGETS_CHANGED", "Selectors outside the current preview: ${selected - available.keys}")
            }
            val items = selected.map { signature ->
                val choice = available.getValue(signature)
                SyncListReport.Item(signature, covered.any { ControllerApiManifest.covers(it, choice.selector!!) },
                    choice.endpoints.map { SyncListReport.Route(it.name, it.httpMetadata?.method?.name, it.path) })
            }
            currentCoroutineContext().ensureActive()
            checkWorkspace()
            val added = if (operation == "append") {
                val changes = selected.map { ChangedApiCandidate(available.getValue(it).selector!!, source) }
                val result = ControllerApiManifest.append(path, changes, aliases, ::checkWorkspace)
                checkManifest(result.errors)
                result.rejection?.let { throw SyncListException("MANIFEST_IO", it) }
                if (result.written && sync.sync(listOf(path)) != SyncOutcome.Synced) {
                    warnings += "The sync list was written but the editor refresh is pending."
                }
                result.appendedSelectors
            } else emptyList()
            return SyncListReport(source, operation, candidates.scope,
                SyncListReport.Manifest(path.toString(), Files.exists(path), added.isNotEmpty()), items, added, warnings)
        } catch (e: IOException) {
            LOG.warn("Cannot read or append sync list at $path", e)
            throw SyncListException("MANIFEST_IO", "Cannot read or append the sync list at $path.")
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            LOG.info("Waiting for indexes timed out", e)
            throw SyncListException("INDEX_NOT_READY", "Retry after indexing finishes.")
        } catch (e: IndexNotReadyException) {
            LOG.info("Indexing during sync list collection", e)
            throw SyncListException("INDEX_NOT_READY", "Retry after indexing finishes.")
        }
    }

    private suspend fun localChanges(): SyncCandidates {
        val manager = ChangeListManager.getInstance(project)
        // VFS refresh and the changelist update it triggers finish independently.
        val refreshed = CompletableDeferred<Unit>()
        manager.invokeAfterUpdate(false) { refreshed.complete(Unit) }
        withTimeoutOrNull(ExternalChangeSync.SYNC_TIMEOUT) { refreshed.await() }
            ?: throw SyncListException("SYNC_TIMEOUT", "The IDE did not finish updating Local Changes.")
        val sources = LocalChangesSourceCollector(project).collect(manager.allChanges, manager.unversionedFilesPaths)
        val candidates = ChangedApiCandidateResolver(project).resolve(sources.files)
        val indicator = EmptyProgressIndicator()
        val resolution = ListedApiEndpointResolver(project).resolve(candidates.candidates.map { it.selector }, indicator)
        return SyncCandidates(syncChoicesForEndpoints(resolution.endpoints, indicator),
            sources.warnings + candidates.warnings + resolution.errors.map { it.message })
    }

    private fun readManifest(): List<ControllerApiSelector> {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw SyncListException("MANIFEST_IO", "Sync list must be a regular file: $path")
        }
        val result = ControllerApiManifest.parse(Files.readString(path))
        checkManifest(result.errors)
        return result.selectors
    }

    private fun checkManifest(errors: List<ManifestParseError>) {
        if (errors.isNotEmpty()) {
            throw SyncListException("INVALID_MANIFEST", errors.joinToString { "Line ${it.lineNumber}: ${it.message}" })
        }
    }

    private fun parseRange(
        source: String?, branch: String?, commits: List<String>?, from: String?, to: String?, count: Int?
    ): SyncRange? {
        val supplied = listOfNotNull(branch, commits, from, to, count).size
        val hash = Regex("[a-fA-F0-9]{4,64}")
        return when (source) {
            "local_changes" -> if (supplied == 0) null else invalid("local_changes does not take a Git range")
            "commits" -> if (supplied == 1 && !commits.isNullOrEmpty() && commits.all { hash.matches(it) }) {
                SyncRange.Commits(commits)
            } else invalid("commits requires a nonempty list of commit hashes only")
            "revision_range" -> if (supplied == 2 && from != null && to != null && hash.matches(from) && hash.matches(to)) {
                SyncRange.Revisions(from, to)
            } else invalid("revision_range requires from and to commit hashes only")
            "since_commit" -> if (supplied == 1 && from != null && hash.matches(from)) SyncRange.Since(from)
                else invalid("since_commit requires a from commit hash only")
            "branch" -> if (supplied == 1 && !branch.isNullOrBlank()) SyncRange.Branch(branch)
                else invalid("branch requires baseBranch only")
            "recent" -> if (supplied == 1 && count != null && count > 0) SyncRange.Recent(count)
                else invalid("recent requires a positive count only")
            else -> invalid("Choose local_changes, commits, revision_range, since_commit, branch or recent")
        }
    }

    private fun invalid(message: String): Nothing = throw SyncListException("INVALID_ARGUMENTS", message)
}

/** @requires ReadAction context */
internal fun workspaceStamp(project: Project) =
    PsiModificationTracker.getInstance(project).modificationCount to
        FileDocumentManager.getInstance().unsavedDocuments.associateWith { it.modificationStamp }
