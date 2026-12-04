package dev.deskhand.teach

import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.core.arr
import dev.deskhand.core.bool
import dev.deskhand.core.int
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.textOrNull
import dev.deskhand.llm.LlmClient
import dev.deskhand.llm.ToolDef
import dev.deskhand.skills.AppRef
import dev.deskhand.skills.OutputSpec
import dev.deskhand.skills.Param
import dev.deskhand.skills.Risk
import dev.deskhand.skills.RunOptions
import dev.deskhand.skills.RunRecord
import dev.deskhand.skills.Schedule
import dev.deskhand.skills.Selector
import dev.deskhand.skills.SelectorMatcher
import dev.deskhand.skills.Skill
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.SkillKind
import dev.deskhand.skills.SkillRunner
import dev.deskhand.skills.Step
import dev.deskhand.skills.Trigger
import dev.deskhand.skills.UiNode
import dev.deskhand.skills.UiTree
import dev.deskhand.skills.Validators
import kotlinx.serialization.json.JsonObject

data class CompileResult(val skill: Skill?, val error: String? = null, val costUsd: Double = 0.0, val notes: List<String> = emptyList())

data class VerifyResult(val passed: Boolean, val runs: List<RunRecord>) {
    val summary: String get() = runs.joinToString { it.status.wire() }
}

/** Turns a successful trace into a skill that replays without the LLM, and verifies it. */
interface Compiler {
    suspend fun compile(trace: Trace): CompileResult
    suspend fun verify(skill: Skill, times: Int = 3): VerifyResult
}

/** Chooses the most stable selector that matches exactly one node, in the order the skill format prefers. */
object SelectorBuilder {
    private val DIGIT = Regex("\\d")
    private const val MAX_LABEL = 80

    private fun label(s: String?, avoid: Set<String>): String? =
        s?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LABEL && it !in avoid }

    private fun stable(s: String?) = s?.takeIf { !DIGIT.containsMatchIn(it) }

    fun choose(tree: UiTree, node: UiNode, avoid: Set<String> = emptySet()): Selector {
        val id = node.id
        val text = label(node.text, avoid)
        val desc = label(node.desc, avoid)
        val sText = stable(text)
        val sDesc = stable(desc)
        val cls = node.cls
        val cands = mutableListOf<Selector>()
        if (id != null) cands += Selector(id = id)
        if (sDesc != null) cands += Selector(desc = sDesc)
        if (sText != null) cands += Selector(text = sText)
        if (id != null && sText != null) cands += Selector(id = id, text = sText)
        if (id != null && sDesc != null) cands += Selector(id = id, desc = sDesc)
        if (cls != null && sText != null) cands += Selector(text = sText, cls = cls)
        if (cls != null && sDesc != null) cands += Selector(desc = sDesc, cls = cls)
        // Anchor to a sibling with a stable label (e.g. the "Battery" title next to "85%").
        for (sib in tree.siblings(node)) {
            val anchorText = stable(label(sib.text, avoid))
            val anchorDesc = stable(label(sib.desc, avoid))
            val anchor = when {
                anchorText != null -> Selector(text = anchorText)
                anchorDesc != null -> Selector(desc = anchorDesc)
                else -> null
            } ?: continue
            cands += if (id != null) Selector(id = id, sibling = anchor) else Selector(cls = cls ?: "android.view.View", sibling = anchor)
        }
        // Labels with digits only as a last textual resort.
        if (text != null && sText == null) cands += Selector(text = text)
        if (desc != null && sDesc == null) cands += Selector(desc = desc)

        cands.firstOrNull { SelectorMatcher.isUnique(tree, it, node) }?.let { return it }

        if (id != null) {
            val idx = SelectorMatcher.candidates(tree, Selector(id = id)).indexOfFirst { it.ref == node.ref }
            if (idx >= 0) return Selector(id = id, index = idx)
        }
        val c = cls ?: "android.view.View"
        val idx = SelectorMatcher.candidates(tree, Selector(cls = c)).indexOfFirst { it.ref == node.ref }
        return Selector(cls = c, index = idx.coerceAtLeast(0))
    }
}

