package dev.deskhand.testing

import dev.deskhand.approvals.ApprovalGate
import dev.deskhand.approvals.Decision
import dev.deskhand.core.Clock
import dev.deskhand.llm.ContentBlock
import dev.deskhand.llm.LlmClient
import dev.deskhand.llm.LoopResult
import dev.deskhand.llm.LoopStatus
import dev.deskhand.llm.StructuredResult
import dev.deskhand.llm.ToolDef
import dev.deskhand.llm.ToolExecutor
import dev.deskhand.skills.ActResult
import dev.deskhand.skills.Bounds
import dev.deskhand.skills.BridgeAction
import dev.deskhand.skills.Risk
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree
import kotlinx.serialization.json.JsonObject
import java.time.ZoneId

/** Clock that only moves when told to; sleeping advances it instantly. */
class FakeClock(var t: Long = 1_700_000_000_000L, private val zone: ZoneId = ZoneId.of("UTC")) : Clock {
    override fun now(): Long = t
    override fun zone(): ZoneId = zone
    fun advance(ms: Long) { t += ms }
    val sleep: suspend (Long) -> Unit = { advance(it) }
}

/** A node in a fake screen. `onTap` returns the screen to go to (or null to stay). */
class FakeNode(
    val id: String? = null,
    val text: String? = null,
    val desc: String? = null,
    val cls: String = "android.widget.TextView",
    val click: Boolean = false,
    val edit: Boolean = false,
    val scroll: Boolean = false,
    val password: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    /** Appears only after the screen has been shown this long (tests polling waits). */
    val visibleAfterMs: Long = 0,
    val children: List<FakeNode> = emptyList(),
    val onTap: (() -> String?)? = null,
)

class FakeScreen(val name: String, val pkg: String, val pages: List<List<FakeNode>>)

/**
 * A scripted phone: screens with nodes, taps that navigate, a back stack, editable fields and
 * scrollable pages. Implements ScreenBridge the way A11yScreenBridge does (refs from the latest dump).
 */
class FakeApp(private val clock: FakeClock) : ScreenBridge {
    private val screens = HashMap<String, FakeScreen>()
    private val startScreens = HashMap<String, String>()
    private val stack = ArrayDeque<String>()
    private val fields = HashMap<String, String>()
    private var page = 0
    private var enteredAt = 0L
    private var refs: Map<String, FakeNode> = emptyMap()
    private var parents: Map<FakeNode, FakeNode> = emptyMap()

    var available = true
    val actions = mutableListOf<String>()

    override val isAvailable: Boolean get() = available

    val current: String get() = stack.lastOrNull() ?: "launcher"

    fun app(pkg: String, start: String) { startScreens[pkg] = start }

    fun screen(name: String, pkg: String, vararg nodes: FakeNode) { screens[name] = FakeScreen(name, pkg, listOf(nodes.toList())) }

    fun pagedScreen(name: String, pkg: String, pages: List<List<FakeNode>>) { screens[name] = FakeScreen(name, pkg, pages) }

    fun go(name: String) {
        stack.addLast(name)
        page = 0
        enteredAt = clock.now()
    }

    fun setField(key: String, value: String) { fields[key] = value }
    fun field(key: String): String? = fields[key]

    override suspend fun dumpTree(): UiTree {
        val s = screens[current] ?: return UiTree("com.android.launcher", emptyList(), 1080, 2400, clock.now())
        val nodes = mutableListOf<UiNode>()
        val map = HashMap<String, FakeNode>()
        val up = HashMap<FakeNode, FakeNode>()
        var y = 100
        fun add(n: FakeNode, parent: String?, parentNode: FakeNode?, depth: Int) {
            if (clock.now() - enteredAt < n.visibleAfterMs) return
            val ref = "n${nodes.size + 1}"
            val text = if (n.edit) fields[n.id ?: n.desc ?: ""] ?: n.text else n.text
            nodes += UiNode(ref, parent, depth, n.id, text, n.desc, n.cls, Bounds(0, y, 1080, y + 120), n.click, n.edit, n.scroll, checkable = n.checkable, checked = n.checked, password = n.password)
            map[ref] = n
            parentNode?.let { up[n] = it }
            y += 130
            n.children.forEach { add(it, ref, n, depth + 1) }
        }
        s.pages[page.coerceIn(0, s.pages.size - 1)].forEach { add(it, null, null, 0) }
        refs = map
        parents = up
        return UiTree(s.pkg, nodes, 1080, 2400, clock.now())
    }

