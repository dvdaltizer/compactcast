package com.slowpixels.compactcast.play

import com.thelightphone.sdk.audio.LightPlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The end of an episode, cuts that go nowhere, cuts playback is already inside, and Light's lock-screen player:
 * its silence running out, and its answers to CompactCast's own commands not read as the listener's.
 */
class PlaybackEdgeTest {
    private val rate = 44_100

    // region Cuts in the engine

    @Test fun zeroLengthCutIsPassedOver() {
        // Jumped, it went to where it was, and the same cut was found again at once: forever.
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = rate, rate = rate, cuts = listOf(Engine.Cut("x", 10.5, 10.5)), stopAt = null)
        assertEquals(rate, d.untilFrame)
        assertNull(d.cut)
    }

    @Test fun invertedCutIsPassedOver() {
        // A switched-off last chapter with no known length ended at 0:00: jumped, playback went back to the start.
        val d = Engine.decideWindow(start = 1200.0, from = 0, frames = rate, rate = rate, cuts = listOf(Engine.Cut("chapter-9", 1200.5, 0.0)), stopAt = null)
        assertEquals(rate, d.untilFrame)
        assertNull(d.cut)
    }

    @Test fun realCutAfterABadOneStillRuns() {
        val bad = Engine.Cut("bad", 10.1, 10.1)
        val ad = Engine.Cut("ad", 10.4, 40.0)
        val d = Engine.decideWindow(start = 10.0, from = 0, frames = rate, rate = rate, cuts = listOf(bad, ad), stopAt = null)
        assertEquals(ad, d.cut)
        assertEquals((0.4 * rate).toInt(), d.untilFrame)
    }

    @Test fun cutPlaybackIsAlreadyInsideIsJumpedAtOnce() {
        // An edit finished while playing (or paused) inside a sponsor read: out of it, with nothing more of it played.
        val ad = Engine.Cut("ad", 100.0, 160.0)
        val d = Engine.decideWindow(start = 130.0, from = 0, frames = rate, rate = rate, cuts = listOf(ad), stopAt = null)
        assertEquals(ad, d.cut)
        assertEquals(0, d.untilFrame)
    }

    @Test fun landingJustPastACutsEndDoesNotJumpItAgain() {
        // After the jump the decoder starts a hair before the cut's end (a frame's rounding): not inside it.
        val ad = Engine.Cut("ad", 100.0, 160.0)
        val start = 159.99
        val from = ((160.0 - start) * rate).toLong().toInt()
        val d = Engine.decideWindow(start = start, from = from, frames = rate, rate = rate, cuts = listOf(ad), stopAt = null)
        assertNull(d.cut)
        assertEquals(rate, d.untilFrame)
    }

    @Test fun everyJumpMovesPlaybackOn() {
        // Whatever the cuts, a jump never lands where it is or behind it.
        val cuts = listOf(Engine.Cut("a", 5.0, 5.0), Engine.Cut("b", 6.0, 2.0), Engine.Cut("c", 3.0, 10.2), Engine.Cut("d", 10.2, 10.2005))
        var t = 0.0
        var jumps = 0
        while (t < 20.0 && jumps < 100) {
            val d = Engine.decideWindow(start = t, from = 0, frames = rate / 10, rate = rate, cuts = cuts, stopAt = null)
            val cut = d.cut
            if (cut == null) { t += 0.1; continue }
            assertTrue("jump from $t to ${cut.end}", cut.end > t)
            t = cut.end
            jumps++
        }
        assertTrue(jumps < 100)
    }

    @Test fun engineCutsDropBadOnesAndJoinTheRest() {
        val cuts = PlayerHub.engineCuts(listOf(
            Engine.Cut("chapter-9", 1200.0, 0.0),
            Engine.Cut("zero", 50.0, 50.0),
            Engine.Cut("ad", 100.0, 130.0),
            Engine.Cut("ad2", 130.03, 160.0),
            Engine.Cut("song", 10.0, 20.0),
        ))
        assertEquals(listOf(Engine.Cut("song", 10.0, 20.0), Engine.Cut("ad", 100.0, 160.0)), cuts)
    }

    // endregion

    // region The end of the recording

    @Test fun lazyHeadResetCountsFromZeroAgain() {
        // The head read stale before play(), then restarted from 0 and moved on 2,000 frames before it was read: those
        // 2,000 played. Re-anchoring on 2,000 lost them, and the end waited for them forever.
        val r = Engine.computePlayedFrames(head = 2_000L, headBase = 500_000L, written = 4_608L, resetPending = true)
        assertEquals(2_000L, r.played)
        assertEquals(0L, r.headBase)
        assertFalse(r.resetPending)
        // Later readings go on from there.
        val next = Engine.computePlayedFrames(head = 4_000L, headBase = r.headBase, written = 4_608L, resetPending = r.resetPending)
        assertEquals(4_000L, next.played)
    }

    @Test fun headTooLargeToHaveRestartedStillReAnchors() {
        val r = Engine.computePlayedFrames(head = 300_000L, headBase = 500_000L, written = 4_608L, resetPending = true)
        assertEquals(0L, r.played)
        assertEquals(300_000L, r.headBase)
        assertTrue(r.resetPending)
    }

    @Test fun playedIsNeverMoreThanABufferBehind() {
        // A head that lost count can't hold the end back by more than what the track could hold.
        assertEquals(90_000L, Engine.boundedPlayed(played = 1_000L, written = 100_000L, capacity = 10_000L))
        assertEquals(95_000L, Engine.boundedPlayed(played = 95_000L, written = 100_000L, capacity = 10_000L))
        // Less written than a buffer: the head as read.
        assertEquals(1_000L, Engine.boundedPlayed(played = 1_000L, written = 5_000L, capacity = 10_000L))
        assertEquals(5_000L, Engine.boundedPlayed(played = 9_000L, written = 5_000L, capacity = 10_000L))
    }

    @Test fun afterStopTheRestIsTimedByTheClock() {
        // 0.25 s left at 1×, 0.125 s at 2×.
        assertEquals(250_000_000L, Engine.drainNanos(played = 0L, written = rate / 4L, rate = rate, speed = 1f))
        assertEquals(125_000_000L, Engine.drainNanos(played = 0L, written = rate / 4L, rate = rate, speed = 2f))
        assertEquals(0L, Engine.drainNanos(played = 9L, written = 5L, rate = rate, speed = 1f))
        // Half way through at 1×, then all of it (never more than was written).
        assertEquals(rate / 8L + 100L, Engine.drainedFrames(from = 100L, elapsedNs = 125_000_000L, rate = rate, speed = 1f, written = rate.toLong()))
        assertEquals(1_000L, Engine.drainedFrames(from = 100L, elapsedNs = 5_000_000_000L, rate = rate, speed = 1f, written = 1_000L))
    }

    // endregion

    // region Light's lock-screen player

    private fun follow(
        want: Boolean,
        playing: Boolean,
        state: LightPlaybackState = LightPlaybackState.Ready,
        failed: Boolean = false,
        loading: Boolean = false,
        hasItem: Boolean = true,
        sinceCommandMs: Long = 60_000L,
        sinceChangeMs: Long = 60_000L,
    ) = Holder.follow(want, playing, state, failed, loading, hasItem, sinceCommandMs, sinceChangeMs)

    @Test fun silenceRunningOutIsNotAPause() {
        // It ended a moment before the episode: the engine was paused short of its end and the next episode never came.
        assertEquals(Holder.Follow.Extend, follow(want = true, playing = false, state = LightPlaybackState.Ended))
        assertEquals(Holder.Follow.None, follow(want = false, playing = false, state = LightPlaybackState.Ended))
    }

    @Test fun listenersPauseIsPassedOnAfterTheDebounce() {
        assertEquals(Holder.Follow.Wait, follow(want = true, playing = false, sinceChangeMs = 100L))
        assertEquals(Holder.Follow.Pause, follow(want = true, playing = false, sinceChangeMs = 500L))
        // Stop on the lock screen.
        assertEquals(Holder.Follow.Pause, follow(want = true, playing = false, state = LightPlaybackState.Idle))
    }

    @Test fun ownCommandsAreNotReadBackAsTheListeners() {
        // Just after CompactCast's play (or a reload), Light's player not playing yet is its answer on the way.
        assertEquals(Holder.Follow.Wait, follow(want = true, playing = false, sinceCommandMs = 300L))
        // Just after CompactCast's pause, still playing is the same.
        assertEquals(Holder.Follow.Wait, follow(want = false, playing = true, sinceCommandMs = 300L))
        // A load in progress says nothing.
        assertEquals(Holder.Follow.None, follow(want = true, playing = false, loading = true))
    }

    @Test fun refusedPlayPausesTheEngine() {
        // Play during a call: Light's player never plays, and nothing changes on its side; once its answer is overdue
        // the engine pauses (it played over the call).
        assertEquals(Holder.Follow.Wait, follow(want = true, playing = false, sinceCommandMs = 1_000L, sinceChangeMs = 1_000L))
        assertEquals(Holder.Follow.Pause, follow(want = true, playing = false, sinceCommandMs = Holder.PLAY_SETTLE_MS, sinceChangeMs = Holder.PLAY_SETTLE_MS))
    }

    @Test fun lockScreenPlayIsPassedOn() {
        assertEquals(Holder.Follow.Play, follow(want = false, playing = true, sinceChangeMs = 0L))
        assertEquals(Holder.Follow.None, follow(want = true, playing = true))
    }

    @Test fun brokenOrBufferingPlayerIsNotAPause() {
        assertEquals(Holder.Follow.None, follow(want = true, playing = false, state = LightPlaybackState.Idle, failed = true))
        assertEquals(Holder.Follow.Wait, follow(want = true, playing = false, state = LightPlaybackState.Buffering))
    }

    @Test fun nothingLoadedButPlayingIsQuieted() {
        assertEquals(Holder.Follow.Quiet, follow(want = false, playing = true, hasItem = false))
        assertEquals(Holder.Follow.None, follow(want = false, playing = false, hasItem = false))
    }

    @Test fun silenceRunsWellPastTheEpisode() {
        assertEquals(60.0 + 300.0, Holder.silenceFor(300.0), 1e-9)
        assertEquals(3600.0 + 360.0, Holder.silenceFor(3600.0), 1e-9)
        assertEquals(Holder.MAX_SILENCE, Holder.silenceFor(30 * 3600.0), 1e-9)
        // A fresh silence covers its episode to the end without being made longer.
        for (s in listOf(1.0, 59.0, 600.0, 3600.0, 7.5 * 3600)) assertFalse(Holder.needsLonger(Holder.silenceFor(s), s))
    }

    @Test fun silenceIsMadeLongerNearItsEnd() {
        assertFalse(Holder.needsLonger(holds = 3960.0, at = 3900.0))
        assertTrue(Holder.needsLonger(holds = 3960.0, at = 3940.0))
        // Never past the longest made (a reload would end at once, again and again).
        assertFalse(Holder.needsLonger(holds = Holder.MAX_SILENCE, at = Holder.MAX_SILENCE))
    }

    @Test fun heldAtTheEndOfTheSilenceIsNotAJump() {
        // Paused past the end of a silence too short: Light's player sits at its end, and that once dragged the
        // engine back there.
        assertFalse(Holder.isJump(shown = 3600.0, expected = 3620.0, end = 3600.0))
        // A real drag on the lock screen.
        assertTrue(Holder.isJump(shown = 100.0, expected = 3620.0, end = 3600.0))
        assertTrue(Holder.isJump(shown = 3590.0, expected = 1000.0, end = 3600.0))
        assertFalse(Holder.isJump(shown = 1002.0, expected = 1000.0, end = 3600.0))
    }

    // endregion
}
