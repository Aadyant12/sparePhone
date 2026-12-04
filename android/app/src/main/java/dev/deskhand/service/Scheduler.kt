package dev.deskhand.service

import dev.deskhand.approvals.Notifier
import dev.deskhand.core.Clock
import dev.deskhand.core.Log
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.Trigger
import dev.deskhand.store.SkillEntry
import dev.deskhand.store.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZonedDateTime

/**
 * Lives inside the foreground service (no WorkManager): ticks every 30 s and
 *  - writes a heartbeat (the health widget shows it),
 *  - refreshes read skills whose refreshMinutes are due (by default only while the dock is in front),
 *  - runs the nightly check at the configured time (default 03:00),
 *  - sends the summary at the configured hour (default 08:00).
 * Missed windows are skipped rather than run hours late, so a daytime reboot never hijacks the screen.
 */
class Scheduler(
    private val scope: CoroutineScope,
    private val store: Store,
    private val engine: Engine,
    private val nightly: Nightly,
    private val queue: RunQueue,
    private val settings: Settings,
    private val notifier: Notifier?,
    private val dockVisible: () -> Boolean,
    private val beforeScreenJob: suspend () -> Unit = {},
    private val clock: Clock = Clock.System,
    private val tickMs: Long = 30_000,
) {
    private var job: Job? = null
    @Volatile var nightlyRunning = false
        private set

    fun start() {
        if (job != null) return
        job = scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: Exception) {
                    Log.e("scheduler tick failed", e)
                }
                delay(tickMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun local(now: Long): ZonedDateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), clock.zone())

    /** True if `now` falls in [hh:mm, hh:mm + windowMinutes) local time. */
    internal fun inWindow(now: Long, hour: Int, minute: Int, windowMinutes: Int = 180): Boolean {
        val t = local(now)
        val start = t.toLocalDate().atTime(hour, minute).atZone(clock.zone())
        val mins = java.time.Duration.between(start, t).toMinutes()
        return mins in 0 until windowMinutes
    }

    internal fun today(now: Long): String = local(now).toLocalDate().toString()

    internal fun dueRefreshes(now: Long): List<SkillEntry> = store.listSkills()
        .filter { it.skill.kind == SkillKind.READ && it.skill.schedule.refreshMinutes != null }
        .filter { e ->
            val last = e.lastRun?.startedAt ?: 0L
            now - last >= e.skill.schedule.refreshMinutes!! * 60_000L
        }
        .sortedBy { it.lastRun?.startedAt ?: 0L }

    suspend fun tick() {
        val now = clock.now()
        store.setMeta(META_HEARTBEAT, now.toString())
        val today = today(now)

        if (inWindow(now, settings.nightlyHour, settings.nightlyMinute) && store.getMeta(META_NIGHTLY_DATE) != today) {
            store.setMeta(META_NIGHTLY_DATE, today)
            runNightlyNow()
            return
        }

        if (inWindow(now, settings.summaryHour, 0) && store.getMeta(META_SUMMARY_DATE) != today &&
            store.getMeta(META_NIGHTLY_DATE) == today && notifier != null
        ) {
            store.setMeta(META_SUMMARY_DATE, today)
            val sent = nightly.sendSummary(notifier)
            Log.i("nightly summary sent=$sent")
        }

        if (queue.busy.value || queue.pending > 0) return
        if (settings.refreshOnlyWhenDockVisible && !dockVisible()) return
        val due = dueRefreshes(now).firstOrNull() ?: return
        Log.d("scheduled refresh of ${due.skill.id}")
        if (!dockVisible()) beforeScreenJob()
        engine.run(due.skill.id, emptyMap(), Trigger.SCHEDULE)
    }

    suspend fun runNightlyNow(): NightlyReport {
        nightlyRunning = true
        try {
            beforeScreenJob()
            return nightly.run()
        } finally {
            nightlyRunning = false
            if (settings.returnToDock) queue.run("return to dock", returnToDock = true) { }
        }
    }

    companion object {
        const val META_HEARTBEAT = "heartbeat"
        const val META_NIGHTLY_DATE = "nightly.date"
        const val META_SUMMARY_DATE = "summary.date"
    }
}
