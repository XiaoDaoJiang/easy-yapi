package com.itangcent.easyapi.core.ide.dialog

import com.intellij.ui.treeStructure.treetable.TreeTable
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.GitWorkspaceStatus
import com.itangcent.easyapi.core.ide.sync.SkipReason
import com.itangcent.easyapi.core.ide.sync.SkippedItem
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import com.itangcent.easyapi.testFramework.ApiFixtures.createEndpoint
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.JTree
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

class SyncEndpointSelectionDialogTest : EasyApiLightCodeInsightFixtureTestCase() {
    fun testTwoSkippedItemsShowTheirReasonsAndOpenInOneClick() {
        val warnings = listOf(
            SkippedItem(SkipReason.UNCHANGED, "package-info.java", "no changed Java declaration"),
            SkippedItem(SkipReason.NOT_FOUND, "example.Orders#removed()", "method not found")
        )
        val method = ControllerMethodSelector("example.Orders", "list", emptyList(), 1)
        val group = SyncControllerChoice(
            listOf(SyncMethodChoice(method, listOf(createEndpoint(path = "/orders")))), method.className
        )
        val model = SyncEndpointTreeModel(listOf(group), emptyList())
        val dialog = SyncEndpointSelectionDialog(project, model, SyncSelectionContext("Selected commit", warnings))
        val panel = dialog.previewPanel
        panel.addNotify()
        try {
            panel.setSize(900, 550)
            panel.validate()
            val components = panel.descendants()
            val toggle = components.filterIsInstance<JToggleButton>().single { it.text == "Skipped (2)" }
            val tree = components.filterIsInstance<JTree>().single { it !== dialog.table.tree }
            val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, tree)
            val header = components.filterIsInstance<JLabel>().mapNotNull { it.text }
            assertTrue("Missing reason summary: $header", header.any {
                it.contains("Class or method not found (1)") && it.contains("No class or method changes (1)")
            })
            val fullHeight = dialog.table.parent.height
            toggle.doClick()
            panel.validate()
            assertTrue("Expanded reasons need visible space: ${scroll.size}", scroll.width > 0 && scroll.height > 0)
            assertTrue(dialog.table.parent.height in 1 until fullHeight)
            assertEquals("example.Orders#removed(): method not found", tree.getPathForRow(1).lastPathComponent.toString())
            assertEquals("package-info.java: no changed Java declaration", tree.getPathForRow(3).lastPathComponent.toString())
            toggle.doClick()
            panel.validate()
            assertFalse(scroll.isVisible)
            assertEquals(fullHeight, dialog.table.parent.height)
            assertEquals(listOf(method), model.selectedSelectors())
        } finally {
            panel.removeNotify()
            dialog.doCancelAction()
        }
    }

    fun testGitPreviewShowsScopeAndCanInspectSkippedReasonsWithNoSelectableMethods() {
        val warnings = listOf(
            SkippedItem(SkipReason.UNCHANGED, "package-info.java", "no changed Java declaration"),
            SkippedItem(SkipReason.UNCHANGED, "Notes.java", "no changed Java declaration"),
            SkippedItem(SkipReason.NOT_FOUND, "example.Orders#removed()", "missing declaration"),
            SkippedItem(SkipReason.NOT_FOUND, "example.Items#removed()", "missing declaration")
        )
        val context = SyncSelectionContext("a123456 → b234567", warnings, "/work/A&B @ a123456\n/work/<B> @ b234567")
        val dialog = SyncEndpointSelectionDialog(project, SyncEndpointTreeModel(emptyList(), emptyList()), context)
        try {
            assertEquals("Preview API Changes", dialog.title)
            val components = dialog.previewPanel.descendants()
            val labels = components.filterIsInstance<JLabel>().map { it.text }
            val scopeLabel = components.filterIsInstance<JLabel>().single { it.text == context.scope }
            assertEquals("<html>/work/A&amp;B @ a123456<br>/work/&lt;B&gt; @ b234567</html>", scopeLabel.toolTipText)
            assertTrue("APIs from current workspace" in labels)
            assertFalse(labels.any { it.orEmpty().contains("Uncommitted changes") })
            assertTrue("0/0 methods selected, 0 controllers" in labels)
            val toggle = components.filterIsInstance<JToggleButton>().single { it.text == "Skipped (4)" }
            assertTrue("2 to review" in labels)
            val reasons = components.filterIsInstance<JTree>().single { it !== dialog.table.tree }
            val details = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, reasons)
            assertFalse(details.isVisible)
            toggle.doClick()
            assertTrue(details.isVisible)
            assertEquals(2, reasons.rowCount)
            assertEquals("Class or method not found (2)", reasons.getPathForRow(0).lastPathComponent.toString())
            assertEquals("No class or method changes (2)", reasons.getPathForRow(1).lastPathComponent.toString())
            reasons.expandRow(0)
            assertEquals("example.Orders#removed(): missing declaration", reasons.getPathForRow(1).lastPathComponent.toString())
            assertFalse(dialog.isOKActionEnabled)
            toggle.doClick()
            assertFalse(details.isVisible)
        } finally {
            dialog.doCancelAction()
        }
    }

    fun testGitPreviewCountsHiddenSelectionsAndOmitsEmptySkippedSection() {
        val list = ControllerMethodSelector("example.Orders", "list", emptyList(), 1)
        val refund = ControllerMethodSelector("example.Orders", "refund", emptyList(), 1)
        val group = SyncControllerChoice(listOf(
            SyncMethodChoice(list, listOf(createEndpoint(path = "/orders"))),
            SyncMethodChoice(refund, listOf(createEndpoint(path = "/refund")))
        ), list.className)
        val dialog = SyncEndpointSelectionDialog(project, SyncEndpointTreeModel(listOf(group), emptyList()),
            SyncSelectionContext("2 selected commits", emptyList(), workspaceStatus = GitWorkspaceStatus.MODIFIED))
        try {
            dialog.search.text = "/refund"
            val components = dialog.previewPanel.descendants()
            assertTrue(components.filterIsInstance<JLabel>().any {
                it.text == "Uncommitted changes detected. Endpoint definitions may differ from HEAD." && it.isVisible
            })
            assertTrue(components.filterIsInstance<JLabel>().any { it.text == "2/2 methods selected, 1 controller (1 hidden)" })
            assertFalse(components.filterIsInstance<JToggleButton>().any { it.text.orEmpty().startsWith("Skipped") })
            clickCheckbox(dialog.table, 0)
            assertTrue(components.filterIsInstance<JLabel>().any { it.text == "1/2 methods selected, 1 controller (1 hidden)" })
        } finally {
            dialog.doCancelAction()
        }
    }

    fun testControllerLabelsStayDistinctWhenFilteringByPackage() {
        val names = listOf("example.Orders", "staff.Orders", "example.Items")
        val groups = names.map { name ->
            val method = ControllerMethodSelector(name, "list", emptyList(), 1)
            SyncControllerChoice(listOf(SyncMethodChoice(method, listOf(createEndpoint(path = "/list")))), name)
        }
        val model = SyncEndpointTreeModel(groups, emptyList())
        fun labels() = model.controllerPaths().map { it.lastPathComponent.toString() }
        assertEquals(listOf("example.Orders (1)", "staff.Orders (1)", "Items (1)"), labels())
        assertEquals("example.Items", model.controllerName(model.controllerPaths().last().lastPathComponent))
        model.filter("staff.orders")
        assertEquals(listOf("staff.Orders (1)"), labels())
        assertEquals(3, model.selectedSelectors().size)
    }

    private fun Component.descendants(): List<Component> =
        listOf(this) + (this as? Container)?.components.orEmpty().flatMap { it.descendants() }

    fun testCollapsingAControllerPreservesSelectionAndItsCheckboxWorksWhileCollapsed() {
        val list = ControllerMethodSelector("example.Orders", "list", emptyList(), 2)
        val find = ControllerMethodSelector("example.Refunds", "find", emptyList(), 2)
        val groups = listOf(
            SyncControllerChoice(listOf(SyncMethodChoice(list, listOf(createEndpoint(path = "/orders")))), list.className),
            SyncControllerChoice(listOf(SyncMethodChoice(find, listOf(createEndpoint(path = "/refunds")))), find.className)
        )
        val selection = SyncEndpointTreeModel(groups, emptyList())
        val dialog = SyncEndpointSelectionDialog(project, selection)
        try {
            val table = dialog.table
            val controller = table.tree.getPathForRow(0)
            table.tree.expandPath(controller)
            assertEquals("/orders", table.getValueAt(1, 3))
            table.tree.collapsePath(controller)
            assertEquals(2, table.rowCount)
            assertEquals(listOf(list, find), selection.selectedSelectors())
            clickCheckbox(table, 0)
            assertEquals(listOf(find), selection.selectedSelectors())
            clickCheckbox(table, 1)
            assertFalse(dialog.isOKActionEnabled)
            clickCheckbox(table, 1)
            assertEquals(listOf(find), selection.selectedSelectors())
            assertTrue(dialog.isOKActionEnabled)
            table.tree.expandPath(controller)
            assertEquals(false, table.getValueAt(1, 0))
        } finally {
            dialog.doCancelAction()
        }
    }

    fun testFilteredControllerCheckboxKeepsHiddenMethodsAndRestoresExpansion() {
        val find = ControllerMethodSelector("example.Orders", "find", listOf("int"), 2)
        val list = ControllerMethodSelector(find.className, "list", emptyList(), 3)
        val routes = listOf(createEndpoint(path = "/order"), createEndpoint(path = "/v2/order"))
        val group = SyncControllerChoice(listOf(
            SyncMethodChoice(find, routes),
            SyncMethodChoice(list, listOf(createEndpoint(path = "/orders")))
        ), find.className)
        val selection = SyncEndpointTreeModel(listOf(group), emptyList())
        val dialog = SyncEndpointSelectionDialog(project, selection)
        try {
            val table = dialog.table
            val search = dialog.search
            table.tree.collapseRow(0)
            search.text = "/v2/order"
            assertTrue(table.tree.isExpanded(0))
            val methodPath = table.tree.getPathForRow(1)
            table.tree.expandPath(methodPath)
            assertEquals("/order", table.getValueAt(2, 3))
            assertEquals("/v2/order", table.getValueAt(3, 3))
            assertFalse(table.isCellEditable(3, 0))
            clickCheckbox(table, 0)
            assertEquals(listOf(list), selection.selectedSelectors())
            assertTrue(dialog.isOKActionEnabled)
            search.text = ""
            assertFalse(table.tree.isExpanded(0))
            assertNull("The controller should show a partial selection", table.getValueAt(0, 0))
            table.tree.expandRow(0)
            assertEquals(false, table.getValueAt(1, 0))
            assertEquals(true, table.getValueAt(2, 0))
            clickCheckbox(table, 1)
            assertEquals(listOf(find, list), selection.selectedSelectors())
        } finally {
            dialog.doCancelAction()
        }
    }

    private fun clickCheckbox(table: TreeTable, row: Int) {
        assertTrue(table.editCellAt(row, 0))
        (table.editorComponent as JCheckBox).doClick()
    }
}
