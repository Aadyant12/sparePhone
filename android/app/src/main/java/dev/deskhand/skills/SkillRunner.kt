package dev.deskhand.skills

import dev.deskhand.approvals.ApprovalGate
import dev.deskhand.core.Clock
import dev.deskhand.core.Ids
import dev.deskhand.core.Log
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

data class RunOptions(
    val trigger: Trigger = Trigger.API,
    /** Dry run (nightly checks of act skills): stop before a confirmGate or commit tap, only checking it is reachable. */
    val dryRun: Boolean = false,
    /** Run only steps [0, stopBeforeStep). Used by the repairer to get back to a failing step. */
    val stopBeforeStep: Int? = null,
    val runId: String = Ids.newId("run"),
    val pollMs: Long = 200,
    val settleMs: Long = 350,
    /** Implicit wait for tap/type/read/assert steps that don't set timeoutMs. */
    val defaultTimeoutMs: Long = 3000,
    val overallTimeoutMs: Long = 120_000,
    val captureScreenshotOnFailure: Boolean = true,
)

/** Result of [SkillRunner.run]; the screenshot travels separately from the record. */
data class RunResult(val record: RunRecord, val screenshot: ByteArray?)

interface SkillRunner {
    suspend fun run(skill: Skill, params: Map<String, String>, options: RunOptions = RunOptions()): RunResult
}

class ParamException(msg: String) : IllegalArgumentException(msg)

/** Fills defaults, checks required params and types, rejects unknown names. */
fun resolveParams(skill: Skill, given: Map<String, String>): Map<String, String> {
    val unknown = given.keys - skill.params.map { it.name }.toSet()
    if (unknown.isNotEmpty()) throw ParamException("Unknown params: ${unknown.joinToString()}")
    val out = linkedMapOf<String, String>()
    for (p in skill.params) {
        val v = given[p.name] ?: p.default
        if (v == null) {
            if (p.required) throw ParamException("Missing required param '${p.name}'")
            out[p.name] = ""
            continue
        }
        val bad = when (p.type) {
            "number" -> v.toDoubleOrNull() == null
            "integer" -> v.toLongOrNull() == null
            "boolean" -> v.lowercase() !in setOf("true", "false")
            else -> false
        }
        if (bad) throw ParamException("Param '${p.name}' must be ${p.type}, got '$v'")
        out[p.name] = v
    }
    return out
}

/**
 * Replays a skill with no LLM. Every selector is polled (every [RunOptions.pollMs]) until it matches
 * or times out; each step records the UI tree it saw, so failures show exactly what was on screen.
 */
