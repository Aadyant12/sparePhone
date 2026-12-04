package dev.deskhand.skills

/** Matches selectors against a UiTree. Shared by the runner, compiler, teacher and repairer. */
object SelectorMatcher {

    /** Nodes matching all fields except `index`, in document order. */
    fun candidates(tree: UiTree, sel: Selector): List<UiNode> = tree.nodes.filter { matchesNode(tree, it, sel) }

    /** Applies `index` (nth match) on top of [candidates]. */
    fun find(tree: UiTree, sel: Selector): List<UiNode> {
        val c = candidates(tree, sel)
        val idx = sel.index ?: return c
        return if (idx < c.size) listOf(c[idx]) else emptyList()
    }

    fun findOne(tree: UiTree, sel: Selector): UiNode? = find(tree, sel).firstOrNull()

    /** True if the selector picks exactly this node and nothing else. */
    fun isUnique(tree: UiTree, sel: Selector, target: UiNode): Boolean {
        val f = find(tree, sel)
        return f.size == 1 && f[0].ref == target.ref
    }

    fun matchesNode(tree: UiTree, n: UiNode, sel: Selector): Boolean {
        if (sel.id != null && !idMatches(n.id, sel.id)) return false
        if (sel.desc != null && n.desc?.trim() != sel.desc.trim()) return false
        if (sel.text != null && n.text?.trim() != sel.text.trim()) return false
        if (sel.textContains != null) {
            val t = n.text ?: return false
            if (!t.contains(sel.textContains, ignoreCase = true)) return false
        }
        if (sel.cls != null && !classMatches(n.cls, sel.cls)) return false
        if (sel.checked != null && (!n.checkable || n.checked != sel.checked)) return false
        if (sel.sibling != null) {
            val parent = n.parent ?: return false
            val sib = sel.sibling
            if (tree.nodes.none { it.parent == parent && it.ref != n.ref && matchesNode(tree, it, sib.copy(index = null)) }) return false
        }
        return true
    }

    /** Full IDs ("com.app:id/title") match exactly; short IDs ("title") match any package. */
    fun idMatches(nodeId: String?, selId: String): Boolean {
        if (nodeId == null) return false
        if (selId.contains(":id/")) return nodeId == selId
        return nodeId == selId || nodeId.endsWith(":id/$selId")
    }

    /** Full class names match exactly; simple names ("Button") match the last segment. */
    fun classMatches(nodeCls: String?, selCls: String): Boolean {
        if (nodeCls == null) return false
        if (selCls.contains('.')) return nodeCls == selCls
        return nodeCls.substringAfterLast('.') == selCls
    }
}
