package com.slowpixels.compactcast.play

import android.os.SystemClock
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlaybackState
import com.thelightphone.sdk.audio.LightPlayerSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * Light's own player, playing silence the length of the episode, for what LightOS gives a player and a tool can't ask
 * Android for itself: audio focus (a call pauses the episode), the foreground service that keeps it playing with the
 * phone locked, and the lock screen, which shows the episode's title and show. The episode's sound comes from [Engine];
 * this follows it and it follows this:
 *
 * - Play and pause from the lock screen, a headset or a call reach this player: [onPlay] and [onPause] pass them on.
 *   What only echoes CompactCast's own commands (Light's player answers a moment later), a silence that ran out, and a
 *   player that broke are not passed on. Play that Light's player refuses (a call is on) pauses the engine too.
 * - A skip or a drag on the lock screen moves this player: [onJump] passes the new place on. Every one counts: this
 *   player is never put back where the engine is while it may hold a skip that hasn't been passed on yet ([stand]).
 * - The engine's place is set here every few seconds, and at once after every jump, so the lock screen keeps up.
 *
 * The silence is one file a sound would take hundreds of megabytes for, made in an instant: a WAV header, then nothing
 * written at all. The filesystem keeps the unwritten part as a hole, which reads as zeros, which is silence. It runs on
 * well past the episode's length ([silenceFor]), and is made longer if the episode gets near its end, so it never ends
 * first: an ended silence once paused the engine just short of its end, so the next episode never came.
 */
class Holder(private val scope: CoroutineScope, private val dir: File) {
    var onPlay: () -> Unit = {}
    var onPause: () -> Unit = {}
    var onJump: (Double) -> Unit = {}

    private var player: LightAudioPlayer? = null
    /** Connecting via [LightAudioPlayer.awaitReady]; kept off [player] until ready so a refusal can't crash callers. */
    private var pendingPlayer: LightAudioPlayer? = null
    private var owner: Any? = null

    /** Some Light player handle is attached or connecting (a screen's, or the headless one for Light Car). */
    val hasHandle get() = player != null || pendingPlayer != null
    private var watching: Job? = null
    private var loadJob: Job? = null
    private var loadGen = 0
    private var loading = false
    private var loadReady = false
    /** Sound is wanted: the engine is playing. */
    private var want = false
    /** What's loaded: the episode's id, and where the engine was last told to the holder. */
    private var item: Item? = null
    /** How long the silence is (loaded, or loading): the episode and a good margin. */
    private var holds = 0.0
    /**
     * Where Light's player should be: the place CompactCast last put it, or last took from it ([synced], at the time
     * [syncedAt]), and on from there while it plays ([expectedPosition]). Light's player somewhere else is the
     * listener's hand on the lock screen ([stand]); the engine somewhere else is only drift ([sync]).
     */
    private var synced = 0.0
    private var syncedAt = 0L
    /** Last time CompactCast itself sent a seek to Light's audio service, so async IPC lag isn't read back as a jump. */
    private var lastSeekSentAt = 0L
    /** Last time CompactCast asked Light's player to play, pause or load: its answer takes a moment to come back. */
    private var lastCommandAt = 0L
    /**
     * Light's player has been seen where the last seek or command of CompactCast's left it (or that answer is
     * overdue): from then on, where it shows is its own again, and a different place is the listener's ([stand]).
     */
    private var answered = true
    /**
     * Whether Light's player is to be playing, as CompactCast last told it or last took from it. If it says otherwise,
     * someone else changed it since (the lock screen, a headset, a call): a load's end goes by that ([afterLoad]).
     */
    private var agreed = false
    /** The silence reached its end since it was last put in place: where it is now says nothing about the lock screen. */
    private var ranOut = false
    /** Passing the listener's play or pause on to the engine: Light's player is already where the listener put it. */
    private var following = false
    /** Passing the listener's skip or drag on to the engine ([onJump]): Light's player is already there. */
    private var jumping = false
    /** Bumped with each command, so the watch over Light's player looks again once its answer is due. */
    private val commands = MutableStateFlow(0)
    private var speed = 1f