    override suspend fun act(action: BridgeAction): ActResult {
        actions += action.toString()
        return when (action) {
            is BridgeAction.Tap -> {
                // Like A11yScreenBridge: a tap on a label goes to its nearest clickable ancestor.
                var n: FakeNode? = refs[action.ref] ?: return ActResult(false, "unknown ref")
                while (n != null && n.onTap == null && !n.click) n = parents[n]
                val next = n?.onTap?.invoke()
                if (next != null) go(next)
                ActResult(true)
            }
            is BridgeAction.SetText -> {
                val n = refs[action.ref] ?: return ActResult(false, "unknown ref")
                if (!n.edit) return ActResult(false, "not editable")
                fields[n.id ?: n.desc ?: ""] = action.text
                ActResult(true)
            }
            is BridgeAction.Scroll -> {
                val s = screens[current] ?: return ActResult(false, "nothing to scroll")
                val delta = if (action.direction == "down" || action.direction == "right") 1 else -1
                page = (page + delta).coerceIn(0, s.pages.size - 1)
                ActResult(true)
            }
            is BridgeAction.Back -> { if (stack.isNotEmpty()) stack.removeLast(); enteredAt = clock.now(); ActResult(true) }
            is BridgeAction.Home -> { stack.clear(); ActResult(true) }
            is BridgeAction.Launch -> {
                val start = startScreens[action.pkg] ?: return ActResult(false, "not installed")
                if (action.fresh) stack.clear()
                go(start)
                ActResult(true)
            }
            is BridgeAction.TapAt -> ActResult(true)
        }
    }

    override suspend fun screenshot(): ByteArray = byteArrayOf(1, 2, 3)
}

class FixedApprovals(var decision: Decision = Decision.APPROVED) : ApprovalGate {
    val requests = mutableListOf<String>()
    override suspend fun request(summary: String, risk: Risk, details: Map<String, String>): Decision {
        requests += summary
        return decision
    }
}

/**
 * Plays a fixed sequence of tool calls against the real tool executor. Each step gets the text of
 * the previous tool output, so it can pick refs from the screen like a model would.
 */
class ScriptedLlm(
    private val script: List<(String) -> Pair<String, JsonObject>>,
    private val structuredAnswer: JsonObject? = null,
) : LlmClient {
    val structuredPrompts = mutableListOf<String>()
    var firstUserText: String = ""

    override val isConfigured: Boolean = true

    override suspend fun runToolLoop(
        system: String,
        userContent: List<ContentBlock>,
        tools: List<ToolDef>,
        executor: ToolExecutor,
        maxSteps: Int,
        costCapUsd: Double,
    ): LoopResult {
        var last = userContent.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }
        firstUserText = last
        var steps = 0
        for (step in script) {
            if (steps >= maxSteps) return LoopResult(LoopStatus.MAX_STEPS, steps, 0.0, 0, 0)
            val (name, input) = step(last)
            steps++
            val out = executor.execute(name, input)
            last = out.content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }
            if (out.terminal) return LoopResult(LoopStatus.TERMINATED, steps, 0.001 * steps, 0, 0, name, input)
        }
        return LoopResult(LoopStatus.NO_TOOL, steps, 0.0, 0, 0)
    }

    override suspend fun structured(system: String, prompt: String, tool: ToolDef, costCapUsd: Double): StructuredResult {
        structuredPrompts += prompt
        return StructuredResult(structuredAnswer, 0.0005, if (structuredAnswer == null) "no answer" else null)
    }

    companion object {
        /** Ref of the first screen line containing [needle], e.g. refFor(screen, "\"Battery\""). */
        fun refFor(screen: String, needle: String): String =
            screen.lineSequence().map { it.trim() }.firstOrNull { it.contains(needle) && it.startsWith("n") }?.substringBefore(' ')
                ?: throw AssertionError("no line with $needle in:\n$screen")
    }
}

