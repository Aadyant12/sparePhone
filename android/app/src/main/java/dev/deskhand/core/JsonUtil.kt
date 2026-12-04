package dev.deskhand.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Small helpers over the kotlinx.serialization JsonElement tree. The project deliberately uses the
 * tree API (no @Serializable classes, so no compiler plugin) and maps to Kotlin classes by hand,
 * which also lets parsers report every problem in a skill instead of the first one.
 */
object J {
    val compact = Json { encodeDefaults = true }
    val pretty = Json { prettyPrint = true; encodeDefaults = true }

    fun parse(text: String): JsonElement = Json.parseToJsonElement(text)
    fun parseObject(text: String): JsonObject =
        parse(text) as? JsonObject ?: throw IllegalArgumentException("Expected a JSON object")

    fun str(el: JsonElement): String = compact.encodeToString(JsonElement.serializer(), el)
    fun prettyStr(el: JsonElement): String = pretty.encodeToString(JsonElement.serializer(), el)

    fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { it.first to of(it.second) }.filterValues { it != JsonNull })

    /** Builds an object but keeps explicit nulls. */
    fun objWithNulls(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { it.first to of(it.second) })

    /** Converts common Kotlin values into JSON. Unknown types are rendered with toString(). */
    fun of(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { it.key.toString() to of(it.value) })
        is Iterable<*> -> JsonArray(v.map { of(it) })
        is Array<*> -> JsonArray(v.map { of(it) })
        is Enum<*> -> JsonPrimitive(v.name.lowercase())
        else -> JsonPrimitive(v.toString())
    }
}

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.contentOrNull != null }?.contentOrNull
fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
fun JsonObject.int(key: String): Int? = long(key)?.toInt()
fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

/** The text content of a primitive, for strings and numbers alike; null for objects/arrays/null. */
fun JsonElement?.textOrNull(): String? = when (this) {
    is JsonPrimitive -> if (this is JsonNull) null else contentOrNull
    else -> null
}
