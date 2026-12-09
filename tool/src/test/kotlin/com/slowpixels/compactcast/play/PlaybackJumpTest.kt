package com.slowpixels.compactcast.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Three things found on Dec 8: a stream that dropped was taken for the end of the episode, "back 15" on the lock
 * screen just after a skipped cut came out at the cut's end again, and "Stop after this chapter" didn't go with a jump.
 */
class PlaybackJumpTest {
    private val rate = 44_100

    // region A dropped stream isn't the end

    private fun dropped(error: Boolean = false, gaveAll: Boolean = false, at: Double, duration: Double, before: Boolean = false) =
        Engine.droppedStream(error, gaveAll, at, duration, before)

    @Test fun troubleOnTheConnectionIsADropWhereverItHappens() {
        // Mid-episode, in its last second, past the length its header gives, and with no length known at all.
        assertTrue(dropped(error = true, at = 1200.0, duration = 3600.0))
        assertTrue(dropped(error = true, at = 3599.5, duration = 3600.0))
        assertTrue(dropped(error = true, at = 3700.0, duration = 3600.0))
        assertTrue(dropped(error = true, at = 40.0, duration = 0.0))
    }

    @Test fun everyByteSentIsTheEndHoweverShortOfTheHeadersLength() {
        // A header that says five minutes more than the file has (sponsor reads stitched in and out): still its end.
        assertFalse(dropped(gaveAll = true, at = 3300.0, duration = 3600.0))
        assertFalse(dropped(gaveAll = true, at = 3600.0, duration = 3600.0))
        assertFalse(dropped(gaveAll = true, at = 3900.0, duration = 3600.0))
    }

    @Test fun stoppingWellShortWithoutAWordIsADrop() {
        // A server that never said how much was coming, and hung up 20 minutes in.
        assertTrue(dropped(at = 1200.0, duration = 3600.0))
        assertTrue(dropped(at = 3600.0 - Engine.EARLY_END - 0.5, duration = 3600.0))
    }

    @Test fun stoppingNearTheLengthOrWithNoneKnownIsTheEnd() {
        assertFalse(dropped(at = 3595.0, duration = 3600.0))
        assertFalse(dropped(at = 3600.0 - Engine.EARLY_END + 0.5, duration = 3600.0))
        assertFalse(dropped(at = 3650.0, duration = 3600.0))
        // Nothing to judge by: as before.
        assertFalse(dropped(at = 1200.0, duration = 0.0))
    }

    @Test fun stoppingShortAtTheSameSpotAgainIsTheEnd() {
        // Asked again, it stopped there again with no trouble: it ends there. Otherwise it could never be finished.
        assertTrue(dropped(at = 3300.0, duration = 3600.0, before = false))
        assertFalse(dropped(at = 3300.0, duration = 3600.0, before = true))
        // Trouble is still trouble, the same spot or not.
        assertTrue(dropped(error = true, at = 3300.0, duration = 3600.0, before = true))
    }

    @Test fun watchKnowsWhenTheServerSentItAll() {
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.read(600)
        assertFalse(w.gaveAll)
        w.read(400)
        // Every byte promised has come: that's all of it, whether or not the reader goes on to ask for more and is
        // told "no more" (Media3's MP3 reader doesn't: see PlaybackThirdPassTest).
        assertTrue(w.gaveAll)
        w.read(-1)
        assertTrue(w.gaveAll)
        assertNull(w.error)
    }

    @Test fun watchKeepsTheTroubleMedia3Swallows() {
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.read(600)
        w.failed(IOException("Connection reset"))
        assertNotNull(w.error)
        assertFalse(w.gaveAll)
        // Media3's reader asks once more and is told "no more": the trouble still stands.
        w.read(-1)
        assertNotNull(w.error)
        assertFalse(w.gaveAll)
    }

