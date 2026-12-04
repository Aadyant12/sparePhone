package dev.deskhand.service

import dev.deskhand.approvals.Notifier
import dev.deskhand.core.Clock
import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.arr
import dev.deskhand.core.double
import dev.deskhand.core.long
import dev.deskhand.core.str
import dev.deskhand.skills.RunOptions
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.SkillRunner
import dev.deskhand.skills.Trigger
import dev.deskhand.store.RepairEntry
import dev.deskhand.store.SkillHealth
import dev.deskhand.store.Store
import dev.deskhand.teach.Repairer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class NightlyItem(val skillId: String, val name: String, val status: String, val message: String)

data class NightlyReport(val startedAt: Long, val finishedAt: Long, val items: List<NightlyItem>, val costUsd: Double) {
    fun count(s: String) = items.count { it.status == s }

    fun toJson(): JsonObject = buildJsonObject {
        put("startedAt", startedAt); put("finishedAt", finishedAt); put("costUsd", costUsd)
        put("items", JsonArray(items.map { J.obj("skillId" to it.skillId, "name" to it.name, "status" to it.status, "message" to it.message) }))
    }

    /** The 08:00 message: passed, repaired, broken. */
    fun summaryText(): String = buildString {
        append("${count("pass")} passed, ${count("repaired")} repaired, ${count("broken")} broken")
        if (count("login_required") > 0) append(", ${count("login_required")} need login")
        if (count("skipped") > 0) append(", ${count("skipped")} skipped")
        append(". Cost $${"%.3f".format(costUsd)}.")
        items.filter { it.status != "pass" }.forEach { append("\n• ").append(it.name).append(": ").append(it.status).append(" — ").append(it.message.take(140)) }
    }

    companion object {
        fun fromJson(o: JsonObject) = NightlyReport(
            o.long("startedAt") ?: 0, o.long("finishedAt") ?: 0,
            o.arr("items")?.map { val i = it as JsonObject; NightlyItem(i.str("skillId") ?: "", i.str("name") ?: "", i.str("status") ?: "", i.str("message") ?: "") } ?: emptyList(),
            o.double("costUsd") ?: 0.0,
        )
    }
}

/**
 * Nightly check and repair: replay every skill with nightlyCheck (act skills as dry runs, so
 * nothing is sent or bought), repair failures within the nightly budget, keep the old version
 * when a repair can't be verified.
 */
class Nightly(
    private val store: Store,
    private val runner: SkillRunner,
    private val queue: RunQueue,
    private val repairer: Repairer?,
    private val settings: Settings,
    private val clock: Clock = Clock.System,
) {
    suspend fun run(): NightlyReport {
        val started = clock.now()
        val items = mutableListOf<NightlyItem>()
        var spent = 0.0
        val skills = store.listSkills().filter { it.skill.schedule.nightlyCheck }
        Log.i("nightly: checking ${skills.size} skills")
        for (entry in skills) {
            val skill = entry.skill
            val result = queue.run("nightly ${skill.id}", returnToDock = false) {
                runner.run(skill, emptyMap(), RunOptions(trigger = Trigger.NIGHTLY, dryRun = skill.kind == SkillKind.ACT))
            }
            val rec = result.record
            store.saveRun(rec, result.screenshot)
            if (rec.passed) {
                store.setHealth(skill.id, SkillHealth.OK)
                items += NightlyItem(skill.id, skill.name, "pass", "${rec.durationMs} ms")
                continue
            }
            if (rec.status == RunStatus.ERROR) {
                items += NightlyItem(skill.id, skill.name, "skipped", rec.error ?: "error")
                continue
            }
            // Each repair may spend up to repairCostCapUsd, but never more than what is left of the nightly budget.
            val budgetLeft = settings.nightlyBudgetUsd - spent
            val r = when {
                repairer == null -> null
                rec.status != RunStatus.LOGIN_REQUIRED && budgetLeft <= 0.0 -> null
                else -> queue.run("repair ${skill.id}", returnToDock = false) {
                    repairer.repair(skill, rec, minOf(settings.repairCostCapUsd, budgetLeft.coerceAtLeast(0.0)))
                }
            }
            if (r == null) {
                store.setHealth(skill.id, SkillHealth.BROKEN)
                items += NightlyItem(skill.id, skill.name, "broken", "no repair attempted (nightly budget used up or repair unavailable): ${rec.error}")
                continue
            }
            spent += r.costUsd
            when (r.outcome) {
                "repaired" -> {
                    val saved = store.saveSkill(r.skill!!, "nightly repair (${r.strategy})", clock.now())
                    store.setHealth(skill.id, SkillHealth.OK)
                    store.addRepair(RepairEntry(Ids.newId("rep"), skill.id, clock.now(), skill.version, saved.version, "repaired", r.strategy, r.failedStep, r.before, r.after, r.message, r.costUsd))
                    items += NightlyItem(skill.id, skill.name, "repaired", "v${skill.version} → v${saved.version} via ${r.strategy}")
                }
                "login_required" -> {
                    store.setHealth(skill.id, SkillHealth.LOGIN_REQUIRED)
                    store.addRepair(RepairEntry(Ids.newId("rep"), skill.id, clock.now(), skill.version, null, "login_required", r.strategy, r.failedStep, null, null, r.message, r.costUsd))
                    items += NightlyItem(skill.id, skill.name, "login_required", r.message)
                }
                else -> {
                    store.setHealth(skill.id, SkillHealth.BROKEN)
                    store.addRepair(RepairEntry(Ids.newId("rep"), skill.id, clock.now(), skill.version, null, "broken", r.strategy, r.failedStep, r.before, r.after, r.message, r.costUsd))
                    items += NightlyItem(skill.id, skill.name, "broken", "${rec.error ?: rec.status.wire()} | repair: ${r.message}")
                }
            }
        }
        val report = NightlyReport(started, clock.now(), items, spent)
        store.setMeta(META_LAST, J.str(report.toJson()))
        store.audit("nightly", "scheduler", report.summaryText().lineSequence().first(), now = clock.now())
        store.prune(clock.now())
        return report
    }

    fun lastReport(): NightlyReport? = store.getMeta(META_LAST)?.let { runCatching { NightlyReport.fromJson(J.parseObject(it)) }.getOrNull() }

    suspend fun sendSummary(notifier: Notifier): Boolean {
        val r = lastReport() ?: return false
        return notifier.notify("Deskhand nightly check", r.summaryText(), priority = if (r.count("broken") > 0) 4 else 2, tags = listOf("robot"))
    }

    companion object {
        const val META_LAST = "nightly.last"
    }
}