    private data class Item(val id: String, val title: String, val show: String?, val seconds: Double)

    /** The phone's clock since it started: a change of the time of day can't look like a jump or a late answer. */
    private fun now() = SystemClock.elapsedRealtime()

    private fun commanded() {
        lastCommandAt = now()
        answered = false
        commands.value++
    }

    /** Sends Light's player to [at]. Until it's seen there, where it shows may still be where it was ([stand]). */
    private fun put(p: LightAudioPlayer, at: Double, t: Long) {
        lastSeekSentAt = t
        answered = false
        p.seekTo((at * 1000).toLong().coerceAtLeast(0L))
        ranOut = false
    }

    /** Tells Light's player to play or pause, and keeps what it was told ([agreed]). */
    private fun tell(p: LightAudioPlayer, play: Boolean) {
        agreed = play
        if (play) p.play() else p.pause()
    }

    /**
     * The engine plays, or doesn't, as of [since]: the place kept for Light's player is carried over the change (it
     * moves on only while playing: [carried]), so the time it stood still is never read as a jump.
     */
    private fun wanting(on: Boolean, since: Long = now()) {
        if (want == on) return
        val (place, from) = carried(synced, syncedAt, since, want, speed)
        synced = place
        syncedAt = from
        want = on
    }

    /** A screen is up: a new handle on Light's player for it, joining the session if one is already playing. */
    fun attach(by: Any, audio: LightAudio) {
        release()
        owner = by
        val p = runCatching { audio.newPlayer(LightPlayerSpec(usage = LightAudioUsage.Speech, playback = LightAudioPlayback.Detached)) }
            .onFailure { android.util.Log.w("CompactCast", "No lock-screen player", it) }
            .getOrNull() ?: return
        pendingPlayer = p
        watching = scope.launch {
            if (!p.awaitReady()) {
                if (pendingPlayer === p) pendingPlayer = null
                if (player === p) player = null
                return@launch
            }
            if (pendingPlayer !== p) return@launch
            pendingPlayer = null
            player = p
            // The session may be playing already (the tool opened again over it): that's how it was left.
            agreed = p.playWhenReady.value
            item?.let { startLoad(p, it).join() }
            launch { watchState(p) }
            launch { watchJumps(p) }
        }
    }

    /** That window is closing: the handle stays, so the lock screen goes on working with the tool closed. */
    fun detach(by: Any) {
        if (by === owner) owner = null
    }

    /** The engine has an episode, [seconds] long (or unknown: 0), at [at]. */
    fun begin(id: String, title: String, show: String?, seconds: Double, at: Double, play: Boolean) {
        val it = Item(id, title, show, if (seconds > 1) seconds else LONG)
        want = play
        synced = at
        syncedAt = now()
        commanded()
        if (it == item) {
            if (coverTo(at) || loading) return
            val p = player ?: return
            if (loadReady && p.playbackState.value != LightPlaybackState.Ended) {
                put(p, at, syncedAt)
                tell(p, play)
            } else {
                startLoad(p, it)
            }
            return
        }
        item = it
        holds = silenceFor(maxOf(it.seconds, at))
        val p = player ?: return
        startLoad(p, it)
    }

    /** The episode's length came to light (a stream): the silence follows. */
    fun lengthKnown(seconds: Double) {
        val was = item ?: return
        if (seconds <= 1 || abs(was.seconds - seconds) < 1) return
        val it = was.copy(seconds = seconds)
        item = it
        holds = silenceFor(maxOf(seconds, expectedPosition(now())))
        val p = player ?: return
        startLoad(p, it)
    }

    /**
     * The episode is at [at]: if that's near the end of the silence (its length was wrong, or unknown), a longer one is
     * loaded there. True when a load began (it puts Light's player in place, playing or not, by itself).
     */
    private fun coverTo(at: Double): Boolean {
        val it = item ?: return false
        if (!needsLonger(holds, at)) return false
        holds = silenceFor(maxOf(it.seconds, at))
        android.util.Log.i("CompactCast", "Lock-screen silence made longer: ${holds.toInt()} s")
        val p = player ?: return true
        startLoad(p, it)
        return true
    }

