package com.itangcent.easyapi.core.ide.sync

import com.intellij.psi.PsiFile
import com.itangcent.easyapi.core.dashboard.ApiScanner
import com.itangcent.easyapi.core.export.HttpMetadata
import com.itangcent.easyapi.core.ide.support.SelectionScope
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase

class CurrentApiSelectorsTest : EasyApiLightCodeInsightFixtureTestCase() {

    private lateinit var file: PsiFile

    override fun setUp() {
        super.setUp()
        loadJDKClass("java.lang.String")
        loadFile("spring/GetMapping.java")
        loadFile("spring/RequestMapping.java")
        loadFile("spring/RestController.java")
        file = loadFile("api/CaretSyncController.java")
    }

    fun testClassNameAndMappingAnnotationSelectWholeController() {
        for (marker in listOf("CaretSyncController", "@RestController")) {
            assertEquals(listOf("example.CaretSyncController#*"), at(marker).map(ControllerApiManifest::format))
        }
    }

    fun testMethodAnnotationAndBodySelectOnlyThatOverload() {
        for (marker in listOf("/by-name", "return name")) {
            assertEquals(
                listOf("example.CaretSyncController#find(java.lang.String)"),
                at(marker).map(ControllerApiManifest::format)
            )
        }
    }

    fun testFieldImportAndEndOfFileDoNotSelectTheController() {
        for (marker in listOf("defaultId = 0", "import org")) {
            assertTrue("Unexpected API target at '$marker'", at(marker).isEmpty())
        }
        val eof = file.textLength
        assertTrue(readSync { currentApiSelectors(file, eof, eof, eof) }.isEmpty())
    }

    fun testRangeAcrossOverloadsRoundTripsToTheSameRoutesAsDirectExport() = runTest {
        val start = file.text.indexOf("return id;")
        val end = file.text.indexOf("return name;") + "return name;".length
        val candidates = readSync { currentApiSelectors(file, end, start, end) }
        val resolver = ListedApiEndpointResolver(project)
        val controller = waitForClass("example.CaretSyncController")
        val matched = resolver.resolve(candidates).matchedSelectors
        val lines = candidates.filter { it in matched }.map(ControllerApiManifest::format)
        assertEquals(
            listOf("example.CaretSyncController#find(int)", "example.CaretSyncController#find(java.lang.String)"),
            lines
        )
        val parsed = ControllerApiManifest.parse(lines.joinToString("\n"))
        assertTrue(parsed.errors.isEmpty())
        val listed = resolver.resolve(parsed.selectors)
        val methods = readSync { controller.findMethodsByName("find", false).toList() }
        val direct = ApiScanner.getInstance(project).scanSelection(SelectionScope(methods))
        val expected = setOf("GET /by-id", "GET /by-name")
        assertEquals(expected, direct.map { (it.metadata as HttpMetadata).run { "${method.name} $path" } }.toSet())
        assertEquals(expected, listed.endpoints.map { (it.metadata as HttpMetadata).run { "${method.name} $path" } }.toSet())
        assertTrue(listed.errors.isEmpty())
    }

    private fun at(marker: String): List<ControllerApiSelector> = readSync {
        val offset = file.text.indexOf(marker)
        check(offset >= 0) { "Missing fixture marker '$marker'" }
        currentApiSelectors(file, offset, offset, offset)
    }
}
