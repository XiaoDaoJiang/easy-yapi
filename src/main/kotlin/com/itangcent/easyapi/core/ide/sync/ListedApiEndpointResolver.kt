package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.itangcent.easyapi.core.dashboard.ApiScanner
import com.itangcent.easyapi.core.export.ApiEndpoint
import com.itangcent.easyapi.core.export.recognizer.CompositeApiClassRecognizer
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.core.logging.console
import com.itangcent.easyapi.core.psi.type.ResolvedType
import com.itangcent.easyapi.core.psi.type.areMethodsRelated

internal enum class SkipReason(val label: String, val needsReview: Boolean = true) {
    NOT_FOUND("Class or method not found"),
    SIGNATURE_MISMATCH("Multiple matches or different parameters"),
    UNSUPPORTED("Cannot add to the sync list"),
    NO_MAPPING("No matching API"),
    NOT_CONTROLLER("Not a controller", false),
    UNCHANGED("No class or method changes", false)
}

internal data class ListedApiResolutionError(
    val detail: String,
    val selector: ControllerApiSelector,
    val reason: SkipReason
) {
    val message: String get() = "line ${selector.lineNumber}: $detail"
}

internal data class ListedApiResolution(
    val endpoints: List<ApiEndpoint>,
    val errors: List<ListedApiResolutionError>,
    val matchedSelectors: Set<ControllerApiSelector> = emptySet()
)

/** Finds a signature in the controller first, then among its inherited methods.
 * @requires ReadAction context
 */
internal fun findExactManifestMethod(
    owner: PsiClass,
    methodName: String,
    parameterTypes: List<String>
): PsiMethod? {
    val declared = owner.findMethodsByName(methodName, false).filter { method ->
        method.parameterList.parameters.map { it.type.canonicalText } == parameterTypes
    }
    if (declared.isNotEmpty()) return declared.singleOrNull()
    val inherited = owner.findMethodsByName(methodName, true).distinct().filter { method ->
        method.parameterList.parameters.map { it.type.canonicalText } == parameterTypes
    }
    if (inherited.size <= 1) return inherited.singleOrNull()
    // Use the same most-specific declaration as the framework exporters.
    return ResolvedType.ClassType(owner, emptyList()).suitableMethods()
        .map { it.psiMethod }.singleOrNull { it in inherited }
}

internal class ListedApiEndpointResolver(private val project: Project) {

    private val console = project.console

    suspend fun resolve(
        selectors: List<ControllerApiSelector>,
        indicator: ProgressIndicator? = null
    ): ListedApiResolution {
        val errors = mutableListOf<ListedApiResolutionError>()
        val resolvedControllers = resolveControllers(selectors, errors, indicator)
        if (resolvedControllers.isEmpty()) {
            console.info("Listed API resolution: controllers=0, skipped=${errors.size}")
            return ListedApiResolution(emptyList(), errors)
        }

        indicator?.text = "Loading ${resolvedControllers.size} controllers..."
        val classes = resolvedControllers.map { it.psiClass }
        val scanned = ApiScanner.getInstance(project).scanClasses(classes, indicator).toList()
        val controllersByClass = resolvedControllers.associateBy { it.psiClass }
        val endpoints = mutableListOf<ApiEndpoint>()
        val matchedMethods = mutableSetOf<PsiMethod>()
        val matchedSelectors = mutableSetOf<ControllerApiSelector>()

        for (endpoint in scanned) {
            val controller = endpoint.sourceClass?.let(controllersByClass::get) ?: continue
            if (controller.wildcard != null) {
                matchedSelectors += controller.wildcard
                endpoints += endpoint
                continue
            }

            val sourceMethod = endpoint.sourceMethod ?: continue
            for (resolved in controller.methods) {
                if (areMethodsRelated(sourceMethod, resolved.method)) {
                    endpoints += endpoint
                    matchedMethods += resolved.method
                    matchedSelectors += resolved.selector
                    break
                }
            }
        }

        resolvedControllers
            .asSequence()
            .flatMap { it.methods.asSequence() }
            .filterNot { it.method in matchedMethods }
            .forEach { resolved ->
                errors += error(
                    resolved.selector,
                    SkipReason.NO_MAPPING,
                    "method '${resolved.selector.methodName}' does not produce an API endpoint"
                )
            }

        console.info(
            "Listed API resolution: controllers=${resolvedControllers.size}, " +
                "skipped=${errors.size}, endpoints=${endpoints.size}"
        )
        return ListedApiResolution(endpoints, errors, matchedSelectors)
    }