    @Test fun watchSeesAStreamCutShortWithoutAWord() {
        // "No more" before the bytes promised, and nothing thrown: not all of it.
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.read(600)
        w.read(-1)
        assertFalse(w.gaveAll)
        assertNull(w.error)
        // No length promised: "no more" can't be checked against anything.
        w.opened(-1)
        w.read(600)
        w.read(-1)
        assertFalse(w.gaveAll)
    }

    @Test fun watchForgetsTroubleTheConnectionGotOver() {
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.failed(IOException("timeout"))
        // A reopen that worked (a seek), or bytes coming again.
        w.opened(400)
        assertNull(w.error)
        w.failed(IOException("timeout"))
        w.read(100)
        assertNull(w.error)
        w.read(300)
        w.read(-1)
        assertTrue(w.gaveAll)
    }

    @Test fun watchTakesAPlacePastTheEndForTheEnd() {
        // A seek to the last moment by a header that says the file is longer: the server has nothing there.
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.read(10)
        w.pastEnd()
        assertTrue(w.gaveAll)
        assertNull(w.error)
        assertFalse(Engine.droppedStream(w.error != null, w.gaveAll, 3590.0, 3700.0, false))
    }

    // endregion

    // region The lock screen's jump back

    private val ad = listOf(100.0 to 160.0)

    @Test fun backIntoACutLandsBeforeItAsTheBackKeyDoes() {
        // Two seconds after a skipped sponsor read, "back 15" on the lock screen put its player 13 s inside the read.
        // As a plain jump that came out at 160 again, every time.
        val to = PlayerHub.lockScreenTarget(ad, from = 162.0, to = 147.0)
        assertEquals(87.0, to, 1e-9)
        assertEquals(PlayerHub.skipTarget(ad, 162.0, -15.0), to, 1e-9)
    }

    @Test fun nestedCutsAreLeftAsOne() {
        // An unticked chapter with an ad inside it.
        val cuts = listOf(100.0 to 600.0, 200.0 to 260.0)
        assertEquals(87.0, PlayerHub.lockScreenTarget(cuts, from = 602.0, to = 587.0), 1e-9)
    }

    @Test fun backNeverLandsInACutOrAtItsEnd() {
        val cuts = listOf(100.0 to 160.0, 160.0 to 175.0, 300.0 to 420.0, 350.0 to 380.0, 500.0 to 500.0)
        val merged = PlayerHub.mergeCuts(cuts)
        var from = 110.0
        while (from < 520.0) {
            for (back in listOf(5.0, 15.0, 30.0, 45.0, 120.0)) {
                val to = from - back
                val lands = PlayerHub.lockScreenTarget(cuts, from, to)
                assertTrue("from $from back $back landed at $lands", lands <= to + 1e-9)
                assertTrue("from $from back $back landed in a cut at $lands", merged.none { it.first <= lands && lands < it.second })
            }
            from += 3.7
        }
    }

    @Test fun backToAPlaceThatIsNotCutIsThatPlace() {
        // A drag stays where it was dropped, however many cuts it passed over.
        assertEquals(200.0, PlayerHub.lockScreenTarget(ad, from = 3000.0, to = 200.0), 1e-9)
        assertEquals(40.0, PlayerHub.lockScreenTarget(ad, from = 3000.0, to = 40.0), 1e-9)
        assertEquals(147.0, PlayerHub.lockScreenTarget(listOf(150.0 to 160.0), from = 162.0, to = 147.0), 1e-9)
        assertEquals(147.0, PlayerHub.lockScreenTarget(emptyList(), from = 162.0, to = 147.0), 1e-9)
    }

    @Test fun aheadIsLeftToTheUsualJump() {
        // Into a cut too: seek() takes it past the cut, with Play anyway, as before.
        assertEquals(177.0, PlayerHub.lockScreenTarget(ad, from = 162.0, to = 177.0), 1e-9)
        assertEquals(130.0, PlayerHub.lockScreenTarget(ad, from = 90.0, to = 130.0), 1e-9)
        assertEquals(162.0, PlayerHub.lockScreenTarget(ad, from = 162.0, to = 162.0), 1e-9)
    }

