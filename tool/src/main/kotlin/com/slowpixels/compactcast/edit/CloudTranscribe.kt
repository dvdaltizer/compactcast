package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.S

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.feeds.StoppedException
import com.slowpixels.compactcast.feeds.WaitForWifi
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Span
import com.slowpixels.compactcast.model.writeWhole
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.max

/**
 * Cloud transcription with Groq's free Whisper. The phone first shrinks the
 * episode into ~15-minute pieces of 16 kHz mono AAC (Groq's free plan takes
 * files up to 25 MB), finding pauses in the same pass, then uploads them.
 */
object CloudTranscribe {
    class Chunk(val file: File, val offset: Double)
    class Prepared(val duration: Double, val chunks: List<Chunk>, val silences: List<Span>)
    /**
     * One piece's lines, and where it swears and takes God's name in vain (from the word timings, for Clean
     * listening; null when Groq gave none). Saved beside its piece of audio as it comes back ([keep]), so a later try
     * at the episode doesn't send that piece again.
     */
    @Serializable
    class Heard(val lines: List<Line>, val explicit: List<Span>?, val pauses: List<Span> = emptyList(), val vain: List<Span>? = null, val wordTimings: List<com.slowpixels.compactcast.model.TimedWord>? = null)
    /** An MP3 cut into pieces, and its length from counting frames. */
    class Sliced(val chunks: List<Chunk>, val duration: Double)

    /**
     * Pauses from when words start and end: any gap of 0.3 s or more between
     * one word and the next (or between lines, without word timings). Instant,
     * and as good as measuring the audio for placing cuts.
     */
    fun pauses(heard: List<Heard>, words: List<Span>): List<Span> {
        val spans = words.ifEmpty { heard.flatMap { h -> h.lines.map { Span(it.start, it.end) } } }.sortedBy { it.start }
        val out = mutableListOf<Span>()
        for (k in 1 until spans.size) {
            val gap = spans[k].start - spans[k - 1].end
            if (gap >= 0.3) out += Span(spans[k - 1].end, spans[k].start)
        }
        return out
    }

    private const val RATE = 16_000
    /** About ten minutes per request: a long piece can take Groq longer than its front door waits (error 524). */
    private const val CHUNK_SECONDS = 10 * 60

    // region Preparing the audio

