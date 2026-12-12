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

internal data class GitHistoryPreview(val choices: List<SyncControllerChoice>, val warnings: List<String>)

internal class GitHistoryCandidates(private val project: Project) {
    /** @requires Background context */
    suspend fun resolve(commits: List<CommitId>, compare: Boolean, indicator: ProgressIndicator): GitHistoryPreview {
        val (symbols, skipped) = history(commits, compare, indicator)
        val warnings = skipped.toMutableSet()
        val current = mutableSetOf<ControllerApiSelector>()
        for ((root, historical) in symbols) {
            indicator.checkCanceled()
            val selector = read {
                val classes = JavaPsiFacade.getInstance(project).findClasses(historical.className, GlobalSearchScope.projectScope(project))
                val owner = classes.singleOrNull()
                when {
                    owner == null -> null
                    ProjectLevelVcsManager.getInstance(project).getVcsRootFor(owner.containingFile.virtualFile) != root -> null
                    historical is ControllerSelector -> historical
                    historical is ControllerMethodSelector -> owner.findMethodsByName(historical.methodName, false)
                        .singleOrNull { it.erasedParameters() == historical.parameterTypeNames }
                        ?.let { method -> historical.copy(parameterTypeNames = method.parameterList.parameters.map { it.type.canonicalText }) }
                    else -> null
                }
            }
            val label = ControllerApiManifest.format(historical)
            if (selector == null) {
                warnings += "$label: missing or ambiguous workspace declaration in ${root.path}"
                continue
            }
            val line = ControllerApiManifest.format(selector)
            if (ControllerApiManifest.parse(line).errors.isNotEmpty()) {
                warnings += "$line: unsupported sync list signature"
                continue
            }
            current += selector
        }
        val selectors = current.groupBy { it.className }.values.flatMap { group ->
            group.filterIsInstance<ControllerSelector>().firstOrNull()?.let(::listOf) ?: group
        }
        val resolution = ListedApiEndpointResolver(project).resolve(selectors, indicator)
        val errors = resolution.errors.associateBy { it.selector }
        for (unmatched in selectors - resolution.matchedSelectors) {
            val reason = errors[unmatched]?.message ?: "no matching current API endpoint"
            warnings += "${ControllerApiManifest.format(unmatched)}: $reason"
        }
        indicator.checkCanceled()
        return GitHistoryPreview(syncChoicesForEndpoints(resolution.endpoints, indicator), warnings.toList())
    }

    /** @requires Background context */
    internal suspend fun history(
        commits: List<CommitId>, compare: Boolean, indicator: ProgressIndicator
    ): Pair<Set<Pair<VirtualFile, ControllerApiSelector>>, Set<String>> {
        val warnings = linkedSetOf<String>()
        val symbols = linkedSetOf<Pair<VirtualFile, ControllerApiSelector>>()
        val parser = GitHistorySymbols(project)
        suspend fun collect(root: VirtualFile, changes: Collection<Change>) {
            for (change in changes) {
                indicator.checkCanceled()
                val before = change.beforeRevision?.takeIf { it.file.name.endsWith(".java") }
                val after = change.afterRevision?.takeIf { it.file.name.endsWith(".java") }
                if (before == null && after == null) continue
                val beforeText = before?.normalizedContent()
                val afterText = after?.normalizedContent()
                val selected = read { parser.changed(before?.file?.name, beforeText, after?.file?.name, afterText, indicator) }
                if (selected.isEmpty()) warnings += "${(after ?: before)!!.file.path}: no changed Java declaration"
                selected.forEach { symbols += root to it }
            }
        }

        if (compare) {
            require(commits.size == 2 && commits.first().root == commits.last().root)
            val (a, b) = commits
            collect(a.root, GitChangeUtils.getDiff(project, a.root, a.hash.asString(), b.hash.asString(), null))
        } else {
            val provider = GitLogProvider(project)
            for ((root, group) in commits.groupBy { it.root }) {
                val hashes = group.map { it.hash.asString() }.distinct()
                val details = mutableMapOf<String, VcsFullCommitDetails>()
                provider.readFullDetails(root, hashes) { details[it.id.asString()] = it }
                check(details.keys == hashes.toSet()) { "Incomplete Git history for ${root.path}" }
                for (hash in hashes) {
                    indicator.checkCanceled()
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