    private fun cancelLoad() {
        loadGen++
        loadJob?.cancel()
        loadJob = null
        loading = false
        loadReady = false
    }

    private fun startLoad(p: LightAudioPlayer, it: Item): Job {
        loadJob?.cancel()
        val gen = ++loadGen
        loading = true
        loadReady = false
        val job = scope.launch {
            try {
                load(p, it, gen)
            } finally {
                if (loadGen == gen) {
                    loading = false
                    loadJob = null
                }
            }
        }
        loadJob = job
        return job
    }

    private suspend fun load(p: LightAudioPlayer, it: Item, gen: Int) {
        val length = holds
        val file = withContext(Dispatchers.IO) { silence(length) } ?: return
        if (gen != loadGen || player !== p || item != it) return
        val initialAt = expectedPosition(now()).coerceIn(0.0, length)
        commanded()
        p.setMediaQueue(
            items = listOf(LightAudioItem(
                source = LightAudioSource.FileSource(file),
                // The episode's own length for the lock screen; the silence under it runs on a while longer.
                metadata = LightMediaMetadata(title = it.title, artist = it.show, album = it.show, durationMs = (it.seconds * 1000).toLong()),
                id = it.id,
            )),
            startPositionMs = (initialAt * 1000).toLong().coerceAtLeast(0L),
        )
        // The player clamps a seek to the length it knows now: wait for this file's.
        val ready = withTimeoutOrNull(3_000) {
            p.queue.first { q -> q.firstOrNull()?.id == it.id }
            p.durationMs.first { d -> d > 0 }
        } != null
        if (gen != loadGen || player !== p || item != it) return
        val t = now()
        val at = expectedPosition(t).coerceAtLeast(0.0)
        p.speed = speed
        synced = at
        syncedAt = t
        put(p, at, t)
        if (ready) loadReady = true
        // While it loaded, nothing Light's player did was listened to ([follow]), and it used to be told to play (or
        // pause) again here whatever had happened: a pause pressed on the lock screen in that moment (there's a load
        // about a second into most episodes, when the real length comes to light) was undone, and so was Play. A load
        // doesn't change whether Light's player is to play; only someone else does. So if that's no longer what
        // CompactCast last told it, the listener (or a call) changed it meanwhile, and that's passed on, not
        // overridden (David, Dec 8, third pass).
        when (afterLoad(want, agreed, p.playWhenReady.value)) {
            AfterLoad.Play -> tell(p, true)
            AfterLoad.Pause -> tell(p, false)
            AfterLoad.Leave -> agreed = want
            AfterLoad.PassPause -> {
                android.util.Log.i("CompactCast", "Lock screen: pause (while the silence loaded)")
                agreed = false
                wanting(false, t)
                pass(onPause)
            }
            AfterLoad.PassPlay -> {
                android.util.Log.i("CompactCast", "Lock screen: play (while the silence loaded)")
                agreed = true
                wanting(true, t)
                pass(onPlay)
            }
        }
        commanded()
    }

    /** The engine plays or pauses: so does the lock screen's player. */
    fun playing(on: Boolean, at: Double) {
        val t = now()
        val p = player
        // Judged before anything changes: Light's player may hold a skip the watch hasn't passed on yet.
        val stood = if (p != null) stand(p, t) else Stand.Unsure
        wanting(on, t)
        // Passing on the listener's own play or pause: Light's player is there already, and after a call it should
        // still be waiting to play on by itself (pausing it here would keep it from coming back).
        if (!following) commanded()
        // And it's where the listener put it: a skip and then Play or Pause on the lock screen, all within the second
        // between two looks, had the skip undone here, by moving Light's player back to where the engine was. So
        // unless it plainly stands where it should, it's left alone, and the watch passes on what it finds (David,
        // Dec 8, third pass).
        val theirs = following && stood != Stand.Steady && item != null && loadReady && !loading && !ranOut
        if (!theirs) place(at, force = true, stood, t) else if (stood == Stand.Moved) lookSoon()
        if (loading || following || p == null) return
        tell(p, on)
    }

