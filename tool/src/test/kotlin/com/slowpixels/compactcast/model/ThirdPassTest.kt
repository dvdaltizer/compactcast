package com.slowpixels.compactcast.model

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The third bug pass (Dec 8): played episodes leave the queue, and played downloads are tidied a day later. */
class ThirdPassTest {
    private fun tempDir(): File = Files.createTempDirectory("third-pass").toFile()

    private fun show(id: String = "show-1") =
        Podcast(id = id, feedUrl = "https://example.com/$id.xml", title = "Show $id", rules = ShowRules(newEpisodes = "ask"))

    private fun ep(id: String, podcastId: String = "show-1") =
        Episode(id = id, podcastId = podcastId, guid = id, title = "Episode $id", pubDate = System.currentTimeMillis() - 3_600_000L,
            audioUrl = "https://example.com/$id.mp3")

    @Test fun waitingForWorkIsAskedForAndNotFinishedOrFailed() {
        val asked = ep("a").copy(requested = true, state = DownloadState("queued"))
        assertTrue(asked.waitingForWork)
        assertTrue(asked.copy(state = DownloadState("running")).waitingForWork)
        // Waiting to be tried again: still waiting.
        assertTrue(asked.copy(retryAt = System.currentTimeMillis() + 60_000).waitingForWork)
        assertFalse(asked.copy(state = DownloadState("done")).waitingForWork)
        assertFalse(asked.copy(state = DownloadState("failed")).waitingForWork)
        assertFalse(ep("b").waitingForWork)
    }

    @Test fun markingPlayedStopsAskingForUnfinishedWorkAndKeepsFinishedWork() {
        val lib = Library(tempDir())
        val waiting = ep("waiting").copy(requested = true, requestedAt = 5L, retryAt = 9L, attempts = 2, state = DownloadState("queued"))
        val done = ep("done").copy(requested = true, localFile = "done.mp3", state = DownloadState("done"))
        lib.edit { it.copy(podcasts = listOf(show()), episodes = mapOf(waiting.id to waiting, done.id to done)) }
        val told = mutableListOf<String>()
        lib.onNotWanted = { told += it }

        lib.markPlayed(waiting.id, true)
        lib.markPlayed(done.id, true)

        val w = lib.episode(waiting.id)!!
        assertTrue(w.played)
        assertFalse(w.requested)
        assertNull(w.retryAt)
        assertEquals(0, w.attempts)
        assertFalse(w.state.isBusy)
        assertTrue(lib.requested().none { it.id == waiting.id })
        // A finished download is what it was.
        val d = lib.episode(done.id)!!
        assertTrue(d.state.isDone)
        assertEquals("done.mp3", d.localFile)
        assertEquals(listOf(waiting.id, done.id), told)

        // Marking unplayed tells nobody and asks for nothing.
        told.clear()
        lib.markPlayed(waiting.id, false)
        assertTrue(told.isEmpty())
        assertFalse(lib.episode(waiting.id)!!.requested)
    }

    @Test fun markingManyPlayedDoesTheSame() {
        val lib = Library(tempDir())
        val a = ep("a").copy(requested = true, state = DownloadState("queued"))
        val b = ep("b").copy(requested = true, state = DownloadState("running"))
        lib.edit { it.copy(podcasts = listOf(show()), episodes = mapOf(a.id to a, b.id to b)) }
        val told = mutableListOf<String>()
        lib.onNotWanted = { told += it }

        lib.markPlayedAll(listOf(a.id, b.id))

        assertTrue(lib.requested().isEmpty())
        assertEquals(setOf(a.id, b.id), told.toSet())
    }

    @Test fun aPlayedDownloadGoesADayLaterEvenThoughItCameThroughTheQueue() = runBlocking {
        val dir = tempDir()
        val lib = Library(dir)
        val episodes = File(dir, "episodes").apply { mkdirs() }
        fun file(name: String) = File(episodes, name).apply { writeText("audio"); setLastModified(System.currentTimeMillis() - 2 * 86_400_000L) }
        val twoDays = System.currentTimeMillis() - 2 * 86_400_000L
        // Edited through the queue, so still "asked for", and played two days ago: it goes.
        val old = ep("old").copy(localFile = file("old.mp3").name, requested = true, state = DownloadState("done"), played = true, playedAt = twoDays)
        // Played an hour ago: stays for now.
        val fresh = ep("fresh").copy(localFile = file("fresh.mp3").name, requested = true, state = DownloadState("done"), played = true,
            playedAt = System.currentTimeMillis() - 3_600_000L)
        // Played long ago but asked for again and still waiting (Edit again): kept back.
        val again = ep("again").copy(localFile = file("again.mp3").name, requested = true, state = DownloadState("queued"), played = true, playedAt = twoDays)
        // Not played: stays.
        val unplayed = ep("unplayed").copy(localFile = file("unplayed.mp3").name, requested = true, state = DownloadState("done"))
        lib.edit { it.copy(podcasts = listOf(show().copy(followed = true)), episodes = listOf(old, fresh, again, unplayed).associateBy { e -> e.id }) }
        // A write cut off two days ago left this beside the library.
        val stale = File(dir, "notes.json.123.4.tmp").apply { writeText("{"); setLastModified(twoDays) }
        val inFlight = File(dir, "notes.json.999.5.tmp").apply { writeText("{") }

        lib.cleanUp(keep = null).join()

        assertNull(lib.episode(old.id)!!.localFile)
        assertFalse(File(episodes, "old.mp3").exists())
        // And tidying asks for nothing again: left "asked for" with no download, it read as one still waiting, and
        // the queue downloaded it once more. Only the one really waiting is in line.
        assertFalse(lib.episode(old.id)!!.requested)
        assertFalse(lib.episode(old.id)!!.waitingForWork)
        assertEquals(listOf(again.id), lib.requested().map { it.id })
        assertEquals("fresh.mp3", lib.episode(fresh.id)!!.localFile)
        assertEquals("again.mp3", lib.episode(again.id)!!.localFile)
        assertEquals("unplayed.mp3", lib.episode(unplayed.id)!!.localFile)
        assertFalse(stale.exists())
        assertTrue(inFlight.exists())
    }

    @Test fun aDeletedEpisodeIsNotTheOneBroughtBackToThePlayer() {
        val deleted = ep("deleted").copy(localFile = "d.mp3", lastPlayedAt = 300L, dismissed = true)
        val older = ep("older").copy(localFile = "o.mp3", lastPlayedAt = 100L)
        assertEquals("older", com.slowpixels.compactcast.play.PlayerHub.lastRestorable(listOf(deleted, older))?.id)
        assertNull(com.slowpixels.compactcast.play.PlayerHub.lastRestorable(listOf(deleted)))
    }

    @Test fun aLockScreenDragPastTheEndLandsJustBeforeIt() {
        val hub = com.slowpixels.compactcast.play.PlayerHub
        // Inside the episode: where it was dragged to.
        assertEquals(1200.0, hub.lockScreenAhead(1200.0, 3600.0), 0.001)
        // Into the padded stretch past the end: just before the end, so the episode doesn't end at once.
        assertEquals(3600.0 - hub.LOCK_END_MARGIN, hub.lockScreenAhead(3900.0, 3600.0), 0.001)
        // The length isn't known yet: nothing to hold it to.
        assertEquals(500.0, hub.lockScreenAhead(500.0, 0.0), 0.001)
    }
}
