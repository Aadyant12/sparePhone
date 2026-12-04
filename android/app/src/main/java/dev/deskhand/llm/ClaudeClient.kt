package dev.deskhand.llm

import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.arr
import dev.deskhand.core.long
import dev.deskhand.core.obj
import dev.deskhand.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.util.Base64

class LlmException(msg: String) : Exception(msg)

/**
 * Claude Messages API client with a tool-use loop.
 *
 * - API key and model are read through providers so settings changes apply immediately.
 * - Cost is computed from the `usage` of every response and checked against the cap before each call.
 * - Only the latest [keepObservations] prunable tool results are sent in full.
 */
class ClaudeClient(
    private val apiKey: () -> String?,
    private val model: () -> String,
    private val priceOverride: () -> Price? = { null },
    private val transport: HttpTransport = UrlConnectionTransport,
    private val baseUrl: String = "https://api.anthropic.com",
    private val maxTokens: Int = 2048,
    private val keepObservations: Int = 2,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : LlmClient {

    override val isConfigured: Boolean get() = !apiKey().isNullOrBlank()

    private data class Usage(val input: Long, val output: Long)

    private data class ApiReply(val content: JsonArray, val stopReason: String?, val usage: Usage)

    private class Meter(val model: String, val override: Price?) {
        var cost = 0.0
        var input = 0L
        var output = 0L
        var lastInput = 0L
        fun add(u: Usage) {
            cost += Pricing.cost(model, u.input, u.output, override)
            input += u.input
            output += u.output
            lastInput = u.input
        }
        /** Rough cost of the next call: same input as last time plus one full response. */
        fun nextEstimate(maxTokens: Int): Double = Pricing.cost(model, lastInput, maxTokens.toLong(), override)
    }

    private fun toolsJson(tools: List<ToolDef>): JsonArray = buildJsonArray {
        tools.forEach { t ->
            add(buildJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("input_schema", t.inputSchema)
            })
        }
    }

    private fun blockJson(b: ContentBlock): JsonObject = when (b) {
        is ContentBlock.Text -> buildJsonObject { put("type", "text"); put("text", b.text.ifEmpty { "(empty)" }) }
        is ContentBlock.Image -> buildJsonObject {
            put("type", "image")
            putJsonObject("source") {
                put("type", "base64")
                put("media_type", b.mediaType)
                put("data", Base64.getEncoder().encodeToString(b.jpeg))
            }
        }
    }

    private suspend fun call(body: JsonObject): ApiReply {
        val key = apiKey()
        if (key.isNullOrBlank()) throw LlmException("Claude API key is not set (Settings → Claude API key)")
        val headers = mapOf(
            "x-api-key" to key,
            "anthropic-version" to "2023-06-01",
            "content-type" to "application/json",
        )
        val payload = J.str(body)
        var attempt = 0
        while (true) {
            attempt++
            val resp: HttpResponse? = try {
                withContext(Dispatchers.IO) { transport.post("$baseUrl/v1/messages", headers, payload, 120_000) }
            } catch (e: IOException) {
                if (attempt >= 4) throw LlmException("Claude API unreachable: ${e.message}")
                Log.w("Claude API IO error (attempt $attempt): ${e.message}")
                null
            }
            if (resp != null) {
                if (resp.status == 200) return parseReply(resp.body)
                val retryable = resp.status == 429 || resp.status == 529 || resp.status >= 500
                if (!retryable || attempt >= 4) {
                    val msg = runCatching { J.parseObject(resp.body).obj("error")?.str("message") }.getOrNull() ?: resp.body.take(300)
                    throw LlmException("Claude API error ${resp.status}: $msg")
                }
                Log.w("Claude API ${resp.status}, retrying (attempt $attempt)")
                val retryAfter = resp.headers["retry-after"]?.toLongOrNull()
                sleep(((retryAfter ?: (1L shl attempt)) * 1000).coerceAtMost(30_000))
            } else {
                sleep((1000L shl attempt).coerceAtMost(30_000))
            }
        }
    }

    private fun parseReply(text: String): ApiReply {
        val o = J.parseObject(text)
        val usage = o.obj("usage")
        val input = (usage?.long("input_tokens") ?: 0) +
            (usage?.long("cache_creation_input_tokens") ?: 0) +
            (usage?.long("cache_read_input_tokens") ?: 0)
        return ApiReply(o.arr("content") ?: JsonArray(emptyList()), o.str("stop_reason"), Usage(input, usage?.long("output_tokens") ?: 0))
    }

    override suspend fun runToolLoop(
        system: String,
        userContent: List<ContentBlock>,
        tools: List<ToolDef>,
        executor: ToolExecutor,
        maxSteps: Int,
        costCapUsd: Double,
    ): LoopResult {
        val m = model()
        val meter = Meter(m, priceOverride())
        val messages = mutableListOf<JsonObject>()
        messages += buildJsonObject {
            put("role", "user")
            put("content", JsonArray(userContent.map { blockJson(it) }))
        }
        // tool_use_id of every prunable result, in order; earlier ones get collapsed.
        val prunable = mutableListOf<String>()
        var steps = 0
        var nudged = false
        var thinkingStripped = false
        var lastText: String? = null

        fun result(status: LoopStatus, tool: String? = null, input: JsonObject? = null, error: String? = null) =
            LoopResult(status, steps, meter.cost, meter.input, meter.output, tool, input, lastText, error)

        while (true) {
            if (steps >= maxSteps) return result(LoopStatus.MAX_STEPS)
            if (meter.cost + meter.nextEstimate(maxTokens) > costCapUsd && steps > 0) {
                return result(LoopStatus.COST_CAP, error = "cost cap $costCapUsd USD reached (spent ${"%.4f".format(meter.cost)})")
            }
            pruneObservations(messages, prunable)
            val body = buildJsonObject {
                put("model", m)
                put("max_tokens", maxTokens)
                put("system", system)
                put("tools", toolsJson(tools))
                put("messages", JsonArray(messages))
            }
            val reply = try {
                call(body)
            } catch (e: LlmException) {
                // Safety net: if the API still rejects a thinking block whose history changed, drop every
                // thinking block once and retry. They are the model's scratch work; the tool calls stay.
                if (!thinkingStripped && e.message?.contains("signature") == true) {
                    Log.w("Claude rejected a thinking block signature; dropping thinking blocks and retrying")
                    stripThinking(messages, fromIndex = 0)
                    thinkingStripped = true
                    continue
                }
                return result(LoopStatus.ERROR, error = e.message)
            }
            meter.add(reply.usage)
            steps++
            messages += buildJsonObject {
                put("role", "assistant")
                put("content", reply.content)
            }
            reply.content.filterIsInstance<JsonObject>().lastOrNull { it.str("type") == "text" }?.str("text")?.let { lastText = it }

            val toolUses = reply.content.filterIsInstance<JsonObject>().filter { it.str("type") == "tool_use" }
            if (toolUses.isEmpty()) {
                if (nudged) return result(LoopStatus.NO_TOOL)
                nudged = true
                messages += buildJsonObject {
                    put("role", "user")
                    put("content", "Continue by calling one of the tools. Call done when the goal is complete or give_up if it cannot be done.")
                }
                continue
            }

            val results = mutableListOf<JsonObject>()
            var terminal: Pair<String, JsonObject>? = null
            for (tu in toolUses) {
                val id = tu.str("id") ?: continue
                val name = tu.str("name") ?: ""
                val input = tu.obj("input") ?: JsonObject(emptyMap())
                val outcome = if (terminal != null) {
                    ToolOutcome.error("Skipped: the session already ended.")
                } else {
                    try {
                        executor.execute(name, input)
                    } catch (e: Exception) {
                        Log.w("tool $name threw", e)
                        ToolOutcome.error("Tool error: ${e.message}")
                    }
                }
                if (outcome.prunable) prunable += id
                results += buildJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", id)
                    put("content", JsonArray(outcome.content.map { blockJson(it) }))
                    if (outcome.isError) put("is_error", true)
                }
                if (outcome.terminal && terminal == null) terminal = name to input
            }
            messages += buildJsonObject {
                put("role", "user")
                put("content", JsonArray(results))
            }
            terminal?.let { return result(LoopStatus.TERMINATED, it.first, it.second) }
        }
    }

    /** Replaces all but the newest [keepObservations] prunable tool results with a short placeholder. */
    private fun pruneObservations(messages: MutableList<JsonObject>, prunable: List<String>) {
        if (prunable.size <= keepObservations) return
        val collapse = prunable.dropLast(keepObservations).toSet()
        var firstChanged = -1
        for (i in messages.indices) {
            val msg = messages[i]
            if (msg.str("role") != "user") continue
            val content = msg["content"] as? JsonArray ?: continue
            var changed = false
            val newContent = content.map { el ->
                val b = el as? JsonObject
                if (b != null && b.str("type") == "tool_result" && b.str("tool_use_id") in collapse) {
                    val already = (b["content"] as? JsonArray)?.size == 1 &&
                        ((b["content"] as JsonArray)[0] as? JsonObject)?.str("text") == PLACEHOLDER
                    if (already) el else {
                        changed = true
                        JsonObject(b + ("content" to JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", PLACEHOLDER) }))))
                    }
                } else el
            }
            if (changed) {
                messages[i] = JsonObject(msg + ("content" to JsonArray(newContent)))
                if (firstChanged < 0) firstChanged = i
            }
        }
        // A thinking block is signed against everything before it. Once an earlier screen is collapsed, the
        // thinking blocks that follow no longer match their history and the API rejects them (400 "Invalid
        // signature"), so drop them from every assistant turn after the first change.
        if (firstChanged >= 0) stripThinking(messages, firstChanged + 1)
    }

    /** Removes thinking and redacted_thinking blocks from assistant messages at or after [fromIndex]. */
    private fun stripThinking(messages: MutableList<JsonObject>, fromIndex: Int) {
        for (i in fromIndex until messages.size) {
            val msg = messages[i]
            if (msg.str("role") != "assistant") continue
            val content = msg["content"] as? JsonArray ?: continue
            val kept = content.filter { (it as? JsonObject)?.str("type") !in THINKING_TYPES }
            if (kept.size == content.size) continue
            val safe = kept.ifEmpty { listOf(buildJsonObject { put("type", "text"); put("text", "(thinking omitted)") }) }
            messages[i] = JsonObject(msg + ("content" to JsonArray(safe)))
        }
    }

    override suspend fun structured(system: String, prompt: String, tool: ToolDef, costCapUsd: Double): StructuredResult {
        val m = model()
        val body = buildJsonObject {
            put("model", m)
            put("max_tokens", maxTokens)
            put("system", system)
            put("tools", toolsJson(listOf(tool)))
            putJsonObject("tool_choice") { put("type", "tool"); put("name", tool.name) }
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", prompt) })
            })
        }
        val reply = try {
            call(body)
        } catch (e: LlmException) {
            return StructuredResult(null, 0.0, e.message)
        }
        val cost = Pricing.cost(m, reply.usage.input, reply.usage.output, priceOverride())
        val input = reply.content.filterIsInstance<JsonObject>()
            .firstOrNull { it.str("type") == "tool_use" && it.str("name") == tool.name }?.obj("input")
        return if (input == null) StructuredResult(null, cost, "model did not call ${tool.name}") else StructuredResult(input, cost)
    }

    companion object {
        const val PLACEHOLDER = "[older screen omitted to save tokens]"
        private val THINKING_TYPES = setOf("thinking", "redacted_thinking")
    }
}
