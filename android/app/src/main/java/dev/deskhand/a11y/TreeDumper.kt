package dev.deskhand.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import dev.deskhand.skills.Bounds
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree

/**
 * Turns the accessibility node tree into the compact UiTree: visible nodes only, refs n1..nN in
 * document order, empty layout containers skipped (their children are kept and re-parented to the
 * nearest included ancestor). Keeps the AccessibilityNodeInfo for each ref so actions can use it.
 */
class TreeDumper(private val maxNodes: Int = 600, private val maxDepth: Int = 60, private val maxVisited: Int = 5000) {

    class Result(val tree: UiTree, val refs: Map<String, AccessibilityNodeInfo>)

    fun dump(root: AccessibilityNodeInfo, screenW: Int, screenH: Int, now: Long): Result {
        val nodes = ArrayList<UiNode>()
        val refs = HashMap<String, AccessibilityNodeInfo>()
        val screen = Rect(0, 0, screenW, screenH)
        val rect = Rect()
        var visited = 0

        fun visit(n: AccessibilityNodeInfo, parentRef: String?, depth: Int) {
            if (nodes.size >= maxNodes || depth > maxDepth || ++visited > maxVisited) return
            if (!n.isVisibleToUser) return
            n.getBoundsInScreen(rect)
            val onScreen = rect.intersect(screen) && rect.width() > 0 && rect.height() > 0
            val text = n.text?.toString()?.takeIf { it.isNotBlank() }
            var desc = n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            if (desc == null && n.isEditable) desc = n.hintText?.toString()?.takeIf { it.isNotBlank() }
            val clickable = n.isClickable || n.isLongClickable
            val include = onScreen && (text != null || desc != null || clickable || n.isEditable || n.isScrollable || n.isCheckable)
            var myRef = parentRef
            if (include) {
                val ref = "n" + (nodes.size + 1)
                nodes += UiNode(
                    ref = ref,
                    parent = parentRef,
                    depth = depth,
                    id = n.viewIdResourceName,
                    text = text,
                    desc = desc,
                    cls = n.className?.toString(),
                    bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
                    clickable = clickable,
                    editable = n.isEditable,
                    scrollable = n.isScrollable,
                    checkable = n.isCheckable,
                    checked = n.isChecked,
                    password = n.isPassword,
                    enabled = n.isEnabled,
                )
                refs[ref] = n
                myRef = ref
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                visit(c, myRef, depth + 1)
            }
        }

        visit(root, null, 0)
        return Result(UiTree(root.packageName?.toString(), nodes, screenW, screenH, now), refs)
    }
}
