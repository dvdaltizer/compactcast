package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** The New tab: what came out lately, newest first, whatever's on the phone. */
class NewTabTest {
    private val day = 86_400_000L
    private val now = 100 * day
    private fun ep(id: String, daysAgo: Double, show: String = "a") =
        Episode(id = id, podcastId = show, guid = id, title = id, pubDate = now - (daysAgo * day).toLong(), audioUrl = "")

    @Test fun newestReleaseFirstWhateverTheState() {
        val list = listOf(
            ep("old", 20.0),
            ep("ready", 3.0).copy(state = DownloadState(kind = "done")),
            ep("justOut", 0.1, show = "b"),
            ep("started", 1.0).copy(position = 600.0),
            ep("played", 0.5).copy(played = true),
            ep("cleared", 0.2).copy(dismissed = true),
            ep("undo", 0.3, show = "gone"),
            ep("orphan", 0.4, show = "unknown"),
        )
        assertEquals(listOf("justOut", "started", "ready"), newReleases(list, now, following = setOf("a", "b")).map { it.id })
    }

    @Test fun noLimitPerShow() {
        val list = (1..6).map { ep("e$it", it.toDouble()) }
        assertEquals(6, newReleases(list, now, setOf("a")).size)
    }

    /** Unsubscribing keeps only what's downloaded and ready to play (David, Nov 14). */
    @Test fun unsubscribingKeepsWhatsReady() {
        val ready = ep("ready", 1.0).copy(localFile = "ready.mp3", state = DownloadState(kind = "done"))
        assertEquals(true, keptAfterUnfollow(ready))
        assertEquals(false, keptAfterUnfollow(ep("notDownloaded", 1.0).copy(state = DownloadState(kind = "done"))))
        assertEquals(false, keptAfterUnfollow(ep("downloading", 1.0).copy(localFile = "e.mp3", state = DownloadState(kind = "running"))))
        assertEquals(false, keptAfterUnfollow(ep("waiting", 1.0).copy(localFile = "w.mp3")))
        assertEquals(false, keptAfterUnfollow(ready.copy(played = true)))
        assertEquals(true, keptAfterUnfollow(ready.copy(position = 600.0)))
    }
}
