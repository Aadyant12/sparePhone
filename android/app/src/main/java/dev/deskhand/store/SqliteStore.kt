package dev.deskhand.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.deskhand.core.J
import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.UiTree
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * SQLite store on the phone (plain SQLiteOpenHelper: no Room/KSP, per "prefer Android SDK APIs").
 * Tables: skills, skill_versions, runs, run_steps (gzipped UI trees), screenshots, traces (gzipped),
 * repairs, audit, meta. All access is serialized through the helper's single connection.
 */
class SqliteStore(context: Context) : SQLiteOpenHelper(context, "deskhand.db", null, VERSION), Store {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE skills (id TEXT PRIMARY KEY, json TEXT NOT NULL, version INTEGER NOT NULL, health TEXT NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE skill_versions (id TEXT NOT NULL, version INTEGER NOT NULL, json TEXT NOT NULL, saved_at INTEGER NOT NULL, note TEXT, PRIMARY KEY (id, version))")
        db.execSQL("CREATE TABLE runs (id TEXT PRIMARY KEY, skill_id TEXT NOT NULL, status TEXT NOT NULL, trigger TEXT NOT NULL, started_at INTEGER NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX runs_by_skill ON runs (skill_id, started_at)")
        db.execSQL("CREATE TABLE run_steps (run_id TEXT NOT NULL, idx INTEGER NOT NULL, tree BLOB, PRIMARY KEY (run_id, idx))")
        db.execSQL("CREATE TABLE screenshots (run_id TEXT PRIMARY KEY, jpeg BLOB NOT NULL)")
        db.execSQL("CREATE TABLE traces (id TEXT PRIMARY KEY, status TEXT NOT NULL, created_at INTEGER NOT NULL, json BLOB NOT NULL)")
        db.execSQL("CREATE TABLE repairs (id TEXT PRIMARY KEY, skill_id TEXT NOT NULL, at INTEGER NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE audit (id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, kind TEXT NOT NULL, actor TEXT NOT NULL, summary TEXT NOT NULL, data TEXT)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 is the first schema. Add migrations here; never drop user data.
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    private val db: SQLiteDatabase get() = writableDatabase

    private fun gzip(s: String): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(s.toByteArray(Charsets.UTF_8)) }
        return bos.toByteArray()
    }