/** A fake Android Settings app + Clock app used across tests. */
object Phones {
    const val SETTINGS = "com.android.settings"
    const val CLOCK = "com.google.android.deskclock"

    fun settingsApp(clock: FakeClock, battery: () -> String = { "85%" }): FakeApp {
        val app = FakeApp(clock)
        app.app(SETTINGS, "settings_home")
        app.app(CLOCK, "clock_alarms")
        app.screen(
            "settings_home", SETTINGS,
            FakeNode(id = "com.android.settings:id/search_bar", desc = "Search settings", click = true, cls = "android.widget.LinearLayout"),
            FakeNode(
                cls = "android.widget.LinearLayout", click = true, onTap = { "network" },
                children = listOf(FakeNode(id = "android:id/title", text = "Network & internet"), FakeNode(id = "android:id/summary", text = "Wi-Fi, mobile")),
            ),
            FakeNode(
                cls = "android.widget.LinearLayout", click = true, onTap = { "battery" },
                children = listOf(FakeNode(id = "android:id/title", text = "Battery"), FakeNode(id = "android:id/summary", text = battery())),
            ),
            FakeNode(
                cls = "android.widget.LinearLayout", click = true, onTap = { "display" },
                children = listOf(FakeNode(id = "android:id/title", text = "Display"), FakeNode(id = "android:id/summary", text = "Dark theme")),
            ),
        )
        app.screen("network", SETTINGS, FakeNode(id = "android:id/title", text = "Internet"), FakeNode(id = "android:id/title", text = "SIMs"))
        app.screen("display", SETTINGS, FakeNode(id = "android:id/title", text = "Brightness level"), FakeNode(id = "android:id/title", text = "Dark theme"))
        app.screen(
            "battery", SETTINGS,
            FakeNode(id = "com.android.settings:id/battery_percent", text = battery(), visibleAfterMs = 400),
            // Nothing OS shows the level as a big " 85   %   " readout (spaces included) at the top of Battery.
            FakeNode(id = "com.android.settings:id/usage_summary", text = battery().let { b -> Regex("""^(\d{1,3})%$""").find(b)?.let { " ${it.groupValues[1]}   %   " } ?: b }, visibleAfterMs = 400),
            FakeNode(id = "com.android.settings:id/summary1", text = "Should last until about 9 PM"),
            FakeNode(id = "android:id/title", text = "Battery usage", click = true),
        )
        app.screen(
            "clock_alarms", CLOCK,
            FakeNode(id = "com.google.android.deskclock:id/tab_menu_alarm", desc = "Alarm", click = true, onTap = { "clock_alarms" }),
            // Real Google Clock: one card per alarm; the time and its on/off switch share a parent.
            FakeNode(
                id = "com.google.android.deskclock:id/alarm_card", desc = " Alarm", cls = "androidx.cardview.widget.CardView", click = true,
                children = listOf(
                    FakeNode(id = "com.google.android.deskclock:id/digital_clock", text = "6:15 AM"),
                    FakeNode(id = "com.google.android.deskclock:id/onoff", cls = "android.widget.Switch", click = true, checkable = true, checked = false),
                ),
            ),
            FakeNode(
                id = "com.google.android.deskclock:id/alarm_card", desc = " Alarm", cls = "androidx.cardview.widget.CardView", click = true,
                children = listOf(
                    FakeNode(id = "com.google.android.deskclock:id/digital_clock", text = "7:30 AM"),
                    FakeNode(id = "com.google.android.deskclock:id/onoff", cls = "android.widget.Switch", click = true, checkable = true, checked = true),
                ),
            ),
        )
        return app
    }
}
