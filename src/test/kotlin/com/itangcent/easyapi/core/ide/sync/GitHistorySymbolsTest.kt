package com.itangcent.easyapi.core.ide.sync

import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase

class GitHistorySymbolsTest : EasyApiLightCodeInsightFixtureTestCase() {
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
