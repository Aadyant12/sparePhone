package dev.deskhand.teach

import dev.deskhand.core.J
import dev.deskhand.core.arr
import dev.deskhand.core.bool
import dev.deskhand.core.double
import dev.deskhand.core.int
import dev.deskhand.core.long
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.textOrNull
import dev.deskhand.skills.Risk
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class TeachRequest(
    val app: String,
    val goal: String,
    val kind: SkillKind = SkillKind.READ,
    val risk: Risk? = null,
    /** Values to use while teaching, keyed by the param name they should become, e.g. {"query": "milk"}. */
    val paramHints: Map<String, String> = emptyMap(),
    val skillId: String? = null,
    val name: String? = null,
    val refreshMinutes: Int? = null,
) {
    val effectiveRisk: Risk get() = risk ?: if (kind == SkillKind.ACT) Risk.HIGH else Risk.LOW

    fun toJson(): JsonObject = buildJsonObject {
        put("app", app); put("goal", goal); put("kind", kind.name.lowercase())
        risk?.let { put("risk", it.name.lowercase()) }
        put("paramHints", J.of(paramHints))
        skillId?.let { put("skillId", it) }
        name?.let { put("name", it) }
        refreshMinutes?.let { put("refreshMinutes", it) }
    }

    companion object {
        fun fromJson(o: JsonObject): TeachRequest {
            val app = o.str("app") ?: throw IllegalArgumentException("app (package name) is required")
            val goal = o.str("goal") ?: throw IllegalArgumentException("goal is required")
            val kind = when (o.str("kind")?.lowercase()) { null, "read" -> SkillKind.READ; "act" -> SkillKind.ACT; else -> throw IllegalArgumentException("kind must be read or act") }
            val risk = o.str("risk")?.let { r -> Risk.values().firstOrNull { it.name.equals(r, true) } ?: throw IllegalArgumentException("risk must be low, medium or high") }
            if (kind == SkillKind.ACT && risk == Risk.LOW) throw IllegalArgumentException("act skills must be medium or high risk")
            if (kind == SkillKind.READ && risk != null && risk != Risk.LOW) throw IllegalArgumentException("read skills are low risk")
            val hints = o.obj("paramHints")?.mapValues { it.value.textOrNull() ?: "" } ?: emptyMap()
            return TeachRequest(app, goal, kind, risk, hints, o.str("skillId"), o.str("name"), o.int("refreshMinutes"))
        }
    }
}

/** One agent action, with the full attributes of the node it touched and the screen it saw. */
data class TraceStep(
    val index: Int,
    val tool: String,
    val args: JsonObject,
    val ok: Boolean,
    val message: String,
    /** The node acted on (tap/type/read/scroll target), as it was before the action. */
    val node: UiNode? = null,
    /** The screen before the action. */
    val tree: UiTree? = null,
    val at: Long = 0,
) {
    fun toJson(withTree: Boolean = true): JsonObject = buildJsonObject {
        put("index", index); put("tool", tool); put("args", args); put("ok", ok)
        if (message.isNotEmpty()) put("message", message)
        node?.let { put("node", it.toJson()) }
        if (withTree) tree?.let { put("tree", it.toJson()) }
        put("at", at)
    }

    companion object {
        fun fromJson(o: JsonObject) = TraceStep(
            index = o.int("index") ?: 0, tool = o.str("tool") ?: "", args = o.obj("args") ?: JsonObject(emptyMap()),
            ok = o.bool("ok") ?: false, message = o.str("message") ?: "",
            node = o.obj("node")?.let { UiNode.fromJson(it) }, tree = o.obj("tree")?.let { UiTree.fromJson(it) }, at = o.long("at") ?: 0,
        )
    }
}

enum class TraceStatus {
    RUNNING, DONE, GAVE_UP, FAILED, COMPILED, COMPILE_FAILED;

    fun wire() = name.lowercase()
}

data class Trace(
    val id: String,
    val request: TeachRequest,
    val steps: List<TraceStep>,
    val status: TraceStatus,
    /** Values read with the read tool, by output name. */
    val outputs: Map<String, String> = emptyMap(),
    /** Act skills: the final irreversible button the agent stopped before. */
    val finalNode: UiNode? = null,
    val finalTree: UiTree? = null,
    val reason: String? = null,
    val costUsd: Double = 0.0,
    val llmCalls: Int = 0,
    val createdAt: Long = 0,
    val finishedAt: Long? = null,
    val skillId: String? = null,
    val compileError: String? = null,
) {
    fun toJson(withTrees: Boolean = true): JsonObject = buildJsonObject {
        put("id", id)
        put("request", request.toJson())
        put("status", status.wire())
        put("outputs", J.of(outputs))
        finalNode?.let { put("finalNode", it.toJson()) }
        if (withTrees) finalTree?.let { put("finalTree", it.toJson()) }
        reason?.let { put("reason", it) }
        put("costUsd", costUsd)
        put("llmCalls", llmCalls)
        put("createdAt", createdAt)
        finishedAt?.let { put("finishedAt", it) }
        skillId?.let { put("skillId", it) }
        compileError?.let { put("compileError", it) }
        put("steps", JsonArray(steps.map { it.toJson(withTrees) }))
    }

    companion object {
        fun fromJson(o: JsonObject) = Trace(
            id = o.str("id") ?: "",
            request = TeachRequest.fromJson(o.obj("request") ?: JsonObject(emptyMap())),
            steps = o.arr("steps")?.map { TraceStep.fromJson(it as JsonObject) } ?: emptyList(),
            status = TraceStatus.values().firstOrNull { it.name.equals(o.str("status"), true) } ?: TraceStatus.FAILED,
            outputs = o.obj("outputs")?.mapValues { it.value.textOrNull() ?: "" } ?: emptyMap(),
            finalNode = o.obj("finalNode")?.let { UiNode.fromJson(it) },
            finalTree = o.obj("finalTree")?.let { UiTree.fromJson(it) },
            reason = o.str("reason"),
            costUsd = o.double("costUsd") ?: 0.0,
            llmCalls = o.int("llmCalls") ?: 0,
            createdAt = o.long("createdAt") ?: 0,
            finishedAt = o.long("finishedAt"),
            skillId = o.str("skillId"),
            compileError = o.str("compileError"),
        )
    }
}
