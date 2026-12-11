package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PsiTestUtil
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.impl.HashImpl
import com.itangcent.easyapi.core.export.path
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
        git("add", "demo/Demo.java")
        git("commit", "-m", "root")
        file.writeText(base.replace("a() { return 1", "a() { return 2"))
        git("commit", "-am", "change")
        file.writeText(base)
        git("commit", "-am", "undo")
        file.writeText(base.replace("/a", "/workspace").replace("b() { return 1", "b() { return 3"))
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
            val resolver = GitHistoryCandidates(project)
            fun id(ref: String) = CommitId(HashImpl.build(git("rev-parse", ref)), root)
            val indicator = EmptyProgressIndicator()
            val first = id("HEAD~2")
            val update = id("HEAD~1")
            val undo = id("HEAD")
            val union = resolver.resolve(listOf(update, undo), false, indicator)
            assertEquals(union.warnings.toString(), listOf("demo.Demo#a()"),
                union.candidates.map { ControllerApiManifest.format(it.selector) })
            val manifest = repo.toPath().resolve(".easyapi/sync/sync-apis.txt")
            val stale = runCatching {
                ControllerApiManifest.append(manifest, union.candidates) { error("Workspace changed") }
            }
            assertEquals("Workspace changed", stale.exceptionOrNull()?.message)
            assertFalse(Files.exists(manifest))
            assertEquals(listOf("demo.Demo#a()"), ControllerApiManifest.append(manifest, union.candidates).appendedSelectors)
            assertFalse(ControllerApiManifest.append(manifest, union.candidates).written)
            val saved = ControllerApiManifest.parse(Files.readString(manifest))
            assertEquals(listOf("/workspace"), ListedApiEndpointResolver(project).resolve(saved.selectors).endpoints.map { it.path })
            assertTrue(resolver.resolve(listOf(first, undo), true, indicator).candidates.isEmpty())
            val added = resolver.resolve(listOf(first), false, indicator)
            assertEquals(added.warnings.toString(), listOf("demo.Demo#*"),
                added.candidates.map { ControllerApiManifest.format(it.selector) })
        } finally {
            manager.directoryMappings = previous
            PsiTestUtil.removeSourceRoot(module, root)
            repo.deleteRecursively()
        }
    }
}
