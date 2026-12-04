package dev.deskhand.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZoneId

/**
 * Logging that works on the phone (android.util.Log, tag "Deskhand") and in JVM unit tests (stderr).
 * App.onCreate installs the Android sink. Read on device with: adb logcat -s Deskhand:*
 */
object Log {
    interface Sink { fun log(level: Char, msg: String, t: Throwable?) }

    @Volatile var sink: Sink = object : Sink {
        override fun log(level: Char, msg: String, t: Throwable?) {
            System.err.println("[$level] $msg")
            t?.printStackTrace()
        }
    }

    fun d(msg: String) = sink.log('D', msg, null)
    fun i(msg: String) = sink.log('I', msg, null)
    fun w(msg: String, t: Throwable? = null) = sink.log('W', msg, t)
    fun e(msg: String, t: Throwable? = null) = sink.log('E', msg, t)
}

/** Injectable clock so the scheduler, runner and tests agree on time. */
interface Clock {
    fun now(): Long
    fun zone(): ZoneId

    object System : Clock {
        override fun now(): Long = java.lang.System.currentTimeMillis()
        override fun zone(): ZoneId = ZoneId.systemDefault()
    }
}

object Ids {
    private val rng = SecureRandom()
    private const val ALPHABET = "abcdefghijkmnopqrstuvwxyz23456789" // no l/1/0 to keep tokens readable

    /** Random token from a readable alphabet. 32 chars ≈ 160 bits. */
    fun token(length: Int = 32): String {
        val sb = StringBuilder(length)
        repeat(length) { sb.append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
        return sb.toString()
    }

    /** Short, sortable-enough id for runs, traces, approvals: time prefix + random suffix. */
    fun newId(prefix: String): String = prefix + "_" + java.lang.Long.toString(java.lang.System.currentTimeMillis(), 36) + token(6)

    /** Constant-time comparison for secrets. */
    fun secretEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun slug(s: String, maxLen: Int = 40): String {
        val out = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        return out.take(maxLen).trim('-').ifEmpty { "skill" }
    }
}
