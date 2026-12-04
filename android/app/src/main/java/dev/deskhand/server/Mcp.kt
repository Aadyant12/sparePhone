package dev.deskhand.server

import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.textOrNull
import dev.deskhand.service.Engine
import dev.deskhand.service.NotFoundException
import dev.deskhand.skills.ParamException
import dev.deskhand.skills.Trigger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * MCP server over Streamable HTTP at /mcp (JSON-RPC 2.0).
 * Tools: list_skills, run_skill(id, params), skill_health.
 *
 * POST returns application/json, except tools/call when the client accepts text/event-stream: then
 * the result is sent as one SSE event, with comment keep-alives while a run waits for approval
 * (up to 5 minutes) so client read timeouts don't fire. GET is not offered (405).
 */
class McpHandler(private val engine: Engine, private val version: String) {

    private val sessions = ConcurrentHashMap<String, Long>()

    private class RpcError(val code: Int, message: String) : Exception(message)

    suspend fun handle(req: Request): Response {
        val protoHeader = req.header("mcp-protocol-version")
        if (protoHeader != null && protoHeader !in SUPPORTED) return Response.error(400, "unsupported MCP-Protocol-Version $protoHeader")
        return when (req.method) {
            "GET" -> Response.empty(405, mapOf("Allow" to "POST, DELETE"))
            "DELETE" -> {
                req.header("mcp-session-id")?.let { sessions.remove(it) }
                Response.empty(200)
            }
            "POST" -> post(req)
            else -> Response.empty(405, mapOf("Allow" to "POST, DELETE"))
        }
    }

    private suspend fun post(req: Request): Response {
        val sid = req.header("mcp-session-id")
        if (sid != null && !sessions.containsKey(sid)) return Response.error(404, "unknown MCP session; initialize again")
        val parsed: JsonElement = try {
            J.parse(req.text())
        } catch (e: Exception) {
            return Response.json(rpcError(JsonNull, -32700, "parse error"), 400)
        }
        val messages: List<JsonObject> = when (parsed) {
            is JsonObject -> listOf(parsed)
            is JsonArray -> parsed.mapNotNull { it as? JsonObject }
            else -> return Response.json(rpcError(JsonNull, -32600, "invalid request"), 400)
        }
        val requests = messages.filter { it.str("method") != null && it.containsKey("id") && it["id"] !is JsonNull }
        if (requests.isEmpty()) return Response.empty(202) // notifications and client responses only

        var newSession: String? = null
        val isToolCall = requests.any { it.str("method") == "tools/call" }
        val wantsSse = req.header("accept")?.contains("text/event-stream") == true

        suspend fun answerAll(): JsonElement {
            val answers = requests.map { m ->
                val id = m["id"] ?: JsonNull
                try {
                    val method = m.str("method")!!
                    if (method == "initialize") newSession = Ids.token(32).also { sessions[it] = System.currentTimeMillis() }
                    rpcResult(id, dispatch(method, m.obj("params") ?: JsonObject(emptyMap())))
                } catch (e: RpcError) {
                    rpcError(id, e.code, e.message ?: "error")
                } catch (e: Exception) {
                    Log.w("MCP ${m.str("method")} failed", e)
                    rpcError(id, -32603, e.message ?: "internal error")
                }
            }
            return if (parsed is JsonArray) JsonArray(answers) else answers.first()
        }

        if (isToolCall && wantsSse) {
            return Response.Stream(200, "text/event-stream") { w ->
                coroutineScope {
                    val result = async { answerAll() }
                    val keepAlive = launch {
                        while (true) { delay(15_000); w.write(": keep-alive\n\n") }
                    }
                    val payload = result.await()
                    keepAlive.cancel()
                    w.write("event: message\ndata: ${J.str(payload)}\n\n")
                }
            }
        }
        val payload = answerAll()
        val headers = newSession?.let { mapOf("Mcp-Session-Id" to it) } ?: emptyMap()
        return Response.json(payload, 200, headers)
    }

