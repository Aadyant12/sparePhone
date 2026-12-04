package dev.deskhand.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** Server side of RFC 6455: text messages, ping/pong, close, fragmentation. No extensions. */
class WebSocket(private val input: InputStream, private val output: OutputStream, private val maxMessageBytes: Int = 1 shl 20) {
    private val writeLock = Mutex()

    @Volatile var isOpen = true
        private set

    private class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return buf
    }

    private fun readFrame(): Frame {
        val b0 = readByte()
        val b1 = readByte()
        val fin = (b0 and 0x80) != 0
        if ((b0 and 0x70) != 0) throw ProtocolException("reserved bits set")
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((readByte() shl 8) or readByte()).toLong()
        } else if (len == 127L) {
            len = 0
            repeat(8) { len = (len shl 8) or readByte().toLong() }
        }
        if (len > maxMessageBytes) throw ProtocolException("frame too large")
        if (!masked) throw ProtocolException("client frames must be masked")
        val mask = readFully(4)
        val payload = readFully(len.toInt())
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        return Frame(fin, opcode, payload)
    }

    class ProtocolException(msg: String) : Exception(msg)

    /** Next text (or binary, decoded as UTF-8) message, or null once the connection is closed. */
    suspend fun receive(): String? = withContext(Dispatchers.IO) {
        val msg = ByteArrayOutputStream()
        var inMessage = false
        try {
            while (isOpen) {
                val f = readFrame()
                when (f.opcode) {
                    OP_TEXT, OP_BINARY -> {
                        if (inMessage) throw ProtocolException("new message inside a fragmented one")
                        msg.write(f.payload)
                        if (f.fin) return@withContext msg.toString("UTF-8")
                        inMessage = true
                    }
                    OP_CONT -> {
                        if (!inMessage) throw ProtocolException("unexpected continuation")
                        msg.write(f.payload)
                        if (msg.size() > maxMessageBytes) throw ProtocolException("message too large")
                        if (f.fin) return@withContext msg.toString("UTF-8")
                    }
                    OP_PING -> sendFrame(OP_PONG, f.payload)
                    OP_PONG -> {}
                    OP_CLOSE -> {
                        runCatching { sendFrame(OP_CLOSE, f.payload.take(2).toByteArray()) }
                        isOpen = false
                        return@withContext null
                    }
                    else -> throw ProtocolException("unknown opcode ${f.opcode}")
                }
            }
            null
        } catch (e: Exception) {
            isOpen = false
            null
        }
    }

    private suspend fun sendFrame(opcode: Int, payload: ByteArray) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size < 65536 -> { header.write(126); header.write(payload.size shr 8); header.write(payload.size and 0xFF) }
                else -> { header.write(127); for (i in 7 downTo 0) header.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
            }
            output.write(header.toByteArray())
            output.write(payload)
            output.flush()
        }
    }

    suspend fun send(text: String) {
        if (!isOpen) throw EOFException("websocket closed")
        sendFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    suspend fun ping() {
        if (isOpen) sendFrame(OP_PING, ByteArray(0))
    }

    suspend fun close(code: Int = 1000) {
        if (!isOpen) return
        isOpen = false
        runCatching { sendFrame(OP_CLOSE, byteArrayOf((code shr 8).toByte(), (code and 0xFF).toByte())) }
    }

    companion object {
        const val OP_CONT = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun acceptKey(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray(Charsets.ISO_8859_1))
            return Base64.getEncoder().encodeToString(sha1)
        }
    }
}
