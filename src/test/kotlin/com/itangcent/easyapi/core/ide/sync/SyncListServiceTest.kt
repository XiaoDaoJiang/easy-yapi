package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.testFramework.replaceService
import com.itangcent.easyapi.core.export.ExternalChangeSync
import com.itangcent.easyapi.core.export.FakeExternalChangeSync
import com.itangcent.easyapi.core.export.SyncOutcome
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files

class SyncListServiceTest : EasyApiLightCodeInsightFixtureTestCase() {

    fun testLocalChangesWaitsForUntrackedControllerAndAppendsOnlyOnce() = runTest {
        project.replaceService(ExternalChangeSync::class.java, FakeExternalChangeSync(), testRootDisposable)
        loadFile("spring/RequestMapping.java")
        loadFile("spring/GetMapping.java")
        loadFile("spring/RestController.java")
        val file = myFixture.addFileToProject("demo/NewController.java", """
            package demo;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            @RestController public class NewController {
                @GetMapping("/new") public int get() { return 1; }
            }
        """.trimIndent())
        waitForClass("demo.NewController")
        val source = mock<FilePath> {
            on { name } doReturn "NewController.java"
            on { path } doReturn file.virtualFile.path
            on { virtualFile } doReturn file.virtualFile
        }
        val manager = mock<ChangeListManager>()
        var refreshed = false
        whenever(manager.unversionedFilesPaths).thenAnswer { if (refreshed) listOf(source) else emptyList<FilePath>() }
        doAnswer {
            refreshed = true
            it.getArgument<Runnable>(1).run()
        }.whenever(manager).invokeAfterUpdate(eq(false), any<Runnable>())
        project.replaceService(ChangeListManager::class.java, manager, testRootDisposable)
        val dir = Files.createTempDirectory("sync-local")
        try {
            val manifest = dir.resolve("sync-apis.txt")
            val service = SyncListService(project, manifest)
            val preview = service.execute("local_changes")
            assertEquals("demo.NewController#get()", preview.items.single().selector)
            assertFalse(Files.exists(manifest))
            assertEquals(1, service.execute("local_changes", "append").summary.added)
            assertEquals(0, service.execute("local_changes", "append").summary.added)
            assertEquals(listOf("demo.NewController#get()"), Files.readAllLines(manifest))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun testInvalidArgumentsNeverReachWorkspaceSync() = runTest {
        val sync = FakeExternalChangeSync()
        project.replaceService(ExternalChangeSync::class.java, sync, testRootDisposable)
        val service = SyncListService(project)
        suspend fun invalid(call: suspend () -> Unit) {
            val failure = runCatching { call() }.exceptionOrNull()
            assertEquals("INVALID_ARGUMENTS", (failure as SyncListException).code)
        }
        invalid { service.execute("local_changes", "replace") }
        invalid { service.execute("local_changes", count = 1) }
        invalid { service.execute("recent", count = 0) }
        invalid { service.execute("commits", commits = emptyList()) }
        invalid { service.execute("commits", commits = listOf("--help")) }
        invalid { service.execute("revision_range", from = "1234567") }
        invalid { service.execute("branch", baseBranch = "") }
        invalid { service.execute("branch", baseBranch = "main", selectors = listOf("Api#test()")) }
        invalid { service.execute("local_changes", "append", selectors = emptyList()) }
        assertTrue(sync.requests.isEmpty())
    }

    fun testUnsavedManifestStopsAppend() = runTest {
        val sync = FakeExternalChangeSync(SyncOutcome.UnsavedInIde(listOf("sync-apis.txt")))
        project.replaceService(ExternalChangeSync::class.java, sync, testRootDisposable)
        val failure = runCatching { SyncListService(project).execute("local_changes", "append") }.exceptionOrNull()
        assertEquals("UNSAVED_IN_IDE", (failure as SyncListException).code)
    }

    fun testLocalChangesRejectsMalformedManifestWithoutWriting() = runTest {
        project.replaceService(ExternalChangeSync::class.java, FakeExternalChangeSync(), testRootDisposable)
        val manifest = Files.createTempFile("sync-list", ".txt")
        try {
            Files.writeString(manifest, "invalid selector")
            val failure = runCatching { SyncListService(project, manifest).execute("local_changes", "append") }
                .exceptionOrNull()
            assertEquals("INVALID_MANIFEST", (failure as SyncListException).code)
            assertEquals("invalid selector", Files.readString(manifest))
        } finally {
            Files.deleteIfExists(manifest)
        }
    }
}
