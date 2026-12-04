package dev.deskhand.teach

import dev.deskhand.core.Clock
import dev.deskhand.core.J
import dev.deskhand.core.int
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.bool
import dev.deskhand.llm.ContentBlock
import dev.deskhand.llm.ToolDef
import dev.deskhand.llm.ToolExecutor
import dev.deskhand.llm.ToolOutcome
import dev.deskhand.skills.BridgeAction
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/**
 * The phone-control tools the LLM gets while teaching or repairing. Every action is logged as a
 * TraceStep with the full attributes of the node it touched and the screen it saw, which is what
 * the compiler needs to build stable selectors afterwards.
 */
class AgentTools(
    private val bridge: ScreenBridge,
    private val kind: SkillKind,
    private val clock: Clock = Clock.System,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val settleMs: Long = 700,
    private val maxNodes: Int = 250,
) : ToolExecutor {

    val steps = mutableListOf<TraceStep>()
    val reads = linkedMapOf<String, String>()
    var lastTree: UiTree? = null
        private set
    var finalNode: UiNode? = null
        private set
    var finalTree: UiTree? = null
        private set
    var doneSummary: String? = null
        private set
    var gaveUpReason: String? = null
        private set

    private fun log(tool: String, args: JsonObject, ok: Boolean, message: String, node: UiNode? = null, tree: UiTree? = null) {
        steps += TraceStep(steps.size, tool, args, ok, message, node, tree, clock.now())
    }

    private suspend fun observeTree(): UiTree = bridge.dumpTree().also { lastTree = it }

    private suspend fun screenText(prefix: String): ToolOutcome {
        sleep(settleMs)
        val t = observeTree()
        return ToolOutcome.text("$prefix\n${t.toPromptText(maxNodes)}", prunable = true)
    }

    private suspend fun requireNode(input: JsonObject, key: String = "ref"): Pair<UiNode?, String?> {
        val ref = input.str(key) ?: return null to "Missing '$key'."
        val tree = lastTree ?: observeTree()
        val node = tree.node(ref) ?: return null to "No node $ref on the current screen. Refs change after every action; use the latest screen."
        return node to null
    }

    /** Taps that look final/irreversible are refused in act skills: the agent must stop before them. */
    private fun looksIrreversible(n: UiNode): Boolean {
        val label = listOfNotNull(n.text, n.desc).joinToString(" ").trim()
        return IRREVERSIBLE.containsMatchIn(label)
    }

    override suspend fun execute(name: String, input: JsonObject): ToolOutcome {
        when (name) {
            "observe" -> {
                val wait = (input.int("wait_ms") ?: 0).coerceIn(0, 5000)
                if (wait > 0) sleep(wait.toLong())
                val t = observeTree()
                val blocks = mutableListOf<ContentBlock>(ContentBlock.Text(t.toPromptText(maxNodes)))
                if (input.bool("screenshot") == true) {
                    val jpeg = bridge.screenshot()
                    blocks += if (jpeg != null) ContentBlock.Image(jpeg) else ContentBlock.Text("(screenshot unavailable)")
                }
                return ToolOutcome(blocks, prunable = true)
            }
            "tap" -> {
                val (node, err) = requireNode(input)
                if (node == null) return ToolOutcome.error(err!!)
                val before = lastTree
                if (kind == SkillKind.ACT && looksIrreversible(node)) {
                    return ToolOutcome.error(
                        "'${node.text ?: node.desc}' looks like the final irreversible action. Do not tap it: " +
                            "call done with final_ref=\"${node.ref}\" instead.",
                    )
                }
                val r = bridge.act(BridgeAction.Tap(node.ref))
                log("tap", input, r.ok, r.message, node, before)
                if (!r.ok) return ToolOutcome.error("Tap failed: ${r.message}")
                return screenText("Tapped ${node.ref}. Current screen:")
            }
            "type" -> {
                val (node, err) = requireNode(input)
                if (node == null) return ToolOutcome.error(err!!)
                val text = input.str("text") ?: return ToolOutcome.error("Missing 'text'.")
                val before = lastTree
                val r = bridge.act(BridgeAction.SetText(node.ref, text))
                log("type", input, r.ok, r.message, node, before)
                if (!r.ok) return ToolOutcome.error("Typing failed: ${r.message}")
                return screenText("Typed into ${node.ref}. Current screen:")
            }
            "scroll" -> {
                val dir = input.str("direction") ?: "down"
                if (dir !in setOf("up", "down", "left", "right")) return ToolOutcome.error("direction must be up, down, left or right")
                val ref = input.str("ref")
                val tree = lastTree ?: observeTree()
                val node = ref?.let { tree.node(it) ?: return ToolOutcome.error("No node $it on the current screen.") }
                val r = bridge.act(BridgeAction.Scroll(node?.ref, dir))
                log("scroll", input, r.ok, r.message, node, tree)
                if (!r.ok) return ToolOutcome.error("Scroll failed: ${r.message}")
                return screenText("Scrolled $dir. Current screen:")
            }
            "back" -> {
                val before = lastTree
                val r = bridge.act(BridgeAction.Back)
                log("back", input, r.ok, r.message, null, before)
                return screenText("Pressed Back. Current screen:")
            }
            "launch" -> {
                val pkg = input.str("package") ?: return ToolOutcome.error("Missing 'package'.")
                val before = lastTree
                val r = bridge.launch(pkg, fresh = false)
                log("launch", input, r.ok, r.message, null, before)
                if (!r.ok) return ToolOutcome.error("Launch failed: ${r.message}")
                return screenText("Launched $pkg. Current screen:")
            }
            "read" -> {
                val (node, err) = requireNode(input)
                if (node == null) return ToolOutcome.error(err!!)
                val outName = input.str("name") ?: return ToolOutcome.error("Missing 'name'.")
                if (!NAME_RE.matches(outName)) return ToolOutcome.error("name must be snake_case letters, digits and underscores")
                val value = node.value ?: return ToolOutcome.error("Node ${node.ref} has no text or description to read.")
                reads[outName] = value
                log("read", input, true, value, node, lastTree)
                return ToolOutcome.text("Recorded $outName = \"$value\"")
            }
            "done" -> {
                val tree = lastTree ?: observeTree()
                if (kind == SkillKind.READ && reads.isEmpty()) {
                    return ToolOutcome.error("Read skills must record their result: call read(ref, name) on the node(s) showing the answer, then call done.")
                }
                if (kind == SkillKind.ACT) {
                    val ref = input.str("final_ref")
                        ?: return ToolOutcome.error("Act skills need final_ref: the ref of the final irreversible button you stopped before.")
                    val node = tree.node(ref) ?: return ToolOutcome.error("No node $ref on the current screen.")
                    finalNode = node
                    finalTree = tree
                }
                doneSummary = input.str("summary") ?: input.obj("outputs")?.let { J.str(it) }
                return ToolOutcome.terminal("Done.")
            }
            "give_up" -> {
                gaveUpReason = input.str("reason") ?: "no reason given"
                return ToolOutcome.terminal("Stopped.")
            }
            else -> return ToolOutcome.error("Unknown tool '$name'.")
        }
    }

    /** Records a step that happened outside the LLM loop (the initial fresh launch). */
    fun recordLaunch(pkg: String, ok: Boolean, message: String) {
        log("launch", J.obj("package" to pkg, "fresh" to true), ok, message, null, null)
    }

    suspend fun refresh(): UiTree = observeTree()

    companion object {
        private val NAME_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,40}$")
        val IRREVERSIBLE = Regex(
            // Buttons that commit a change. OK/Save/Done/Set/Create etc. count: closing a form with them is what
            // actually creates or saves the thing (a teach run once tapped a time picker's OK and created an alarm).
            "^(send|pay|pay now|buy|buy now|purchase|place order|order now|book|book now|reserve|confirm|delete|remove|submit|post|publish|checkout|transfer|unsubscribe" +
                "|ok|okay|save|done|set|apply|yes|create|finish|update|share|sign|accept|agree|approve)\\b",
            RegexOption.IGNORE_CASE,
        )

        private fun schema(props: String, required: String = "[]"): JsonObject =
            J.parseObject("""{"type":"object","properties":$props,"required":$required}""")

        fun toolDefs(kind: SkillKind): List<ToolDef> = listOf(
            ToolDef("observe", "Look at the current screen again. Use screenshot=true only if the tree seems to be missing what you see (games, web views). wait_ms waits first (max 5000) for loading screens.",
                schema("""{"screenshot":{"type":"boolean"},"wait_ms":{"type":"integer"}}""")),
            ToolDef("tap", "Tap a node by its ref from the latest screen. Returns the new screen.",
                schema("""{"ref":{"type":"string"}}""", """["ref"]""")),
            ToolDef("type", "Replace the text in an editable node. Returns the new screen.",
                schema("""{"ref":{"type":"string"},"text":{"type":"string"}}""", """["ref","text"]""")),
            ToolDef("scroll", "Scroll a scrollable node (or the main list if ref is omitted). Returns the new screen.",
                schema("""{"ref":{"type":"string"},"direction":{"type":"string","enum":["up","down","left","right"]}}""", """["direction"]""")),
            ToolDef("back", "Press the system Back button. Returns the new screen.", schema("{}")),
            ToolDef("launch", "Open an installed app by package name. Returns the new screen.",
                schema("""{"package":{"type":"string"}}""", """["package"]""")),
            ToolDef("read", "Record the text of a node as a named output of the skill (snake_case name).",
                schema("""{"ref":{"type":"string"},"name":{"type":"string"}}""", """["ref","name"]""")),
            if (kind == SkillKind.ACT) {
                ToolDef("done", "Finish. Set final_ref to the final button that commits the change (send/pay/book/delete/confirm, or the OK/Save/Done that creates or saves it) that you did NOT tap.",
                    schema("""{"final_ref":{"type":"string"},"summary":{"type":"string"}}""", """["final_ref"]"""))
            } else {
                ToolDef("done", "Finish once every needed value has been recorded with read.",
                    schema("""{"outputs":{"type":"object","additionalProperties":{"type":"string"}},"summary":{"type":"string"}}"""))
            },
            ToolDef("give_up", "Stop because the goal cannot be completed (login required, app blocks automation, not possible).",
                schema("""{"reason":{"type":"string"}}""", """["reason"]""")),
        )
    }
}
