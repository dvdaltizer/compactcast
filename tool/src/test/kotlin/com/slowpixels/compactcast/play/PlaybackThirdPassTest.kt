package com.slowpixels.compactcast.play

import com.thelightphone.sdk.audio.LightPlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.abs

/**
 * Four things found on Dec 8, third pass: skips on the lock screen undone before they were noticed, a lock-screen
 * pause undone at the end of a load, a healthy stream's true end taken for a drop, and a file that had gone taken for
 * the end of its episode.
 */
class PlaybackThirdPassTest {

    // region Skips on the lock screen: whose hand moved Light's player

    private fun stand(
        shown: Double,
        expected: Double,
        answered: Boolean = true,
        seekAt: Long = 0L,
        commandAt: Long = 0L,
        now: Long = 100_000L,
    ) = Holder.stand(shown, expected, END, answered, seekAt, commandAt, now)

    @Test fun aSkipOrADragIsTheListeners() {
        assertEquals(Holder.Stand.Moved, stand(shown = 615.0, expected = 600.0))
        assertEquals(Holder.Stand.Moved, stand(shown = 585.0, expected = 600.0))
        // Two presses between two looks: one move of 30 s.
        assertEquals(Holder.Stand.Moved, stand(shown = 630.4, expected = 600.0))
        // A drag.
        assertEquals(Holder.Stand.Moved, stand(shown = 2400.0, expected = 600.0))
    }

    @Test fun whereItShouldBeIsSteady() {
        assertEquals(Holder.Stand.Steady, stand(shown = 600.3, expected = 600.0))
        // Adrift, but by less than a hand moves it: not a skip (the sync puts it right).
        assertEquals(Holder.Stand.Steady, stand(shown = 603.0, expected = 600.0))
        // Held at the end of a silence the episode has run past.
        assertEquals(Holder.Stand.Steady, stand(shown = END, expected = END + 30))
    }

    @Test fun ourOwnSeekStillOnItsWayIsNotTheListeners() {
        // CompactCast sent it from 600 to 900 half a second ago, and it still shows 600: its answer isn't back.
        assertEquals(Holder.Stand.Unsure, stand(shown = 600.4, expected = 900.5, answered = false, seekAt = 99_500L))
        // The same after a play, a pause or a load.
        assertEquals(Holder.Stand.Unsure, stand(shown = 600.4, expected = 900.5, answered = false, commandAt = 99_500L))
        // Seen where it was sent: that's the answer.
        assertEquals(Holder.Stand.Steady, stand(shown = 900.4, expected = 900.5, answered = false, seekAt = 99_500L))
    }

    @Test fun aSkipWhileTheAnswerIsDueCountsWhenItIs() {
        // Sent to 900, and the listener pressed +15 a moment later. Until the answer is due that can't be told from
        // an old place still showing...
        val seekAt = 98_200L
        assertEquals(Holder.Stand.Unsure, stand(shown = 916.0, expected = 901.0, answered = false, seekAt = seekAt, now = seekAt + 1_000))
        // ...and when it's due, it is still 15 s on from where it was sent: the listener's. Not skipped over.
        assertEquals(Holder.Stand.Moved, stand(shown = 917.0, expected = 902.0, answered = false, seekAt = seekAt, now = seekAt + Holder.SEEK_SETTLE_MS))
    }

    @Test fun onceAnsweredASkipIsSeenAtTheNextLook() {
        // It was seen where the seek sent it: no need to wait out the rest of the two seconds.
        assertEquals(Holder.Stand.Moved, stand(shown = 916.0, expected = 901.0, answered = true, seekAt = 99_000L))
    }

    @Test fun theTimeItStoodStillIsNeverReadAsASkip() {
        // Paused at 100 s for ten minutes, then Play on the lock screen: it plays on from 100, from when it began to.
        val (place, from) = Holder.carried(synced = 100.0, syncedAt = 0L, since = 600_000L, playing = false, speed = 1f)
        assertEquals(100.0, place, 0.0)
        assertEquals(600_000L, from)
        val expected = Holder.expectedPosition(place, from, now = 601_000L, playing = true, speed = 1f)
        assertEquals(Holder.Stand.Steady, stand(shown = 101.0, expected = expected, now = 601_000L))
        // Play that Light's player refused (a call is on), at 3x: it never moved in the second and a half before the
        // engine was paused too. Counted as playing all that while, it would stand 4.5 s "back": nobody's skip.
        val (refused, _) = Holder.carried(synced = 100.0, syncedAt = 10_000L, since = 10_000L, playing = true, speed = 3f)
        assertEquals(Holder.Stand.Steady, stand(shown = 100.0, expected = refused, now = 11_500L))
        assertEquals(Holder.Stand.Moved, stand(shown = 100.0, expected = Holder.expectedPosition(100.0, 10_000L, 11_500L, playing = true, speed = 3f), now = 11_500L))
        // Playing until it paused, a second in: where it stopped.
        assertEquals(102.0, Holder.carried(synced = 100.0, syncedAt = 10_000L, since = 11_000L, playing = true, speed = 2f).first, 1e-9)
        // What was put in place after that moment isn't gone back on.
        assertEquals(200.0 to 5_000L, Holder.carried(synced = 200.0, syncedAt = 5_000L, since = 3_000L, playing = true, speed = 2f))
    }