    @Test fun backFromInsideACutCountsFromWherePlaybackIs() {
        // Playing a cut that came in a moment ago (an edit just finished): 15 s back from here, before it.
        assertEquals(85.0, PlayerHub.lockScreenTarget(ad, from = 150.0, to = 135.0), 1e-9)
    }

    @Test fun aCutAtTheVeryStartHasNothingBeforeIt() {
        // Less than 0: the hub lands at 0:00, inside the opening cut, and so just after it. There's nowhere else.
        assertTrue(PlayerHub.lockScreenTarget(listOf(0.0 to 30.0), from = 35.0, to = 20.0) <= 0.0)
    }

    // endregion

    // region "Stop after this chapter" goes with a jump

    private val starts = listOf(0.0, 300.0, 600.0, 900.0)
    private val length = 1200.0
    private fun stop(at: Double) = PlayerHub.chapterStop(starts, length, at)

    @Test fun stopIsTheEndOfTheChapterPlaying() {
        assertEquals(300.0, stop(0.0)!!, 0.0)
        assertEquals(300.0, stop(120.0)!!, 0.0)
        assertEquals(600.0, stop(450.0)!!, 0.0)
    }

    @Test fun aSkipPastTheChaptersEndMovesTheStopOn() {
        // Armed at 300 in the first chapter, then a scrub to 650: it stops at 900 now.
        assertEquals(900.0, stop(650.0)!!, 0.0)
        // And back again.
        assertEquals(300.0, stop(280.0)!!, 0.0)
    }

    @Test fun landingOnAChaptersStartBelongsToThatChapter() {
        // Next chapter goes to exactly where the one before ends.
        assertEquals(600.0, stop(300.0)!!, 0.0)
        assertEquals(900.0, stop(600.0)!!, 0.0)
        // The half second before a start already shows as that chapter.
        assertEquals(600.0, stop(300.0 - PlayerHub.CHAPTER_LEAD + 0.1)!!, 0.0)
        assertEquals(300.0, stop(300.0 - PlayerHub.CHAPTER_LEAD - 0.1)!!, 0.0)
    }

    @Test fun theLastChapterEndsWithTheEpisode() {
        // No sample to stop on there: "stop after this episode" does it.
        assertNull(stop(900.0))
        assertNull(stop(1100.0))
        // A next chapter in the episode's last second is as good as the end.
        assertNull(PlayerHub.chapterStop(listOf(0.0, 300.0, 1199.5), length, 400.0))
    }

    @Test fun noChapterThereOrNoLengthKnownIsTheEpisodesEnd() {
        assertNull(PlayerHub.chapterStop(emptyList(), length, 100.0))
        assertNull(PlayerHub.chapterStop(listOf(10.0, 300.0), length, 2.0))
        assertNull(PlayerHub.chapterStop(starts, 0.0, 100.0))
    }

    @Test fun theOldStopPointFiredAtOnceAfterNextChapterAndNeverAfterASkipPastIt() {
        // Why it has to move. Left at 300 (the first chapter's end) after Next chapter landed on 300: paused at once.
        val atOnce = Engine.decideWindow(start = 300.0, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = 300.0)
        assertEquals(300.0, atOnce.stopAt!!, 0.0)
        assertEquals(0, atOnce.untilFrame)
        // Left at 300 after a scrub to 650: never reached again, so it played on all night.
        assertNull(Engine.decideWindow(start = 650.0, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = 300.0).stopAt)
        // Moved on to the end of the chapter landed in, it plays, and stops there.
        val moved = stop(300.0)!!
        val plays = Engine.decideWindow(start = 300.0, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = moved)
        assertNull(plays.stopAt)
        assertEquals(rate, plays.untilFrame)
        val stops = Engine.decideWindow(start = moved - 0.5, from = 0, frames = rate, rate = rate, cuts = emptyList(), stopAt = moved)
        assertEquals(moved, stops.stopAt!!, 0.0)
        assertEquals(rate / 2, stops.untilFrame)
    }

    // endregion
}
