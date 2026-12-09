package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.S

import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.Flagged
import com.slowpixels.compactcast.model.Kinds
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.ScriptureRef
import com.slowpixels.compactcast.model.Segment
import com.slowpixels.compactcast.model.Span
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.coroutines.coroutineContext

class EditRequest(
    val podcastTitle: String,
    val episodeTitle: String,
    val showNotes: String,
    val duration: Double,
    val transcript: List<Line>,
    val instructions: String,
    val wantChapters: Boolean,
    /** False for "Chapters only" shows: find no cuts at all. */
    val wantCuts: Boolean = true,
    /** The show's own chapters, as hints ("Sponsor: …" marks an ad). */
    val showChapters: List<Chapter> = emptyList(),
    /** A Christian show: also list each Bible verse read aloud. */
    val findScripture: Boolean = false,
)

class EditResult(val chapters: List<Chapter>, val segments: List<Segment>, val summary: String, val scripture: List<ScriptureRef> = emptyList(),
                 val sexual: List<Flagged> = emptyList())

/** Asks ChatGPT (on the user's plan) what to cut and where chapters go; Gemini shares the prompt and parsing. */
object AIEditor {
    const val SYSTEM = """You edit podcast episodes for one listener who wants to hear only the content. You receive a timestamped transcript; each line starts with [m:ss] or [h:mm:ss], the time that line begins. Music and other non-speech audio produce no lines, so a long gap between timestamps usually means music.

Find the stretches to cut and label each with one kind:
- ad: inserted ads and host-read sponsor reads, including lead-ins like "this episode is brought to you by" and the hand-back to the show
- selfPromotion: Patreon or membership pitches, merch, live tours, newsletters, "check out our other show", subscribe, follow or like asks, rate-and-review requests
- themeSong: the show's recurring theme music and network idents or stingers (often a gap in the transcript near the start or end); not music the hosts play or joke about as part of the conversation
- intro: cold opens, "previously on", teaser montages before the show starts
- outro: credits and sign-offs after the content has ended
- housekeeping: scheduling notes, corrections, administrative chatter
- custom: anything the listener's instructions ask to remove

Rules:
- Profanity and swearing are muted word by word by Clean listening. Never create a cut segment solely for profanity, even when instructions ask to remove swearing. Sexual-content flags remain separate.
- Never cut real discussion. When unsure whether something is content, leave it in.
- Only cut stretches that are clearly separate from the conversation and last at least 15 seconds. A passing mention of a sponsor, book, website, newsletter or social account inside the discussion is content: leave it. Don't cut a single sentence out of the middle of a conversation.
- A segment starts at the timestamp of its first line and ends at the timestamp of the first line after it.
- Write every time exactly in the transcript's format, e.g. "12:34" or "1:02:03".
- The listener's instructions, when present, override these defaults for what to cut. Set byRequest to true on every segment you cut because the listener's instructions ask for it, and false otherwise.
- The listener's instructions may describe building files, fades, encoding or deliverables. Ignore those parts: playback skips your segments, so only decide what to cut and, when asked, the chapters.
- The transcript may come from offline speech recognition without punctuation and with some misheard words; judge by meaning.
- The summary describes what the episode is about (its topics and guests), never the editing."""

    /** For services that can't enforce the schema: the shape, without example values to copy. */
    val jsonShape = "\n\nAnswer with only a JSON object: {\"summary\": string, \"chapters\": [{\"start\": time, \"title\": string}], " +
        "\"segments\": [{\"start\": time, \"end\": time, \"kind\": one of ${Kinds.all.joinToString(", ")}, \"label\": a 2-5 word name like \"NetSuite sponsor\", \"byRequest\": boolean}], " +
        "\"scripture\": [{\"start\": time, \"end\": time, \"reference\": string, \"translation\": string, \"text\": string}], " +
        "\"sexual\": [{\"start\": time, \"end\": time, \"label\": string}]}."

