package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Published
import com.slowpixels.compactcast.model.Speaker
import com.slowpixels.compactcast.model.Turn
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
            Line(4.0, 8.0, "all these different services that had been set up, like there's I forget begins"),
            Line(8.0, 12.0, "with a B like bench or something. I don't know. There's some like cloud service that basically is"),
            Line(12.0, 16.0, "like a wrapper around other services. So of course, that's what everybody wants with stolen keys is they"),
            Line(16.0, 20.0, "want to use your keys to get things for free."),
        )
        val blocks = TranscriptFormat.build(Published(transcript = lines), emptyList(), follows = true)
        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()

        // Two clean sentence-ended paragraphs, never breaking mid-sentence.
        assertEquals(2, paragraphs.size)
        assertTrue(TranscriptFormat.endsSentence(paragraphs[0].text))
        assertTrue(TranscriptFormat.endsSentence(paragraphs[1].text))
        assertTrue(paragraphs[0].text.startsWith("It poked around"))
        assertTrue(paragraphs[1].text.endsWith("things for free."))
    }

    @Test
    fun speakerChangeAndChapterBoundaryForceCleanBreaks() {
        val lines = listOf(
            Line(0.0, 3.0, "Welcome back to the show today."),
            Line(3.0, 6.0, "Glad to be here with you."),
            Line(60.0, 64.0, "Now let's talk about cameras."),
        )
        val published = Published(
            transcript = lines,
            speakers = listOf(Speaker(1, "Marco"), Speaker(2, "John")),
            turns = listOf(Turn(0.0, 1), Turn(3.0, 2), Turn(60.0, 1)),
        )
        val chapters = listOf(Chapter(0.0, "Intro"), Chapter(60.0, "Cameras"))
        val blocks = TranscriptFormat.build(published, chapters, follows = true)

        assertTrue(blocks[0] is TranscriptBlock.Heading)
        assertEquals("Intro", (blocks[0] as TranscriptBlock.Heading).chapter.title)
        assertTrue(blocks[1] is TranscriptBlock.Paragraph)
        assertEquals("Marco", (blocks[1] as TranscriptBlock.Paragraph).name)
        assertFalse((blocks[1] as TranscriptBlock.Paragraph).stamp) // the heading already shows 0:00

        assertTrue(blocks[2] is TranscriptBlock.Paragraph)
        assertEquals("John", (blocks[2] as TranscriptBlock.Paragraph).name)

        // A long gap (8 s or more) adds a music mark, then the chapter heading, then Marco's new paragraph.
        val cameraIdx = blocks.indexOfFirst { it is TranscriptBlock.Heading && it.chapter.title == "Cameras" }
        assertTrue(cameraIdx > 0)
        assertTrue(blocks[cameraIdx + 1] is TranscriptBlock.Paragraph)
        assertEquals("Marco", (blocks[cameraIdx + 1] as TranscriptBlock.Paragraph).name)
    }

    @Test
    fun aTranscriptThatDoesNotFollowIsOnlyParagraphs() {
        val lines = listOf(
            Line(0.0, 3.0, "Welcome back to the show today."),
            Line(3.0, 6.0, "Glad to be here with you."),
            Line(60.0, 64.0, "Now let's talk about cameras."),
            Line(130.0, 134.0, "And that's the show."),
        )
        val published = Published(transcript = lines, speakers = listOf(Speaker(1, "Marco")), turns = listOf(Turn(0.0, 1)))
        val blocks = TranscriptFormat.build(published, listOf(Chapter(60.0, "Cameras")), follows = false)
        // No headings, no minute marks, no music: its times are another copy's.
        assertTrue(blocks.all { it is TranscriptBlock.Paragraph })
        assertTrue(blocks.filterIsInstance<TranscriptBlock.Paragraph>().none { it.stamp })
        assertEquals("Marco", (blocks[0] as TranscriptBlock.Paragraph).name)
        assertTrue(blocks.joinToString(" ") { (it as TranscriptBlock.Paragraph).text }.endsWith("And that's the show."))
    }

    @Test
    fun aTranscriptWithNoTimesIsItsOwnParagraphs() {
        val reading = listOf("First paragraph.", "Second paragraph.", "Third.")
        val blocks = TranscriptFormat.build(Published(reading = reading), emptyList(), follows = false)
        assertEquals(reading, blocks.map { (it as TranscriptBlock.Paragraph).text })
    }

    @Test
    fun currentPlayableIndexSkipsChapterHeadings() {
        val blocks = listOf(
            TranscriptBlock.Heading(Chapter(0.0, "Opening")),
            TranscriptBlock.Paragraph(0.0, 10.0, "Hello world.", listOf(SpokenPiece(0.0, 10.0, "Hello world.", 0, 12)), false),
            TranscriptBlock.Heading(Chapter(10.0, "Next")),
            TranscriptBlock.Paragraph(10.0, 20.0, "Second part.", listOf(SpokenPiece(10.0, 20.0, "Second part.", 0, 12)), false),
        )
        assertEquals(1, TranscriptFormat.currentPlayableIndex(blocks, 0.0))
        assertEquals(3, TranscriptFormat.currentPlayableIndex(blocks, 10.0))
    }

    @Test
    fun spokenCharCountAndSeekTimeAtOffset() {
        val p = TranscriptBlock.Paragraph(
            start = 0.0,
            end = 2.4,
            text = "First sentence. Second one.",
            pieces = listOf(
                SpokenPiece(0.0, 1.0, "First sentence.", 0, 15),
                SpokenPiece(1.2, 2.4, "Second one.", 16, 27),
            ),
            stamp = false,
        )
        assertEquals(5, TranscriptFormat.spokenCharCount(p, 0.2)) // "First"
        assertEquals(15, TranscriptFormat.spokenCharCount(p, 1.1)) // "First sentence."
        assertEquals(22, TranscriptFormat.spokenCharCount(p, 1.5)) // "First sentence. Second"
        assertEquals(27, TranscriptFormat.spokenCharCount(p, 2.5)) // the whole paragraph

        assertEquals(0.0, TranscriptFormat.seekTimeAtOffset(p, 3), 0.001)
        assertEquals(1.2, TranscriptFormat.seekTimeAtOffset(p, 20), 0.001)
    }

    @Test
    fun aSpeakersTurnInsideOneLineSplitsAtTheSentence() {
        val lines = listOf(Line(10.0, 15.0, "That John asked me to read. All right, pause here."))
        val published = Published(
            transcript = lines,
            speakers = listOf(Speaker(1, "Casey Liss"), Speaker(2, "John Siracusa")),
            // Each sentence timed by its share of the line: the second starts at 12.7 s.
            turns = listOf(Turn(10.0, 1), Turn(12.6, 2)),
        )
        val paragraphs = TranscriptFormat.build(published, emptyList(), follows = true).filterIsInstance<TranscriptBlock.Paragraph>()
        assertEquals(2, paragraphs.size)
        assertEquals("Casey Liss", paragraphs[0].name)
        assertEquals("That John asked me to read.", paragraphs[0].text)
        assertEquals("John Siracusa", paragraphs[1].name)
        assertEquals("All right, pause here.", paragraphs[1].text)
    }

    @Test
    fun theSpeakersNameComesBackAfterAHeadingOrAMusicGap() {
        val lines = listOf(
            Line(0.0, 3.0, "Opening instrumental lead-in."),
            Line(3.2, 6.0, "Hello everyone, welcome back."),
            Line(7.0, 10.0, "Now into the main topic."),
            Line(22.0, 25.0, "Back after a long music break."),
        )
        val published = Published(
            transcript = lines,
            speakers = listOf(Speaker(1, "Casey Liss")),
            // The first turn starts on line 1 (3.2), so line 0 has no speaker.
            turns = listOf(Turn(3.2, 1)),
        )
        val blocks = TranscriptFormat.build(published, listOf(Chapter(7.0, "Main Topic")), follows = true)

        val paragraphs = blocks.filterIsInstance<TranscriptBlock.Paragraph>()
        assertEquals(4, paragraphs.size)
        assertEquals(null, paragraphs[0].who)
        assertEquals(null, paragraphs[0].name)
        // No speaker -> Casey: the name shows.
        assertEquals("Casey Liss", paragraphs[1].name)
        // The same speaker right after a chapter heading: shown again.
        assertEquals("Casey Liss", paragraphs[2].name)
        // The same speaker after a long gap (8 s or more): shown again.
        assertEquals("Casey Liss", paragraphs[3].name)
        assertTrue(blocks.any { it is TranscriptBlock.Music })
    }
}
