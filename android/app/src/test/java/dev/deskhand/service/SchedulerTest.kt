package dev.deskhand.service

import dev.deskhand.approvals.Notifier
import dev.deskhand.skills.DefaultSkillRunner
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.Trigger
import dev.deskhand.store.MemoryStore
import dev.deskhand.testing.FakeClock
import dev.deskhand.testing.FixedApprovals
import dev.deskhand.testing.Phones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

class SchedulerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val zone = ZoneId.of("America/New_York")
    private val clock = FakeClock(ZonedDateTime.of(2026, 12, 3, 2, 50, 0, 0, zone).toInstant().toEpochMilli(), zone)
    private val sent = mutableListOf<String>()
    private val notifier = object : Notifier {
        override suspend fun notify(title: String, message: String, priority: Int, tags: List<String>): Boolean { sent += message; return true }
    }

    @After fun tearDown() = scope.cancel()

    private fun setup(dockVisible: Boolean = true): Triple<Scheduler, MemoryStore, Engine> {
        val app = Phones.settingsApp(clock)
        val store = MemoryStore()
        val settings = MemorySettings()
        val approvals = FixedApprovals()
        val runner = DefaultSkillRunner(app, approvals, clock, clock.sleep)
        val queue = RunQueue(scope).also { it.start() }
        val engine = Engine(store, runner, queue, approvals, settings, null, null, scope, clock)
        val nightly = Nightly(store, runner, queue, null, settings, clock)
        val dir = listOf("../../skills", "skills").map { File(it) }.first { it.isDirectory }
        engine.saveSkill(SkillCodec.parse(File(dir, "settings-battery.json").readText()), "t", "t")
        return Triple(Scheduler(scope, store, engine, nightly, queue, settings, notifier, { dockVisible }, {}, clock), store, engine)
    }

    @Test fun nightlyRunsOncePerDayInsideItsWindow() = runBlocking {
        val (s, store, _) = setup()
        assertFalse(s.inWindow(clock.now(), 3, 0))
        s.tick() // 02:50: a scheduled refresh may run, but no nightly
        assertEquals(null, store.getMeta(Scheduler.META_NIGHTLY_DATE))
        clock.t = ZonedDateTime.of(2026, 12, 3, 3, 1, 0, 0, zone).toInstant().toEpochMilli()
        s.tick()
        assertEquals("2026-12-03", store.getMeta(Scheduler.META_NIGHTLY_DATE))
        val nightlyRuns = store.listRuns("settings-battery", 50).count { it.trigger == Trigger.NIGHTLY }
        assertEquals(1, nightlyRuns)
        s.tick()
        assertEquals(1, store.listRuns("settings-battery", 50).count { it.trigger == Trigger.NIGHTLY })
        // 08:00 summary, once
        clock.t = ZonedDateTime.of(2026, 12, 3, 8, 0, 30, 0, zone).toInstant().toEpochMilli()
        s.tick(); s.tick()
        assertEquals(1, sent.size)
        assertTrue(sent[0], sent[0].startsWith("1 passed, 0 repaired, 0 broken"))
    }

    @Test fun missedWindowsAreSkippedNotRunLate() = runBlocking {
        val (s, store, _) = setup()
        clock.t = ZonedDateTime.of(2026, 12, 3, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        s.tick()
        assertEquals(null, store.getMeta(Scheduler.META_NIGHTLY_DATE))
    }

    @Test fun refreshesFollowRefreshMinutesAndTheDock() = runBlocking {
        val (s, store, _) = setup(dockVisible = true)
        clock.t = ZonedDateTime.of(2026, 12, 3, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(listOf("settings-battery"), s.dueRefreshes(clock.now()).map { it.skill.id })
        s.tick()
        assertEquals(1, store.listRuns("settings-battery", 10).count { it.trigger == Trigger.SCHEDULE })
        assertTrue(s.dueRefreshes(clock.now()).isEmpty())
        clock.advance(31 * 60_000L)
        assertEquals(1, s.dueRefreshes(clock.now()).size)

        val (hidden, store2, _) = setup(dockVisible = false)
        hidden.tick()
        assertEquals("refreshes wait for the dock", 0, store2.listRuns("settings-battery", 10).size)
    }
}
