package com.itangcent.easyapi.core.ide.sync

import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.replaceService
import com.intellij.vcs.log.CommitId
import com.intellij.vcs.log.VcsLogCommitSelection
import com.intellij.vcs.log.VcsLogDataKeys
import com.intellij.vcs.log.impl.HashImpl
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.export.ExternalChangeSync
import com.itangcent.easyapi.core.export.FakeExternalChangeSync
import com.itangcent.easyapi.core.ide.action.AppendGitCommitsToSyncListAction
import com.itangcent.easyapi.core.ide.action.CompareCommitToHeadForSyncListAction
import com.itangcent.easyapi.core.ide.action.CompareGitRevisionsForSyncListAction
import com.itangcent.easyapi.core.mcp.EasyApiMcpToolset
import com.itangcent.easyapi.core.settings.module.GeneralSettings
import com.itangcent.easyapi.core.settings.update
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.nio.file.Files

class GitHistoryCandidatesTest : EasyApiLightCodeInsightFixtureTestCase() {
    private fun File.git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
            "-c", "commit.gpgsign=false") + args).directory(this).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output.trim()
    }

    fun testPreviewDetectsUntrackedUnstagedAndStagedChangesButIgnoresExcludedFiles() = runTest {
        val repo = Files.createTempDirectory("git-preview-status").toFile()
        try {
            repo.git("init")
            repo.resolve(".gitignore").writeText("ignored.txt\n")
            val file = repo.resolve("Api.java").apply { writeText("class Api {}") }
            repo.git("add", ".")
            repo.git("commit", "-m", "base")
            repo.resolve("ignored.txt").writeText("ignored")
            val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(repo)!!
            val history = GitHeadHistory(project, root)
            assertEquals(GitWorkspaceStatus.CLEAN, history.workspaceStatus())
            val extra = repo.resolve("Extra.java").apply { writeText("class Extra {}") }
            assertEquals(GitWorkspaceStatus.MODIFIED, history.workspaceStatus())
            check(extra.delete())
            file.writeText("class Api { int id; }")
            assertEquals(GitWorkspaceStatus.MODIFIED, history.workspaceStatus())
            repo.git("add", "Api.java")
            assertEquals(GitWorkspaceStatus.MODIFIED, history.workspaceStatus())
        } finally {
            repo.deleteRecursively()
        }
    }

    fun testUnsavedEditWarnsEvenWhenGitReportsClean() = runTest {
        val repo = Files.createTempDirectory("git-preview-editor").toFile()
        val vcs = ProjectLevelVcsManager.getInstance(project)
        val previous = vcs.directoryMappings.toList()
        try {
            repo.git("init")
            val file = repo.resolve("Api.java").apply { writeText("class Api {}") }
            repo.git("add", "Api.java")
            repo.git("commit", "-m", "base")
            val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(repo)!!
            vcs.directoryMappings = previous + VcsDirectoryMapping(root.path, "Git")
            val head = CommitId(HashImpl.build(repo.git("rev-parse", "HEAD")), root)
            val document = FileDocumentManager.getInstance().getDocument(
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)!!
            )!!
            val states = mutableListOf<GitWorkspaceStatus>()
            suspend fun preview() {
                CompareGitRevisionsForSyncListAction().reviewSelection(
                    project, listOf(head, head), repo.toPath().resolve("sync-apis.txt"), EmptyProgressIndicator()
                ) { _, _, context ->
                    states.add(context.workspaceStatus)
                    null
                }
            }
            preview()
            WriteCommandAction.runWriteCommandAction(project) { document.setText("class Api { int id; }") }
            assertEquals("", repo.git("status", "--porcelain"))
            preview()
            assertEquals(listOf(GitWorkspaceStatus.CLEAN, GitWorkspaceStatus.MODIFIED), states)
        } finally {
            vcs.directoryMappings = previous
            repo.deleteRecursively()
        }
    }

    fun testQuickComparisonsPinHeadAndExcludeUnrelatedMainChanges() = runTest {
        val repo = Files.createTempDirectory("git-sync-range").toFile()
        try {
            fun git(vararg args: String) = repo.git(*args)
            git("init", "-b", "main")
            git("commit", "--allow-empty", "-m", "base")
            val base = git("rev-parse", "HEAD")
            git("branch", "feature")
            git("commit", "--allow-empty", "-m", "unrelated")
            git("update-ref", "refs/remotes/origin/main", "HEAD")
            git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
            git("branch", "release/HEAD")
            git("checkout", "feature")
            git("commit", "--allow-empty", "-m", "first")
            val first = git("rev-parse", "HEAD")
            git("commit", "--allow-empty", "-m", "second")
            val head = git("rev-parse", "HEAD")
            val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(repo)!!
            val history = GitHeadHistory(project, root)
            fun id(hash: String) = CommitId(HashImpl.build(hash), root)
            val branches = history.branches()
            assertEquals("origin/main", branches.keys.first())
            assertEquals("refs/heads/main", branches["main"])
            assertFalse("origin/HEAD" in branches)
            assertEquals("refs/heads/release/HEAD", branches["release/HEAD"])
            val branch = GitHeadRange.Branch(branches.getValue("origin/main"), "origin/main")
            assertEquals(listOf(id(base), id(head)), history.resolve(branch))
            assertEquals(listOf(id(first), id(head)), history.resolve(GitHeadRange.Recent(1)))
            assertEquals(listOf(id(base), id(head)), history.resolve(GitHeadRange.Recent(2)))
            assertEquals(listOf(id(first), id(head)), history.resolve(GitHeadRange.Since(id(first).hash)))
            assertTrue(runCatching { history.resolve(GitHeadRange.Recent(3)) }.isFailure)
            assertTrue(runCatching { GitHeadRange.Recent(0) }.isFailure)
            assertTrue(runCatching { GitHeadRange.Branch("--help", "unknown") }.isFailure)
            git("merge", "--no-ff", "-m", "merge main", "main")
            val merge = id(git("rev-parse", "HEAD"))
            assertEquals(listOf(id(head), merge), history.resolve(GitHeadRange.Recent(1)))
            assertEquals(listOf(id(git("rev-parse", "main")), merge), history.resolve(branch))
        } finally {
            repo.deleteRecursively()
        }
    }

    fun testSelectedCommitsSurviveRevertWhileSnapshotDiffIsEmpty() = runTest {
        val repo = Files.createTempDirectory("git-history-sync").toFile()
        // Keep the Spring fixtures on this physical module source root so Java package lookup is realistic.
        for (annotation in listOf("RequestMapping", "GetMapping", "RestController", "Controller")) {
            val source = checkNotNull(javaClass.getResource("/spring/$annotation.java")).readText()
            val packagePath = source.lineSequence().first { it.startsWith("package ") }
                .removePrefix("package ").removeSuffix(";").replace('.', '/')
            repo.resolve("$packagePath/$annotation.java").apply { parentFile.mkdirs(); writeText(source) }
        }
        fun git(vararg args: String) = repo.git(*args)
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
        val notes = repo.resolve("Notes.java").apply { writeText("// no declarations") }
        val text = repo.resolve("notes.txt").apply { writeText("non-Java change") }
        git("add", "demo/Demo.java", "demo/Removed.java", "Notes.java", "notes.txt")
        git("commit", "-m", "root")
        file.writeText(base.replace("a() { return 1", "a() { return 2"))
        notes.writeText("// updated notes")
        text.writeText("different text")
        git("commit", "-am", "change")
        file.writeText(base)
        notes.writeText("// no declarations")
        text.writeText("non-Java change")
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
            assertTrue(registered.containsAll(listOf("EasyApi.AppendGitCommitsToSyncList",
                "EasyApi.CompareGitRevisionsForSyncList", "EasyApi.CompareCommitToHeadForSyncList")))
            fun id(ref: String) = CommitId(HashImpl.build(git("rev-parse", ref)), root)
            val messages = mutableListOf<String>()
            val fractions = mutableListOf<Double>()
            val indicator = object : ProgressIndicator by EmptyProgressIndicator() {
                @Synchronized
                override fun setText(text: String?) {
                    if (text != null) messages += text
                }

                @Synchronized
                override fun setFraction(fraction: Double) {
                    fractions += fraction
                }
            }
            val first = id("HEAD~2")
            val update = id("HEAD~1")
            val undo = id("HEAD")
            val manifest = repo.toPath().resolve(".easyapi/sync/sync-apis.txt")
            project.replaceService(ExternalChangeSync::class.java, FakeExternalChangeSync(), testRootDisposable)
            val service = SyncListService(project, manifest)
            val selected = listOf(update.hash.asString().take(10), undo.hash.asString())
            val result = service.execute("commits", repository = root.path, commits = selected)
            assertEquals("preview", result.action)
            assertEquals("demo.Demo#a()", result.items.single().selector)
            assertEquals("/workspace", result.items.single().endpoints.single().path)
            assertEquals("modified", result.scope.workspaceStatus)
            assertFalse(Files.exists(manifest))
            settingBinder.update(GeneralSettings::class) { enabledChannels = arrayOf("openapi") }
            val tools = EasyApiMcpToolset()
            val preview = JsonParser.parseString(tools.syncList(
                source = "commits", projectPath = project.basePath, repository = root.path, commits = selected
            )).asJsonObject
            assertFalse(preview.toString(), preview.has("error"))
            assertTrue(preview.getAsJsonArray("warnings").any {
                it.asString.endsWith("Notes.java: no changed Java declaration")
            })
            val signatures = preview.getAsJsonArray("items").map { it.asJsonObject.get("selector").asString }
            val yaml = repo.toPath().resolve("docs/iteration.yaml")
            val exported = JsonParser.parseString(tools.exportEndpoints(
                projectPath = project.basePath, channel = "openapi", selectors = signatures,
                options = mapOf("output" to yaml.toString())
            )).asJsonObject
            assertFalse(exported.toString(), exported.has("error"))
            assertEquals(yaml.toString(), exported.get("outputPath").asString)
            val document = Files.readString(yaml)
            assertTrue(document.contains("/workspace"))
            assertFalse(document.contains("/b:"))
            val range = service.execute("revision_range", repository = root.path,
                from = first.hash.asString(), to = undo.hash.asString())
            assertTrue(range.items.isEmpty())
            git("branch", "before-undo", update.hash.asString())
            val compared = service.execute("branch", repository = root.path, baseBranch = "before-undo")
            assertEquals(update.hash.asString(), compared.scope.from)
            assertEquals(undo.hash.asString(), compared.scope.to)
            assertEquals("demo.Demo#a()", compared.items.single().selector)
            assertTrue(service.execute("recent", repository = root.path, count = 2).items.isEmpty())
            val sincePreview = service.execute("since_commit", repository = root.path, from = update.hash.asString())
            assertEquals("demo.Demo#a()", sincePreview.items.single().selector)
            val rejected = runCatching {
                service.execute("commits", "append", root.path, commits = selected, selectors = listOf("demo.Demo#b()"))
            }.exceptionOrNull()
            assertEquals("TARGETS_CHANGED", (rejected as SyncListException).code)
            assertFalse(Files.exists(manifest))
            val request = listOf(result.items.single().selector)
            suspend fun appendSelection() = service.execute(
                "commits", "append", root.path, commits = selected, selectors = request
            )
            assertEquals(request, appendSelection().appendedSelectors)
            val repeated = appendSelection()
            assertEquals(0, repeated.summary.added)
            assertTrue(repeated.items.single().alreadyListed)
            assertEquals(request, Files.readAllLines(manifest))
            Files.delete(manifest)
            val append = AppendGitCommitsToSyncListAction()
            val compare = CompareGitRevisionsForSyncListAction()
            val logSelection = mock<VcsLogCommitSelection>()
            val data = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION, logSelection)
                .build()
            val event = TestActionEvent.createTestEvent(append, data)
            whenever(logSelection.commits).thenReturn(listOf(update))
            append.update(event)
            assertEquals("Preview APIs in This Commit...", event.presentation.text)
            whenever(logSelection.commits).thenReturn(listOf(update, undo))
            append.update(event)
            assertEquals("Preview APIs in Selected Commits...", event.presentation.text)
            var shown = false
            val provider = GeneratedMethodProvider("Demo")
            PsiAugmentProvider.EP_NAME.point.registerExtension(provider, testRootDisposable)
            val since = GitHeadRange.Since(update.hash)
            val commits = GitHeadHistory(project, root).resolve(since)
            CompareCommitToHeadForSyncListAction().reviewSelection(
                project, commits, manifest, indicator, since.label
            ) { choices, _, context ->
                assertEquals(GitWorkspaceStatus.MODIFIED, context.workspaceStatus)
                assertTrue(context.warnings.any { it.target.endsWith("Notes.java") && it.reason == SkipReason.UNCHANGED })
                assertTrue(provider.augmented)
                val method = choices.single().methods.single()
                assertEquals("demo.Demo#a()", ControllerApiManifest.format(method.selector!!))
                assertEquals("/workspace", method.endpoints.single().path)
                shown = true
                null
            }
            assertTrue("Generated methods should not prevent the selected-to-HEAD preview", shown)
            val files = messages.filter { it.startsWith("Java file") }
            assertEquals(listOf("Java file 1/2", "Java file 2/2"), files.map { it.substringBefore(" · ") })
            assertEquals(setOf("Demo.java", "Notes.java"), files.map { it.substringAfter(" · ") }.toSet())
            assertTrue(messages.any { "Matching class 1/1" in it && "Demo" in it })
            assertTrue(messages.any { "Scanning APIs" in it })
            assertTrue(messages.last().contains("Preview ready"))
            assertEquals(1.0, fractions.last(), 0.0)
            assertTrue(fractions.any { it > 0.0 && it < 1.0 })
            assertTrue(fractions.zipWithNext().all { (a, b) -> a <= b })
            assertFalse(Files.exists(manifest))
            shown = false
            messages.clear()
            fractions.clear()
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
            assertTrue(messages.any { "Commit 1/2" in it && "Demo.java" in it })
            assertTrue(messages.any { "Commit 2/2" in it && "Demo.java" in it })
            assertTrue(fractions.zipWithNext().all { (a, b) -> a <= b })
            assertFalse(Files.exists(manifest))
            shown = false
            messages.clear()
            fractions.clear()
            compare.reviewSelection(project, listOf(first, undo), manifest, indicator) { choices, _, context ->
                assertTrue(context.scope.contains("${first.hash.toShortString()} → ${undo.hash.toShortString()}"))
                assertEquals("${root.path} @ ${first.hash.asString()} → ${root.path} @ ${undo.hash.asString()}", context.scopeDetails)
                assertTrue(choices.isEmpty())
                shown = true
                emptyList()
            }
            assertTrue("An empty revision diff should still open the preview", shown)
            assertFalse(messages.any { "Java file" in it })
            assertEquals(1.0, fractions.last(), 0.0)
            val cancelDuringDiff = object : ProgressIndicator by EmptyProgressIndicator() {
                override fun setText(text: String?) {
                    if (text?.startsWith("Java file 2/2") == true) cancel()
                }
            }
            val cancelled = runCatching {
                compare.reviewSelection(project, commits, manifest, cancelDuringDiff) { _, _, _ ->
                    error("A cancelled comparison must not open the preview")
                }
            }
            assertTrue(cancelled.exceptionOrNull() is ProcessCanceledException)
            assertFalse(Files.exists(manifest))
            append.reviewSelection(project, listOf(first), manifest, indicator) { choices, _, context ->
                assertTrue(context.scope.contains(first.hash.toShortString()))
                assertTrue(context.warnings.any {
                    it.target == "demo.Removed#*" && it.reason == SkipReason.NOT_FOUND && it.detail.contains("Class not found")
                })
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
