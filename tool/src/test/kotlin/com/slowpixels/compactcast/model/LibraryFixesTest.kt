package com.slowpixels.compactcast.model

import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.feeds.ParsedFeed
import com.slowpixels.compactcast.feeds.ParsedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Regression tests for Library feed, load recovery, explicit routing, merge, and unread badge fixes. */
class LibraryFixesTest {
    private fun tempDir(): File = Files.createTempDirectory("lib-fixes").toFile()

    private fun show(id: String = "show-1", newEpisodes: String = "ask") =
        Podcast(id = id, feedUrl = "https://example.com/$id.xml", title = "Show $id", rules = ShowRules(newEpisodes = newEpisodes))

    private fun ep(
        id: String,
        podcastId: String = "show-1",
        pubDate: Long = System.currentTimeMillis() - 3_600_000L,
        audioUrl: String = "https://example.com/$id.mp3",
    ) = Episode(id = id, podcastId = podcastId, guid = id, title = "Episode $id", pubDate = pubDate, audioUrl = audioUrl)

    @Test fun newEpisodesExcludesInProgressEpisodes() {
        val lib = Library(tempDir())
        val p = show("ask-show", newEpisodes = "ask")
        val started = ep("started", p.id).copy(position = 30.0, lastPlayedAt = System.currentTimeMillis())
        val untouched = ep("untouched", p.id)
        lib.edit { it.copy(podcasts = listOf(p), episodes = mapOf(started.id to started, untouched.id to untouched)) }

        assertEquals(listOf(started.id), lib.inProgress().map { it.id })
        assertEquals(listOf(untouched.id), lib.newEpisodes(3).map { it.id })
    }

    @Test fun loadResetsDoneStateWhenLocalFileIsMissing() {
        val dir = tempDir()
        val p = show("p1")
        val presentFile = File(File(dir, "episodes").apply { mkdirs() }, "present.mp3").apply { writeText("audio") }
        val zombie = ep("zombie", p.id).copy(
            localFile = "deleted.mp3",
            state = EditState("done", cuts = 2),
            editRequested = true,
            requestedAt = 1234L,
        )
        val intact = ep("intact", p.id).copy(
            localFile = presentFile.name,
            state = EditState("done", cuts = 1),
            editRequested = true,
        )
        val interrupted = ep("interrupted", p.id).copy(
            localFile = "gone-mid-edit.mp3",
            state = EditState("running", step = "Downloading"),
            editRequested = true,
        )
        val initial = Library(dir)
        initial.edit {
            it.copy(
                podcasts = listOf(p),
                episodes = mapOf(zombie.id to zombie, intact.id to intact, interrupted.id to interrupted),
            )
        }
        assertTrue(initial.saveNow())

        val reloaded = Library(dir)
        val z = reloaded.episode(zombie.id)!!
        assertNull(z.localFile)
        assertEquals(EditState(), z.state)
        assertFalse(z.editRequested)
        assertNull(z.requestedAt)
        assertFalse(reloaded.myFeed().any { it.id == zombie.id })
        assertFalse(reloaded.requested().any { it.id == zombie.id })

        val ok = reloaded.episode(intact.id)!!
        assertEquals(presentFile.name, ok.localFile)
        assertTrue(ok.state.isDone)

        val resumed = reloaded.episode(interrupted.id)!!
        assertNull(resumed.localFile)
        assertEquals("queued", resumed.state.kind)
        assertTrue(resumed.editRequested)
    }

    @Test fun playlistAutoRoutingSkipsHiddenExplicitEpisodes() {
        val lib = Library(tempDir())
        lib.explicitHidden = { true }
        val p = show("p1")
        lib.edit { it.copy(podcasts = listOf(p)) }
        val plId = lib.newPlaylist("Morning")
        lib.routeShow(p.id, plId)

        val explicitEp = ep("explicit", p.id).copy(explicit = true, state = EditState("done"))
        val cleanEp = ep("clean", p.id).copy(explicit = false, state = EditState("done"))
        lib.edit { it.copy(episodes = mapOf(explicitEp.id to explicitEp, cleanEp.id to cleanEp)) }

        val routed = lib.data.playlists.single { it.id == plId }.episodeIds
        assertEquals(listOf(cleanEp.id), routed)
    }

    @Test fun mergeKeepsUntitledFallbackAndUpdatesAudioUrlOnlyWhenNotDownloaded() {
        runBlocking {
        val lib = Library(tempDir())
        val p = show("p1")
        lib.edit { it.copy(podcasts = listOf(p)) }

        val firstFeed = ParsedFeed(
            title = "Show",
            items = mutableListOf(
                ParsedItem(guid = "g1", title = "", audioUrl = "https://cdn.example.com/v1.mp3", pubDate = 1000L),
                ParsedItem(guid = "g2", title = "Downloaded", audioUrl = "https://cdn.example.com/d1.mp3", pubDate = 2000L),
            ),
        )
        lib.merge(firstFeed, p)
        val id1 = Episode.makeId(p.id, "g1")
        val id2 = Episode.makeId(p.id, "g2")
        assertEquals(Words.of(S.work_untitled), lib.episode(id1)!!.title)

        // Mark g2 as downloaded so its audioUrl stays stable on refresh.
        lib.updateEpisode(id2) { it.copy(localFile = "g2.mp3") }

        val refreshedFeed = ParsedFeed(
            title = "Show",
            items = mutableListOf(
                ParsedItem(guid = "g1", title = "   ", audioUrl = "https://cdn.example.com/v2.mp3", pubDate = 1000L),
                ParsedItem(guid = "g2", title = "Downloaded", audioUrl = "https://cdn.example.com/d2.mp3", pubDate = 2000L),
            ),
        )
        lib.merge(refreshedFeed, p)

        assertEquals(Words.of(S.work_untitled), lib.episode(id1)!!.title)
        assertEquals("https://cdn.example.com/v2.mp3", lib.episode(id1)!!.audioUrl)
        assertEquals("https://cdn.example.com/d1.mp3", lib.episode(id2)!!.audioUrl)

        // Blank audioUrl on refresh never overwrites an existing audioUrl.
        val blankAudioFeed = ParsedFeed(
            title = "Show",
            items = mutableListOf(
                ParsedItem(guid = "g1", title = "", audioUrl = "   ", pubDate = 1000L),
            ),
        )
        lib.merge(blankAudioFeed, p)
        assertEquals("https://cdn.example.com/v2.mp3", lib.episode(id1)!!.audioUrl)
        }
    }

    @Test fun unplayedRecentExcludesDismissedEpisodes() {
        val lib = Library(tempDir())
        val p = show("p1")
        val recent = System.currentTimeMillis() - 86_400_000L
        val active = ep("active", p.id, pubDate = recent)
        val dismissed = ep("dismissed", p.id, pubDate = recent).copy(dismissed = true)
        val played = ep("played", p.id, pubDate = recent).copy(played = true)
        lib.edit {
            it.copy(
                podcasts = listOf(p),
                episodes = mapOf(active.id to active, dismissed.id to dismissed, played.id to played),
            )
        }
        assertEquals(1, lib.unplayedRecent(p.id))
    }
}