    /** The engine is at [at]: the lock screen is moved there if it has drifted (speed, Smart Speed, cuts), or at once. */
    fun sync(at: Double, force: Boolean = false) {
        val t = now()
        val p = player
        place(at, force, if (p != null && !jumping) stand(p, t) else Stand.Unsure, t)
    }

    /**
     * Puts Light's player where the engine is ([at]), or doesn't ([move]): [stood] is how it stood a moment ago
     * against the place kept for it. The every-few-seconds sync used to move it back to the engine's place whenever the
     * two were more than a moment apart, and that's also how they are just after a skip on the lock screen that the
     * watch hasn't seen yet (it looks once a second, and didn't look for two after any seek): the skip was undone. On
     * the simulator, of three presses a second apart only two were ever applied, three rounds out of three (David,
     * Dec 8, third pass).
     */
    private fun place(at: Double, force: Boolean, stood: Stand, t: Long) {
        val p = player
        if (p == null || loading || (item != null && needsLonger(holds, at))) {
            // No player yet, or a load (the one running, or a longer silence from here): it puts Light's player in
            // place, playing or not, when it's done, by the engine's place as kept here.
            synced = at
            syncedAt = t
            coverTo(at)
            return
        }
        // A silence that ran out starts over from 0 at Play: it's loaded again in place instead.
        if (p.playbackState.value == LightPlaybackState.Ended) {
            synced = at
            syncedAt = t
            item?.let { startLoad(p, it) }
            return
        }
        val shown = p.positionMs.value / 1000.0
        val what = when {
            // A load that never said it was done: put in place every time, until it does.
            !loadReady -> Move.Seek
            // Run out and started over from 0: put back, as before.
            ranOut -> if (force || abs(shown - at) > CLOSE) Move.Seek else Move.None
            else -> move(force, jumping, stood, shown, at)
        }
        when (what) {
            // The watch looks at it next (at once if it can, or when the answer to the last seek is due).
            Move.Leave -> return
            Move.None -> {
                synced = at
                syncedAt = t
            }
            Move.Seek -> {
                synced = at
                syncedAt = t
                put(p, at, t)
            }
            Move.Carry -> {
                // As far on from the engine's new place as the listener had moved it from the old one: the watch
                // finds it there once this seek has been answered, and passes it on.
                val ahead = shown - expectedPosition(t)
                android.util.Log.i("CompactCast", "Lock screen moved the place by ${"%.1f".format(java.util.Locale.ROOT, ahead)} s just before a jump: kept")
                synced = at
                syncedAt = t
                put(p, at + ahead, t)
            }
        }
        if (!loadReady && p.durationMs.value > 0L && p.queue.value.firstOrNull()?.id == item?.id) loadReady = true
    }

    fun setSpeed(s: Float) {
        // Re-anchor with the old speed first so watchJumps never mistakes the rate change for a lock-screen seek.
        val t = now()
        synced = expectedPosition(t)
        syncedAt = t
        speed = s
        player?.speed = s
    }

    /** Nothing loaded any more. */
    fun end() {
        want = false
        item = null
        holds = 0.0
        cancelLoad()
        player?.stop()
        agreed = false
        commanded()
    }

