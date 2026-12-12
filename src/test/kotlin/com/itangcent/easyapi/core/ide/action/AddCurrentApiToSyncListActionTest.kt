package com.itangcent.easyapi.core.ide.action

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.ide.sync.ListedApiEndpointResolver
import com.itangcent.easyapi.core.internal.threading.readSync
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import java.nio.file.Files

class AddCurrentApiToSyncListActionTest : EasyApiLightCodeInsightFixtureTestCase() {

    private lateinit var selection: EditorApiSelection

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() = runInEdtAndWait {
        super.setUp()
        loadFile("spring/RestController.java")
        loadFile("spring/GetMapping.java")
        loadFile("spring/RequestMapping.java")
        val file = loadFile("api/CaretSyncController.java")
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        val offset = file.text.indexOf("return id;")
        myFixture.editor.caretModel.moveToOffset(offset)
        selection = EditorApiSelection(file, myFixture.editor.document, offset, offset, offset)
    }

    override fun tearDown() = runInEdtAndWait { super.tearDown() }

    fun testActionIsVisibleInEditorAndProjectViewButNotGenerateMenu() = runInEdtAndWait {
        val data = mapOf(
            CommonDataKeys.PROJECT.name to project,
            CommonDataKeys.EDITOR.name to myFixture.editor,
            CommonDataKeys.PSI_FILE.name to selection.file,
            CommonDataKeys.VIRTUAL_FILE_ARRAY.name to arrayOf(selection.file.virtualFile)
        )
        val action = AddCurrentApiToSyncListAction()
        fun presentation(place: String): Presentation {
            val event = AnActionEvent.createEvent(DataContext { data[it] }, Presentation(), place, ActionUiKind.NONE, null)
            action.update(event)
            return event.presentation
        }

        assertTrue("Editor popup should offer the current endpoint", presentation(ActionPlaces.EDITOR_POPUP).isEnabledAndVisible)
        assertTrue("Project tree should offer the same action", presentation(ActionPlaces.PROJECT_VIEW_POPUP).isEnabledAndVisible)
        assertFalse("Generate menu should not offer the editor action", presentation("Generate").isVisible)
    }

