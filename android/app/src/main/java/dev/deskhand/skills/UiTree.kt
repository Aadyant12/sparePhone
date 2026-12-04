package dev.deskhand.skills

import dev.deskhand.core.arr
import dev.deskhand.core.bool
import dev.deskhand.core.int
import dev.deskhand.core.long
import dev.deskhand.core.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class Bounds(val l: Int, val t: Int, val r: Int, val b: Int) {
    val cx: Int get() = (l + r) / 2
    val cy: Int get() = (t + b) / 2
    val w: Int get() = r - l
    val h: Int get() = b - t
    val area: Long get() = w.toLong().coerceAtLeast(0) * h.toLong().coerceAtLeast(0)
    val isEmpty: Boolean get() = w <= 0 || h <= 0
}

/**
 * One visible accessibility node. `ref` (n1, n2, ...) is only valid for the dump it came from;
 * `parent` is the ref of the nearest *included* ancestor (empty layout containers are skipped).
 */
data class UiNode(
    val ref: String,
    val parent: String?,
    val depth: Int,
    val id: String?,
    val text: String?,
    val desc: String?,
    val cls: String?,
    val bounds: Bounds,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
) {
    /** The text a `read` step returns: visible text, falling back to the content description. */
    val value: String? get() = text?.takeIf { it.isNotBlank() } ?: desc?.takeIf { it.isNotBlank() }

    val simpleClass: String? get() = cls?.substringAfterLast('.')

    val shortId: String? get() = id?.substringAfter(":id/")

    fun toJson(): JsonObject = buildJsonObject {
        put("ref", ref)
        parent?.let { put("p", it) }
        put("d", depth)
        id?.let { put("id", it) }
        text?.let { put("text", it) }
        desc?.let { put("desc", it) }
        cls?.let { put("class", it) }
        put("bounds", buildJsonArray { add(JsonPrimitive(bounds.l)); add(JsonPrimitive(bounds.t)); add(JsonPrimitive(bounds.r)); add(JsonPrimitive(bounds.b)) })
        if (clickable) put("clickable", true)
        if (editable) put("editable", true)
        if (scrollable) put("scrollable", true)
        if (checkable) put("checkable", true)
        if (checked) put("checked", true)
        if (password) put("password", true)
        if (!enabled) put("enabled", false)
    }

    companion object {
        fun fromJson(o: JsonObject): UiNode {
            val b = o.arr("bounds")?.map { it.jsonPrimitive.int } ?: listOf(0, 0, 0, 0)
            return UiNode(
                ref = o.str("ref") ?: "",
                parent = o.str("p"),
                depth = o.int("d") ?: 0,
                id = o.str("id"),
                text = o.str("text"),
                desc = o.str("desc"),
                cls = o.str("class"),
                bounds = Bounds(b[0], b[1], b[2], b[3]),
                clickable = o.bool("clickable") ?: false,
                editable = o.bool("editable") ?: false,
                scrollable = o.bool("scrollable") ?: false,
                checkable = o.bool("checkable") ?: false,
                checked = o.bool("checked") ?: false,
                password = o.bool("password") ?: false,
                enabled = o.bool("enabled") ?: true,
            )
        }
    }
}

data class UiTree(
    val pkg: String?,
    val nodes: List<UiNode>,
    val width: Int = 0,
    val height: Int = 0,
    val capturedAt: Long = 0,
) {
    private val byRef: Map<String, UiNode> by lazy { nodes.associateBy { it.ref } }

    fun node(ref: String): UiNode? = byRef[ref]

    fun children(ref: String): List<UiNode> = nodes.filter { it.parent == ref }

    fun siblings(n: UiNode): List<UiNode> = if (n.parent == null) emptyList() else nodes.filter { it.parent == n.parent && it.ref != n.ref }

    val hasPasswordField: Boolean get() = nodes.any { it.password }

    /**
     * A rough identity for "which screen is this": package plus the set of resource IDs (or, for apps
     * without IDs, the classes and descriptions of actionable nodes). Dynamic text is ignored.
     */
    fun signature(): Set<String> {
        val ids = nodes.mapNotNull { it.id }.toSet()
        val base = if (ids.size >= 3) ids else nodes.filter { it.clickable || it.editable || it.scrollable }
            .map { (it.simpleClass ?: "") + "|" + (it.desc ?: "") }.toSet() + ids
        return base.map { "${pkg}:$it" }.toSet()
    }

    /** Jaccard similarity of two screen signatures (1.0 = same screen). */
    fun similarity(other: UiTree): Double {
        val a = signature()
        val b = other.signature()
        if (a.isEmpty() && b.isEmpty()) return if (pkg == other.pkg) 1.0 else 0.0
        val inter = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    /** Exact content fingerprint, used to notice that a scroll did nothing. */
    fun contentHash(): Int = nodes.joinToString("\u0001") { "${it.id}|${it.text}|${it.desc}|${it.bounds}" }.hashCode()

    fun toJson(): JsonObject = buildJsonObject {
        pkg?.let { put("pkg", it) }
        put("w", width)
        put("h", height)
        put("capturedAt", capturedAt)
        put("nodes", JsonArray(nodes.map { it.toJson() }))
    }

    /**
     * Compact one-line-per-node rendering for the LLM: far fewer tokens than JSON.
     * Example: `n12 Button "Orders" #orders_tab [click] @120,340`
     */
    fun toPromptText(maxNodes: Int = 250): String {
        val sb = StringBuilder()
        sb.append("app=").append(pkg ?: "?").append(" screen=").append(width).append('x').append(height).append('\n')
        val minDepth = nodes.minOfOrNull { it.depth } ?: 0
        nodes.take(maxNodes).forEach { n ->
            repeat(((n.depth - minDepth).coerceIn(0, 8))) { sb.append(' ') }
            sb.append(n.ref).append(' ').append(n.simpleClass ?: "View")
            n.text?.takeIf { it.isNotBlank() }?.let { sb.append(" \"").append(clip(it)).append('"') }
            n.desc?.takeIf { it.isNotBlank() && it != n.text }?.let { sb.append(" desc=\"").append(clip(it)).append('"') }
            n.shortId?.let { sb.append(" #").append(it) }
            val flags = buildList {
                if (n.clickable) add("click")
                if (n.editable) add("edit")
                if (n.scrollable) add("scroll")
                if (n.checkable) add(if (n.checked) "checked" else "unchecked")
                if (n.password) add("password")
                if (!n.enabled) add("disabled")
            }
            if (flags.isNotEmpty()) sb.append(" [").append(flags.joinToString(",")).append(']')
            sb.append(" @").append(n.bounds.cx).append(',').append(n.bounds.cy)
            sb.append('\n')
        }
        if (nodes.size > maxNodes) sb.append("... ").append(nodes.size - maxNodes).append(" more nodes omitted\n")
        return sb.toString()
    }

    /** ~3.5 characters per token for this kind of text. */
    fun estimateTokens(): Int = toPromptText().length * 2 / 7

    companion object {
        private fun clip(s: String, max: Int = 120): String {
            val one = s.replace('\n', ' ').replace('"', '\'')
            return if (one.length <= max) one else one.take(max) + "…"
        }

        fun fromJson(o: JsonObject): UiTree = UiTree(
            pkg = o.str("pkg"),
            nodes = o.arr("nodes")?.map { UiNode.fromJson(it as JsonObject) } ?: emptyList(),
            width = o.int("w") ?: 0,
            height = o.int("h") ?: 0,
            capturedAt = o.long("capturedAt") ?: 0,
        )

        val EMPTY = UiTree(null, emptyList())
    }
}
