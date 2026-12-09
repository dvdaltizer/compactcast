package com.slowpixels.compactcast.model

import java.io.File
import java.util.concurrent.atomic.AtomicLong

private val writeSeq = AtomicLong()

/**
 * Writes [text] to [f] whole or not at all: into a unique ".tmp" beside it, then renamed over it, so a crash, a full
 * phone mid-write, or concurrent writers never leave half a file (or an empty one) where the old one was. A failed
 * write leaves no ".tmp" behind to eat the last free space. True when [f] now holds [text].
 */
fun writeWhole(f: File, text: String): Boolean {
    val tmp = File("${f.path}.${System.nanoTime()}.${writeSeq.incrementAndGet()}.tmp")
    return try {
        tmp.writeText(text)
        tmp.renameTo(f).also { if (!it) tmp.delete() }
    } catch (e: Exception) {
        tmp.delete()
        false
    }
}
