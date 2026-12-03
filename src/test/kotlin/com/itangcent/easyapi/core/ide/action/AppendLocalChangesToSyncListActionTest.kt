package com.itangcent.easyapi.core.ide.action

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.runInEdtAndWait
import com.itangcent.easyapi.core.ide.sync.ChangedApiCandidate
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class AppendLocalChangesToSyncListActionTest : EasyApiLightCodeInsightFixtureTestCase() {

    private lateinit var action: AppendLocalChangesToSyncListAction

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        runInEdtAndWait { super.setUp() }
        action = AppendLocalChangesToSyncListAction()
    }

    override fun tearDown() = runInEdtAndWait { super.tearDown() }

    fun testActionUsesBackgroundUpdateThread() {
        assertEquals(
            "Action update should run on a background thread",
            com.intellij.openapi.actionSystem.ActionUpdateThread.BGT,
            action.actionUpdateThread
        )
    }

    fun testActionEnablesOnlyWithProject() {
        val withProject = eventWithProject(project)
        val withoutProject = eventWithProject(null)

        action.update(withProject)
        action.update(withoutProject)

        assertTrue("Action should be enabled when a project exists", withProject.presentation.isEnabled)
        assertFalse("Action should be disabled without a project", withoutProject.presentation.isEnabled)
    }

    fun testActionPerformedReturnsWithoutProject() {
        action.actionPerformed(eventWithProject(null))
    }

    fun testManifestUsesDedicatedSyncDirectory() {
        assertEquals(
            "Manifest should not be loaded as a top-level EasyApi rule file",
            Path.of("project", ".easyapi", "sync", "sync-apis.txt"),
            action.manifestPath("project")
        )
    }

    fun testActionIsRegisteredInPluginXml() {
        assertTrue(
            "Append Local Changes action should be registered",
            ActionManager.getInstance().getAction(ACTION_ID) is AppendLocalChangesToSyncListAction
        )
    }

    fun testRefreshShowsAppendedSelectorsInOpenManifest() {
        val path = Files.createTempFile("easyapi-sync-", "-sync-apis.txt")
        try {
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)!!
            val document = readSync { FileDocumentManager.getInstance().getDocument(file) }!!
            assertEquals("The editor has loaded the empty manifest", "", readSync { document.text })

            val oldTime = Files.getLastModifiedTime(path).toMillis()
            val candidate = ChangedApiCandidate(ControllerSelector("example.UserController", 1), "Controller added")
            val result = ControllerApiManifest.append(path, listOf(candidate))
            assertTrue("The selector was written to disk", result.written)
            Files.setLastModifiedTime(path, FileTime.fromMillis(oldTime + 2_000))

            runBlocking { action.refreshManifest(path) }

            assertEquals("The open document shows the written selector", "example.UserController#*\n", readSync { document.text })
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private fun eventWithProject(eventProject: com.intellij.openapi.project.Project?): AnActionEvent =
        AnActionEvent.createEvent(
            DataContext { eventProject },
            Presentation(),
            "test",
            ActionUiKind.NONE,
            null
        )

    private companion object {
        const val ACTION_ID = "com.itangcent.idea.easy_api.actions.AppendLocalChangesToSyncListAction"
    }
}
