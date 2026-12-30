package com.slowpixels.compactcast.play

import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.feeds.Extras
import com.slowpixels.compactcast.model.Chapter
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.Episode
import com.thelightphone.sdk.audio.LightAudio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** A stretch playback jumps over: the seconds a show always skips at its start or end, or a chapter unticked. */
data class Skip(val id: String, val start: Double, val end: Double, val label: String) {
    /** [label] as the listener sees it, in the phone's language. */
    val shownLabel: String get() = when {
        label == INTRO -> Words.of(S.player_cut_intro)
        label == OUTRO -> Words.of(S.player_cut_outro)
        label.startsWith(CHAPTER_OPEN) && label.endsWith(CHAPTER_CLOSE) && label.length >= CHAPTER_OPEN.length + CHAPTER_CLOSE.length ->
            Words.of(S.player_cut_chapter, label.substring(CHAPTER_OPEN.length, label.length - CHAPTER_CLOSE.length))
        else -> label
    }

    /** [shownLabel] inside a sentence ("Skipped intro"): it starts small, except in German, where every noun is capitalised. */
    val inSentence: String get() = shownLabel.let { if (java.util.Locale.getDefault().language == "de") it else it.replaceFirstChar { c -> c.lowercase() } }

    companion object {
        internal const val INTRO = "intro"
        internal const val OUTRO = "outro"
        internal const val CHAPTER_OPEN = "chapter “"
        internal const val CHAPTER_CLOSE = "”"
    }
}

/**
 * The one player in the tool: the Kompakt's PlayerHub, on CompactCast's own [Engine] (skips, Smart Speed and Voice
 * Boost in the sound itself) with Light's player holding the lock screen beside it ([Holder]). The screens read [ui];
 * while playing it's brought up to date twice a second (the Light Phone's screen isn't E Ink: the time and the chapter's
 * fill can move as they play).
 */
class PlayerHub : Engine.Events {
    data class Ui(
        val episodeId: String? = null,
        val playing: Boolean = false,
        val position: Double = 0.0,
        val duration: Double = 0.0,
        val chapters: List<Chapter> = emptyList(),
        val skips: List<Skip> = emptyList(),
        val speed: Float = 1f,
        val lastSkip: String? = null,
        /** The skip [lastSkip] is about, for Play anyway. */
        val lastSkipId: String? = null,
        val sleepAt: Long? = null,
        val sleepEndOfEpisode: Boolean = false,
        /** Where "stop after this chapter" pauses. */
        val sleepChapterEnd: Double? = null,
        /** The sleep timer's time left while paused: it pauses with playback, so it's shown as it stands. */
        val sleepPausedLeft: Long? = null,
        /** Bumped on every explicit seek, skip, jump, or episode load so UI position syncs immediately. */
        val seekVersion: Long = 0L,
        /** The length of the sound loaded, as the sound itself says (0 until it's known): what a transcript must fit. */
        val soundLength: Double = 0.0,
    ) {
        val sleepOn get() = sleepAt != null || sleepEndOfEpisode || sleepChapterEnd != null
        /** The sleep timer's time left in ms: as it stands while paused, counting down while playing. */
        fun sleepLeftMs(now: Long = System.currentTimeMillis()): Long? = sleepPausedLeft ?: sleepAt?.let { maxOf(0L, it - now) }
        val chapterIndex get() = chapters.indexOfLast { it.start <= position + CHAPTER_LEAD }.takeIf { it >= 0 }
        fun chapterRange(i: Int): Pair<Double, Double> = chapters[i].start to (chapters.getOrNull(i + 1)?.start ?: duration)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val engine = Engine(this).apply {
        smartSpeed = Cast.settings.v.smartSpeed
        boost = Cast.settings.v.voiceBoost
    }
    private val holder = Holder(scope, Cast.cacheDir).apply {
        onPlay = { if (!engine.isPlaying) toggle() }
        onPause = { if (engine.isPlaying) engine.pause() }
        onJump = { t -> jumpFromLockScreen(t) }
    }
    val ui = MutableStateFlow(Ui())

    /** What's loaded and whether it's playing: all a list row or the small player needs, without [ui]'s every update. */
    data class Loaded(val episodeId: String? = null, val playing: Boolean = false)
    val loaded = MutableStateFlow(Loaded())

    init { scope.launch(Dispatchers.Main.immediate) { ui.collect { loaded.value = Loaded(it.episodeId, it.playing) } } }
    /** Skips let through with Play anyway, until another episode loads. */
    private val allowed = mutableSetOf<String>()
    /** The episode the engine holds now (it can run ahead of [ui] for a moment while switching). */
    private var loadedId: String? = null
    private var ticker: Job? = null
    private var clearSkip: Job? = null
    /** Sleep-timer time left while paused: the timer only counts down during playback. */
    private var sleepLeftWhilePaused: Long? = null
    private var fade: Job? = null
    private var sleepGain = 1f
    /** The chapter and spot at the last check, to tell listening on from jumping ahead. */
    private var trackChapter: Int? = null
    private var trackPos = 0.0
    private var seekVersion = 0L

    val isPlaying get() = engine.isPlaying
    val playWhenReady get() = engine.playWhenReady
    /** A Light player handle is already attached (a screen's), so Light Car needn't attach a headless one. */
    val hasAudio get() = holder.hasHandle
    /** Where playback is now, in seconds of the recording (falls back to restored position before a stream is opened). */
    fun position() = if (engine.source == null) ui.value.position else engine.position()

    /** A screen is up: Light's lock-screen player is made from it (one per window). */
    fun attach(by: Any, audio: LightAudio) {
        holder.attach(by, audio)
        ui.value.episodeId?.let { id -> Cast.lib.episode(id)?.let { e -> holder.begin(e.id, e.title, Cast.lib.podcast(e.podcastId)?.title,
            ui.value.duration, position(), engine.isPlaying) } }
    }

    fun detach(by: Any) = holder.detach(by)

    // region The engine's news (main thread)

    override fun playingChanged(playing: Boolean) {
        // The sleep timer pauses with playback, as in Overcast.
        val u = ui.value
        if (!playing && u.sleepAt != null) {
            if (sleepLeftWhilePaused == null) sleepLeftWhilePaused = maxOf(0L, u.sleepAt - System.currentTimeMillis())
            ui.value = u.copy(sleepPausedLeft = sleepLeftWhilePaused)
            fade?.cancel(); sleepGain = 1f; applyGain()
        } else if (playing && sleepLeftWhilePaused != null) {
            ui.value = u.copy(sleepAt = System.currentTimeMillis() + sleepLeftWhilePaused!!, sleepPausedLeft = null)
            sleepLeftWhilePaused = null
        }
        holder.playing(playing, position())
        refresh()
        // Not while stopping: the engine has let go by then, and the place it would save is the screen's, up to half
        // a second old, over the exact one stop() saved just before.
        if (!stopping) savePosition()
        if (playing) startTicker()
    }

    /**
     * Playing from the web failed (no signal, a dead link). If the download is in by now, carry on from it at the same
     * spot; otherwise say so, instead of stopping without a word.
     */
    override fun failed(e: Throwable) {
        com.slowpixels.compactcast.model.Problems.note("Playback", e)
        val id = ui.value.episodeId ?: return
        val ep = Cast.lib.episode(id) ?: return
        val file = Cast.lib.localFile(ep)?.takeIf { it.exists() }
        val streaming = isStreaming()
        if (streaming && file != null) return continueFromFile(ep, file, play = engine.failedWhilePlaying)
        savePosition()
        refresh()
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(if (streaming) S.player_error_stream else S.player_error_play))
    }

