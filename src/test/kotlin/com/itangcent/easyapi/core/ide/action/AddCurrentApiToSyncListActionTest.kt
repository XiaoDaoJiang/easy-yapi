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
import com.intellij.testFramework.runInEdtAndWait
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

    fun testActionIsOnlyVisibleInEditorPopupEvenWithAnActiveEditor() = runInEdtAndWait {
        val data = mapOf(
            CommonDataKeys.PROJECT.name to project,
            CommonDataKeys.EDITOR.name to myFixture.editor,
            CommonDataKeys.PSI_FILE.name to selection.file,
            CommonDataKeys.VIRTUAL_FILE.name to selection.file.virtualFile
        )
        val action = AddCurrentApiToSyncListAction()
        fun presentation(place: String): Presentation {
            val event = AnActionEvent.createEvent(DataContext { data[it] }, Presentation(), place, ActionUiKind.NONE, null)
            action.update(event)
            return event.presentation
        }

        assertTrue("Editor popup should offer the current endpoint", presentation(ActionPlaces.EDITOR_POPUP).isEnabledAndVisible)
        assertFalse("Project tree should only offer its own sync actions", presentation(ActionPlaces.PROJECT_VIEW_POPUP).isVisible)
        assertFalse("Generate menu should not offer the editor action", presentation("Generate").isVisible)
    }

    fun testAddingTheSameMethodTwiceKeepsOneLineAndOffersToOpenTheWrittenFile() = runTest {
        val notifications = mutableListOf<Notification>()
        runInEdtAndWait {
            project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.title == "Add Current API to Sync List") notifications += notification
                }
            })
        }
        waitForClass("example.CaretSyncController")
        val path = Files.createTempFile("easyapi-current-", ".txt")
        try {
            val action = AddCurrentApiToSyncListAction()
            repeat(2) {
                action.appendCurrentApiSelection(project, selection, path, EmptyProgressIndicator())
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
            AddCurrentApiToSyncListAction().appendCurrentApiSelection(project, selection, path, EmptyProgressIndicator())
            assertEquals("", Files.readString(path))
            assertEquals("# pending editor changes\n", readSync { doc.text })
        } finally {
            runInEdtAndWait { manager.saveDocument(doc) }
            Files.deleteIfExists(path)
        }
    }
}
