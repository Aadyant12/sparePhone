package dev.deskhand.service

import dev.deskhand.approvals.ApprovalGate
import dev.deskhand.core.Clock
import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.skills.Risk
import dev.deskhand.skills.RunOptions
import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.SkillRunner
import dev.deskhand.skills.RunQueue
import dev.deskhand.skills.Trigger
import dev.deskhand.store.SkillHealth
import dev.deskhand.store.Store
import dev.deskhand.teach.Compiler
import dev.deskhand.teach.TeachRequest
import dev.deskhand.teach.Teacher
import dev.deskhand.teach.Trace
import dev.deskhand.teach.TraceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

class NotFoundException(msg: String) : Exception(msg)

/**
 * The one place that coordinates store, run queue, runner, approvals, teacher and compiler.
 * REST routes, the MCP endpoint, the dock and the scheduler all call this, so approval rules and
 * auditing are applied the same way everywhere.
 */
class Engine(
    val store: Store,
    val runner: SkillRunner,
    val queue: RunQueue,
    val approvals: ApprovalGate,
    val settings: Settings,
    private val teacher: Teacher?,
    private val compiler: Compiler?,
    private val scope: CoroutineScope,
    val clock: Clock = Clock.System,
) {
    fun saveSkill(skill: Skill, note: String, actor: String): Skill {
        val problems = SkillCodec.validate(skill)
        if (problems.isNotEmpty()) throw dev.deskhand.skills.SkillFormatException(problems)
        val saved = store.saveSkill(skill, note, clock.now())
        store.audit("skill.save", actor, "${saved.id} v${saved.version}: $note", now = clock.now())
        return saved
    }

    fun saveSkillJson(json: JsonObject, note: String, actor: String): Skill = saveSkill(SkillCodec.parse(json), note, actor)

    fun skill(id: String): Skill = store.getSkill(id)?.skill ?: throw NotFoundException("No skill '$id'")

    /**
     * Runs a skill through the queue and records the result.
     * Approval rules: medium risk needs approval when an agent (MCP) asks; high risk always stops at
     * its confirmGate for approval inside the run. Scheduled runs never run act skills.
     */
    suspend fun run(skillId: String, params: Map<String, String>, trigger: Trigger, dryRun: Boolean = false, runId: String = Ids.newId("run")): RunRecord {
        val skill = skill(skillId)
        val now = clock.now()
        fun refused(status: RunStatus, msg: String): RunRecord {
            val rec = RunRecord(runId, skill.id, skill.version, trigger, status, now, 0, params, emptyMap(), error = msg, dryRun = dryRun)
            store.saveRun(rec, null)
            store.audit("run.refused", trigger.wire(), "${skill.id}: $msg", now = clock.now())
            return rec
        }
        if (skill.kind == SkillKind.ACT && (trigger == Trigger.SCHEDULE) && !dryRun) return refused(RunStatus.ERROR, "act skills never run on a schedule")
        if (trigger.isAgent && skill.risk == Risk.MEDIUM && !dryRun) {
            val d = approvals.request(
                "Agent wants to run \"${skill.name}\"" + if (params.isNotEmpty()) " with $params" else "",
                skill.risk,
                mapOf("skill" to skill.id, "params" to params.toString()),
            )
            store.audit("approval", "mcp", "${skill.id}: ${d.name.lowercase()}", now = clock.now())
            if (!d.approved) return refused(RunStatus.DENIED, "not approved (${d.name.lowercase()})")
        }
        store.audit("run.start", trigger.wire(), "${skill.id} v${skill.version} $params", now = clock.now())
        val result = queue.run("run ${skill.id}", returnToDock = settings.returnToDock) {
            runner.run(skill, params, RunOptions(trigger = trigger, dryRun = dryRun, runId = runId))
        }
        val rec = result.record
        store.saveRun(rec, result.screenshot)
        when (rec.status) {
            RunStatus.PASS -> store.setHealth(skill.id, SkillHealth.OK)
            RunStatus.LOGIN_REQUIRED -> store.setHealth(skill.id, SkillHealth.LOGIN_REQUIRED)
            else -> {}
        }
        store.audit("run.end", trigger.wire(), "${skill.id}: ${rec.status.wire()} in ${rec.durationMs} ms", J.of(rec.outputs) as JsonObject, clock.now())
        return rec
    }

    /** Queues a run and returns its id immediately. Poll GET /runs/{id}. */
    fun runAsync(skillId: String, params: Map<String, String>, trigger: Trigger, dryRun: Boolean = false): String {
        val skill = skill(skillId)
        val runId = Ids.newId("run")
        store.saveRun(RunRecord(runId, skill.id, skill.version, trigger, RunStatus.RUNNING, clock.now(), 0, params, emptyMap(), dryRun = dryRun), null)
        scope.launch {
            try {
                run(skillId, params, trigger, dryRun, runId)
            } catch (e: Exception) {
                Log.e("async run $runId failed", e)
                store.saveRun(RunRecord(runId, skill.id, skill.version, trigger, RunStatus.ERROR, clock.now(), 0, params, emptyMap(), error = e.message), null)
            }
        }
        return runId
    }

    /**
     * Teach → compile → verify 3/3 → save, all inside one queue job (they all need the screen).
     * Returns the trace id immediately; GET /traces/{id} shows progress.
     */
    fun startTeach(req: TeachRequest, actor: String): String {
        val t = teacher ?: throw IllegalStateException("Teaching is not available")
        val traceId = Ids.newId("trace")
        val initial = Trace(traceId, req, emptyList(), TraceStatus.RUNNING, createdAt = clock.now())
        store.saveTrace(traceId, initial.status.wire(), initial.toJson(), clock.now())
        store.audit("teach.start", actor, "${req.app}: ${req.goal}", now = clock.now())
        scope.launch {
            try {
                queue.run("teach ${req.app}", returnToDock = settings.returnToDock) {
                    val trace = t.teach(req, traceId)
                    store.saveTrace(traceId, trace.status.wire(), trace.toJson(), clock.now())
                    if (trace.status == TraceStatus.DONE) compileAndSave(trace, actor)
                }
            } catch (e: Exception) {
                Log.e("teach $traceId failed", e)
                val failed = initial.copy(status = TraceStatus.FAILED, reason = e.message, finishedAt = clock.now())
                store.saveTrace(traceId, failed.status.wire(), failed.toJson(), clock.now())
            }
        }
        return traceId
    }

    /** Re-compiles a stored trace (e.g. after a verify failure). Runs in the queue. */
    suspend fun compileTrace(traceId: String, actor: String): Trace {
        val stored = store.getTrace(traceId) ?: throw NotFoundException("No trace '$traceId'")
        val trace = Trace.fromJson(stored.json)
        return queue.run("compile $traceId", returnToDock = settings.returnToDock) { compileAndSave(trace, actor) }
    }

    private suspend fun compileAndSave(trace: Trace, actor: String): Trace {
        val c = compiler ?: throw IllegalStateException("Compiler is not available")
        val result = c.compile(trace)
        val skill = result.skill
        if (skill == null) {
            val t = trace.copy(status = TraceStatus.COMPILE_FAILED, compileError = result.error)
            store.saveTrace(trace.id, t.status.wire(), t.toJson(), clock.now())
            return t
        }
        // Don't silently overwrite an unrelated skill that happens to have the same slug.
        var id = skill.id
        if (trace.request.skillId == null) {
            var n = 2
            while (store.getSkill(id) != null) id = "${skill.id}-${n++}"
        }
        val candidate = skill.copy(id = id)
        val verify = c.verify(candidate, 3)
        val t = if (verify.passed) {
            val saved = saveSkill(candidate, "taught from ${trace.id}", actor)
            trace.copy(status = TraceStatus.COMPILED, skillId = saved.id, costUsd = trace.costUsd + result.costUsd, compileError = null)
        } else {
            trace.copy(status = TraceStatus.COMPILE_FAILED, costUsd = trace.costUsd + result.costUsd, compileError = "verify failed: ${verify.summary}; last error: ${verify.runs.lastOrNull()?.error}")
        }
        verify.runs.forEach { store.saveRun(it, null) }
        store.saveTrace(trace.id, t.status.wire(), t.toJson(), clock.now())
        store.audit("teach.end", actor, "${trace.id}: ${t.status.wire()} ${t.skillId ?: t.compileError ?: ""}", now = clock.now())
        return t
    }
}