    override fun ended() {
        if (!stopping) finished()
    }

    override fun skipped(cutId: String, from: Double, to: Double) {
        val s = ui.value.skips.firstOrNull { it.id == cutId } ?: Skip(cutId, from, to, "")
        // "Stop after this chapter" whose end was inside what was skipped: stop here, not play on past it.
        ui.value.sleepChapterEnd?.let { end -> if (end > from - 1 && end <= to) { engine.pause(); sleepAtChapterEnd() } }
        showSkipped(s, to)
        holder.sync(to, force = true)
        seekVersion++
        refresh()
        trackListening()
    }

    override fun durationKnown(seconds: Double) {
        refresh()
        holder.lengthKnown(seconds)
    }

    override fun stoppedAt(seconds: Double) = sleepAtChapterEnd()

    // endregion

    // region Loading

    fun play(e: Episode, autoplay: Boolean = true) {
        // Pause first, always: the pause saves where the episode playing now got to. Loading the next one resets the
        // player to 0:00 at once, and without this, that 0:00 was saved onto the old episode (review 1.1).
        if (engine.isPlaying) engine.pause()
        val lib = Cast.lib
        // Downloaded: the file. Not yet: straight from the web while it downloads (no waiting to start).
        val path = lib.localFile(e)?.takeIf { it.exists() }?.path ?: e.audioUrl
        if (path.isBlank()) return
        engine.stopAt = null
        trackChapter = null
        sleepByChapter = false
        if (ui.value.sleepChapterEnd != null) ui.value = ui.value.copy(sleepChapterEnd = null)
        val p = lib.podcast(e.podcastId)
        if (ui.value.episodeId != e.id) allowed.clear()
        val speed = p?.rules?.speed ?: Cast.settings.v.speed
        engine.speed = speed
        engine.smartSpeed = Cast.settings.v.smartSpeed
        holder.setSpeed(speed)
        ui.value = ui.value.copy(episodeId = e.id, duration = e.duration ?: 0.0, speed = speed, lastSkip = null, lastSkipId = null)
        refreshSkips(e.id)
        loadPublished(e)
        // A spot saved inside a skip (the very start, with the first seconds skipped) opens just after it.
        val saved = if (e.played || (e.duration != null && e.position > e.duration - 5)) 0.0 else e.position
        val start = pastCuts(saved, JUMP_LEAD)
        loadedId = e.id
        engine.load(path, start, play = false)
        holder.begin(e.id, e.title, p?.title, e.duration ?: 0.0, start, autoplay)
        seekVersion++
        ui.value = ui.value.copy(position = start, seekVersion = seekVersion, soundLength = 0.0)
        applyGain()
        // Only when it plays: loaded paused (the last episode at start), it isn't "played" yet, and opening the app
        // writes nothing. Pressing Play later saves the time through playingChanged.
        if (autoplay) {
            lib.updateEpisode(e.id) { it.copy(lastPlayedAt = System.currentTimeMillis(), played = false) }
            engine.play()
        }
        refresh()
    }

