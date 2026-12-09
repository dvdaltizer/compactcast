package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.model.Analysis
import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Profanity
import com.slowpixels.compactcast.model.TimedWord
import com.slowpixels.compactcast.play.Skip
import kotlin.math.roundToInt

/**
 * A timed sentence or clause inside a transcript [TranscriptBlock.Paragraph]. Keeps exact start/end times and
 * character bounds inside the paragraph text so live word highlighting and tap-to-seek stay accurate after raw
 * Whisper/caption chunks are stitched into readable paragraphs.
 */
data class SpokenPiece(
    val start: Double,
    val end: Double,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val words: List<TimedWord>? = null,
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
        val music: Boolean,
        val name: String? = null,
        val who: Int? = null,
    ) : TranscriptBlock(start)

    /** A long instrumental/music gap (>= 8 s). */
    class Music(start: Double) : TranscriptBlock(start)

    /** A skipped ad/sponsor/plug section. */
    class Cut(val skip: Skip, val text: String) : TranscriptBlock(skip.start)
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

    /**
     * Raw transcription piece before paragraph stitching: already split on internal sentence boundaries
     * (using exact [TimedWord]s when available, otherwise proportional character-length timing).
     */
    private data class Atom(
        val start: Double,
        val end: Double,
        val text: String,
        val music: Boolean,
        val speakerId: Int?,
        val speakerName: String?,
        val words: List<TimedWord>?,
    )

    /** Split one raw [Line] at any internal sentence ends so paragraphs never break mid-sentence. */
    private fun splitLineIntoAtoms(
        line: Line,
        ownWords: List<TimedWord>?,
        music: Boolean,
    ): List<Atom> {
        val cleaned = line.text.trim().replace(whitespace, " ")
        if (cleaned.isEmpty()) return emptyList()
        val tokens = cleaned.split(' ')
        val matchedWords = ownWords?.takeIf { it.size == tokens.size }

        val breakIndices = mutableListOf<Int>()
        for (i in 0 until tokens.lastIndex) {
            if (endsSentence(tokens[i])) breakIndices += i
        }
        if (breakIndices.isEmpty()) {
            return listOf(Atom(line.start, maxOf(line.end, line.start + 0.01), cleaned, music, null, null, matchedWords))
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
            val partStart: Double
            val partEnd: Double
            val partWords: List<TimedWord>?
            if (matchedWords != null) {
                partWords = matchedWords.subList(from, endIdx + 1)
                partStart = if (from == 0) line.start else partWords.first().start
                partEnd = maxOf(partWords.last().end, partStart + 0.01)
            } else {
                partWords = null
                val startFrac = charCursor.toDouble() / totalChars
                val endFrac = (charCursor + partText.length).coerceAtMost(totalChars).toDouble() / totalChars
                partStart = line.start + duration * startFrac
                partEnd = maxOf(partStart + 0.01, line.start + duration * endFrac)
            }
            out += Atom(partStart, partEnd, partText, music, null, null, partWords)
            charCursor += partText.length + 1
            from = endIdx + 1
        }
        return out
    }

    /**
     * Build calm, readable transcript blocks from [analysis], skipped [skips], and [chapters].
     * Stitches mid-sentence Whisper/caption chunks into natural 2-5 line paragraphs, adds inline chapter headings,
     * places speaker labels and minute marks cleanly on paragraph boundaries, and preserves cuts and music gaps.
     */
    fun build(
        analysis: Analysis,
        skips: List<Skip>,
        chapters: List<Chapter>,
        transcript: List<Line> = analysis.transcript,
        clean: Boolean = false,
        godsName: Boolean = false,
    ): List<TranscriptBlock> {
        if (transcript.isEmpty()) return emptyList()
        val music = analysis.segments.filter { it.kind == "themeSong" }
        val cuts = skips.sortedBy { it.start }
        val turns = analysis.turns.sortedBy { it.start }
        val sortedChapters = chapters.sortedBy { it.start }
        val timedWords = analysis.wordTimings?.sortedBy { it.start }

        var turnIdx = -1
        var wordIdx = 0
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
            val atomTexts: List<String> = if (!clean) {
                buf.map { it.text }
            } else {
                val tokenCounts = buf.map { it.text.count { ch -> ch == ' ' } + 1 }
                val censored = Profanity.censor(buf.joinToString(" ") { it.text }, godsName)
                val tokens = censored.split(' ')
                if (tokens.size == tokenCounts.sum()) {
                    var cursor = 0
                    tokenCounts.map { n ->
                        val slice = tokens.subList(cursor, cursor + n).joinToString(" ")
                        cursor += n
                        slice
                    }
                } else {
                    buf.map { Profanity.censor(it.text, godsName) }
                }
            }
            val sb = StringBuilder(bufChars + buf.size)
            val pieces = ArrayList<SpokenPiece>(buf.size)
            var hasMusic = false
            for (idx in buf.indices) {
                val atom = buf[idx]
                val text = atomTexts[idx]
                if (sb.isNotEmpty()) sb.append(' ')
                val cStart = sb.length
                sb.append(text)
                val cEnd = sb.length
                if (atom.music) hasMusic = true
                pieces += SpokenPiece(atom.start, atom.end, text, cStart, cEnd, atom.words)
            }
            val speakerId = first.speakerId
            val shownName = if (speakerId != null && speakerId != lastEmittedSpeaker) first.speakerName else null
            if (speakerId != null) lastEmittedSpeaker = speakerId
            val stamp = first.start - lastStamp >= STAMP_INTERVAL_SECONDS
            if (stamp) lastStamp = first.start
            out += TranscriptBlock.Paragraph(
                start = first.start,
                end = last.end,
                text = sb.toString(),
                pieces = pieces,
                stamp = stamp,
                music = hasMusic,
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
                // Chapter heading already displays the time; avoid duplicating a minute stamp immediately below it.
                lastStamp = latestDue.start
                lastEmittedSpeaker = null
            }
        }

        var k = 0
        while (k < transcript.size) {
            val line = transcript[k]
            if (line.start - lastLineEnd >= MUSIC_GAP_SECONDS) {
                flushParagraph()
                out += TranscriptBlock.Music(lastLineEnd + 0.5)
                lastEmittedSpeaker = null
            }
            val mid = (line.start + line.end) / 2.0
            val cut = cuts.firstOrNull { it.start <= mid && mid < it.end }
            if (cut != null) {
                flushParagraph()
                val said = StringBuilder()
                while (k < transcript.size && (transcript[k].start + transcript[k].end) / 2.0 < cut.end) {
                    if (said.isNotEmpty()) said.append(' ')
                    said.append(transcript[k].text)
                    lastLineEnd = transcript[k].end
                    k++
                }
                val cutText = said.toString().let { if (clean) Profanity.censor(it, godsName) else it }
                out += TranscriptBlock.Cut(cut, cutText)
                lastEmittedSpeaker = null
                continue
            }

            val isMusic = music.any { it.start <= mid && mid < it.end }

            var ownWords: List<TimedWord>? = null
            if (timedWords != null) {
                val nextStart = transcript.getOrNull(k + 1)?.start ?: Double.MAX_VALUE
                val limit = minOf(line.end + 0.15, nextStart)
                while (wordIdx < timedWords.size && timedWords[wordIdx].start < line.start - 0.15) wordIdx++
                val startW = wordIdx
                var endW = startW
                while (endW < timedWords.size && timedWords[endW].start < limit) endW++
                val slice = timedWords.subList(startW, endW)
                val tokenCount = line.text.trim().split(whitespace).count { it.isNotEmpty() }
                ownWords = when {
                    slice.size == tokenCount -> slice
                    slice.size > tokenCount -> slice.filter { (it.start + it.end) / 2.0 in (line.start - 0.02)..(line.end + 0.02) }
                        .takeIf { it.size == tokenCount }
                    else -> null
                }
                wordIdx = endW
            }

            val atoms = splitLineIntoAtoms(line, ownWords, isMusic)
            for (rawAtom in atoms) {
                // Per-atom turn lookup so sentence-level speaker turns land on the exact sentence.
                while (turnIdx >= 0 && turns[turnIdx].start > rawAtom.start + 0.01) turnIdx--
                while (turnIdx + 1 < turns.size && turns[turnIdx + 1].start <= rawAtom.start + 0.01) turnIdx++
                val speaker = turns.getOrNull(turnIdx)?.let { t -> analysis.speakers.firstOrNull { it.id == t.speaker } }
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
            k++
        }
        flushParagraph()
        return out
    }

    /**
     * Index of the currently active playable block in [blocks] at playback time [now].
     * Skips non-playable [TranscriptBlock.Heading] rows so the focus indicator always lands on speech, music, or a cut.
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
            // Inside this piece: highlight word-by-word using TimedWords when present, else char-weighted estimate.
            val pieceTokens = piece.text.split(' ')
            val timed = piece.words
            val spokenWords = if (timed != null && timed.size == pieceTokens.size) {
                timed.takeWhile { it.start <= now + 0.04 }.size.coerceAtLeast(1)
            } else {
                val share = ((now - piece.start) / maxOf(0.15, piece.end - piece.start)).coerceIn(0.0, 1.0)
                val targetChars = (piece.text.length * share).roundToInt()
                var acc = 0
                var words = 0
                for (w in pieceTokens) {
                    words++
                    acc += w.length + 1
                    if (acc >= targetChars) break
                }
                words.coerceAtLeast(1)
            }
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
