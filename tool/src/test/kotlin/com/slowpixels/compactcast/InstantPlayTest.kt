package com.slowpixels.compactcast

import com.slowpixels.compactcast.model.DownloadState
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.newEpisodesChoice
import com.slowpixels.compactcast.play.PlayerHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every episode plays at once (streaming until it's downloaded), and what's downloaded behind it. */
class InstantPlayTest {

    private fun episode(
        id: String = "ep1",
        audioUrl: String = "https://cdn.example.com/ep1.mp3",
        localFile: String? = null,
        state: DownloadState = DownloadState(),
        requested: Boolean = false,
        played: Boolean = false,
        lastPlayedAt: Long? = null,
    ) = Episode(
        id = id,
        podcastId = "show1",
        guid = id,
        title = "Episode $id",
        pubDate = 1_700_000_000_000L,
        audioUrl = audioUrl,
        localFile = localFile,
        state = state,
        requested = requested,
        played = played,
        lastPlayedAt = lastPlayedAt,
    )

    @Test fun everyEpisodeWithSoundPlaysAtOnce() {
        assertTrue(episode().canPlay)
        assertTrue(episode(state = DownloadState("queued"), requested = true).canPlay)
        assertTrue(episode(state = DownloadState("running", 0.42), requested = true).canPlay)
        assertTrue(episode(audioUrl = "", localFile = "ep1.mp3", state = DownloadState("done")).canPlay)
        assertFalse(episode(audioUrl = "   ").canPlay)
    }

    @Test fun playingDownloadsItUnlessTheListenerStoppedThat() {
        val fresh = episode()
        assertTrue(Actions.shouldAutoDownload(fresh, wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoDownload(fresh, wasStoppedByUser = true))
        assertFalse(Actions.shouldAutoDownload(episode(state = DownloadState("queued"), requested = true), wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoDownload(episode(state = DownloadState("done"), requested = true), wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoDownload(episode(state = DownloadState("failed"), requested = true), wasStoppedByUser = false))
    }

    @Test fun followingSaysWhatHappensToTheNewest() {
        assertEquals(S.light_following, Actions.followedSentence("ask", queuedNewest = true))
        assertEquals(S.light_following, Actions.followedSentence("ignore", queuedNewest = true))
        assertEquals(S.light_following, Actions.followedSentence("auto", queuedNewest = false))
        assertEquals(S.app_following_downloading, Actions.followedSentence("auto", queuedNewest = true))
    }

    @Test fun newEpisodesReadAsSavedBefore() {
        // 1.0.0 saved Automatic as "autoEdit".
        assertEquals("auto", newEpisodesChoice("autoEdit"))
        assertEquals("ask", newEpisodesChoice("ask"))
        assertEquals("ignore", newEpisodesChoice("ignore"))
        assertNull(newEpisodesChoice("something else"))
    }

    @Test fun restoreLastSupportsStreamedUndownloadedEpisodes() {
        val olderDownloaded = episode(id = "dl", localFile = "dl.mp3", lastPlayedAt = 100L)
        val newerStreamed = episode(id = "stream", localFile = null, audioUrl = "https://cdn.example.com/s.mp3", lastPlayedAt = 200L)
        val newestPlayed = episode(id = "done", localFile = "done.mp3", played = true, lastPlayedAt = 300L)
        val newestUnplayable = episode(id = "bad", localFile = null, audioUrl = "", lastPlayedAt = 400L)

        assertEquals("stream", PlayerHub.lastRestorable(listOf(olderDownloaded, newerStreamed, newestPlayed, newestUnplayable))?.id)
        assertNull(PlayerHub.lastRestorable(listOf(newestPlayed, newestUnplayable)))
    }
}
