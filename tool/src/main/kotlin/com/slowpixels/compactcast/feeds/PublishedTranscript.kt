package com.slowpixels.compactcast.feeds

import com.slowpixels.compactcast.model.asTime
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Published
import com.slowpixels.compactcast.model.Speaker
import com.slowpixels.compactcast.model.Turn
import com.slowpixels.compactcast.model.TranscriptLink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A transcript a show publishes with its episodes (Podcasting 2.0 podcast:transcript), as in ClearcastKit's
 * PublishedTranscript.swift. A timed one (JSON, WebVTT, SRT) can follow along as the episode plays; plain text or a web
 * page has no times, and is kept to read.
 */
object PublishedTranscript {
    // "text/vtt; charset=utf-8" is text/vtt.
    private fun type(t: String) = t.substringBefore(';').trim().lowercase()

    private fun rank(type: String): Int? = when (type(type)) {
        "application/json", "application/json+transcript" -> 0
        "text/vtt" -> 1
        "application/x-subrip", "application/srt", "text/srt" -> 2
        else -> null
    }

    /** Untimed: plain text first, then a web page. */
    private fun readingRank(type: String): Int? = when (type(type)) {
        "text/plain" -> 0
        "text/html" -> 1
        else -> null
    }

    /**
     * The best transcript among [links]: a timed one if any can be read, else one to read. Speakers named in it
     * ("Marco: …") become the transcript's speakers. Empty when none can be read.
     */
    fun fetch(links: List<TranscriptLink>): Published {
        for (link in links.filter { rank(it.type) != null }.sortedBy { rank(it.type) }) {
            val text = runCatching { Net.getText(link.url) }.getOrNull() ?: continue
            val lines = runCatching { parse(text, link.type) }.getOrDefault(emptyList())
            if (lines.size >= 5) return withSpeakers(Published(transcript = lines))
        }
        for (link in links.filter { readingRank(it.type) != null }.sortedBy { readingRank(it.type) }) {
            val text = runCatching { Net.getText(link.url) }.getOrNull() ?: continue
            val paragraphs = reading(text, html = readingRank(link.type) == 1)
            if (paragraphs.isNotEmpty()) return Published(reading = paragraphs)
        }
        return Published()
    }

    private val pageFurniture = listOf("script", "style", "nav", "header", "footer", "form", "aside", "noscript", "svg")
        .map { Regex("(?is)<$it\\b[^>]*>.*?</$it>") }
    private val bodyStart = Regex("(?i)<body[^>]*>")

    /**
     * Plain text or a web page as paragraphs to read. A page's own furniture (its menus, scripts and footer) is left out
     * as far as its markup says what it is. Empty unless there are at least five paragraphs and 400 characters of
     * words: less is not a transcript.
     */
    internal fun reading(text: String, html: Boolean): List<String> {
        var s = text
        if (html) {
            bodyStart.find(s)?.let { s = s.substring(it.range.last + 1) }
            for (r in pageFurniture) s = s.replace(r, " ")
            s = Html.plain(s)
        }
        val paragraphs = s.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return if (paragraphs.size >= 5 && paragraphs.sumOf { it.length } >= 400) paragraphs else emptyList()
    }

    fun parse(text: String, type: String): List<Line> = when (rank(type)) {
        0 -> phrases(json(text))
        1, 2 -> phrases(cues(text))
        else -> emptyList()
    }

    private data class Cue(val start: Double, val end: Double, val text: String, val speaker: String?)

    private val voice = Regex("""<v(?:\.[^ >]*)? ([^>]+)>""")
    private val tag = Regex("<[^>]+>")
    private val blockBreak = Regex("""\r?\n[ \t]*\r?\n""")
    private val lineBreak = Regex("""\r?\n""")
    private val whitespace = Regex("""\s+""")

    /** WebVTT and SRT share the "start --> end" cue shape. */
    private fun cues(text: String): List<Cue> {
        val out = mutableListOf<Cue>()
        for (block in text.trimStart('\uFEFF').split(blockBreak)) {
            val lines = block.split(lineBreak).filter { it.isNotBlank() }
            val timing = lines.indexOfFirst { it.contains("-->") }
            if (timing < 0) continue
            val parts = lines[timing].split("-->")
            if (parts.size != 2) continue
            val a = clock(parts[0]) ?: continue
            val b = clock(parts[1].trim().split(whitespace, limit = 2).first()) ?: continue
            var body = lines.drop(timing + 1).joinToString(" ") { it.trim() }
            var speaker = voice.find(body)?.groupValues?.get(1)?.let(Html::decoded)?.trim()?.takeIf { it.isNotEmpty() }
            body = Html.decoded(body.replace(tag, "")).trim()
            // "Speaker: text"
            val colon = body.indexOf(':')
            if (speaker == null && colon in 1..30 && body.getOrNull(colon + 1) == ' ' &&
                body.substring(0, colon).split(" ").size <= 3 && body[0].isUpperCase()) {
                speaker = body.substring(0, colon).trim().takeIf { it.isNotEmpty() }
                body = body.substring(colon + 1).trim()
            }
            if (body.isNotEmpty()) out += Cue(a, b, body, speaker)
        }
        return out
    }

