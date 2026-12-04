package dev.deskhand.skills

import dev.deskhand.core.J
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class SkillFormatTest {

    /** The example from the plan's "Skill format" section, verbatim. */
    private val planExample = """
    {
      "id": "package-eta",
      "version": 3,
      "name": "Read package ETA",
      "app": { "package": "com.example.delivery", "minVersionSeen": "5.12.0" },
      "kind": "read",
      "risk": "low",
      "params": [
        { "name": "order", "type": "string", "required": false, "default": "latest" }
      ],
      "steps": [
        { "op": "launch", "package": "com.example.delivery", "fresh": true },
        { "op": "waitFor", "sel": { "id": "com.example.delivery:id/orders_tab" }, "timeoutMs": 8000 },
        { "op": "tap", "sel": { "id": "com.example.delivery:id/orders_tab" } },
        { "op": "tap", "sel": { "textContains": "{{order}}", "class": "android.widget.TextView" }, "optional": true },
        { "op": "read", "sel": { "id": "com.example.delivery:id/eta_text" }, "into": "eta" },
        { "op": "read", "sel": { "id": "com.example.delivery:id/status" }, "into": "status" }
      ],
      "outputs": {
        "eta":    { "type": "string", "pattern": "^(Today|Tomorrow|[A-Z][a-z]{2}).*" },
        "status": { "type": "string", "enum": ["Ordered", "Shipped", "Out for delivery", "Delivered"] }
      },
      "schedule": { "refreshMinutes": 30, "nightlyCheck": true }
    }
    """.trimIndent()

    private fun problems(json: String): List<String> = try {
        SkillCodec.parse(json); emptyList()
    } catch (e: SkillFormatException) {
        e.problems
    }

    @Test fun planExampleParsesAndRoundTrips() {
        val s = SkillCodec.parse(planExample)
        assertEquals("package-eta", s.id)
        assertEquals(3, s.version)
        assertEquals(6, s.steps.size)
        assertTrue(s.steps[3].optional)
        assertEquals("android.widget.TextView", (s.steps[3] as Step.Tap).sel.cls)
        assertEquals(listOf("Ordered", "Shipped", "Out for delivery", "Delivered"), s.outputs["status"]!!.enum)
        val again = SkillCodec.parse(SkillCodec.toJsonString(s))
        assertEquals(s, again)
    }

    @Test fun repoSkillsAreValid() {
        val dirs = listOf(File("../../skills"), File("skills"), File("../skills")).filter { it.isDirectory }
        val files = dirs.firstOrNull()?.listFiles { f -> f.name.endsWith(".json") }?.toList() ?: emptyList()
        assertTrue("expected skills/*.json to be found", files.isNotEmpty())
        files.forEach { SkillCodec.parse(it.readText()) }
    }

    @Test fun reportsEveryProblemAtOnce() {
        val p = problems(
            """{"id":"Bad Id","app":{},"kind":"read","risk":"low","steps":[
               {"op":"tap","sel":{"text":"{{missing}}"}},
               {"op":"teleport"},
               {"op":"read","sel":{"index":2},"into":"x"}],
               "outputs":{"y":{"type":"string"}}}""",
        )
        val all = p.joinToString("\n")
        listOf("id must match", "app.package is required", "{{missing}}", "teleport", "needs at least one of", "output 'y' is never produced", "first step must be a launch")
            .forEach { assertTrue("missing problem '$it' in:\n$all", all.contains(it)) }
    }

    @Test fun highRiskNeedsConfirmGateBeforeFinalTap() {
        val base = """{"id":"send-msg","app":{"package":"a.b"},"kind":"act","risk":"high","outputs":{},"steps":[
            {"op":"launch","package":"a.b"},%s]}"""
        assertTrue(problems(base.format("""{"op":"tap","sel":{"text":"Send"}}""")).any { it.contains("confirmGate") })
        assertTrue(problems(base.format("""{"op":"tap","sel":{"text":"Send"}},{"op":"confirmGate","summary":"x"}""")).any { it.contains("before the final tap") })
        assertEquals(emptyList<String>(), problems(base.format("""{"op":"confirmGate","summary":"Send?"},{"op":"tap","sel":{"text":"Send"},"commit":true}""")))
        assertTrue(problems(base.replace("\"high\"", "\"low\"").format("""{"op":"tap","sel":{"text":"x"}}""")).any { it.contains("act skills must be medium or high") })
    }

    @Test fun readSkillsCannotGateOrScheduleActs() {
        val p = problems("""{"id":"a","app":{"package":"p"},"kind":"read","steps":[{"op":"launch","package":"p"},{"op":"confirmGate","summary":"x"}],"outputs":{}}""")
        assertTrue(p.any { it.contains("only allowed in act skills") })
        assertTrue(p.any { it.contains("read skills need at least one read step") })
    }

    // ---- selectors ------------------------------------------------------------------------

    @Test fun checkedSelectorPicksTheEnabledAlarm() {
        val clock = UiTree(
            "com.google.android.deskclock", listOf(
                UiNode("n1", null, 0, null, null, " Alarm", "androidx.cardview.widget.CardView", Bounds(0, 0, 100, 100), clickable = true),
                UiNode("n2", "n1", 1, "com.google.android.deskclock:id/digital_clock", "8:35 am", null, "android.widget.TextView", Bounds(0, 0, 50, 100)),
                UiNode("n3", "n1", 1, "com.google.android.deskclock:id/onoff", null, "8:35 am alarm", "android.widget.Switch", Bounds(50, 0, 100, 100), checkable = true, checked = false),
                UiNode("n4", null, 0, null, null, " Alarm", "androidx.cardview.widget.CardView", Bounds(0, 100, 100, 200), clickable = true),
                UiNode("n5", "n4", 1, "com.google.android.deskclock:id/digital_clock", "8:47 am", null, "android.widget.TextView", Bounds(0, 100, 50, 200)),
                UiNode("n6", "n4", 1, "com.google.android.deskclock:id/onoff", null, "8:47 am alarm", "android.widget.Switch", Bounds(50, 100, 100, 200), checkable = true, checked = true),
            ),
        )
        val json = """{"id":"digital_clock","sibling":{"id":"onoff","checked":true}}"""
        val p = mutableListOf<String>()
        val sel = SkillCodec.parseSelector(kotlinx.serialization.json.Json.parseToJsonElement(json), "sel", p)!!
        assertEquals(emptyList<String>(), p)
        assertEquals("n5", SelectorMatcher.findOne(clock, sel)!!.ref)
        assertEquals(json, SkillCodec.selectorToJson(sel).toString())
        // A non-checkable node never matches a checked selector.
        assertNull(SelectorMatcher.findOne(clock, Selector(id = "digital_clock", checked = true)))
    }


    private val tree = UiTree(
        "com.app", listOf(
            UiNode("n1", null, 0, null, null, null, "android.widget.LinearLayout", Bounds(0, 0, 100, 100), clickable = true),
            UiNode("n2", "n1", 1, "android:id/title", "Battery", null, "android.widget.TextView", Bounds(0, 0, 100, 50)),
            UiNode("n3", "n1", 1, "android:id/summary", "85%", null, "android.widget.TextView", Bounds(0, 50, 100, 100)),
            UiNode("n4", null, 0, null, null, null, "android.widget.LinearLayout", Bounds(0, 100, 100, 200), clickable = true),
            UiNode("n5", "n4", 1, "android:id/title", "Display", null, "android.widget.TextView", Bounds(0, 100, 100, 150)),
            UiNode("n6", "n4", 1, "android:id/summary", "Dark theme", "Theme", "android.widget.TextView", Bounds(0, 150, 100, 200)),
        ),
    )

    @Test fun selectorMatching() {
        assertEquals(listOf("n3", "n6"), SelectorMatcher.find(tree, Selector(id = "summary")).map { it.ref })
        assertEquals(listOf("n3", "n6"), SelectorMatcher.find(tree, Selector(id = "android:id/summary")).map { it.ref })
        assertTrue(SelectorMatcher.find(tree, Selector(id = "com.other:id/summary")).isEmpty())
        assertEquals("n6", SelectorMatcher.findOne(tree, Selector(id = "summary", index = 1))!!.ref)
        assertEquals("n3", SelectorMatcher.findOne(tree, Selector(id = "summary", sibling = Selector(text = "Battery")))!!.ref)
        assertEquals("n6", SelectorMatcher.findOne(tree, Selector(textContains = "DARK"))!!.ref)
        assertEquals("n6", SelectorMatcher.findOne(tree, Selector(desc = "Theme", cls = "TextView"))!!.ref)
        assertNull(SelectorMatcher.findOne(tree, Selector(text = "Battery", cls = "android.widget.Button")))
        assertTrue(SelectorMatcher.isUnique(tree, Selector(text = "Battery"), tree.node("n2")!!))
        assertFalse(SelectorMatcher.isUnique(tree, Selector(id = "summary"), tree.node("n3")!!))
    }

    @Test fun treeJsonRoundTripAndPromptText() {
        val back = UiTree.fromJson(J.parseObject(J.str(tree.toJson())))
        assertEquals(tree.nodes, back.nodes)
        val text = tree.toPromptText()
        assertTrue(text.contains("n2 TextView \"Battery\" #title"))
        assertTrue(text.contains("[click]"))
        assertTrue(tree.estimateTokens() < 3000)
    }

    // ---- validators and templates ---------------------------------------------------------

    @Test fun validators() {
        assertNull(Validators.check("85", OutputSpec(type = "integer", pattern = "^\\d{1,3}$")))
        assertTrue(Validators.check("85%", OutputSpec(type = "integer"))!!.contains("not an integer"))
        assertTrue(Validators.check("", OutputSpec())!!.contains("missing"))
        assertNull(Validators.check(null, OutputSpec(required = false)))
        assertTrue(Validators.check("Lost", OutputSpec(enum = listOf("Shipped")))!!.contains("not one of"))
        assertNull(Validators.check("Tomorrow by 9pm", OutputSpec(pattern = "^(Today|Tomorrow|[A-Z][a-z]{2}).*")))
        assertTrue(Validators.check("error", OutputSpec(pattern = "^(Today|Tomorrow)"))!!.contains("does not match"))
        assertTrue(Validators.check("ab", OutputSpec(minLength = 3))!!.contains("shorter"))
    }

    @Test fun templates() {
        assertEquals(setOf("a", "b"), Template.refs("x {{a}} y {{ b }}"))
        assertEquals("x 1 y 2", Template.render("x {{a}} y {{ b }}", mapOf("a" to "1", "b" to "2")))
        try { Template.render("{{nope}}", emptyMap()); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun paramResolution() {
        val s = SkillCodec.parse(planExample)
        assertEquals(mapOf("order" to "latest"), resolveParams(s, emptyMap()))
        assertEquals(mapOf("order" to "A12"), resolveParams(s, mapOf("order" to "A12")))
        try { resolveParams(s, mapOf("ordr" to "x")); fail() } catch (e: ParamException) { assertTrue(e.message!!.contains("Unknown")) }
    }
}
