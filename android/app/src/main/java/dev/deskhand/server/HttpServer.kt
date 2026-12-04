package dev.deskhand.server

import dev.deskhand.core.J
import dev.deskhand.core.Log
import dev.deskhand.service.NotFoundException
import dev.deskhand.skills.BridgeUnavailableException
import dev.deskhand.skills.SkillFormatException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * A small HTTP/1.1 server on java.net sockets (no dependency): keep-alive, Content-Length and
 * chunked request bodies, `Expect: 100-continue`, streaming (SSE) responses and WebSocket upgrades.
 * One coroutine per connection on Dispatchers.IO; handlers are suspend functions.
 */
class HttpServer(
    private val port: Int,
    private val router: Router,
    private val scope: CoroutineScope,
    private val bindHost: String = "0.0.0.0",
    private val maxBodyBytes: Int = 8 * 1024 * 1024,
    private val idleTimeoutMs: Int = 30_000,
) {
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null

    val boundPort: Int get() = server?.localPort ?: -1

    fun start() {
        if (server != null) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName(bindHost), port), 64)
        server = ss
        Log.i("HTTP server listening on $bindHost:${ss.localPort}")
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val s = try {
                    ss.accept()
                } catch (e: IOException) {
                    if (!isActive || ss.isClosed) break
                    Log.w("accept failed: ${e.message}")
                    continue
                }
                launch(Dispatchers.IO) { handleConnection(s) }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { server?.close() }
        server = null
    }

    private class Head(val method: String, val target: String, val version: String, val headers: Map<String, String>)

    private fun readLine(input: InputStream, limit: Int): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else throw EOFException("unexpected end of stream")
            if (b == '\n'.code) break
            buf.write(b)
            if (buf.size() > limit) throw HttpError(431, "header line too long")
        }
        val s = buf.toString("ISO-8859-1")
        return if (s.endsWith("\r")) s.dropLast(1) else s
    }

    private fun readHead(input: InputStream): Head? {
        var line = readLine(input, 8192) ?: return null
        while (line.isEmpty()) line = readLine(input, 8192) ?: return null // tolerate stray CRLF between requests
        val parts = line.split(' ')
        if (parts.size != 3) throw HttpError(400, "bad request line")
        val headers = LinkedHashMap<String, String>()
        var total = 0
        while (true) {
            val h = readLine(input, 8192) ?: throw EOFException("headers truncated")
            if (h.isEmpty()) break
            total += h.length
            if (total > 32_768) throw HttpError(431, "headers too large")
            val i = h.indexOf(':')
            if (i <= 0) continue
            val k = h.substring(0, i).trim().lowercase()
            val v = h.substring(i + 1).trim()
            headers[k] = headers[k]?.let { "$it, $v" } ?: v
        }
        return Head(parts[0].uppercase(), parts[1], parts[2], headers)
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw EOFException("body truncated")
            off += r
        }
        return out
    }

    private fun readBody(input: InputStream, head: Head): ByteArray {
        val te = head.headers["transfer-encoding"]
        if (te != null && te.lowercase().contains("chunked")) {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input, 1024) ?: throw EOFException("chunk size missing")
                val size = sizeLine.substringBefore(';').trim().toInt(16)
                if (size == 0) {
                    while (true) { val trailer = readLine(input, 8192) ?: break; if (trailer.isEmpty()) break }
                    break
                }
                if (out.size() + size > maxBodyBytes) throw HttpError(413, "body too large")
                out.write(readExactly(input, size))
                readLine(input, 16) // CRLF after the chunk
            }
            return out.toByteArray()
        }
        val len = head.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
        if (len < 0) throw HttpError(400, "bad content-length")
        if (len > maxBodyBytes) throw HttpError(413, "body too large")
        return if (len == 0L) ByteArray(0) else readExactly(input, len.toInt())
    }

    private suspend fun handleConnection(socket: Socket) {
        val remote = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
        try {
            socket.soTimeout = idleTimeoutMs
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()
            while (true) {
                val head = try {
                    withContext(Dispatchers.IO) { readHead(input) }
                } catch (e: SocketTimeoutException) {
                    null
                } catch (e: HttpError) {
                    writeFixed(output, Response.error(e.status, e.message ?: "bad request") as Response.Fixed, false, "GET")
                    null
                } ?: break

                if (head.headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                }
                val body = try {
                    withContext(Dispatchers.IO) { readBody(input, head) }
                } catch (e: HttpError) {
                    writeFixed(output, Response.error(e.status, e.message ?: "bad body") as Response.Fixed, false, head.method)
                    break
                }
                val path = head.target.substringBefore('?')
                val query = Request.parseQuery(head.target.substringAfter('?', ""))
                val req = Request(head.method, path, query, head.headers, body, remote)
                val keepAlive = when {
                    head.headers["connection"]?.lowercase()?.contains("close") == true -> false
                    head.version == "HTTP/1.0" -> head.headers["connection"]?.lowercase()?.contains("keep-alive") == true
                    else -> true
                }
                val resp = dispatch(req)
                when (resp) {
                    is Response.Fixed -> {
                        writeFixed(output, resp, keepAlive, head.method)
                        if (!keepAlive) break
                    }
                    is Response.Stream -> {
                        writeStream(socket, output, resp)
                        break
                    }
                    is Response.Upgrade -> {
                        upgrade(socket, input, output, req, resp)
                        break
                    }
                }
            }
        } catch (e: SocketException) {
            // client went away
        } catch (e: EOFException) {
            // client went away mid-request
        } catch (e: kotlinx.coroutines.CancellationException) {
            // server stopping
        } catch (e: Exception) {
            Log.w("connection from $remote failed: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private suspend fun dispatch(req: Request): Response {
        val m = router.match(req.method, req.path) ?: return Response.error(404, "no route for ${req.method} ${req.path}")
        req.pathParams = m.second
        return try {
            m.first(req)
        } catch (e: HttpError) {
            Response.error(e.status, e.message ?: "error")
        } catch (e: NotFoundException) {
            Response.error(404, e.message ?: "not found")
        } catch (e: BridgeUnavailableException) {
            Response.error(503, e.message ?: "accessibility service unavailable")
        } catch (e: SkillFormatException) {
            Response.json(J.obj("error" to "invalid skill", "problems" to JsonArray(e.problems.map { JsonPrimitive(it) })), 400)
        } catch (e: IllegalArgumentException) {
            Response.error(400, e.message ?: "bad request")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("handler ${req.method} ${req.path} failed", e)
            Response.error(500, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun statusLine(status: Int) = "HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n"

    private suspend fun writeFixed(out: OutputStream, r: Response.Fixed, keepAlive: Boolean, method: String) = withContext(Dispatchers.IO) {
        val sb = StringBuilder(statusLine(r.status))
        sb.append("Content-Type: ").append(r.contentType).append("\r\n")
        sb.append("Content-Length: ").append(r.body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        r.headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (method != "HEAD") out.write(r.body)
        out.flush()
    }

    private suspend fun writeStream(socket: Socket, out: OutputStream, r: Response.Stream) {
        withContext(Dispatchers.IO) {
            val sb = StringBuilder(statusLine(r.status))
            sb.append("Content-Type: ").append(r.contentType).append("\r\n")
            sb.append("Cache-Control: no-cache\r\n")
            sb.append("Connection: close\r\n")
            sb.append("X-Accel-Buffering: no\r\n")
            r.headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }
        val writer = object : StreamWriter {
            override suspend fun write(text: String) = withContext(Dispatchers.IO) {
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
        try {
            r.writer(writer)
        } finally {
            runCatching { socket.shutdownOutput() }
        }
    }

    private suspend fun upgrade(socket: Socket, input: InputStream, out: OutputStream, req: Request, r: Response.Upgrade) {
        val key = req.header("sec-websocket-key")
        val isWs = req.header("upgrade")?.equals("websocket", ignoreCase = true) == true && key != null
        if (!isWs) {
            writeFixed(out, Response.error(400, "expected a WebSocket upgrade") as Response.Fixed, false, req.method)
            return
        }
        withContext(Dispatchers.IO) {
            val resp = statusLine(101) +
                "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${WebSocket.acceptKey(key!!)}\r\n\r\n"
            out.write(resp.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
        socket.soTimeout = 75_000 // the laptop agent sends stats every 2 s; silence means the peer is gone
        val ws = WebSocket(input, out)
        try {
            r.handler(ws)
        } finally {
            ws.close()
        }
    }

    companion object {
        private val REASONS = mapOf(
            100 to "Continue", 101 to "Switching Protocols", 200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content",
            301 to "Moved Permanently", 302 to "Found", 304 to "Not Modified",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
            409 to "Conflict", 413 to "Payload Too Large", 415 to "Unsupported Media Type", 429 to "Too Many Requests",
            431 to "Request Header Fields Too Large", 500 to "Internal Server Error", 503 to "Service Unavailable",
        )
    }
}
