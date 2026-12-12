package com.itangcent.easyapi.core.ide.sync

import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.vfs.VirtualFile
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.internal.threading.read
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase

class SyncSelectionPreviewTest : EasyApiLightCodeInsightFixtureTestCase() {
    private lateinit var orders: VirtualFile
    private lateinit var refunds: VirtualFile
    private val indicator get() = EmptyProgressIndicator()

    override fun setUp() {
        super.setUp()
        loadFile("spring/RequestMapping.java")
        loadFile("spring/GetMapping.java")
        loadFile("spring/RestController.java")
        orders = loadFile("selected/Orders.java", """
            package selected;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            @RestController public class Orders extends MiddleApi {
                @GetMapping({"/one", "/another"}) public int get(int id) { return id; }
                @GetMapping("/other") public int get() { return 0; }
            }
            class MiddleApi extends ParentApi {
                @Override @GetMapping("/inherited") public int inherited() { return 1; }
            }
            class ParentApi { @GetMapping("/shadowed") public int inherited() { return 0; } }
            class OrderDTO {}
        """.trimIndent()).virtualFile
        refunds = loadFile("selected/sub/Refunds.java", """
            package selected.sub;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            @RestController public class Refunds { @GetMapping("/refund") public int refund(int id) { return id; } }
        """.trimIndent()).virtualFile
    }

    fun testOverlappingDirectoryAndFileSelectionsYieldOnlyTheSelectedControllers() = runTest {
        loadFile("outside/Outside.java", """
            package outside;
            import org.springframework.web.bind.annotation.RestController;
            @RestController public class Outside {}
        """.trimIndent())
        waitForClass("selected.Orders")
        waitForClass("selected.sub.Refunds")
        val selectors = collectProjectSyncSelectors(project, listOf(orders.parent, refunds.parent, orders), indicator)
        assertEquals(listOf("selected.Orders#*", "selected.sub.Refunds#*"), selectors.map(ControllerApiManifest::format).sorted())
        assertEquals(selectors, collectProjectSyncSelectors(project, listOf(refunds, orders), indicator))
        val onlyRefunds = collectProjectSyncSelectors(project, listOf(refunds), indicator)
        assertEquals(listOf("selected.sub.Refunds#*"), onlyRefunds.map(ControllerApiManifest::format))
    }

    fun testFolderWithoutSourceAndEmptySelectionDoNotExpandToTheProject() = runTest {
        val readme = loadFile("notes/README.txt", "No controllers here").virtualFile
        assertTrue(collectProjectSyncSelectors(project, listOf(readme.parent), indicator).isEmpty())
        assertTrue(collectProjectSyncSelectors(project, emptyList(), indicator).isEmpty())
    }

    fun testLegacyMethodNameOnlyCoversAUniqueDeclarationEvenWhenPreviewingJustOneOverload() = runTest {
        waitForClass("selected.Orders")
        waitForClass("selected.sub.Refunds")
        val unique = ControllerMethodSelector("selected.sub.Refunds", "refund", listOf("int"), 1)
        val overloaded = ControllerMethodSelector("selected.Orders", "get", listOf("int"), 1)
        val choices = resolveSyncChoices(project, listOf(unique, overloaded), indicator)
        val aliases = read { existingMethodAliases(project, choices) }
        val ambiguousName = overloaded.copy(parameterTypeNames = null)
        val explicitNoArgs = unique.copy(parameterTypeNames = emptyList())
        assertEquals(unique, unique.copy(parameterTypeNames = null).withMethodAlias(aliases))
        assertEquals(ambiguousName, ambiguousName.withMethodAlias(aliases))
        assertEquals(explicitNoArgs, explicitNoArgs.withMethodAlias(aliases))
    }

    fun testNamedMemberControllerInsideNonControllerIsIncludedOnce() = runTest {
        val file = loadFile("nested/Routes.java", """
            package nested;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            public class Routes {
                static class Group {
                    @RestController public static class Member {
                        @GetMapping("/nested") public int get() { return 1; }
                    }
                }
            }
        """.trimIndent()).virtualFile
        waitForClass("nested.Routes.Group.Member")
        val selectors = collectProjectSyncSelectors(project, listOf(file, file.parent), indicator)
        assertEquals(listOf("nested.Routes.Group.Member#*"), selectors.map(ControllerApiManifest::format))
        assertEquals(listOf("/nested"), ListedApiEndpointResolver(project).resolve(selectors).endpoints.map { it.path })
    }

    fun testMultiRouteAndInheritedMethodsAreIndividuallySelectableAndRoundTrip() = runTest {
        waitForClass("selected.Orders")
        val whole = ControllerSelector("selected.Orders", 1)
        val choice = resolveSyncChoices(project, listOf(whole), indicator).single()
        val get = choice.methods.single { it.selector?.parameterTypeNames == listOf("int") }
        assertEquals(setOf("/one", "/another"), get.endpoints.map { it.path }.toSet())
        val method = requireNotNull(get.selector)
        val listed = ListedApiEndpointResolver(project).resolve(listOf(method))
        assertEquals(get.endpoints.map { it.path }.toSet(), listed.endpoints.map { it.path }.toSet())
        val inherited = choice.methods.single { it.selector?.methodName == "inherited" }
        assertEquals(listOf("/inherited"), inherited.endpoints.map { it.path })
        val listedInherited = ListedApiEndpointResolver(project).resolve(listOf(requireNotNull(inherited.selector)))
        assertTrue(listedInherited.errors.isEmpty())
        assertEquals(listOf("/inherited"), listedInherited.endpoints.map { it.path })

        val onlyMethod = resolveSyncChoices(project, listOf(method), indicator).single()
        assertEquals(listOf(get.selector), onlyMethod.methods.map { it.selector })
    }
}