    /**
     * After a restart, loads the last episode paused, so the mini player is there as in Overcast. The mini player
     * shows it at once; its chapters are read off the main thread first, so the first page isn't held up.
     */
    fun restoreLast() {
        if (ui.value.episodeId != null) return
        // Not one that was deleted (stopping the player for the delete stamps it as the last played), nor one hidden
        // as explicit (third pass).
        val e = lastRestorable(Cast.lib.data.episodes.values.filter { !Cast.lib.hidesExplicit(it) }) ?: return
        seekVersion++
        ui.value = ui.value.copy(episodeId = e.id, duration = e.duration ?: 0.0, position = e.position, seekVersion = seekVersion)
        scope.launch {
            withContext(Dispatchers.IO) { Cast.lib.published(e.id) }
            // Unless something was loaded meanwhile (Play in the mini player loads the episode itself).
            if (ui.value.episodeId != e.id || engine.source != null) return@launch
            val latest = Cast.lib.episode(e.id) ?: return@launch
            if (latest.isDownloaded && Cast.lib.localFile(latest)?.exists() == true) {
                play(latest, autoplay = false)
            } else {
                // Streamed episode: keep it ready in the mini player without opening an unsolicited HTTP request at start.
                val speed = Cast.lib.podcast(latest.podcastId)?.rules?.speed ?: Cast.settings.v.speed
                ui.value = ui.value.copy(speed = speed)
                refreshSkips(latest.id)
            }
        }
    }

    private fun isStreaming() = engine.source?.startsWith("http", ignoreCase = true) == true

    /**
     * The download is in while this episode plays from the web: carry on from the file, at the same spot, as the
     * iPhone does. Some shows put different sound into each copy they hand out, so the stream and the file can run
     * many seconds apart; once it's downloaded, the copy on the phone is the one that's played.
     */
    fun adoptDownload(episodeId: String) {
        if (ui.value.episodeId != episodeId || !isStreaming()) return
        val e = Cast.lib.episode(episodeId) ?: return
        continueFromFile(e, Cast.lib.localFile(e)?.takeIf { it.exists() } ?: return)
    }

    private fun continueFromFile(e: Episode, file: File, play: Boolean = engine.playWhenReady) {
        android.util.Log.i("CompactCast", "Carrying on from the downloaded copy at ${position().toInt()} s")
        engine.switchTo(file.path, play)
        refreshSkips(e.id)
    }

    /** Re-reads what's skipped and the chapters (after they come in, or a switch changes). */
    fun refreshSkips(episodeId: String) {
        if (ui.value.episodeId != episodeId) return
        val e = Cast.lib.episode(episodeId) ?: return
        soonJob?.cancel()
        applySkips(skipsFor(e), chaptersFor(e))
    }

    private var soonJob: Job? = null

    /**
     * After a chapter tick: what's skipped once the taps stop, worked out off the main thread. The playing audio isn't
     * touched (no seek, no prepare).
     */
    fun refreshSkipsSoon(episodeId: String) {
        soonJob?.cancel()
        soonJob = scope.launch {
            delay(300)
            if (ui.value.episodeId != episodeId) return@launch
            val e = Cast.lib.episode(episodeId) ?: return@launch
            val latest = Cast.lib.episode(episodeId) ?: return@launch
            val (skips, chapters) = withContext(Dispatchers.Default) { skipsFor(latest) to chaptersFor(latest) }
            if (ui.value.episodeId != episodeId) return@launch
            applySkips(skips, chapters)
        }
    }

    private fun applySkips(skips: List<Skip>, chapters: List<Chapter>) {
        ui.value = ui.value.copy(chapters = chapters, skips = skips)
        pushCuts()
        if (engine.isPlaying && loadedId == ui.value.episodeId) skipIfInsideCut()
    }

