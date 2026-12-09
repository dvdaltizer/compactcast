package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.model.Prefs
import com.slowpixels.compactcast.model.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * "Only the newest 5": the episodes got as is before AI editing was set up are asked for once per set-up, not at every
 * start of the tool's process (David, Dec 8).
 */
class BacklogTest {
    @get:Rule val tmp = TemporaryFolder()

    private val both = "ai=true,transcription=true"
    private val groqOnly = "ai=false,transcription=true"

    @Test fun takenOnceWhenSetUp() {
        val first = WorkService.backlog(aiReady = true, transcribes = true, takenFor = "")
        assertTrue(first.take)
        assertEquals(both, first.takenFor)
        // Every start after that, with the same set-up: nothing more.
        repeat(5) {
            val again = WorkService.backlog(aiReady = true, transcribes = true, takenFor = first.takenFor)
            assertFalse(again.take)
            assertEquals(both, again.takenFor)
        }
    }

    @Test fun nothingSetUpTakesNothingAndForgets() {
        assertEquals(WorkService.Backlog(false, ""), WorkService.backlog(false, false, ""))
        assertEquals(WorkService.Backlog(false, ""), WorkService.backlog(false, false, null))
        // The keys were taken out: what was remembered goes, so setting up again takes a fresh few.
        val cleared = WorkService.backlog(false, false, both)
        assertEquals(WorkService.Backlog(false, ""), cleared)
        assertTrue(WorkService.backlog(true, true, cleared.takenFor).take)
    }

    @Test fun eachHalfOfTheSetUpTakesItsOwn() {
        // The Groq key first: Transcript only shows can go. Then the editor: the rest can.
        val groq = WorkService.backlog(aiReady = false, transcribes = true, takenFor = "")
        assertEquals(WorkService.Backlog(true, groqOnly), groq)
        val ai = WorkService.backlog(aiReady = true, transcribes = true, takenFor = groq.takenFor)
        assertEquals(WorkService.Backlog(true, both), ai)
    }

    @Test fun losingTheEditorTakesNothingAndGettingItBackTakesAgain() {
        val lost = WorkService.backlog(aiReady = false, transcribes = true, takenFor = both)
        assertEquals(WorkService.Backlog(false, groqOnly), lost)
        assertTrue(WorkService.backlog(aiReady = true, transcribes = true, takenFor = lost.takenFor).take)
    }

    @Test fun anInstallFromBeforeIsNotedWithoutOneMore() {
        // Never saved, and already set up: its backlog was taken when it was set up (and at every start since).
        val old = WorkService.backlog(aiReady = true, transcribes = true, takenFor = null)
        assertEquals(WorkService.Backlog(false, both), old)
        assertFalse(WorkService.backlog(true, true, old.takenFor).take)
    }

    @Test fun whatItWasTakenForIsSavedAndReadBack() {
        val file = File(tmp.newFolder(), "settings.properties")
        val s1 = Settings(file)
        assertNull(s1.plainBacklogFor)
        s1.plainBacklogFor = both
        // Saving any other setting leaves it be.
        s1.update { it.copy(speed = 1.5f) }
        val s2 = Settings(file)
        assertEquals(both, s2.plainBacklogFor)
        s2.plainBacklogFor = ""
        // Cleared is still "saved": it isn't taken for an install from before.
        assertEquals("", Settings(file).plainBacklogFor)
        assertTrue(Prefs(file).contains("plainBacklogFor"))
    }
}
