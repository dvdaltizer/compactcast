package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.model.EditState
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.ShowRules
import com.slowpixels.compactcast.model.mode
import com.slowpixels.compactcast.model.withMode
import com.slowpixels.compactcast.play.PlayerHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Instant-play streaming availability, zero-AI degradation, mid-edit Show Settings re-evaluation, and stream restore. */
class InstantPlayTest {

    private fun episode(
        id: String = "ep1",
        audioUrl: String = "https://cdn.example.com/ep1.mp3",
        localFile: String? = null,
        state: EditState = EditState(),
        editRequested: Boolean = false,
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
        editRequested = editRequested,
        played = played,
        lastPlayedAt = lastPlayedAt,
    )

    @Test fun uneditedAndBusyEpisodesAreImmediatelyPlayableViaStream() {
        val unedited = episode(localFile = null, state = EditState("none"))
        val queued = episode(localFile = null, state = EditState("queued"), editRequested = true)
        val running = episode(localFile = null, state = EditState("running", "Editing with Gemini", 0.42), editRequested = true)
        val downloadedNoUrl = episode(audioUrl = "", localFile = "ep1.mp3", state = EditState("done"))
        val unplayable = episode(audioUrl = "   ", localFile = null, state = EditState("none"))

        assertTrue(unedited.canPlay)
        assertTrue(queued.canPlay)
        assertTrue(running.canPlay)
        assertTrue(downloadedNoUrl.canPlay)
        assertFalse(unplayable.canPlay)
    }

