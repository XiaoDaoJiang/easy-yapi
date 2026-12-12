package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PsiTestUtil
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.impl.HashImpl
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.ide.action.AppendGitCommitsToSyncListAction
import com.itangcent.easyapi.core.ide.action.CompareGitRevisionsForSyncListAction
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import java.nio.file.Files

class GitHistoryCandidatesTest : EasyApiLightCodeInsightFixtureTestCase() {
    fun testSelectedCommitsSurviveRevertWhileSnapshotDiffIsEmpty() = runTest {
        val repo = Files.createTempDirectory("git-history-sync").toFile()
        // Keep the Spring fixtures on this physical module source root so Java package lookup is realistic.
        for (annotation in listOf("RequestMapping", "GetMapping", "RestController", "Controller")) {
            val source = checkNotNull(javaClass.getResource("/spring/$annotation.java")).readText()
            val packagePath = source.lineSequence().first { it.startsWith("package ") }
                .removePrefix("package ").removeSuffix(";").replace('.', '/')
            repo.resolve("$packagePath/$annotation.java").apply { parentFile.mkdirs(); writeText(source) }
        }
        fun git(vararg args: String): String {
            val process = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                "-c", "commit.gpgsign=false") + args).directory(repo).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { output }
            return output.trim()
        }
        git("init")
        val file = repo.resolve("demo/Demo.java")
        file.parentFile.mkdirs()
        val base = """
            package demo;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            @RestController public class Demo {
                @GetMapping("/a") public int a() { return 1; }
                @GetMapping("/b") public int b() { return 1; }
            }
        """.trimIndent()
        file.writeText(base)
        val removed = repo.resolve("demo/Removed.java")
        removed.writeText("package demo; public class Removed {}")
        git("add", "demo/Demo.java", "demo/Removed.java")
        git("commit", "-m", "root")
        file.writeText(base.replace("a() { return 1", "a() { return 2"))
        git("commit", "-am", "change")
        file.writeText(base)
        git("commit", "-am", "undo")
        file.writeText(base.replace("/a", "/workspace").replace("b() { return 1", "b() { return 3"))
        check(removed.delete())
        val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(repo)!!
        val manager = ProjectLevelVcsManager.getInstance(project)
        val previous = manager.directoryMappings.toList()
        PsiTestUtil.addSourceRoot(module, root)
        try {
            manager.directoryMappings = previous + VcsDirectoryMapping(root.path, "Git")
            val actions = ActionManager.getInstance()
            val menu = actions.getAction("Vcs.Log.ContextMenu") as DefaultActionGroup
            val registered = menu.getChildren(null).mapNotNull(actions::getId)
            assertTrue(registered.containsAll(listOf("EasyApi.AppendGitCommitsToSyncList", "EasyApi.CompareGitRevisionsForSyncList")))
            fun id(ref: String) = CommitId(HashImpl.build(git("rev-parse", ref)), root)
            val indicator = EmptyProgressIndicator()
            val first = id("HEAD~2")
            val update = id("HEAD~1")
            val undo = id("HEAD")
            val manifest = repo.toPath().resolve(".easyapi/sync/sync-apis.txt")
            val append = AppendGitCommitsToSyncListAction()
            val compare = CompareGitRevisionsForSyncListAction()
            var shown = false
            append.reviewSelection(project, listOf(update, undo), manifest, indicator) { choices, _, context ->
                assertTrue(context.scope.contains("2"))
                assertEquals("${root.path} @ ${update.hash.asString()}\n${root.path} @ ${undo.hash.asString()}", context.scopeDetails)
                val method = choices.single().methods.single()
                assertEquals("demo.Demo#a()", ControllerApiManifest.format(method.selector!!))
                assertEquals("/workspace", method.endpoints.single().path)
                shown = true
                null
            }
            assertTrue("Cancelling should close the populated preview", shown)
            assertFalse(Files.exists(manifest))
            shown = false
            compare.reviewSelection(project, listOf(first, undo), manifest, indicator) { choices, _, context ->
                assertTrue(context.scope.contains("${first.hash.toShortString()} → ${undo.hash.toShortString()}"))
                assertEquals("${root.path} @ ${first.hash.asString()} → ${root.path} @ ${undo.hash.asString()}", context.scopeDetails)
                assertTrue(choices.isEmpty())
                shown = true
                emptyList()
            }
            assertTrue("An empty revision diff should still open the preview", shown)
            assertFalse(Files.exists(manifest))
            append.reviewSelection(project, listOf(first), manifest, indicator) { choices, _, context ->
                assertTrue(context.scope.contains(first.hash.toShortString()))
                assertTrue(context.warnings.any { it.contains("demo.Removed") && it.contains("missing") })
                val methods = choices.single().methods.mapNotNull { it.selector }
                assertEquals(setOf("a", "b"), methods.map { it.methodName }.toSet())
                listOf(methods.single { it.methodName == "b" })
            }
            assertEquals(listOf("demo.Demo#b()"), Files.readAllLines(manifest))
            val saved = ControllerApiManifest.parse(Files.readString(manifest))
            assertEquals(listOf("/b"), ListedApiEndpointResolver(project).resolve(saved.selectors).endpoints.map { it.path })
            Files.writeString(manifest, "demo.Demo#b\n")
            val duplicate = append.reviewSelection(project, listOf(first), manifest, indicator) { choices, existing, _ ->
                val method = choices.single().methods.mapNotNull { it.selector }.single { it.methodName == "b" }
                assertTrue("The legacy name is already covered", ControllerApiManifest.covers(existing.single(), method))
                listOf(method)
            }
            assertFalse(duplicate!!.written)
            assertEquals(listOf("demo.Demo#b"), Files.readAllLines(manifest))
            val stale = runCatching {
                append.reviewSelection(project, listOf(update), manifest, indicator) { choices, _, _ ->
                    val vf = root.findFileByRelativePath("demo/Demo.java")!!
                    val document = FileDocumentManager.getInstance().getDocument(vf)!!
                    WriteCommandAction.runWriteCommandAction(project) {
                        document.insertString(document.text.lastIndexOf('}'),
                            "@GetMapping(\"/later\") public int later() { return 1; }\n")
                        PsiDocumentManager.getInstance(project).commitDocument(document)
                    }
                    choices.single().methods.mapNotNull { it.selector }
                }
            }
            assertEquals("Workspace changed. Reopen the Git preview.", stale.exceptionOrNull()?.message)
            assertEquals(listOf("demo.Demo#b"), Files.readAllLines(manifest))
            val workspace = ListedApiEndpointResolver(project)
            assertTrue(workspace.resolve(listOf(ControllerSelector("demo.Demo", 1))).endpoints.any { it.path == "/later" })
            assertEquals(listOf("/b"), workspace.resolve(saved.selectors).endpoints.map { it.path })
        } finally {
            manager.directoryMappings = previous
            PsiTestUtil.removeSourceRoot(module, root)
            repo.deleteRecursively()
        }
    }
}
