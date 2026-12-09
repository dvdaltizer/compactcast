package com.slowpixels.compactcast.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChapterScrubTest {
    @Test
    fun mapsFractionInsideChapterBounds() {
        assertEquals(120.0, chapterSeekTime(120.0, 420.0, 0f), 0.001)
        assertEquals(270.0, chapterSeekTime(120.0, 420.0, 0.5f), 0.001)
        // Let go at the very end: a moment before it, still in this chapter.
        assertEquals(419.0, chapterSeekTime(120.0, 420.0, 1f), 0.001)
    }

    @Test
    fun clampsOutOfRangeFractionsAndZeroLengthChapters() {
        assertEquals(120.0, chapterSeekTime(120.0, 420.0, -0.4f), 0.001)
        assertEquals(419.0, chapterSeekTime(120.0, 420.0, 1.8f), 0.001)
        // A chapter shorter than the margin lands at its start.
        assertEquals(120.0, chapterSeekTime(120.0, 120.5, 1f), 0.001)
        assertEquals(120.0, chapterSeekTime(120.0, 100.0, 0.5f), 0.001)
    }

    @Test
    fun mapsPointerAcrossActualBarSpanInsteadOfWholeRow() {
        // ChapterBar inset 30px from Row start with width 689px (excluding right-hand duration label).
        assertEquals(0f, scrubFraction(x = 30f, barLeft = 30f, barWidth = 689f), 0.001f)
        assertEquals(0f, scrubFraction(x = 5f, barLeft = 30f, barWidth = 689f), 0.001f)
        assertEquals(0.5f, scrubFraction(x = 374.5f, barLeft = 30f, barWidth = 689f), 0.001f)
        assertEquals(1f, scrubFraction(x = 719f, barLeft = 30f, barWidth = 689f), 0.001f)
        assertEquals(1f, scrubFraction(x = 850f, barLeft = 30f, barWidth = 689f), 0.001f)
    }

    @Test
    fun seekPinHoldsTargetUntilUiSeekVersionAndPositionCatchUp() {
        val pin = SeekPin(target = 148.0, expectedVersion = 6L, committedAtMs = 1_000L)

        // Frame 0 right after release: ui.collectAsState() has not delivered seekVersion 6 yet (still stale at 367 s).
        assertTrue(pin.isActive(uiSeekVersion = 5L, now = 367.0, nowMs = 1_016L))
        assertEquals(148.0, resolvePosition(now = 367.0, uiSeekVersion = 5L, pin = pin, nowMs = 1_016L), 0.001)

        // Even for a tiny 0.1 s drag, pin holds across the stale-version frame.
        val tinyPin = SeekPin(target = 148.1, expectedVersion = 6L, committedAtMs = 1_000L)
        assertEquals(148.1, resolvePosition(now = 148.0, uiSeekVersion = 5L, pin = tinyPin, nowMs = 1_016L), 0.001)

        // Frame 1: ui delivers seekVersion 6 and smooth position catches up -> pin releases immediately.
        assertFalse(pin.isActive(uiSeekVersion = 6L, now = 148.05, nowMs = 1_032L))
        assertEquals(148.05, resolvePosition(now = 148.05, uiSeekVersion = 6L, pin = pin, nowMs = 1_032L), 0.001)

        // A newer seek (seekVersion 7) immediately supersedes the pin even if far from old target.
        assertFalse(pin.isActive(uiSeekVersion = 7L, now = 178.0, nowMs = 1_050L))
        assertEquals(178.0, resolvePosition(now = 178.0, uiSeekVersion = 7L, pin = pin, nowMs = 1_050L), 0.001)

        // Timeout cleanly releases if ui somehow never caught up.
        assertFalse(pin.isActive(uiSeekVersion = 5L, now = 367.0, nowMs = 1_500L))
    }
}
