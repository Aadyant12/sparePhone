package dev.deskhand.teach

import dev.deskhand.core.J
import dev.deskhand.llm.LlmClient
import dev.deskhand.service.MemorySettings
import dev.deskhand.service.Nightly
import dev.deskhand.skills.DefaultSkillRunner
import dev.deskhand.skills.Risk
import dev.deskhand.skills.RunOptions
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.Selector
import dev.deskhand.skills.SelectorMatcher
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.Step
import dev.deskhand.skills.Trigger
import dev.deskhand.store.MemoryStore
import dev.deskhand.store.SkillHealth
import dev.deskhand.testing.FakeApp
import dev.deskhand.testing.FakeClock
import dev.deskhand.testing.FakeNode
import dev.deskhand.testing.FixedApprovals
import dev.deskhand.testing.Phones
import dev.deskhand.testing.ScriptedLlm
import dev.deskhand.testing.ScriptedLlm.Companion.refFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeachCompileRepairTest {
    private val clock = FakeClock()
    private val approvals = FixedApprovals()

    private fun call(name: String, vararg args: Pair<String, Any?>): (String) -> Pair<String, JsonObject> = { _ -> name to J.obj(*args) }
    private fun tapOn(needle: String): (String) -> Pair<String, JsonObject> = { screen -> "tap" to J.obj("ref" to refFor(screen, needle)) }
    private fun readOn(needle: String, name: String): (String) -> Pair<String, JsonObject> = { screen -> "read" to J.obj("ref" to refFor(screen, needle), "name" to name) }

    private fun teacher(app: FakeApp, llm: LlmClient) = LlmTeacher(app, llm, { 0.5 }, clock, clock.sleep)
    private fun runner(app: FakeApp) = DefaultSkillRunner(app, approvals, clock, clock.sleep)

    /** The agent takes a wrong turn into Display, backs out, then reads the battery summary. */
    private fun batteryScript() = listOf(
        tapOn("\"Display\""),
        call("back"),
        { s: String -> "observe" to J.obj() },
        readOn("\"85%\"", "battery_percent"),
        call("done", "outputs" to mapOf("battery_percent" to "85%")),
    )

    @Test fun teachRecordsEveryStepWithNodeAttributes() = runBlocking {
        val app = Phones.settingsApp(clock)
        val trace = teacher(app, ScriptedLlm(batteryScript())).teach(TeachRequest(Phones.SETTINGS, "Read the battery percentage"), "t1")
        assertEquals(TraceStatus.DONE, trace.status)
        assertEquals(mapOf("battery_percent" to "85%"), trace.outputs)
        val tap = trace.steps.first { it.tool == "tap" }
        assertEquals("Display", tap.node!!.text)
        assertEquals("android:id/title", tap.node!!.id)
        assertNotNull("each action keeps the screen it saw", tap.tree)
        assertTrue(trace.steps.first().tool == "launch")
    }

    @Test fun compilerDropsDetoursAndBuildsStableSelectors() = runBlocking {
        val app = Phones.settingsApp(clock)
        val trace = teacher(app, ScriptedLlm(batteryScript())).teach(TeachRequest(Phones.SETTINGS, "Read the battery percentage"), "t1")
        val llm = ScriptedLlm(emptyList(), J.parseObject("""{"name":"Battery percent","params":[],"outputs":{"battery_percent":{"type":"string","pattern":"^\\d{1,3}%$","minLength":2}}}"""))
        val compiler = DefaultCompiler(runner(app), llm)
        val result = compiler.compile(trace)
        val skill = result.skill
        assertNotNull(result.error, skill)
        skill!!
        assertTrue("detour removed: ${result.notes}", result.notes.any { it.contains("detour") })
        assertEquals(listOf("launch", "waitFor", "read"), skill.steps.map { it.op })
        val read = skill.steps[2] as Step.Read
        // The value changes, so its text must not be the selector; anchored to the "Battery" label instead.
        assertNull(read.sel.text)
        assertEquals(Selector(id = "android:id/summary", sibling = Selector(text = "Battery")), read.sel)
        assertEquals("^\\d{1,3}%$", skill.outputs["battery_percent"]!!.pattern)
        assertEquals("Battery percent", skill.name)
        // M4: replays 3/3 with zero LLM calls.
        val v = compiler.verify(skill, 3)
        assertTrue(v.summary, v.passed)
        assertEquals(1, llm.structuredPrompts.size)
    }

    @Test fun compilerRejectsValidatorsThatRejectTheTaughtValue() = runBlocking {
        val app = Phones.settingsApp(clock)
        val trace = teacher(app, ScriptedLlm(batteryScript())).teach(TeachRequest(Phones.SETTINGS, "battery"), "t1")
        val llm = ScriptedLlm(emptyList(), J.parseObject("""{"name":"x","params":[],"outputs":{"battery_percent":{"type":"integer","pattern":"^ok$","enum":["a"]}}}"""))
        val skill = DefaultCompiler(runner(app), llm).compile(trace).skill!!
        val spec = skill.outputs["battery_percent"]!!
        assertNull(spec.pattern)
        assertNull(spec.enum)
        assertEquals("string", spec.type)
    }

    private fun messagingApp(): FakeApp {
        val app = FakeApp(clock)
        app.app("com.chat", "inbox")
        app.screen("inbox", "com.chat", FakeNode(id = "com.chat:id/compose", desc = "New message", click = true, onTap = { "compose" }))
        app.screen(
            "compose", "com.chat",
            FakeNode(id = "com.chat:id/to", edit = true, desc = "To"),
            FakeNode(id = "com.chat:id/body", edit = true, desc = "Message"),
            FakeNode(id = "com.chat:id/send", text = "Send", click = true, cls = "android.widget.Button", onTap = { "sent" }),
        )
        app.screen("sent", "com.chat", FakeNode(text = "Message sent"))
        return app
    }

    @Test fun actSkillsCannotTapOkThatCreatesSomething() = runBlocking {
        // Regression: a real teach run on Google Clock tapped the time picker's OK and created an alarm.
        val app = FakeApp(clock)
        app.app("com.clock", "alarms")
        app.screen("alarms", "com.clock", FakeNode(id = "com.clock:id/fab", desc = "Add alarm", click = true, cls = "android.widget.Button", onTap = { "picker" }))
        app.screen(
            "picker", "com.clock",
            FakeNode(id = "android:id/am_label", text = "a.m.", click = true),
            FakeNode(id = "android:id/button2", text = "Cancel", click = true, cls = "android.widget.Button", onTap = { "alarms" }),
            FakeNode(id = "android:id/button1", text = "OK", click = true, cls = "android.widget.Button", onTap = { "created" }),
        )
        app.screen("created", "com.clock", FakeNode(text = "Alarm set for 12 hours from now"))
        val script = listOf(
            tapOn("desc=\"Add alarm\""), // allowed: opens the picker, commits nothing
            tapOn("\"a.m.\""),
            tapOn("\"OK\""), // refused by the guard
            { s: String -> "done" to J.obj("final_ref" to Regex("final_ref=\"(n\\d+)\"").find(s)!!.groupValues[1]) },
        )
        val trace = teacher(app, ScriptedLlm(script)).teach(
            TeachRequest("com.clock", "Add an alarm for 6:00 am", SkillKind.ACT, paramHints = mapOf("time" to "6:00")), "t-ok",
        )
        assertEquals(trace.reason, TraceStatus.DONE, trace.status)
        assertEquals("picker", app.current) // OK was never tapped, so no alarm was created
        assertEquals("OK", trace.finalNode!!.text)

        // The run never set a time, so "time" must not become a parameter that only the approval text uses.
        val skill = DefaultCompiler(runner(app), null).compile(trace).skill!!
        assertTrue(skill.params.isEmpty())
        val gate = skill.steps.filterIsInstance<Step.ConfirmGate>().single()
        assertTrue(gate.summary, gate.summary.contains("6:00") && !gate.summary.contains("{{"))
    }

    @Test fun actSkillsStopBeforeTheFinalTapAndGetAGate() = runBlocking {
        val app = messagingApp()
        val script = listOf(
            tapOn("desc=\"New message\""),
            { s: String -> "type" to J.obj("ref" to refFor(s, "desc=\"To\""), "text" to "Sam") },
            { s: String -> "type" to J.obj("ref" to refFor(s, "desc=\"Message\""), "text" to "running late") },
            tapOn("\"Send\""), // refused by the guard
            // The guard's refusal names the ref to use as final_ref, like a model would read it.
            { s: String -> "done" to J.obj("final_ref" to Regex("final_ref=\"(n\\d+)\"").find(s)!!.groupValues[1]) },
        )
        val llm = ScriptedLlm(script)
        val trace = teacher(app, llm).teach(TeachRequest("com.chat", "Send a message", SkillKind.ACT, paramHints = mapOf("to" to "Sam", "text" to "running late")), "t2")
        assertEquals(trace.reason, TraceStatus.DONE, trace.status)
        assertEquals("compose", app.current) // the Send tap was refused, nothing was sent
        assertEquals("Send", trace.finalNode!!.text)

        val skill = DefaultCompiler(runner(app), null).compile(trace).skill!!
        assertEquals(Risk.HIGH, skill.risk)
        val ops = skill.steps.map { it.op }
        assertEquals(listOf("launch", "waitFor", "tap", "waitFor", "type", "waitFor", "type", "waitFor", "confirmGate", "tap"), ops)
        assertTrue((skill.steps.last() as Step.Tap).commit)
        assertEquals(setOf("to", "text"), skill.params.map { it.name }.toSet())
        assertEquals("{{to}}", (skill.steps[4] as Step.Type).text)
        assertEquals("{{text}}", (skill.steps[6] as Step.Type).text)

        // verify uses dry runs: nothing gets sent while verifying
        val v = DefaultCompiler(runner(app), null).verify(skill, 3)
        assertTrue(v.summary, v.passed)
        assertTrue(approvals.requests.isEmpty())
        assertFalse(app.current == "sent")

        // a real run asks for approval, then sends with new params
        val r = runner(app).run(skill, mapOf("to" to "Alex", "text" to "on my way")).record
        assertEquals(r.error, RunStatus.PASS, r.status)
        assertEquals(1, approvals.requests.size)
        assertEquals("sent", app.current)
        assertEquals("Alex", app.field("com.chat:id/to"))
    }

    @Test fun scrollsBecomeScrollTo() = runBlocking {
        val app = FakeApp(clock)
        app.app("com.list", "list")
        val rv = { kids: List<FakeNode> -> FakeNode(id = "com.list:id/rv", scroll = true, cls = "androidx.recyclerview.widget.RecyclerView", children = kids) }
        app.pagedScreen("list", "com.list", listOf(
            listOf(rv(listOf(FakeNode(text = "Alpha", id = "com.list:id/name")))),
            listOf(rv(listOf(FakeNode(text = "Omega", id = "com.list:id/name"), FakeNode(text = "42 points", id = "com.list:id/score")))),
        ))
        val script = listOf(
            { s: String -> "scroll" to J.obj("ref" to refFor(s, "#rv"), "direction" to "down") },
            readOn("\"42 points\"", "score"),
            call("done"),
        )
        val trace = teacher(app, ScriptedLlm(script)).teach(TeachRequest("com.list", "Read Omega's score"), "t3")
        val skill = DefaultCompiler(runner(app), null).compile(trace).skill!!
        val scroll = skill.steps.filterIsInstance<Step.ScrollTo>().single()
        assertEquals(Selector(id = "com.list:id/rv"), scroll.container)
        assertTrue(DefaultCompiler(runner(app), null).verify(skill, 3).passed)
    }

    @Test fun selectorBuilderPrefersIdThenFallsBack() {
        val app = Phones.settingsApp(clock)
        val tree = runBlocking { app.launch(Phones.SETTINGS, true); app.dumpTree() }
        val search = tree.nodes.first { it.desc == "Search settings" }
        assertEquals(Selector(id = "com.android.settings:id/search_bar"), SelectorBuilder.choose(tree, search))
        val display = tree.nodes.first { it.text == "Display" }
        val sel = SelectorBuilder.choose(tree, display)
        assertTrue(SelectorMatcher.isUnique(tree, sel, display))
        assertEquals(Selector(text = "Display"), sel)
    }

    // ---- repair and nightly (M5) ---------------------------------------------------------------

    private fun goodSkill(): Skill = SkillCodec.parse(
        """{"id":"alarm","app":{"package":"com.google.android.deskclock"},"kind":"read","steps":[
          {"op":"launch","package":"com.google.android.deskclock","fresh":true},
          {"op":"waitFor","sel":{"id":"com.google.android.deskclock:id/digital_clock"},"timeoutMs":3000},
          {"op":"read","sel":{"id":"com.google.android.deskclock:id/digital_clock"},"into":"next_alarm"}],
          "outputs":{"next_alarm":{"type":"string","pattern":"^\\d{1,2}:\\d{2}"}},"schedule":{"nightlyCheck":true}}""",
    )

    @Test fun nightlyRepairsAWrongSelectorWithoutTheLlm() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val app = Phones.settingsApp(clock)
            val store = MemoryStore()
            val settings = MemorySettings()
            val r = runner(app)
            val queue = RunQueue(scope).also { it.start() }
            val compiler = DefaultCompiler(r, null)
            val repairer = DefaultRepairer(app, r, compiler, null, { store.lastRun(it, true) }, { 0.3 }, clock, clock.sleep)
            val good = store.saveSkill(goodSkill(), "test", clock.now())
            // A good run yesterday...
            val ok = r.run(good, emptyMap(), RunOptions(trigger = Trigger.SCHEDULE)).record
            assertEquals(RunStatus.PASS, ok.status)
            store.saveRun(ok, null)
            // ...then someone edits the selector to a wrong value (the M5 acceptance test).
            val broken = good.copy(steps = good.steps.map {
                when (it) {
                    is Step.WaitFor -> it.copy(sel = Selector(id = "com.google.android.deskclock:id/digital_clock_v2"))
                    is Step.Read -> it.copy(sel = Selector(id = "com.google.android.deskclock:id/digital_clock_v2"))
                    else -> it
                }
            })
            val bv = store.saveSkill(broken, "manual edit", clock.now())
            assertEquals(2, bv.version)

            val report = Nightly(store, r, queue, repairer, settings, clock).run()
            assertEquals(report.summaryText(), "repaired", report.items.single().status)
            val now = store.getSkill("alarm")!!
            assertEquals(3, now.skill.version)
            assertEquals(SkillHealth.OK, now.health)
            // Two alarm cards share this id, so the re-match pins the first one by index.
            assertEquals(Selector(id = "com.google.android.deskclock:id/digital_clock", index = 0), (now.skill.steps[1] as Step.WaitFor).sel)
            val log = store.listRepairs("alarm", 5).single()
            assertEquals("selector-rematch", log.strategy)
            assertTrue(log.before.toString().contains("digital_clock_v2"))
            assertTrue(log.after.toString().contains("\"com.google.android.deskclock:id/digital_clock\""))
            assertTrue(report.summaryText().startsWith("0 passed, 1 repaired, 0 broken"))
        } finally {
            scope.cancel()
        }
    }

    @Test fun repairFallsBackToTheLlmAndKeepsTheOldVersionWhenItFails() = runBlocking {
        val app = Phones.settingsApp(clock)
        val store = MemoryStore()
        val r = runner(app)
        val good = store.saveSkill(goodSkill(), "t", clock.now())
        // No previous passing run, so no rematch: the LLM re-explores and reads the clock.
        val broken = good.copy(steps = good.steps.map { if (it is Step.WaitFor) it.copy(sel = Selector(id = "nope")) else it })
        val failed = r.run(broken, emptyMap()).record
        assertEquals(RunStatus.STEP_FAILED, failed.status)
        val llm = ScriptedLlm(listOf(readOn("\"7:30 AM\"", "next_alarm"), call("done")))
        val repairer = DefaultRepairer(app, r, DefaultCompiler(r, null), llm, { store.lastRun(it, true) }, { 0.3 }, clock, clock.sleep)
        val res = repairer.repair(broken, failed)
        assertEquals(res.message, "repaired", res.outcome)
        assertEquals("llm-reexplore", res.strategy)
        assertTrue(llm.firstUserText.contains("failed at step 1"))
        assertTrue(DefaultCompiler(r, null).verify(res.skill!!, 3).passed)

        // An agent that gives up leaves the skill broken.
        val llm2 = ScriptedLlm(listOf(call("give_up", "reason" to "app changed completely")))
        val res2 = DefaultRepairer(app, r, DefaultCompiler(r, null), llm2, { null }, { 0.3 }, clock, clock.sleep).repair(broken, failed)
        assertEquals("broken", res2.outcome)
        assertTrue(res2.message.contains("app changed completely"))
    }
}
