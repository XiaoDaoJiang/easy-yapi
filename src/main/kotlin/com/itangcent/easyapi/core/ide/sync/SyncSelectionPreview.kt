package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.itangcent.easyapi.core.export.ApiEndpoint
import com.itangcent.easyapi.core.export.recognizer.CompositeApiClassRecognizer
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.logging.console
import com.itangcent.easyapi.core.psi.type.areMethodsRelated
import com.itangcent.easyapi.core.util.FileType

/** [whole] is available only if the invocation selected the entire controller. */
internal data class SyncControllerChoice(
    val whole: ControllerSelector?,
    val methods: List<SyncMethodChoice>,
    val className: String
)

/** A null selector means these routes can only be represented by the controller wildcard. */
internal data class SyncMethodChoice(val selector: ControllerMethodSelector?, val endpoints: List<ApiEndpoint>)

/** Returns the visible signatures that a name-only manifest entry can resolve without ambiguity.
 * @requires ReadAction context
 */
internal fun existingMethodAliases(
    project: Project,
    choices: List<SyncControllerChoice>
): Map<Pair<String, String>, ControllerMethodSelector> = buildMap {
    val facade = JavaPsiFacade.getInstance(project)
    val scope = GlobalSearchScope.projectScope(project)
    for (choice in choices) {
        val owner = facade.findClass(choice.className, scope) ?: continue
        for (selector in choice.methods.mapNotNull { it.selector }.distinctBy { it.methodName }) {
            val unique = owner.findMethodsByName(selector.methodName, false).singleOrNull() ?: continue
            if (unique.parameterList.parameters.map { it.type.canonicalText } == selector.parameterTypeNames) {
                put(choice.className to selector.methodName, selector)
            }
        }
    }
}

/** Collects controllers under the Project view selection, excluding libraries and excluded folders. */
internal suspend fun collectProjectSyncSelectors(
    project: Project,
    roots: List<VirtualFile>,
    indicator: ProgressIndicator
): List<ControllerApiSelector> {
    val rootManager = ProjectRootManager.getInstance(project)
    val fileIndex = rootManager.fileIndex
    val pending = ArrayDeque(read {
        roots.flatMap { root ->
            when {
                !root.isValid || fileIndex.isExcluded(root) -> emptyList()
                fileIndex.isInContent(root) -> listOf(root)
                root.isDirectory -> rootManager.contentRoots.filter { VfsUtilCore.isAncestor(root, it, false) }
                else -> emptyList()
            }
        }
    })
    val psiManager = PsiManager.getInstance(project)
    val facade = JavaPsiFacade.getInstance(project)
    val scope = GlobalSearchScope.projectScope(project)
    val recognizer = CompositeApiClassRecognizer.getInstance(project)
    val seen = HashSet<VirtualFile>()
    val controllers = linkedSetOf<ControllerSelector>()
    while (pending.isNotEmpty()) {
        indicator.checkCanceled()
        val file = pending.removeLast()
        if (!seen.add(file)) continue
        val members = ArrayDeque<PsiClass>()
        read {
            if (!file.isValid || !fileIndex.isInContent(file)) return@read
            if (file.isDirectory) {
                if (!file.`is`(VFileProperty.SYMLINK)) pending.addAll(file.children)
                return@read
            }
            if (!FileType.acceptable(file.name)) return@read
            val owner = psiManager.findFile(file) as? PsiClassOwner ?: return@read
            members.addAll(owner.classes)
        }
        while (members.isNotEmpty()) {
            indicator.checkCanceled()
            val cls = members.removeLast()
            val name = read {
                if (!cls.isValid || cls.containingFile?.virtualFile != file) return@read null
                members.addAll(cls.innerClasses)
                // The manifest resolves an FQN in project scope. Never substitute another module's class.
                cls.qualifiedName?.takeIf { facade.findClass(it, scope) == cls }
            }
            if (name == null || !recognizer.isApiClass(cls)) continue
            val selector = ControllerSelector(name, 1)
            if (selector.isRepresentable()) controllers += selector
        }
    }
    return controllers.sortedBy { it.className }
}

/** Resolves once using the same scanner and matching rules used when exporting the saved list. */
internal suspend fun resolveSyncChoices(
    project: Project,
    selectors: List<ControllerApiSelector>,
    indicator: ProgressIndicator
): List<SyncControllerChoice> {
    val resolution = ListedApiEndpointResolver(project).resolve(selectors, indicator)
    resolution.errors.forEach { project.console.warn(it.message) }
    val matched = resolution.matchedSelectors.groupBy { it.className }
    return resolution.endpoints.groupBy { it.sourceClass }.mapNotNull { (owner, endpoints) ->
        indicator.checkCanceled()
        if (owner == null) return@mapNotNull null
        val name = read { owner.qualifiedName } ?: return@mapNotNull null
        val targets = matched[name].orEmpty()
        val whole = targets.filterIsInstance<ControllerSelector>().singleOrNull()
        val methods = linkedMapOf<ControllerMethodSelector?, MutableList<ApiEndpoint>>()
        for ((source, routes) in endpoints.groupBy { it.sourceMethod }) {
            indicator.checkCanceled()
            val method = if (source != null) read { declaredSelector(owner, name, source) } else null
            // A method-only invocation can never add a wildcard for an inherited or synthetic route.
            if (method != null || whole != null) methods.getOrPut(method) { mutableListOf() }.addAll(routes)
        }
        if (methods.isEmpty()) null else SyncControllerChoice(
            whole, methods.map { (method, routes) -> SyncMethodChoice(method, routes) }, name
        )
    }.sortedBy { it.className }
}

/** @requires ReadAction context */
private suspend fun declaredSelector(owner: PsiClass, name: String, source: PsiMethod): ControllerMethodSelector? {
    val declared = owner.findMethodsByName(source.name, false)
    val method = declared.singleOrNull { areMethodsRelated(it, source) } ?: return null
    val parameters = method.parameterList.parameters.map { it.type.canonicalText }
    return ControllerMethodSelector(name, method.name, parameters, 1).takeIf { it.isRepresentable() }
}

private fun ControllerApiSelector.isRepresentable(): Boolean =
    ControllerApiManifest.parse(ControllerApiManifest.format(this)).errors.isEmpty()
