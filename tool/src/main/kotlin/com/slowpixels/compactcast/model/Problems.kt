package com.slowpixels.compactcast.model

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What went wrong lately, kept on the phone and in the system log: crashes, failed downloads and playback errors.
 * Nothing leaves the phone. Tokens, email addresses and web addresses are scrubbed on the way in, so the log never
 * carries the shows someone listens to.
 */
object Problems {
    private const val KEEP = 80
    private var file: File? = null
    private val lines = ArrayDeque<String>()

    /** Loads the saved problems and records any crash from now on (then lets Android close the app as usual). */
    fun install(dir: File) {
        if (file != null) return
        val f = File(dir, "problems.log")
        file = f
        synchronized(lines) { runCatching { f.readLines() }.getOrNull()?.takeLast(KEEP)?.let { lines.addAll(it) } }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { note("Crash", e, frames = 10) }
            previous?.uncaughtException(t, e)
        }
    }

    /** Adds one problem: [what] happened, with [e]'s type and message and where in Clearcast's own code. */
    fun note(what: String, e: Throwable? = null, frames: Int = 3) {
        val f = file ?: return
        val entry = buildList {
            add(STAMP.get()!!.format(Date()) + " " + what + (e?.let { ": " + describe(it) } ?: ""))
            if (e != null) {
                addAll(trace(e, frames))
                var cause = e.cause
                var depth = 0
                while (cause != null && cause !== e && depth++ < 2) {
                    add("  caused by " + describe(cause))
                    cause = cause.cause
                }
            }
        }.map { scrub(it) }
        // Also in the system log, for a phone on a USB cable (already scrubbed).
        runCatching { android.util.Log.w("Clearcast", entry.joinToString("\n")) }
        synchronized(lines) {
            lines.addAll(entry)
            while (lines.size > KEEP) lines.removeFirst()
            // A trimmed trace shouldn't start the list.
            while (lines.firstOrNull()?.startsWith("  ") == true) lines.removeFirst()
            runCatching { f.writeText(lines.joinToString("\n")) }
        }
    }

    /** How many problems are waiting to be reported. */
    fun count(): Int = synchronized(lines) { lines.count { !it.startsWith("  ") } }

    fun lines(): List<String> = synchronized(lines) { lines.toList() }

    /** After a report is sent: it's been told, so it isn't sent again. */
    fun clear() = synchronized(lines) {
        lines.clear()
        runCatching { file?.delete() }
        Unit
    }

    private fun describe(e: Throwable): String {
        val name = e.toString().substringBefore(':').substringAfterLast('.')
        val code = (e as? androidx.media3.common.PlaybackException)?.errorCodeName
        // A JSON error quotes the text it choked on, which can hold show or episode names: never sent (review 4.3).
        val message = e.message?.substringBefore("\nJSON input:")?.substringBefore("JSON input:")?.take(300)
        return listOfNotNull(name, code, message).joinToString(" · ")
    }

    /**
     * Where it happened: for a crash, the first lines of the trace and the first in Clearcast's own code;
     * otherwise just Clearcast's own lines, if any.
     */
    private fun trace(e: Throwable, n: Int): List<String> {
        val all = e.stackTrace
        val ours = all.filter { it.className.startsWith("com.slowpixels.compactcast") }
        val pick = if (n <= 3 && ours.isNotEmpty()) ours.take(n) else (all.take(n) + ours.take(n)).distinct()
        return pick
            .map { "  at " + it.className.removePrefix("com.slowpixels.compactcast.") + "." + it.methodName + "(" + it.fileName + ":" + it.lineNumber + ")" }
    }

    /** Hides anything private: anything shaped like a key or token, email addresses, and web addresses. */
    fun scrub(text: String): String {
        var t = text
        t = WEB.replace(t, "[web address]")
        t = EMAIL.replace(t, "[email]")
        t = BEARER.replace(t, "Bearer [hidden]")
        // Tokens are long runs of letters and digits; long all-capital names (error codes) are kept.
        t = TOKEN.replace(t) { m -> if (m.value.any(Char::isDigit) && m.value.any(Char::isLetter)) "[hidden]" else m.value }
        return t
    }

    private val WEB = Regex("""(?i)\b(?:https?|wss?)://[^\s"'<>)]+""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val BEARER = Regex("""(?i)\bbearer\s+\S+""")
    private val TOKEN = Regex("""[A-Za-z0-9_\-]{24,}""")
    private val STAMP = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    }
}