    // endregion

    // region Skips on the lock screen: what a sync does

    @Test fun theSyncEveryFewSecondsLeavesASkipAlone() {
        // What undid the second of three presses: Light's player 15 s on from the engine, and put back there.
        assertEquals(Holder.Move.Leave, Holder.move(force = false, passing = false, stand = Holder.Stand.Moved, shown = 615.0, at = 600.0))
        // And while it can't be told whose hand it was, or whether there was one.
        assertEquals(Holder.Move.Leave, Holder.move(force = false, passing = false, stand = Holder.Stand.Unsure, shown = 615.0, at = 600.0))
        assertEquals(Holder.Move.Leave, Holder.move(force = false, passing = false, stand = Holder.Stand.Unsure, shown = 600.2, at = 600.0))
    }

    @Test fun driftIsStillPutRight() {
        // The engine ran ahead (Smart Speed) or stood still (a stream that stalled); Light's player itself is steady.
        assertEquals(Holder.Move.Seek, Holder.move(force = false, passing = false, stand = Holder.Stand.Steady, shown = 600.0, at = 603.0))
        assertEquals(Holder.Move.Seek, Holder.move(force = false, passing = false, stand = Holder.Stand.Steady, shown = 600.0, at = 590.0))
        assertEquals(Holder.Move.None, Holder.move(force = false, passing = false, stand = Holder.Stand.Steady, shown = 600.0, at = 601.0))
    }

    @Test fun passingASkipOnSendsNothingBack() {
        // Light's player is where the listener put it, and the engine went there.
        assertEquals(Holder.Move.None, Holder.move(force = true, passing = true, stand = Holder.Stand.Unsure, shown = 615.2, at = 615.2))
        // The engine landed somewhere else (past a cut, short of the end): Light's player follows.
        assertEquals(Holder.Move.Seek, Holder.move(force = true, passing = true, stand = Holder.Stand.Unsure, shown = 615.2, at = 660.0))
    }

    @Test fun theEnginesOwnJumpMovesItAndKeepsASkipJustMade() {
        assertEquals(Holder.Move.Seek, Holder.move(force = true, passing = false, stand = Holder.Stand.Steady, shown = 600.0, at = 900.0))
        // To the very place, at a pause.
        assertEquals(Holder.Move.Seek, Holder.move(force = true, passing = false, stand = Holder.Stand.Steady, shown = 600.4, at = 600.0))
        assertEquals(Holder.Move.Seek, Holder.move(force = true, passing = false, stand = Holder.Stand.Unsure, shown = 600.0, at = 900.0))
        // A skip the watch hadn't seen yet when a cut was jumped: it goes with the jump.
        assertEquals(Holder.Move.Carry, Holder.move(force = true, passing = false, stand = Holder.Stand.Moved, shown = 615.0, at = 900.0))
    }

    // endregion

    // region Skips on the lock screen: every press counts

