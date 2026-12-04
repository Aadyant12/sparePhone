package dev.deskhand.teach

import dev.deskhand.core.Clock
import dev.deskhand.core.Log
import dev.deskhand.llm.ContentBlock
import dev.deskhand.llm.LlmClient
import dev.deskhand.llm.LoopStatus
import dev.deskhand.skills.BridgeAction
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.SkillKind
import kotlinx.coroutines.delay

/** An LLM agent explores an app to reach a goal and records exactly what it did. */
interface Teacher {
    suspend fun teach(request: TeachRequest, traceId: String): Trace
}

class LlmTeacher(
    private val bridge: ScreenBridge,
    private val llm: LlmClient,
    private val costCapUsd: () -> Double,
    private val clock: Clock = Clock.System,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val maxSteps: Int = 40,
) : Teacher {

    override suspend fun teach(request: TeachRequest, traceId: String): Trace {
        val started = clock.now()
        fun fail(reason: String, tools: AgentTools? = null) = Trace(
            traceId, request, tools?.steps?.toList() ?: emptyList(), TraceStatus.FAILED, reason = reason,
            createdAt = started, finishedAt = clock.now(),
        )
        if (!bridge.isAvailable) return fail("Accessibility service is not enabled")
        if (!llm.isConfigured) return fail("Claude API key is not set")

        val tools = AgentTools(bridge, request.kind, clock, sleep)
        // Always start from a fresh app, exactly as the compiled skill will.
        bridge.act(BridgeAction.Home)
        sleep(500)
        val launch = bridge.launch(request.app, fresh = true)
        tools.recordLaunch(request.app, launch.ok, launch.message)
        if (!launch.ok) return fail("Could not launch ${request.app}: ${launch.message}", tools)
        sleep(1500)
        val first = tools.refresh()

        val user = buildString {
            append("App: ").append(request.app).append('\n')
            append("Goal: ").append(request.goal).append('\n')
            append("Skill kind: ").append(request.kind.name.lowercase()).append('\n')
            if (request.paramHints.isNotEmpty()) {
                append("Use these values now (later runs will pass other values): ")
                append(request.paramHints.entries.joinToString { "${it.key}=\"${it.value}\"" }).append('\n')
            }
            append("\nCurrent screen:\n").append(first.toPromptText())
        }
        val result = llm.runToolLoop(
            system = systemPrompt(request.kind),
            userContent = listOf(ContentBlock.Text(user)),
            tools = AgentTools.toolDefs(request.kind),
            executor = tools,
            maxSteps = maxSteps,
            costCapUsd = costCapUsd(),
        )
        Log.i("teach $traceId: ${result.status} after ${result.steps} calls, $${"%.4f".format(result.costUsd)}")

        val status: TraceStatus
        var reason: String? = null
        when {
            result.status == LoopStatus.TERMINATED && result.terminalTool == "done" -> status = TraceStatus.DONE
            result.status == LoopStatus.TERMINATED -> { status = TraceStatus.GAVE_UP; reason = tools.gaveUpReason }
            else -> { status = TraceStatus.FAILED; reason = result.error ?: result.status.name.lowercase().replace('_', ' ') }
        }
        return Trace(
            id = traceId,
            request = request,
            steps = tools.steps.toList(),
            status = status,
            outputs = tools.reads.toMap(),
            finalNode = tools.finalNode,
            finalTree = tools.finalTree,
            reason = reason ?: tools.doneSummary,
            costUsd = result.costUsd,
            llmCalls = result.steps,
            createdAt = started,
            finishedAt = clock.now(),
        )
    }

    companion object {
        fun systemPrompt(kind: SkillKind): String = buildString {
            append(
                """
                You operate an Android phone through its accessibility tree to complete one task in one app.
                Your actions are recorded and later replayed without you, so the path you take becomes the skill.

                Screen format, one node per line:
                  ref Class "text" desc="content description" #resource_id [flags] @centerX,centerY
                Indentation shows nesting. Refs (n1, n2, ...) are only valid for the latest screen; every action returns a new screen.

                How to work:
                - Take the most direct path. If you go the wrong way, use back; detours are removed later but cost time.
                - Prefer nodes with a #resource_id or a stable label; avoid tapping on changing values like times or counts.
                - If a list needs scrolling, scroll the list, then act on the item that appears.
                - Use observe with screenshot=true only when the tree looks incomplete (games, web views, canvases).
                - Never type passwords, card numbers or one-time codes; never sign in, accept terms, grant permissions or change account settings. If the app needs any of that, call give_up.
                """.trimIndent(),
            )
            append("\n")
            if (kind == SkillKind.READ) {
                append(
                    """
                    This is a READ skill: do not change anything in the app. Navigate to the information, then call read(ref, name)
                    on each node that shows a value the goal asks for (short snake_case names, e.g. battery_percent), then call done.
                    """.trimIndent(),
                )
            } else {
                append(
                    """
                    This is an ACT skill: do every step needed EXCEPT the final action that commits the change (send, pay, buy, book, delete,
                    submit, confirm, and also OK / Save / Done / Set / Create when that button closes a form and saves or creates something,
                    e.g. the OK of a time picker that creates an alarm). Stop when that final button is on screen and call done with
                    final_ref set to its ref. Never tap it: the user approves that tap later. To dismiss an unrelated popup, use back.
                    """.trimIndent(),
                )
            }
        }
    }
}
