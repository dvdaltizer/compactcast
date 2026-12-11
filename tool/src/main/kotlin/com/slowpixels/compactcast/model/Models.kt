package com.slowpixels.compactcast.model

import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/** How one show is played, where that isn't as Settings has it. */
@Serializable
data class ShowRules(
    /** What happens when a new episode comes out: "auto" (it's downloaded), "ask" (it waits to be chosen) or "ignore". */
    val newEpisodes: String = "ask",
    /** Seconds always skipped at the start of an episode, and at its end. */
    val skipIntroSeconds: Double = 0.0,
    val skipOutroSeconds: Double = 0.0,
    /** This show's own speed; null follows Settings. */
    val speed: Float? = null,
    /** Most episodes of this show waiting in My Feed (-1 = no limit); null follows Settings. */
    val feedLimit: Int? = null,
)

/** "auto", "ask" or "ignore" from what was saved: "autoEdit" is 1.0.0's word for "auto". */
fun newEpisodesChoice(saved: String?): String? = when (saved) {
    "autoEdit" -> "auto"
    "auto", "ask", "ignore" -> saved
    else -> null
}

/** Asked for and not finished yet: waiting in line, downloading, or waiting to be tried again. Not one that failed for good. */
val Episode.waitingForWork get() = requested && !state.isDone && state.kind != "failed"

/** No longer asked for, if its download hadn't finished: what a played episode becomes. A finished one is kept as it is. */
fun Episode.notAskedFor(): Episode =
    if (waitingForWork) copy(requested = false, requestedAt = null, retryAt = null, attempts = 0, state = DownloadState()) else this

@Serializable
data class Podcast(
    val id: String,
    val feedUrl: String,
    val title: String,
    val author: String = "",
    val artworkUrl: String? = null,
    val summary: String = "",
    val language: String? = null,
    val subscribedAt: Long = System.currentTimeMillis(),
    val lastRefreshed: Long? = null,
    val rules: ShowRules = ShowRules(),
    /**
     * Off once you've unsubscribed but kept some of its episodes ([keptAfterUnfollow]): the show stays only so they keep
     * their name and picture, and goes when they've gone. It's in no list of shows and is never refreshed.
     */
    val followed: Boolean = true,
    /** The show marks itself explicit (its feed's itunes:explicit). */
    val explicit: Boolean = false,
)

/** How an episode's download is doing. */
@Serializable
data class DownloadState(
    /** "none", "queued", "running", "done" or "failed". */
    val kind: String = "none",
    val progress: Double = -1.0,
    /** Why it failed, as it's shown. */
    val message: String = "",
    /** Estimated seconds left, or -1. */
    val eta: Double = -1.0,
) {
    val isBusy get() = kind == "queued" || kind == "running"
    val isDone get() = kind == "done"
}

@Serializable
data class Episode(
    val id: String,
    val podcastId: String,
    val guid: String,
    val title: String,
    val pubDate: Long,
    val audioUrl: String,
    val duration: Double? = null,
    /** Show notes are kept in notes.json ([Library.notes]); only a very old library has them here. */
    val summary: String = "",
    val artworkUrl: String? = null,
    val chaptersUrl: String? = null,
    /** The show's own transcripts (Podcasting 2.0 podcast:transcript). */
    val transcripts: List<TranscriptLink> = emptyList(),
    val position: Double = 0.0,
    val played: Boolean = false,
    /** When it was marked played; its download is deleted a day later. */
    val playedAt: Long? = null,
    /** Starts of the chapters listened through (not jumped past). */
    val heardChapters: List<Double> = emptyList(),
    /** Starts of the chapters unticked in the chapter list: playback jumps over them. */
    val skippedChapters: List<Double> = emptyList(),
    val lastPlayedAt: Long? = null,
    /** Asked for: it's downloaded, and it's in My Feed. (The saved name is 1.0.0's, so its libraries still read.) */
    @SerialName("editRequested") val requested: Boolean = false,
    /** When it was asked for; downloads run in this order. */
    val requestedAt: Long? = null,
    val dismissed: Boolean = false,
    val localFile: String? = null,
    val state: DownloadState = DownloadState(),
    /** A failed download is tried again quietly, up to three times. */
    @SerialName("editAttempts") val attempts: Int = 0,
    /** When the next quiet try may start. */
    val retryAt: Long? = null,
    /** Marked explicit by its feed (its own itunes:explicit, else its show's). Hidden while Hide explicit episodes is on. */
    val explicit: Boolean = false,
) {
    val isDownloaded get() = localFile != null
    /** Ready to play right away: from its local download or streamed straight from its audio URL. */
    val canPlay get() = isDownloaded || audioUrl.isNotBlank()
    val isInProgress get() = !played && position > 5
    val remaining get() = duration?.let { maxOf(0.0, it - position) }

    companion object {
        fun makeId(podcastId: String, guid: String) = Hash.hex(podcastId + "\u001F" + guid)
    }
}

/** [source]: "feed" (the show's chapters file) or "embedded" (in the MP3 itself). */
@Serializable
data class Chapter(val start: Double, val title: String, val source: String = "feed")

/** One timed line of a transcript. */
@Serializable
data class Line(val start: Double, val end: Double, val text: String)

/** Someone who speaks in an episode, numbered from 1. [name] is empty when the show's transcript only numbers its voices. */
@Serializable
data class Speaker(val id: Int, val name: String = "") {
    val label get() = name.ifBlank { Words.of(S.work_speaker_numbered, Words.number(id)) }
}

/** Where a speaker's turn starts. */
@Serializable
data class Turn(val start: Double, val speaker: Int)

@Serializable
data class TranscriptLink(val url: String, val type: String)

/** What a show publishes with an episode besides its sound: its chapters, and a transcript if there is one. */
@Serializable
data class Published(
    val chapters: List<Chapter> = emptyList(),
    /** The show's transcript, line by line with its times. */
    val transcript: List<Line> = emptyList(),
    /** Who speaks, from the labels in the show's transcript ("Marco: …"). */
    val speakers: List<Speaker> = emptyList(),
    val turns: List<Turn> = emptyList(),
    /** A transcript with no times at all (plain text, a web page), by paragraph: to read, not to follow. */
    val reading: List<String> = emptyList(),
) {
    val hasTranscript get() = transcript.isNotEmpty() || reading.isNotEmpty()
}

object Hash {
    fun hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return d.take(8).joinToString("") { "%02x".format(it) }
    }
}

object Clock {
    fun format(t: Double): String {
        if (!t.isFinite()) return "--:--"
        val s = t.toLong().coerceAtLeast(0)
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    fun minutes(t: Double): String {
        val m = Math.round(t / 60).toInt()
        return if (m >= 60) Words.many(P.work_hours_minutes, m % 60, Words.number(m / 60), Words.number(m % 60))
        else Words.many(P.work_minutes, m, Words.number(m))
    }

    /** "1:02:03", "62:03" or "3723". */
    fun parse(s: String): Double? {
        val parts = s.trim().split(":").map { it.trim().toDoubleOrNull().asTime() ?: return null }
        if (parts.isEmpty()) return null
        return parts.fold(0.0) { acc, v -> acc * 60 + v }.asTime()
    }
}

/**
 * A time or length read from outside (a feed, a chapters file), or null if it isn't one. Kotlin reads "NaN" and
 * "Infinity" as numbers, and one such value in the library stopped every save after it.
 */
fun Double?.asTime(): Double? = this?.takeIf { it.isFinite() && it >= 0.0 }
