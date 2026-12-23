package com.itangcent.easyapi.core.ide.dialog

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.treeStructure.treetable.TreeTable
import com.intellij.ui.treeStructure.treetable.TreeTableModel
import com.intellij.util.ui.ThreeStateCheckBox
import com.itangcent.easyapi.core.export.ApiEndpoint
import com.itangcent.easyapi.core.export.path
import com.itangcent.easyapi.core.ide.sync.ControllerApiManifest
import com.itangcent.easyapi.core.ide.sync.ControllerApiSelector
import com.itangcent.easyapi.core.ide.sync.ControllerMethodSelector
import com.itangcent.easyapi.core.ide.sync.ControllerSelector
import com.itangcent.easyapi.core.ide.sync.GitWorkspaceStatus
import com.itangcent.easyapi.core.ide.sync.SkippedItem
import com.itangcent.easyapi.core.ide.sync.SyncControllerChoice
import com.itangcent.easyapi.core.ide.sync.SyncMethodChoice
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import java.util.Locale
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JToggleButton
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.table.TableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** Git source of the preview, including full repository and revision details for the scope tooltip. */
internal data class SyncSelectionContext(
    val scope: String,
    val warnings: List<SkippedItem>,
    val scopeDetails: String = scope,
    val workspaceStatus: GitWorkspaceStatus = GitWorkspaceStatus.CLEAN
)

/** @requires EDT */
internal fun chooseSyncSelectors(
    project: Project,
    choices: List<SyncControllerChoice>,
    existing: List<ControllerApiSelector>,
    context: SyncSelectionContext? = null
): List<ControllerMethodSelector>? {
    val model = SyncEndpointTreeModel(choices, existing)
    val dialog = SyncEndpointSelectionDialog(project, model, context)
    return if (dialog.showAndGet()) model.selectedSelectors() else null
}

