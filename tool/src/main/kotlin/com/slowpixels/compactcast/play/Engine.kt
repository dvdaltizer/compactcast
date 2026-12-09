@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.slowpixels.compactcast.play

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import com.slowpixels.compactcast.feeds.Net
import com.slowpixels.compactcast.model.Profanity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * CompactCast's own player for the Light Phone. Light's kit has a player of its own, but it can't shorten silences, boost
 * voices or seek exactly in the MP3s whose header is wrong (shows that stitch sponsor reads in: the Kompakt's 1.0.53
 * bug), and cuts and swear words would drift on exactly those. So the sound is made here, from Media3's own parts, which
 * Light allows, and Android's AudioTrack, which needs no Context:
 *
 * the file or stream → Media3's extractor (downloaded MP3s seek through an index of their own frames, as the Kompakt's
 * player does) → Android's decoder → cuts (the stretch is never decoded: playback jumps from a cut's first sample to the
 * end of it) → Smart Speed (pauses longer than a moment are shortened) → Clean listening's mutes (silence sample by
 * sample, with the Kompakt's short fades) → the sleep timer's fade → Voice Boost (the Kompakt's own compressor) → the
 * speaker, at the chosen speed (Android's own time-stretch keeps voices at their pitch).
 *
 * Everything is decided by the time in the recording, so cuts and mutes land on the right sample whatever the speed.
 * Light's own player plays silence beside this one ([Holder]) for the lock screen, audio focus and the foreground
 * service. Commands come from the main thread; the sound is made on a thread of its own; [Events] come back on the main
 * thread.
 */
class Engine(private val events: Events) {
    /** Told on the main thread. */
    interface Events {
        fun playingChanged(playing: Boolean)
        fun ended()
        fun failed(e: Throwable)
        /** Playback reached [cutId]'s start and jumped from [from] to [to] seconds. */
        fun skipped(cutId: String, from: Double, to: Double)
        fun durationKnown(seconds: Double)
        /** Playback paused itself at the stop point ([stopAt]). */
        fun stoppedAt(seconds: Double)
        /** A swear word went quiet as it played (for the tally in Settings › About). */
        fun wordMuted()
    }

    /** A stretch playback jumps over when it reaches [start]. */
    data class Cut(val id: String, val start: Double, val end: Double)

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()

    // What the main thread asks for (under [lock]).
    private var wantSource: String? = null
    private var sourceSerial = 0
    private var wantPlay = false
    private var seekTo: Double? = null
    private var quit = false
    /**
     * Bumped by every load and seek. News from the sound's thread about a jump or the end is only told if nothing has
     * moved playback since: a cut it jumped a moment before a seek would otherwise be counted (and shown) twice.
     */
    private var moves = 0

    @Volatile var speed = 1f
    @Volatile var smartSpeed = false
    @Volatile var boost = false
    /** The sleep timer's fade, 0..1, multiplied into everything. */
    @Volatile var gain = 1f
    /** Cuts, sorted, joined where they touch or overlap. Set by the player hub; read on the sound's thread. */
    @Volatile var cuts: List<Cut> = emptyList()
    @Volatile var mutes: List<Profanity.MuteWindow> = emptyList()
    /**
     * Where playback pauses by itself (Stop after this chapter), or null. Set under [lock]: when the sound's thread
     * reaches the point it clears that point only, never one set a moment before (a jump of yours moves it on to the
     * end of the chapter you landed in, and clearing that one left the timer shown as on with nothing to stop it).
     */
    var stopAt: Double?
        get() = stopPoint
        set(value) { synchronized(lock) { stopPoint = value } }
    @Volatile private var stopPoint: Double? = null

    /** What's heard now, in seconds of the recording. */
    @Volatile private var heard = 0.0
    @Volatile var durationSeconds = 0.0
        private set
    @Volatile var source: String? = null
        private set
    /** Play was asked for and hasn't been taken back (by a pause, the end, or a failure). */
    @Volatile var playWhenReady = false
        private set
    /** Sound is being made: asked to play and not at the end. */
    val isPlaying get() = playWhenReady
    @Volatile var ended = false
        private set
    @Volatile var failed = false
        private set
    /** Whether playback was active when the last failure happened, so a fallback to the downloaded copy keeps playing. */
    @Volatile var failedWhilePlaying = false
        private set

    private val thread = Thread(::run, "CompactCast sound").apply { isDaemon = true; priority = Thread.MAX_PRIORITY - 1 }
    init { thread.start() }

    // region Commands (main thread)

    /** Loads [path] (a file's path or a web address), at [start] seconds, paused unless [play]. */
    fun load(path: String, start: Double, play: Boolean) {
        synchronized(lock) {
            wantSource = path
            sourceSerial++
            moves++
            seekTo = start.coerceAtLeast(0.0)
            wantPlay = play
            heard = start.coerceAtLeast(0.0)
            lock.notifyAll()
        }
        source = path
        durationSeconds = 0.0
        ended = false
        failed = false
        failedWhilePlaying = false
        setPlaying(play)
    }

    /** Takes the same audio from [path] at the same moment (the download in, taking over from the stream). */
    fun switchTo(path: String, play: Boolean = playWhenReady) = load(path, position(), play)

    fun unload() {
        synchronized(lock) { wantSource = null; sourceSerial++; moves++; wantPlay = false; seekTo = null; lock.notifyAll() }
        source = null
        heard = 0.0
        durationSeconds = 0.0
        ended = false
        failedWhilePlaying = false
        setPlaying(false)
    }

    fun play() {
        val src = source ?: return
        // After a failure (no signal, a dead link) Play opens it again where it was.
        if (failed) return load(src, heard, true)
        synchronized(lock) {
            // Played to the end: Play starts it over, and the place shown starts over with it.
            if (ended) { seekTo = 0.0; ended = false; heard = 0.0 }
            failed = false
            failedWhilePlaying = false
            wantPlay = true
            lock.notifyAll()
        }
        setPlaying(true)
    }

    fun pause() {
        synchronized(lock) { wantPlay = false; lock.notifyAll() }
        setPlaying(false)
    }

    fun seek(seconds: Double) {
        val t = seconds.coerceAtLeast(0.0)
        synchronized(lock) {
            seekTo = t
            moves++
            ended = false
            heard = t
            lock.notifyAll()
        }
    }

    /** Where playback is, in seconds of the recording: what's coming out of the speaker now. */
    fun position(): Double = heard

    fun release() {
        synchronized(lock) { quit = true; lock.notifyAll() }
    }

    private fun setPlaying(on: Boolean) {
        if (playWhenReady == on) return
        playWhenReady = on
        events.playingChanged(on)
    }

    /**
     * Whether the source the sound's thread opened as [serial] is still the one wanted. News is checked by this, not by
     * the file's path: the same path loaded again (Play after a failure, the download taking over) is a new load, and
     * the old one's news isn't about it.
     */
    private fun isCurrent(serial: Int) = synchronized(lock) { sourceSerial == serial }

    // endregion

    // region The sound's thread

    private class Opened(
        val serial: Int, val path: String, val extractor: MediaExtractorCompat, val codec: MediaCodec, val format: MediaFormat,
        /** What the stream's connection, or the file, has said since it was last opened ([StreamWatch]). */
        val watch: StreamWatch,
        /** How long the recording says it is, in seconds; 0 when it doesn't say. */
        val duration: Double,
    )

    private var opened: Opened? = null
    /** The last source tried, opened or not: one that couldn't be opened isn't tried again until it's asked for again. */
    private var tried = -1
    /** The track is playing (only touched on the sound's thread). */
    private var trackRunning = false
    private var track: AudioTrack? = null
    private var rate = 44_100
    private var channels = 2
    /** Frames written to [track] since it was last flushed, and the playback head at that flush. */
    private var written = 0L
    private var headBase = 0L
    /** True right after [AudioTrack.flush] until the playback head cleanly advances inside the newly written frames. */
    private var headResetPending = false
    /** The most frames [track] can hold: no more than this can be written and still unplayed. */
    private var capacity = 0L
    /**
     * The end of the recording is written and the track was told to stop, so it plays out what's left. From then on
     * an AudioTrack reads its head as 0, so what has played is timed by the clock from [endFrom] frames at [endAtNs].
     */
    private var endStopped = false
    private var endFrom = 0L
    private var endAtNs = 0L
    /** What's in the track's buffer: where each stretch of written frames came from in the recording. */
    private val spans = ArrayDeque<Span>()
    private class Span(val outStart: Long, val outEnd: Long, val from: Double, val to: Double)

    /** Decoding has reached the end of the recording; once the track has played it out, it's the end. */
    private var inputDone = false
    private var outputDone = false
    /** Draining the track's buffer up to a "Stop after this chapter" point, then pausing cleanly at it. */
    private var drainingStopAt: Double? = null
    private var drainLastPlayed = -1L
    private var drainLastMove = 0L
    /** After a seek: decoded sound before this time is thrown away (frames before it were only for the decoder). */
    private var dropBefore = -1.0
    private var boostCurve: BoostCurve? = null
    /** Smart Speed: how long the sound has been quiet, in frames. */
    private var quietRun = 0L
    private var lastWordMuted = -1.0
    /** How far into the recording reading has got: the last sample handed to the decoder, or where the last jump went. */
    private var fedTo = 0.0
    /** The stream or file that last stopped short of its length without a word of trouble, and where ([dropped]). */
    private var shortEnd: Pair<String, Double>? = null

    private fun run() {
        try {
            loop()
        } catch (t: Throwable) {
            android.util.Log.e("CompactCast", "The sound's thread stopped", t)
            post { failed = true; failedWhilePlaying = playWhenReady; setPlaying(false); events.failed(t) }
        } finally {
            close()
        }
    }

    private fun loop() {
        while (true) {
            val serial: Int
            val path: String?
            val play: Boolean
            val seek: Double?
            synchronized(lock) {
                while (!quit && !hasWork()) lock.wait(250)
                if (quit) return
                serial = sourceSerial
                path = wantSource
                play = wantPlay
                seek = seekTo
                seekTo = null
            }
            // Another episode (or none).
            val freshlyOpened = tried != serial
            if (freshlyOpened) {
                close()
                tried = serial
                if (path == null) continue
                try {
                    open(serial, path)
                } catch (e: Exception) {
                    android.util.Log.w("CompactCast", "Couldn't open $path", e)
                    synchronized(lock) { if (sourceSerial == serial) wantPlay = false }
                    post { if (isCurrent(serial)) { failed = true; failedWhilePlaying = playWhenReady; setPlaying(false); events.failed(e) } }
                    continue
                }
                if (synchronized(lock) { sourceSerial != serial }) continue
            }
            if (opened == null) continue
            // On a fresh open at 0:00, skip the redundant seekTo(0) — on HTTP streams that avoids an extra roundtrip/range reopen.
            if (seek != null && (!freshlyOpened || seek > 0.01)) {
                jump(seek, flushTrack = true)
            } else if (freshlyOpened) {
                dropBefore = -1.0
            }
            val t = track
            if (!play) {
                if (t != null && trackRunning) { t.pause(); trackRunning = false }
                drainLastMove = 0L
                updateHeard()
                continue
            }
            val drainStop = drainingStopAt
            if (drainStop != null) {
                if (stopAt != drainStop) {
                    // Sleep timer was turned off or moved while draining: resume seamlessly from the boundary.
                    drainingStopAt = null
                    drainLastPlayed = -1L
                    drainLastMove = 0L
                    jump(drainStop, flushTrack = false)
                    continue
                }
                if (t != null && !trackRunning && playedFrames() < written) {
                    applySpeed(t)
                    t.play()
                    trackRunning = true
                }
                updateHeard()
                val played = playedFrames()
                val now = System.nanoTime()
                if (played != drainLastPlayed || drainLastMove == 0L) {
                    drainLastPlayed = played
                    drainLastMove = now
                }
                if (t == null || played >= written || now - drainLastMove >= DRAIN_STALL_NS) {
                    stopAtReached(drainStop)
                } else {
                    sleep(20)
                }
                continue
            }
            if (outputDone) {
                // Everything is written. stop() hands the track its end: it plays out what's left even when that's less
                // than the full buffer a track waits for before it starts (a seek into the last moment), and without
                // waiting on a head that lost count. From then on the head reads 0, so the rest is timed by the clock,
                // and when that has run out it's the end: it can't hang "playing".
                if (t == null || written <= 0L) { finish(); continue }
                if (!endStopped) {
                    // Started first: a track stopped while paused throws away what it holds.
                    if (!trackRunning) {
                        applySpeed(t)
                        t.play()
                        trackRunning = true
                    }
                    updateHeard()
                    endFrom = playedFrames()
                    endAtNs = System.nanoTime()
                    runCatching { t.stop() }
                    trackRunning = false
                    endStopped = true
                }
                updateHeard()
                val left = drainNanos(endFrom, written, rate, trackSpeed) + END_TAIL_NS
                if (System.nanoTime() - endAtNs >= left) finish() else sleep(20)
                continue
            }
            try {
                pump()
            } catch (e: Exception) {
                // The stream dropped, or the file went: say so, and Play tries again from here.
                android.util.Log.w("CompactCast", "Playing stopped", e)
                val at = heard
                close()
                synchronized(lock) { if (sourceSerial == serial) wantPlay = false }
                post { if (isCurrent(serial)) { heard = at; failed = true; failedWhilePlaying = playWhenReady; setPlaying(false); events.failed(e) } }
                continue
            }
            updateHeard()
        }
    }

    private fun hasWork(): Boolean {
        if (sourceSerial != tried) return true
        if (opened == null) return false
        if (seekTo != null) return true
        if (!wantPlay && trackRunning) return true
        return wantPlay && !ended
    }

    private fun open(serial: Int, path: String) {
        val remote = isRemote(path)
        // Downloaded MP3s: the extractor's index of their own frames, not the bitrate their header implies (Kompakt 1.0.53).
        // Streams keep the usual seeking: indexing one would mean downloading it up to each seek.
        val extractors = DefaultExtractorsFactory().apply { if (!remote) setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING) }
        // What's read is watched, a stream's connection and a file alike: Media3's reader takes a dropped connection,
        // and a file it can't open again, for the end of the recording ([StreamWatch]). A file is opened again by its
        // path at every seek and cut jump, so one deleted while it played (inside Undo's few seconds) "ended" at the
        // next jump: it was marked played and the next episode began (David, Dec 8, third pass).
        val watch = StreamWatch()
        val source: DataSource.Factory = if (remote) {
            DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setUserAgent(Net.USER_AGENT)
                .setConnectTimeoutMs(15_000).setReadTimeoutMs(20_000)
        } else FileDataSource.Factory()
        val data = DataSource.Factory { Watched(source.createDataSource(), watch) }
        val x = MediaExtractorCompat(extractors, data)
        var codec: MediaCodec? = null
        try {
            x.setDataSource(if (remote) Uri.parse(path) else Uri.fromFile(java.io.File(path)), 0)
            val index = (0 until x.trackCount).firstOrNull { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw java.io.IOException("No sound in this file")
            x.selectTrack(index)
            val format = x.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()
            val d = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1e6 else 0.0
            opened = Opened(serial, path, x, dec, format, watch, d.coerceAtLeast(0.0))
            if (d > 0) post { if (isCurrent(serial)) { durationSeconds = d; events.durationKnown(d) } }
            rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            inputDone = false
            outputDone = false
            dropBefore = -1.0
            fedTo = 0.0
            quietRun = 0
            drainingStopAt = null
            drainLastPlayed = -1L
            drainLastMove = 0L
            boostCurve = BoostCurve(rate)
        } catch (e: Exception) {
            runCatching { codec?.release() }
            runCatching { x.release() }
            throw e
        }
    }

    /**
     * Moves to [seconds]. A seek you asked for empties the track's buffer, so it's heard at once; a cut's jump leaves the
     * buffer to play out, so the sound before the cut runs straight on into the sound after it.
     */
    private fun jump(seconds: Double, flushTrack: Boolean) {
        val o = opened ?: return
        val us = (seconds * 1e6).toLong()
        o.extractor.seekTo(us, MediaExtractorCompat.SEEK_TO_CLOSEST_SYNC)
        // An index still being built may land before the time asked for: what comes before it is read and dropped.
        o.codec.flush()
        dropBefore = seconds
        fedTo = seconds
        inputDone = false
        outputDone = false
        quietRun = 0
        if (flushTrack) {
            drainingStopAt = null
            drainLastPlayed = -1L
            drainLastMove = 0L
            track?.let { t ->
                t.pause()
                trackRunning = false
                t.flush()
                headBase = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                headResetPending = true
                written = 0
                spans.clear()
            }
            endStopped = false
            synchronized(lock) { if (seekTo == null && sourceSerial == tried) heard = seconds }
            boostCurve?.reset()
        }
    }

    private val info = MediaCodec.BufferInfo()

    /** One step: feeds the decoder what it will take, and writes what it gives out. */
    private fun pump() {
        val o = opened ?: return
        val codec = o.codec
        if (!inputDone) {
            val i = codec.dequeueInputBuffer(5_000)
            if (i >= 0) {
                val buf = codec.getInputBuffer(i)!!
                var size = o.extractor.readSampleData(buf, 0)
                val time = o.extractor.sampleTime
                if (size < 0) {
                    // "No more" from a stream that dropped, or a file that can't be read any more, isn't the end of
                    // the episode: it's a failure, told like any other (the loop's catch), with the place as far as
                    // it was heard, so Play carries on from there.
                    dropped(o)?.let { updateHeard(); throw it }
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    fedTo = time / 1e6
                    // Long before the time a seek asked for: not even decoded (the frame just before is, for the decoder).
                    if (dropBefore >= 0 && time / 1e6 < dropBefore - 0.2) size = 0
                    codec.queueInputBuffer(i, 0, size, time, 0)
                    o.extractor.advance()
                }
            }
        }
        val j = codec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 2_000)
        when {
            j == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val f = codec.outputFormat
                rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                makeTrack()
            }
            j >= 0 -> {
                val out = codec.getOutputBuffer(j)
                if (out != null && info.size > 0) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    val pcm = ShortArray(info.size / 2)
                    out.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm)
                    codec.releaseOutputBuffer(j, false)
                    take(pcm, info.presentationTimeUs / 1e6)
                } else codec.releaseOutputBuffer(j, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
    }

    /**
     * What went wrong when the reader says "no more samples" and it isn't the end of the episode; null when it is the
     * end. A stream and a file are judged the same way ([droppedStream]): a file that's gone, or can't be read, is no
     * more the end of its episode than a dropped connection is (David, Dec 8, third pass).
     */
    private fun dropped(o: Opened): java.io.IOException? {
        val w = o.watch
        val before = shortEnd?.let { it.first == o.path && abs(it.second - fedTo) <= SAME_SPOT } == true
        if (!droppedStream(w.error != null, w.gaveAll, fedTo, o.duration, before)) return null
        val trouble = w.error
        if (trouble == null) shortEnd = o.path to fedTo
        return java.io.IOException(stoppedMessage(isRemote(o.path), trouble != null, fedTo, o.duration), trouble)
    }

    /** Decoded sound starting at [start] seconds: cuts, Smart Speed, mutes, the fade and the boost, then out. */
    private fun take(pcm: ShortArray, start: Double) {
        if (track == null) makeTrack()
        val ch = channels
        val frames = pcm.size / ch
        if (frames == 0) return
        var from = 0
        // After a seek: the frames before the time asked for go.
        if (dropBefore >= 0) {
            val skip = ((dropBefore - start) * rate).toLong()
            if (skip >= frames) return
            if (skip > 0) from = skip.toInt()
            dropBefore = -1.0
        }
        val d = decideWindow(start, from, frames, rate, cuts, stopAt)
        if (d.untilFrame > from) emit(pcm, from, d.untilFrame, start)
        if (asked() == ABORT) return
        if (d.stopAt != null) {
            // Stop after this chapter: let the written frames up to the stop point play out before pausing.
            if (stopAt == d.stopAt) {
                drainingStopAt = d.stopAt
                drainLastPlayed = -1L
                drainLastMove = 0L
            } else {
                jump(d.stopAt, flushTrack = false)
            }
            return
        }
        val cut = d.cut
        if (cut != null) {
            // From the cut's start, or from here when playback was already inside it (it came in while playing).
            val at = max(cut.start, start + from.toDouble() / rate)
            // Not if a seek or another episode came in meanwhile: that wins, and this jump isn't news.
            val m = synchronized(lock) { if (seekTo != null || sourceSerial != tried) null else moves } ?: return
            val serial = tried
            jump(cut.end, flushTrack = false)
            post { if (synchronized(lock) { sourceSerial == serial && moves == m }) events.skipped(cut.id, at, cut.end) }
        }
    }

    /** Frames [from] until [until] of [pcm] (which starts at [start] seconds), through the steps and out. */
    private fun emit(pcm: ShortArray, from: Int, until: Int, start: Double) {
        val ch = channels
        var runFrom = from
        var i = from
        val keep = (SMART_KEEP * rate).toLong()
        val smart = smartSpeed
        while (i < until) {
            if (smart) {
                var peak = 0
                for (k in 0 until ch) peak = max(peak, abs(pcm[i * ch + k].toInt()))
                if (peak < QUIET) quietRun++ else quietRun = 0
                if (quietRun > keep) {
                    // A pause longer than a moment: the rest of it isn't played. What came before goes out as it was.
                    if (i > runFrom) write(pcm, runFrom, i, start)
                    var k = i
                    while (k < until) {
                        var p = 0
                        for (c in 0 until ch) p = max(p, abs(pcm[k * ch + c].toInt()))
                        if (p >= QUIET) break
                        k++
                    }
                    i = k
                    runFrom = k
                    if (k < until) quietRun = 0
                    continue
                }
            } else quietRun = 0
            i++
        }
        if (until > runFrom) write(pcm, runFrom, until, start)
    }

    /** A stretch of frames with nothing left out, through mutes, fade and boost, into the track. */
    private fun write(pcm: ShortArray, from: Int, until: Int, start: Double) {
        val ch = channels
        val n = until - from
        val buf = ShortArray(n * ch)
        System.arraycopy(pcm, from * ch, buf, 0, n * ch)
        val t0 = start + from.toDouble() / rate
        val t1 = start + until.toDouble() / rate
        // Clean listening: silence inside a swear word, with the Kompakt's fades either side.
        val near = mutes.filter { it.fadeStart < t1 && it.fadeEnd > t0 }
        val fade = gain
        if (near.isNotEmpty() || fade < 0.999f) {
            var f = 0
            while (f < n) {
                val t = t0 + f.toDouble() / rate
                var g = fade
                for (w in near) g = min(g, fade * w.gain(t))
                if (g == 0f && near.any { it.gain(t) == 0f } && abs(t - lastWordMuted) > 0.5) {
                    lastWordMuted = t
                    post { events.wordMuted() }
                }
                val block = min(BLOCK, n - f)
                if (g < 0.999f) for (k in f * ch until (f + block) * ch) buf[k] = (buf[k] * g).toInt().toShort()
                f += block
            }
        }
        if (boost) {
            val c = boostCurve ?: BoostCurve(rate).also { boostCurve = it }
            for (f in 0 until n) {
                var peak = 0f
                for (k in 0 until ch) peak = max(peak, abs(buf[f * ch + k] / 32768f))
                val g = c.gain(peak)
                for (k in 0 until ch) buf[f * ch + k] = (BoostCurve.limit(buf[f * ch + k] / 32768f * g) * 32767f).toInt().toShort()
            }
        }
        val t = track ?: return
        spans.addLast(Span(written, written + n, t0, t1))
        var done = 0
        while (done < buf.size) {
            when (asked()) {
                // A seek or another episode: what's left of this stretch isn't wanted.
                ABORT -> {
                    val kept = done / ch
                    spans.removeLast()
                    if (kept > 0) spans.addLast(Span(written, written + kept, t0, t0 + kept.toDouble() / rate))
                    written += kept
                    return
                }
                // Paused: the track stops where it is, and the rest of this stretch waits for Play.
                PAUSED -> {
                    if (trackRunning) { t.pause(); trackRunning = false }
                    updateHeard()
                    synchronized(lock) { if (asked() == PAUSED) lock.wait(250) }
                    continue
                }
            }
            // The track's speed follows the setting as the sound goes out.
            applySpeed(t)
            if (!trackRunning) {
                if (written == 0L && done == 0) {
                    headBase = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    headResetPending = true
                }
                t.play()
                trackRunning = true
            }
            val w = t.write(buf, done, buf.size - done, AudioTrack.WRITE_NON_BLOCKING)
            if (w < 0) throw java.io.IOException("AudioTrack write $w")
            done += w
            if (w == 0) { updateHeard(); sleep(8) }
        }
        written += n
    }

    /** What the main thread wants of a write in progress: go on, wait (paused), or drop the rest (a seek, another episode). */
    private fun asked(): Int = synchronized(lock) {
        when {
            quit || seekTo != null || sourceSerial != tried -> ABORT
            !wantPlay -> PAUSED
            else -> GO
        }
    }

    private var appliedSpeed = 0f
    /** The speed the track really plays at (a refused one leaves the last). */
    private var trackSpeed = 1f

    private fun applySpeed(t: AudioTrack) {
        val s = speed
        if (s == appliedSpeed) return
        runCatching { t.playbackParams = PlaybackParams().setSpeed(s).setPitch(1f) }
            .onSuccess { appliedSpeed = s; trackSpeed = s }
            .onFailure { android.util.Log.w("CompactCast", "Speed $s refused", it); appliedSpeed = s }
    }

    private fun makeTrack() {
        track?.let { runCatching { it.stop() }; it.release() }
        trackRunning = false
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(max(min * 3, rate * channels * 2 / 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        appliedSpeed = 0f
        trackSpeed = 1f
        applySpeed(t)
        written = 0
        headBase = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        headResetPending = true
        capacity = t.bufferCapacityInFrames.toLong()
        endStopped = false
        spans.clear()
    }

    private fun playedFrames(): Long {
        val t = track ?: return 0
        if (written <= 0L) return 0
        if (endStopped) return drainedFrames(endFrom, System.nanoTime() - endAtNs, rate, trackSpeed, written)
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val r = computePlayedFrames(head, headBase, written, headResetPending)
        headBase = r.headBase
        headResetPending = r.resetPending
        return boundedPlayed(r.played, written, capacity)
    }

    /** Works out what's coming out of the speaker now from the track's playback head and [spans]. */
    private fun updateHeard() {
        if (track == null || spans.isEmpty()) return
        val played = playedFrames()
        while (spans.size > 1 && spans.first().outEnd <= played) spans.removeFirst()
        val s = spans.first()
        val at = if (played <= s.outStart) s.from
            else if (played >= s.outEnd) s.to
            else s.from + (played - s.outStart).toDouble() / (s.outEnd - s.outStart) * (s.to - s.from)
        // Never overwrite a newer seek requested from the UI before the audio thread flushes and jumps.
        synchronized(lock) {
            if (seekTo != null || sourceSerial != tried) return
            heard = at
        }
    }

    private fun stopAtReached(stop: Double) {
        val o = opened ?: return
        drainingStopAt = null
        drainLastPlayed = -1L
        drainLastMove = 0L
        val stillCurrent = synchronized(lock) {
            // A seek or another episode came in at the last moment: that comes first, and the stop point is left to
            // whoever set it (cleared here, a point just moved on by that very jump was lost: it played on all night).
            if (sourceSerial != o.serial || seekTo != null) return@synchronized false
            if (stopPoint == stop) stopPoint = null
            wantPlay = false
            true
        }
        if (!stillCurrent) return
        // Everything up to [stop] has played out: flush the track and cue the decoder right at [stop]
        // so Play later starts cleanly at the next chapter with no leftover audio or replay.
        jump(stop, flushTrack = true)
        post {
            if (isCurrent(o.serial)) {
                setPlaying(false)
                events.stoppedAt(stop)
            }
        }
    }

    private fun finish() {
        val o = opened
        val m = synchronized(lock) {
            // A seek or another episode came in at the last moment: that comes first (the loop takes it next).
            if (seekTo != null || sourceSerial != tried) return
            wantPlay = false
            // Rest here until asked again: at the very end, so Play starts over.
            ended = true
            moves
        }
        track?.pause()
        trackRunning = false
        val d = heard
        post {
            if (o == null || !isCurrent(o.serial)) return@post
            when (synchronized(lock) { if (wantPlay) PLAYED_AGAIN else if (moves != m) MOVED else AT_END }) {
                // Play was pressed since: it starts over (or plays on from where it was moved to). Not the end.
                PLAYED_AGAIN -> {}
                // Moved since (a seek just as it ended): paused there, not the end.
                MOVED -> setPlaying(false)
                else -> {
                    ended = true
                    if (durationSeconds < d) durationSeconds = d
                    setPlaying(false)
                    events.ended()
                }
            }
        }
        // Nothing more to do until a seek or another episode.
        outputDone = false
        inputDone = true
        dropBefore = -1.0
    }

    private fun close() {
        opened?.let { o ->
            runCatching { o.codec.stop() }
            runCatching { o.codec.release() }
            runCatching { o.extractor.release() }
        }
        opened = null
        track?.let { runCatching { it.pause(); it.flush(); it.stop() }; it.release() }
        track = null
        trackRunning = false
        spans.clear()
        written = 0
        endStopped = false
        drainingStopAt = null
        drainLastPlayed = -1L
        drainLastMove = 0L
    }

    private fun sleep(ms: Long) = synchronized(lock) { if (!quit) lock.wait(ms) }

    private fun post(f: () -> Unit) { main.post(f) }

    // endregion

    /**
     * What a stream's connection, or a file, has said since it was last opened. Media3's reader takes any trouble
     * reading (the connection reset, a read that timed out, a reopen after a seek that failed, a file that's gone) for
     * the end of the file: it logs "Treating exception as the end of input" and says "no more samples". Played as the
     * end, that marked the episode played, started the next one, and began again at 0:00 on Play (David, Dec 8). So
     * what's read is watched from underneath ([Watched]), and [droppedStream] tells a drop from the end. Only used on
     * the sound's thread.
     */
    internal class StreamWatch {
        /** The trouble since the connection or file last gave anything, if any. */
        var error: Exception? = null
            private set
        /**
         * How many bytes there were to come when it was last opened (a server says so; a file's length on disk is
         * known; -1: not said), and how many came.
         */
        private var promised = -1L
        private var given = 0L

        /**
         * Every byte there was to come has been handed over: that is the end of the file, whatever the file's own
         * header says its length is (shows that stitch sponsor reads in get those wrong). Counted from the bytes alone
         * ([sentAll]), without waiting to be told "no more" as well: Media3's MP3 reader stops at the end of the data
         * by itself and never asks, so a healthy stream whose length was guessed too long (no Xing header and a
         * changing bitrate, or a large tag at its end) failed at its true end as "stopped" (David, Dec 8, third pass).
         */
        val gaveAll get() = error == null && sentAll(promised, given)

        fun opened(length: Long) { error = null; promised = length; given = 0 }

        /** What a read gave: that many bytes, or less than 0 for "no more". Bytes after trouble mean it got over it. */
        fun read(n: Int) {
            if (n > 0) { given += n; error = null }
        }

        fun failed(e: Exception) { error = e }

        /** Asked to open at a place past the end of the file: there is nothing there, which is its end, not trouble. */
        fun pastEnd() { error = null; promised = 0; given = 0 }
    }

    /** A stream's connection or a file, with what goes wrong on it kept in [watch] before Media3's reader swallows it. */
    private class Watched(private val upstream: DataSource, private val watch: StreamWatch) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long = try {
            upstream.open(dataSpec).also { watch.opened(it) }
        } catch (e: Exception) {
            if (e is java.io.IOException && DataSourceException.isCausedByPositionOutOfRange(e)) watch.pastEnd() else watch.failed(e)
            throw e
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
            upstream.read(buffer, offset, length).also { watch.read(it) }
        } catch (e: Exception) {
            watch.failed(e)
            throw e
        }

        override fun getUri(): Uri? = upstream.uri
        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
        override fun close() = upstream.close()
    }

    companion object {
        /** Smart Speed: a pause is played up to this long; the rest of it isn't. */
        const val SMART_KEEP = 0.28
        /** Quieter than this (about −46 dB) counts as a pause. */
        private const val QUIET = 160
        /** Mutes and the fade are worked out every this many frames (about 1.5 ms). */
        private const val BLOCK = 64
        private const val GO = 0
        private const val PAUSED = 1
        private const val ABORT = 2
        /** Safety bound so a stalled AudioTrack head can never hang chapter-end drain. */
        private const val DRAIN_STALL_NS = 500_000_000L
        /** After the last of the recording should have played: a moment more, for what's still on its way to the speaker. */
        private const val END_TAIL_NS = 150_000_000L
        /** A cut shorter than this (or one that ends before it starts) is no cut: jumping it would go nowhere, or back. */
        internal const val MIN_CUT = 0.001
        // What became of the end by the time the main thread hears of it.
        private const val PLAYED_AGAIN = 0
        private const val MOVED = 1
        private const val AT_END = 2
        /** A stream or file that stops more than this before the length it gives, without having given it all, was cut short. */
        internal const val EARLY_END = 10.0
        /** Stopping short within this of where it stopped short the last time is the same spot. */
        private const val SAME_SPOT = 5.0
        /**
         * Media3's MP3 reader stops looking for another frame once fewer than four bytes are left, so up to three at
         * the very end of a file are never asked for: a file that short of all its bytes has still given all it has.
         */
        internal const val UNREAD_TAIL = 3L

        internal fun isRemote(path: String): Boolean =
            path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true)

        /**
         * Whether [given] bytes are all of the [promised] ones (-1: how many there were was never said, so it can't
         * be known), but for the few at the very end a reader may leave ([UNREAD_TAIL]).
         */
        internal fun sentAll(promised: Long, given: Long): Boolean = promised >= 0 && given >= promised - UNREAD_TAIL

        /** What's said (and kept for a problem report) when reading stopped and it wasn't the end ([droppedStream]). */
        internal fun stoppedMessage(remote: Boolean, trouble: Boolean, at: Double, duration: Double): String = when {
            remote && trouble -> "The stream dropped at ${at.toInt()} s"
            remote -> "The stream stopped at ${at.toInt()} s of ${duration.toInt()}"
            trouble -> "The file couldn't be read at ${at.toInt()} s"
            else -> "The file stopped at ${at.toInt()} s of ${duration.toInt()}"
        }

        /**
         * Whether "no more samples" is a dropped connection, or a file that can't be read, and not the end of the
         * episode (David, Dec 8; files too from the third pass). [error]: the connection or the file threw since it
         * last gave anything (a file deleted while it played throws when a seek or a cut jump opens it again).
         * [gaveAll]: every byte there was has been handed over (the server's count, or the file's length on disk).
         * [at]: how far reading had got; [duration]: the length the file gives (0: none).
         *
         * - Trouble reading is a drop, wherever it happens.
         * - Every byte given is the end, however short of [duration]: a header can be wrong, the count of bytes isn't.
         * - Otherwise (a server that never said how much was coming, or the reader giving up by itself) it's a drop
         *   when it stops well short of [duration], more than [EARLY_END]. But not twice at the same spot
         *   ([endedHereBefore]): one that stops there again when asked again does end there, and calling that a
         *   failure every time would mean it could never be finished.
         */
        internal fun droppedStream(error: Boolean, gaveAll: Boolean, at: Double, duration: Double, endedHereBefore: Boolean): Boolean = when {
            error -> true
            gaveAll -> false
            duration > 0 && at < duration - EARLY_END -> !endedHereBefore
            else -> false
        }

        /** How long the track takes to play out what's left after [played] of [written] frames, at [speed]. */
        internal fun drainNanos(played: Long, written: Long, rate: Int, speed: Float): Long {
            val left = (written - played).coerceAtLeast(0L)
            return (left / (rate * speed.coerceAtLeast(0.1f).toDouble()) * 1e9).toLong()
        }

        /** Frames played [elapsedNs] after the track was stopped with [from] of [written] played: by the clock. */
        internal fun drainedFrames(from: Long, elapsedNs: Long, rate: Int, speed: Float, written: Long): Long {
            val more = (elapsedNs.coerceAtLeast(0L) / 1e9 * rate * speed.coerceAtLeast(0.1f)).toLong()
            return (from + more).coerceIn(0L, written)
        }

        /**
         * Frames played, never fewer than all but [capacity] of [written]: a track can't hold more than its buffer
         * unplayed, so a head that lost count (a reset it re-anchored on, a new route) can lag by a buffer at most, and
         * the end can't wait on frames that are long gone.
         */
        internal fun boundedPlayed(played: Long, written: Long, capacity: Long): Long =
            max(played, written - capacity.coerceAtLeast(0L)).coerceIn(0L, written.coerceAtLeast(0L))

        internal data class HeadProgress(val played: Long, val headBase: Long, val resetPending: Boolean)

        /**
         * Turns a raw unsigned 32-bit [AudioTrack.getPlaybackHeadPosition] reading into frames played since the last
         * flush, guarding against two Android HAL quirks right after `pause(); flush(); play()`:
         * 1. A delayed reset where `head` drops below [headBase] once `play()` runs: the count started again from 0, so
         *    what it reads now has played since (re-anchoring on the head as read lost those frames, and the end then
         *    waited for frames that never came). Only a reading too large to have started from 0 re-anchors on itself.
         * 2. A stale pre-flush head reading far past [written] right after flush (re-anchors instead of jumping forward
         *    to the end of the buffer or ending the episode early).
         */
        internal fun computePlayedFrames(
            head: Long,
            headBase: Long,
            written: Long,
            resetPending: Boolean,
        ): HeadProgress {
            if (written <= 0L) return HeadProgress(0L, headBase, resetPending)
            val uHead = head and 0xFFFFFFFFL
            val uBase = headBase and 0xFFFFFFFFL
            if (uHead < uBase) {
                val backward = uBase - uHead
                if (backward > 0x80000000L) {
                    // Genuine 32-bit unsigned wraparound (~27 hours at 44.1 kHz).
                    val wrapped = (uHead + 0x1_0000_0000L) - uBase
                    return HeadProgress(wrapped.coerceAtMost(written), uBase, false)
                }
                // HAL reset playbackHeadPosition after flush/play: counted from 0 again.
                if (uHead <= written + 1024L) return HeadProgress(uHead.coerceAtMost(written), 0L, uHead == 0L)
                return HeadProgress(0L, uHead, true)
            }
            val delta = uHead - uBase
            if (resetPending && delta > written + 1024L) {
                // Stale pre-flush head jumped past what has been written since flush.
                return HeadProgress(0L, uHead, true)
            }
            val settled = if (resetPending && delta in 1L..written) false else resetPending
            return HeadProgress(delta.coerceAtMost(written), uBase, settled)
        }

        internal data class WindowDecision(val untilFrame: Int, val cut: Cut?, val stopAt: Double?)

        /**
         * Decides how many frames of a decoded buffer (starting at [start] s, skipping up to [from]) to emit before a
         * cut or a chapter stop point. A stop point trims the buffer right at [stopAt] so nothing past it enters the
         * track; if a cut starts strictly earlier, the cut runs first.
         *
         * A cut playback is already inside (one that came in after playback passed its start: an edit finishing, a
         * chapter switched off) is jumped at once, with nothing emitted. A cut that ends no later than it starts (a
         * switched-off last chapter whose end isn't known yet) or ends where playback already is, is passed over:
         * jumping to its end would go nowhere, or back, again and again. So every jump moves playback on.
         */
        internal fun decideWindow(start: Double, from: Int, frames: Int, rate: Int, cuts: List<Cut>, stopAt: Double?): WindowDecision {
            val winStart = start + from.toDouble() / rate
            val end = start + frames.toDouble() / rate
            val cut = cuts.firstOrNull { it.end > it.start + MIN_CUT && it.end > winStart + MIN_CUT && it.start < end }
            val stop = stopAt?.takeIf { it >= winStart - 0.05 && it < end && (cut == null || it <= cut.start) }
            val limit = stop ?: cut?.start
            val until = if (limit != null) ((limit - start) * rate + 1e-6).toInt().coerceIn(from, frames) else frames
            return WindowDecision(until, if (stop != null) null else cut, stop)
        }
    }
}
