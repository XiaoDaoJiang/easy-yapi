package com.itangcent.easyapi.core.ide.dialog

import com.intellij.ui.treeStructure.treetable.TreeTable
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.GitWorkspaceStatus
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import com.itangcent.easyapi.testFramework.ApiFixtures.createEndpoint
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

class SyncEndpointSelectionDialogTest : EasyApiLightCodeInsightFixtureTestCase() {
    fun testGitPreviewShowsScopeAndCanInspectSkippedReasonsWithNoSelectableMethods() {
        val warnings = listOf("example.Orders#removed(): missing declaration", "package-info.java: no changed Java declaration")
        val context = SyncSelectionContext("a123456 → b234567", warnings, "/work/A&B @ a123456\n/work/<B> @ b234567")
        val dialog = SyncEndpointSelectionDialog(project, SyncEndpointTreeModel(emptyList(), emptyList()), context)
        try {
            assertEquals("Git History to Sync List", dialog.title)
            val components = dialog.previewPanel.descendants()
            val labels = components.filterIsInstance<JLabel>().map { it.text }
            val scopeLabel = components.filterIsInstance<JLabel>().single { it.text == context.scope }
            assertEquals("<html>/work/A&amp;B @ a123456<br>/work/&lt;B&gt; @ b234567</html>", scopeLabel.toolTipText)
            assertTrue("Endpoints from current workspace" in labels)
            assertFalse(labels.any { it.orEmpty().contains("Uncommitted changes") })
            assertTrue("0 of 0 methods selected" in labels)
            val toggle = components.filterIsInstance<JToggleButton>().single { it.text == "Skipped (2)" }
            val reasons = components.filterIsInstance<JTextArea>().single { it.text == warnings.joinToString("\n") }
            val details = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, reasons)
            assertFalse(details.isVisible)
            toggle.doClick()
            assertTrue(details.isVisible)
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
            assertTrue(components.filterIsInstance<JLabel>().any { it.text == "2 of 2 methods selected (1 hidden)" })
            assertFalse(components.filterIsInstance<JToggleButton>().any { it.text.orEmpty().startsWith("Skipped") })
            clickCheckbox(dialog.table, 0)
            assertTrue(components.filterIsInstance<JLabel>().any { it.text == "1 of 2 methods selected (1 hidden)" })
        } finally {
            dialog.doCancelAction()
        }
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