    /**
     * Light's player, the engine, and the holder's own steps (its look and its sync, written out here over its rules:
     * [Holder.stand], [Holder.move], [Holder.expectedPosition]), run 50 ms at a time while playing. Light's kit reads
     * its player's place four times a second; the holder looks once a second and syncs every five.
     */
    private class Model(
        private val lookAt: Long,
        private val syncAt: Long,
        /** How long the engine stands still after a jump (a stream being opened again). */
        private val stall: Long = 0L,
        /** How long Light's player goes on showing its old place after CompactCast sends it somewhere. */
        private val answerAfter: Long = 0L,
        /** The rules as they were before the third pass. */
        private val old: Boolean = false,
    ) {
        var now = 0L
        /** Where Light's player is, and what its kit last read of that. */
        var light = START
        private var shown = START
        private var shownHeld = 0L
        var engine = START
        private var engineStill = 0L
        private var synced = START
        private var syncedAt = 0L
        private var answered = true
        private var seekAt = 0L
        /** How far each move passed on to the engine went. */
        val passed = mutableListOf<Double>()

        private fun expected() = Holder.expectedPosition(synced, syncedAt, now, playing = true, speed = 1f)

        fun run(ms: Long, hands: Map<Long, (Model) -> Unit> = emptyMap()) {
            val until = now + ms
            while (now < until) {
                now += STEP
                light += STEP / 1000.0
                if (now >= engineStill) engine += STEP / 1000.0
                hands[now]?.invoke(this)
                if (now % 250 == 0L && now >= shownHeld) shown = light
                if (now % 1_000 == lookAt) look()
                if (now % 5_000 == syncAt) sync(engine, force = false)
            }
        }

        /** A skip key on the lock screen. */
        fun press(seconds: Double) { light += seconds }
        /** The lock screen's bar, dragged. */
        fun drag(to: Double) { light = to }
        /** A jump made in the app, or a cut. */
        fun jump(to: Double) {
            seekEngine(to)
            sync(to, force = true)
        }

        private fun seekEngine(to: Double) {
            engine = to
            engineStill = now + stall
        }

        private fun put(at: Double) {
            light = at
            if (answerAfter == 0L) shown = at else shownHeld = now + answerAfter
            seekAt = now
            answered = false
        }

        private fun stand(): Holder.Stand {
            val s = Holder.stand(shown, expected(), END, answered, seekAt, 0L, now)
            if (s != Holder.Stand.Unsure) answered = true
            return s
        }

        private fun look() {
            if (old) {
                if (Holder.shouldIgnoreJumpCheck(seekAt, now)) return
                if (Holder.isJump(shown, expected(), END)) handOn(passing = false)
                return
            }
            if (stand() == Holder.Stand.Moved) handOn(passing = true)
        }

        private fun handOn(passing: Boolean) {
            passed += shown - expected()
            val to = shown
            synced = to
            syncedAt = now
            seekEngine(to)
            sync(to, force = true, passing = passing)
        }

        private fun sync(at: Double, force: Boolean, passing: Boolean = false) {
            if (old) {
                synced = at
                syncedAt = now
                if (force || abs(shown - at) > 1.5) put(at)
                return
            }
            val stood = if (passing) Holder.Stand.Unsure else stand()
            when (Holder.move(force, passing, stood, shown, at)) {
                Holder.Move.Leave -> {}
                Holder.Move.None -> { synced = at; syncedAt = now }
                Holder.Move.Seek -> { synced = at; syncedAt = now; put(at) }
                Holder.Move.Carry -> {
                    val ahead = shown - expected()
                    synced = at
                    syncedAt = now
                    put(at + ahead)
                }
            }
        }
    }

    /** Every time the once-a-second look and the every-five-seconds sync can fall against the presses. */
    private fun everyTiming(test: (look: Long, sync: Long) -> Unit) {
        for (look in 0L until 1_000L step STEP) for (sync in 0L until 5_000L step STEP) test(look, sync)
    }

    private fun presses(vararg at: Long, seconds: Double = 15.0): Map<Long, (Model) -> Unit> = at.associateWith { { m: Model -> m.press(seconds) } }

    @Test fun threePressesASecondApartAllCount() {
        // On the simulator, three rounds out of three, only two of them were ever applied: 30 s, not 45.
        everyTiming { look, sync ->
            val m = Model(look, sync)
            m.run(10_000, presses(2_050, 3_050, 4_050))
            assertEquals("look at $look, sync at $sync: ${m.passed}", START + 10 + 45, m.engine, 0.6)
            assertEquals(45.0, m.passed.sum(), 0.8)
            // And Light's player was never sent anywhere: it is exactly where the listener's presses put it.
            assertEquals(START + 10 + 45, m.light, 1e-6)
        }
    }

    @Test fun theRulesAsTheyWereLostAPressAtSomeTimings() {
        // The model, run by the old rules, loses presses the way the simulator showed: the sync every five seconds
        // put Light's player back where the engine was, and so did the answer to each press that was noticed.
        var lost = 0
        everyTiming { look, sync ->
            val m = Model(look, sync, old = true)
            m.run(10_000, presses(2_050, 3_050, 4_050))
            if (m.engine < START + 10 + 45 - 10) lost++
        }
        assertTrue("timings that lost a press: $lost", lost > 0)
    }

