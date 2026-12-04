package dev.deskhand.store

import dev.deskhand.core.J
import dev.deskhand.core.long
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class SkillHealth {
    UNKNOWN, OK, BROKEN, LOGIN_REQUIRED;

    fun wire() = name.lowercase()
}

data class SkillEntry(
    val skill: Skill,
    val health: SkillHealth,
    val updatedAt: Long,
    val lastRun: RunRecord? = null,
    val lastPass: RunRecord? = null,
) {
    fun toJson(includeSkill: Boolean = true): JsonObject = buildJsonObject {
        put("id", skill.id)
        put("name", skill.name)
        put("version", skill.version)
        put("kind", skill.kind.name.lowercase())
        put("risk", skill.risk.name.lowercase())
        put("app", skill.app.pkg)
        put("health", health.wire())
        put("updatedAt", updatedAt)
        lastRun?.let {
            put("lastRunAt", it.startedAt)
            put("lastRunStatus", it.status.wire())
            put("lastOutputs", J.of(it.outputs))
        }
        lastPass?.let {
            put("lastPassAt", it.startedAt)
            put("lastPassOutputs", J.of(it.outputs))
        }
        if (includeSkill) put("skill", SkillCodec.toJson(skill))
    }
}

data class SkillVersionInfo(val version: Int, val savedAt: Long, val note: String)

data class AuditEntry(val id: Long, val at: Long, val kind: String, val actor: String, val summary: String, val data: JsonObject?) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("at", at); put("kind", kind); put("actor", actor); put("summary", summary)
        data?.let { put("data", it) }
    }
}

/** One nightly repair attempt; `before`/`after` hold the changed steps so the log shows the diff. */
data class RepairEntry(
    val id: String,
    val skillId: String,
    val at: Long,
    val fromVersion: Int,
    val toVersion: Int?,
    /** repaired | broken | login_required | skipped */
    val outcome: String,
    val strategy: String,
    val failedStep: Int?,
    val before: JsonObject?,
    val after: JsonObject?,
    val message: String,
    val costUsd: Double,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("skillId", skillId); put("at", at); put("fromVersion", fromVersion)
        toVersion?.let { put("toVersion", it) }
        put("outcome", outcome); put("strategy", strategy)
        failedStep?.let { put("failedStep", it) }
        before?.let { put("before", it) }
        after?.let { put("after", it) }
        put("message", message); put("costUsd", costUsd)
    }

    companion object {
        fun fromJson(o: JsonObject) = RepairEntry(
            id = o.str("id") ?: "", skillId = o.str("skillId") ?: "", at = o.long("at") ?: 0,
            fromVersion = (o.long("fromVersion") ?: 0).toInt(), toVersion = o.long("toVersion")?.toInt(),
            outcome = o.str("outcome") ?: "", strategy = o.str("strategy") ?: "", failedStep = o.long("failedStep")?.toInt(),
            before = o.obj("before"), after = o.obj("after"), message = o.str("message") ?: "",
            costUsd = o["costUsd"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() } ?: 0.0,
        )
    }
}

data class StoredTrace(val id: String, val status: String, val createdAt: Long, val json: JsonObject)

/**
 * Persistence for skills (with every version), runs (with per-step UI trees and failure
 * screenshots), traces, repairs, the audit log and small key/value metadata.
 * SqliteStore is the phone implementation; MemoryStore backs unit tests.
 */
interface Store {
    /** Saves a skill. Unchanged content keeps the current version; any change becomes version+1. */
    fun saveSkill(skill: Skill, note: String, now: Long): Skill
    fun getSkill(id: String): SkillEntry?
    fun listSkills(): List<SkillEntry>
    fun deleteSkill(id: String): Boolean
    fun skillVersion(id: String, version: Int): Skill?
    fun skillVersions(id: String): List<SkillVersionInfo>
    fun setHealth(id: String, health: SkillHealth)

    fun saveRun(rec: RunRecord, screenshot: ByteArray?)
    /** Full record including every step's UI tree. */
    fun getRun(id: String): RunRecord?
    /** Newest first; step trees omitted. */
    fun listRuns(skillId: String?, limit: Int): List<RunRecord>
    /** Newest run for a skill (with trees). passedOnly = the last PASS. */
    fun lastRun(skillId: String, passedOnly: Boolean): RunRecord?
    fun screenshot(runId: String): ByteArray?

    fun saveTrace(id: String, status: String, json: JsonObject, now: Long)
    fun getTrace(id: String): StoredTrace?
    fun listTraces(limit: Int): List<StoredTrace>

    fun addRepair(e: RepairEntry)
    fun listRepairs(skillId: String?, limit: Int): List<RepairEntry>

    fun audit(kind: String, actor: String, summary: String, data: JsonObject? = null, now: Long = System.currentTimeMillis())
    fun listAudit(limit: Int): List<AuditEntry>

    fun getMeta(key: String): String?
    fun setMeta(key: String, value: String?)

    /** Drops old trees/screenshots/runs so the database stays small on a 24/7 device. */
    fun prune(now: Long)

    companion object {
        const val KEEP_TREES_PER_SKILL = 30
        const val KEEP_RUN_DAYS = 30L
        const val KEEP_AUDIT_DAYS = 90L
        const val DAY_MS = 86_400_000L

        fun sameContent(a: Skill, b: Skill): Boolean = SkillCodec.toJson(a.withVersion(1)) == SkillCodec.toJson(b.withVersion(1))

        fun stripTrees(r: RunRecord): RunRecord = r.copy(steps = r.steps.map { it.copy(tree = null) })
    }
}
