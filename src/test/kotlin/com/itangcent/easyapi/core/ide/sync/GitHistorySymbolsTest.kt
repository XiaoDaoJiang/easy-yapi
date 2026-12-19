package com.itangcent.easyapi.core.ide.sync

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.psi.impl.light.LightMethodBuilder
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase

internal class GeneratedMethodProvider(private val className: String) : PsiAugmentProvider() {
    var augmented = false
        private set

    override fun <T : PsiElement> getAugments(element: PsiElement, type: Class<T>, nameHint: String?): List<T> {
        if (element !is PsiClass || element.name != className || type != PsiMethod::class.java) return emptyList()
        if (nameHint != null && nameHint != "generated") return emptyList()
        augmented = true
        return listOf(type.cast(LightMethodBuilder(element.manager, "generated").setContainingClass(element)))
    }
}

class GitHistorySymbolsTest : EasyApiLightCodeInsightFixtureTestCase() {
    fun testChangedSourceMethodSurvivesGeneratedMethodWithoutRange() = runTest {
        val provider = GeneratedMethodProvider("Api")
        PsiAugmentProvider.EP_NAME.point.registerExtension(provider, testRootDisposable)
        val before = "class Api {\n int changed() { return 1; }\n void untouched() {}\n}"
        val after = before.replace("return 1", "return 2")
        val symbols = read { GitHistorySymbols(project).changed("Api.java", before, "Api.java", after) }
        assertTrue(provider.augmented)
        assertEquals(setOf("Api#changed()"), symbols.map(ControllerApiManifest::format).toSet())
    }

    fun testHistoricalSidesKeepDeletedMethodAndIgnoreUnchangedOverload() = runTest {
        val before = """
            package example;
            public class Api {
                void update(int id) { oldCall(); }
                void update(String id) { }
                void deleted() { }
            }
        """.trimIndent()
        val after = before.replace("oldCall()", "newCall()").replace("    void deleted() { }\n", "")
        val symbols = read { GitHistorySymbols(project).changed("Api.java", before, "Api.java", after) }
        assertEquals(setOf("example.Api#update(int)", "example.Api#deleted()"),
            symbols.map(ControllerApiManifest::format).toSet())
    }

    fun testImportOnlyChangeAndNestedController() = runTest {
        loadFile("alpha/Input.java", "package alpha; public class Input {}")
        loadFile("beta/Input.java", "package beta; public class Input {}")
        val before = "package demo; import alpha.Input; class Outer { static class Api { void send(Input in) {} } }"
        val after = before.replace("alpha.Input", "beta.Input")
        val symbols = read { GitHistorySymbols(project).changed("Outer.java", before, "Outer.java", after) }
        assertEquals(setOf("demo.Outer.Api#send(alpha.Input)", "demo.Outer.Api#send(beta.Input)"),
            symbols.map(ControllerApiManifest::format).toSet())
    }
}
