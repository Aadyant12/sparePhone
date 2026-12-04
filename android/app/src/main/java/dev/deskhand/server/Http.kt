package dev.deskhand.server

import dev.deskhand.core.J
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.net.URLDecoder

class HttpError(val status: Int, message: String) : Exception(message)

class Request(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower-case. */
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: String,
) {
    var pathParams: Map<String, String> = emptyMap()
        internal set

    fun header(name: String): String? = headers[name.lowercase()]

    val bearer: String?
        get() = header("authorization")?.let { h ->
            if (h.startsWith("Bearer ", ignoreCase = true)) h.substring(7).trim() else null
        }

    fun text(): String = body.toString(Charsets.UTF_8)

    fun json(): JsonObject = try {
        if (body.isEmpty()) JsonObject(emptyMap()) else J.parseObject(text())
    } catch (e: Exception) {
        throw HttpError(400, "Body must be a JSON object: ${e.message}")
    }

    fun param(name: String): String = pathParams[name] ?: throw HttpError(400, "missing path parameter $name")

    companion object {
        fun parseQuery(q: String?): Map<String, String> {
            if (q.isNullOrEmpty()) return emptyMap()
            return q.split('&').filter { it.isNotEmpty() }.associate { kv ->
                val i = kv.indexOf('=')
                val k = if (i < 0) kv else kv.substring(0, i)
                val v = if (i < 0) "" else kv.substring(i + 1)
                URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
            }
        }
    }
}

/** Writes an open-ended response body (Server-Sent Events). */
interface StreamWriter {
    suspend fun write(text: String)
}

sealed class Response {
    abstract val status: Int
    abstract val headers: Map<String, String>

    class Fixed(
        override val status: Int,
        val contentType: String,
        val body: ByteArray,
        override val headers: Map<String, String> = emptyMap(),
    ) : Response()

    /** Body of unknown length; the connection closes when [writer] returns. */
    class Stream(
        override val status: Int,
        val contentType: String,
        override val headers: Map<String, String> = emptyMap(),
        val writer: suspend (StreamWriter) -> Unit,
    ) : Response()

    /** Switches the connection to the WebSocket protocol and hands it to [handler]. */
    class Upgrade(val handler: suspend (WebSocket) -> Unit) : Response() {
        override val status: Int get() = 101
        override val headers: Map<String, String> get() = emptyMap()
    }

    fun withHeaders(extra: Map<String, String>): Response = when (this) {
        is Fixed -> Fixed(status, contentType, body, headers + extra)
        is Stream -> Stream(status, contentType, headers + extra, writer)
        is Upgrade -> this
    }

    companion object {
        fun json(el: JsonElement, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            Fixed(status, "application/json; charset=utf-8", J.str(el).toByteArray(Charsets.UTF_8), headers)

        fun text(s: String, status: Int = 200, contentType: String = "text/plain; charset=utf-8") =
            Fixed(status, contentType, s.toByteArray(Charsets.UTF_8))

        fun bytes(b: ByteArray, contentType: String, headers: Map<String, String> = emptyMap()) = Fixed(200, contentType, b, headers)

        fun error(status: Int, message: String) = json(J.obj("error" to message), status)

        fun empty(status: Int, headers: Map<String, String> = emptyMap()) = Fixed(status, "text/plain", ByteArray(0), headers)
    }
}

typealias Handler = suspend (Request) -> Response

/** Method + path-pattern routing. Patterns use {name} segments and an optional trailing /{rest...}. */
class Router {
    private class Route(val method: String, val parts: List<String>, val handler: Handler)

    private val routes = mutableListOf<Route>()

    fun add(method: String, pattern: String, handler: Handler) {
        routes += Route(method, pattern.trim('/').split('/').filter { it.isNotEmpty() }, handler)
    }

    fun get(p: String, h: Handler) = add("GET", p, h)
    fun post(p: String, h: Handler) = add("POST", p, h)
    fun put(p: String, h: Handler) = add("PUT", p, h)
    fun delete(p: String, h: Handler) = add("DELETE", p, h)

    private fun matchParts(parts: List<String>, segs: List<String>): Map<String, String>? {
        val out = HashMap<String, String>()
        for ((i, p) in parts.withIndex()) {
            if (p.startsWith("{") && p.endsWith("...}")) {
                out[p.substring(1, p.length - 4)] = segs.drop(i).joinToString("/")
                return out
            }
            val s = segs.getOrNull(i) ?: return null
            if (p.startsWith("{") && p.endsWith("}")) out[p.substring(1, p.length - 1)] = s
            else if (p != s) return null
        }
        return if (segs.size == parts.size) out else null
    }

    /** Returns the handler and path params, a 405 marker when only the method differs, or null for 404. */
    fun match(method: String, path: String): Pair<Handler, Map<String, String>>? {
        val segs = path.trim('/').split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it, "UTF-8") }
        var methodMismatch = false
        for (r in routes) {
            val params = matchParts(r.parts, segs) ?: continue
            if (r.method == method || (method == "HEAD" && r.method == "GET")) return r.handler to params
            methodMismatch = true
        }
        if (methodMismatch) {
            val h: Handler = { _ -> Response.error(405, "method not allowed") }
            return h to emptyMap()
        }
        return null
    }
}
