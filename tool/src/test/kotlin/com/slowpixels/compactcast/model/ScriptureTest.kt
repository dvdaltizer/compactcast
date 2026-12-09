package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** Scripture passage grouping, range formatting, and skipped-verse recovery. */
class ScriptureTest {
    @Test fun consecutiveSkippedVersesStillMergeCleanly() {
        val refs = listOf(
            ScriptureRef(0.0, 5.0, "Acts 27:4", translation = "ESV"),
            ScriptureRef(6.0, 11.0, "Acts 27:6", translation = "ESV"),
            ScriptureRef(12.0, 17.0, "Acts 27:8", translation = "ESV"),
        )
        val filled = Scripture.fillSkippedVerses(refs, emptyList())
        assertEquals(listOf("Acts 27:4", "Acts 27:5–6", "Acts 27:7–8"), filled.map { it.reference })
    }

    @Test fun consecutiveSkippedVersesWithPauseInsertMissingEntries() {
        val refs = listOf(
            ScriptureRef(0.0, 5.0, "Acts 27:4", translation = "ESV"),
            ScriptureRef(6.0, 11.0, "Acts 27:6", translation = "ESV"),
            ScriptureRef(20.0, 25.0, "Acts 27:8", translation = "ESV"),
        )
        val filled = Scripture.fillSkippedVerses(refs, emptyList())
        assertEquals(listOf("Acts 27:4", "Acts 27:5–6", "Acts 27:7", "Acts 27:8"), filled.map { it.reference })
        assertEquals(11.0, filled[2].start, 0.0)
        assertEquals(20.0, filled[2].end, 0.0)
    }

    @Test fun rangeFormatsMonotonicAndNonMonotonicJumps() {
        assertEquals("Acts 28:1–6", Scripture.range("Acts 28:1", "Acts 28:6"))
        assertEquals("Acts 28:1–6", Scripture.range("Acts 28:6", "Acts 28:1"))
        assertEquals("Acts 28:1–6", Scripture.range("Acts 28:5–6", "Acts 28:1–2"))
        assertEquals("Acts 27:44–28:2", Scripture.range("Acts 27:44", "Acts 28:2"))
        assertEquals("Acts 27:44–28:2", Scripture.range("Acts 28:2", "Acts 27:44"))
        assertEquals("Acts 28:1 – Romans 1:1", Scripture.range("Acts 28:1", "Romans 1:1"))
        // Huge AI numbers never crash.
        assertEquals("Acts 28:9999999999999999999 – Acts 28:1", Scripture.range("Acts 28:9999999999999999999", "Acts 28:1"))
    }

    @Test fun passagesSpanMinToMaxAcrossNonMonotonicVerses() {
        val returning = listOf(
            ScriptureRef(0.0, 4.0, "Acts 28:1", translation = "ESV"),
            ScriptureRef(5.0, 9.0, "Acts 28:2", translation = "ESV"),
            ScriptureRef(10.0, 14.0, "Acts 28:1", translation = "ESV"),
        )
        assertEquals("Acts 28:1–2", Scripture.passages(returning).single().reference)

        val reversed = listOf(
            ScriptureRef(0.0, 4.0, "Acts 28:6", translation = "ESV"),
            ScriptureRef(5.0, 9.0, "Acts 28:1", translation = "ESV"),
        )
        assertEquals("Acts 28:1–6", Scripture.passages(reversed).single().reference)
    }
}
