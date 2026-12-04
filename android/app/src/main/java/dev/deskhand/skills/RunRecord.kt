package dev.deskhand.skills

import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.bool
import dev.deskhand.core.int
import dev.deskhand.core.long
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.textOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class RunStatus {
    RUNNING, PASS, STEP_FAILED, VALIDATION_FAILED, LOGIN_REQUIRED, DENIED, ERROR;

    val isFailure: Boolean get() = this == STEP_FAILED || this == VALIDATION_FAILED || this == LOGIN_REQUIRED || this == ERROR
    fun wire(): String = name.lowercase()

    companion object {
        fun parse(s: String?): RunStatus = values().firstOrNull { it.name.equals(s, true) } ?: ERROR
    }
}

/** Who asked for a run. Approval rules depend on it (agents need approval for medium risk). */
enum class Trigger {
    API, DOCK, MCP, SCHEDULE, NIGHTLY, VERIFY, REPAIR, DEBUG;

    val isAgent: Boolean get() = this == MCP
    fun wire(): String = name.lowercase()

    companion object {
        fun parse(s: String?): Trigger = values().firstOrNull { it.name.equals(s, true) } ?: API
    }
}

data class StepRecord(
    val index: Int,
    val op: String,
    /** ok | skipped | failed | verified (dry run checked the commit target without tapping) */
    val status: String,
    val durationMs: Long,
    val message: String = "",
    val matched: UiNode? = null,
    val tree: UiTree? = null,
) {
    fun toJson(withTree: Boolean): JsonObject = buildJsonObject {
        put("index", index)
        put("op", op)
        put("status", status)
        put("durationMs", durationMs)
        if (message.isNotEmpty()) put("message", message)
        matched?.let { put("matched", it.toJson()) }
        if (withTree && tree != null) put("tree", tree.toJson())
    }

    companion object {
        fun fromJson(o: JsonObject) = StepRecord(
            index = o.int("index") ?: 0,
            op = o.str("op") ?: "",
            status = o.str("status") ?: "",
            durationMs = o.long("durationMs") ?: 0,
            message = o.str("message") ?: "",
            matched = o.obj("matched")?.let { UiNode.fromJson(it) },
            tree = o.obj("tree")?.let { UiTree.fromJson(it) },
        )
    }
}

data class RunRecord(
    val id: String,
    val skillId: String,
    val skillVersion: Int,
    val trigger: Trigger,
    val status: RunStatus,
    val startedAt: Long,
    val durationMs: Long,
    val params: Map<String, String>,
    val outputs: Map<String, String?>,
    val validationErrors: Map<String, String> = emptyMap(),
    val failedStep: Int? = null,
    val error: String? = null,
    val steps: List<StepRecord> = emptyList(),
    val dryRun: Boolean = false,
    val hasScreenshot: Boolean = false,
) {
    val passed: Boolean get() = status == RunStatus.PASS

    /** withTrees: all = every step's tree, failed = only the failing step's tree, none. */
    fun toJson(withTrees: String = "failed"): JsonObject = buildJsonObject {
        put("id", id)
        put("skillId", skillId)
        put("skillVersion", skillVersion)
        put("trigger", trigger.wire())
        put("status", status.wire())
        put("startedAt", startedAt)
        put("durationMs", durationMs)
        put("dryRun", dryRun)
        put("params", J.of(params))
        put("outputs", JsonObject(outputs.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }))
        if (validationErrors.isNotEmpty()) put("validationErrors", J.of(validationErrors))
        failedStep?.let { put("failedStep", it) }
        error?.let { put("error", it) }
        put("hasScreenshot", hasScreenshot)
        put("steps", JsonArray(steps.map { s ->
            val include = withTrees == "all" || (withTrees == "failed" && s.index == failedStep)
            s.toJson(include)
        }))
    }

    companion object {
        fun fromJson(o: JsonObject) = RunRecord(
            id = o.str("id") ?: "",
            skillId = o.str("skillId") ?: "",
            skillVersion = o.int("skillVersion") ?: 0,
            trigger = Trigger.parse(o.str("trigger")),
            status = RunStatus.parse(o.str("status")),
            startedAt = o.long("startedAt") ?: 0,
            durationMs = o.long("durationMs") ?: 0,
            params = o.obj("params")?.mapValues { it.value.textOrNull() ?: "" } ?: emptyMap(),
            outputs = o.obj("outputs")?.mapValues { it.value.textOrNull() } ?: emptyMap(),
            validationErrors = o.obj("validationErrors")?.mapValues { it.value.textOrNull() ?: "" } ?: emptyMap(),
            failedStep = o.int("failedStep"),
            error = o.str("error"),
            steps = o.arr("steps")?.map { StepRecord.fromJson(it as JsonObject) } ?: emptyList(),
            dryRun = o.bool("dryRun") ?: false,
            hasScreenshot = o.bool("hasScreenshot") ?: false,
        )
    }
}