    private fun gunzip(b: ByteArray): String = GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes().toString(Charsets.UTF_8) }

    // ---- skills -----------------------------------------------------------------------------

    override fun saveSkill(skill: Skill, note: String, now: Long): Skill = synchronized(this) {
        val cur = getSkillOnly(skill.id)
        if (cur != null && Store.sameContent(cur.first, skill)) return cur.first
        val maxV = db.rawQuery("SELECT MAX(version) FROM skill_versions WHERE id = ?", arrayOf(skill.id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
        }
        val saved = skill.withVersion(maxV + 1)
        val json = J.str(SkillCodec.toJson(saved))
        db.beginTransaction()
        try {
            db.insertOrThrow("skill_versions", null, ContentValues().apply {
                put("id", saved.id); put("version", saved.version); put("json", json); put("saved_at", now); put("note", note)
            })
            db.insertWithOnConflict("skills", null, ContentValues().apply {
                put("id", saved.id); put("json", json); put("version", saved.version)
                put("health", (cur?.second ?: SkillHealth.UNKNOWN).name); put("updated_at", now)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        saved
    }

    private fun getSkillOnly(id: String): Triple<Skill, SkillHealth, Long>? =
        db.rawQuery("SELECT json, health, updated_at FROM skills WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null
            else Triple(SkillCodec.parse(c.getString(0)), runCatching { SkillHealth.valueOf(c.getString(1)) }.getOrDefault(SkillHealth.UNKNOWN), c.getLong(2))
        }

    override fun getSkill(id: String): SkillEntry? {
        val (s, h, at) = getSkillOnly(id) ?: return null
        return SkillEntry(s, h, at, latestRun(id, false, withTrees = false), latestRun(id, true, withTrees = false))
    }

    override fun listSkills(): List<SkillEntry> {
        val ids = db.rawQuery("SELECT id FROM skills ORDER BY id", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return ids.mapNotNull { runCatching { getSkill(it) }.getOrNull() }
    }

    override fun deleteSkill(id: String): Boolean {
        db.delete("skill_versions", "id = ?", arrayOf(id))
        return db.delete("skills", "id = ?", arrayOf(id)) > 0
    }

    override fun skillVersion(id: String, version: Int): Skill? =
        db.rawQuery("SELECT json FROM skill_versions WHERE id = ? AND version = ?", arrayOf(id, version.toString())).use { c ->
            if (c.moveToFirst()) SkillCodec.parse(c.getString(0)) else null
        }

    override fun skillVersions(id: String): List<SkillVersionInfo> =
        db.rawQuery("SELECT version, saved_at, note FROM skill_versions WHERE id = ? ORDER BY version", arrayOf(id)).use { c ->
            buildList { while (c.moveToNext()) add(SkillVersionInfo(c.getInt(0), c.getLong(1), c.getString(2) ?: "")) }
        }

    override fun setHealth(id: String, health: SkillHealth) {
        db.update("skills", ContentValues().apply { put("health", health.name) }, "id = ?", arrayOf(id))
    }

    // ---- runs -------------------------------------------------------------------------------

    override fun saveRun(rec: RunRecord, screenshot: ByteArray?): Unit = synchronized(this) {
        db.beginTransaction()
        try {
            db.insertWithOnConflict("runs", null, ContentValues().apply {
                put("id", rec.id); put("skill_id", rec.skillId); put("status", rec.status.name); put("trigger", rec.trigger.name)
                put("started_at", rec.startedAt); put("json", J.str(rec.toJson("none")))
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("run_steps", "run_id = ?", arrayOf(rec.id))
            rec.steps.forEach { s ->
                val tree = s.tree ?: return@forEach
                db.insert("run_steps", null, ContentValues().apply {
                    put("run_id", rec.id); put("idx", s.index); put("tree", gzip(J.str(tree.toJson())))
                })
            }
            if (screenshot != null) {
                db.insertWithOnConflict("screenshots", null, ContentValues().apply { put("run_id", rec.id); put("jpeg", screenshot) }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun withTrees(r: RunRecord): RunRecord {
        val trees = db.rawQuery("SELECT idx, tree FROM run_steps WHERE run_id = ?", arrayOf(r.id)).use { c ->
            buildMap { while (c.moveToNext()) put(c.getInt(0), runCatching { UiTree.fromJson(J.parseObject(gunzip(c.getBlob(1)))) }.getOrNull()) }
        }
        return r.copy(steps = r.steps.map { it.copy(tree = trees[it.index]) })
    }

    override fun getRun(id: String): RunRecord? =
        db.rawQuery("SELECT json FROM runs WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) RunRecord.fromJson(J.parseObject(c.getString(0))) else null
        }?.let { withTrees(it) }

    override fun listRuns(skillId: String?, limit: Int): List<RunRecord> {
        val c = if (skillId == null) db.rawQuery("SELECT json FROM runs ORDER BY started_at DESC LIMIT ?", arrayOf(limit.toString()))
        else db.rawQuery("SELECT json FROM runs WHERE skill_id = ? ORDER BY started_at DESC LIMIT ?", arrayOf(skillId, limit.toString()))
        return c.use { cur -> buildList { while (cur.moveToNext()) add(RunRecord.fromJson(J.parseObject(cur.getString(0)))) } }
    }

    private fun latestRun(skillId: String, passedOnly: Boolean, withTrees: Boolean): RunRecord? {
        val sql = if (passedOnly) "SELECT json FROM runs WHERE skill_id = ? AND status = '${RunStatus.PASS.name}' ORDER BY started_at DESC LIMIT 1"
        else "SELECT json FROM runs WHERE skill_id = ? AND status != '${RunStatus.RUNNING.name}' ORDER BY started_at DESC LIMIT 1"
        val r = db.rawQuery(sql, arrayOf(skillId)).use { c -> if (c.moveToFirst()) RunRecord.fromJson(J.parseObject(c.getString(0))) else null }
        return if (withTrees && r != null) withTrees(r) else r
    }

    override fun lastRun(skillId: String, passedOnly: Boolean): RunRecord? = latestRun(skillId, passedOnly, withTrees = true)

    override fun screenshot(runId: String): ByteArray? =
        db.rawQuery("SELECT jpeg FROM screenshots WHERE run_id = ?", arrayOf(runId)).use { c -> if (c.moveToFirst()) c.getBlob(0) else null }

    // ---- traces, repairs, audit, meta ----------------------------------------------------------

    override fun saveTrace(id: String, status: String, json: JsonObject, now: Long) {
        val created = db.rawQuery("SELECT created_at FROM traces WHERE id = ?", arrayOf(id)).use { c -> if (c.moveToFirst()) c.getLong(0) else now }
        db.insertWithOnConflict("traces", null, ContentValues().apply {
            put("id", id); put("status", status); put("created_at", created); put("json", gzip(J.str(json)))
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun getTrace(id: String): StoredTrace? =
        db.rawQuery("SELECT status, created_at, json FROM traces WHERE id = ?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) StoredTrace(id, c.getString(0), c.getLong(1), J.parseObject(gunzip(c.getBlob(2)))) else null
        }

    override fun listTraces(limit: Int): List<StoredTrace> =
        db.rawQuery("SELECT id, status, created_at, json FROM traces ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            buildList { while (c.moveToNext()) add(StoredTrace(c.getString(0), c.getString(1), c.getLong(2), J.parseObject(gunzip(c.getBlob(3))))) }
        }

    override fun addRepair(e: RepairEntry) {
        db.insertWithOnConflict("repairs", null, ContentValues().apply {
            put("id", e.id); put("skill_id", e.skillId); put("at", e.at); put("json", J.str(e.toJson()))
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun listRepairs(skillId: String?, limit: Int): List<RepairEntry> {
        val c = if (skillId == null) db.rawQuery("SELECT json FROM repairs ORDER BY at DESC LIMIT ?", arrayOf(limit.toString()))
        else db.rawQuery("SELECT json FROM repairs WHERE skill_id = ? ORDER BY at DESC LIMIT ?", arrayOf(skillId, limit.toString()))
        return c.use { cur -> buildList { while (cur.moveToNext()) add(RepairEntry.fromJson(J.parseObject(cur.getString(0)))) } }
    }

    override fun audit(kind: String, actor: String, summary: String, data: JsonObject?, now: Long) {
        db.insert("audit", null, ContentValues().apply {
            put("at", now); put("kind", kind); put("actor", actor); put("summary", summary.take(2000)); put("data", data?.let { J.str(it).take(20_000) })
        })
    }

    override fun listAudit(limit: Int): List<AuditEntry> =
        db.rawQuery("SELECT id, at, kind, actor, summary, data FROM audit ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(AuditEntry(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4),
                    c.getString(5)?.let { runCatching { J.parseObject(it) }.getOrNull() }))
            }
        }

    override fun getMeta(key: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    override fun setMeta(key: String, value: String?) {
        if (value == null) db.delete("meta", "key = ?", arrayOf(key))
        else db.insertWithOnConflict("meta", null, ContentValues().apply { put("key", key); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun prune(now: Long): Unit = synchronized(this) {
        val cutoff = now - Store.KEEP_RUN_DAYS * Store.DAY_MS
        db.execSQL("DELETE FROM run_steps WHERE run_id IN (SELECT id FROM runs WHERE started_at < ?)", arrayOf(cutoff))
        db.execSQL("DELETE FROM screenshots WHERE run_id IN (SELECT id FROM runs WHERE started_at < ?)", arrayOf(cutoff))
        db.execSQL("DELETE FROM runs WHERE started_at < ?", arrayOf(cutoff))
        db.execSQL("DELETE FROM audit WHERE at < ?", arrayOf(now - Store.KEEP_AUDIT_DAYS * Store.DAY_MS))
        db.execSQL("DELETE FROM traces WHERE created_at < ?", arrayOf(cutoff))
        // Keep step trees only for each skill's newest KEEP_TREES_PER_SKILL runs and its last passing run.
        val skills = db.rawQuery("SELECT id FROM skills", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        for (sid in skills) {
            val keep = db.rawQuery("SELECT id FROM runs WHERE skill_id = ? ORDER BY started_at DESC LIMIT ?", arrayOf(sid, Store.KEEP_TREES_PER_SKILL.toString()))
                .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }.toMutableSet()
            latestRun(sid, true, withTrees = false)?.let { keep += it.id }
            val old = db.rawQuery("SELECT id FROM runs WHERE skill_id = ?", arrayOf(sid)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                .filter { it !in keep }
            old.forEach { rid ->
                db.delete("run_steps", "run_id = ?", arrayOf(rid))
                db.delete("screenshots", "run_id = ?", arrayOf(rid))
            }
        }
        runCatching { db.execSQL("VACUUM") } // best effort; fails harmlessly if another reader is active
        Unit
    }

    companion object {
        const val VERSION = 1
    }
}
