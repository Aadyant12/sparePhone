package dev.deskhand.teach

import dev.deskhand.core.Clock
import dev.deskhand.core.Log
import dev.deskhand.llm.ContentBlock
import dev.deskhand.llm.LlmClient
import dev.deskhand.llm.LoopStatus
import dev.deskhand.skills.OutputSpec
import dev.deskhand.skills.RunOptions
import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.Selector
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.SkillRunner
import dev.deskhand.skills.Step
import dev.deskhand.skills.Trigger
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree
import dev.deskhand.skills.Validators
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.hypot

data class RepairResult(
    /** repaired | broken | login_required | skipped */
    val outcome: String,
    val skill: Skill?,
    val strategy: String,
    val message: String,
    val costUsd: Double = 0.0,
    val failedStep: Int? = null,
    val before: JsonObject? = null,
    val after: JsonObject? = null,
)

/** Fixes a skill broken by an app update. The repaired skill must pass the 3/3 verify. */
interface Repairer {
    /** costCapUsd overrides the configured per-repair cap (the nightly run passes what is left of its budget). */
    suspend fun repair(skill: Skill, failedRun: RunRecord, costCapUsd: Double? = null): RepairResult
}

class DefaultRepairer(
    private val bridge: ScreenBridge,
    private val runner: SkillRunner,
    private val compiler: DefaultCompiler,
    private val llm: LlmClient?,
    /** The last passing run of a skill, with its step trees (the "screen it saw last time"). */
    private val lastPass: (String) -> RunRecord?,
    private val costCapUsd: () -> Double,
    private val clock: Clock = Clock.System,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : Repairer {

    override suspend fun repair(skill: Skill, failedRun: RunRecord, costCapUsd: Double?): RepairResult {
        val cap = costCapUsd ?: this.costCapUsd()
        if (failedRun.status == RunStatus.LOGIN_REQUIRED) {
            return RepairResult("login_required", null, "none", "The app is showing a login screen; sign in on the phone.", failedStep = failedRun.failedStep)
        }
        if (failedRun.status != RunStatus.STEP_FAILED && failedRun.status != RunStatus.VALIDATION_FAILED) {
            return RepairResult("skipped", null, "none", "Not repairable: ${failedRun.status.wire()} ${failedRun.error ?: ""}".trim())
        }
        val i = failingIndex(skill, failedRun)
            ?: return RepairResult("broken", null, "none", "Could not locate the failing step")
        val reference = lastPass(skill.id)?.takeIf { ref -> ref.steps.any { it.index == i && it.op == skill.steps[i].op } }

        // 1. Cheap: find the node the last good run used, in today's screen, and rebuild its selector.
        try {
            rematch(skill, i, failedRun, reference)?.let { candidate ->
                val v = compiler.verify(candidate, 3)
                if (v.passed) {
                    val (b, a) = diffSteps(skill.steps, candidate.steps)
                    return RepairResult("repaired", candidate, "selector-rematch", "New selector verified 3/3", 0.0, i, b, a)
                }
                Log.i("repair ${skill.id}: rematch candidate failed verify (${v.summary})")
            }
        } catch (e: Exception) {
            Log.w("repair ${skill.id}: rematch error", e)
        }

        // 2. LLM: re-explore from the failing step, compile the new path, verify.
        if (llm == null || !llm.isConfigured) {
            return RepairResult("broken", null, "selector-rematch", "Selector re-match failed and no Claude API key is set", failedStep = i)
        }
        return try {
            if (cap <= 0.0) RepairResult("broken", null, "llm-reexplore", "No repair budget left tonight", failedStep = i)
            else reexplore(skill, i, failedRun, reference, cap)
        } catch (e: Exception) {
            Log.w("repair ${skill.id}: re-explore error", e)
            RepairResult("broken", null, "llm-reexplore", "Repair error: ${e.message}", failedStep = i)
        }
    }

    private fun failingIndex(skill: Skill, run: RunRecord): Int? {
        if (run.status == RunStatus.STEP_FAILED) return run.failedStep?.takeIf { it in skill.steps.indices }
        val bad = run.validationErrors.keys
        return skill.steps.indexOfFirst { it is Step.Read && it.into in bad }.takeIf { it >= 0 }
    }

    /** Replays the steps before [i] so the screen is where the failure happened. */
    private suspend fun replayPrefix(skill: Skill, i: Int, params: Map<String, String>): Boolean {
        val r = runner.run(skill, params, RunOptions(trigger = Trigger.REPAIR, stopBeforeStep = i, captureScreenshotOnFailure = false))
        return r.record.passed
    }

    private fun score(n: UiNode, ref: UiNode, valueStep: Boolean): Int {
        var s = 0
        if (ref.id != null && n.id == ref.id) s += 3
        if (!valueStep && !ref.text.isNullOrBlank() && n.text?.trim() == ref.text.trim()) s += 3
        if (!ref.desc.isNullOrBlank() && n.desc?.trim() == ref.desc.trim()) s += 3
        if (ref.cls != null && n.cls == ref.cls) s += 1
        val d = hypot((n.bounds.cx - ref.bounds.cx).toDouble(), (n.bounds.cy - ref.bounds.cy).toDouble())
        s += when {
            d < 48 -> 2
            d < 150 -> 1
            else -> 0
        }
        if (n.clickable == ref.clickable) s += 1
        return s
    }

    private fun extract(value: String?, step: Step.Read): String? {
        if (value == null || step.extract == null) return value?.trim()
        val m = Regex(step.extract).find(value) ?: return null
        return (if (m.groupValues.size > 1) m.groupValues[1] else m.value).trim()
    }

    internal suspend fun rematch(skill: Skill, i: Int, failedRun: RunRecord, reference: RunRecord?): Skill? {
        val step = skill.steps[i]
        val oldSel = step.target ?: return null
        val refNode = reference?.steps?.firstOrNull { it.index == i }?.matched ?: return null
        if (!replayPrefix(skill, i, failedRun.params)) return null
        sleep(500)
        val tree = bridge.dumpTree()
        // For a read (or the waitFor guarding it) the value changes, so text must not drive the match,
        // and the new node has to produce a value that passes the output validator.
        val read = (skill.steps.drop(i).firstOrNull { it.target == oldSel && it is Step.Read } as? Step.Read)
        val spec: OutputSpec? = read?.let { skill.outputs[it.into] }
        val candidates = tree.nodes.filter { n ->
            read == null || spec == null || Validators.check(extract(n.value, read), spec) == null
        }
        val scored = candidates.map { it to score(it, refNode, read != null) }.sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return null
        if (best.second < 4) return null
        if (scored.size > 1 && scored[1].second == best.second) return null // ambiguous
        val avoid = if (read != null) setOfNotNull(best.first.text?.trim(), best.first.desc?.trim()) else emptySet()
        val newSel = SelectorBuilder.choose(tree, best.first, avoid)
        if (newSel == oldSel) return null
        val steps = skill.steps.map { st -> replaceSelector(st, oldSel, newSel) }
        val candidate = skill.copy(steps = steps)
        return candidate.takeIf { SkillCodec.validate(it).isEmpty() }
    }

    private fun replaceSelector(st: Step, old: Selector, new: Selector): Step = when (st) {
        is Step.WaitFor -> if (st.sel == old) st.copy(sel = new) else st
        is Step.Tap -> if (st.sel == old) st.copy(sel = new) else st
        is Step.Type -> if (st.sel == old) st.copy(sel = new) else st
        is Step.Read -> if (st.sel == old) st.copy(sel = new) else st
        is Step.Assert -> if (st.sel == old) st.copy(sel = new) else st
        is Step.ScrollTo -> if (st.sel == old) st.copy(sel = new) else st
        else -> st
    }

    private suspend fun reexplore(skill: Skill, i: Int, failedRun: RunRecord, reference: RunRecord?, cap: Double): RepairResult {
        // Back up to the waitFor guarding the failing step, if there is one, so the agent starts before it.
        if (!replayPrefix(skill, i, failedRun.params)) {
            return RepairResult("broken", null, "llm-reexplore", "Could not replay the steps before step $i", failedStep = i)
        }
        sleep(800)
        val tools = AgentTools(bridge, skill.kind, clock, sleep)
        val now = tools.refresh()
        val shot = bridge.screenshot()
        val refTree: UiTree? = reference?.steps?.firstOrNull { it.index == i }?.tree
        val remaining = skill.steps.drop(i).mapIndexed { k, s -> "${i + k}. ${SkillCodec.stepToJson(s)}" }.joinToString("\n")
        val outputsNeeded = skill.steps.drop(i).filterIsInstance<Step.Read>().map { it.into }

        val user = mutableListOf<ContentBlock>()
        user += ContentBlock.Text(
            buildString {
                append("A saved skill broke, probably after an app update. Repair it by doing its remaining part again from the current screen.\n\n")
                append("Skill: ").append(skill.name).append(" (").append(skill.app.pkg).append(")\n")
                skill.description?.let { append("Purpose: ").append(it).append('\n') }
                append("It failed at step ").append(i).append(": ").append(failedRun.error ?: "validation failed").append('\n')
                append("\nThe remaining steps were:\n").append(remaining).append('\n')
                if (failedRun.params.isNotEmpty()) append("Parameter values for this run: ").append(failedRun.params).append('\n')
                if (outputsNeeded.isNotEmpty()) append("Record these outputs with read, using exactly these names: ").append(outputsNeeded.joinToString()).append('\n')
                if (refTree != null) append("\nWhat the screen looked like at this step the last time the skill worked:\n").append(refTree.toPromptText(150))
                append("\nCurrent screen:\n").append(now.toPromptText())
            },
        )
        if (shot != null) user += ContentBlock.Image(shot)

        val result = llm!!.runToolLoop(
            system = LlmTeacher.systemPrompt(skill.kind),
            userContent = user,
            tools = AgentTools.toolDefs(skill.kind),
            executor = tools,
            maxSteps = 25,
            costCapUsd = cap,
        )
        val cost = result.costUsd
        if (result.status != LoopStatus.TERMINATED || result.terminalTool != "done") {
            return RepairResult("broken", null, "llm-reexplore", "Agent did not finish: ${tools.gaveUpReason ?: result.error ?: result.status.name.lowercase()}", cost, i)
        }
        val missing = outputsNeeded.filter { it !in tools.reads }
        if (missing.isNotEmpty()) return RepairResult("broken", null, "llm-reexplore", "Agent did not read: ${missing.joinToString()}", cost, i)

        val request = TeachRequest(skill.app.pkg, skill.description ?: skill.name, skill.kind, skill.risk)
        val trace = Trace("repair", request, tools.steps.toList(), TraceStatus.DONE, tools.reads.toMap(), tools.finalNode, tools.finalTree)
        var suffix = compiler.suffixSteps(trace)
        failedRun.params.filterValues { it.isNotEmpty() }.forEach { (k, v) -> suffix = DefaultCompiler.substitute(suffix, k, listOf(v)) }
        val candidate = skill.copy(steps = skill.steps.take(i) + suffix)
        val problems = SkillCodec.validate(candidate)
        if (problems.isNotEmpty()) return RepairResult("broken", null, "llm-reexplore", "Repaired skill is invalid: ${problems.joinToString("; ")}", cost, i)
        val v = compiler.verify(candidate, 3)
        if (!v.passed) return RepairResult("broken", null, "llm-reexplore", "Repaired skill failed verify (${v.summary})", cost, i)
        val (b, a) = diffSteps(skill.steps, candidate.steps)
        return RepairResult("repaired", candidate, "llm-reexplore", "Re-explored from step $i; verified 3/3", cost, i, b, a)
    }

    companion object {
        /** Before/after JSON of the steps that differ, keyed by index. */
        fun diffSteps(old: List<Step>, new: List<Step>): Pair<JsonObject, JsonObject> {
            val before = mutableMapOf<String, JsonObject>()
            val after = mutableMapOf<String, JsonObject>()
            for (k in 0 until maxOf(old.size, new.size)) {
                val o = old.getOrNull(k)
                val n = new.getOrNull(k)
                if (o != n) {
                    o?.let { before[k.toString()] = SkillCodec.stepToJson(it) }
                    n?.let { after[k.toString()] = SkillCodec.stepToJson(it) }
                }
            }
            return buildJsonObject { put("steps", JsonObject(before)) } to buildJsonObject { put("steps", JsonObject(after)) }
        }
    }
}
