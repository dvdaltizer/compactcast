package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Scripture
import com.slowpixels.compactcast.model.ScriptureRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptureUiTest {
    private val psalmRefs = listOf(
        ScriptureRef(
            start = 100.0,
            end = 108.0,
            reference = "Psalm 23:1",
            text = "The Lord is my shepherd; I shall not want.",
            translation = "ESV",
        ),
        ScriptureRef(
            start = 112.0,
            end = 122.0,
            reference = "Psalm 23:2",
            text = "He makes me lie down in green pastures. He leads me beside still waters.",
            translation = "ESV",
        ),
        ScriptureRef(
            start = 200.0,
            end = 212.0,
            reference = "Psalm 23:4",
            text = "Even though I walk through the valley of the shadow of death, I will fear no evil, for you are with me.",
            translation = "ESV",
        ),
    )

    private val passages = Scripture.passages(psalmRefs)

    @Test
    fun passageEndTracksActivePassageAndGraceWindow() {
        assertEquals(2, passages.size)
        assertEquals(-1.0, passageEnd(passages, 50.0), 0.001)
        assertEquals(122.0, passageEnd(passages, 100.0), 0.001)
        assertEquals(122.0, passageEnd(passages, 110.0), 0.001)
        assertEquals(122.0, passageEnd(passages, 136.5), 0.001)
        assertEquals(-1.0, passageEnd(passages, 140.0), 0.001)
        assertEquals(212.0, passageEnd(passages, 205.0), 0.001)
    }

    @Test
    fun activeStateHoldsBetweenVersesAndLingersAfterLastVerse() {
        // Exactly inside verse 1.
        val v1 = activeScriptureState(psalmRefs, passages, position = 103.0, fullPage = false, hold = null, readerHold = null, closedUntil = -1.0)
        assertEquals(0, v1.nowPassage)
        assertEquals(0, v1.nowRefIndex)
        assertEquals(0, v1.cardRefIndex)
        assertNull(v1.readerPassageIndex)
        assertTrue(v1.canFollow)
        assertFalse(v1.closedNow)

        // Pause of 2 seconds between verse 1 (ends 108) and verse 2 (starts 112): stays on verse 1 with zero flicker.
        val gap = activeScriptureState(psalmRefs, passages, position = 110.0, fullPage = false, hold = null, readerHold = null, closedUntil = -1.0)
        assertEquals(0, gap.nowPassage)
        assertEquals(0, gap.nowRefIndex)
        assertEquals(0, gap.cardRefIndex)

        // Linger window (within 10 s after verse 2 ends at 122): keeps verse 2 visible.
        val linger = activeScriptureState(psalmRefs, passages, position = 130.0, fullPage = false, hold = null, readerHold = null, closedUntil = -1.0)
        assertEquals(0, linger.nowPassage)
        assertEquals(1, linger.nowRefIndex)
        assertEquals(1, linger.cardRefIndex)

        // After linger expires (>= 122 + 10): clears back to artwork.
        val after = activeScriptureState(psalmRefs, passages, position = 132.5, fullPage = false, hold = null, readerHold = null, closedUntil = -1.0)
        assertEquals(-1, after.nowPassage)
        assertEquals(-1, after.nowRefIndex)
        assertNull(after.cardRefIndex)
        assertFalse(after.canFollow)
    }

    @Test
    fun closingWithCloseUntilDismissesCurrentPassageAndReopensOnNext() {
        val dismissedAt = passageEnd(passages, 105.0)
        assertEquals(122.0, dismissedAt, 0.001)

        // Still inside passage 0 (verse 2 starts at 112 < 122): stays closed and exposes closedNow = true.
        val stillClosed = activeScriptureState(psalmRefs, passages, position = 115.0, fullPage = false, hold = null, readerHold = null, closedUntil = dismissedAt)
        assertNull(stillClosed.cardRefIndex)
        assertNull(stillClosed.readerPassageIndex)
        assertTrue(stillClosed.closedNow)

        // Full-page mode also respects closedUntil.
        val closedFull = activeScriptureState(psalmRefs, passages, position = 115.0, fullPage = true, hold = null, readerHold = null, closedUntil = dismissedAt)
        assertNull(closedFull.readerPassageIndex)
        assertTrue(closedFull.closedNow)

        // Tapping "Show scripture" resets closedUntil to -1.0 and restores the reading immediately.
        val reopened = activeScriptureState(psalmRefs, passages, position = 115.0, fullPage = true, hold = null, readerHold = null, closedUntil = -1.0)
        assertEquals(0, reopened.readerPassageIndex)
        assertFalse(reopened.closedNow)

        // Moving on to passage 1 (starts at 200 >= 122) automatically re-opens scripture!
        val nextPassage = activeScriptureState(psalmRefs, passages, position = 201.0, fullPage = false, hold = null, readerHold = null, closedUntil = dismissedAt)
        assertEquals(1, nextPassage.nowPassage)
        assertEquals(2, nextPassage.cardRefIndex)
        assertFalse(nextPassage.closedNow)
    }

    @Test
    fun heldCardAndReaderSurvivePastLingerAndGuardOutOfBounds() {
        // Playback moved past passage 0 linger, but card is held on ref 1 page 1 -> stays visible with canFollow = false ("Done").
        val heldCard = activeScriptureState(psalmRefs, passages, position = 150.0, fullPage = false, hold = 1 to 1, readerHold = null, closedUntil = -1.0)
        assertEquals(1, heldCard.cardRefIndex)
        assertEquals(1, heldCard.cardHeldPage)
        assertFalse(heldCard.canFollow)

        // Held reader on passage 1 page 2 while playback is elsewhere -> opens reader at passage 1 page 2.
        val heldReader = activeScriptureState(psalmRefs, passages, position = 50.0, fullPage = false, hold = null, readerHold = 1 to 2, closedUntil = -1.0)
        assertEquals(1, heldReader.readerPassageIndex)
        assertEquals(2, heldReader.readerHeldPage)
        assertFalse(heldReader.canFollow)

        // Stale out-of-bounds hold after a re-edit is safely ignored.
        val stale = activeScriptureState(psalmRefs, passages, position = 50.0, fullPage = false, hold = 99 to 0, readerHold = 99 to 0, closedUntil = -1.0)
        assertNull(stale.cardRefIndex)
        assertNull(stale.readerPassageIndex)
    }

    @Test
    fun convertHoldBetweenCardAndFullPageModes() {
        // Card ref 1 belongs to passage 0 -> expands to readerHold (0, 0).
        val (h1, r1) = convertHoldForMode(toFullPage = true, passages = passages, hold = 1 to 2, readerHold = null)
        assertNull(h1)
        assertEquals(0 to 0, r1)

        // Card ref 2 belongs to passage 1 -> expands to readerHold (1, 0).
        val (h2, r2) = convertHoldForMode(toFullPage = true, passages = passages, hold = 2 to 0, readerHold = null)
        assertNull(h2)
        assertEquals(1 to 0, r2)

        // Reader passage 1 -> collapses to card hold (passages[1].first = 2, 0).
        val (h3, r3) = convertHoldForMode(toFullPage = false, passages = passages, hold = null, readerHold = 1 to 3)
        assertEquals(2 to 0, h3)
        assertNull(r3)

        // Stale out-of-bounds indices convert safely to nulls.
        val (h4, r4) = convertHoldForMode(toFullPage = false, passages = passages, hold = null, readerHold = 5 to 0)
        assertNull(h4)
        assertNull(r4)
        val (h5, r5) = convertHoldForMode(toFullPage = true, passages = passages, hold = 42 to 0, readerHold = null)
        assertNull(h5)
        assertNull(r5)
    }

    @Test
    fun bibleRefParsingAndTranscriptAlignedPageTiming() {
        assertEquals("Psalm 23" to "4", bibleRefParts("Psalm 23:4"))
        assertEquals("1 Corinthians 13" to "4–7", bibleRefParts(" 1 Corinthians 13:4–7 "))
        assertEquals("Psalms" to "", bibleRefParts("Psalms"))

        val ref = psalmRefs[2]
        val fullText = "Psalm 23\n4\u00A0${ref.text} "
        val startOffset = fullText.indexOf(ref.text)
        val wordRange = startOffset until (startOffset + ref.text.length)
        val targetOffset = fullText.indexOf("I will fear no evil")
        val transcript = listOf(
            Line(200.0, 206.0, "Even though I walk through the valley of the shadow of death"),
            Line(206.5, 212.0, "I will fear no evil for you are with me"),
        )
        val snapped = estimateCharTime(fullText, targetOffset, listOf(wordRange), listOf(ref), transcript)
        assertEquals(206.5, snapped, 0.25)

        // Without transcript lines, cleanly falls back to proportional interpolation inside [start, end].
        val fallback = estimateCharTime(fullText, targetOffset, listOf(wordRange), listOf(ref), emptyList())
        assertTrue(fallback in 204.0..210.0)

        // Page index lookup & card page marks.
        val marks = cardPageMarks(listOf(0 to "first", 50 to "second"), start = 100.0, end = 110.0, textLength = 100)
        assertEquals(listOf(100.0, 105.0), marks)
        assertEquals(0, pageIndexAt(marks, 104.9))
        assertEquals(1, pageIndexAt(marks, 105.0))
    }
}
