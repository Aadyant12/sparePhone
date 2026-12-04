package dev.deskhand.store

import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.Skill
import kotlinx.serialization.json.JsonObject

/** In-memory Store for unit tests and the JVM simulator. Same semantics as SqliteStore. */
class MemoryStore : Store {
    private val lock = Any()
    private val skills = linkedMapOf<String, Triple<Skill, SkillHealth, Long>>()
    private val versions = linkedMapOf<String, MutableList<Triple<Skill, Long, String>>>()
    private val runs = mutableListOf<RunRecord>()
    private val shots = hashMapOf<String, ByteArray>()
    private val traces = linkedMapOf<String, StoredTrace>()
    private val repairs = mutableListOf<RepairEntry>()
    private val auditLog = mutableListOf<AuditEntry>()
    private val meta = hashMapOf<String, String>()

    override fun saveSkill(skill: Skill, note: String, now: Long): Skill = synchronized(lock) {
        val cur = skills[skill.id]?.first
        if (cur != null && Store.sameContent(cur, skill)) return cur
        val v = (versions[skill.id]?.maxOfOrNull { it.first.version } ?: 0) + 1
        val saved = skill.withVersion(v)
        skills[skill.id] = Triple(saved, skills[skill.id]?.second ?: SkillHealth.UNKNOWN, now)
        versions.getOrPut(skill.id) { mutableListOf() }.add(Triple(saved, now, note))
        saved
    }

    override fun getSkill(id: String): SkillEntry? = synchronized(lock) {
        val (s, h, at) = skills[id] ?: return null
        SkillEntry(s, h, at, lastRun(id, false)?.let(Store::stripTrees), lastRun(id, true)?.let(Store::stripTrees))
    }

    override fun listSkills(): List<SkillEntry> = synchronized(lock) { skills.keys.toList().mapNotNull { getSkill(it) } }

    override fun deleteSkill(id: String): Boolean = synchronized(lock) {
        versions.remove(id)
        skills.remove(id) != null
    }

    override fun skillVersion(id: String, version: Int): Skill? = synchronized(lock) {
        versions[id]?.firstOrNull { it.first.version == version }?.first
    }

    override fun skillVersions(id: String): List<SkillVersionInfo> = synchronized(lock) {
        versions[id]?.map { SkillVersionInfo(it.first.version, it.second, it.third) } ?: emptyList()
    }

    override fun setHealth(id: String, health: SkillHealth) = synchronized(lock) {
        skills[id]?.let { skills[id] = Triple(it.first, health, it.third) }
        Unit
    }

    override fun saveRun(rec: RunRecord, screenshot: ByteArray?) = synchronized(lock) {
        runs.removeAll { it.id == rec.id }
        runs += rec
        if (screenshot != null) shots[rec.id] = screenshot
        Unit
    }

    override fun getRun(id: String): RunRecord? = synchronized(lock) { runs.firstOrNull { it.id == id } }

    override fun listRuns(skillId: String?, limit: Int): List<RunRecord> = synchronized(lock) {
        runs.filter { skillId == null || it.skillId == skillId }.sortedByDescending { it.startedAt }.take(limit).map(Store::stripTrees)
    }

    override fun lastRun(skillId: String, passedOnly: Boolean): RunRecord? = synchronized(lock) {
        runs.filter { it.skillId == skillId && (!passedOnly || it.status == RunStatus.PASS) }
            .maxByOrNull { it.startedAt }
    }

    override fun screenshot(runId: String): ByteArray? = synchronized(lock) { shots[runId] }

    override fun saveTrace(id: String, status: String, json: JsonObject, now: Long) = synchronized(lock) {
        val created = traces[id]?.createdAt ?: now
        traces[id] = StoredTrace(id, status, created, json)
    }

    override fun getTrace(id: String): StoredTrace? = synchronized(lock) { traces[id] }

    override fun listTraces(limit: Int): List<StoredTrace> = synchronized(lock) {
        traces.values.sortedByDescending { it.createdAt }.take(limit)
    }

    override fun addRepair(e: RepairEntry) = synchronized(lock) { repairs += e; Unit }

    override fun listRepairs(skillId: String?, limit: Int): List<RepairEntry> = synchronized(lock) {
        repairs.filter { skillId == null || it.skillId == skillId }.sortedByDescending { it.at }.take(limit)
    }

    override fun audit(kind: String, actor: String, summary: String, data: JsonObject?, now: Long) = synchronized(lock) {
        auditLog += AuditEntry(auditLog.size + 1L, now, kind, actor, summary, data)
    }

    override fun listAudit(limit: Int): List<AuditEntry> = synchronized(lock) { auditLog.reversed().take(limit) }

    override fun getMeta(key: String): String? = synchronized(lock) { meta[key] }

    override fun setMeta(key: String, value: String?) = synchronized(lock) {
        if (value == null) meta.remove(key) else meta[key] = value
        Unit
    }

    override fun prune(now: Long) = synchronized(lock) {
        runs.removeAll { now - it.startedAt > Store.KEEP_RUN_DAYS * Store.DAY_MS }
        Unit
    }
}
