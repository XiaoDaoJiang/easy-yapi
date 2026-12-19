package com.itangcent.easyapi.core.ide.sync

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.TypeConversionUtil

/** Locates changes in historical PSI. Only the workspace lookup can establish an API match. */
internal class GitHistorySymbols(private val project: Project) {
    private val diff = ChangedApiCandidateResolver(project)

    /** @requires ReadAction context */
    fun changed(
        beforeName: String?, before: String?, afterName: String?, after: String?,
        indicator: ProgressIndicator = EmptyProgressIndicator()
    ): Set<ControllerApiSelector> {
        fun parse(name: String?, text: String?) = if (name == null || text == null) null else
            PsiFileFactory.getInstance(project).createFileFromText(name, JavaFileType.INSTANCE, text) as PsiJavaFile

        val old = parse(beforeName, before)
        val new = parse(afterName, after)
        if (old == null || new == null) {
            return (old ?: new)?.classes.orEmpty().flatMap { it.declarations() }.mapNotNull { it.qualifiedName }
                .map { ControllerSelector(it, 1) }.toSet()
        }
        val packageChanged = old.packageName != new.packageName
        val importsChanged = old.importList?.text != new.importList?.text
        fun signatures(file: PsiJavaFile) = file.classes.flatMap { it.declarations() }.associate { owner ->
            owner.qualifiedName to owner.methods.map { method ->
                Triple(method.name, method.parameterList.parameters.map { it.type.canonicalText }, method.returnType?.canonicalText)
            }.toSet()
        }
        val ranges = diff.sourceDiffs(old.text, new.text, old, new, indicator)
        return buildSet {
            fun collect(file: PsiJavaFile, other: PsiJavaFile, changed: List<TextRange>) {
                val otherSignatures = if (importsChanged) signatures(other) else emptyMap()
                for (owner in file.classes.flatMap { it.declarations() }) {
                    val name = owner.qualifiedName ?: continue
                    if (packageChanged || diff.classHeaderIntersects(owner, changed)) {
                        add(ControllerSelector(name, 1))
                    } else {
                        owner.methods.filter { method ->
                            val range = method.textRange ?: return@filter false
                            changed.any(range::intersects) || importsChanged &&
                                Triple(method.name, method.parameterList.parameters.map { it.type.canonicalText },
                                    method.returnType?.canonicalText) !in otherSignatures[name].orEmpty()
                        }
                            .forEach { add(ControllerMethodSelector(name, it.name, it.erasedParameters(), 1)) }
                    }
                }
            }
            collect(old, new, ranges.mapNotNull { it.beforeRange })
            collect(new, old, ranges.mapNotNull { it.currentRange })
        }
    }

    private fun PsiClass.declarations(): List<PsiClass> = listOf(this) + innerClasses.flatMap { it.declarations() }

}

/** @requires ReadAction context */
internal fun PsiMethod.erasedParameters() =
    parameterList.parameters.map { parameter ->
        TypeConversionUtil.erasure(parameter.type).canonicalText.replace("...", "[]")
    }