    /**
     * If a newly active skip (an unticked chapter, or a show's skipped seconds) covers where playback is now, jump past
     * it: while playing, and on Play after it came in while paused. Only strictly inside: at its very start the engine
     * jumps it itself, and may be doing so this moment (counting it here too counted it twice).
     */
    private fun skipIfInsideCut(): Boolean {
        if (engine.source == null || loadedId != ui.value.episodeId) return false
        val from = position()
        val cut = cutAt(from, 0.0)?.takeIf { from > it.start + INSIDE } ?: return false
        val to = pastCuts(from, 0.0)
        if (to <= from) return false
        engine.seek(to)
        holder.sync(to, force = true)
        applyGain()
        // "Stop after this chapter" whose end was inside what was skipped: stopped there. True says so.
        var stopped = false
        ui.value.sleepChapterEnd?.let { end -> if (end > from - 1 && end <= to) { engine.pause(); sleepAtChapterEnd(); stopped = true } }
        showSkipped(cut, to)
        seekVersion++
        refresh()
        trackChapter = ui.value.chapterIndex
        trackPos = ui.value.position
        return stopped
    }

    /**
     * What the engine jumps: what isn't let through with Play anyway, joined where they touch or come within a moment
     * of each other.
     */
    private fun pushCuts() {
        engine.cuts = engineCuts(ui.value.skips.filter { it.id !in allowed }.map { Engine.Cut(it.id, it.start, it.end) })
    }

    /** "Skipped intro · 0:30" under the controls for a while, with Play anyway. */
    private fun showSkipped(s: Skip, to: Double) {
        ui.value = ui.value.copy(lastSkip = Words.of(S.player_skipped_line,
            s.inSentence, Clock.format(to - s.start)), lastSkipId = s.id)
        clearSkip?.cancel()
        clearSkip = scope.launch { delay(30_000); ui.value = ui.value.copy(lastSkip = null, lastSkipId = null) }
    }

    /**
     * What's skipped at [t], if anything (not one let through with Play anyway). A jump uses a [lead]: landing a
     * moment before a skipped chapter counts as landing in it.
     */
    private fun cutAt(t: Double, lead: Double = 0.05): Skip? =
        ui.value.skips.firstOrNull { it.id !in allowed && it.start - lead <= t && t < it.end }

    /** Where playback picks up after the skip at [t] (with [lead], as in [cutAt]), and any straight after it. */
    private fun pastCuts(t: Double, lead: Double = 0.05): Double {
        var at = t
        var c = cutAt(at, lead)
        while (c != null && c.end > at) {
            at = c.end
            c = cutAt(at)
        }
        return at
    }

    /** What's skipped in [e]: the seconds its show always skips at the start and end, and the chapters unticked. */
    fun skipsFor(e: Episode): List<Skip> {
        val rules = Cast.lib.podcast(e.podcastId)?.rules ?: return emptyList()
        // The player's length only for the episode it holds: another episode's was counted from it once.
        val duration = ui.value.duration.takeIf { e.id == ui.value.episodeId && it > 1 } ?: e.duration ?: 0.0
        val out = mutableListOf<Skip>()
        if (rules.skipIntroSeconds > 0) out += Skip("rule-intro", 0.0, rules.skipIntroSeconds, Skip.INTRO)
        if (rules.skipOutroSeconds > 0 && duration > rules.skipOutroSeconds) out += Skip("rule-outro", duration - rules.skipOutroSeconds, duration, Skip.OUTRO)
        val chapters = chaptersFor(e)
        for (start in e.skippedChapters) {
            val i = chapters.indexOfFirst { kotlin.math.abs(it.start - start) < 0.5 }
            if (i < 0) continue
            // The last chapter runs to the end: while the length isn't known (a stream just opened) it waits, and comes
            // in when it is (refresh). Skipped to 0:00, it sent playback back to the start every time it got there.
            val end = chapters.getOrNull(i + 1)?.start ?: duration
            if (end <= chapters[i].start + MIN_CUT) continue
            out += Skip("chapter-$i", chapters[i].start, end, Skip.CHAPTER_OPEN + chapters[i].title + Skip.CHAPTER_CLOSE)
        }
        // One that ends no later than it starts is no skip (and, jumped, went nowhere or back, forever).
        return out.filter { it.end > it.start + MIN_CUT }.sortedBy { it.start }
    }

    /** The sleep timer's fade. */
    private fun applyGain() {
        engine.gain = sleepGain
    }

    /** The chapters the show gives, once read ([Extras]). */
    fun chaptersFor(e: Episode): List<Chapter> = Cast.lib.publishedIfLoaded(e.id)?.chapters ?: Cast.lib.published(e.id)?.chapters.orEmpty()

    /** The show's own chapters and transcript, read the first time an episode plays, so they're there before any download. */
    private fun loadPublished(e: Episode) {
        scope.launch { if (Extras.read(e.id)) refreshSkips(e.id) }
    }

    // endregion

    // region Transport

    /** Plays on from where it is, readying the player first if something stopped it. */
    fun resume() {
        if (engine.source == null) {
            ui.value.episodeId?.let { Cast.lib.episode(it) }?.let { play(it) }
            return
        }
        playOnFromHere()
    }

