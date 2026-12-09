package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.edit.CloudTranscribe.OnLimit
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Span
import com.slowpixels.compactcast.model.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Groq's limit no longer holds the whole queue, and a later try at an episode sends only the pieces Groq hasn't heard
 * (David, Dec 8).
 */
class GroqLimitTest {
    @get:Rule val tmp = TemporaryFolder()

    // region Wait here, or step aside

    @Test fun aShortWaitIsSatOutAndALongOneIsNot() {
        assertEquals(OnLimit.WAIT, CloudTranscribe.onLimit(asked = 5, waited = 0))
        assertEquals(OnLimit.WAIT, CloudTranscribe.onLimit(asked = 60, waited = 0))
        assertEquals(OnLimit.WAIT, CloudTranscribe.onLimit(asked = 120, waited = 0))
        // Over about two minutes: the hourly or daily allowance. The episode steps aside and the queue goes on.
        assertEquals(OnLimit.ASIDE, CloudTranscribe.onLimit(asked = 121, waited = 0))
        assertEquals(OnLimit.ASIDE, CloudTranscribe.onLimit(asked = 583, waited = 0))
        assertEquals(OnLimit.ASIDE, CloudTranscribe.onLimit(asked = 3600, waited = 0))
        assertEquals(OnLimit.ASIDE, CloudTranscribe.onLimit(asked = 86_400, waited = 290))
    }

    @Test fun shortWaitsThatKeepComingEndTheTry() {
        assertEquals(OnLimit.WAIT, CloudTranscribe.onLimit(asked = 60, waited = 240))
        // A piece never sits out more than five minutes in all, so the queue is never held for longer by one.
        assertEquals(OnLimit.FAIL, CloudTranscribe.onLimit(asked = 60, waited = 241))
        assertEquals(OnLimit.FAIL, CloudTranscribe.onLimit(asked = 5, waited = 300))
        var waited = 0
        var tries = 0
        while (CloudTranscribe.onLimit(30, waited) == OnLimit.WAIT) { waited += 30; tries++ }
        assertEquals(10, tries)
        assertTrue(waited <= CloudTranscribe.WAITED_HERE)
    }

    @Test fun howLongGroqSaysToWait() {
        // Its Retry-After header, in seconds; rounded up, since a moment early is one more refusal.
        assertEquals(583, CloudTranscribe.askedWait("583", null))
        assertEquals(8, CloudTranscribe.askedWait(" 7.2 ", "try again in 1h0m0s"))
        // Without it, what its message says.
        assertEquals(584, CloudTranscribe.askedWait(null,
            "Rate limit reached for model `whisper-large-v3-turbo` on seconds of audio per hour (ASPH): Limit 7200, Used 7100, Requested 600. Please try again in 9m43.2s."))
        assertEquals(584, CloudTranscribe.askedWait("soon", "Please try again in 9m43.2s."))
        // Without either, the soonest of its reset headers that says anything.
        assertEquals(180, CloudTranscribe.askedWait(null, "Rate limit reached.", listOf(null, "2m59.56s", "1h0m0s", "0s")))
        // It doesn't say: the caller waits its usual half minute.
        assertNull(CloudTranscribe.askedWait(null, null))
        assertNull(CloudTranscribe.askedWait("", "Too many requests", listOf(null, "", "later")))
    }

    @Test fun lengthsOfTimeAsGroqWritesThem() {
        assertEquals(3723.0, CloudTranscribe.seconds("1h2m3s")!!, 1e-9)
        assertEquals(583.2, CloudTranscribe.seconds("9m43.2s")!!, 1e-9)
        assertEquals(7.66, CloudTranscribe.seconds("7.66s")!!, 1e-9)
        assertEquals(0.45, CloudTranscribe.seconds("450ms")!!, 1e-9)
        assertEquals(120.0, CloudTranscribe.seconds("2m")!!, 1e-9)
        assertNull(CloudTranscribe.seconds(""))
        assertNull(CloudTranscribe.seconds("583"))
        assertNull(CloudTranscribe.seconds("in 5s"))
        assertNull(CloudTranscribe.seconds("5 s"))
    }

    // endregion

    // region Which pieces still go up

    private fun plan(vararg names: String) = CloudTranscribe.Plan("ep-1.mp3", 1000, 77, 1800.0, names.mapIndexed { i, n -> CloudTranscribe.Piece(n, i * 600.0) })

    @Test fun onlyThePiecesGroqHasNotHeardGoUp() {
        val p = plan("piece-0.mp3", "piece-1.mp3", "piece-2.mp3")
        val all = setOf("piece-0.mp3", "piece-1.mp3", "piece-2.mp3")
        // A first try: all of them.
        assertEquals(all.toList(), CloudTranscribe.toUpload(p, "ep-1.mp3", 1000, 77, heard = emptySet(), audio = all))
        // A piece is let go of once it's heard, so only the others' audio is still there.
        assertEquals(listOf("piece-1.mp3"), CloudTranscribe.toUpload(p, "ep-1.mp3", 1000, 77,
            heard = setOf("piece-0.mp3", "piece-2.mp3"), audio = setOf("piece-1.mp3")))
        // All heard: nothing to send, and it's still usable.
        assertEquals(emptyList<String>(), CloudTranscribe.toUpload(p, "ep-1.mp3", 1000, 77, heard = all, audio = emptySet()))
    }

