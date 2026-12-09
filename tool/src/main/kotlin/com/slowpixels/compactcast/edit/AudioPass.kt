package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.model.Span
import kotlin.math.max
import kotlin.math.min

/**
 * Pauses in the sound, from loudness measured every 20 ms. On the Kompakt this was also its on-phone transcription
 * (Vosk); Light's build refuses Vosk, so on the Light Phone only the pause rules remain, for Groq's re-encoded audio.
 */
object AudioPass {
    /** The pause threshold, relative to the file's own noise floor (same rule as the Mac app). */
    fun threshold(db: FloatArray): Float {
        if (db.size < 50) return -60f
        val sorted = db.sortedArray()
        return min(-35f, max(-60f, sorted[sorted.size / 10] + 12))
    }

    /** Pauses of at least [minimum] seconds, with times shifted by [offset]. */
    fun silences(db: FloatArray, offset: Double, threshold: Float, minimum: Double = 0.3): List<Span> {
        val minWindows = (minimum / 0.02).toInt()
        val out = mutableListOf<Span>()
        var runStart = -1
        for ((i, v) in db.withIndex()) {
            if (v < threshold) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                if (i - runStart >= minWindows) out += Span(offset + runStart * 0.02, offset + i * 0.02)
                runStart = -1
            }
        }
        if (runStart >= 0 && db.size - runStart >= minWindows) out += Span(offset + runStart * 0.02, offset + db.size * 0.02)
        return out
    }
}
