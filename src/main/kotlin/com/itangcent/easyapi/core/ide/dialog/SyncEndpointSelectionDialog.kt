package com.itangcent.easyapi.core.ide.dialog

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.table.JBTable
import com.itangcent.easyapi.core.export.ApiEndpoint
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerApiSelector
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.table.AbstractTableModel

/** @requires EDT */
internal fun chooseSyncSelectors(
    project: Project,
    choices: List<SyncControllerChoice>,
    existing: List<ControllerApiSelector>
): List<ControllerApiSelector>? {
    val model = SyncEndpointTableModel(choices, existing)
    val dialog = SyncEndpointSelectionDialog(project, model)
    return if (dialog.showAndGet()) model.selectedSelectors() else null
}

internal class SyncEndpointSelectionDialog(
    project: Project,
    private val selection: SyncEndpointTableModel
) : DialogWrapper(project) {
    private val table = object : JBTable(selection) {
        override fun getToolTipText(event: MouseEvent): String? {
            val row = rowAtPoint(event.point)
            val column = columnAtPoint(event.point)
            if (row < 0 || column < 0) return null
            return (getValueAt(row, column) as? String)?.takeIf(String::isNotBlank)
        }
    }.apply {
        configureEndpointColumns(CHECK, HTTP_METHOD, PATH, NAME)
        columnModel.getColumn(DECLARATION).preferredWidth = 255
        rowHeight = 24
    }

    init {
        title = "Add Selected APIs to Sync List"
        setOKButtonText("Add to Sync List")
        init()
        okAction.isEnabled = selection.hasSelection
        selection.addTableModelListener { okAction.isEnabled = selection.hasSelection }
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        add(JPanel(FlowLayout(FlowLayout.TRAILING)).apply {
            add(JButton("Select All Methods").apply { addActionListener { selection.selectAllMethods() } })
            add(JButton("Deselect All").apply { addActionListener { selection.deselectAll() } })
        }, BorderLayout.NORTH)
        add(JScrollPane(table).apply { preferredSize = Dimension(900, 370) }, BorderLayout.CENTER)
    }

    override fun getPreferredFocusedComponent(): JComponent = table
}

private const val CHECK = 0
private const val DECLARATION = 1
private const val HTTP_METHOD = 2
private const val PATH = 3
private const val NAME = 4

internal class SyncEndpointTableModel(
    private val choices: List<SyncControllerChoice>,
    existing: List<ControllerApiSelector>
) : AbstractTableModel() {
    private data class Row(
        val controller: SyncControllerChoice,
        val method: ControllerMethodSelector? = null,
        val endpoint: ApiEndpoint? = null
    )

    private val columns = listOf("", "Controller / method", "Method", "Path", "Name / sync list")
    private val rows = buildList {
        for (controller in choices) {
            add(Row(controller))
            for (method in controller.methods) {
                method.endpoints.forEach { add(Row(controller, method.selector, it)) }
            }
        }
    }
    private val availableMethods = choices.flatMap { group -> group.methods.mapNotNull { it.selector } }
    private val selectedMethods = availableMethods.toMutableSet()
    private val wholeControllers = choices.mapNotNull { it.whole?.className }.toMutableSet()
    private val existingControllers = existing.filterIsInstance<ControllerSelector>().map { it.className }.toSet()
    private val existingMethods = existing.groupBy { it.className }.let { byClass ->
        availableMethods.filterTo(mutableSetOf()) { method ->
            byClass[method.className].orEmpty().any { ControllerApiManifest.covers(it, method) }
        }
    }

    val hasSelection: Boolean get() = wholeControllers.isNotEmpty() || selectedMethods.isNotEmpty()

    fun selectedSelectors(): List<ControllerApiSelector> = buildList {
        for (group in choices) {
            if (group.whole != null && group.className in wholeControllers) add(group.whole)
            else group.methods.mapNotNullTo(this) { it.selector?.takeIf(selectedMethods::contains) }
        }
    }

    override fun getColumnCount(): Int = columns.size
    override fun getRowCount(): Int = rows.size
    override fun getColumnName(column: Int): String = columns[column]
    override fun getColumnClass(columnIndex: Int): Class<*> =
        if (columnIndex == CHECK) Boolean::class.javaObjectType else String::class.java

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? {
        val row = rows[rowIndex]
        val group = row.controller
        val method = row.method
        return when (columnIndex) {
            CHECK -> when {
                row.endpoint == null && group.whole == null -> null
                group.className in wholeControllers -> true
                else -> method != null && method in selectedMethods
            }
            DECLARATION -> if (row.endpoint == null) group.className else
                method?.let { "    ${it.methodName}(${it.parameterTypeNames.orEmpty().joinToString(", ")})" }
                    ?: "    Entire controller only"
            HTTP_METHOD -> row.endpoint?.displayMethod
            PATH -> row.endpoint?.path ?: if (group.whole != null) "Entire controller (includes future methods)" else ""
            NAME -> when {
                row.endpoint == null && group.className in existingControllers -> "Already covered by entire controller"
                row.endpoint == null -> ""
                method != null && method in existingMethods -> listOfNotNull(row.endpoint.name, "Already in sync list").joinToString(" · ")
                else -> row.endpoint.name
            }
            else -> null
        }
    }

    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean {
        val row = rows[rowIndex]
        return columnIndex == CHECK && (if (row.endpoint == null) row.controller.whole != null else row.method != null)
    }

    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
        if (aValue !is Boolean || !isCellEditable(rowIndex, columnIndex)) return
        val row = rows[rowIndex]
        if (row.endpoint == null && aValue) {
            wholeControllers.add(row.controller.className)
            row.controller.methods.mapNotNullTo(selectedMethods) { it.selector }
        } else {
            wholeControllers.remove(row.controller.className)
            row.method?.let { if (aValue) selectedMethods.add(it) else selectedMethods.remove(it) }
        }
        fireTableDataChanged()
    }

    fun selectAllMethods() {
        wholeControllers.clear()
        selectedMethods.addAll(availableMethods)
        fireTableDataChanged()
    }

    fun deselectAll() {
        wholeControllers.clear()
        selectedMethods.clear()
        fireTableDataChanged()
    }
}