    @Test fun fivePressesInFiveSecondsAllCount() {
        everyTiming { look, sync ->
            val m = Model(look, sync)
            m.run(12_000, presses(2_050, 3_050, 4_050, 5_050, 6_050))
            assertEquals("look at $look, sync at $sync: ${m.passed}", START + 12 + 75, m.engine, 0.6)
        }
    }

    @Test fun pressesFasterThanTheLookAllCount() {
        everyTiming { look, sync ->
            val m = Model(look, sync)
            m.run(10_000, presses(2_050, 2_350, 2_650, 2_950))
            assertEquals("look at $look, sync at $sync: ${m.passed}", START + 10 + 60, m.engine, 0.6)
        }
    }

    @Test fun pressesBackCountToo() {
        everyTiming { look, sync ->
            val m = Model(look, sync)
            m.run(10_000, presses(2_050, 3_050, seconds = -15.0))
            assertEquals("look at $look, sync at $sync: ${m.passed}", START + 10 - 30, m.engine, 0.6)
        }
    }

    @Test fun aDragCountsOnceAtItsFinalPlace() {
        everyTiming { look, sync ->
            val m = Model(look, sync)
            m.run(10_000, mapOf(2_050L to { it.drag(1500.0) }, 2_450L to { it.drag(1800.0) }, 3_150L to { it.drag(2400.0) }))
            // Where it was dropped, and on from there; never pulled back while it was dragged.
            assertEquals("look at $look, sync at $sync: ${m.passed}", 2400.0 + 6.85, m.engine, 0.6)
            assertEquals(2400.0 + 6.85, m.light, 1e-6)
            assertTrue(m.passed.size <= 3)
        }
    }

    @Test fun pressesCountWhileAStreamOpensAgainAfterEach() {
        // The engine stands still for a while after each jump, so the sync has real drift to put right in between.
        everyTiming { look, sync ->
            val m = Model(look, sync, stall = 1_800)
            m.run(14_000, presses(2_000, 3_000, 4_000))
            assertEquals("look at $look, sync at $sync: ${m.passed}", 45.0, m.passed.sum(), 1.0)
            assertTrue("look at $look, sync at $sync: ${m.passed}", m.passed.all { it > 10 })
        }
    }

    @Test fun ourOwnJumpIsNeverTakenForTheListeners() {
        // A jump in the app to 900, and Light's player goes on showing its old place for a second and a half.
        everyTiming { look, sync ->
            val m = Model(look, sync, answerAfter = 1_500)
            m.run(10_000, mapOf(2_000L to { it.jump(900.0) }))
            assertTrue("look at $look, sync at $sync: ${m.passed}", m.passed.isEmpty())
            assertEquals(900.0 + 8, m.engine, 1e-6)
        }
    }

    @Test fun aPressWhileOurOwnJumpIsUnansweredCountsWhenTheAnswerIsDue() {
        everyTiming { look, sync ->
            val m = Model(look, sync, answerAfter = 600)
            m.run(10_000, mapOf(2_000L to { it.jump(900.0) }, 2_300L to { it.press(15.0) }))
            assertEquals("look at $look, sync at $sync: ${m.passed}", 900.0 + 8 + 15, m.engine, 0.6)
            assertEquals(1, m.passed.size)
        }
    }

    @Test fun aCutJumpedJustAfterAPressKeepsThePress() {
        // Pressed at 2.05 s; the engine reached a cut at 2.3 s, before the look (at 2.5 s) had seen the press.
        val m = Model(lookAt = 500, syncAt = 4_000)
        m.run(10_000, mapOf(2_050L to { it.press(15.0) }, 2_300L to { it.jump(900.0) }))
        assertEquals("${m.passed}", 900.0 + 7.7 + 15, m.engine, 0.6)
    }

    // endregion

    // region A pause on the lock screen while the silence loads

    @Test fun aPauseDuringALoadIsPassedOn() {
        // Playing, as CompactCast last told it; while the silence loaded again, the listener paused on the lock screen.
        // It used to be told to play again at the load's end.
        assertEquals(Holder.AfterLoad.PassPause, Holder.afterLoad(want = true, agreed = true, wanted = false))
    }

    @Test fun playDuringALoadIsPassedOnToo() {
        assertEquals(Holder.AfterLoad.PassPlay, Holder.afterLoad(want = false, agreed = false, wanted = true))
    }

