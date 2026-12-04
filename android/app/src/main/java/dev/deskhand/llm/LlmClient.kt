package dev.deskhand.llm

import kotlinx.serialization.json.JsonObject

data class ToolDef(val name: String, val description: String, val inputSchema: JsonObject)

sealed class ContentBlock {
    data class Text(val text: String) : ContentBlock()
    class Image(val jpeg: ByteArray, val mediaType: String = "image/jpeg") : ContentBlock()
}

/**
 * What a tool call returned. `terminal` ends the loop (done/give_up). `prunable` marks bulky
 * observations (screen trees, screenshots) that may be replaced by a placeholder once newer
 * observations exist, which keeps a 40-step session from re-sending 40 screens every call.
 */
data class ToolOutcome(
    val content: List<ContentBlock>,
    val isError: Boolean = false,
    val terminal: Boolean = false,
    val prunable: Boolean = false,
) {
    companion object {
        fun text(t: String, isError: Boolean = false, prunable: Boolean = false) = ToolOutcome(listOf(ContentBlock.Text(t)), isError, false, prunable)
        fun error(t: String) = ToolOutcome(listOf(ContentBlock.Text(t)), isError = true)
        fun terminal(t: String) = ToolOutcome(listOf(ContentBlock.Text(t)), terminal = true)
    }
}

fun interface ToolExecutor {
    suspend fun execute(name: String, input: JsonObject): ToolOutcome
}

enum class LoopStatus {
    /** A terminal tool (done / give_up) was called. */
    TERMINATED,
    MAX_STEPS,
    COST_CAP,
    /** The model stopped without calling a tool, twice. */
    NO_TOOL,
    ERROR,
}

data class LoopResult(
    val status: LoopStatus,
    val steps: Int,
    val costUsd: Double,
    val inputTokens: Long,
    val outputTokens: Long,
    val terminalTool: String? = null,
    val terminalInput: JsonObject? = null,
    val lastText: String? = null,
    val error: String? = null,
)

data class StructuredResult(val input: JsonObject?, val costUsd: Double, val error: String? = null)

/** The only door to the Claude API. Used by the teacher, compiler and repairer. */
interface LlmClient {
    val isConfigured: Boolean

    suspend fun runToolLoop(
        system: String,
        userContent: List<ContentBlock>,
        tools: List<ToolDef>,
        executor: ToolExecutor,
        maxSteps: Int,
        costCapUsd: Double,
    ): LoopResult

    /** One call that must answer by calling `tool`; returns that tool's input. */
    suspend fun structured(system: String, prompt: String, tool: ToolDef, costCapUsd: Double): StructuredResult
}

/** USD per million tokens. Haiku 5.5 is priced by prompt length, per request. */
data class Price(
    val inputPerM: Double,
    val outputPerM: Double,
    val tierThresholdTokens: Long? = null,
    val inputPerMAbove: Double = inputPerM,
    val outputPerMAbove: Double = outputPerM,
)

object Pricing {
    /** From platform.claude.com/docs/en/about-claude/pricing (checked Dec 2026). */
    private val TABLE = linkedMapOf(
        "claude-haiku-5-5" to Price(0.10, 0.50, 100_000, 0.50, 2.50),
        "claude-sonnet-5-5" to Price(2.0, 10.0),
        "claude-opus-5-5" to Price(4.0, 20.0),
        "claude-fable-5-2" to Price(8.0, 40.0),
    )

    /** Unknown models are costed conservatively so caps still bite. */
    val FALLBACK = Price(8.0, 40.0)

    fun priceFor(model: String, override: Price? = null): Price =
        override ?: TABLE.entries.firstOrNull { model.startsWith(it.key) }?.value ?: FALLBACK

    /** inputTokens counts every input token of the request, including cache reads and writes. */
    fun cost(model: String, inputTokens: Long, outputTokens: Long, override: Price? = null): Double {
        val p = priceFor(model, override)
        val above = p.tierThresholdTokens != null && inputTokens > p.tierThresholdTokens
        val inRate = if (above) p.inputPerMAbove else p.inputPerM
        val outRate = if (above) p.outputPerMAbove else p.outputPerM
        return inputTokens * inRate / 1_000_000.0 + outputTokens * outRate / 1_000_000.0
    }
}
