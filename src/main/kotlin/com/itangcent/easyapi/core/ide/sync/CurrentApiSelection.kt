package com.itangcent.easyapi.core.ide.sync

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.util.PsiTreeUtil

/** Returns the method or class declaration under the caret. @requires ReadAction context */
internal fun currentApiDeclaration(file: PsiFile, offset: Int): PsiMember? {
    val leaf = file.findElementAt(offset) ?: return null
    return when (val member = enclosingMember(leaf)) {
        is PsiMethod -> member.takeUnless { it.isConstructor }
        is PsiClass -> member.takeIf {
            it.qualifiedName != null && offset < (it.lBrace?.textOffset ?: it.textRange.endOffset)
        }
        else -> null
    }
}

/** Builds stable selectors from editor offsets without falling back to the containing file. @requires ReadAction context */
internal fun currentApiSelectors(
    file: PsiFile,
    caretOffset: Int,
    selectionStart: Int,
    selectionEnd: Int
): List<ControllerApiSelector> {
    val members = if (selectionStart < selectionEnd) {
        val methods = linkedSetOf<PsiMethod>()
        var offset = selectionStart
        while (offset < selectionEnd) {
            val leaf = file.findElementAt(offset) ?: break
            val member = enclosingMember(leaf)
            if (member is PsiMethod && !member.isConstructor) methods += member
            // A method cannot contain another method addressable by a qualified class name.
            val end = if (member is PsiMethod) member.textRange.endOffset else leaf.textRange.endOffset
            offset = maxOf(offset + 1, end)
        }
        if (methods.isNotEmpty()) methods else {
            val header = currentApiDeclaration(file, selectionStart) as? PsiClass
            listOfNotNull(header?.takeIf { currentApiDeclaration(file, selectionEnd - 1) == it })
        }
    } else {
        listOfNotNull(currentApiDeclaration(file, caretOffset))
    }
    val document = file.viewProvider.document ?: return emptyList()
    return members.mapNotNull { member ->
        val line = document.getLineNumber(member.textOffset) + 1
        when (member) {
            is PsiClass -> member.qualifiedName?.let { ControllerSelector(it, line) }
            is PsiMethod -> member.containingClass?.qualifiedName?.let { owner ->
                ControllerMethodSelector(owner, member.name, member.parameterList.parameters.map { it.type.canonicalText }, line)
            }
            else -> null
        }
    }
}

/** @requires ReadAction context */
private fun enclosingMember(leaf: PsiElement): PsiMember? {
    var member = PsiTreeUtil.getParentOfType(leaf, PsiMember::class.java, false)
    while (member is PsiTypeParameter) {
        member = PsiTreeUtil.getParentOfType(member, PsiMember::class.java, true)
    }
    return member
}