    @Test fun aLoadNobodyTouchedDoesAsTheEngineDoes() {
        // A reload while playing: buffering the new silence isn't a pause, and it's still to play.
        assertEquals(Holder.AfterLoad.Play, Holder.afterLoad(want = true, agreed = true, wanted = true))
        // A new episode: it was never told to play yet, and that's no pause of the listener's either.
        assertEquals(Holder.AfterLoad.Play, Holder.afterLoad(want = true, agreed = false, wanted = false))
        assertEquals(Holder.AfterLoad.Pause, Holder.afterLoad(want = false, agreed = false, wanted = false))
        // The engine paused while it loaded (the app's own button; nothing is sent during a load): told now.
        assertEquals(Holder.AfterLoad.Pause, Holder.afterLoad(want = false, agreed = true, wanted = true))
    }

    @Test fun changedToWhatTheEngineDoesAnywayNeedsNothing() {
        assertEquals(Holder.AfterLoad.Leave, Holder.afterLoad(want = false, agreed = true, wanted = false))
        assertEquals(Holder.AfterLoad.Leave, Holder.afterLoad(want = true, agreed = false, wanted = true))
    }

    @Test fun whileItLoadsNothingIsReadAsAPause() {
        // So the load's own moment of not playing is never passed on; what the listener did is, at its end.
        assertEquals(
            Holder.Follow.None,
            Holder.follow(want = true, playing = false, state = LightPlaybackState.Buffering, failed = false, loading = true, hasItem = true, sinceCommandMs = 60_000L, sinceChangeMs = 60_000L),
        )
        assertEquals(
            Holder.Follow.None,
            Holder.follow(want = true, playing = false, state = LightPlaybackState.Ready, failed = false, loading = true, hasItem = true, sinceCommandMs = 60_000L, sinceChangeMs = 60_000L),
        )
    }

    // endregion

    // region A healthy stream's real end

    @Test fun everyByteGivenIsAllOfItWithoutBeingToldNoMore() {
        // Media3's MP3 reader stops at the end of the data by itself: the connection is never asked again, so it
        // never says "no more".
        val w = Engine.StreamWatch()
        w.opened(48_000_000)
        repeat(48) { w.read(1_000_000) }
        assertTrue(w.gaveAll)
        assertNull(w.error)
        // An hour's stream whose length was guessed four minutes too long (no Xing header and a changing bitrate):
        // at its real end, that's the end.
        assertFalse(Engine.droppedStream(w.error != null, w.gaveAll, at = 3600.0, duration = 3840.0, endedHereBefore = false))
        // As it was, "all" waited for the "no more" that never came, and the same stream failed as "stopped".
        assertTrue(Engine.droppedStream(error = false, gaveAll = false, at = 3600.0, duration = 3840.0, endedHereBefore = false))
    }

    @Test fun theLastFewBytesAReaderLeavesStillCountAsAll() {
        assertTrue(Engine.sentAll(promised = 1000, given = 1000))
        assertTrue(Engine.sentAll(promised = 1000, given = 1000 - Engine.UNREAD_TAIL))
        assertFalse(Engine.sentAll(promised = 1000, given = 1000 - Engine.UNREAD_TAIL - 1))
        assertFalse(Engine.sentAll(promised = 1000, given = 600))
        // Never said how much was to come: it can't be known.
        assertFalse(Engine.sentAll(promised = -1, given = 5_000_000))
        // Opened at its very end: nothing to give, and that's all of it.
        assertTrue(Engine.sentAll(promised = 0, given = 0))
    }

    @Test fun aStreamCutShortIsStillADrop() {
        val w = Engine.StreamWatch()
        w.opened(48_000_000)
        repeat(20) { w.read(1_000_000) }
        w.read(-1)
        assertFalse(w.gaveAll)
        assertTrue(Engine.droppedStream(w.error != null, w.gaveAll, at = 1500.0, duration = 3600.0, endedHereBefore = false))
        // A seek opens it again: counted afresh, from there.
        w.opened(8_000_000)
        assertFalse(w.gaveAll)
        repeat(8) { w.read(1_000_000) }
        assertTrue(w.gaveAll)
    }

    @Test fun troubleAfterEveryByteIsStillTrouble() {
        val w = Engine.StreamWatch()
        w.opened(1000)
        w.read(1000)
        w.failed(IOException("Connection reset"))
        assertFalse(w.gaveAll)
        assertTrue(Engine.droppedStream(w.error != null, w.gaveAll, at = 3600.0, duration = 3600.0, endedHereBefore = false))
    }

    // endregion

    // region A file that can't be read isn't its episode's end

