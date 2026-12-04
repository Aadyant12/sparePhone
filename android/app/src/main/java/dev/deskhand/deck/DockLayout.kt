package dev.deskhand.deck

import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.obj
import dev.deskhand.core.str
import kotlinx.serialization.json.JsonObject

/** A deck button resolved from the stored layout; JS only ever sends the button's id. */
data class DeckButton(val id: String, val label: String, val target: String, val action: DeckAction)

/**
 * The dock layout (stored as JSON, edited on the dock's settings page). Deck buttons are looked up
 * here by id, so the page can't make a button do anything the saved layout doesn't say.
 *
 * {
 *   "widgets":   [ {"type":"value"|"list"|"button"|"health"|"laptop", ...} ],
 *   "deckPages": [ {"match":"Code","label":"VS Code","buttons":[{"label","action":{...}}]} ],  // laptop deck, by active app
 *   "workDeck":  {"buttons":[{"label","action":{...}}]}                                          // Bluetooth keyboard deck
 * }
 * Button ids: "w:<widget index>", "d:<page index>:<button index>", "k:<button index>".
 */
class DockLayout(val json: JsonObject) {

    fun button(id: String): DeckButton? {
        val parts = id.split(':')
        return try {
            when (parts[0]) {
                "w" -> {
                    val w = json.arr("widgets")?.get(parts[1].toInt()) as? JsonObject ?: return null
                    val a = w.obj("action") ?: return null
                    DeckButton(id, w.str("label") ?: "", w.str("deck") ?: "laptop", DeckAction.fromJson(a))
                }
                "d" -> {
                    val page = json.arr("deckPages")?.get(parts[1].toInt()) as? JsonObject ?: return null
                    val b = page.arr("buttons")?.get(parts[2].toInt()) as? JsonObject ?: return null
                    DeckButton(id, b.str("label") ?: "", "laptop", DeckAction.fromJson(b.obj("action") ?: return null))
                }
                "k" -> {
                    val b = json.obj("workDeck")?.arr("buttons")?.get(parts[1].toInt()) as? JsonObject ?: return null
                    DeckButton(id, b.str("label") ?: "", "work", DeckAction.fromJson(b.obj("action") ?: return null))
                }
                else -> null
            }
        } catch (e: IndexOutOfBoundsException) {
            null
        } catch (e: NumberFormatException) {
            null
        }
    }

    /** Skill-run button widgets: "w:<i>" with a "run" field. */
    fun runSkillOf(id: String): String? {
        val parts = id.split(':')
        if (parts.size != 2 || parts[0] != "w") return null
        val w = json.arr("widgets")?.getOrNull(parts[1].toIntOrNull() ?: return null) as? JsonObject ?: return null
        return w.str("run")
    }

    companion object {
        private val WIDGET_TYPES = setOf("value", "list", "button", "health", "laptop")

        /** Checks a layout before saving; returns problems (empty = valid). */
        fun validate(o: JsonObject): List<String> {
            val p = mutableListOf<String>()
            o.arr("widgets")?.forEachIndexed { i, el ->
                val w = el as? JsonObject ?: return@forEachIndexed run { p += "widgets[$i] must be an object" }
                val t = w.str("type")
                if (t !in WIDGET_TYPES) p += "widgets[$i].type must be one of $WIDGET_TYPES"
                if (t == "value" && (w.str("skill") == null || w.str("output") == null)) p += "widgets[$i] (value) needs skill and output"
                if (t == "button") {
                    val hasRun = w.str("run") != null
                    val a = w.obj("action")
                    if (hasRun == (a != null)) p += "widgets[$i] (button) needs exactly one of run or action"
                    if (a != null) runCatching { DeckAction.fromJson(a) }.onFailure { p += "widgets[$i].action: ${it.message}" }
                    w.str("deck")?.let { if (it !in setOf("laptop", "work")) p += "widgets[$i].deck must be laptop or work" }
                }
            } ?: run { p += "widgets must be an array" }
            o.arr("deckPages")?.forEachIndexed { i, el ->
                val page = el as? JsonObject ?: return@forEachIndexed run { p += "deckPages[$i] must be an object" }
                page.arr("buttons")?.forEachIndexed { j, b ->
                    val a = (b as? JsonObject)?.obj("action")
                    if (a == null) p += "deckPages[$i].buttons[$j] needs an action"
                    else runCatching { DeckAction.fromJson(a) }.onFailure { p += "deckPages[$i].buttons[$j]: ${it.message}" }
                }
            }
            o.obj("workDeck")?.arr("buttons")?.forEachIndexed { j, b ->
                val a = (b as? JsonObject)?.obj("action")
                if (a == null) p += "workDeck.buttons[$j] needs an action"
                else runCatching {
                    val act = DeckAction.fromJson(a)
                    require(act is DeckAction.Keys || act is DeckAction.Media || act is DeckAction.Text) { "the work deck can only send keys, media keys or text" }
                }.onFailure { p += "workDeck.buttons[$j]: ${it.message}" }
            }
            return p
        }

        fun parse(text: String): DockLayout = DockLayout(J.parseObject(text))
    }
}