/** @requires EDT */
internal class SyncEndpointSelectionDialog(
    project: Project,
    private val selection: SyncEndpointTreeModel,
    private val context: SyncSelectionContext? = null
) : DialogWrapper(project) {
    internal val search = SearchTextField(false).apply {
        textEditor.emptyText.text = "Search APIs..."
    }
    private val count = JLabel()
    private val selectAll = JButton("Select All Methods")
    private val deselectAll = JButton("Deselect All")
    private var unfilteredExpansion = emptySet<List<String>>()
    private var activeQuery = ""
    internal val table: TreeTable = object : TreeTable(selection) {
        override fun getToolTipText(event: MouseEvent): String? {
            val row = rowAtPoint(event.point)
            val column = columnAtPoint(event.point)
            if (row < 0 || column < 0) return null
            if (convertColumnIndexToModel(column) == DECLARATION) {
                val node = tree.getPathForRow(row)?.lastPathComponent
                selection.controllerName(node)?.let { return it }
            }
            return (getValueAt(row, column) as? String)?.takeIf(String::isNotBlank)
        }
    }.apply {
        setRootVisible(false)
        tree.showsRootHandles = true
        configureEndpointColumns(CHECK, HTTP_METHOD, PATH, NAME)
        columnModel.getColumn(CHECK).cellRenderer = SelectionCheckBox()
        columnModel.getColumn(DECLARATION).preferredWidth = 295
        rowHeight = 24
        emptyText.text = "No matching APIs"
        if (selection.getChildCount(selection.root) == 1) tree.expandRow(0)
    }

    internal val previewPanel = JPanel(BorderLayout(0, 6)).apply {
        val toolbar = JPanel(BorderLayout(8, 4)).apply {
            if (context != null) add(JPanel(BorderLayout(8, 4)).apply {
                add(JLabel(context.scope).apply {
                    toolTipText = context.scopeDetails.lineSequence()
                        .joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }
                }, BorderLayout.CENTER)
                add(JLabel("APIs from current workspace"), BorderLayout.EAST)
                val notice = when (context.workspaceStatus) {
                    GitWorkspaceStatus.CLEAN -> null
                    GitWorkspaceStatus.MODIFIED -> "Uncommitted changes detected. Endpoint definitions may differ from HEAD."
                    GitWorkspaceStatus.UNKNOWN -> "Could not check for uncommitted changes. Verify the endpoint definitions."
                }
                if (notice != null) add(JLabel(notice, AllIcons.General.Warning, SwingConstants.LEADING), BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(search, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.TRAILING, 4, 0)).apply {
                add(selectAll)
                add(deselectAll)
            }, BorderLayout.EAST)
        }
        add(toolbar, BorderLayout.NORTH)
        add(JScrollPane(table).apply { preferredSize = Dimension(900, 400) }, BorderLayout.CENTER)
        add(JPanel(BorderLayout(0, 4)).apply {
            if (context != null && context.warnings.isNotEmpty()) {
                add(skippedPanel(context.warnings), BorderLayout.CENTER)
            }
            add(count, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }

    init {
        title = if (context == null) "Add Selected APIs to Sync List" else "Preview API Changes"
        setOKButtonText("Add to Sync List")
        init()
        selection.selectionChanged = ::refreshSelection
        selectAll.addActionListener { selection.setVisibleMethodsSelected(true) }
        deselectAll.addActionListener { selection.setVisibleMethodsSelected(false) }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                filterTree(search.text)
            }
        })
        refreshSelection()
    }

    override fun createCenterPanel(): JComponent = previewPanel

    override fun getPreferredFocusedComponent(): JComponent = search.textEditor

    private fun skippedPanel(warnings: List<SkippedItem>): JPanel = JPanel(BorderLayout(0, 4)).apply {
        val root = DefaultMutableTreeNode()
        val groups = warnings.groupBy { it.reason }.toSortedMap()
        for ((reason, items) in groups) {
            val group = DefaultMutableTreeNode("${reason.label} (${items.size})")
            for (item in items) group.add(DefaultMutableTreeNode("${item.target}: ${item.detail}"))
            root.add(group)
        }
        val reasons = JTree(root).apply {
            isRootVisible = false
            showsRootHandles = true
            visibleRowCount = 5
            if (groups.size + warnings.size <= visibleRowCount) {
                for (row in groups.size - 1 downTo 0) expandRow(row)
            }
        }
        val summary = JLabel(root.children().asSequence().joinToString("  ·  ")).apply {
            toolTipText = text
            preferredSize = Dimension(0, preferredSize.height)
        }
        val details = JScrollPane(reasons).apply { isVisible = false }
        val toggle = JToggleButton("Skipped (${warnings.size})", UIManager.getIcon("Tree.collapsedIcon")).apply {
            selectedIcon = UIManager.getIcon("Tree.expandedIcon")
            addItemListener {
                details.isVisible = isSelected
                summary.isVisible = !isSelected
                // The scroll pane validates its own contents, but its parent must reclaim space from the table.
                details.parent.revalidate()
                details.parent.repaint()
            }
        }
        val controls = JPanel(FlowLayout(FlowLayout.LEADING, 6, 0)).apply {
            add(toggle)
            val review = warnings.count { it.reason.needsReview }
            if (review > 0) add(JLabel("$review to review", AllIcons.General.Warning, SwingConstants.LEADING))
        }
        add(JPanel(BorderLayout(6, 0)).apply {
            add(controls, BorderLayout.WEST)
            add(summary, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(details, BorderLayout.CENTER)
    }

    private fun filterTree(query: String) {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized == activeQuery) return
        val searchActive = normalized.isNotEmpty()
        val rootPath = TreePath(selection.root)
        if (searchActive && activeQuery.isEmpty()) {
            unfilteredExpansion = table.tree.getExpandedDescendants(rootPath)
                ?.toList()?.mapTo(mutableSetOf()) { it.labels() }.orEmpty()
        }

        activeQuery = normalized
        selection.filter(normalized)
        table.tree.expandPath(rootPath)
        for (controller in selection.controllerPaths()) {
            if (searchActive || controller.labels() in unfilteredExpansion) table.tree.expandPath(controller)
            if (!searchActive) {
                val node = controller.lastPathComponent
                for (index in 0 until selection.getChildCount(node)) {
                    val method = controller.pathByAddingChild(selection.getChild(node, index))
                    if (method.labels() in unfilteredExpansion) table.tree.expandPath(method)
                }
            }
        }
        refreshSelection()
    }

    private fun refreshSelection() {
        okAction.isEnabled = selection.hasSelection
        val hidden = selection.hiddenSelectionCount
        val summary = if (context == null) "${selection.selectedCount} selected"
            else "${selection.selectedCount}/${selection.methodCount} methods selected, ${selection.controllerCount} " +
                if (selection.controllerCount == 1) "controller" else "controllers"
        count.text = if (hidden > 0) "$summary ($hidden hidden)" else summary
        selectAll.text = if (activeQuery.isNotEmpty()) "Select Matches" else "Select All Methods"
        deselectAll.text = if (activeQuery.isNotEmpty()) "Deselect Matches" else "Deselect All"
        selectAll.isEnabled = selection.hasVisibleMethods
        deselectAll.isEnabled = selection.hasVisibleMethods
        table.repaint()
    }

    private fun TreePath.labels(): List<String> = path.drop(1).map(Any::toString)
}

private const val CHECK = 0
private const val DECLARATION = 1
private const val HTTP_METHOD = 2
private const val PATH = 3
private const val NAME = 4

/** @requires EDT */
internal class SyncEndpointTreeModel(
    private val choices: List<SyncControllerChoice>,
    existing: List<ControllerApiSelector>
) : DefaultTreeModel(DefaultMutableTreeNode()), TreeTableModel {
    private class Node(
        label: String,
        val selectors: List<ControllerMethodSelector> = emptyList(),
        val routes: List<ApiEndpoint> = emptyList(),
        val coverage: String? = null,
        val controllerName: String? = null
    ) : DefaultMutableTreeNode(label)

    private val columns = listOf("", "Controller / method", "HTTP", "Path", "Name / sync list")
    private val nameCounts = choices.groupingBy { it.className.substringAfterLast('.') }.eachCount()
    private val availableMethods = choices.flatMap { choice -> choice.methods.mapNotNull { it.selector } }.distinct()
    private val selectedMethods = availableMethods.toMutableSet()
    private val existingByController = existing.groupBy { it.className }
    private var visibleMethods = emptyList<ControllerMethodSelector>()

    var selectionChanged: () -> Unit = {}
    val controllerCount: Int get() = choices.size
    val methodCount: Int get() = availableMethods.size
    val selectedCount: Int get() = selectedMethods.size
    val hasSelection: Boolean get() = selectedMethods.isNotEmpty()
    val hasVisibleMethods: Boolean get() = visibleMethods.isNotEmpty()
    val hiddenSelectionCount: Int get() = selectedCount - visibleMethods.count(selectedMethods::contains)

    init {
        filter("")
    }

    fun selectedSelectors(): List<ControllerMethodSelector> = availableMethods.filter(selectedMethods::contains)

    fun controllerName(node: Any?): String? = (node as? Node)?.controllerName

    fun controllerPaths(): List<TreePath> = (0 until getChildCount(root)).map {
        TreePath(arrayOf(root, getChild(root, it)))
    }

    fun filter(query: String) {
        val words = query.trim().lowercase(Locale.ROOT).split(Regex("""\s+""")).filter(String::isNotEmpty)
        val newVisible = mutableListOf<ControllerMethodSelector>()
        val rootNode = root as DefaultMutableTreeNode
        rootNode.removeAllChildren()
        for (choice in choices) {
            val matches = choice.methods.filter { matchesSearch(choice.className, it, words) }
            if (matches.isEmpty()) continue
            val selectors = matches.mapNotNull { it.selector }
            val coverage = if (existingByController[choice.className].orEmpty().any { it is ControllerSelector }) {
                "Already covered by entire controller"
            } else null
            val shortName = choice.className.substringAfterLast('.')
            val name = if (nameCounts[shortName] == 1) shortName else choice.className
            val controller = Node("$name (${matches.size})", selectors, coverage = coverage, controllerName = choice.className)
            for (method in matches) controller.add(methodNode(method))
            rootNode.add(controller)
            newVisible.addAll(selectors)
        }
        visibleMethods = newVisible.distinct()
        reload()
    }

    fun setVisibleMethodsSelected(selected: Boolean) = setSelected(visibleMethods, selected)

    override fun getColumnCount(): Int = columns.size
    override fun getColumnName(column: Int): String = columns[column]
    override fun getColumnClass(column: Int): Class<*> = when (column) {
        CHECK -> Boolean::class.javaObjectType
        DECLARATION -> TreeTableModel::class.java
        else -> String::class.java
    }

    override fun getValueAt(node: Any, column: Int): Any? {
        val item = node as? Node ?: return null
        return when (column) {
            CHECK -> when {
                item.selectors.isEmpty() -> null
                item.selectors.all(selectedMethods::contains) -> true
                item.selectors.none(selectedMethods::contains) -> false
                else -> null
            }
            DECLARATION -> item.userObject
            HTTP_METHOD -> item.routes.map(ApiEndpoint::displayMethod).distinct().joinToString(", ")
            PATH -> item.routes.joinToString(" · ") { it.path }
            NAME -> (item.routes.mapNotNull { it.name }.distinct() + listOfNotNull(item.coverage)).joinToString(" · ")
            else -> null
        }
    }

    override fun isCellEditable(node: Any, column: Int): Boolean =
        column == CHECK && node is Node && node.selectors.isNotEmpty()

    override fun setValueAt(value: Any?, node: Any, column: Int) {
        if (value is Boolean && column == CHECK && node is Node) setSelected(node.selectors, value)
    }

    override fun setTree(tree: JTree) = Unit

    private fun setSelected(methods: List<ControllerMethodSelector>, selected: Boolean) {
        if (selected) selectedMethods.addAll(methods) else selectedMethods.removeAll(methods.toSet())
        selectionChanged()
    }

    private fun methodNode(method: SyncMethodChoice): Node {
        val selector = method.selector
        val signature = selector?.signature() ?: "No selectable method signature"
        val coverage = if (selector != null && existingByController[selector.className].orEmpty().any {
                ControllerApiManifest.covers(it, selector)
            }) "Already in sync list" else null
        return Node(signature, listOfNotNull(selector), method.endpoints, coverage).apply {
            if (method.endpoints.size > 1) {
                for (endpoint in method.endpoints) add(Node("Route", routes = listOf(endpoint)))
            }
        }
    }

    private fun matchesSearch(className: String, method: SyncMethodChoice, words: List<String>): Boolean {
        if (words.isEmpty()) return true
        val declaration = "$className ${method.selector?.signature().orEmpty()}"
        return method.endpoints.any { endpoint ->
            val text = "$declaration ${endpoint.displayMethod} ${endpoint.path} ${endpoint.name.orEmpty()}".lowercase(Locale.ROOT)
            words.all(text::contains)
        }
    }

    private fun ControllerMethodSelector.signature(): String =
        "$methodName(${parameterTypeNames.orEmpty().joinToString(", ")})"
}

private class SelectionCheckBox : ThreeStateCheckBox(), TableCellRenderer {
    private val emptyCell = JPanel()

    init {
        horizontalAlignment = SwingConstants.CENTER
        isOpaque = true
    }

    override fun getTableCellRendererComponent(
        table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
    ): JComponent {
        val cellBackground = if (isSelected) table.selectionBackground else table.background
        if (!table.isCellEditable(row, column)) return emptyCell.apply { background = cellBackground }
        state = when (value) {
            true -> State.SELECTED
            false -> State.NOT_SELECTED
            else -> State.DONT_CARE
        }
        background = cellBackground
        foreground = if (isSelected) table.selectionForeground else table.foreground
        return this
    }
}