    fun toggle() {
        if (engine.isPlaying) return engine.pause()
        // Nothing loaded in the engine (only shown in the small player): load it again.
        if (engine.source == null) {
            ui.value.episodeId?.let { Cast.lib.episode(it) }?.let { play(it) }
            return
        }
        playOnFromHere()
    }

    /**
     * Play from where it's paused: past a skip that came in meanwhile (a chapter unticked while paused in it), which the
     * engine, already past its start, would otherwise play.
     */
    private fun playOnFromHere() {
        if (skipIfInsideCut()) return
        engine.play()
    }

    /**
     * Jumps to a spot. Landing in something skipped goes past it, with Play anyway in the player's skip line.
     */
    fun seek(seconds: Double) {
        val t = seconds.coerceAtLeast(0.0)
        val cut = cutAt(t, JUMP_LEAD)
        val to = if (cut != null) pastCuts(t, JUMP_LEAD) else t
        if (engine.source == null) {
            seekVersion++
            ui.value = ui.value.copy(position = to, seekVersion = seekVersion)
            ui.value.episodeId?.let { id -> Cast.lib.updateEpisode(id) { it.copy(position = to) } }
            return
        }
        chapterSleepFollows(to)
        engine.seek(to)
        holder.sync(to, force = true)
        applyGain()
        if (cut != null) showSkipped(cut, to)
        seekVersion++
        refresh()
        // A jump you made yourself: chapters it passes over weren't heard.
        trackChapter = ui.value.chapterIndex
        trackPos = ui.value.position
        // Remember the spot even when paused, so a restart picks up here.
        if (!engine.isPlaying) savePosition()
    }

    /**
     * Back or ahead by that much of what you hear: what's skipped doesn't count, so +30 is 30 seconds of the show even
     * with a skipped chapter in between.
     */
    fun skipBy(seconds: Int) {
        val from = position()
        quietJump(from, skipTarget(cutsNow(), from, seconds.toDouble()), back = seconds < 0, ahead = seconds > 0)
    }

    /** What's being skipped now (not what's let through with Play anyway), start to end, for [skipTarget]. */
    private fun cutsNow() = ui.value.skips.filter { it.id !in allowed }.map { it.start to it.end }

    /**
     * A skip or a drag on the lock screen put its player at [t] (David, Dec 8). Ahead, it's a jump like any other
     * ([seek]). Back, it used to be one too, and a jump lands past a skip, never before it: "back 15" just after a
     * skipped chapter landed inside it and came out at its end again, every time. So back, a place inside a skip is
     * left the way the Back key leaves it ([lockScreenTarget]), quietly.
     */
    private fun jumpFromLockScreen(t: Double) {
        val from = position()
        // The lock screen's bar is a little longer than the episode (the silence behind it is padded): a drag into
        // that stretch lands just before the end, not past it, which ended the episode at once (third pass).
        if (t >= from) return seek(lockScreenAhead(t, ui.value.duration))
        quietJump(from, lockScreenTarget(cutsNow(), from, t), back = true, ahead = false)
    }

    /** Moves from [from] to [t] the way the skip keys do: no "Skipped …" line for a skip on the way. */
    private fun quietJump(from: Double, t: Double, back: Boolean, ahead: Boolean) {
        // Not past the end (when the length is known yet).
        val to = if (ui.value.duration > 1) t.coerceIn(0.0, ui.value.duration - 1) else t.coerceAtLeast(0.0)
        // Quietly: stepping over a skip isn't news. Going back, no lead: landing just before one's start would bounce
        // forward over it again.
        val lead = if (back) 0.0 else 0.05
        val to2 = if (cutAt(to, lead) != null) pastCuts(to, lead) else to
        if (engine.source == null) {
            seekVersion++
            ui.value = ui.value.copy(position = to2, seekVersion = seekVersion)
            ui.value.episodeId?.let { id -> Cast.lib.updateEpisode(id) { it.copy(position = to2) } }
            return
        }
        chapterSleepFollows(to2)
        engine.seek(to2)
        holder.sync(to2, force = true)
        applyGain()
        seekVersion++
        refresh()
        trackChapter = ui.value.chapterIndex
        trackPos = ui.value.position
        if (!engine.isPlaying) savePosition()
    }

    /** Plays something skipped after all (Play anyway), from its start. */
    fun playCut(id: String) {
        val s = ui.value.skips.firstOrNull { it.id == id } ?: return
        allowed += id
        pushCuts()
        chapterSleepFollows(s.start)
        engine.seek(s.start)
        holder.sync(s.start, force = true)
        applyGain()
        ui.value = ui.value.copy(lastSkip = null, lastSkipId = null)
        seekVersion++
        refresh()
        if (!engine.isPlaying) toggle()
    }