    /** What the engine makes of "no more samples", from what the file said as it was read. */
    private fun cutShort(w: Engine.StreamWatch, at: Double, duration: Double, before: Boolean = false) =
        Engine.droppedStream(w.error != null, w.gaveAll, at, duration, before)

    /** A file of 30 MB opened at its start: its length on disk is how much there is to come. */
    private fun file() = Engine.StreamWatch().apply { opened(30_000_000) }

    @Test fun aFileReadToItsLastByteIsTheEnd() {
        val w = file()
        repeat(30) { w.read(1_000_000) }
        w.read(-1)
        assertFalse(cutShort(w, at = 3600.0, duration = 3600.0))
        // Whatever its header says its length is, and when it says none.
        assertFalse(cutShort(w, at = 3300.0, duration = 3600.0))
        assertFalse(cutShort(w, at = 3300.0, duration = 0.0))
    }

    @Test fun aFileThatIsGoneIsAFailureNotTheEnd() {
        // Deleted while it played (inside Undo's few seconds): the next seek or cut jump opens it again by its path,
        // and Media3's reader says only "no more samples". That marked the episode played and began the next.
        val w = file()
        w.read(4_000_000)
        w.failed(FileNotFoundException("episode.mp3: open failed: ENOENT (No such file or directory)"))
        assertTrue(cutShort(w, at = 1200.0, duration = 3600.0))
        // In its last second too, and with no length known.
        assertTrue(cutShort(w, at = 3599.5, duration = 3600.0))
        assertTrue(cutShort(w, at = 1200.0, duration = 0.0))
        // And every time Play is pressed, for as long as it's gone.
        assertTrue(cutShort(w, at = 1200.0, duration = 3600.0, before = true))
    }

    @Test fun aFileThatCanNoLongerBeReadIsAFailure() {
        val w = file()
        w.read(12_000_000)
        w.failed(IOException("read failed: EIO (I/O error)"))
        w.read(-1)
        assertTrue(cutShort(w, at = 1400.0, duration = 3600.0))
    }

    @Test fun aFileThatStopsWellShortIsAFailureOnceAndThenItsEnd() {
        // The reader gave up part of the way through without a word of trouble (damaged data).
        val w = file()
        w.read(10_000_000)
        assertTrue(cutShort(w, at = 1200.0, duration = 3600.0))
        // Asked again, it stops there again: it does end there, or it could never be finished.
        assertFalse(cutShort(w, at = 1200.0, duration = 3600.0, before = true))
        // Within a few seconds of its length, or with none known, it's the end as before.
        assertFalse(cutShort(w, at = 3595.0, duration = 3600.0))
        assertFalse(cutShort(w, at = 1200.0, duration = 0.0))
    }

    @Test fun aJumpPastAFilesEndIsItsEnd() {
        // A header that says the file is longer than it is, and a jump into its last moment: nothing there.
        val w = file()
        w.read(1_000_000)
        w.pastEnd()
        assertFalse(cutShort(w, at = 3590.0, duration = 3700.0))
    }

    @Test fun aFileOpenedAgainAfterTroubleGoesOn() {
        val w = file()
        w.failed(IOException("read failed: EIO (I/O error)"))
        w.opened(20_000_000)
        assertNull(w.error)
        repeat(20) { w.read(1_000_000) }
        assertFalse(cutShort(w, at = 3600.0, duration = 3600.0))
    }

    @Test fun whatIsSaidTellsAFileFromAStream() {
        assertEquals("The stream dropped at 1200 s", Engine.stoppedMessage(remote = true, trouble = true, at = 1200.9, duration = 3600.0))
        assertEquals("The stream stopped at 1200 s of 3600", Engine.stoppedMessage(remote = true, trouble = false, at = 1200.9, duration = 3600.0))
        assertEquals("The file couldn't be read at 1200 s", Engine.stoppedMessage(remote = false, trouble = true, at = 1200.9, duration = 3600.0))
        assertEquals("The file stopped at 1200 s of 3600", Engine.stoppedMessage(remote = false, trouble = false, at = 1200.9, duration = 3600.0))
        assertTrue(Engine.isRemote("https://example.com/episode.mp3"))
        assertTrue(Engine.isRemote("HTTP://example.com/episode.mp3"))
        assertFalse(Engine.isRemote("/data/user/0/com.slowpixels.compactcast/files/audio/episode.mp3"))
    }

    // endregion

    private companion object {
        const val STEP = 50L
        const val START = 600.0
        /** The silence's length. */
        const val END = 4000.0
    }
}