    /** {"segments":[{"startTime":…,"endTime":…,"body":…,"speaker":…}]} */
    private fun json(text: String): List<Cue> {
        val segs = (Json.parseToJsonElement(text) as? JsonObject)?.get("segments")?.jsonArray ?: return emptyList()
        return segs.mapNotNull { el ->
            val s = el.jsonObject
            val start = (s["startTime"] ?: s["start"])?.jsonPrimitive?.doubleOrNull.asTime() ?: return@mapNotNull null
            val end = (s["endTime"] ?: s["end"])?.jsonPrimitive?.doubleOrNull.asTime() ?: start
            val body = (s["body"] ?: s["text"])?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val speaker = s["speaker"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            Cue(start, maxOf(start, end), body, speaker)
        }
    }

    /** Joins word- or fragment-level cues into phrases (ending at punctuation, a speaker change, or ~10 s), labeled with the speaker. */
    private fun phrases(cues: List<Cue>): List<Line> {
        val out = mutableListOf<Line>()
        var cur: Cue? = null
        fun flush() {
            val c = cur ?: return
            out += Line(c.start, c.end, (c.speaker?.takeIf { it.isNotBlank() }?.let { "$it: " } ?: "") + c.text)
            cur = null
        }
        for (q in cues.sortedBy { it.start }) {
            val c = cur
            if (c != null && (q.speaker == null || q.speaker == c.speaker) && q.start - c.start < 10 && c.text.last() !in ".?!") {
                cur = Cue(c.start, maxOf(c.end, q.end), c.text + " " + q.text, c.speaker)
            } else {
                flush()
                cur = q
            }
        }
        flush()
        return out
    }

    private val label = Regex("""^([\p{Lu}][\p{L}\p{N}_.'’\- ]{0,30}): """)
    /** Labels that only number a voice: "SPEAKER_00", "Speaker 1", "spk_0", "S2", "Unknown". */
    private val numbered = Regex("""(?i)(speaker|spkr?|s)[ _-]?\d+|unknown( speaker)?""")

    /**
     * Lines labeled "Name: …" (most of them, so a stray "Note:" isn't taken for a name) become plain lines and
     * speaker turns, so the transcript shows a name once where the speaker changes. Numbered labels have no name, so
     * they read Speaker 1, 2… in order of appearance.
     */
    fun withSpeakers(p: Published): Published {
        if (p.speakers.isNotEmpty() || p.transcript.isEmpty()) return p
        val found = p.transcript.map { label.find(it.text) }
        if (found.count { it != null } <= p.transcript.size / 3) return p
        val ids = LinkedHashMap<String, Int>()
        val speakers = mutableListOf<Speaker>()
        val turns = mutableListOf<Turn>()
        val lines = p.transcript.mapIndexed { i, line ->
            val m = found[i] ?: return@mapIndexed line
            val raw = m.groupValues[1].trim()
            val id = ids.getOrPut(raw) { (ids.size + 1).also { speakers += Speaker(it, if (numbered.matches(raw)) "" else raw) } }
            if (turns.lastOrNull()?.speaker != id) turns += Turn(line.start, id)
            line.copy(text = line.text.substring(m.range.last + 1).trim())
        }
        return p.copy(transcript = lines, speakers = speakers, turns = turns)
    }

    /** "01:02:03.456", "02:03,456" or "3.5". */
    private fun clock(s: String): Double? {
        val parts = s.trim().replace(",", ".").split(":").map { it.toDoubleOrNull().asTime() ?: return null }
        if (parts.isEmpty()) return null
        return parts.fold(0.0) { acc, v -> acc * 60 + v }.asTime()
    }

    /**
     * The show's transcript fits this audio only if it covers the same length: then it can follow along. Sound some
     * shows put into each download (different every time) shifts every later timestamp, and makes the file longer than
     * the transcript; then it's there to read, not to follow.
     */
    fun fits(lines: List<Line>, duration: Double): Boolean {
        val last = lines.maxOfOrNull { it.end } ?: return false
        return duration > 0 && last <= duration + 2 && duration - last <= 25
    }
}
