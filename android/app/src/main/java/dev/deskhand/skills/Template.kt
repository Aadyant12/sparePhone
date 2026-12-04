package dev.deskhand.skills

/** `{{param}}` templating for selector strings, typed text and confirmGate summaries. */
object Template {
    private val RE = Regex("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\}\\}")

    fun refs(text: String): Set<String> = RE.findAll(text).map { it.groupValues[1] }.toSet()

    /** Replaces every {{name}}. Unknown names are an error (the codec rejects them earlier, too). */
    fun render(text: String, params: Map<String, String>): String =
        RE.replace(text) { m ->
            val key = m.groupValues[1]
            params[key] ?: throw IllegalArgumentException("Missing value for {{$key}}")
        }

    fun render(sel: Selector, params: Map<String, String>): Selector = sel.copy(
        id = sel.id?.let { render(it, params) },
        desc = sel.desc?.let { render(it, params) },
        text = sel.text?.let { render(it, params) },
        textContains = sel.textContains?.let { render(it, params) },
        cls = sel.cls?.let { render(it, params) },
        sibling = sel.sibling?.let { render(it, params) },
    )
}

/** Output validators: what turns "the run finished" into "the run returned something sensible". */
object Validators {
    /** Returns null if the value is valid, otherwise a human-readable reason. */
    fun check(value: String?, spec: OutputSpec): String? {
        if (value.isNullOrEmpty()) return if (spec.required) "missing value" else null
        when (spec.type) {
            "number" -> if (value.trim().replace(",", "").toDoubleOrNull() == null) return "'$value' is not a number"
            "integer" -> if (value.trim().replace(",", "").toLongOrNull() == null) return "'$value' is not an integer"
            "boolean" -> if (value.trim().lowercase() !in setOf("true", "false", "on", "off", "yes", "no")) return "'$value' is not a boolean"
        }
        spec.minLength?.let { if (value.length < it) return "'$value' is shorter than $it characters" }
        spec.enum?.let { if (value !in it) return "'$value' is not one of $it" }
        spec.pattern?.let { pat ->
            // JSON-Schema semantics: the pattern is searched for, so anchor it with ^ and $ when needed.
            val ok = runCatching { Regex(pat).containsMatchIn(value) }.getOrDefault(false)
            if (!ok) return "'$value' does not match /$pat/"
        }
        return null
    }

    fun checkAll(outputs: Map<String, String?>, specs: Map<String, OutputSpec>): Map<String, String> {
        val errors = linkedMapOf<String, String>()
        specs.forEach { (name, spec) -> check(outputs[name], spec)?.let { errors[name] = it } }
        return errors
    }
}
