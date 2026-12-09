package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.model.Analysis
import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Speaker
import com.slowpixels.compactcast.model.TimedWord
import com.slowpixels.compactcast.model.Turn
import com.slowpixels.compactcast.play.Skip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptFormatTest {

    @Test
    fun endsSentenceIgnoresAbbreviationsAndEllipses() {
        assertTrue(TranscriptFormat.endsSentence("exposed."))
        assertTrue(TranscriptFormat.endsSentence("anyway?"))
        assertTrue(TranscriptFormat.endsSentence("free!"))
        assertTrue(TranscriptFormat.endsSentence("said \"yes.\""))
        assertFalse(TranscriptFormat.endsSentence("Mr."))
        assertFalse(TranscriptFormat.endsSentence("Dr."))
        assertFalse(TranscriptFormat.endsSentence("U.S."))
        assertFalse(TranscriptFormat.endsSentence("J."))
        assertFalse(TranscriptFormat.endsSentence("wait..."))
        assertFalse(TranscriptFormat.endsSentence("1."))
        assertFalse(TranscriptFormat.endsSentence("access"))
    }

    @Test
    fun midSentenceChunksStitchIntoCompleteSentenceParagraphs() {
        val lines = listOf(
            Line(0.0, 4.0, "It poked around and it found"),
            Line(4.0, 8.0, "all these different services that had been set up like mostly AI, like there's I forget begins"),
            Line(8.0, 12.0, "with a B like bench or something. I don't know. There's some like AWS service that basically is"),
            Line(12.0, 16.0, "like a wrapper around AI services. So of course, that's what everybody wants with hack keys is they"),
            Line(16.0, 20.0, "want to use your API keys to access AIs for free."),
        )
        val analysis = Analysis(episodeId = "ep", fileName = "ep.mp3", transcript = lines)
        val blocks = TranscriptFormat.build(analysis, emptyList(), emptyList())
        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()

        // Should become 2 clean sentence-ended paragraphs, never breaking mid-sentence.
        assertEquals(2, paragraphs.size)
        assertTrue(TranscriptFormat.endsSentence(paragraphs[0].text))
        assertTrue(TranscriptFormat.endsSentence(paragraphs[1].text))
        assertTrue(paragraphs[0].text.startsWith("It poked around"))
        assertTrue(paragraphs[1].text.endsWith("access AIs for free."))
    }

    @Test
    fun speakerChangeAndChapterBoundaryForceCleanBreaks() {
        val lines = listOf(
            Line(0.0, 3.0, "Welcome back to the show today."),
            Line(3.0, 6.0, "Glad to be here with you."),
            Line(60.0, 64.0, "Now let's talk about cameras."),
        )
        val analysis = Analysis(
            episodeId = "ep",
            fileName = "ep.mp3",
            transcript = lines,
            speakers = listOf(Speaker(1, "Marco"), Speaker(2, "John")),
            turns = listOf(Turn(0.0, 1), Turn(3.0, 2), Turn(60.0, 1)),
        )
        val chapters = listOf(Chapter(0.0, "Intro"), Chapter(60.0, "Cameras"))
        val blocks = TranscriptFormat.build(analysis, emptyList(), chapters)

        assertTrue(blocks[0] is TranscriptBlock.Heading)
        assertEquals("Intro", (blocks[0] as TranscriptBlock.Heading).chapter.title)
        assertTrue(blocks[1] is TranscriptBlock.Paragraph)
        assertEquals("Marco", (blocks[1] as TranscriptBlock.Paragraph).name)
        assertFalse((blocks[1] as TranscriptBlock.Paragraph).stamp) // Heading already shows 0:00

        assertTrue(blocks[2] is TranscriptBlock.Paragraph)
        assertEquals("John", (blocks[2] as TranscriptBlock.Paragraph).name)

        // Long gap >= 8s adds music note, then Chapter heading, then Marco's new paragraph
        assertTrue(blocks.any { it is TranscriptBlock.Heading && it.chapter.title == "Cameras" })
        val cameraIdx = blocks.indexOfFirst { it is TranscriptBlock.Heading && it.chapter.title == "Cameras" }
        assertTrue(blocks[cameraIdx + 1] is TranscriptBlock.Paragraph)
        assertEquals("Marco", (blocks[cameraIdx + 1] as TranscriptBlock.Paragraph).name)
    }

    @Test
    fun currentPlayableIndexSkipsChapterHeadings() {
        val blocks = listOf(
            TranscriptBlock.Heading(Chapter(0.0, "Opening")),
            TranscriptBlock.Paragraph(0.0, 10.0, "Hello world.", listOf(SpokenPiece(0.0, 10.0, "Hello world.", 0, 12)), false, false),
            TranscriptBlock.Heading(Chapter(10.0, "Next")),
            TranscriptBlock.Paragraph(10.0, 20.0, "Second part.", listOf(SpokenPiece(10.0, 20.0, "Second part.", 0, 12)), false, false),
        )
        assertEquals(1, TranscriptFormat.currentPlayableIndex(blocks, 0.0))
        assertEquals(3, TranscriptFormat.currentPlayableIndex(blocks, 10.0))
    }

    @Test
    fun spokenCharCountAndSeekTimeAtOffsetWorkWithAndWithoutWords() {
        val words1 = listOf(
            TimedWord("First", 0.0, 0.5),
            TimedWord("sentence.", 0.5, 1.0),
        )
        val words2 = listOf(
            TimedWord("Second", 1.2, 1.8),
            TimedWord("one.", 1.8, 2.4),
        )
        val p = TranscriptBlock.Paragraph(
            start = 0.0,
            end = 2.4,
            text = "First sentence. Second one.",
            pieces = listOf(
                SpokenPiece(0.0, 1.0, "First sentence.", 0, 15, words1),
                SpokenPiece(1.2, 2.4, "Second one.", 16, 27, words2),
            ),
            stamp = false,
            music = false,
        )
        assertEquals(5, TranscriptFormat.spokenCharCount(p, 0.2)) // "First"
        assertEquals(15, TranscriptFormat.spokenCharCount(p, 1.1)) // "First sentence."
        assertEquals(22, TranscriptFormat.spokenCharCount(p, 1.5)) // "First sentence. Second"
        assertEquals(27, TranscriptFormat.spokenCharCount(p, 2.5)) // full paragraph

        assertEquals(0.0, TranscriptFormat.seekTimeAtOffset(p, 3), 0.001)
        assertEquals(1.2, TranscriptFormat.seekTimeAtOffset(p, 20), 0.001)
    }

    @Test
    fun cutsFlushOpenParagraphCleanly() {
        val lines = listOf(
            Line(0.0, 3.0, "Before the ad"),
            Line(10.0, 15.0, "Buy our mattress today."),
            Line(20.0, 24.0, "And now back to the show."),
        )
        val analysis = Analysis(episodeId = "ep", fileName = "ep.mp3", transcript = lines)
        val skips = listOf(Skip("s1", 9.0, 18.0, "ad", "Sponsor"))
        val blocks = TranscriptFormat.build(analysis, skips, emptyList())

        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is TranscriptBlock.Paragraph)
        assertTrue(blocks[1] is TranscriptBlock.Cut)
        assertTrue(blocks[2] is TranscriptBlock.Paragraph)
    }

    @Test
    fun cleanListeningPreservesOffsetsAndWordHighlightAcrossExpandedWords() {
        // 3-letter words expand from 3 to 4 chars when masked: "God" -> "G***", "ass" -> "a***".
        val lines = listOf(
            Line(0.0, 2.0, "Oh my God, that was wild."),
            Line(2.2, 4.0, "What an ass he was."),
        )
        val wordTimings = listOf(
            TimedWord("Oh", 0.0, 0.3),
            TimedWord("my", 0.3, 0.6),
            TimedWord("God,", 0.6, 1.0),
            TimedWord("that", 1.0, 1.3),
            TimedWord("was", 1.3, 1.6),
            TimedWord("wild.", 1.6, 2.0),
            TimedWord("What", 2.2, 2.5),
            TimedWord("an", 2.5, 2.8),
            TimedWord("ass", 2.8, 3.2),
            TimedWord("he", 3.2, 3.5),
            TimedWord("was.", 3.5, 4.0),
        )
        val analysis = Analysis(
            episodeId = "ep",
            fileName = "ep.mp3",
            transcript = lines,
            wordTimings = wordTimings,
        )
        val blocks = TranscriptFormat.build(
            analysis = analysis,
            skips = emptyList(),
            chapters = emptyList(),
            clean = true,
            godsName = true,
        )
        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()
        assertEquals(1, paragraphs.size)
        val p = paragraphs.single()
        assertEquals("Oh my G***, that was wild. What an a*** he was.", p.text)
        assertEquals(2, p.pieces.size)
        for (piece in p.pieces) {
            assertEquals(piece.text, p.text.substring(piece.charStart, piece.charEnd))
        }

        // Word-by-word highlight stays snapped to whole censored tokens and reaches full length at end.
        assertEquals("Oh my G***,".length, TranscriptFormat.spokenCharCount(p, 0.7))
        assertEquals("Oh my G***, that was wild.".length, TranscriptFormat.spokenCharCount(p, 2.0))
        assertEquals("Oh my G***, that was wild. What an a***".length, TranscriptFormat.spokenCharCount(p, 2.9))
        assertEquals(p.text.length, TranscriptFormat.spokenCharCount(p, 4.0))

        // Tap-to-seek offsets stay aligned after the 3-letter -> 4-char expansions.
        assertEquals(0.0, TranscriptFormat.seekTimeAtOffset(p, 25), 0.001)
        assertEquals(2.2, TranscriptFormat.seekTimeAtOffset(p, 27), 0.001)
        assertEquals(2.2, TranscriptFormat.seekTimeAtOffset(p, 35), 0.001)
    }

    @Test
    fun cleanListeningCensorsCrossLinePhraseAndCuts() {
        val lines = listOf(
            Line(0.0, 1.0, "Oh my"),
            Line(1.0, 2.0, "God! That was wild."),
            Line(5.0, 9.0, "Don't be an ass, buy now."),
        )
        val analysis = Analysis(episodeId = "ep", fileName = "ep.mp3", transcript = lines)
        val skips = listOf(Skip("s1", 4.5, 10.0, "ad", "Sponsor"))
        val blocks = TranscriptFormat.build(analysis, skips, emptyList(), clean = true, godsName = true)

        assertEquals(2, blocks.size)
        val p = blocks[0] as TranscriptBlock.Paragraph
        assertEquals("Oh my G***! That was wild.", p.text)
        for (piece in p.pieces) {
            assertEquals(piece.text, p.text.substring(piece.charStart, piece.charEnd))
        }
        val cut = blocks[1] as TranscriptBlock.Cut
        assertEquals("Don't be an a***, buy now.", cut.text)
    }

    @Test
    fun sentenceLevelTurnInsideSingleRawLineSplitsCleanly() {
        // Two speakers merged into one raw Whisper line; word timings allow splitting into two atoms.
        val lines = listOf(
            Line(10.0, 15.0, "That John asked me to read. All right, pause here."),
        )
        val wordTimings = listOf(
            TimedWord("That", 10.0, 10.4),
            TimedWord("John", 10.4, 10.8),
            TimedWord("asked", 10.8, 11.2),
            TimedWord("me", 11.2, 11.5),
            TimedWord("to", 11.5, 11.8),
            TimedWord("read.", 11.8, 12.3),
            TimedWord("All", 12.8, 13.2),
            TimedWord("right,", 13.2, 13.7),
            TimedWord("pause", 13.7, 14.3),
            TimedWord("here.", 14.3, 15.0),
        )
        val analysis = Analysis(
            episodeId = "ep",
            fileName = "ep.mp3",
            transcript = lines,
            wordTimings = wordTimings,
            speakers = listOf(Speaker(1, "Casey Liss"), Speaker(2, "John Siracusa")),
            turns = listOf(Turn(10.0, 1), Turn(12.8, 2)),
        )
        val blocks = TranscriptFormat.build(analysis, emptyList(), emptyList())
        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()
        assertEquals(2, paragraphs.size)
        assertEquals("Casey Liss", paragraphs[0].name)
        assertEquals("That John asked me to read.", paragraphs[0].text)
        assertEquals("John Siracusa", paragraphs[1].name)
        assertEquals("All right, pause here.", paragraphs[1].text)
    }

    @Test
    fun nullToSpeakerTransitionAndResumingAfterHeadingCutMusicShowLabel() {
        val lines = listOf(
            Line(0.0, 3.0, "Opening instrumental lead-in."),
            Line(3.2, 6.0, "Hello everyone, welcome back."),
            Line(7.0, 10.0, "Now into the main topic."),
            Line(12.0, 16.0, "Sponsor message goes here."),
            Line(17.0, 20.0, "Back from the sponsor."),
            Line(32.0, 35.0, "Back after a long music break."),
        )
        val analysis = Analysis(
            episodeId = "ep",
            fileName = "ep.mp3",
            transcript = lines,
            speakers = listOf(Speaker(1, "Casey Liss")),
            // Turn starts on line 1 (3.2), so line 0 has null speaker -> tests null -> non-null break!
            turns = listOf(Turn(3.2, 1)),
        )
        val skips = listOf(Skip("ad1", 11.5, 16.5, "Factor", "ad"))
        val chapters = listOf(Chapter(7.0, "Main Topic"))
        val blocks = TranscriptFormat.build(analysis, skips, chapters)

        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()
        assertEquals(5, paragraphs.size)
        // Line 0: null speaker
        assertEquals(null, paragraphs[0].who)
        assertEquals(null, paragraphs[0].name)
        // Line 1: null -> Casey Liss transition MUST show label
        assertEquals(1, paragraphs[1].who)
        assertEquals("Casey Liss", paragraphs[1].name)
        // Line 2: same speaker right after Chapter Heading MUST re-emit label
        assertEquals("Casey Liss", paragraphs[2].name)
        // Line 4: same speaker right after Ad Cut MUST re-emit label
        assertEquals("Casey Liss", paragraphs[3].name)
        // Line 5: same speaker right after Music gap (>= 8s) MUST re-emit label
        assertEquals("Casey Liss", paragraphs[4].name)
    }
}
