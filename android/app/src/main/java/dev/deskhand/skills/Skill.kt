package dev.deskhand.skills

/*
 * The skill format: the contract every part of Deskhand shares (see CLAUDE.md, "Skill format").
 * Plain Kotlin classes; SkillCodec maps them to and from JSON and validates them.
 */

enum class SkillKind { READ, ACT }

enum class Risk { LOW, MEDIUM, HIGH }

data class AppRef(val pkg: String, val minVersionSeen: String? = null)

data class Param(
    val name: String,
    val type: String = "string", // string | number | integer | boolean
    val required: Boolean = false,
    val default: String? = null,
    val description: String? = null,
)

/**
 * Matches accessibility nodes. Fields are ANDed. Preference order when generating selectors:
 * id, desc, text/textContains, class, index. `sibling` is a Deskhand extension: the node must share
 * its parent with a node matching that selector (anchors a value next to a stable label).
 */
data class Selector(
    val id: String? = null,
    val desc: String? = null,
    val text: String? = null,
    val textContains: String? = null,
    val cls: String? = null,
    val index: Int? = null,
    val sibling: Selector? = null,
    /** Only matches checkable nodes in this on/off state (switches, checkboxes, tabs). */
    val checked: Boolean? = null,
) {
    val hasPrimaryField: Boolean get() = id != null || desc != null || text != null || textContains != null || cls != null

    /** All template-able strings, for checking {{param}} references. */
    fun strings(): List<String> = listOfNotNull(id, desc, text, textContains, cls) + (sibling?.strings() ?: emptyList())

    override fun toString(): String = SkillCodec.selectorToJson(this).toString()
}

sealed class Step {
    abstract val op: String
    abstract val optional: Boolean

    data class Launch(val pkg: String, val fresh: Boolean = false, override val optional: Boolean = false) : Step() {
        override val op get() = "launch"
    }

    data class WaitFor(val sel: Selector, val timeoutMs: Long = 8000, override val optional: Boolean = false) : Step() {
        override val op get() = "waitFor"
    }

    /** `commit` marks the final irreversible tap of an act skill; dry runs stop before it. */
    data class Tap(
        val sel: Selector,
        val timeoutMs: Long? = null,
        val commit: Boolean = false,
        override val optional: Boolean = false,
    ) : Step() {
        override val op get() = "tap"
    }

    data class Type(val sel: Selector, val text: String, val timeoutMs: Long? = null, override val optional: Boolean = false) : Step() {
        override val op get() = "type"
    }

    data class ScrollTo(
        val container: Selector?,
        val sel: Selector,
        val maxScrolls: Int = 10,
        val direction: String = "down",
        override val optional: Boolean = false,
    ) : Step() {
        override val op get() = "scrollTo"
    }

    /** `extract` (extension): regex applied to the node text; group 1 if present, else the whole match. */
    data class Read(
        val sel: Selector,
        val into: String,
        val extract: String? = null,
        val timeoutMs: Long? = null,
        override val optional: Boolean = false,
    ) : Step() {
        override val op get() = "read"
    }

    data class Back(override val optional: Boolean = false) : Step() {
        override val op get() = "back"
    }

    data class Home(override val optional: Boolean = false) : Step() {
        override val op get() = "home"
    }

    data class Assert(val sel: Selector, val present: Boolean = true, val timeoutMs: Long? = null, override val optional: Boolean = false) : Step() {
        override val op get() = "assert"
    }

    data class ConfirmGate(val summary: String) : Step() {
        override val op get() = "confirmGate"
        override val optional: Boolean get() = false
    }

    /** Selectors this step uses (for templating checks and repair). */
    fun selectors(): List<Selector> = when (this) {
        is WaitFor -> listOf(sel)
        is Tap -> listOf(sel)
        is Type -> listOf(sel)
        is ScrollTo -> listOfNotNull(container, sel)
        is Read -> listOf(sel)
        is Assert -> listOf(sel)
        else -> emptyList()
    }

    /** The selector that identifies this step's target node, if any. */
    val target: Selector?
        get() = when (this) {
            is WaitFor -> sel
            is Tap -> sel
            is Type -> sel
            is ScrollTo -> sel
            is Read -> sel
            is Assert -> sel
            else -> null
        }
}

data class OutputSpec(
    val type: String = "string", // string | number | integer | boolean
    val pattern: String? = null,
    val enum: List<String>? = null,
    val minLength: Int? = null,
    val required: Boolean = true,
)

data class Schedule(val refreshMinutes: Int? = null, val nightlyCheck: Boolean = false)

data class Skill(
    val id: String,
    val version: Int,
    val name: String,
    val app: AppRef,
    val kind: SkillKind,
    val risk: Risk,
    val params: List<Param>,
    val steps: List<Step>,
    val outputs: Map<String, OutputSpec>,
    val schedule: Schedule = Schedule(),
    val description: String? = null,
) {
    fun withVersion(v: Int) = copy(version = v)
    fun param(name: String) = params.firstOrNull { it.name == name }
}