class DefaultCompiler(
    private val runner: SkillRunner,
    private val llm: LlmClient?,
    private val costCapUsd: () -> Double = { 0.05 },
) : Compiler {

    override suspend fun compile(trace: Trace): CompileResult {
        if (trace.status != TraceStatus.DONE && trace.status != TraceStatus.COMPILED && trace.status != TraceStatus.COMPILE_FAILED) {
            return CompileResult(null, "trace did not finish successfully (${trace.status.wire()})")
        }
        val req = trace.request
        val notes = mutableListOf<String>()
        val kept = cleanActions(trace, notes)
        val valueTexts = trace.outputs.values.map { it.trim() }.toSet()
        var steps = emitSteps(req.app, kept, valueTexts, trace, req.kind, req.effectiveRisk)
        if (req.kind == SkillKind.READ && steps.none { it is Step.Read }) return CompileResult(null, "trace has no read steps", notes = notes)

        // One LLM call: which typed values are parameters, and validators for the outputs.
        var cost = 0.0
        var name = req.name ?: req.goal.take(60)
        val params = mutableListOf<Param>()
        val outputs = linkedMapOf<String, OutputSpec>()
        val proposal = if (llm != null && llm.isConfigured) proposeDefinition(trace, steps) else null
        if (proposal != null) {
            cost += proposal.second
            val p = proposal.first
            if (req.name == null) p.str("name")?.takeIf { it.isNotBlank() }?.let { name = it.take(60) }
            p.arr("params")?.forEach { el ->
                val po = el as? JsonObject ?: return@forEach
                val pn = po.str("name")?.let { sanitizeName(it) } ?: return@forEach
                val values = po.arr("values")?.mapNotNull { it.textOrNull() }?.filter { it.isNotEmpty() } ?: emptyList()
                if (values.isEmpty() || params.any { it.name == pn }) return@forEach
                val type = po.str("type")?.takeIf { it in setOf("string", "number", "integer", "boolean") } ?: "string"
                params += Param(pn, type, po.bool("required") ?: false, values.first(), po.str("description"))
                steps = substitute(steps, pn, values)
            }
            p.obj("outputs")?.forEach { (k, v) -> (v as? JsonObject)?.let { outputs[k] = sanitizeSpec(it, trace.outputs[k], notes, k) } }
        } else {
            notes += "no LLM: params taken from paramHints only, validators are type+minLength"
        }
        // paramHints always become params, even without an LLM.
        req.paramHints.forEach { (pn0, value) ->
            val pn = sanitizeName(pn0)
            if (params.none { it.name == pn } && value.isNotEmpty()) {
                params += Param(pn, "string", false, value)
                steps = substitute(steps, pn, listOf(value))
            }
        }
        // A parameter must change what the skill does. One that only appears in the approval text would make the
        // approval lie (asked "add an alarm for 7:30?", it would still save the picker's default time), so drop it
        // and put the recorded value back into the text.
        val unused = params.filter { p -> !usesParam(steps, p.name) }
        if (unused.isNotEmpty()) {
            unused.forEach { p ->
                val token = "{{${p.name}}}"
                steps = steps.map { st -> if (st is Step.ConfirmGate) st.copy(summary = st.summary.replace(token, p.default ?: "")) else st }
                notes += "dropped parameter '${p.name}': no step uses it (the teach run never typed or picked that value)"
            }
            params.removeAll(unused)
        }
        // Every read output gets a validator; fall back to "non-empty string".
        steps.filterIsInstance<Step.Read>().forEach { r -> outputs.getOrPut(r.into) { OutputSpec(type = "string", minLength = 1) } }
        outputs.keys.retainAll(steps.filterIsInstance<Step.Read>().map { it.into }.toSet())

        val skill = Skill(
            id = req.skillId ?: Ids.slug(name),
            version = 1,
            name = name,
            app = AppRef(req.app),
            kind = req.kind,
            risk = req.effectiveRisk,
            params = params,
            steps = steps,
            outputs = outputs,
            schedule = Schedule(refreshMinutes = if (req.kind == SkillKind.READ) req.refreshMinutes else null, nightlyCheck = true),
            description = req.goal,
        )
        val problems = SkillCodec.validate(skill)
        if (problems.isNotEmpty()) return CompileResult(null, "compiled skill is invalid: ${problems.joinToString("; ")}", cost, notes)
        return CompileResult(skill, null, cost, notes)
    }

    /** Steps for a partial trace (used by the repairer): same cleaning and emission, without the leading launch. */
    fun suffixSteps(trace: Trace): List<Step> {
        val kept = cleanActions(trace, mutableListOf())
        val values = trace.outputs.values.map { it.trim() }.toSet()
        return emitSteps(trace.request.app, kept, values, trace, trace.request.kind, trace.request.effectiveRisk).drop(1)
    }

    override suspend fun verify(skill: Skill, times: Int): VerifyResult {
        val runs = mutableListOf<RunRecord>()
        repeat(times) {
            val r = runner.run(skill, emptyMap(), RunOptions(trigger = Trigger.VERIFY, dryRun = skill.kind == SkillKind.ACT)).record
            runs += r
            if (!r.passed) return VerifyResult(false, runs)
        }
        return VerifyResult(true, runs)
    }

    // ---- trace cleaning -------------------------------------------------------------------

    private fun sameScreen(a: UiTree?, b: UiTree?): Boolean =
        a != null && b != null && a.pkg == b.pkg && a.similarity(b) >= SAME_SCREEN

    /**
     * Keeps only the steps on the path that worked: failed actions and observations are dropped,
     * a mid-session relaunch restarts the path, and excursions (went somewhere, came back to the
     * same screen, changed nothing) are removed.
     */
    internal fun cleanActions(trace: Trace, notes: MutableList<String>): List<TraceStep> {
        val app = trace.request.app
        var kept = trace.steps.filter { it.ok && it.tool in ACTION_TOOLS }
        // Drop launches of the target app; the skill always starts with a fresh launch. A relaunch
        // mid-way means everything before it was abandoned, unless it read or typed something.
        val relaunch = kept.indexOfLast { it.tool == "launch" && it.args.str("package") == app }
        if (relaunch > 0) {
            val before = kept.subList(0, relaunch)
            if (before.none { it.tool == "read" || it.tool == "type" }) {
                notes += "dropped ${before.count { it.tool != "launch" }} actions before a relaunch"
                kept = kept.drop(relaunch)
            }
        }
        kept = kept.filterNot { it.tool == "launch" && it.args.str("package") == app }

        var changed = true
        while (changed) {
            changed = false
            outer@ for (j in kept.indices) {
                for (k in j + 2 until kept.size) {
                    if (!sameScreen(kept[j].tree, kept[k].tree)) continue
                    val seg = kept.subList(j, k)
                    if (seg.any { it.tool == "read" || it.tool == "type" || it.tool == "scroll" }) continue
                    val wentAway = (j + 1 until k).any { !sameScreen(kept[it].tree, kept[j].tree) }
                    if (!wentAway) continue
                    notes += "removed a ${seg.size}-step detour"
                    kept = kept.subList(0, j) + kept.subList(k, kept.size)
                    changed = true
                    break@outer
                }
            }
        }
        return kept
    }

    internal fun emitSteps(app: String, kept: List<TraceStep>, valueTexts: Set<String>, trace: Trace, kind: SkillKind, risk: Risk): List<Step> {
        val out = mutableListOf<Step>(Step.Launch(app, fresh = true))
        val scrolls = mutableListOf<TraceStep>()

        fun flushScrolls(target: Selector) {
            if (scrolls.isEmpty()) return
            val first = scrolls.first()
            val container = first.node?.let { n -> first.tree?.let { SelectorBuilder.choose(it, n, valueTexts) } }
            val dir = first.args.str("direction") ?: "down"
            out += Step.ScrollTo(container, target, maxScrolls = (scrolls.size + 5).coerceAtMost(50), direction = dir)
            scrolls.clear()
        }

        for (a in kept) {
            val node = a.node
            val tree = a.tree
            when (a.tool) {
                "scroll" -> scrolls += a
                "tap", "type", "read" -> {
                    if (node == null || tree == null) continue
                    val avoid = when (a.tool) {
                        "read" -> valueTexts + listOfNotNull(node.text?.trim(), node.desc?.trim())
                        "type" -> valueTexts + listOfNotNull(node.text?.trim())
                        else -> valueTexts
                    }
                    val sel = SelectorBuilder.choose(tree, node, avoid)
                    flushScrolls(sel)
                    out += Step.WaitFor(sel, 8000)
                    out += when (a.tool) {
                        "tap" -> Step.Tap(sel)
                        "type" -> Step.Type(sel, a.args.str("text") ?: "")
                        else -> Step.Read(sel, a.args.str("name") ?: "value")
                    }
                }
                "back" -> { scrolls.clear(); out += Step.Back() }
                "launch" -> { scrolls.clear(); a.args.str("package")?.let { out += Step.Launch(it) } }
            }
        }

        if (kind == SkillKind.ACT) {
            val fn = trace.finalNode
            val ft = trace.finalTree
            if (fn != null && ft != null) {
                val sel = SelectorBuilder.choose(ft, fn, valueTexts)
                flushScrolls(sel)
                out += Step.WaitFor(sel, 8000)
                if (risk == Risk.HIGH) {
                    val label = (fn.text ?: fn.desc ?: "the final button").take(40)
                    out += Step.ConfirmGate("${trace.request.goal.take(120)} — tap \"$label\"?")
                }
                out += Step.Tap(sel, commit = true)
            }
        }
        return out
    }

    // ---- parameters and validators -------------------------------------------------------

    private fun describe(steps: List<Step>): String = steps.mapIndexed { i, s ->
        val d = when (s) {
            is Step.Type -> "type \"${s.text}\" into ${s.sel}"
            is Step.Tap -> "tap ${s.sel}"
            is Step.Read -> "read ${s.sel} into ${s.into}"
            is Step.ScrollTo -> "scroll to ${s.sel}"
            is Step.Launch -> "launch ${s.pkg}"
            is Step.ConfirmGate -> "confirm: ${s.summary}"
            else -> s.op
        }
        "$i. $d"
    }.filterNot { it.contains(". waitFor") }.joinToString("\n")

    private suspend fun proposeDefinition(trace: Trace, steps: List<Step>): Pair<JsonObject, Double>? {
        val req = trace.request
        val prompt = buildString {
            append("Goal: ").append(req.goal).append('\n')
            append("App: ").append(req.app).append("  Kind: ").append(req.kind.name.lowercase()).append('\n')
            if (req.paramHints.isNotEmpty()) append("Parameter hints from the user: ").append(req.paramHints).append('\n')
            append("\nRecorded steps:\n").append(describe(steps)).append('\n')
            if (trace.outputs.isNotEmpty()) {
                append("\nOutputs read during the recording:\n")
                trace.outputs.forEach { (k, v) -> append("- ").append(k).append(" = \"").append(v).append("\"\n") }
            }
        }
        val r = llm!!.structured(DEFINE_SYSTEM, prompt, DEFINE_TOOL, costCapUsd())
        if (r.input == null) {
            Log.w("compiler: define_skill failed: ${r.error}")
            return null
        }
        return r.input to r.costUsd
    }

    private fun sanitizeName(s: String): String {
        val n = s.trim().replace(Regex("[^A-Za-z0-9_]"), "_").trim('_').take(40)
        return if (n.isEmpty() || n[0].isDigit()) "p_$n" else n
    }

    /** A proposed validator must accept the value seen while teaching; otherwise it is loosened. */
    private fun sanitizeSpec(o: JsonObject, observed: String?, notes: MutableList<String>, name: String): OutputSpec {
        var spec = OutputSpec(
            type = o.str("type")?.takeIf { it in setOf("string", "number", "integer", "boolean") } ?: "string",
            pattern = o.str("pattern")?.takeIf { p -> runCatching { Regex(p) }.isSuccess },
            enum = o.arr("enum")?.mapNotNull { it.textOrNull() }?.takeIf { it.isNotEmpty() },
            minLength = o.int("minLength")?.coerceAtLeast(0) ?: 1,
        )
        if (observed != null) {
            if (spec.enum != null && Validators.check(observed, spec.copy(pattern = null, type = "string", minLength = null)) != null) {
                notes += "dropped enum for $name (rejected the taught value)"; spec = spec.copy(enum = null)
            }
            if (spec.pattern != null && Validators.check(observed, OutputSpec(pattern = spec.pattern)) != null) {
                notes += "dropped pattern for $name (rejected the taught value)"; spec = spec.copy(pattern = null)
            }
            if (Validators.check(observed, OutputSpec(type = spec.type)) != null) {
                notes += "type of $name relaxed to string"; spec = spec.copy(type = "string")
            }
            if (spec.minLength != null && observed.length < spec.minLength!!) spec = spec.copy(minLength = 1)
        }
        return spec
    }

    companion object {
        const val SAME_SCREEN = 0.85
        private val ACTION_TOOLS = setOf("launch", "tap", "type", "scroll", "back", "read")

        /** True if any step other than an approval gate refers to {{name}}. */
        fun usesParam(steps: List<Step>, name: String): Boolean {
            val token = "{{$name}}"
            return steps.any { it !is Step.ConfirmGate && SkillCodec.stepToJson(it).toString().contains(token) }
        }

        /** Replaces occurrences of any of [values] with {{name}} in typed text and selector labels. */
        fun substitute(steps: List<Step>, name: String, values: List<String>): List<Step> {
            val token = "{{$name}}"
            fun sub(s: String?): String? {
                if (s == null) return null
                var out: String = s
                values.sortedByDescending { it.length }.forEach { v -> if (v.isNotEmpty()) out = out.replace(v, token) }
                return out
            }
            fun subSel(sel: Selector): Selector = sel.copy(
                text = sub(sel.text), textContains = sub(sel.textContains), desc = sub(sel.desc),
                sibling = sel.sibling?.let { subSel(it) },
            )
            return steps.map { st ->
                when (st) {
                    is Step.Type -> st.copy(text = sub(st.text)!!, sel = subSel(st.sel))
                    is Step.Tap -> st.copy(sel = subSel(st.sel))
                    is Step.WaitFor -> st.copy(sel = subSel(st.sel))
                    is Step.Read -> st.copy(sel = subSel(st.sel))
                    is Step.ScrollTo -> st.copy(sel = subSel(st.sel), container = st.container?.let { subSel(it) })
                    is Step.Assert -> st.copy(sel = subSel(st.sel))
                    is Step.ConfirmGate -> st.copy(summary = sub(st.summary)!!)
                    else -> st
                }
            }
        }

        private val DEFINE_SYSTEM = """
            You turn a recorded phone-automation session into a reusable skill definition.
            Mark as parameters only values a caller would want to change next time (search terms, names, amounts, recipients);
            never parameterize fixed UI labels. List the exact recorded strings each parameter replaces in `values`.
            For every output, propose a validator that accepts all plausible future values but rejects clearly wrong ones
            (empty text, an error message, a different field). Use type + minLength + a loose anchored pattern;
            use enum only for a small fixed set of statuses. The validator must accept the value that was read.
        """.trimIndent()

        private val DEFINE_TOOL = ToolDef(
            "define_skill",
            "Name the skill, mark parameters and propose output validators.",
            J.parseObject(
                """
                {"type":"object","properties":{
                  "name":{"type":"string","description":"Short human name, e.g. 'Read package ETA'"},
                  "params":{"type":"array","items":{"type":"object","properties":{
                    "name":{"type":"string"},
                    "type":{"type":"string","enum":["string","number","integer","boolean"]},
                    "description":{"type":"string"},
                    "required":{"type":"boolean"},
                    "values":{"type":"array","items":{"type":"string"}}},
                    "required":["name","values"]}},
                  "outputs":{"type":"object","additionalProperties":{"type":"object","properties":{
                    "type":{"type":"string","enum":["string","number","integer","boolean"]},
                    "pattern":{"type":"string"},
                    "enum":{"type":"array","items":{"type":"string"}},
                    "minLength":{"type":"integer"}}}}},
                 "required":["name","params","outputs"]}
                """.trimIndent(),
            ),
        )
    }
}