class DefaultSkillRunner(
    private val bridge: ScreenBridge,
    private val approvals: ApprovalGate,
    private val clock: Clock = Clock.System,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SkillRunner {

    private enum class Outcome { OK, SKIPPED, FAIL, STOP_DRY, DENIED }

    private class StepResult(val outcome: Outcome, val record: StepRecord)

    private class Ctx(
        val skill: Skill,
        val params: Map<String, String>,
        val opt: RunOptions,
        val outputs: MutableMap<String, String?>,
        val reachedReads: MutableSet<String>,
    ) {
        var lastTree: UiTree? = null
    }

    override suspend fun run(skill: Skill, params: Map<String, String>, options: RunOptions): RunResult {
        val start = clock.now()
        val outputs = linkedMapOf<String, String?>()
        val steps = mutableListOf<StepRecord>()

        fun record(status: RunStatus, error: String? = null, failed: Int? = null, validation: Map<String, String> = emptyMap(), shot: Boolean = false, p: Map<String, String> = params) =
            RunRecord(
                id = options.runId, skillId = skill.id, skillVersion = skill.version, trigger = options.trigger,
                status = status, startedAt = start, durationMs = clock.now() - start, params = p, outputs = outputs.toMap(),
                validationErrors = validation, failedStep = failed, error = error, steps = steps.toList(), dryRun = options.dryRun,
                hasScreenshot = shot,
            )

        val resolved = try {
            resolveParams(skill, params)
        } catch (e: ParamException) {
            return RunResult(record(RunStatus.ERROR, e.message), null)
        }
        if (!bridge.isAvailable) {
            return RunResult(record(RunStatus.ERROR, "Accessibility service is not enabled", p = resolved), null)
        }
        val ctx = Ctx(skill, resolved, options, outputs, mutableSetOf())
        var failedIndex: Int? = null
        var failMsg: String? = null
        var denied = false
        var stoppedDry = false

        try {
            withTimeout(options.overallTimeoutMs) {
                for ((i, step) in skill.steps.withIndex()) {
                    if (options.stopBeforeStep != null && i >= options.stopBeforeStep) break
                    val r = try {
                        exec(i, step, ctx)
                    } catch (e: BridgeUnavailableException) {
                        StepResult(Outcome.FAIL, StepRecord(i, step.op, "failed", 0, e.message ?: "bridge unavailable"))
                    }
                    steps += r.record
                    when (r.outcome) {
                        Outcome.OK, Outcome.SKIPPED -> {}
                        Outcome.FAIL -> { failedIndex = i; failMsg = r.record.message; break }
                        Outcome.DENIED -> { denied = true; failMsg = r.record.message; break }
                        Outcome.STOP_DRY -> { stoppedDry = true; break }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            failedIndex = steps.size.coerceAtMost(skill.steps.size - 1)
            failMsg = "Run exceeded ${options.overallTimeoutMs} ms"
        }

        if (denied) return RunResult(record(RunStatus.DENIED, failMsg, p = resolved), null)

        if (failedIndex != null) {
            val shot = if (options.captureScreenshotOnFailure) runCatching { bridge.screenshot() }.getOrNull() else null
            val tree = ctx.lastTree
            val status = if (tree != null && looksLikeLogin(tree)) RunStatus.LOGIN_REQUIRED else RunStatus.STEP_FAILED
            val msg = "Step $failedIndex (${skill.steps[failedIndex!!].op}) failed: $failMsg"
            Log.w("run ${options.runId} ${skill.id}: $msg")
            return RunResult(record(status, msg, failedIndex, shot = shot != null, p = resolved), shot)
        }

        if (options.stopBeforeStep != null) return RunResult(record(RunStatus.PASS, p = resolved), null)

        // Validate outputs. In a dry run only the reads that actually happened are checked.
        val specs = if (options.dryRun || stoppedDry) skill.outputs.filterKeys { it in ctx.reachedReads } else skill.outputs
        val errors = Validators.checkAll(outputs, specs)
        if (errors.isNotEmpty()) {
            val shot = if (options.captureScreenshotOnFailure) runCatching { bridge.screenshot() }.getOrNull() else null
            val msg = "Output validation failed: " + errors.entries.joinToString { "${it.key}: ${it.value}" }
            return RunResult(record(RunStatus.VALIDATION_FAILED, msg, validation = errors, shot = shot != null, p = resolved), shot)
        }
        return RunResult(record(RunStatus.PASS, p = resolved), null)
    }

    /** Polls until the selector matches or the timeout passes. Returns the node (or null) and the last tree. */
    private suspend fun pollFor(sel: Selector, timeoutMs: Long, ctx: Ctx): Pair<UiNode?, UiTree> {
        val t0 = clock.now()
        while (true) {
            val tree = bridge.dumpTree()
            ctx.lastTree = tree
            val node = SelectorMatcher.findOne(tree, sel)
            if (node != null) return node to tree
            if (clock.now() - t0 >= timeoutMs) return null to tree
            sleep(ctx.opt.pollMs)
        }
    }

    private suspend fun pollAbsent(sel: Selector, timeoutMs: Long, ctx: Ctx): Pair<Boolean, UiTree> {
        val t0 = clock.now()
        while (true) {
            val tree = bridge.dumpTree()
            ctx.lastTree = tree
            if (SelectorMatcher.find(tree, sel).isEmpty()) return true to tree
            if (clock.now() - t0 >= timeoutMs) return false to tree
            sleep(ctx.opt.pollMs)
        }
    }

    private suspend fun settledTree(ctx: Ctx): UiTree {
        sleep(ctx.opt.settleMs)
        return bridge.dumpTree().also { ctx.lastTree = it }
    }

    private fun render(sel: Selector, ctx: Ctx) = Template.render(sel, ctx.params)

    private suspend fun exec(i: Int, step: Step, ctx: Ctx): StepResult {
        val t0 = clock.now()
        fun rec(status: String, msg: String = "", matched: UiNode? = null, tree: UiTree? = null) =
            StepRecord(i, step.op, status, clock.now() - t0, msg, matched, tree)
        fun ok(msg: String = "", matched: UiNode? = null, tree: UiTree? = null) = StepResult(Outcome.OK, rec("ok", msg, matched, tree))
        fun notFound(sel: Selector, tree: UiTree, timeout: Long): StepResult =
            if (step.optional) StepResult(Outcome.SKIPPED, rec("skipped", "optional: nothing matched $sel", tree = tree))
            else StepResult(Outcome.FAIL, rec("failed", "nothing matched $sel within $timeout ms", tree = tree))
        val implicit = ctx.opt.defaultTimeoutMs

        when (step) {
            is Step.Launch -> {
                val r = bridge.launch(step.pkg, step.fresh)
                if (!r.ok) return StepResult(Outcome.FAIL, rec("failed", "launch ${step.pkg}: ${r.message}"))
                // Give the app a moment to reach the foreground; the next waitFor does the real waiting.
                var tree = settledTree(ctx)
                val deadline = clock.now() + 5000
                while (tree.pkg != step.pkg && clock.now() < deadline) {
                    sleep(ctx.opt.pollMs)
                    tree = bridge.dumpTree().also { ctx.lastTree = it }
                }
                return ok(if (tree.pkg == step.pkg) "" else "foreground is ${tree.pkg}", tree = tree)
            }
            is Step.WaitFor -> {
                val sel = render(step.sel, ctx)
                val (node, tree) = pollFor(sel, step.timeoutMs, ctx)
                return if (node != null) ok(matched = node, tree = tree) else notFound(sel, tree, step.timeoutMs)
            }
            is Step.Tap -> {
                val sel = render(step.sel, ctx)
                val timeout = step.timeoutMs ?: implicit
                val (node, tree) = pollFor(sel, timeout, ctx)
                if (node == null) return notFound(sel, tree, timeout)
                if (step.commit && ctx.opt.dryRun) {
                    return StepResult(Outcome.STOP_DRY, rec("verified", "dry run: commit target present, not tapped", node, tree))
                }
                val r = bridge.act(BridgeAction.Tap(node.ref))
                if (!r.ok) return StepResult(Outcome.FAIL, rec("failed", "tap ${node.ref}: ${r.message}", node, tree))
                sleep(ctx.opt.settleMs)
                return ok(matched = node, tree = tree)
            }
            is Step.Type -> {
                val sel = render(step.sel, ctx)
                val timeout = step.timeoutMs ?: implicit
                val (node, tree) = pollFor(sel, timeout, ctx)
                if (node == null) return notFound(sel, tree, timeout)
                val text = Template.render(step.text, ctx.params)
                val r = bridge.act(BridgeAction.SetText(node.ref, text))
                if (!r.ok) return StepResult(Outcome.FAIL, rec("failed", "type into ${node.ref}: ${r.message}", node, tree))
                sleep(ctx.opt.settleMs)
                return ok(matched = node, tree = tree)
            }
            is Step.ScrollTo -> {
                val sel = render(step.sel, ctx)
                val container = step.container?.let { render(it, ctx) }
                var tree = bridge.dumpTree().also { ctx.lastTree = it }
                for (attempt in 0..step.maxScrolls) {
                    SelectorMatcher.findOne(tree, sel)?.let { return ok("found after $attempt scrolls", it, tree) }
                    if (attempt == step.maxScrolls) break
                    val cRef = container?.let { SelectorMatcher.findOne(tree, it)?.ref }
                    if (container != null && cRef == null) {
                        return if (step.optional) StepResult(Outcome.SKIPPED, rec("skipped", "container $container not found", tree = tree))
                        else StepResult(Outcome.FAIL, rec("failed", "scroll container $container not found", tree = tree))
                    }
                    val before = tree.contentHash()
                    bridge.act(BridgeAction.Scroll(cRef, step.direction))
                    tree = settledTree(ctx)
                    if (tree.contentHash() == before) break // reached the end of the list
                }
                return notFound(sel, tree, 0).let {
                    if (it.outcome == Outcome.FAIL) StepResult(Outcome.FAIL, rec("failed", "scrolled ${step.maxScrolls}x without finding $sel", tree = tree)) else it
                }
            }
            is Step.Read -> {
                val sel = render(step.sel, ctx)
                val timeout = step.timeoutMs ?: implicit
                val (node, tree) = pollFor(sel, timeout, ctx)
                ctx.reachedReads += step.into
                if (node == null) {
                    ctx.outputs[step.into] = null
                    return notFound(sel, tree, timeout)
                }
                var value = node.value
                if (value != null && step.extract != null) {
                    val m = Regex(step.extract).find(value)
                    value = when {
                        m == null -> null
                        m.groupValues.size > 1 -> m.groupValues[1]
                        else -> m.value
                    }
                }
                ctx.outputs[step.into] = value?.trim()
                return ok("${step.into} = ${value?.take(80)}", node, tree)
            }
            is Step.Back -> {
                val r = bridge.act(BridgeAction.Back)
                if (!r.ok && !step.optional) return StepResult(Outcome.FAIL, rec("failed", "back: ${r.message}"))
                return ok(tree = settledTree(ctx))
            }
            is Step.Home -> {
                val r = bridge.act(BridgeAction.Home)
                if (!r.ok && !step.optional) return StepResult(Outcome.FAIL, rec("failed", "home: ${r.message}"))
                return ok(tree = settledTree(ctx))
            }
            is Step.Assert -> {
                val sel = render(step.sel, ctx)
                val timeout = step.timeoutMs ?: 1500
                return if (step.present) {
                    val (node, tree) = pollFor(sel, timeout, ctx)
                    if (node != null) ok(matched = node, tree = tree)
                    else if (step.optional) StepResult(Outcome.SKIPPED, rec("skipped", "assert present failed (optional)", tree = tree))
                    else StepResult(Outcome.FAIL, rec("failed", "expected $sel to be present", tree = tree))
                } else {
                    val (absent, tree) = pollAbsent(sel, timeout, ctx)
                    if (absent) ok(tree = tree)
                    else if (step.optional) StepResult(Outcome.SKIPPED, rec("skipped", "assert absent failed (optional)", tree = tree))
                    else StepResult(Outcome.FAIL, rec("failed", "expected $sel to be absent", tree = tree))
                }
            }
            is Step.ConfirmGate -> {
                val summary = Template.render(step.summary, ctx.params)
                if (ctx.opt.dryRun) {
                    // Check that the tap after the gate is reachable, then stop without asking anyone.
                    val next = ctx.skill.steps.drop(i + 1).firstOrNull { it is Step.Tap } as? Step.Tap
                    if (next == null) return StepResult(Outcome.STOP_DRY, rec("verified", "dry run: stopped at confirmGate"))
                    val sel = render(next.sel, ctx)
                    val (node, tree) = pollFor(sel, next.timeoutMs ?: implicit, ctx)
                    return if (node != null) StepResult(Outcome.STOP_DRY, rec("verified", "dry run: final tap target present", node, tree))
                    else StepResult(Outcome.FAIL, rec("failed", "dry run: final tap target $sel not present", tree = tree))
                }
                val decision = approvals.request(
                    summary,
                    ctx.skill.risk,
                    mapOf("skill" to ctx.skill.id, "trigger" to ctx.opt.trigger.wire(), "params" to ctx.params.toString()),
                )
                return if (decision.approved) ok("approved")
                else StepResult(Outcome.DENIED, rec("failed", "not approved (${decision.name.lowercase()})"))
            }
        }
    }

    companion object {
        private val LOGIN_RE = Regex("\\b(sign in|log in|login|sign-in|log-in)\\b", RegexOption.IGNORE_CASE)

        /** Login screens are their own failure type: repairing them would be pointless. */
        fun looksLikeLogin(tree: UiTree): Boolean {
            if (tree.hasPasswordField) return true
            val hits = tree.nodes.count { n -> (n.text ?: n.desc)?.let { LOGIN_RE.containsMatchIn(it) } == true }
            val editable = tree.nodes.count { it.editable }
            return hits >= 1 && editable >= 1
        }
    }
}