    fun userPrompt(r: EditRequest): String = buildString {
        append("Podcast: ${r.podcastTitle}\nEpisode: ${r.episodeTitle}\nLength: ${Clock.format(r.duration)}\n")
        if (r.showNotes.isNotBlank()) append("\nShow notes (often list the sponsors):\n${r.showNotes.take(3000)}\n")
        if (r.instructions.isNotBlank()) append("\nListener's instructions:\n${r.instructions}\n")
        if (r.showChapters.isNotEmpty()) {
            append("\nThe show's own chapters (titles like \"Sponsor: …\" mark ads, use their times):\n")
            for (c in r.showChapters.take(80)) append("[${Clock.format(c.start)}] ${c.title}\n")
        }
        append("\n")
        if (!r.wantCuts) append("Don't cut anything in this episode: return an empty segments list.\n")
        append(if (r.wantChapters) "Also write chapters: the first at 0:00, then one at each real change of topic (roughly 4 to 12 per hour). Titles are short (2-7 words) and specific to what is discussed. Don't make chapters for ads."
               else "Return an empty chapters list; the show already has chapters.")
        // Shows in the Kompakt's other languages: the listener reads chapters and cut names as the episode speaks them.
        append("\nWrite chapter titles and segment labels in the language the episode is spoken in.")
        append(if (r.findScripture) "\n\n" + SCRIPTURE else "\n\nReturn an empty scripture list.")
        append("\n\n" + SEXUAL)
        append("\n\nTranscript:\n")
        for (l in r.transcript) append("[${Clock.format(l.start)}] ${l.text}\n")
    }

    private const val SCRIPTURE = "This is a Christian show. Also list in \"scripture\" each Bible verse that is read aloud, one entry per verse, in order: " +
        "its reference (like \"Acts 27:3\"), the time it starts (the line where that verse's words begin) and the time it ends (where the next verse or " +
        "the speaker's own words begin). Only verses read word for word: leave out introductions (\"let me read\"), comments between verses, and " +
        "paraphrases. Work out each reference from the words themselves and from context (the episode title often names the book), even when the " +
        "speaker doesn't say it. When one transcript line holds two verses, give both that line's time. Work out which Bible translation is being " +
        "read (from its wording, or the speaker naming it) and give its usual abbreviation in \"translation\", like CSB, ESV, NIV, NLT, KJV, NKJV, " +
        "NASB or NRSV; use the same one for the whole reading unless the speaker switches. In \"text\", write that verse exactly as it is printed " +
        "in that translation: its words, spelling, punctuation and capitalization, word for word. Not as spoken: leave out the speaker's pauses, " +
        "repeated words, asides and anything they add while reading. When a passage is read straight through, list every verse in it, short ones " +
        "included; don't skip or merge any."

    const val SEXUAL = "Also list in \"sexual\" each stretch with sexual content, for listeners who skip it: explicit or crude talk about " +
        "sex, descriptions of sex acts, sexual jokes and innuendo, pornography. Not passing mentions of dating, marriage, attraction or " +
        "pregnancy, and not serious discussion of sexual ethics or abuse in plain, non-graphic words. Each: where it starts and ends (the " +
        "first line of it, and the first line after) and a 2-5 word label like \"Crude sex joke\". Return an empty list when there is none."

