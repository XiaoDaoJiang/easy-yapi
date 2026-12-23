package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.VcsFullCommitDetails
import com.itangcent.easyapi.core.internal.threading.read
import git4idea.changes.GitChangeUtils
import git4idea.log.GitLogProvider
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler

internal data class SkippedItem(val reason: SkipReason, val target: String, val detail: String)

internal data class GitHistoryPreview(val choices: List<SyncControllerChoice>, val warnings: List<SkippedItem>)

private const val HISTORY_END = 0.50
private const val MATCHING_END = 0.70
private const val SCANNING_END = 0.95

/** ApiScanner reports a separate 0..1 fraction and may start classes out of order. */
private class GitScanProgress(private val parent: ProgressIndicator) : ProgressIndicator by parent {
    private var highest = 0.0

    @Synchronized
    override fun setFraction(fraction: Double) {
        if (fraction <= highest) return
        highest = fraction
        parent.fraction = MATCHING_END + fraction * (SCANNING_END - MATCHING_END)
    }

    override fun setText(text: String?) {
        parent.text = "Scanning APIs · ${text.orEmpty()}"
    }
}

internal class GitHistoryCandidates(private val project: Project) {
    /** @requires Background context */
    suspend fun resolve(commits: List<CommitId>, compare: Boolean, indicator: ProgressIndicator): GitHistoryPreview {
        val (symbols, skipped) = history(commits, compare, indicator)
        val warnings = skipped.toMutableSet()
        val current = mutableSetOf<ControllerApiSelector>()
        val groups = symbols.groupBy({ (root, selector) -> root to selector.className }, { it.second })
        val rootPaths = read { commits.map { it.root }.distinct().associateWith { it.path } }
        for ((index, entry) in groups.entries.withIndex()) {
            indicator.checkCanceled()
            val (root, className) = entry.key
            indicator.text = "Matching class ${index + 1}/${groups.size} · $className"
            val matches = read {
                val classes = JavaPsiFacade.getInstance(project).findClasses(className, GlobalSearchScope.projectScope(project))
                val owner = classes.singleOrNull()?.takeIf {
                    ProjectLevelVcsManager.getInstance(project).getVcsRootFor(it.containingFile.virtualFile) == root
                }
                entry.value.mapNotNull { historical ->
                    indicator.checkCanceled()
                    val methods = if (owner != null && historical is ControllerMethodSelector)
                        owner.findMethodsByName(historical.methodName, false) else emptyArray()
                    val match = when {
                        owner == null -> null
                        historical is ControllerSelector -> historical
                        historical is ControllerMethodSelector -> methods
                            .singleOrNull { it.erasedParameters() == historical.parameterTypeNames }
                            ?.let { method -> historical.copy(parameterTypeNames = method.parameterList.parameters.map { it.type.canonicalText }) }
                        else -> null
                    }
                    if (match == null) {
                        val (reason, detail) = when {
                            classes.size > 1 -> SkipReason.SIGNATURE_MISMATCH to "Multiple classes with this name"
                            owner == null -> SkipReason.NOT_FOUND to "Class not found"
                            methods.isEmpty() -> SkipReason.NOT_FOUND to "Method not found"
                            else -> SkipReason.SIGNATURE_MISMATCH to "No unique match for these parameters"
                        }
                        warnings += SkippedItem(reason, ControllerApiManifest.format(historical),
                            "$detail in ${rootPaths.getValue(root)}")
                    }
                    match
                }
            }
            for (selector in matches) {
                val line = ControllerApiManifest.format(selector)
                if (ControllerApiManifest.parse(line).errors.isNotEmpty()) {
                    warnings += SkippedItem(SkipReason.UNSUPPORTED, line, "unsupported sync list signature")
                    continue
                }
                current += selector
            }
            indicator.fraction = HISTORY_END + (MATCHING_END - HISTORY_END) * (index + 1) / groups.size
        }
        val selectors = current.groupBy { it.className }.values.flatMap { group ->
            group.filterIsInstance<ControllerSelector>().firstOrNull()?.let(::listOf) ?: group
        }
        indicator.checkCanceled()
        indicator.fraction = MATCHING_END
        val resolution = ListedApiEndpointResolver(project).resolve(selectors, GitScanProgress(indicator))
        indicator.text = "Preparing preview · ${resolution.endpoints.size} endpoints"
        indicator.fraction = SCANNING_END
        val errors = resolution.errors.associateBy { it.selector }
        for (unmatched in selectors - resolution.matchedSelectors) {
            val error = errors[unmatched]
            warnings += SkippedItem(error?.reason ?: SkipReason.NO_MAPPING, ControllerApiManifest.format(unmatched),
                error?.detail ?: "no matching current API endpoint")
        }
        indicator.checkCanceled()
        return GitHistoryPreview(syncChoicesForEndpoints(resolution.endpoints, indicator), warnings.toList())
    }

