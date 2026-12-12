package com.itangcent.easyapi.core.ide.dialog

import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import com.itangcent.easyapi.testFramework.ApiFixtures.createEndpoint
import com.itangcent.easyapi.testFramework.EasyApiLightCodeInsightFixtureTestCase
import javax.swing.JCheckBox
import javax.swing.JTable

class SyncEndpointSelectionDialogTest : EasyApiLightCodeInsightFixtureTestCase() {
    fun testClickingRouteCheckboxControlsTheConfirmButtonAndTheMethodGroup() {
        val owner = ControllerSelector("example.Orders", 1)
        val method = ControllerMethodSelector(owner.className, "list", emptyList(), 2)
        val routes = listOf(createEndpoint(path = "/orders"), createEndpoint(path = "/v2/orders"))
        val group = SyncControllerChoice(owner, listOf(SyncMethodChoice(method, routes)), owner.className)
        val selection = SyncEndpointTableModel(listOf(group), emptyList())
        val dialog = SyncEndpointSelectionDialog(project, selection)
        try {
            val table = dialog.preferredFocusedComponent as JTable
            assertTrue(dialog.isOKActionEnabled)
            assertTrue(table.editCellAt(1, 0))
            (table.editorComponent as JCheckBox).doClick()
            assertFalse(dialog.isOKActionEnabled)
            assertEquals(false, table.getValueAt(2, 0))
            assertTrue(table.editCellAt(2, 0))
            (table.editorComponent as JCheckBox).doClick()
            assertTrue(dialog.isOKActionEnabled)
            assertEquals(true, table.getValueAt(1, 0))
            assertEquals(listOf(method), selection.selectedSelectors())
        } finally {
            dialog.doCancelAction()
        }
    }
}