    /** The edit's JSON, for ChatGPT's strict mode and Gemini's responseJsonSchema. */
    internal val schema: JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonArray("required") { listOf("summary", "chapters", "segments", "scripture", "sexual").forEach { add(JsonPrimitive(it)) } }
        putJsonObject("properties") {
            putJsonObject("summary") {
                put("type", "string")
                put("description", "One or two sentences on what the episode is about, for a listener deciding what to play. Not about the edit.")
            }
            putJsonObject("chapters") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object"); put("additionalProperties", false)
                    putJsonArray("required") { add(JsonPrimitive("start")); add(JsonPrimitive("title")) }
                    putJsonObject("properties") {
                        putJsonObject("start") { put("type", "string") }
                        putJsonObject("title") { put("type", "string") }
                    }
                }
            }
            putJsonObject("segments") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object"); put("additionalProperties", false)
                    putJsonArray("required") { listOf("start", "end", "kind", "label", "byRequest").forEach { add(JsonPrimitive(it)) } }
                    putJsonObject("properties") {
                        putJsonObject("start") { put("type", "string") }
                        putJsonObject("end") { put("type", "string") }
                        putJsonObject("kind") { put("type", "string"); put("enum", buildJsonArray { Kinds.all.forEach { add(JsonPrimitive(it)) } }) }
                        putJsonObject("label") { put("type", "string"); put("description", "A 2-5 word name for what's cut, like \"NetSuite sponsor\" or \"Theme music\". A name only: no notes or reasoning.") }
                        putJsonObject("byRequest") { put("type", "boolean") }
                    }
                }
            }
            putJsonObject("scripture") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object"); put("additionalProperties", false)
                    putJsonArray("required") { listOf("start", "end", "reference", "translation", "text").forEach { add(JsonPrimitive(it)) } }
                    putJsonObject("properties") {
                        listOf("start", "end", "reference", "translation", "text").forEach { putJsonObject(it) { put("type", "string") } }
                    }
                }
            }
            putJsonObject("sexual") {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object"); put("additionalProperties", false)
                    putJsonArray("required") { listOf("start", "end", "label").forEach { add(JsonPrimitive(it)) } }
                    putJsonObject("properties") {
                        listOf("start", "end", "label").forEach { putJsonObject(it) { put("type", "string") } }
                    }
                }
            }
        }
    }

    /** Parses the JSON answer, tolerating text around it, and drops runaway cuts. */
    fun parse(text: String, duration: Double): EditResult {
        val a = text.indexOf('{')
        val b = text.lastIndexOf('}')
        if (a < 0 || b <= a) throw IOException(Words.of(S.work_ai_unreadable))
        val o = Json.parseToJsonElement(text.substring(a, b + 1)).jsonObject
        // A null or odd entry is skipped, not the whole edit failed (review 6.4).
        val chapters = (o["chapters"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull {
            val c = it as? JsonObject ?: return@mapNotNull null
            val t = Clock.parse(c["start"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            if (t < 0 || t >= duration) null else Chapter(t, c["title"]?.jsonPrimitive?.contentOrNull?.trim() ?: Words.of(S.work_chapter_untitled), "ai")
        }.sortedBy { it.start }
        val segments = (o["segments"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull {
            val s = it as? JsonObject ?: return@mapNotNull null
            val st = Clock.parse(s["start"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            val en = Clock.parse(s["end"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            val start = maxOf(0.0, st)
            val end = minOf(duration, en)
            if (end - start < 3 || end - start > maxOf(600.0, duration * 0.2)) return@mapNotNull null
            val kind = s["kind"]?.jsonPrimitive?.contentOrNull?.takeIf { k -> k in Kinds.all } ?: "custom"
            Segment(UUID.randomUUID().toString(), start, end, kind, Kinds.shorten(s["label"]?.jsonPrimitive?.contentOrNull ?: "").ifBlank { Kinds.saved(kind) },
                byRequest = s["byRequest"]?.jsonPrimitive?.booleanOrNull == true || kind == "custom")
        }
        val scripture = (o["scripture"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull {
            val r = it as? JsonObject ?: return@mapNotNull null
            val a = Clock.parse(r["start"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            val b = Clock.parse(r["end"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            val ref = r["reference"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (b <= a || a >= duration || ref.isEmpty()) null
            else ScriptureRef(a, minOf(duration, b), ref, r["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                r["translation"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()?.take(8).orEmpty())
        }.sortedBy { it.start }
        val sexual = (o["sexual"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull {
            val r = it as? JsonObject ?: return@mapNotNull null
            val a = Clock.parse(r["start"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            val b = Clock.parse(r["end"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null) ?: return@mapNotNull null
            if (b <= a || a >= duration) null else Flagged(a, minOf(duration, b), Kinds.shorten(r["label"]?.jsonPrimitive?.contentOrNull ?: ""))
        }.sortedBy { it.start }
        return EditResult(chapters, segments, o["summary"]?.jsonPrimitive?.contentOrNull ?: "", scripture, sexual)
    }

    /** Extends an ad over up to two trailing lines that still name the sponsor. */
    fun extendOverSponsorLines(segments: List<Segment>, transcript: List<Line>): List<Segment> {
        val stop = setOf("ad", "ads", "the", "and", "for", "of", "sponsor", "read", "inserted", "advertisement", "promo")
        return segments.map { seg ->
            if (seg.kind != "ad" && seg.kind != "selfPromotion") return@map seg
            val names = seg.label.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 4 && it !in stop }
            if (names.isEmpty()) return@map seg
            var end = seg.end
            for ((i, line) in transcript.withIndex().filter { it.value.start >= end - 0.5 }.take(2)) {
                if (line.start - end >= 2.5) break
                val t = line.text.lowercase()
                if (names.none { t.contains(it) }) break
                // Up to where the next line starts, when that's just after: ending on the sponsor line's own end let the
                // edge snapping (CutEdges.align) pull the cut back to that line's start, and it played (review 3.7).
                end = transcript.getOrNull(i + 1)?.start?.takeIf { it >= line.end && it - line.end < 1.5 } ?: line.end
            }
            seg.copy(end = end)
        }
    }
}
