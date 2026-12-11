package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Published
import kotlin.math.roundToInt

/**
 * A timed sentence or clause inside a transcript [TranscriptBlock.Paragraph]. Keeps exact start/end times and
 * character bounds inside the paragraph text so live word highlighting and tap-to-seek stay accurate after a show's
 * caption chunks are stitched into readable paragraphs.
 */
data class SpokenPiece(
    val start: Double,
    val end: Double,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
)

/** One visual item in the formatted transcript. */
sealed class TranscriptBlock(val start: Double) {
    /** Chapter title marker placed cleanly before the chapter's first spoken paragraph. */
    class Heading(val chapter: Chapter) : TranscriptBlock(chapter.start)

    /** A bite-sized, sentence-aligned paragraph (roughly 2-5 lines on Light Phone III). */
    class Paragraph(
        start: Double,
        val end: Double,
        val text: String,
        val pieces: List<SpokenPiece>,
        val stamp: Boolean,
        val name: String? = null,
        val who: Int? = null,
    ) : TranscriptBlock(start)

    /** A long stretch with no words (8 s or more): music, most likely. */
    class Music(start: Double) : TranscriptBlock(start)
}

internal object TranscriptFormat {
    private val whitespace = Regex("\\s+")
    private val trailingClosing = Regex("[\"'”’)\\]]+$")
    private val commonAbbreviations = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc",
        "inc", "ltd", "corp", "fig", "no", "vol", "gen", "gov", "sen",
        "rep", "rev", "est", "dept", "approx", "eg", "ie", "e.g", "i.e",
        "u.s", "u.k", "a.m", "p.m",
    )

    private const val MIN_PARAGRAPH_CHARS = 130
    private const val MAX_PARAGRAPH_CHARS = 220
    private const val CLAUSE_BREAK_CHARS = 185
    private const val HARD_PARAGRAPH_CHARS = 205
    private const val PAUSE_BREAK_SECONDS = 1.8
    private const val MUSIC_GAP_SECONDS = 8.0
    private const val STAMP_INTERVAL_SECONDS = 60.0

    /** True when [tokenOrText] ends a real sentence (., ?, !), ignoring abbreviations, initials, ellipses, and numbers. */
    fun endsSentence(tokenOrText: String): Boolean {
        val lastToken = tokenOrText.trim().substringAfterLast(' ')
        val core = lastToken.replace(trailingClosing, "")
        if (core.isEmpty()) return false
        val last = core.last()
        if (last != '.' && last != '?' && last != '!') return false
        if (last == '?' || last == '!') return true
        // Ignore ellipses ("...")
        if (core.endsWith("..")) return false
        val stem = core.dropLast(1)
        if (stem.isEmpty()) return false
        // Ignore numbered list markers ("1.")
        if (stem.all { it.isDigit() }) return false
        // Ignore single-letter initials ("J.", "A.")
        if (stem.length == 1 && stem[0].isLetter()) return false
        val lower = stem.lowercase()
        if (lower in commonAbbreviations) return false
        // Ignore dotted acronyms ("U.S.", "Ph.D.")
        if (lower.contains('.') && lower.split('.').all { it.length <= 2 }) return false
        return true
    }

    /** True when [text] ends on a pause-friendly clause boundary (comma, semicolon, colon, em/en dash). */
    private fun endsClause(text: String): Boolean {
        val core = text.trim().replace(trailingClosing, "")
        if (core.isEmpty()) return false
        return core.last() in charArrayOf(',', ';', ':', '—', '–')
    }

    /** A transcript line's piece before paragraph stitching, already split at sentence ends, timed by its share of the line. */
    private data class Atom(
        val start: Double,
        val end: Double,
        val text: String,
        val speakerId: Int?,
        val speakerName: String?,
    )

    /** Split one [Line] at any sentence ends inside it, so paragraphs never break mid-sentence. */
    private fun splitLineIntoAtoms(line: com.slowpixels.compactcast.model.Line): List<Atom> {
        val cleaned = line.text.trim().replace(whitespace, " ")
        if (cleaned.isEmpty()) return emptyList()
        val tokens = cleaned.split(' ')

        val breakIndices = mutableListOf<Int>()
        for (i in 0 until tokens.lastIndex) {
            if (endsSentence(tokens[i])) breakIndices += i
        }
        if (breakIndices.isEmpty()) {
            return listOf(Atom(line.start, maxOf(line.end, line.start + 0.01), cleaned, null, null))
        }

        val totalChars = cleaned.length.coerceAtLeast(1)
        val duration = maxOf(0.05, line.end - line.start)
        val out = mutableListOf<Atom>()
        var from = 0
        var charCursor = 0
        val ends = breakIndices + tokens.lastIndex
        for (endIdx in ends) {
            val partTokens = tokens.subList(from, endIdx + 1)
            val partText = partTokens.joinToString(" ")
            val startFrac = charCursor.toDouble() / totalChars
            val endFrac = (charCursor + partText.length).coerceAtMost(totalChars).toDouble() / totalChars
            val partStart = line.start + duration * startFrac
            val partEnd = maxOf(partStart + 0.01, line.start + duration * endFrac)
            out += Atom(partStart, partEnd, partText, null, null)
            charCursor += partText.length + 1
            from = endIdx + 1
        }
        return out
    }

    /**
     * Calm, readable transcript blocks from a show's [published] transcript: caption chunks stitched into natural 2-5
     * line paragraphs, speaker labels on paragraph boundaries, and, while it [follows] the sound, the [chapters] as
     * headings, minute marks and long wordless stretches. A transcript that doesn't follow (timed to another copy of the
     * sound) is only paragraphs, to read; one with no times at all is its own paragraphs as they are.
     */
    fun build(published: Published, chapters: List<Chapter>, follows: Boolean): List<TranscriptBlock> {
        val transcript = published.transcript
        if (transcript.isEmpty()) return published.reading.mapIndexed { i, text ->
            TranscriptBlock.Paragraph(i.toDouble(), i.toDouble(), text, emptyList(), stamp = false)
        }
        val turns = published.turns.sortedBy { it.start }
        val sortedChapters = if (follows) chapters.sortedBy { it.start } else emptyList()

        var turnIdx = -1
        var chapterIdx = 0
        var lastStamp = Double.NEGATIVE_INFINITY
        var lastLineEnd = 0.0
        var lastEmittedSpeaker: Int? = null
        val labels = HashMap<Int, String>()

        val out = mutableListOf<TranscriptBlock>()
        val buf = mutableListOf<Atom>()
        var bufChars = 0

        fun flushParagraph() {
            if (buf.isEmpty()) return
            val first = buf.first()
            val last = buf.last()
            val sb = StringBuilder(bufChars + buf.size)
            val pieces = ArrayList<SpokenPiece>(buf.size)
            for (atom in buf) {
                if (sb.isNotEmpty()) sb.append(' ')
                val cStart = sb.length
                sb.append(atom.text)
                pieces += SpokenPiece(atom.start, atom.end, atom.text, cStart, sb.length)
            }
            val speakerId = first.speakerId
            val shownName = if (speakerId != null && speakerId != lastEmittedSpeaker) first.speakerName else null
            if (speakerId != null) lastEmittedSpeaker = speakerId
            val stamp = follows && first.start - lastStamp >= STAMP_INTERVAL_SECONDS
            if (stamp) lastStamp = first.start
            out += TranscriptBlock.Paragraph(
                start = first.start,
                end = last.end,
                text = sb.toString(),
                pieces = pieces,
                stamp = stamp,
                name = shownName,
                who = speakerId,
            )
            buf.clear()
            bufChars = 0
        }

        fun emitDueChapterBefore(time: Double) {
            var latestDue: Chapter? = null
            while (chapterIdx < sortedChapters.size && sortedChapters[chapterIdx].start <= time + 0.5) {
                latestDue = sortedChapters[chapterIdx]
                chapterIdx++
            }
            if (latestDue != null) {
                flushParagraph()
                out += TranscriptBlock.Heading(latestDue)
                // The chapter heading already shows the time; no minute mark straight under it.
                lastStamp = latestDue.start
                lastEmittedSpeaker = null
            }
        }

        for (line in transcript) {
            if (follows && line.start - lastLineEnd >= MUSIC_GAP_SECONDS) {
                flushParagraph()
                out += TranscriptBlock.Music(lastLineEnd + 0.5)
                lastEmittedSpeaker = null
            }
            for (rawAtom in splitLineIntoAtoms(line)) {
                // Per-atom turn lookup so sentence-level speaker turns land on the exact sentence.
                while (turnIdx >= 0 && turns[turnIdx].start > rawAtom.start + 0.01) turnIdx--
                while (turnIdx + 1 < turns.size && turns[turnIdx + 1].start <= rawAtom.start + 0.01) turnIdx++
                val speaker = turns.getOrNull(turnIdx)?.let { t -> published.speakers.firstOrNull { it.id == t.speaker } }
                val speakerName = speaker?.let { s -> labels.getOrPut(s.id) { speakerLabel(s) } }
                val atom = rawAtom.copy(speakerId = speaker?.id, speakerName = speakerName)
                emitDueChapterBefore(atom.start)
                if (buf.isNotEmpty()) {
                    val prev = buf.last()
                    val speakerChanged = atom.speakerId != prev.speakerId
                    val prevEndedSentence = endsSentence(prev.text)
                    val gap = atom.start - prev.end
                    val projected = bufChars + 1 + atom.text.length
                    val shouldBreak = when {
                        speakerChanged -> true
                        prevEndedSentence && gap >= PAUSE_BREAK_SECONDS -> true
                        prevEndedSentence && bufChars >= MIN_PARAGRAPH_CHARS -> true
                        prevEndedSentence && projected > MAX_PARAGRAPH_CHARS -> true
                        !prevEndedSentence && gap >= PAUSE_BREAK_SECONDS && bufChars >= 95 -> true
                        bufChars >= CLAUSE_BREAK_CHARS && endsClause(prev.text) -> true
                        bufChars >= HARD_PARAGRAPH_CHARS -> true
                        else -> false
                    }
                    if (shouldBreak) flushParagraph()
                }
                if (buf.isNotEmpty()) bufChars += 1
                buf += atom
                bufChars += atom.text.length
            }
            lastLineEnd = line.end
        }
        flushParagraph()
        return out
    }

    /**
     * Index of the currently active playable block in [blocks] at playback time [now].
     * Skips non-playable [TranscriptBlock.Heading] rows so the focus indicator always lands on speech or music.
     */
    fun currentPlayableIndex(blocks: List<TranscriptBlock>, now: Double): Int {
        if (blocks.isEmpty()) return -1
        for (i in blocks.lastIndex downTo 0) {
            val b = blocks[i]
            if (b !is TranscriptBlock.Heading && b.start <= now + 0.05) return i
        }
        return blocks.indexOfFirst { it !is TranscriptBlock.Heading }
    }

    /**
     * How many leading characters of [paragraph.text] have been spoken by playback time [now], snapped cleanly to
     * whole word boundaries so individual words never split color mid-word.
     */
    fun spokenCharCount(paragraph: TranscriptBlock.Paragraph, now: Double): Int {
        if (paragraph.text.isEmpty() || paragraph.pieces.isEmpty()) return 0
        if (now < paragraph.start - 0.2) return 0
        if (now >= paragraph.end) return paragraph.text.length

        var count = 0
        for (piece in paragraph.pieces) {
            if (now >= piece.end) {
                count = piece.charEnd
                continue
            }
            if (now < piece.start) {
                if (count == 0) {
                    val firstWord = piece.text.substringBefore(' ')
                    count = (piece.charStart + firstWord.length).coerceIn(0, paragraph.text.length)
                }
                break
            }
            // Inside this piece: word by word, each word's time estimated from its share of the piece's letters.
            val pieceTokens = piece.text.split(' ')
            val share = ((now - piece.start) / maxOf(0.15, piece.end - piece.start)).coerceIn(0.0, 1.0)
            val targetChars = (piece.text.length * share).roundToInt()
            var acc = 0
            var spokenWords = 0
            for (w in pieceTokens) {
                spokenWords++
                acc += w.length + 1
                if (acc >= targetChars) break
            }
            spokenWords = spokenWords.coerceAtLeast(1)
            var inside = 0
            for (i in 0 until spokenWords.coerceAtMost(pieceTokens.size)) {
                if (i > 0) inside += 1
                inside += pieceTokens[i].length
            }
            count = (piece.charStart + inside).coerceIn(0, paragraph.text.length)
            break
        }
        return count
    }

    /** Start time of the sentence/clause at character [charOffset] inside [paragraph], for accurate tap-to-seek. */
    fun seekTimeAtOffset(paragraph: TranscriptBlock.Paragraph, charOffset: Int): Double {
        val piece = paragraph.pieces.firstOrNull { charOffset <= it.charEnd } ?: paragraph.pieces.lastOrNull()
        return piece?.start ?: paragraph.start
    }
}
