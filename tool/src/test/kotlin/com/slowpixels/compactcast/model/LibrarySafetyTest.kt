package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The library is never lost: what can't be read is set aside, and what can't be written never replaces it (review 1.2, 1.4). */
class LibrarySafetyTest {
    private val dir: File = Files.createTempDirectory("library").toFile()

    private fun episode(id: String, duration: Double?) =
        Episode(id = id, podcastId = "p", guid = id, title = "Episode $id", pubDate = 1L, audioUrl = "https://example.com/$id.mp3", duration = duration)

    @Test fun anUnreadableLibraryIsSetAsideNotWrittenOver() {
        File(dir, "library.json").writeText("{ this isn't JSON")
        val lib = Library(dir)
        assertTrue(lib.data.episodes.isEmpty())
        val aside = dir.listFiles()!!.filter { it.name.startsWith("library-unreadable-") }
        assertEquals(1, aside.size)
        assertEquals("{ this isn't JSON", aside.single().readText())
    }

    @Test fun aValueJsonCantHoldNeverReplacesTheSavedLibrary() {
        val lib = Library(dir)
        lib.edit { it.copy(episodes = mapOf("a" to episode("a", 60.0))) }
        assertTrue(lib.saveNow())
        val saved = File(dir, "library.json").readText()
        // A NaN that slipped in: the save fails (and is noted), and the file on disk stays as it was.
        lib.edit { it.copy(episodes = it.episodes + ("b" to episode("b", Double.NaN))) }
        assertFalse(lib.saveNow())
        assertEquals(saved, File(dir, "library.json").readText())
        assertFalse(File(dir, "library.json.tmp").exists())
    }

    @Test fun aChangeThatChangesNothingIsDropped() {
        val lib = Library(dir)
        val before = lib.data
        lib.updateEpisode("missing") { it.copy(title = "x") }
        assertTrue(before === lib.data)
    }
}