    /**
     * Light's player plays or pauses by itself only for the listener (the lock screen, a headset, a call): that's passed
     * on to the engine, by [follow]. Looked at again whenever it changes and after each command of CompactCast's, since
     * a refused Play changes nothing on Light's side and has to be noticed by its silence.
     */
    private suspend fun watchState(p: LightAudioPlayer) {
        combine(p.isPlaying, p.playbackState, commands) { playing, state, _ -> playing to state }.collectLatest { (playing, state) ->
            if (state == LightPlaybackState.Ended) ranOut = true
            val changed = now()
            while (true) {
                val t = now()
                when (follow(want, playing, state, p.error.value != null, loading, item != null, t - lastCommandAt, t - changed)) {
                    Follow.None -> return@collectLatest
                    Follow.Wait -> delay(WAIT_STEP_MS)
                    Follow.Play -> {
                        android.util.Log.i("CompactCast", "Lock screen: play")
                        agreed = p.playWhenReady.value
                        // It has played since its state changed, and stood still until then.
                        wanting(true, changed)
                        pass(onPlay)
                        return@collectLatest
                    }
                    Follow.Pause -> {
                        android.util.Log.i("CompactCast", "Lock screen: pause ($state)")
                        agreed = p.playWhenReady.value
                        // It has stood still since its state changed (or never played, if Play was refused).
                        wanting(false, changed)
                        pass(onPause)
                        return@collectLatest
                    }
                    Follow.Extend -> {
                        extend()
                        return@collectLatest
                    }
                    Follow.Quiet -> {
                        tell(p, false)
                        commanded()
                        return@collectLatest
                    }
                }
            }
        }
    }

    private fun pass(f: () -> Unit) {
        following = true
        try { f() } finally { following = false }
    }

    /** The silence ran out while the episode plays on: a longer one, at the episode's place. */
    private fun extend() {
        val it = item ?: return
        val p = player ?: return
        if (holds >= MAX_SILENCE) return
        holds = silenceFor(maxOf(it.seconds, expectedPosition(now())))
        android.util.Log.i("CompactCast", "Lock-screen silence ran out: made longer, ${holds.toInt()} s")
        startLoad(p, it)
    }

    /**
     * A skip or drag on the lock screen: the holder's place moves by itself. Its place is compared with where it should
     * be by now, a second at a time ([look]); a difference of more than a few seconds was a hand on the lock screen.
     */
    private suspend fun watchJumps(p: LightAudioPlayer) {
        while (scope.isActive) {
            delay(1_000)
            look(p)
        }
    }

    /**
     * One look at Light's player for a skip or drag on the lock screen, which is passed on ([onJump]). Light's player
     * stays where the listener put it: the engine goes there, and when it says so ([sync], forced) nothing is sent
     * back. It used to be sent to that same place again, which undid a press made in the moment since its place was
     * read, and blinded the watch for two seconds to any other (David, Dec 8, third pass).
     */
    private fun look(p: LightAudioPlayer) {
        if (player !== p) return
        val t = now()
        if (ranOut) {
            if (!readable(p) || shouldIgnoreJumpCheck(lastSeekSentAt, t) || shouldIgnoreJumpCheck(lastCommandAt, t)) return
            // The silence ran out and started over from 0 (Play on the lock screen): it's put back, not followed.
            sync(expectedPosition(t), force = true)
            return
        }
        when (stand(p, t)) {
            Stand.Unsure -> {}
            Stand.Steady -> coverTo(expectedPosition(t))
            Stand.Moved -> {
                val expected = expectedPosition(t)
                val shown = p.positionMs.value / 1000.0
                android.util.Log.i("CompactCast", "Lock screen moved the place: ${"%.1f".format(java.util.Locale.ROOT, expected)} -> ${"%.1f".format(java.util.Locale.ROOT, shown)} (playing $want)")
                synced = shown
                syncedAt = t
                jumping = true
                try { onJump(shown) } finally { jumping = false }
            }
        }
    }

    /** A look now, not at the watch's next second: there is something to pass on. After what's running now is done. */
    private fun lookSoon() {
        val p = player ?: return
        scope.launch { look(p) }
    }

    /**
     * Whether where Light's player shows says anything: only with this episode's silence loaded, and simply playing or
     * paused as the engine is.
     */
    private fun readable(p: LightAudioPlayer): Boolean {
        val current = item ?: return false
        if (loading || !loadReady) return false
        if (p.durationMs.value <= 0L || p.queue.value.firstOrNull()?.id != current.id) return false
        // Only a player that's simply playing or paused: not one buffering, stopped, or at the end of its silence.
        if (p.playbackState.value != LightPlaybackState.Ready) return false
        // Playing while the engine isn't, or the other way round (focus refused, a pause on its way): that's for
        // watchState to settle, not a jump.
        return want == p.isPlaying.value
    }