    private suspend fun resolveControllers(
        selectors: List<ControllerApiSelector>,
        errors: MutableList<ListedApiResolutionError>,
        indicator: ProgressIndicator?
    ): List<ResolvedController> {
        val javaPsiFacade = JavaPsiFacade.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)
        val recognizer = CompositeApiClassRecognizer.getInstance(project)
        val resolvedControllers = mutableListOf<ResolvedController>()

        val groups = selectors.groupBy { it.className }.values
        for ((index, group) in groups.withIndex()) {
            indicator?.checkCanceled()
            val className = group.first().className
            indicator?.text = "Checking class ${index + 1}/${groups.size} · $className"
            val resolved = read {
                val psiClass = javaPsiFacade.findClass(className, scope)
                if (psiClass == null) {
                    group.forEach { errors += error(it, SkipReason.NOT_FOUND, "class '$className' was not found") }
                    return@read null
                }
                if (!recognizer.isApiClass(psiClass)) {
                    group.forEach { errors += error(it, SkipReason.NOT_CONTROLLER, "class '$className' is not an API controller") }
                    return@read null
                }
                group.filterIsInstance<ControllerSelector>().firstOrNull()?.let { wildcard ->
                    return@read ResolvedController(psiClass, wildcard, emptyList())
                }

                val methods = group
                    .filterIsInstance<ControllerMethodSelector>()
                    .mapNotNull { resolveMethod(psiClass, it, errors) }
                if (methods.isEmpty()) null else ResolvedController(psiClass, wildcard = null, methods)
            }
            if (resolved != null) resolvedControllers += resolved
        }

        return resolvedControllers
    }

    /** @requires ReadAction context */
    private fun resolveMethod(
        psiClass: PsiClass,
        selector: ControllerMethodSelector,
        errors: MutableList<ListedApiResolutionError>
    ): ResolvedMethod? {
        val method = if (selector.parameterTypeNames == null) {
            val namedMethods = psiClass.findMethodsByName(selector.methodName, false)
            namedMethods.singleOrNull() ?: run {
                errors += methodError(selector, namedMethods.isEmpty(), "is overloaded; specify parameter types")
                return null
            }
        } else {
            findExactManifestMethod(psiClass, selector.methodName, selector.parameterTypeNames) ?: run {
                val missing = psiClass.findMethodsByName(selector.methodName, true).isEmpty()
                errors += methodError(selector, missing, "has no matching parameter signature")
                return null
            }
        }

        return ResolvedMethod(selector, method)
    }

    private fun methodError(selector: ControllerMethodSelector, missing: Boolean, mismatch: String): ListedApiResolutionError {
        val method = "method '${selector.methodName}'"
        return if (missing) error(selector, SkipReason.NOT_FOUND, "$method was not found")
            else error(selector, SkipReason.SIGNATURE_MISMATCH, "$method $mismatch")
    }

    private fun error(selector: ControllerApiSelector, reason: SkipReason, message: String) =
        ListedApiResolutionError(message, selector, reason)

    private data class ResolvedController(
        val psiClass: PsiClass,
        val wildcard: ControllerSelector?,
        val methods: List<ResolvedMethod>
    )

    private data class ResolvedMethod(
        val selector: ControllerMethodSelector,
        val method: PsiMethod
    )
}
