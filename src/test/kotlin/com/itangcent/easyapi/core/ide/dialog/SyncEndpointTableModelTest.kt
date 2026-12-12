package com.itangcent.easyapi.core.ide.dialog

import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import com.itangcent.easyapi.testFramework.ApiFixtures.createEndpoint
import org.junit.Assert.*
import org.junit.Test

class SyncEndpointTableModelTest {
    private val owner = ControllerSelector("sample.OrderController", 1)
    private val find = ControllerMethodSelector(owner.className, "find", listOf("int"), 2)
    private val list = ControllerMethodSelector(owner.className, "list", emptyList(), 3)
    private val methods = listOf(
        SyncMethodChoice(find, listOf(createEndpoint(path = "/order"), createEndpoint(path = "/v2/order"))),
        SyncMethodChoice(list, listOf(createEndpoint(path = "/orders"))),
        SyncMethodChoice(null, listOf(createEndpoint(path = "/inherited")))
    )

    @Test
    fun `unchecking one of two routes excludes the method and changes the wildcard to signatures`() {
        val model = SyncEndpointTableModel(listOf(SyncControllerChoice(owner, methods, owner.className)), emptyList())
        assertEquals(listOf(owner), model.selectedSelectors())
        assertEquals("/v2/order", model.getValueAt(2, 3))
        model.setValueAt(false, 2, 0)
        assertEquals(false, model.getValueAt(1, 0))
        assertEquals(false, model.getValueAt(4, 0))
        assertFalse(model.isCellEditable(4, 0))
        assertEquals(listOf(list), model.selectedSelectors())
        model.setValueAt(true, 1, 0)
        assertEquals(true, model.getValueAt(2, 0))
        assertEquals(listOf(find, list), model.selectedSelectors())
        model.setValueAt(true, 0, 0)
        assertEquals(listOf(owner), model.selectedSelectors())
    }

    @Test
    fun `select all methods never expands a method-only input or promotes signatures to a wildcard`() {
        val model = SyncEndpointTableModel(listOf(SyncControllerChoice(null, methods.take(1), owner.className)), emptyList())
        assertFalse(model.isCellEditable(0, 0))
        assertEquals(listOf(find), model.selectedSelectors())
        model.deselectAll()
        assertTrue(model.selectedSelectors().isEmpty())
        model.selectAllMethods()
        assertEquals(listOf(find), model.selectedSelectors())
    }

    @Test
    fun `existing wildcard is shown for a method selected in the editor`() {
        val model = SyncEndpointTableModel(listOf(SyncControllerChoice(null, methods.take(1), owner.className)), listOf(owner))
        assertTrue(model.getValueAt(0, 4).toString().contains("Already covered by entire controller"))
        model.deselectAll()
        assertTrue(model.selectedSelectors().isEmpty())
    }
}