    @Test fun piecesOfAnotherDownloadOrWithAudioMissingStartAfresh() {
        val p = plan("piece-0.mp3", "piece-1.mp3")
        val all = setOf("piece-0.mp3", "piece-1.mp3")
        // Downloaded again: another name (it carries the time), or the same name with another size or time.
        assertNull(CloudTranscribe.toUpload(p, "ep-2.mp3", 1000, 77, emptySet(), all))
        assertNull(CloudTranscribe.toUpload(p, "ep-1.mp3", 1001, 77, emptySet(), all))
        assertNull(CloudTranscribe.toUpload(p, "ep-1.mp3", 1000, 78, emptySet(), all))
        // A piece Groq hasn't heard, and its audio is gone.
        assertNull(CloudTranscribe.toUpload(p, "ep-1.mp3", 1000, 77, heard = setOf("piece-0.mp3"), audio = emptySet()))
        // Cut another way (an older build's pieces), or no pieces at all.
        assertNull(CloudTranscribe.toUpload(p.copy(version = CloudTranscribe.PLAN_VERSION + 1), "ep-1.mp3", 1000, 77, emptySet(), all))
        assertNull(CloudTranscribe.toUpload(p.copy(pieces = emptyList()), "ep-1.mp3", 1000, 77, emptySet(), emptySet()))
    }

    @Test fun whatWasHeardIsKeptInTheFolderAndFoundAgain() {
        val source = File(tmp.newFolder("episodes"), "ep-1.mp3").apply { writeBytes(ByteArray(4096) { it.toByte() }) }
        val dir = tmp.newFolder("groq-ep")
        val chunks = (0..2).map { i -> CloudTranscribe.Chunk(File(dir, "piece-$i.mp3").apply { writeBytes(ByteArray(100) { 1 }) }, i * 600.0) }

        // Nothing kept yet.
        assertNull(CloudTranscribe.kept(dir, source))
        val first = CloudTranscribe.keepPlan(dir, source, chunks, duration = 1800.0, silences = null)
        assertEquals(listOf("piece-0.mp3", "piece-1.mp3", "piece-2.mp3"), first.toUpload)

        // Two pieces come back; the third doesn't (Groq's limit, Wi-Fi gone, the process killed).
        val heard0 = CloudTranscribe.Heard(listOf(Line(1.0, 2.5, "Hello there.")), listOf(Span(1.2, 1.4)), listOf(Span(1.0, 1.5), Span(1.6, 2.5)),
            vain = emptyList(), wordTimings = listOf(TimedWord("Hello", 1.0, 1.5), TimedWord("there.", 1.6, 2.5)))
        val heard2 = CloudTranscribe.Heard(emptyList(), explicit = null)
        CloudTranscribe.keep(chunks[0], heard0)
        CloudTranscribe.keep(chunks[2], heard2)
        // What was heard is beside where the piece was, and the piece's audio has gone.
        assertFalse(chunks[0].file.exists())
        assertTrue(File(dir, "piece-0.mp3.json").exists())
        assertTrue(chunks[1].file.exists())
        // No half-written files left beside them.
        assertTrue(dir.list()!!.none { it.endsWith(".tmp") })

        val again = CloudTranscribe.kept(dir, source)
        assertNotNull(again)
        assertEquals(listOf("piece-1.mp3"), again!!.toUpload)
        assertEquals(1800.0, again.plan.duration, 0.0)
        assertEquals(listOf(0.0, 600.0, 1200.0), again.plan.pieces.map { it.offset })
        val back = again.heard.getValue("piece-0.mp3")
        assertEquals(heard0.lines, back.lines)
        assertEquals(heard0.explicit, back.explicit)
        assertEquals(heard0.pauses, back.pauses)
        assertEquals(heard0.vain, back.vain)
        assertEquals(heard0.wordTimings, back.wordTimings)
        // "Groq gave no word timings" stays that, not an empty list: the player then estimates.
        assertNull(again.heard.getValue("piece-2.mp3").explicit)
        assertNull(again.heard.getValue("piece-2.mp3").wordTimings)

        // The un-heard piece's audio is lost: nothing can be carried on from.
        chunks[1].file.delete()
        assertNull(CloudTranscribe.kept(dir, source))
    }

    @Test fun piecesOfADownloadThatChangedAreNotUsed() {
        val source = File(tmp.newFolder("episodes"), "ep-1.mp3").apply { writeBytes(ByteArray(4096)) }
        val dir = tmp.newFolder("groq-ep")
        val chunks = listOf(CloudTranscribe.Chunk(File(dir, "piece-0.mp3").apply { writeBytes(ByteArray(100)) }, 0.0))
        CloudTranscribe.keepPlan(dir, source, chunks, 600.0, listOf(Span(3.0, 4.0)))
        assertEquals(listOf(Span(3.0, 4.0)), CloudTranscribe.kept(dir, source)!!.plan.silences)
        source.writeBytes(ByteArray(5000))
        assertNull(CloudTranscribe.kept(dir, source))
    }

    // endregion

    // region The sweep at start

    @Test fun onlyFoldersOfPiecesNothingWaitsForAreSwept() {
        val names = listOf("groq-aaa", "groq-bbb", "scan-aaa", "scan-ccc", "art", "groq-", "silence.wav", "groqish")
        // aaa is still in line (or put aside for a limit, or waiting for Wi-Fi): it carries on from its pieces.
        assertEquals(listOf("groq-bbb", "scan-ccc", "groq-"), WorkService.leftovers(names, waiting = setOf("aaa")))
        // Nothing waiting: every folder of pieces goes; artwork and the player's files never do.
        assertEquals(listOf("groq-aaa", "groq-bbb", "scan-aaa", "scan-ccc", "groq-"), WorkService.leftovers(names, emptySet()))
        assertEquals(emptyList<String>(), WorkService.leftovers(listOf("art", "silence.wav"), emptySet()))
    }

    // endregion
}