    fun testAddingTheSameMethodTwiceKeepsOneLineAndOffersToOpenTheWrittenFile() = runTest {
        val notifications = mutableListOf<Notification>()
        runInEdtAndWait {
            project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.title == "Add Selected APIs to Sync List") notifications += notification
                }
            })
        }
        waitForClass("example.CaretSyncController")
        val path = Files.createTempFile("easyapi-current-", ".txt")
        try {
            val action = AddCurrentApiToSyncListAction()
            repeat(2) {
                action.appendSelection(project, selection, path, EmptyProgressIndicator()) { choices, existing ->
                    assertEquals(it, existing.size)
                    choices.single().methods.mapNotNull { method -> method.selector }
                }
            }
            assertEquals(listOf("example.CaretSyncController#find(int)"), Files.readAllLines(path))
            runInEdtAndWait {
                assertEquals("Each invocation should report its result", 2, notifications.size)
                assertTrue(notifications.first().content.contains("Added"))
                assertTrue(notifications.last().content.contains("already covered"))
                val notification = notifications.last()
                val open = notification.actions.single() as NotificationAction
                assertEquals("Open Sync List", open.templatePresentation.text)
                val file = readSync { LocalFileSystem.getInstance().findFileByNioFile(path) }!!
                val manager = FileEditorManager.getInstance(project)
                try {
                    val event = AnActionEvent.createEvent(DataContext { null }, Presentation(), "test", ActionUiKind.NONE, null)
                    open.actionPerformed(event, notification)
                    assertTrue("The notification should open the exact file written", manager.isFileOpen(file))
                } finally {
                    manager.closeFile(file)
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    fun testUnsavedManifestEditsSurviveAddingAMethod() = runTest {
        waitForClass("example.CaretSyncController")
        val path = Files.createTempFile("easyapi-unsaved-", ".txt")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)!!
        val manager = FileDocumentManager.getInstance()
        val doc = readSync { manager.getDocument(vf) }!!
        try {
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { doc.setText("# pending editor changes\n") }
            }
            AddCurrentApiToSyncListAction().appendSelection(project, selection, path, EmptyProgressIndicator()) { _, _ ->
                error("An unsaved manifest must be handled before opening the preview")
            }
            assertEquals("", Files.readString(path))
            assertEquals("# pending editor changes\n", readSync { doc.text })
        } finally {
            runInEdtAndWait { manager.saveDocument(doc) }
            Files.deleteIfExists(path)
        }
    }

    fun testCancelOrEmptyConfirmationDoesNotCreateManifest() = runTest {
        waitForClass("example.CaretSyncController")
        val dir = Files.createTempDirectory("easyapi-cancel")
        val path = dir.resolve("sync-apis.txt")
        try {
            val action = AddCurrentApiToSyncListAction()
            for (cancel in listOf(true, false)) {
                var shown = false
                action.appendSelection(project, selection, path, EmptyProgressIndicator()) { rows, _ ->
                    assertTrue(rows.single().methods.isNotEmpty())
                    shown = true
                    if (cancel) null else emptyList()
                }
                assertTrue(shown)
                assertFalse(Files.exists(path))
            }
        } finally {
            Files.deleteIfExists(path)
            Files.deleteIfExists(dir)
        }
    }

    fun testProjectViewUsesOnlyTheSelectedRootsWithAnotherEditorOpen() = runInEdtAndWait {
        val other = loadFile("api/Other.java", "package example; class Other {}").virtualFile
        val data = mapOf(
            CommonDataKeys.PROJECT.name to project,
            CommonDataKeys.EDITOR.name to myFixture.editor,
            CommonDataKeys.PSI_FILE.name to selection.file,
            CommonDataKeys.VIRTUAL_FILE_ARRAY.name to arrayOf(other)
        )
        val event = AnActionEvent.createEvent(DataContext { data[it] }, Presentation(), ActionPlaces.PROJECT_VIEW_POPUP, ActionUiKind.NONE, null)
        assertEquals(ProjectApiSelection(listOf(other)), AddCurrentApiToSyncListAction().selectionFrom(event))
    }

    fun testSourceEditWhileReviewingDoesNotWriteStaleSelections() = runTest {
        waitForClass("example.CaretSyncController")
        val path = Files.createTempFile("easyapi-stale", ".txt")
        try {
            var shown = false
            val input = ProjectApiSelection(listOf(selection.file.virtualFile))
            AddCurrentApiToSyncListAction().appendSelection(project, input, path, EmptyProgressIndicator()) { choices, _ ->
                val methods = choices.single().methods.mapNotNull { it.selector }
                shown = true
                WriteCommandAction.runWriteCommandAction(project) {
                    selection.document.insertString(0, "// edited while the preview was open\n")
                }
                methods
            }
            assertTrue(shown)
            assertEquals("", Files.readString(path))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    fun testAddingAllPreviewedMethodsDoesNotIncludeLaterControllerMethods() = runTest {
        waitForClass("example.CaretSyncController")
        val path = Files.createTempFile("easyapi-snapshot", ".txt")
        try {
            AddCurrentApiToSyncListAction().appendSelection(
                project, ProjectApiSelection(listOf(selection.file.virtualFile)), path, EmptyProgressIndicator()
            ) { choices, _ ->
                choices.single().methods.mapNotNull { it.selector }
            }
            val saved = ControllerApiManifest.parse(Files.readString(path))
            assertTrue(saved.errors.isEmpty())
            assertEquals(2, saved.selectors.size)
            assertTrue(saved.selectors.all { it is ControllerMethodSelector })

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    val document = selection.document
                    val classEnd = document.text.lastIndexOf('}')
                    document.insertString(classEnd, "@GetMapping(\"/added-later\") public int later() { return 0; }\n")
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
            }
            val allRoutes = ListedApiEndpointResolver(project).resolve(
                listOf(ControllerSelector("example.CaretSyncController", 1))
            ).endpoints.map { it.path }.toSet()
            assertTrue("The new route should exist in the controller", "/added-later" in allRoutes)
            val resolution = ListedApiEndpointResolver(project).resolve(saved.selectors)
            assertTrue(resolution.errors.isEmpty())
            assertEquals(setOf("/by-id", "/by-name"), resolution.endpoints.map { it.path }.toSet())
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
