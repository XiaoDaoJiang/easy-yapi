package com.itangcent.easyapi.core.ide.dialog

import com.intellij.ui.treeStructure.treetable.TreeTable
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import com.itangcent.easyapi.testFramework.ApiFixtures.createEndpoint
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import javax.swing.JCheckBox

class SyncEndpointSelectionDialogTest : EasyApiLightCodeInsightFixtureTestCase() {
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
