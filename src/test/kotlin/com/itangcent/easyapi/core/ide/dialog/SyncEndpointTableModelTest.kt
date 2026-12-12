package com.itangcent.easyapi.core.ide.dialog

import com.itangcent.easyapi.core.export.HttpMethod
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
    private val model = SyncEndpointTreeModel(listOf(SyncControllerChoice(listOf(
        SyncMethodChoice(find, listOf(createEndpoint("Find order", "/order"), createEndpoint("Find v2", "/v2/order", HttpMethod.POST))),
        SyncMethodChoice(list, listOf(createEndpoint("List orders", "/orders"))),
        SyncMethodChoice(null, listOf(createEndpoint(path = "/inherited")))
    ), owner.className)), listOf(owner))

    @Test
    fun `controller selection resolves to method signatures and skips inherited routes without selectors`() {
        val controller = model.getChild(model.root, 0)
        assertEquals(listOf(find, list), model.selectedSelectors())
        model.setValueAt(false, controller, 0)
        assertFalse(model.hasSelection)
        model.setValueAt(true, controller, 0)
        assertEquals(listOf(find, list), model.selectedSelectors())
        val inherited = model.getChild(controller, 2)
        assertFalse(model.isCellEditable(inherited, 0))
    }

    @Test
    fun `search matches controller method signature title http method and path`() {
        for (query in listOf("OrderController", "FIND(int)", "Find v2", "POST /v2/order")) {
            model.filter(query)
            assertEquals(1, model.getChildCount(model.root))
        }
        model.filter("POST /v2/order")
        assertEquals(1, model.getChildCount(model.getChild(model.root, 0)))
        model.filter("missing")
        assertEquals(0, model.getChildCount(model.root))
        assertEquals(listOf(find, list), model.selectedSelectors())
    }

    @Test
    fun `selection buttons affect only filtered methods and preserve covered status`() {
        model.filter("/v2/order")
        val controller = model.getChild(model.root, 0)
        assertTrue(model.getValueAt(controller, 4).toString().contains("Already covered by entire controller"))
        model.setVisibleMethodsSelected(false)
        assertEquals(listOf(list), model.selectedSelectors())
        assertEquals(1, model.hiddenSelectionCount)
        model.setVisibleMethodsSelected(true)
        assertEquals(listOf(find, list), model.selectedSelectors())
    }
}