    /**
     * MP3s are cut at frame boundaries into pieces of about ten minutes:
     * instant, nothing decoded or re-encoded, and each piece's start time
     * comes from counting frames, so it's exact. Null when the file isn't an
     * MP3 this can read (then [prepare] re-encodes it).
     */
    fun sliceMp3(file: File, outDir: File, seconds: Double = CHUNK_SECONDS.toDouble(), prefix: String = "piece-", fresh: Boolean = true): Sliced? {
        // Mapped rather than read in, so even a very long episode doesn't need its size in memory.
        val bytes = runCatching {
            java.io.RandomAccessFile(file, "r").use { it.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, it.length()) }
        }.getOrNull() ?: return null
        val frames = mp3Frames(bytes)
        if (frames.size < 100) return null
        if (fresh) outDir.deleteRecursively()
        outDir.mkdirs()
        val chunks = mutableListOf<Chunk>()
        var start = frames[0].offset
        var startTime = 0.0
        var time = 0.0
        var end = start
        fun close() {
            if (end <= start) return
            val f = File(outDir, "$prefix${chunks.size}.mp3")
            val part = bytes.duplicate().apply { position(start); limit(end) }
            java.io.FileOutputStream(f).channel.use { ch -> while (part.hasRemaining()) ch.write(part) }
            chunks += Chunk(f, startTime)
        }
        for (fr in frames) {
            if (fr.offset + fr.length - start > 20_000_000 || time - startTime >= seconds) {
                close()
                start = fr.offset
                startTime = time
            }
            end = fr.offset + fr.length
            time += fr.seconds
        }
        close()
        return Sliced(chunks, time)
    }

    /** Cuts an MP3 piece in two halves (with their times in the episode), for a piece Groq keeps timing out on. Null when it isn't an MP3 or is already short. */
    private fun halve(chunk: Chunk): List<Chunk>? {
        if (chunk.file.extension != "mp3") return null
        val bytes = runCatching {
            java.io.RandomAccessFile(chunk.file, "r").use { it.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, it.length()) }
        }.getOrNull() ?: return null
        val length = mp3Frames(bytes).sumOf { it.seconds }
        if (length < 120) return null
        val halves = sliceMp3(chunk.file, chunk.file.parentFile ?: return null, length / 2 + 1, "${chunk.file.nameWithoutExtension}-", fresh = false)
            ?.chunks?.takeIf { it.size > 1 } ?: return null
        return halves.map { Chunk(it.file, chunk.offset + it.offset) }
    }

    private class Frame(val offset: Int, val length: Int, val seconds: Double)

    /** MPEG audio Layer III frames after any ID3v2 tag. The Xing/Info frame at the start holds no audio, so it counts no time. */
    private fun mp3Frames(b: ByteBuffer): List<Frame> {
        val size = b.limit()
        fun u(i: Int) = b.get(i).toInt() and 0xFF
        var i = 0
        // Every ID3v2 tag at the start, not just the first: ad-inserted episodes can carry two (review 6.5).
        while (i + 10 <= size && u(i) == 0x49 && u(i + 1) == 0x44 && u(i + 2) == 0x33) {
            val tag = (u(i + 6) shl 21) or (u(i + 7) shl 14) or (u(i + 8) shl 7) or u(i + 9)
            i += 10 + tag + if (u(i + 5) and 0x10 != 0) 10 else 0
        }
        val br1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        val br2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        val rates = arrayOf(intArrayOf(44100, 48000, 32000), intArrayOf(22050, 24000, 16000), intArrayOf(11025, 12000, 8000))
        val out = ArrayList<Frame>(size / 400)
        var misses = 0
        // Stopped well before the end (too much that isn't audio, or a frame running past the end): the frames found
        // would make a short episode, so none are returned and the caller decodes it instead (review 6.5).
        var early = false
        while (i + 4 <= size) {
            val b1 = u(i + 1); val b2 = u(i + 2)
            val version = (b1 shr 3) and 3
            val layer = (b1 shr 1) and 3
            val bri = b2 shr 4; val sri = (b2 shr 2) and 3
            if (u(i) != 0xFF || b1 and 0xE0 != 0xE0 || version == 1 || layer != 1 || bri == 0 || bri == 15 || sri == 3) {
                i++
                if (++misses > 1_000_000) { early = size - i > 65_536; break }
                continue
            }
            val mpeg1 = version == 3
            val rate = rates[if (mpeg1) 0 else if (version == 2) 1 else 2][sri]
            val kbps = (if (mpeg1) br1 else br2)[bri]
            val length = (if (mpeg1) 144 else 72) * kbps * 1000 / rate + ((b2 shr 1) and 1)
            if (length <= 4 || i + length > size) { early = size - i > 65_536; break }
            var seconds = (if (mpeg1) 1152 else 576).toDouble() / rate
            if (out.isEmpty()) {
                val mono = (u(i + 3) shr 6) == 3
                val tag = i + 4 + if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
                if (tag + 4 <= size) {
                    val t = String(CharArray(4) { u(tag + it).toChar() })
                    if (t == "Xing" || t == "Info") seconds = 0.0
                }
            }
            out += Frame(i, length, seconds)
            i += length
        }
        return if (early) emptyList() else out
    }

    /**
     * Decodes the episode to find its pauses (and its exact length). With
     * [encode] it also writes the AAC pieces for Groq; without (for MP3s
     * already cut by [sliceMp3]) it skips the encoding, the slow part.
     */
    fun prepare(file: File, outDir: File, isStopped: () -> Boolean, encode: Boolean = true, progress: (Double) -> Unit): Prepared {
        outDir.deleteRecursively()
        outDir.mkdirs()
        val extractor = MediaExtractor()
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: run { extractor.release(); throw IOException(Words.of(S.work_error_no_audio)) }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        decoder.configure(format, null, null, 0)
        decoder.start()

        val chunks = mutableListOf<Chunk>()
        val windows = ArrayList<Float>(if (durationUs > 0) (durationUs / 20_000).toInt() + 16 else 4096)
        var acc = 0.0
        var accN = 0
        var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floatPcm = false
        var pos = 0.0
        var prev = 0f
        var total = 0L // 16 kHz samples produced
        var writer: ChunkWriter? = null
        val pcm = ShortArray(4096)
        var pcmN = 0

        fun flushPcm() {
            if (pcmN == 0) return
            val w = writer ?: ChunkWriter(File(outDir, "chunk-${chunks.size}.m4a")).also {
                writer = it
                chunks += Chunk(it.file, (total - pcmN) / RATE.toDouble())
            }
            w.write(pcm, pcmN)
            pcmN = 0
            if (w.samples >= CHUNK_SECONDS.toLong() * RATE) {
                w.finish()
                writer = null
            }
        }

        fun push(sample: Float) {
            acc += sample * sample
            accN++
            if (accN == RATE / 50) {
                windows += (10 * log10(max(acc / accN, 1e-12))).toFloat()
                acc = 0.0
                accN = 0
            }
            total++
            if (!encode) return
            pcm[pcmN++] = (sample.coerceIn(-1f, 1f) * 32767).toInt().toShort()
            if (pcmN == pcm.size) flushPcm()
        }

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var lastProgress = 0L
        try {
            while (!outputDone) {
                if (isStopped()) throw StoppedException()
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                } else if (o >= 0) {
                    val buf = decoder.getOutputBuffer(o)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val ordered = buf.order(ByteOrder.nativeOrder())
                    val shorts = if (floatPcm) null else ordered.asShortBuffer()
                    val floats = if (floatPcm) ordered.asFloatBuffer() else null
                    val frames = (shorts?.remaining() ?: floats!!.remaining()) / channels
                    val step = srcRate.toDouble() / RATE
                    for (fIdx in 0 until frames) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            sum += if (shorts != null) shorts.get(fIdx * channels + c) / 32768f else floats!!.get(fIdx * channels + c)
                        }
                        val s = sum / channels
                        while (pos < 1.0) {
                            push(prev + (s - prev) * pos.toFloat())
                            pos += step
                        }
                        pos -= 1.0
                        prev = s
                    }
                    decoder.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (durationUs > 0 && info.presentationTimeUs - lastProgress > 3_000_000) {
                        lastProgress = info.presentationTimeUs
                        progress(minOf(1.0, info.presentationTimeUs.toDouble() / durationUs))
                    }
                }
            }
            flushPcm()
            writer?.finish()
        } finally {
            runCatching { decoder.stop() }
            decoder.release()
            extractor.release()
            writer?.release()
        }
        val db = windows.toFloatArray()
        val silences = AudioPass.silences(db, 0.0, AudioPass.threshold(db))
        val duration = if (durationUs > 0) durationUs / 1e6 else total / RATE.toDouble()
        return Prepared(duration, chunks.filter { it.file.length() > 0 }, silences)
    }

    /** Encodes 16 kHz mono PCM to an .m4a file (AAC-LC, 32 kbps: about 3.5 MB per 15 minutes). */
    private class ChunkWriter(val file: File) {
        private val encoder: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        private var started = false
        private var released = false
        var samples = 0L
            private set
        private val info = MediaCodec.BufferInfo()

        init {
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1)
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            f.setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
        }

        fun write(pcm: ShortArray, n: Int) {
            var off = 0
            while (off < n) {
                val i = encoder.dequeueInputBuffer(10_000)
                if (i < 0) { drain(false); continue }
                val buf: ByteBuffer = encoder.getInputBuffer(i)!!
                buf.clear()
                val count = minOf(n - off, buf.capacity() / 2)
                buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, off, count)
                val pts = samples * 1_000_000L / RATE
                encoder.queueInputBuffer(i, 0, count * 2, pts, 0)
                samples += count
                off += count
                drain(false)
            }
        }

        fun finish() {
            var i: Int
            do { i = encoder.dequeueInputBuffer(10_000); if (i < 0) drain(false) } while (i < 0)
            encoder.queueInputBuffer(i, 0, 0, samples * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            release()
        }

        private fun drain(untilEnd: Boolean) {
            while (true) {
                val o = encoder.dequeueOutputBuffer(info, if (untilEnd) 10_000 else 0)
                when {
                    o == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEnd) return
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        started = true
                    }
                    o >= 0 -> {
                        val out = encoder.getOutputBuffer(o)!!
                        if (info.size > 0 && started && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            muxer.writeSampleData(track, out, info)
                        }
                        encoder.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        fun release() {
            if (released) return
            released = true
            runCatching { encoder.stop() }
            encoder.release()
            runCatching { if (started) muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    // endregion

    // region Pieces kept between tries

    /**
     * What an episode's folder of pieces holds between tries (David, Dec 8). A try that failed, was put aside for
     * Groq's limit or lost Wi-Fi used to throw every piece away, heard or not, so the next one cut the episode up and
     * uploaded all of it again. Now the folder keeps this plan (which pieces, cut from which download), each piece of
     * audio until Groq has heard it, and what Groq heard in it (a ".json" beside it) from then on.
     */
    @Serializable
    data class Plan(
        /** The download the pieces were cut from: its name, its size and when it was written. Another file, other pieces. */
        val source: String,
        val bytes: Long,
        val modified: Long,
        /** The episode's length, from counting an MP3's frames or from decoding anything else. */
        val duration: Double,
        val pieces: List<Piece>,
        /** Pauses measured while re-encoding; null for an MP3, whose pauses come from its word timings. */
        val silences: List<Span>? = null,
        /** [PLAN_VERSION] when it was made: pieces cut or kept another way aren't used. */
        val version: Int = PLAN_VERSION,
    ) {
        /** Made from this very download, by this way of cutting. */
        fun fits(name: String, bytes: Long, modified: Long) =
            version == PLAN_VERSION && source == name && this.bytes == bytes && this.modified == modified
    }

    /** A piece's file in the folder, and where it starts in the episode. */
    @Serializable
    data class Piece(val name: String, val offset: Double)

    /** A [Plan] read back with what Groq has heard of it so far, by piece. */
    class Kept(val plan: Plan, val heard: Map<String, Heard>) {
        /** The pieces Groq hasn't heard yet. */
        val toUpload: List<String> get() = plan.pieces.map { it.name }.filter { it !in heard }
    }

    const val PLAN_VERSION = 1
    private const val PLAN_FILE = "plan.json"
    private const val HEARD = ".json"
    private val keptJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * The pieces of [plan] that still have to go to Groq, given the pieces already [heard] and the pieces whose
     * [audio] is still in the folder. Null when what's kept can't be used and the episode is cut up afresh: the plan
     * was made from another download, or a piece Groq hasn't heard has lost its audio.
     */
    fun toUpload(plan: Plan, name: String, bytes: Long, modified: Long, heard: Set<String>, audio: Set<String>): List<String>? {
        if (!plan.fits(name, bytes, modified) || plan.pieces.isEmpty()) return null
        val todo = plan.pieces.map { it.name }.filter { it !in heard }
        return if (todo.all { it in audio }) todo else null
    }

    /** What an earlier try at [file] left in [dir], if it can be carried on from; null to start afresh. */
    fun kept(dir: File, file: File): Kept? {
        val plan = runCatching { keptJson.decodeFromString<Plan>(File(dir, PLAN_FILE).readText()) }.getOrNull() ?: return null
        if (!plan.fits(file.name, file.length(), file.lastModified())) return null
        val heard = plan.pieces.mapNotNull { p ->
            runCatching { keptJson.decodeFromString<Heard>(File(dir, p.name + HEARD).readText()) }.getOrNull()?.let { p.name to it }
        }.toMap()
        val audio = plan.pieces.map { it.name }.filterTo(HashSet()) { File(dir, it).length() > 0 }
        toUpload(plan, file.name, file.length(), file.lastModified(), heard.keys, audio) ?: return null
        return Kept(plan, heard)
    }

    /** Writes the plan for pieces just cut from [file] into [dir]. If it can't be written, this try still goes on. */
    fun keepPlan(dir: File, file: File, chunks: List<Chunk>, duration: Double, silences: List<Span>?): Kept {
        val plan = Plan(file.name, file.length(), file.lastModified(), duration, chunks.map { Piece(it.file.name, it.offset) }, silences)
        runCatching { writeWhole(File(dir, PLAN_FILE), keptJson.encodeToString(plan)) }
        return Kept(plan, emptyMap())
    }

    /**
     * Keeps what Groq heard in a piece, whole or not at all, and only then lets go of the piece's audio: it's never
     * needed again, and an episode's pieces together are as big as the episode. Never logged: it's the transcript.
     */
    fun keep(chunk: Chunk, heard: Heard) {
        val saved = runCatching { writeWhole(File(chunk.file.path + HEARD), keptJson.encodeToString(heard)) }.getOrDefault(false)
        if (saved) chunk.file.delete()
    }

    // endregion

    // region Groq's limit

    /**
     * Groq's free allowance is used up for longer than is worth sitting out: the episode is put aside [until] then
     * and the queue goes on to the next ([onLimit]). Its message is the sentence the Kompakt has for the limit.
     */
    class Limit(val until: Long) : IOException(Words.of(S.work_groq_limit))

    /** What to do when Groq says to wait. */
    enum class OnLimit {
        /** A short wait, sat out where it is, as before. */
        WAIT,
        /** A long one (the hourly or daily allowance): the episode steps aside until then, with what's been heard kept. */
        ASIDE,
        /** Short waits that keep coming: this try ends as a failed one, to be tried again quietly. */
        FAIL,
    }

    /** The longest wait sat out in place, in seconds: about two minutes. */
    const val WAIT_HERE = 120
    /** The most one piece sits out in all, however short each wait. */
    const val WAITED_HERE = 300

    /**
     * Groq asks for [asked] seconds, and this piece has sat out [waited] already. The queue is one line, so a wait
     * here holds up every other episode (even ones that only need downloading) and keeps the phone awake: it used to
     * be up to an hour a time, thirty times over (David, Dec 8).
     */
    fun onLimit(asked: Int, waited: Int): OnLimit = when {
        asked > WAIT_HERE -> OnLimit.ASIDE
        waited + asked > WAITED_HERE -> OnLimit.FAIL
        else -> OnLimit.WAIT
    }

    /**
     * How many seconds Groq says to wait: its Retry-After header (seconds), else the "try again in 9m43.2s" of its
     * message, else the soonest of its rate-limit reset headers ("2m59.56s"). Rounded up: a moment early is one more
     * refusal. Null when it doesn't say.
     */
    fun askedWait(retryAfter: String?, message: String?, resets: List<String?> = emptyList()): Int? {
        retryAfter?.trim()?.let { it.toDoubleOrNull() ?: seconds(it) }?.takeIf { it >= 0 }?.let { return kotlin.math.ceil(it).toInt() }
        message?.let { tryAgainIn.find(it) }?.let { seconds(it.groupValues[1]) }?.let { return kotlin.math.ceil(it).toInt() }
        return resets.mapNotNull { r -> r?.let { seconds(it) } }.filter { it > 0 }.minOrNull()?.let { kotlin.math.ceil(it).toInt() }
    }

    /** A length of time as Groq writes it ("1h2m3s", "9m43.2s", "7.66s", "450ms"), in seconds; null when it isn't one. */
    internal fun seconds(text: String): Double? {
        val t = text.trim()
        if (t.isEmpty()) return null
        var total = 0.0
        var end = 0
        for (m in timePart.findAll(t)) {
            if (m.range.first != end) return null
            end = m.range.last + 1
            total += m.groupValues[1].toDouble() * when (m.groupValues[2]) { "h" -> 3600.0; "m" -> 60.0; "s" -> 1.0; else -> 0.001 }
        }
        return if (end == t.length) total else null
    }

    private val timePart = Regex("(\\d+(?:\\.\\d+)?)(ms|h|m|s)")
    private val tryAgainIn = Regex("try again in ((?:\\d+(?:\\.\\d+)?(?:ms|h|m|s))+)", RegexOption.IGNORE_CASE)
    /** Groq's headers that say when an allowance is whole again (audio seconds, then requests). */
    private val RESET_HEADERS = listOf("x-ratelimit-reset-audio-seconds", "x-ratelimit-reset-requests")

    /** Until when Groq said to stay away, and for which key (told apart by its hash; the key itself is kept nowhere). */
    @Volatile private var limited: Pair<Int, Long>? = null

    /**
     * When Groq's allowance for [key] is back, if it has said it's used up and that time hasn't come: the next episode
     * in line needn't cut itself up and upload a piece only to be told the same. Kept while the tool's process lives.
     */
    fun limitedUntil(key: String, now: Long = System.currentTimeMillis()): Long? =
        limited?.takeIf { it.first == key.hashCode() && it.second > now }?.second

    // endregion

    // region Groq

    /** Checks a Groq key against Groq's model list: nothing is sent but the key. Throws when it isn't accepted. */
    fun checkKey(key: String) {
        val c = URL("https://api.groq.com/openai/v1/models").openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 20_000
        c.setRequestProperty("Authorization", "Bearer $key")
        try {
            val code = c.responseCode
            if (code !in 200..299) {
                // Groq's own words (they never repeat the key), for when a key is refused.
                val said = runCatching { (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull().orEmpty()
                android.util.Log.w("CompactCast", "Groq answered $code: ${said.take(300)}")
                throw IOException(Words.of(S.work_groq_answered, code))
            }
            runCatching { c.inputStream?.close() }
        } finally {
            runCatching { c.errorStream?.close() }
            c.disconnect()
        }
    }

    /**
     * Uploads one piece to Groq's Whisper and returns its lines, shifted by
     * the piece's start. When the free plan's limit is hit, a short wait is sat out here ([waiting] hears how long)
     * and a long one ends with [Limit] ([onLimit]). [offWifi] says Download on Wi-Fi only is on and Wi-Fi has gone:
     * then nothing more is sent, and it ends with [WaitForWifi].
     */
    fun transcribe(key: String, chunk: Chunk, language: String?, isStopped: () -> Boolean, offWifi: () -> Boolean = { false }, waiting: (Int) -> Unit): Heard {
        var attempt = 0
        // Seconds this piece has sat out for Groq's limit so far.
        var waited = 0
        while (true) {
            if (isStopped()) throw StoppedException()
            if (offWifi()) throw WaitForWifi()
            attempt++
            val c = URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection
            val boundary = "clearcast" + System.nanoTime()
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 30_000
            c.readTimeout = 300_000
            c.setRequestProperty("Authorization", "Bearer $key")
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.setChunkedStreamingMode(64 * 1024)
            try {
                DataOutputStream(c.outputStream).use { out ->
                    fun field(name: String, value: String) {
                        out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n")
                        out.write(value.toByteArray())
                        out.writeBytes("\r\n")
                    }
                    field("model", "whisper-large-v3-turbo")
                    field("response_format", "verbose_json")
                    field("temperature", "0")
                    field("timestamp_granularities[]", "segment")
                    field("timestamp_granularities[]", "word")
                    if (language != null) field("language", language)
                    out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${chunk.file.name}\"\r\n")
                    out.writeBytes("Content-Type: ${if (chunk.file.extension == "mp3") "audio/mpeg" else "audio/mp4"}\r\n\r\n")
                    // Checked as it goes up, not once a piece (ten minutes of audio): Wi-Fi going part-way, with
                    // Download on Wi-Fi only on, sends no more of it over mobile data, and Stop doesn't wait for the
                    // rest of the piece (David, Dec 8).
                    chunk.file.inputStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (isStopped()) throw StoppedException()
                            if (offWifi()) throw WaitForWifi()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    out.writeBytes("\r\n--$boundary--\r\n")
                }
            } catch (e: IOException) {
                c.disconnect()
                if (attempt < 4) { Thread.sleep(5_000L * attempt); continue }
                throw IOException(Words.of(S.work_groq_unreachable, e.message))
            } catch (e: Exception) {
                // Stopped, or waiting for Wi-Fi: the half-sent upload is let go.
                c.disconnect()
                throw e
            }
            // Timed out twice: Groq can stall on some audio, so the piece goes up as two halves instead.
            fun inHalves(): Heard? = halve(chunk)?.let { halves ->
                val parts = halves.map { transcribe(key, it, language, isStopped, offWifi, waiting) }
                // The halves have been heard; the piece itself goes once what was heard is kept ([keep]).
                halves.forEach { it.file.delete() }
                Heard(parts.flatMap { it.lines }, if (parts.all { it.explicit != null }) parts.flatMap { it.explicit!! } else null,
                    parts.flatMap { it.pauses }, if (parts.all { it.vain != null }) parts.flatMap { it.vain!! } else null,
                    if (parts.all { it.wordTimings != null }) parts.flatMap { it.wordTimings!! } else null)
            }
            // The answer is read inside the retry too: a dropped connection or a read timeout while Groq worked failed
            // the whole episode at once, to be uploaded again from the first piece (review 6.2).
            // How long Groq says to wait is read here too, while the answer is still open.
            var retryAfter: String? = null
            var resets = emptyList<String?>()
            val (code, body) = try {
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else if (code < 400) runCatching { c.inputStream }.getOrNull() else c.errorStream
                if (code == 429) {
                    retryAfter = c.getHeaderField("retry-after")
                    resets = RESET_HEADERS.map { c.getHeaderField(it) }
                }
                code to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
            } catch (e: IOException) {
                if (attempt >= 2) inHalves()?.let { return it }
                if (attempt < 4) { Thread.sleep(5_000L * attempt); continue }
                throw IOException(Words.of(S.work_groq_unreachable, e.message))
            } finally {
                runCatching { c.errorStream?.close() }
                c.disconnect()
            }
            if (code >= 500 && attempt >= 2) inHalves()?.let { return it }
            when {
                code in 200..299 -> {
                    val root = Json.parseToJsonElement(body).jsonObject
                    val lines = root["segments"]?.jsonArray.orEmpty().mapNotNull { s ->
                        val o = s.jsonObject
                        val start = o["start"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                        val end = o["end"]?.jsonPrimitive?.doubleOrNull ?: start
                        val text = o["text"]?.jsonPrimitive?.content?.trim().orEmpty()
                        if (text.isEmpty()) null else Line(chunk.offset + start, chunk.offset + end, text)
                    }
                    val words = root["words"]?.jsonArray.orEmpty().mapNotNull { w ->
                        val o = w.jsonObject
                        val start = o["start"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                        val end = o["end"]?.jsonPrimitive?.doubleOrNull ?: start
                        Triple(o["word"]?.jsonPrimitive?.content.orEmpty(), chunk.offset + start, chunk.offset + end)
                    }
                    val raw = words.map { com.slowpixels.compactcast.model.TimedWord(it.first, it.second, it.third) }
                    // A piece with no speech at all (an outro's music) has exact timing for its nothing: it used to
                    // count as untimed, and the whole episode's muting fell back to guessing (review 6.2).
                    val silent = words.isEmpty() && lines.isEmpty()
                    val timed = silent || com.slowpixels.compactcast.model.Profanity.sanitizedWords(raw) != null
                    return Heard(lines, if (timed) com.slowpixels.compactcast.model.Profanity.times(words) else null,
                        words.map { Span(it.second, it.third) }, if (timed) com.slowpixels.compactcast.model.Profanity.times(words, vainOnly = true) else null,
                        if (silent) emptyList() else raw.takeIf { it.isNotEmpty() })
                }
                code == 429 -> {
                    // The free plan's limit. A short wait is sat out here, then the piece is tried again. A long one
                    // isn't any more ([onLimit]): the episode steps aside until Groq's allowance is back.
                    val said = runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }.getOrNull()
                    val wait = (askedWait(retryAfter, said, resets) ?: 30).coerceIn(5, 86_400)
                    when (onLimit(wait, waited)) {
                        OnLimit.ASIDE -> {
                            val until = System.currentTimeMillis() + wait * 1000L
                            limited = key.hashCode() to until
                            android.util.Log.i("CompactCast", "Groq's limit: it asks for $wait s, so the episode steps aside")
                            throw Limit(until)
                        }
                        OnLimit.FAIL -> throw IOException(Words.of(S.work_groq_limit))
                        OnLimit.WAIT -> {}
                    }
                    if (attempt > 30) throw IOException(Words.of(S.work_groq_limit))
                    waiting(wait)
                    waited += wait
                    for (s in 0 until wait) { if (isStopped()) throw StoppedException(); Thread.sleep(1000) }
                }
                code == 401 -> throw IOException(Words.of(S.work_groq_bad_key))
                code == 413 -> throw IOException(Words.of(S.work_groq_too_big))
                // Busy or timed out (524): try again, waiting longer each time (15 s up to 4 min).
                code >= 500 && attempt < 7 -> for (s in 0 until minOf(240, 15 shl (attempt - 1))) { if (isStopped()) throw StoppedException(); Thread.sleep(1000) }
                else -> {
                    val msg = runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }.getOrNull()
                    // Timeouts and outages come back as a web page, not a message.
                    val page = body.contains("<html", true) || body.contains("<!DOCTYPE", true)
                    throw IOException(when {
                        msg != null -> Words.of(S.work_groq_error, code, msg)
                        page && code == 524 -> Words.of(S.work_groq_timeout)
                        page -> Words.of(S.work_groq_trouble, code)
                        else -> Words.of(S.work_groq_error, code, body.take(200))
                    })
                }
            }
        }
    }

    // endregion
}