    /** How Light's player stands at [t] against where it should be ([Stand]); unsure whenever its place can't be read. */
    private fun stand(p: LightAudioPlayer, t: Long): Stand {
        if (ranOut || !readable(p)) return Stand.Unsure
        val s = stand(p.positionMs.value / 1000.0, expectedPosition(t), p.durationMs.value / 1000.0, answered, lastSeekSentAt, lastCommandAt, t)
        if (s != Stand.Unsure) answered = true
        return s
    }

    private fun expectedPosition(now: Long): Double = expectedPosition(synced, syncedAt, now, want, speed)

    private fun release() {
        cancelLoad()
        watching?.cancel()
        watching = null
        pendingPlayer?.release()
        pendingPlayer = null
        player?.release()
        player = null
        owner = null
    }

    /**
     * A WAV of [seconds] of silence (16-bit, mono, 4 kHz), its sound never written: a hole the filesystem reads as
     * zeros. Kept for the episode playing; others are deleted.
     */
    private fun silence(seconds: Double): File? = runCatching {
        val frames = (seconds.coerceIn(1.0, MAX_SILENCE) * RATE).toLong()
        val data = frames * 2
        val file = File(dir, "hold-${frames}.wav")
        dir.listFiles { f -> f.name.startsWith("hold-") && f != file }?.forEach { it.delete() }
        if (file.length() == 44 + data) return@runCatching file
        RandomAccessFile(file, "rw").use { f ->
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(data.toInt())
            f.setLength(0)
            f.write(h.array())
            f.setLength(44 + data)
        }
        file
    }.onFailure { android.util.Log.w("CompactCast", "No silence for the lock screen", it) }.getOrNull()

    /** What to do about Light's player, from [follow]. */
    internal enum class Follow {
        /** It agrees with the engine, or isn't to be listened to now. */
        None,
        /** Look again in a moment: an answer to CompactCast's own command may still be on its way. */
        Wait,
        /** The listener pressed play (the lock screen, a headset), or a call ended. */
        Play,
        /** The listener paused, a call came, or Play was refused. */
        Pause,
        /** The silence ran out while the episode plays on: make it longer, don't pause. */
        Extend,
        /** Light's player plays with nothing loaded: quiet it. */
        Quiet,
    }

    /** How Light's player stands against where it should be, from [stand]. */
    internal enum class Stand {
        /** Where it should be, or near enough: nothing but time has moved it. */
        Steady,
        /** Somewhere else, by a hand on the lock screen: a skip key or a drag. */
        Moved,
        /** It can't be said yet: a seek or command of CompactCast's own may not have been answered. */
        Unsure,
    }

    /** What [sync] does with Light's player, from [move]. */
    internal enum class Move {
        /** It's left as it is, and so is the place kept for it: the listener may have moved it, and the watch says. */
        Leave,
        /** It's where the engine is, near enough: nothing is sent. */
        None,
        /** It's put where the engine is. */
        Seek,
        /** It's put where the engine is and as far on as the listener had just moved it, for the watch to pass on. */
        Carry,
    }

    /** What the end of a load does about playing, from [afterLoad]. */
    internal enum class AfterLoad {
        /** Nobody else touched it: it's told to play, as the engine does. */
        Play,
        /** Nobody else touched it: it's told to pause, as the engine is. */
        Pause,
        /** Someone else changed it, to what the engine does anyway: nothing to tell either. */
        Leave,
        /** The listener paused it (or a call did) while it loaded: the engine is paused, and it's left paused. */
        PassPause,
        /** The listener pressed play while it loaded: the engine plays, and it's left playing. */
        PassPlay,
    }