    fun nextChapter() {
        refresh() // the live position: ui's can be a moment old, and Next could restart the chapter just begun
        val u = ui.value
        val i = (u.chapterIndex ?: -1) + 1
        if (i < u.chapters.size) seek(u.chapters[i].start)
    }

    fun setSpeed(s: Float) {
        engine.speed = s
        holder.setSpeed(s)
        ui.value = ui.value.copy(speed = s)
    }

    fun setSmartSpeed(on: Boolean) {
        engine.smartSpeed = on
    }

    /** Voice Boost on or off, heard within a moment: the sound already on its way to the speaker plays out first. */
    fun setVoiceBoost(on: Boolean) {
        engine.boost = on
    }

    fun setSleep(minutes: Int?, endOfEpisode: Boolean = false) {
        sleepByChapter = false
        engine.stopAt = null
        fade?.cancel(); sleepGain = 1f; applyGain()
        // Set while paused, it waits for Play like a timer that was running: it pauses with playback (review 8.4).
        val left = minutes?.let { it * 60_000L }
        sleepLeftWhilePaused = if (left != null && !engine.isPlaying) left else null
        ui.value = ui.value.copy(sleepAt = left?.let { System.currentTimeMillis() + it }, sleepPausedLeft = sleepLeftWhilePaused,
            sleepEndOfEpisode = endOfEpisode, sleepChapterEnd = null)
    }

    /** Pauses exactly where the current chapter ends. */
    fun setSleepEndOfChapter() {
        setSleep(null)
        // The live position: ui's is up to 5 s old, and in a chapter's first seconds that picked the chapter before,
        // whose end had passed, so it played on all night (review 3.7).
        refresh()
        sleepByChapter = true
        chapterSleepFollows(ui.value.position)
    }

    /**
     * "Stop after this chapter" is the sleep timer chosen, whichever chapter "this" is by now. Kept apart from
     * [Ui.sleepChapterEnd] because in the last chapter (or before the first) it stands as "stop after this episode",
     * and a jump back out of there makes it the chapter's again.
     */
    private var sleepByChapter = false

    /**
     * "Stop after this chapter" goes with a jump you make, to the end of the chapter playing at [at], where the jump
     * lands (David, Dec 8). The stop point used to stay where it was set, and the engine only stops at a point still
     * ahead of it: after a skip or a scrub past the chapter's end it played on all night with the timer shown as on,
     * and Next chapter paused at once, since the chapter it went to starts on the very sample the one before ends on.
     *
     * For your own jumps only (the skip keys, a scrub, a chapter chosen, the lock screen, Play anyway), and called
     * before the engine is moved, so it never meets the old point at the new place. A skip jumped by itself doesn't
     * come here: the chapter is still the one you chose, and [skipped] stops where its end was inside the skip.
     *
     * The engine stops on that very sample. In the last chapter there's no such point: it's the episode's end, which
     * "stop after this episode" waits for (the length may be a moment off, and the next episode mustn't start).
     */
    private fun chapterSleepFollows(at: Double) {
        if (!sleepByChapter) return
        val u = ui.value
        val end = chapterStop(u.chapters.map { it.start }, u.duration, at)
        engine.stopAt = end
        if (u.sleepChapterEnd != end || u.sleepEndOfEpisode != (end == null))
            ui.value = u.copy(sleepChapterEnd = end, sleepEndOfEpisode = end == null)
    }

    private fun sleepAtChapterEnd() {
        sleepByChapter = false
        engine.stopAt = null
        if (engine.isPlaying) engine.pause()
        ui.value = ui.value.copy(sleepChapterEnd = null)
    }

    /** True inside [stop], so the player's own state changes there are ignored. */
    private var stopping = false

    fun stop() {
        savePosition()
        stopping = true
        try {
            // Let go first: the engine's pause below saves nothing over the exact place just saved.
            loadedId = null
            engine.unload()
            holder.end()
        } finally {
            stopping = false
        }
        engine.cuts = emptyList()
        allowed.clear()
        engine.stopAt = null
        sleepByChapter = false
        sleepLeftWhilePaused = null
        fade?.cancel(); sleepGain = 1f; applyGain()
        seekVersion++
        ui.value = Ui(seekVersion = seekVersion)
    }