    /** @requires Background context */
    internal suspend fun history(
        commits: List<CommitId>, compare: Boolean, indicator: ProgressIndicator
    ): Pair<Set<Pair<VirtualFile, ControllerApiSelector>>, Set<SkippedItem>> {
        val warnings = linkedSetOf<SkippedItem>()
        val symbols = linkedSetOf<Pair<VirtualFile, ControllerApiSelector>>()
        val parser = GitHistorySymbols(project)
        indicator.checkCanceled()
        indicator.text = "Reading Git changes..."
        indicator.isIndeterminate = false
        indicator.fraction = 0.0
        val total = if (compare) 1 else commits.distinct().size
        var completed = 0
        suspend fun collect(root: VirtualFile, changes: Collection<Change>) {
            val files = changes.mapNotNull { change ->
                indicator.checkCanceled()
                val before = change.beforeRevision?.takeIf { it.file.name.endsWith(".java") }
                val after = change.afterRevision?.takeIf { it.file.name.endsWith(".java") }
                if (before == null && after == null) null else before to after
            }
            val prefix = if (total > 1) "Commit ${completed + 1}/$total · " else ""
            for ((index, revisions) in files.withIndex()) {
                indicator.checkCanceled()
                val (before, after) = revisions
                val file = checkNotNull(after ?: before).file
                indicator.text = "${prefix}Java file ${index + 1}/${files.size} · ${file.name}"
                indicator.checkCanceled()
                val beforeText = before?.normalizedContent()
                indicator.checkCanceled()
                val afterText = after?.normalizedContent()
                indicator.checkCanceled()
                val selected = read { parser.changed(before?.file?.name, beforeText, after?.file?.name, afterText, indicator) }
                if (selected.isEmpty()) warnings += SkippedItem(SkipReason.UNCHANGED, file.path, "no changed Java declaration")
                selected.forEach { symbols += root to it }
                indicator.fraction = HISTORY_END * (completed + (index + 1.0) / files.size) / total
            }
            completed++
            if (files.isEmpty()) indicator.fraction = HISTORY_END * completed / total
        }

        if (compare) {
            require(commits.size == 2 && commits.first().root == commits.last().root)
            val (a, b) = commits
            collect(a.root, GitChangeUtils.getDiff(project, a.root, a.hash.asString(), b.hash.asString(), null))
        } else {
            val provider = GitLogProvider(project)
            for ((root, group) in commits.groupBy { it.root }) {
                indicator.checkCanceled()
                val hashes = group.map { it.hash.asString() }.distinct()
                val details = mutableMapOf<String, VcsFullCommitDetails>()
                provider.readFullDetails(root, hashes) { details[it.id.asString()] = it }
                if (details.keys != hashes.toSet()) error("Incomplete Git history for ${read { root.path }}")
                for (hash in hashes) {
                    indicator.checkCanceled()
                    indicator.text = "Reading commit ${completed + 1}/$total · ${hash.take(8)}"
                    val commit = details.getValue(hash)
                    // An explicit two-tree diff also surfaces a missing parent as a Git error.
                    val changes = commit.parents.firstOrNull()?.let { parent ->
                        GitChangeUtils.getDiff(project, root, parent.asString(), hash, null)
                    } ?: run {
                        // Git log hides parents at shallow boundaries, the stored commit object retains them.
                        val raw = GitLineHandler(project, root, GitCommand.CAT_FILE).apply { addParameters("-p", hash) }
                        val headers = Git.getInstance().runCommand(raw).getOutputOrThrow().lineSequence()
                            .takeWhile { it.isNotEmpty() }
                        check(headers.none { it.startsWith("parent ") }) { "First parent unavailable for $hash" }
                        commit.changes
                    }
                    collect(root, changes)
                }
            }
        }

        return symbols to warnings
    }

    private fun ContentRevision.normalizedContent(): String =
        StringUtil.convertLineSeparators(checkNotNull(content) { "Cannot read ${file.path} at ${revisionNumber.asString()}" })
}
