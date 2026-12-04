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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class SkillFormatException(val problems: List<String>) :
    IllegalArgumentException("Invalid skill: " + problems.joinToString("; "))

/** JSON <-> Skill, with validation that reports every problem at once. */
object SkillCodec {
    private val ID_RE = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val PARAM_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,40}$")
    private val VALUE_TYPES = setOf("string", "number", "integer", "boolean")
    const val MAX_TIMEOUT_MS = 120_000L

    fun parse(text: String): Skill = parse(J.parseObject(text))

    fun parse(o: JsonObject): Skill {
        val p = mutableListOf<String>()
        val id = o.str("id") ?: "".also { p += "id is required" }
        val version = o.int("version") ?: 1
        val name = o.str("name") ?: id
        val appObj = o.obj("app")
        val pkg = appObj?.str("package")
        if (pkg.isNullOrBlank()) p += "app.package is required"
        val app = AppRef(pkg ?: "", appObj?.str("minVersionSeen"))

        val kind = when (o.str("kind")?.lowercase()) {
            "read", null -> SkillKind.READ
            "act" -> SkillKind.ACT
            else -> SkillKind.READ.also { p += "kind must be 'read' or 'act'" }
        }
        val risk = when (o.str("risk")?.lowercase()) {
            "low", null -> Risk.LOW
            "medium" -> Risk.MEDIUM
            "high" -> Risk.HIGH
            else -> Risk.LOW.also { p += "risk must be low, medium or high" }
        }

        val params = (o.arr("params") ?: JsonArray(emptyList())).mapIndexedNotNull { i, el ->
            val po = el as? JsonObject ?: return@mapIndexedNotNull null.also { p += "params[$i] must be an object" }
            val pname = po.str("name") ?: "".also { p += "params[$i].name is required" }
            val ptype = po.str("type") ?: "string"
            if (ptype !in VALUE_TYPES) p += "params[$i].type must be one of $VALUE_TYPES"
            Param(pname, ptype, po.bool("required") ?: false, po["default"].textOrNull(), po.str("description"))
        }

        val stepsArr = o.arr("steps")
        if (stepsArr == null || stepsArr.isEmpty()) p += "steps must be a non-empty array"
        val steps = (stepsArr ?: JsonArray(emptyList())).mapIndexedNotNull { i, el ->
            val so = el as? JsonObject ?: return@mapIndexedNotNull null.also { p += "steps[$i] must be an object" }
            parseStep(so, "steps[$i]", p)
        }

        val outputs = linkedMapOf<String, OutputSpec>()
        o.obj("outputs")?.forEach { (k, v) ->
            val so = v as? JsonObject
            if (so == null) {
                p += "outputs.$k must be an object"
            } else {
                val t = so.str("type") ?: "string"
                if (t !in VALUE_TYPES) p += "outputs.$k.type must be one of $VALUE_TYPES"
                val pattern = so.str("pattern")
                if (pattern != null) runCatching { Regex(pattern) }.onFailure { p += "outputs.$k.pattern is not a valid regex" }
                outputs[k] = OutputSpec(
                    type = t,
                    pattern = pattern,
                    enum = so.arr("enum")?.mapNotNull { it.textOrNull() },
                    minLength = so.int("minLength"),
                    required = so.bool("required") ?: true,
                )
            }
        }

        val sched = o.obj("schedule")
        val schedule = Schedule(sched?.int("refreshMinutes"), sched?.bool("nightlyCheck") ?: false)

        val skill = Skill(id, version, name, app, kind, risk, params, steps, outputs, schedule, o.str("description"))
        p += validate(skill)
        if (p.isNotEmpty()) throw SkillFormatException(p.distinct())
        return skill
    }

    fun parseSelector(el: JsonElement?, where: String, p: MutableList<String>): Selector? {
        val o = el as? JsonObject ?: return null.also { p += "$where must be a selector object" }
        val sel = Selector(
            id = o.str("id"),
            desc = o.str("desc"),
            text = o.str("text"),
            textContains = o.str("textContains"),
            cls = o.str("class"),
            index = o.int("index"),
            sibling = o["sibling"]?.let { parseSelector(it, "$where.sibling", p) },
            checked = o.bool("checked"),
        )
        if (!sel.hasPrimaryField) p += "$where needs at least one of id, desc, text, textContains, class"
        if (sel.index != null && sel.index < 0) p += "$where.index must be >= 0"
        val known = setOf("id", "desc", "text", "textContains", "class", "index", "sibling", "checked")
        o.keys.filter { it !in known }.forEach { p += "$where has unknown field '$it'" }
        return sel
    }

    private fun timeout(o: JsonObject, where: String, p: MutableList<String>): Long? {
        val t = o.long("timeoutMs") ?: return null
        if (t < 0 || t > MAX_TIMEOUT_MS) p += "$where.timeoutMs must be between 0 and $MAX_TIMEOUT_MS"
        return t
    }

    private fun parseStep(o: JsonObject, where: String, p: MutableList<String>): Step? {
        val optional = o.bool("optional") ?: false
        val dummy = Selector(id = "_")
        return when (val op = o.str("op")) {
            "launch" -> Step.Launch(o.str("package") ?: "".also { p += "$where.package is required" }, o.bool("fresh") ?: false, optional)
            "waitFor" -> Step.WaitFor(parseSelector(o["sel"], "$where.sel", p) ?: dummy, timeout(o, where, p) ?: 8000, optional)
            "tap" -> Step.Tap(parseSelector(o["sel"], "$where.sel", p) ?: dummy, timeout(o, where, p), o.bool("commit") ?: false, optional)
            "type" -> Step.Type(
                parseSelector(o["sel"], "$where.sel", p) ?: dummy,
                o.str("text") ?: "".also { p += "$where.text is required" },
                timeout(o, where, p),
                optional,
            )
            "scrollTo" -> {
                val dir = o.str("direction") ?: "down"
                if (dir !in setOf("up", "down", "left", "right")) p += "$where.direction must be up, down, left or right"
                val max = o.int("maxScrolls") ?: 10
                if (max !in 1..50) p += "$where.maxScrolls must be 1..50"
                Step.ScrollTo(
                    o["container"]?.let { parseSelector(it, "$where.container", p) },
                    parseSelector(o["sel"], "$where.sel", p) ?: dummy,
                    max,
                    dir,
                    optional,
                )
            }
            "read" -> {
                val extract = o.str("extract")
                if (extract != null) runCatching { Regex(extract) }.onFailure { p += "$where.extract is not a valid regex" }
                Step.Read(
                    parseSelector(o["sel"], "$where.sel", p) ?: dummy,
                    o.str("into") ?: "".also { p += "$where.into is required" },
                    extract,
                    timeout(o, where, p),
                    optional,
                )
            }
            "back" -> Step.Back(optional)
            "home" -> Step.Home(optional)
            "assert" -> Step.Assert(parseSelector(o["sel"], "$where.sel", p) ?: dummy, o.bool("present") ?: true, timeout(o, where, p), optional)
            "confirmGate" -> Step.ConfirmGate(o.str("summary") ?: "".also { p += "$where.summary is required" })
            null -> null.also { p += "$where.op is required" }
            else -> null.also { p += "$where.op '$op' is not a supported op" }
        }
    }

    /** Semantic checks beyond the JSON shape. Returns a list of problems (empty if valid). */
    fun validate(s: Skill): List<String> {
        val p = mutableListOf<String>()
        if (s.id.isNotEmpty() && !ID_RE.matches(s.id)) p += "id must match ${ID_RE.pattern}"
        if (s.version < 1) p += "version must be >= 1"
        if (s.kind == SkillKind.ACT && s.risk == Risk.LOW) p += "act skills must be medium or high risk (low means read-only)"
        val paramNames = s.params.map { it.name }
        if (paramNames.size != paramNames.toSet().size) p += "param names must be unique"
        s.params.forEach { if (!PARAM_RE.matches(it.name)) p += "param name '${it.name}' is invalid" }

        // Template references must be declared params.
        fun checkRefs(text: String, where: String) {
            Template.refs(text).forEach { if (it !in paramNames) p += "$where uses {{$it}} but no such param is declared" }
        }
        s.steps.forEachIndexed { i, st ->
            st.selectors().forEach { sel -> sel.strings().forEach { checkRefs(it, "steps[$i]") } }
            when (st) {
                is Step.Type -> checkRefs(st.text, "steps[$i].text")
                is Step.ConfirmGate -> {
                    checkRefs(st.summary, "steps[$i].summary")
                    if (s.kind != SkillKind.ACT) p += "steps[$i]: confirmGate is only allowed in act skills"
                }
                is Step.Read -> if (!PARAM_RE.matches(st.into)) p += "steps[$i].into '${st.into}' is not a valid output name"
                is Step.Tap -> if (st.commit && s.kind != SkillKind.ACT) p += "steps[$i]: commit taps are only allowed in act skills"
                else -> {}
            }
        }

        val reads = s.steps.filterIsInstance<Step.Read>().map { it.into }.toSet()
        s.outputs.keys.forEach { if (it !in reads) p += "output '$it' is never produced by a read step" }
        if (s.kind == SkillKind.READ && reads.isEmpty()) p += "read skills need at least one read step"

        // High risk: a confirmGate must come before the final tap.
        if (s.risk == Risk.HIGH) {
            if (s.kind != SkillKind.ACT) p += "high risk skills must be act skills"
            val lastTap = s.steps.indexOfLast { it is Step.Tap }
            val gate = s.steps.indexOfFirst { it is Step.ConfirmGate }
            if (gate < 0) p += "high risk skills must contain a confirmGate before the final tap"
            else if (lastTap in 0 until gate) p += "the confirmGate must come before the final tap"
            else if (lastTap < 0) p += "high risk skills must end with a tap after the confirmGate"
        }

        s.schedule.refreshMinutes?.let {
            if (s.kind != SkillKind.READ) p += "only read skills can have schedule.refreshMinutes"
            if (it < 5) p += "schedule.refreshMinutes must be at least 5"
        }
        if (s.steps.isNotEmpty() && s.steps.first() !is Step.Launch) p += "the first step must be a launch"
        return p
    }

    fun selectorToJson(sel: Selector): JsonObject = buildJsonObject {
        sel.id?.let { put("id", it) }
        sel.desc?.let { put("desc", it) }
        sel.text?.let { put("text", it) }
        sel.textContains?.let { put("textContains", it) }
        sel.cls?.let { put("class", it) }
        sel.index?.let { put("index", it) }
        sel.sibling?.let { put("sibling", selectorToJson(it)) }
        sel.checked?.let { put("checked", it) }
    }

    fun stepToJson(st: Step): JsonObject = buildJsonObject {
        put("op", st.op)
        when (st) {
            is Step.Launch -> { put("package", st.pkg); if (st.fresh) put("fresh", true) }
            is Step.WaitFor -> { put("sel", selectorToJson(st.sel)); put("timeoutMs", st.timeoutMs) }
            is Step.Tap -> { put("sel", selectorToJson(st.sel)); st.timeoutMs?.let { put("timeoutMs", it) }; if (st.commit) put("commit", true) }
            is Step.Type -> { put("sel", selectorToJson(st.sel)); put("text", st.text); st.timeoutMs?.let { put("timeoutMs", it) } }
            is Step.ScrollTo -> {
                st.container?.let { put("container", selectorToJson(it)) }
                put("sel", selectorToJson(st.sel)); put("maxScrolls", st.maxScrolls)
                if (st.direction != "down") put("direction", st.direction)
            }
            is Step.Read -> {
                put("sel", selectorToJson(st.sel)); put("into", st.into)
                st.extract?.let { put("extract", it) }; st.timeoutMs?.let { put("timeoutMs", it) }
            }
            is Step.Assert -> { put("sel", selectorToJson(st.sel)); put("present", st.present); st.timeoutMs?.let { put("timeoutMs", it) } }
            is Step.ConfirmGate -> put("summary", st.summary)
            is Step.Back, is Step.Home -> {}
        }
        if (st.optional) put("optional", true)
    }

    fun toJson(s: Skill): JsonObject = buildJsonObject {
        put("id", s.id)
        put("version", s.version)
        put("name", s.name)
        s.description?.let { put("description", it) }
        putJsonObject("app") {
            put("package", s.app.pkg)
            s.app.minVersionSeen?.let { put("minVersionSeen", it) }
        }
        put("kind", s.kind.name.lowercase())
        put("risk", s.risk.name.lowercase())
        putJsonArray("params") {
            s.params.forEach { pr ->
                add(buildJsonObject {
                    put("name", pr.name); put("type", pr.type); put("required", pr.required)
                    pr.default?.let { put("default", it) }
                    pr.description?.let { put("description", it) }
                })
            }
        }
        put("steps", buildJsonArray { s.steps.forEach { add(stepToJson(it)) } })
        putJsonObject("outputs") {
            s.outputs.forEach { (k, o) ->
                putJsonObject(k) {
                    put("type", o.type)
                    o.pattern?.let { put("pattern", it) }
                    o.enum?.let { e -> putJsonArray("enum") { e.forEach { add(JsonPrimitive(it)) } } }
                    o.minLength?.let { put("minLength", it) }
                    if (!o.required) put("required", false)
                }
            }
        }
        putJsonObject("schedule") {
            s.schedule.refreshMinutes?.let { put("refreshMinutes", it) }
            put("nightlyCheck", s.schedule.nightlyCheck)
        }
    }

    fun toJsonString(s: Skill, pretty: Boolean = true): String = if (pretty) J.prettyStr(toJson(s)) else J.str(toJson(s))
}