    // endregion

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var ticks = 0
            while (isActive && engine.isPlaying) {
                delay(500)
                refresh()
                ticks++
                if (ticks % 10 == 0) { trackListening(); holder.sync(position()) }
                // The spot is saved every 30 s while playing (and on every pause and seek).
                if (ticks % 60 == 0) savePosition()
                ui.value.sleepAt?.let { at -> if (at - System.currentTimeMillis() <= FADE_MS && fade?.isActive != true) fadeOutAndPause(at) }
                // Stop after this chapter, as a backstop: the engine stops on the very sample, but only at a point
                // still ahead of what it has decoded, so a stop set within that last half second was passed (third pass).
                ui.value.sleepChapterEnd?.let { end -> if (position() >= end) sleepAtChapterEnd() }
            }
        }
    }

    /** The sleep timer's last seconds: the voice fades away, then playback pauses. */
    private fun fadeOutAndPause(at: Long) {
        fade = scope.launch {
            while (isActive) {
                val left = at - System.currentTimeMillis()
                if (left <= 0) break
                sleepGain = (left.toFloat() / FADE_MS).coerceIn(0f, 1f)
                applyGain()
                delay(250)
            }
            if (!isActive) return@launch
            engine.pause()
            sleepGain = 1f; applyGain()
            sleepLeftWhilePaused = null
            ui.value = ui.value.copy(sleepAt = null, sleepPausedLeft = null)
        }
    }

    fun refresh() {
        val d = engine.durationSeconds.takeIf { it > 0 } ?: ui.value.duration
        val learned = ui.value.duration <= 1 && d > 1
        ui.value = ui.value.copy(playing = engine.isPlaying, position = position(), duration = d, seekVersion = seekVersion,
            soundLength = engine.durationSeconds.takeIf { engine.source != null && loadedId == ui.value.episodeId } ?: 0.0)
        // A stream whose feed gave no length: now it's known, what counts from the end (the last seconds skipped) applies.
        if (learned) ui.value.episodeId?.let { refreshSkips(it) }
    }

    private fun savePosition() {
        val id = ui.value.episodeId ?: return
        // Mid-switch the player already holds the next episode (at 0:00): never save its place onto this one.
        if (loadedId != id) return
        val pos = position()
        Cast.lib.updateEpisode(id) { it.copy(position = pos, lastPlayedAt = System.currentTimeMillis()) }
    }

    /**
     * At the end of an episode: it's marked played, and the next ready one
     * from My Feed (in its sort order) plays, or waits paused in the mini
     * player when continuous playback is off. The player clears if there's none.
     */
    private fun finished() {
        val id = ui.value.episodeId ?: return
        // Played to the end: the last chapter was heard too.
        trackChapter?.let { if (it == ui.value.chapters.lastIndex) markHeard(it) }
        val lib = Cast.lib
        val title = lib.episode(id)?.title ?: ""
        lib.markPlayed(id, true)
        // "Stop after this episode" means stop, even with continuous playback on.
        val sleepAfter = ui.value.sleepEndOfEpisode
        ui.value = ui.value.copy(sleepEndOfEpisode = false)
        val settings = Cast.settings.v
        // A playlist started with its Play button plays through, in its order, with or without "Play the next episode"
        // (David, Nov 26); it streams what isn't downloaded yet. Pressing Play on anything else ends it (Actions.play).
        val queue = lib.data.upNext
        val queued = queue.firstNotNullOfOrNull { q -> lib.episode(q)?.takeIf { it.id != id && !it.played && !it.dismissed && !lib.hidesExplicit(it) } }
        if (queued != null) {
            lib.edit { d -> d.copy(upNext = d.upNext.drop(d.upNext.indexOf(queued.id) + 1)) }
            if (com.slowpixels.compactcast.Actions.shouldAutoDownload(queued, false)) com.slowpixels.compactcast.Actions.download(queued, quiet = true)
            play(queued, autoplay = !sleepAfter)
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(if (!sleepAfter) S.player_playing_next else S.player_up_next, queued.title), 6)
            return
        }
        if (queue.isNotEmpty()) lib.edit { it.copy(upNext = emptyList()) }
        val next = lib.sortFeed(lib.myFeed().filter { it.id != id && it.isDownloaded }, settings.feedSort).firstOrNull()
        if (next != null) {
            val go = settings.continuousPlayback && !sleepAfter
            play(next, autoplay = go)
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(if (go) S.player_playing_next else S.player_up_next, next.title), 6)
        } else {
            stop()
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.player_finished))
        }
    }

    fun file(e: Episode): File? = Cast.lib.localFile(e)

    /**
     * Marks a chapter heard when playback moves on from it by itself (not by
     * your own jump). Chapters skipped on the way (unticked ones) aren't.
     */
    private fun trackListening() {
        val u = ui.value
        val i = u.chapterIndex
        val prev = trackChapter
        if (prev != null && i != null && i > prev && u.position >= trackPos) markHeard(prev)
        trackChapter = i
        trackPos = u.position
    }

    private fun markHeard(i: Int) {
        val id = ui.value.episodeId ?: return
        val start = ui.value.chapters.getOrNull(i)?.start ?: return
        Cast.lib.updateEpisode(id) { e ->
            if (e.heardChapters.any { kotlin.math.abs(it - start) < 0.5 }) e else e.copy(heardChapters = e.heardChapters + start)
        }
    }

    companion object {
        private const val FADE_MS = 10_000L
        /** How far before a skip a jump may land and still count as landing in it. */
        private const val JUMP_LEAD = 1.5
        /** A skip shorter than this (or one that ends before it starts) isn't one. */
        internal const val MIN_CUT = 0.05
        /** How far into a skip playback must be to count as inside it (at its very start, the engine jumps it itself). */
        private const val INSIDE = 0.05
        /** A chapter counts as playing from this long before its start, as [Ui.chapterIndex] shows it. */
        internal const val CHAPTER_LEAD = 0.5

        /**
         * The cuts as the engine jumps them: real ones only (longer than [MIN_CUT]), sorted, and joined where they
         * overlap, touch or come within a moment of each other (cuts sit in the pause just after a line starts). A
         * joined cut keeps the first one's id, for "Skipped …" and Play anyway.
         */
        internal fun engineCuts(cuts: List<Engine.Cut>): List<Engine.Cut> {
            val out = mutableListOf<Engine.Cut>()
            for (c in cuts.filter { it.end > it.start + MIN_CUT }.sortedBy { it.start }) {
                val last = out.lastOrNull()
                if (last != null && c.start <= last.end + 0.05) { if (c.end > last.end) out[out.size - 1] = last.copy(end = c.end) }
                else out += c
            }
            return out
        }

        /** Where a lock-screen jump ahead to [t] lands in an episode [duration] long (0: not known yet). */
        internal fun lockScreenAhead(t: Double, duration: Double): Double =
            if (duration > LOCK_END_MARGIN) minOf(t, duration - LOCK_END_MARGIN) else t

        /** How far before the end a lock-screen drag past it lands: time to see where you are and drag back. */
        internal const val LOCK_END_MARGIN = 3.0

        /** The most recently played unfinished, undeleted episode that can still play (downloaded or streamable). */
        internal fun lastRestorable(episodes: Collection<Episode>): Episode? =
            episodes.filter { it.canPlay && !it.played && !it.dismissed && it.lastPlayedAt != null }.maxByOrNull { it.lastPlayedAt ?: 0 }

        /**
         * Where a skip of [seconds] (back when negative) from [from] lands, counting only time that isn't skipped: [cuts]
         * (start to end) are stepped over as if they weren't there. Ones that overlap or nest (an unticked chapter with
         * the show's first seconds inside it) count as one; skipping back from just after one used to land inside it and
         * bounce forward again, every time.
         */
        internal fun skipTarget(cuts: List<Pair<Double, Double>>, from: Double, seconds: Double): Double {
            val merged = mergeCuts(cuts)
            var t = from
            var left = kotlin.math.abs(seconds)
            if (seconds > 0) {
                while (left > 0) {
                    val next = merged.firstOrNull { it.second > t }
                    if (next == null || next.first >= t + left) { t += left; break }
                    if (next.first > t) left -= next.first - t
                    t = next.second
                }
            } else {
                while (left > 0) {
                    val prev = merged.lastOrNull { it.first < t }
                    if (prev == null || prev.second <= t - left) { t -= left; break }
                    if (prev.second < t) left -= t - prev.second
                    t = prev.first
                }
            }
            return t
        }

        /**
         * Where a jump made on the lock screen lands: playback is at [from], and the lock screen's player was put at
         * [to]. Ahead, or back to a place that isn't cut, that's [to] itself (a drag stays where it was dropped).
         * Back into a cut, it's before the cut by as much as the jump went into it: where the Back key lands
         * ([skipTarget]), and never the cut's end again.
         */
        internal fun lockScreenTarget(cuts: List<Pair<Double, Double>>, from: Double, to: Double): Double {
            if (to >= from) return to
            val cut = mergeCuts(cuts).firstOrNull { it.first <= to && to < it.second } ?: return to
            // Counted from the cut's end (or from where playback is, if that's inside it): what's left goes before it.
            val edge = minOf(from, cut.second)
            return skipTarget(cuts, edge, to - edge)
        }

        /**
         * Where "Stop after this chapter" pauses with playback at [at]: the end of the chapter playing there, which is
         * the next one's start. A place right at a chapter's start (or within the half second before it, where the
         * screen already shows it) is in that chapter, not at the end of the one before. [starts] are the chapters'
         * starts in order. Null when the chapter is the last one, or there is none there, or the episode's length
         * ([duration]) isn't known: then it's the episode's end, and "stop after this episode" does it.
         */
        internal fun chapterStop(starts: List<Double>, duration: Double, at: Double): Double? {
            val i = starts.indexOfLast { it <= at + CHAPTER_LEAD }
            if (i < 0) return null
            val end = starts.getOrNull(i + 1) ?: return null
            return end.takeIf { it < duration - 1 }
        }

        /** [cuts] as separate, sorted stretches: overlapping or touching ones joined. */
        internal fun mergeCuts(cuts: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
            val out = mutableListOf<Pair<Double, Double>>()
            for (c in cuts.filter { it.second > it.first }.sortedBy { it.first }) {
                val last = out.lastOrNull()
                if (last != null && c.first <= last.second) out[out.size - 1] = last.first to maxOf(last.second, c.second)
                else out += c
            }
            return out
        }
    }
}