    private fun rpcResult(id: JsonElement, result: JsonElement) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("result", result)
    }

    private fun rpcError(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }

    private suspend fun dispatch(method: String, params: JsonObject): JsonElement = when (method) {
        "initialize" -> {
            val requested = params.str("protocolVersion")
            buildJsonObject {
                put("protocolVersion", if (requested in SUPPORTED) requested else SUPPORTED.first())
                putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
                putJsonObject("serverInfo") { put("name", "deskhand"); put("version", version) }
                put(
                    "instructions",
                    "Deskhand runs saved app skills on a dedicated Android phone. Call list_skills to see what exists, then run_skill. " +
                        "Medium-risk skills wait for the owner's approval; high-risk skills stop for approval before their final tap. " +
                        "Runs take seconds to minutes and share one screen, so they are queued.",
                )
            }
        }
        "ping" -> JsonObject(emptyMap())
        "tools/list" -> buildJsonObject { put("tools", JsonArray(TOOLS)) }
        "tools/call" -> callTool(params.str("name") ?: throw RpcError(-32602, "missing tool name"), params.obj("arguments") ?: JsonObject(emptyMap()))
        else -> throw RpcError(-32601, "method not found: $method")
    }

    private fun toolResult(payload: JsonObject, isError: Boolean = false): JsonObject = buildJsonObject {
        put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", J.prettyStr(payload)) })))
        put("structuredContent", payload)
        put("isError", isError)
    }

    private suspend fun callTool(name: String, args: JsonObject): JsonObject {
        engine.store.audit("mcp.call", "mcp", "$name ${J.str(args).take(200)}", now = engine.clock.now())
        return when (name) {
            "list_skills" -> {
                val skills = engine.store.listSkills().map { e ->
                    val s = e.skill
                    buildJsonObject {
                        put("id", s.id); put("name", s.name); put("kind", s.kind.name.lowercase()); put("risk", s.risk.name.lowercase())
                        put("app", s.app.pkg); put("health", e.health.wire())
                        s.description?.let { put("description", it) }
                        put("params", JsonArray(s.params.map { p ->
                            buildJsonObject {
                                put("name", p.name); put("type", p.type); put("required", p.required)
                                p.default?.let { put("default", it) }
                                p.description?.let { put("description", it) }
                            }
                        }))
                        put("outputs", JsonArray(s.outputs.keys.map { JsonPrimitive(it) }))
                    }
                }
                toolResult(buildJsonObject { put("skills", JsonArray(skills)) })
            }
            "run_skill" -> {
                val id = args.str("id") ?: return toolResult(J.obj("error" to "id is required"), true)
                val params = args.obj("params")?.mapValues { it.value.textOrNull() ?: J.str(it.value) } ?: emptyMap()
                try {
                    val rec = engine.run(id, params, Trigger.MCP)
                    val payload = buildJsonObject {
                        put("runId", rec.id); put("status", rec.status.wire())
                        put("outputs", JsonObject(rec.outputs.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }))
                        rec.error?.let { put("error", it) }
                        put("durationMs", rec.durationMs)
                    }
                    toolResult(payload, !rec.passed)
                } catch (e: NotFoundException) {
                    toolResult(J.obj("error" to e.message), true)
                } catch (e: ParamException) {
                    toolResult(J.obj("error" to e.message), true)
                }
            }
            "skill_health" -> {
                val only = args.str("id")
                val entries = engine.store.listSkills().filter { only == null || it.skill.id == only }
                if (only != null && entries.isEmpty()) return toolResult(J.obj("error" to "no skill '$only'"), true)
                val items = entries.map { e ->
                    buildJsonObject {
                        put("id", e.skill.id); put("version", e.skill.version); put("health", e.health.wire())
                        e.lastRun?.let { put("lastRunAt", it.startedAt); put("lastRunStatus", it.status.wire()) }
                        e.lastPass?.let { put("lastPassAt", it.startedAt) }
                        val repairs = engine.store.listRepairs(e.skill.id, 3)
                        put("recentRepairs", JsonArray(repairs.map { r -> J.obj("at" to r.at, "outcome" to r.outcome, "strategy" to r.strategy, "message" to r.message) }))
                    }
                }
                toolResult(buildJsonObject { put("skills", JsonArray(items)) })
            }
            else -> throw RpcError(-32602, "unknown tool: $name")
        }
    }

    companion object {
        val SUPPORTED = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

        private fun tool(name: String, description: String, schema: String, readOnly: Boolean): JsonObject = buildJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", J.parseObject(schema))
            putJsonObject("annotations") {
                put("readOnlyHint", readOnly)
                put("destructiveHint", !readOnly)
                put("openWorldHint", !readOnly)
            }
        }

        val TOOLS = listOf(
            tool("list_skills", "List the skills saved on the Deskhand phone: id, what they do, params, outputs, risk and health.", """{"type":"object","properties":{}}""", true),
            tool(
                "run_skill",
                "Run a saved skill on the phone and return its outputs. Params are strings keyed by param name. " +
                    "Medium-risk skills need the owner's approval first; high-risk skills pause for approval before their final tap.",
                """{"type":"object","properties":{"id":{"type":"string","description":"Skill id from list_skills"},"params":{"type":"object","additionalProperties":{"type":"string"}}},"required":["id"]}""",
                false,
            ),
            tool("skill_health", "Health of skills (ok, broken, login_required), last runs and recent nightly repairs.", """{"type":"object","properties":{"id":{"type":"string"}}}""", true),
        )
    }
}
