package space.ditto.web.ui

import kotlinx.browser.document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import kotlin.math.roundToInt

/**
 * Where a row of a tree was let go: under [parent] ("" is the top), after its child [after], as the first when that is
 * "", or as the last when it is null.
 */
data class TreeDrop(val moved: String, val parent: String, val after: String?)

/** How far a level of a tree is moved in, in px. */
const val TREE_INDENT = 16

/** Space before the rows of the top level, in px. */
const val TREE_EDGE = 8

private fun parentOf(path: String) = path.substringBeforeLast('/', "")
private fun depthOf(path: String) = path.count { it == '/' }

/**
 * Moving rows of a tree by dragging ([carryRows]). A row's `data-drag` is its path, as in `a/b`, and the rows under it move
 * along. Between two rows a line shows the place, and moving left or right there picks the level. On the middle of a row
 * it goes under that row. A row that can't be moved itself has its path in `data-drop` instead.
 */
fun treeByDragging(list: HTMLElement, onDrop: (TreeDrop) -> Unit): () -> Unit = carryRows(list, TreeLanding(list, onDrop), card = false)

private class TreeLanding(val list: HTMLElement, val onDrop: (TreeDrop) -> Unit) : Landing {
    private var moved = ""
    private var from: TreeDrop? = null
    private var hidden: List<HTMLElement> = emptyList()
    private var line: HTMLElement? = null
    private var into: HTMLElement? = null
    private var now: TreeDrop? = null
    private var startX: Double? = null

    private fun path(row: Element) = (row.getAttribute("data-drag") ?: row.getAttribute("data-drop")).orEmpty()
    private fun rows() = list.querySelectorAll("[data-drag], [data-drop]").asList().map { it as HTMLElement }

    override fun lift(row: HTMLElement) {
        moved = path(row)
        val all = rows()
        val before = all.takeWhile { it !== row }.lastOrNull { parentOf(path(it)) == parentOf(moved) }
        from = TreeDrop(moved, parentOf(moved), before?.let(::path).orEmpty())
        hidden = all.filter { path(it).startsWith("$moved/") }
        hidden.forEach { it.classList.add("carried") }
        // The only row keeps its room, or there would be no way back.
        if (all.size == hidden.size + 1) row.classList.add("alone")
        line = (document.createElement("div") as HTMLElement).also { it.className = "dropline"; it.style.display = "none"; document.body?.appendChild(it) }
    }

    override fun aim(x: Double, y: Double): Boolean {
        val shift = ((x - (startX ?: x.also { startX = it })) / TREE_INDENT).roundToInt()
        val rows = rows().filter { path(it) != moved && it !in hidden }
        into?.classList?.remove("dropinto")
        into = null
        now = null
        line?.style?.display = "none"
        if (rows.isEmpty()) return true
        val at = rows.indexOfFirst { it.getBoundingClientRect().bottom > y }.let { if (it < 0) rows.size else it }
        val over = rows.getOrNull(at)?.getBoundingClientRect()
        val part = if (over == null) 0.0 else (y - over.top) / over.height
        if (part in 0.3..0.7) {
            into = rows[at].also { it.classList.add("dropinto") }
            now = TreeDrop(moved, path(rows[at]), null)
            return true
        }
        val gap = if (part > 0.7) at + 1 else at
        val above = rows.getOrNull(gap - 1)
        val below = rows.getOrNull(gap)
        val abovePath = above?.let(::path)
        val belowPath = below?.let(::path)
        val lowest = belowPath?.let(::depthOf) ?: 0
        val depth = when {
            abovePath == null -> 0
            belowPath != null && parentOf(belowPath) == abovePath -> lowest
            else -> (depthOf(moved) + shift).coerceIn(lowest, maxOf(lowest, depthOf(abovePath)))
        }
        now = when {
            abovePath == null -> TreeDrop(moved, "", "")
            depth > depthOf(abovePath) -> TreeDrop(moved, abovePath, "")
            else -> abovePath.split('/').take(depth + 1).joinToString("/").let { TreeDrop(moved, parentOf(it), it) }
        }
        val box = list.getBoundingClientRect()
        val left = box.left + TREE_EDGE + depth * TREE_INDENT
        line?.style?.let {
            it.display = ""
            it.left = "${left}px"
            it.width = "${box.right - left}px"
            it.top = "${above?.getBoundingClientRect()?.bottom ?: below!!.getBoundingClientRect().top}px"
        }
        return true
    }

    override fun lands() = now != null && now != from
    override fun mark(): Element? = into ?: line?.takeIf { it.style.display != "none" }

    override fun drop() {
        now?.let(onDrop)
    }

    override fun end() {
        hidden.forEach { it.classList.remove("carried") }
        list.querySelectorAll(".alone").asList().forEach { (it as Element).classList.remove("alone") }
        into?.classList?.remove("dropinto")
        line?.remove()
        line = null; into = null; now = null; from = null; startX = null; hidden = emptyList(); moved = ""
    }
}
