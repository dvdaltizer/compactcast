package com.slowpixels.compactcast.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Playback fixes: chapter-end PCM trimming against cuts, and holder speed re-anchoring. */
class PlaybackFixTest {
    private val rate = 44_100

    @Test fun stopAtTrimsBufferRightAtStopPoint() {
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = 10.25)
        assertEquals(rate / 4, d.untilFrame)
        assertNull(d.cut)
        assertEquals(10.25, d.stopAt!!, 1e-9)
    }

    @Test fun stopAtWinsWhenCutStartsAtExactChapterBoundary() {
        val ad = Engine.Cut("ad", 10.5, 20.0)
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = rate, rate = rate, cuts = listOf(ad), stopAt = 10.5)
        assertEquals(rate / 2, d.untilFrame)
        assertNull(d.cut)
        assertEquals(10.5, d.stopAt!!, 1e-9)
    }

    @Test fun earlierCutRunsBeforeLaterStopAt() {
        val ad = Engine.Cut("ad", 10.2, 20.0)
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = rate, rate = rate, cuts = listOf(ad), stopAt = 10.5)
        assertEquals((0.2 * rate).toInt(), d.untilFrame)
        assertEquals(ad, d.cut)
        assertNull(d.stopAt)
    }

    @Test fun tinyPtsGapBeforeBufferTriggersStopWithoutEmittingPastIt() {
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = 1024, rate = rate, cuts = emptyList(), stopAt = 9.999)
        assertEquals(0, d.untilFrame)
        assertNull(d.cut)
        assertEquals(9.999, d.stopAt!!, 1e-9)
    }

    @Test fun pastStopAtOrDroppedPrefixDoesNotRetrigger() {
        val afterSeek = Engine.decideWindow(start = 200.0, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = 100.0)
        assertEquals(rate, afterSeek.untilFrame)
        assertNull(afterSeek.stopAt)

        val inDroppedPrefix = Engine.decideWindow(start = 10.0, from = rate / 2, frames = rate, rate = rate, cuts = emptyList(), stopAt = 10.2)
        assertEquals(rate, inDroppedPrefix.untilFrame)
        assertNull(inDroppedPrefix.stopAt)
    }

    @Test fun speedChangeReAnchorMatchesActualProgress() {
        // 4 s at 1.0x from 100 s -> 104 s, then switch to 2.5x and play 0.5 s -> 105.25 s (no >4 s error).
        val atSwitch = Holder.expectedPosition(synced = 100.0, syncedAt = 0L, now = 4_000L, playing = true, speed = 1.0f)
        assertEquals(104.0, atSwitch, 1e-9)
        val afterSwitch = Holder.expectedPosition(synced = atSwitch, syncedAt = 4_000L, now = 4_500L, playing = true, speed = 2.5f)
        assertEquals(105.25, afterSwitch, 1e-9)
    }

    @Test fun pausedOrBackwardClockDoesNotDriftExpectedPosition() {
        assertEquals(50.0, Holder.expectedPosition(synced = 50.0, syncedAt = 1_000L, now = 9_000L, playing = false, speed = 2.0f), 1e-9)
        assertEquals(50.0, Holder.expectedPosition(synced = 50.0, syncedAt = 5_000L, now = 4_000L, playing = true, speed = 2.0f), 1e-9)
    }

    @Test fun holderIgnoresAsyncIpcLagRightAfterSeek() {
        assertFalse(Holder.shouldIgnoreJumpCheck(lastSeekSentAt = 0L, nowMs = 5_000L))
        assertTrue(Holder.shouldIgnoreJumpCheck(lastSeekSentAt = 5_000L, nowMs = 5_000L))
        assertTrue(Holder.shouldIgnoreJumpCheck(lastSeekSentAt = 5_000L, nowMs = 6_999L))
        assertFalse(Holder.shouldIgnoreJumpCheck(lastSeekSentAt = 5_000L, nowMs = 7_000L))
    }

    @Test fun engineHeadProgressGuardsStalePreFlushJumpAndLazyReset() {
        // Stale pre-flush playbackHeadPosition far past newly written frames re-anchors instead of jumping forward.
        val stale = Engine.computePlayedFrames(head = 500_000L, headBase = 0L, written = 1_152L, resetPending = true)
        assertEquals(0L, stale.played)
        assertEquals(500_000L, stale.headBase)
        assertTrue(stale.resetPending)

        // Lazy HAL reset dropping playbackHeadPosition to 0 after play() re-anchors instead of freezing.
        val lazyReset = Engine.computePlayedFrames(head = 0L, headBase = 500_000L, written = 4_608L, resetPending = true)
        assertEquals(0L, lazyReset.played)
        assertEquals(0L, lazyReset.headBase)
        assertTrue(lazyReset.resetPending)

        // Normal advance inside newly written frames settles resetPending and tracks accurately.
        val normal = Engine.computePlayedFrames(head = 2_048L, headBase = 0L, written = 4_608L, resetPending = true)
        assertEquals(2_048L, normal.played)
        assertEquals(0L, normal.headBase)
        assertFalse(normal.resetPending)

        // Genuine 32-bit unsigned wraparound still advances cleanly.
        val wrapped = Engine.computePlayedFrames(head = 100L, headBase = 0xFFFF_FF00L, written = 1_000L, resetPending = false)
        assertEquals(356L, wrapped.played)
        assertFalse(wrapped.resetPending)
    }
}
