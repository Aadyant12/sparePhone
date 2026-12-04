package dev.deskhand.skills

import dev.deskhand.approvals.Decision
import dev.deskhand.testing.FakeApp
import dev.deskhand.testing.FakeClock
import dev.deskhand.testing.FakeNode
import dev.deskhand.testing.FixedApprovals
import dev.deskhand.testing.Phones
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RunnerTest {
    private val clock = FakeClock()
    private val approvals = FixedApprovals()

    private fun runner(app: FakeApp) = DefaultSkillRunner(app, approvals, clock, clock.sleep)

    private fun repoSkill(name: String): Skill {
        val f = listOf(File("../../skills/$name"), File("skills/$name"), File("../../tools/fixtures/$name"), File("tools/fixtures/$name")).first { it.isFile }
        return SkillCodec.parse(f.readText())
    }

    @Test fun batterySkillPasses20of20() = runBlocking {
        val app = Phones.settingsApp(clock)
        val skill = repoSkill("settings-battery.json")
        repeat(20) {
            val r = runner(app).run(skill, emptyMap()).record
            assertEquals(r.error, RunStatus.PASS, r.status)
            assertEquals("85", r.outputs["battery_percent"])
            assertTrue("every step records the tree it saw", r.steps.all { it.tree != null })
        }
    }

    @Test fun clockSkillPasses() = runBlocking {
        val app = Phones.settingsApp(clock)
        val r = runner(app).run(repoSkill("clock-next-alarm.json"), emptyMap()).record
        assertEquals(r.error, RunStatus.PASS, r.status)
        assertEquals("7:30 AM", r.outputs["next_alarm"])
    }

    @Test fun wrongSelectorFailsWithAClearRecord() = runBlocking {
        val app = Phones.settingsApp(clock)
        val r = runner(app).run(SkillCodec.parse(File(listOf("../../tools/fixtures", "tools/fixtures").first { File(it).isDirectory }, "broken-battery.json").readText()), emptyMap())
        val rec = r.record
        assertEquals(RunStatus.STEP_FAILED, rec.status)
        assertEquals(2, rec.failedStep)
        assertTrue(rec.error!!.contains("this_id_does_not_exist"))
        val failing = rec.steps.last()
        assertEquals("failed", failing.status)
        assertNotNull("the failing step shows what was on screen", failing.tree)
        assertTrue(failing.tree!!.nodes.any { it.text == "Battery" })
        assertTrue(rec.hasScreenshot)
        assertNotNull(r.screenshot)
        // and the JSON the API returns contains that tree
        assertTrue(rec.toJson("failed").toString().contains("Battery"))
    }

    @Test fun pollingWaitsForSlowNodes() = runBlocking {
        val app = Phones.settingsApp(clock)
        val skill = SkillCodec.parse(
            """{"id":"b","app":{"package":"com.android.settings"},"kind":"read","steps":[
              {"op":"launch","package":"com.android.settings","fresh":true},
              {"op":"tap","sel":{"text":"Battery"}},
              {"op":"waitFor","sel":{"id":"battery_percent"},"timeoutMs":2000},
              {"op":"read","sel":{"id":"battery_percent"},"into":"pct","extract":"(\\d+)"}],
              "outputs":{"pct":{"type":"integer"}}}""",
        )
        val before = clock.now()
        val r = runner(app).run(skill, emptyMap()).record
        assertEquals(r.error, RunStatus.PASS, r.status)
        assertEquals("85", r.outputs["pct"])
        assertTrue(clock.now() - before >= 400)
    }

    @Test fun validationFailureCountsAsBroken() = runBlocking {
        val app = Phones.settingsApp(clock, battery = { "Charging" })
        val r = runner(app).run(repoSkill("settings-battery.json"), emptyMap()).record
        assertEquals(RunStatus.VALIDATION_FAILED, r.status)
        assertTrue(r.validationErrors.containsKey("battery_percent"))
    }

    @Test fun optionalStepsAreSkipped() = runBlocking {
        val app = Phones.settingsApp(clock)
        val skill = SkillCodec.parse(
            """{"id":"o","app":{"package":"com.android.settings"},"kind":"read","steps":[
              {"op":"launch","package":"com.android.settings","fresh":true},
              {"op":"tap","sel":{"text":"Not there"},"optional":true,"timeoutMs":300},
              {"op":"read","sel":{"id":"summary","sibling":{"text":"Battery"}},"into":"v"}],
              "outputs":{"v":{"type":"string"}}}""",
        )
        val r = runner(app).run(skill, emptyMap()).record
        assertEquals(RunStatus.PASS, r.status)
        assertEquals("skipped", r.steps[1].status)
    }

    private fun actSkill(risk: String) = SkillCodec.parse(
        """{"id":"toggle","app":{"package":"com.google.android.deskclock"},"kind":"act","risk":"$risk","steps":[
          {"op":"launch","package":"com.google.android.deskclock","fresh":true},
          {"op":"waitFor","sel":{"id":"onoff"}},
          ${if (risk == "high") """{"op":"confirmGate","summary":"Turn the alarm off?"},""" else ""}
          {"op":"tap","sel":{"id":"onoff"},"commit":true}],"outputs":{}}""",
    )

    @Test fun dryRunStopsBeforeCommitAndGate() = runBlocking {
        for (risk in listOf("medium", "high")) {
            val app = Phones.settingsApp(clock)
            val r = runner(app).run(actSkill(risk), emptyMap(), RunOptions(dryRun = true)).record
            assertEquals(RunStatus.PASS, r.status)
            assertEquals("verified", r.steps.last().status)
            assertFalse("nothing was tapped", app.actions.any { it.startsWith("Tap(") })
        }
        assertTrue("dry runs never ask for approval", approvals.requests.isEmpty())
    }

    @Test fun confirmGateAsksAndRespectsDenial() = runBlocking {
        val app = Phones.settingsApp(clock)
        val ok = runner(app).run(actSkill("high"), emptyMap()).record
        assertEquals(RunStatus.PASS, ok.status)
        assertEquals(1, approvals.requests.size)
        assertTrue(app.actions.any { it.startsWith("Tap(") })

        approvals.decision = Decision.TIMEOUT
        val app2 = Phones.settingsApp(clock)
        val denied = runner(app2).run(actSkill("high"), emptyMap()).record
        assertEquals(RunStatus.DENIED, denied.status)
        assertFalse(app2.actions.any { it.startsWith("Tap(") })
    }

    @Test fun loginScreensAreTheirOwnFailure() = runBlocking {
        val app = FakeApp(clock)
        app.app("com.bank", "login")
        app.screen("login", "com.bank", FakeNode(text = "Sign in to continue"), FakeNode(id = "pw", edit = true, password = true), FakeNode(text = "Log in", click = true))
        val skill = SkillCodec.parse(
            """{"id":"l","app":{"package":"com.bank"},"kind":"read","steps":[{"op":"launch","package":"com.bank"},
               {"op":"read","sel":{"id":"balance"},"into":"b","timeoutMs":500}],"outputs":{"b":{"type":"string"}}}""",
        )
        assertEquals(RunStatus.LOGIN_REQUIRED, runner(app).run(skill, emptyMap()).record.status)
    }

    @Test fun errorsBeforeTouchingTheScreen() = runBlocking {
        val app = Phones.settingsApp(clock)
        val skill = repoSkill("settings-battery.json")
        assertEquals(RunStatus.ERROR, runner(app).run(skill, mapOf("x" to "1")).record.status)
        app.available = false
        val r = runner(app).run(skill, emptyMap()).record
        assertEquals(RunStatus.ERROR, r.status)
        assertTrue(r.error!!.contains("Accessibility"))
    }

    @Test fun scrollToFindsItemsOnLaterPages() = runBlocking {
        val app = FakeApp(clock)
        app.app("com.list", "list")
        app.pagedScreen(
            "list", "com.list",
            listOf(
                listOf(FakeNode(id = "rv", scroll = true, cls = "androidx.recyclerview.widget.RecyclerView", children = listOf(FakeNode(text = "Item 1")))),
                listOf(FakeNode(id = "rv", scroll = true, cls = "androidx.recyclerview.widget.RecyclerView", children = listOf(FakeNode(text = "Item 9", id = "row")))),
            ),
        )
        val skill = SkillCodec.parse(
            """{"id":"s","app":{"package":"com.list"},"kind":"read","steps":[{"op":"launch","package":"com.list","fresh":true},
               {"op":"scrollTo","container":{"id":"rv"},"sel":{"text":"Item 9"},"maxScrolls":5},
               {"op":"read","sel":{"id":"row"},"into":"v"}],"outputs":{"v":{"type":"string"}}}""",
        )
        val r = runner(app).run(skill, emptyMap()).record
        assertEquals(r.error, RunStatus.PASS, r.status)
        assertEquals("Item 9", r.outputs["v"])
    }
}