    @Test fun autoRequestEditRespectsExplicitUserStop() {
        val fresh = episode(state = EditState("none"), editRequested = false)
        val queued = episode(state = EditState("queued"), editRequested = true)
        val done = episode(state = EditState("done"), editRequested = true)
        val failed = episode(state = EditState("failed"), editRequested = true)

        assertTrue(Actions.shouldAutoRequestEdit(fresh, wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoRequestEdit(fresh, wasStoppedByUser = true))
        assertFalse(Actions.shouldAutoRequestEdit(queued, wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoRequestEdit(done, wasStoppedByUser = false))
        assertFalse(Actions.shouldAutoRequestEdit(failed, wasStoppedByUser = false))
    }

    @Test fun followedFeedbackMatchesActualNewEpisodesPolicy() {
        assertEquals(S.light_following, Actions.followedSentence("ask", "edit", queuedNewest = true))
        assertEquals(S.light_following, Actions.followedSentence("ignore", "edit", queuedNewest = true))
        assertEquals(S.light_following, Actions.followedSentence("autoEdit", "edit", queuedNewest = false))

        assertEquals(S.app_following_editing, Actions.followedSentence("autoEdit", "edit", queuedNewest = true))
        assertEquals(S.app_following_downloading, Actions.followedSentence("autoEdit", "asIs", queuedNewest = true))
        assertEquals(S.app_following_adding_chapters, Actions.followedSentence("autoEdit", "chapters", queuedNewest = true))
        assertEquals(S.app_following_transcribing, Actions.followedSentence("autoEdit", "transcript", queuedNewest = true))
    }

    @Test fun zeroAiKeysGracefullyDegradeEveryModeToAsIsWithoutErrors() {
        for (mode in listOf("edit", "chapters", "transcript")) {
            val rules = ShowRules(scripture = mode == "edit").withMode(mode)
            val plan = WorkService.planStep(rules, hasShowChapters = false, geminiKey = "", groqKey = "")
            assertTrue("Expected plain=true for mode=$mode without keys", plan.plain)
            assertEquals("asIs", plan.rules.mode)
            assertFalse(plan.rules.scripture)
            assertFalse(plan.needsTranscript)
            assertFalse(plan.needsAi)
        }

        // An explicit Play-as-is show never needs setup even with zero keys.
        val asIsPlan = WorkService.planStep(ShowRules().withMode("asIs"), hasShowChapters = false, geminiKey = "", groqKey = "")
        assertFalse(asIsPlan.plain)
        assertEquals("asIs", asIsPlan.rules.mode)
        assertFalse(asIsPlan.needsTranscript)
        assertFalse(asIsPlan.needsAi)
    }

    @Test fun partialAiKeysOnlyRunSupportedSteps() {
        // Groq-only: transcript mode works without Gemini; edit/chapters degrade to asIs.
        val transcriptPlan = WorkService.planStep(ShowRules().withMode("transcript"), hasShowChapters = false, geminiKey = "", groqKey = "gsk_test")
        assertFalse(transcriptPlan.plain)
        assertEquals("transcript", transcriptPlan.rules.mode)
        assertTrue(transcriptPlan.needsTranscript)
        assertFalse(transcriptPlan.needsAi)

        val editWithoutGemini = WorkService.planStep(ShowRules().withMode("edit"), hasShowChapters = false, geminiKey = "", groqKey = "gsk_test")
        assertTrue(editWithoutGemini.plain)
        assertEquals("asIs", editWithoutGemini.rules.mode)
        assertFalse(editWithoutGemini.needsTranscript)
        assertFalse(editWithoutGemini.needsAi)

        // Gemini-only (missing Groq): everything degrades to asIs so Groq never errors.
        val editWithoutGroq = WorkService.planStep(ShowRules().withMode("edit"), hasShowChapters = false, geminiKey = "AIza_test", groqKey = "")
        assertTrue(editWithoutGroq.plain)
        assertEquals("asIs", editWithoutGroq.rules.mode)
        assertFalse(editWithoutGroq.needsTranscript)
        assertFalse(editWithoutGroq.needsAi)
    }

    @Test fun midEditShowSettingsChangeReEvaluatesBeforeTranscriptionAndAiEdit() {
        val initial = ShowRules().withMode("edit")
        val initialPlan = WorkService.planStep(initial, hasShowChapters = true, geminiKey = "AIza_test", groqKey = "gsk_test")
        assertTrue(initialPlan.needsTranscript)
        assertTrue(initialPlan.needsAi)

        // User changes Show Settings to "Play as is" while episode is downloading or transcribing:
        val asIsPlan = WorkService.planStep(initial.withMode("asIs"), hasShowChapters = true, geminiKey = "AIza_test", groqKey = "gsk_test")
        assertFalse(asIsPlan.needsTranscript)
        assertFalse(asIsPlan.needsAi)
        // Download itself continues cleanly; once downloaded, active Groq or Gemini step is replanned immediately.
        assertFalse(WorkService.shouldReplanOnRulesChange("Downloading", isDownloaded = false, plan = asIsPlan))
        assertTrue(WorkService.shouldReplanOnRulesChange("Transcribing with Groq", isDownloaded = true, plan = asIsPlan))
        assertTrue(WorkService.shouldReplanOnRulesChange("Editing with Gemini", isDownloaded = true, plan = asIsPlan))

        // User changes Show Settings to "Chapters only" on a show that already has show chapters:
        val chaptersPlan = WorkService.planStep(initial.withMode("chapters"), hasShowChapters = true, geminiKey = "AIza_test", groqKey = "gsk_test")
        assertFalse(chaptersPlan.needsTranscript)
        assertFalse(chaptersPlan.needsAi)
        assertTrue(WorkService.shouldReplanOnRulesChange("Transcribing with Groq", isDownloaded = true, plan = chaptersPlan))

        // User changes Show Settings to "Transcript only" mid-edit: keep Groq running, abort Gemini step.
        val transcriptPlan = WorkService.planStep(initial.withMode("transcript"), hasShowChapters = true, geminiKey = "AIza_test", groqKey = "gsk_test")
        assertTrue(transcriptPlan.needsTranscript)
        assertFalse(transcriptPlan.needsAi)
        assertFalse(WorkService.shouldReplanOnRulesChange("Transcribing with Groq", isDownloaded = true, plan = transcriptPlan))
        assertTrue(WorkService.shouldReplanOnRulesChange("Editing with Gemini", isDownloaded = true, plan = transcriptPlan))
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