    companion object {
        private const val RATE = 4_000
        /** A stream that doesn't say how long it is. */
        private const val LONG = 4 * 3600.0
        /** The longest silence made. */
        internal const val MAX_SILENCE = 24 * 3600.0
        /**
         * How long after CompactCast sends Light's audio service a seek (or a command) its answer may take: until it's
         * seen where it was sent, or this has passed, a different place isn't read as the listener's ([stand]).
         */
        internal const val SEEK_SETTLE_MS = 2_000L
        /**
         * After CompactCast asks Light's player to play, pause or load, its state is its own answer still on the way for
         * this long, and isn't read as the listener's. Play not taken by then was refused (a call is on): the engine pauses.
         */
        internal const val PLAY_SETTLE_MS = 1_500L
        /** A pause from Light's player that lasts less than this is the blink of a seek, not the listener's. */
        internal const val PAUSE_DEBOUNCE_MS = 400L
        private const val WAIT_STEP_MS = 100L
        /** The silence is made longer when the episode comes within this of its end. */
        internal const val COVER_MARGIN = 30.0
        /** More than this between where Light's player is and where it should be was a hand on the lock screen. */
        private const val JUMP_SECONDS = 4.0
        /** Within this of a place is there, near enough: Light's player isn't moved for less, and has answered a seek. */
        internal const val CLOSE = 1.5

        internal fun expectedPosition(synced: Double, syncedAt: Long, now: Long, playing: Boolean, speed: Float): Double =
            synced + if (playing) (now - syncedAt).coerceAtLeast(0L) / 1000.0 * speed else 0.0

        /**
         * The place kept for Light's player, and its time, as playing begins or stops at [since]: it was [playing] (or
         * not) from [syncedAt] until then. Never from before [syncedAt]: what was put in place since isn't gone back on.
         */
        internal fun carried(synced: Double, syncedAt: Long, since: Long, playing: Boolean, speed: Float): Pair<Double, Long> {
            val from = maxOf(since, syncedAt)
            return expectedPosition(synced, syncedAt, from, playing, speed) to from
        }

        internal fun shouldIgnoreJumpCheck(lastSeekSentAt: Long, nowMs: Long, settleMs: Long = SEEK_SETTLE_MS): Boolean =
            lastSeekSentAt > 0L && nowMs - lastSeekSentAt in 0L until settleMs

        /**
         * How long the silence for an episode of [seconds] is: a minute or a tenth more, whichever is longer, so a length
         * that was a little wrong (a feed's, or an MP3 header's) still ends after the episode does.
         */
        internal fun silenceFor(seconds: Double): Double =
            minOf(MAX_SILENCE, seconds.coerceAtLeast(1.0) + maxOf(60.0, seconds * 0.1))

        /** Whether a silence of [holds] seconds is too short for an episode now at [at]. */
        internal fun needsLonger(holds: Double, at: Double): Boolean = holds < MAX_SILENCE && at > holds - COVER_MARGIN

        /**
         * Whether Light's player at [shown] when it should be at [expected] was moved by a hand on the lock screen. Not
         * when it's only held at the end of a silence (length [end]) the episode has run past.
         */
        internal fun isJump(shown: Double, expected: Double, end: Double): Boolean =
            abs(shown - expected) > JUMP_SECONDS && !(end > 0 && shown >= end - 1.0 && expected >= end - 1.0)

        /**
         * How Light's player at [shown] stands when it should be at [expected] (the place CompactCast last put it or
         * took from it, and on from there as it plays): moved by the listener, or not, or not known yet. [end]: the
         * silence's length. [answered]: it has been seen where the last seek or command left it. [lastSeekSentAt],
         * [lastCommandAt]: when those were sent (0: never); [now].
         *
         * - Near where it should be: steady, and that seek or command has been answered.
         * - Somewhere else while the answer to a seek or command of CompactCast's own is still due
         *   ([SEEK_SETTLE_MS]): not known. It may be showing where it was before, and that must not be read as the
         *   listener's hand. Nothing moves it or the place kept for it meanwhile, so a skip pressed in that time is
         *   still there, at the same distance, when the answer is due: then it's the listener's, and counts.
         * - Somewhere else by more than a few seconds, otherwise: moved by the listener ([isJump]).
         */
        internal fun stand(
            shown: Double,
            expected: Double,
            end: Double,
            answered: Boolean,
            lastSeekSentAt: Long,
            lastCommandAt: Long,
            now: Long,
        ): Stand = when {
            abs(shown - expected) <= CLOSE -> Stand.Steady
            !answered && (shouldIgnoreJumpCheck(lastSeekSentAt, now) || shouldIgnoreJumpCheck(lastCommandAt, now)) -> Stand.Unsure
            isJump(shown, expected, end) -> Stand.Moved
            else -> Stand.Steady
        }

        /**
         * What a sync does with Light's player, showing [shown], when the engine is at [at]. [force]: the engine was
         * just moved (a seek, a cut), or plays or pauses; otherwise it's the look every few seconds for drift.
         * [passing]: the engine was moved to follow Light's player (the listener's own skip being passed on).
         * [stand]: how Light's player stood against the place kept for it.
         *
         * - Passing a skip on: Light's player is there already, and nothing is sent. Only if the engine landed
         *   somewhere else (past a cut, or short of the end) is it put there too.
         * - Moved, or not known: the every-few-seconds sync leaves it alone, and the place kept for it. Putting it
         *   back where the engine is undid the skip.
         * - The engine just moved: Light's player goes there, and if the listener had moved it a moment before, as
         *   far on from there as that.
         * - Steady: put where the engine is if they're more than a moment apart (speed, Smart Speed, a stream that
         *   stalled).
         */
        internal fun move(force: Boolean, passing: Boolean, stand: Stand, shown: Double, at: Double): Move = when {
            passing -> if (abs(shown - at) > CLOSE) Move.Seek else Move.None
            force -> if (stand == Stand.Moved) Move.Carry else Move.Seek
            stand != Stand.Steady -> Move.Leave
            abs(shown - at) > CLOSE -> Move.Seek
            else -> Move.None
        }

        /**
         * What the end of a load does about playing. [want]: the engine plays. [agreed]: Light's player was to be
         * playing, as CompactCast last told it or took from it. [wanted]: whether it is to be playing now, by its own
         * word (which stays as it was while it only buffers a new silence: a load doesn't change it).
         *
         * - Still as agreed: nobody else touched it, and it's told to do as the engine does (as every load did).
         * - Changed, to what the engine does anyway: nothing to do.
         * - Changed, away from what the engine does: the listener's pause or play (or a call's), passed on.
         */
        internal fun afterLoad(want: Boolean, agreed: Boolean, wanted: Boolean): AfterLoad = when {
            wanted == agreed -> if (want) AfterLoad.Play else AfterLoad.Pause
            wanted == want -> AfterLoad.Leave
            wanted -> AfterLoad.PassPlay
            else -> AfterLoad.PassPause
        }

        /**
         * What Light's player's own state means for the engine. [want]: the engine plays. [playing], [state], [failed]:
         * Light's player. [sinceCommandMs]: since CompactCast last asked it something; [sinceChangeMs]: since its state
         * last changed.
         */
        internal fun follow(
            want: Boolean,
            playing: Boolean,
            state: LightPlaybackState,
            failed: Boolean,
            loading: Boolean,
            hasItem: Boolean,
            sinceCommandMs: Long,
            sinceChangeMs: Long,
        ): Follow = when {
            // A load ends by putting Light's player where the engine is (a command of its own), and by passing on a
            // pause or play of the listener's that came meanwhile ([afterLoad]).
            loading -> Follow.None
            !hasItem -> if (playing) Follow.Quiet else Follow.None
            want == playing -> Follow.None
            // The silence ran out before the episode: it's made longer, never read as a pause.
            state == LightPlaybackState.Ended -> if (want) Follow.Extend else Follow.None
            // CompactCast's own play or pause may not have come back yet.
            sinceCommandMs in 0L until PLAY_SETTLE_MS -> Follow.Wait
            playing -> Follow.Play
            // Light's player broke (its silence couldn't be read): that's not the listener's pause.
            state == LightPlaybackState.Idle && failed -> Follow.None
            state == LightPlaybackState.Buffering -> Follow.Wait
            sinceChangeMs < PAUSE_DEBOUNCE_MS -> Follow.Wait
            // Paused or stopped from the lock screen or a headset, a call, or Play refused because of one.
            else -> Follow.Pause
        }
    }
}
