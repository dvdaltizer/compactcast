package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.S

import com.slowpixels.compactcast.model.Scripture

import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.Jobs
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.feeds.FeedChapters
import com.slowpixels.compactcast.feeds.Html
import com.slowpixels.compactcast.feeds.Net
import com.slowpixels.compactcast.feeds.StoppedException
import com.slowpixels.compactcast.feeds.WaitForWifi
import com.slowpixels.compactcast.model.Analysis
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.EditState
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.ShowRules
import com.slowpixels.compactcast.model.needsAi
import com.slowpixels.compactcast.model.needsTranscript
import com.slowpixels.compactcast.model.withMode
import com.slowpixels.compactcast.model.mode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Works through requested edits one at a time: download, transcription (Groq), then the AI editor. It runs in the
 * tool's own process ([WorkService.kick]); Light's background jobs keep that process awake while it works
 * (Jobs.kt), since a Light tool can't start a service of its own.
 */
object EditRunner {
    /** The episode being edited now. */
    val current = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    @Volatile private var currentJob: Job? = null
    private val stopped: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val lock = Mutex()

    /**
     * Edits until the queue is empty. Only one runner works at a time: with
     * [wait] it waits its turn (the service), otherwise it gives way (the
     * background job). [status] gets a line for the progress notification.
     */
    suspend fun runQueue(wait: Boolean, status: (String) -> Unit) {
        if (!wait && lock.isLocked) return
        lock.withLock {
            coroutineScope {
                while (isActive) {
                    // On mobile data with Download on Wi-Fi only, what needs a download or an upload waits.
                    val next = WorkService.runnable(Cast.lib).firstOrNull() ?: break
                    current.value = next.id
                    // Off the main thread: sorting tens of thousands of word timings, building and reading the AI's
                    // prompt and answer took the main thread for seconds on long episodes (review 2.4). What must run
                    // there (the player) is handed to it inside.
                    val job = launch(Dispatchers.Default) { process(next.id, status) }
                    currentJob = job
                    job.join()
                    currentJob = null
                    current.value = null
                }
            }
        }
    }

    /**
     * Stops the edit for an episode, waiting or running. Its pieces on their way to Groq go with it: at once for one
     * that was only waiting (put aside for Groq's limit, or for Wi-Fi), and as its run ends for the one being worked on.
     */
    fun stop(id: String) {
        if (current.value == id) {
            stopped += id
            currentJob?.cancel()
        } else WorkService.dropPieces(id)
    }

    /**
     * At start: the folders of pieces a closed or killed process left in the cache go (each is about an episode's
     * size, and nothing else ever looked at them again), except those of episodes still waiting to be worked on,
     * which carry on from them ([WorkService.leftovers]). It takes its turn with the queue, so no folder goes from
     * under an episode being worked on.
     */
    suspend fun sweep() = lock.withLock {
        withContext(Dispatchers.IO) {
            // An empty library is a new install, with nothing to sweep, or one that couldn't be read: then nothing on
            // the phone is tidied away as if no episode wanted it (the library's own rule for its files).
            if (Cast.lib.data.episodes.isEmpty()) return@withContext
            val waiting = Cast.lib.requested().mapTo(HashSet()) { it.id }
            val gone = WorkService.leftovers(Cast.cacheDir.list()?.toList().orEmpty(), waiting)
            gone.forEach { File(Cast.cacheDir, it).deleteRecursively() }
            if (gone.isNotEmpty()) android.util.Log.i("Clearcast", "Swept ${gone.size} folders of pieces nothing was waiting for")
        }
    }

    /** Cancels an in-flight transcription/AI step without marking it user-stopped so the queue re-evaluates fresh rules immediately. */
    fun replan(id: String) {
        if (current.value == id) {
            currentJob?.cancel()
        }
    }

    /** A step's name ("Downloading") is saved and compared in English; [EditState.stepText] is what's shown. */
    private fun setState(id: String, s: EditState, status: (String) -> Unit) {
        // Ignore late progress from an edit that was stopped or has finished.
        if (stopped.contains(id) || current.value != id) return
        Cast.lib.updateEpisode(id) { it.copy(state = s) }
        val title = Cast.lib.episode(id)?.title ?: ""
        val text = if (s.progress >= 0) Words.of(S.work_step_percent, s.stepText, (s.progress * 100).toInt()) else s.stepText
        status("$text · $title")
    }

    private suspend fun process(id: String, status: (String) -> Unit) {
        val lib = Cast.lib
        val settings = Cast.settings
        val job = coroutineContext[Job]!!
        val isStopped = { job.isCancelled || stopped.contains(id) }
        // Download on Wi-Fi only was looked at when an episode was picked and never again, so a download or an upload
        // that began on Wi-Fi carried on over mobile data when Wi-Fi went (David, Dec 8). Asked all the way through now.
        val offWifi = { WorkService.transferHeld() }
        // A download or an upload to Groq is under way: if it breaks, Wi-Fi going may be why ([lostWifi]).
        var transfer = false
        var lastUpdate = 0L
        var stepName = ""
        var stepStart = 0L
        fun progress(step: String, p: Double) {
            val now = System.currentTimeMillis()
            if (step != stepName) { stepName = step; stepStart = now }
            if (now - lastUpdate < 8000) return // gentle on the E Ink screen
            lastUpdate = now
            // Time left, once there's enough progress to judge the pace.
            val elapsed = (now - stepStart) / 1000.0
            val eta = if (p > 0.02 && elapsed > 20) elapsed * (1 - p) / p else -1.0
            setState(id, EditState("running", step, p, eta = eta), status)
        }
        try {
            var e = lib.episode(id) ?: return
            // Its show is gone: it's taken out of the queue, which otherwise picked it again at once, forever.
            var p = lib.podcast(e.podcastId) ?: run {
                lib.updateEpisode(id) { it.copy(editRequested = false, state = EditState()) }
                return
            }

            // 1. Download.
            if (!e.isDownloaded) {
                setState(id, EditState("running", "Downloading", 0.0), status)
                val ext = e.audioUrl.substringBefore('?').substringAfterLast('.', "mp3").lowercase().takeIf { it.length in 2..4 } ?: "mp3"
                val name = "$id-${System.currentTimeMillis() / 1000}.$ext"
                transfer = true
                withContext(Dispatchers.IO) {
                    Net.download(e.audioUrl, File(lib.episodesDir, name), isStopped, offWifi) { progress("Downloading", it) }
                }
                transfer = false
                lib.updateEpisode(id) { it.copy(localFile = name) }
                // Playing it from the web? Carry on from this copy, the one the edit is made from.
                withContext(Dispatchers.Main) { Cast.player.adoptDownload(id) }
                e = lib.episode(id) ?: return
            }
            val file = lib.localFile(e) ?: return
            var a = lib.analysis(id) ?: Analysis(episodeId = id, fileName = e.localFile!!, duration = e.duration ?: 0.0)

            // 2. Chapters the show publishes (fetched first: a Chapters only show that has them needs nothing else):
            // the ones already read when it first played, else the feed's chapter file, else the MP3's own.
            if (a.showChapters.isEmpty()) lib.published(id)?.chapters?.takeIf { it.isNotEmpty() }?.let { a = a.copy(showChapters = it) }
            if (a.showChapters.isEmpty() && e.chaptersUrl != null) {
                runCatching { withContext(Dispatchers.IO) { FeedChapters.fetch(e.chaptersUrl!!) } }.getOrNull()?.let { a = a.copy(showChapters = it) }
            }
            if (a.showChapters.isEmpty()) {
                withContext(Dispatchers.IO) { com.slowpixels.compactcast.feeds.MP3Chapters.read(file) }.takeIf { it.isNotEmpty() }?.let { a = a.copy(showChapters = it) }
            }

            // Re-read the show's current settings right before transcription (the user may have changed Show Settings while downloading).
            p = lib.podcast(e.podcastId) ?: run {
                lib.updateEpisode(id) { it.copy(editRequested = false, state = EditState()) }
                return
            }
            if (isStopped()) return
            val snap3 = settings.v
            var step = WorkService.planStep(p.rules, a.showChapters.isNotEmpty(), snap3.geminiKey, snap3.groqKey)

            // 3. Transcript and pauses: Groq in the cloud, or offline on this phone. Unless the show's own will do
            // (1.0.60): a Transcript only show whose published transcript fits this download has nothing to
            // transcribe, and no audio leaves the phone. Clean listening needs each word's time, which only our own
            // transcript has, so with it on the episode is transcribed as before.
            val own = if (a.transcript.isEmpty() && step.rules.transcriptOnly && !step.needsAi && !com.slowpixels.compactcast.Actions.isClean(e))
                ownTranscript(e, file, a.showChapters) else null
            if (own != null) {
                lib.savePublished(id, own)
                android.util.Log.i("Clearcast", "Transcript: the show's own fits (${own.transcript.size} lines), nothing transcribed")
            } else if (a.transcript.isEmpty() && step.needsTranscript) {
                if (snap3.useGroq) {
                    val dir = WorkService.piecesDir(id)
                    try {
                        val lang = p.language?.take(2)?.lowercase()?.takeIf { it.length == 2 }
                        transfer = true
                        // What an earlier try at this same download left: its pieces, and what Groq heard in the ones
                        // it got through. Those aren't cut or sent again; only the rest go up (David, Dec 8).
                        var kept = withContext(Dispatchers.IO) { CloudTranscribe.kept(dir, file) }
                        // Groq has said when its allowance is back and there's something to send: no cutting up and
                        // uploading only to be told so again.
                        if (kept == null || kept.toUpload.isNotEmpty()) CloudTranscribe.limitedUntil(snap3.groqKey)?.let { throw CloudTranscribe.Limit(it) }
                        if (kept == null) {
                            // MP3s are cut at frame boundaries at once; anything else is re-encoded first (slow).
                            val sliced = withContext(Dispatchers.IO) { CloudTranscribe.sliceMp3(file, dir) }
                            val prep = if (sliced == null) {
                                setState(id, EditState("running", "Preparing audio", 0.0), status)
                                stepName = "Preparing audio"; stepStart = System.currentTimeMillis()
                                withContext(Dispatchers.Default) { CloudTranscribe.prepare(file, dir, isStopped) { progress("Preparing audio", it) } }
                            } else null
                            // An MP3's length comes from its frames: no decoding, which on this phone takes about as
                            // long as the episode itself.
                            kept = withContext(Dispatchers.IO) {
                                CloudTranscribe.keepPlan(dir, file, sliced?.chunks ?: prep!!.chunks, prep?.duration ?: sliced!!.duration, prep?.silences)
                            }
                        }
                        val plan = kept.plan
                        val before = kept.heard
                        val chunks = plan.pieces.map { CloudTranscribe.Chunk(File(dir, it.name), it.offset) }
                        val heard = coroutineScope {
                            // A few pieces at a time: quick, and within Groq's free limits.
                            val gate = kotlinx.coroutines.sync.Semaphore(3)  // the Kompakt's Wi-Fi is the limit, not Groq
                            var finished = chunks.count { it.file.name in before }
                            fun done() = if (chunks.isEmpty()) 0.0 else finished.toDouble() / chunks.size
                            setState(id, EditState("running", "Transcribing with Groq", done()), status)
                            chunks.map { chunk ->
                                val was = before[chunk.file.name]
                                if (was != null) kotlinx.coroutines.CompletableDeferred(was) else async(Dispatchers.IO) {
                                    // This piece's own job too: when another piece fails, the rest are cancelled, and one
                                    // sleeping through Groq's limit kept going for up to an hour (review 6.1).
                                    val piece = this
                                    gate.withPermit {
                                        CloudTranscribe.transcribe(snap3.groqKey, chunk, lang, { !piece.isActive || isStopped() }, offWifi) { wait ->
                                            setState(id, EditState("running", "Waiting for Groq's free limit", done(), eta = wait.toDouble()), status)
                                        }.also {
                                            // Kept as each comes back, whatever becomes of the others.
                                            CloudTranscribe.keep(chunk, it)
                                            synchronized(this@coroutineScope) { finished++ }
                                            setState(id, EditState("running", "Transcribing with Groq", done()), status)
                                        }
                                    }
                                }
                            }.map { it.await() }
                        }
                        val lines = heard.flatMap { it.lines }
                        // An MP3's pauses come from the word timings.
                        val silences = plan.silences ?: CloudTranscribe.pauses(heard, heard.flatMap { it.pauses })
                        // Exact swear times only if every piece came back word-timed; otherwise the player estimates them.
                        val explicit = if (heard.all { it.explicit != null }) heard.flatMap { it.explicit!! } else null
                        val vain = if (heard.all { it.vain != null }) heard.flatMap { it.vain!! } else null
                        val rawWords = if (heard.all { it.wordTimings != null }) heard.flatMap { it.wordTimings!! }.sortedBy { it.start } else null
                        a = a.copy(duration = plan.duration, transcript = lines.sortedBy { it.start }, silences = silences,
                            explicitTimes = explicit?.sortedBy { it.start }, vainTimes = vain?.sortedBy { it.start },
                            wordTimings = rawWords, profanityTimingVersion = if (rawWords != null && com.slowpixels.compactcast.model.Profanity.sanitizedWords(rawWords) != null) 2 else 0)
                    } catch (limit: CloudTranscribe.Limit) {
                        // Groq's hourly or daily allowance is used up. It used to be sat out right here, up to an hour
                        // a time, with every other episode waiting behind and the phone kept awake (David, Dec 8). Now
                        // this one steps aside until Groq says it's back: nothing counted against it, what's been
                        // heard kept in its folder, and the queue goes on to the next.
                        if (!isStopped()) failEdit(id, limit.message ?: Words.of(S.work_groq_limit), status, limit.until)
                        return
                    }
                    transfer = false
                    lib.updateEpisode(id) { it.copy(duration = a.duration) }
                    if (isStopped()) return
                    lib.saveAnalysis(a)
                    // The transcript is kept with the edit now: the pieces have done their work. (Until here they
                    // stay through a failure, so the quiet retries only send what's missing.)
                    WorkService.dropPieces(id)
                }
            }

            // Re-read the show's current settings right before AI editing (the user may have changed Show Settings while downloading/transcribing).
            e = lib.episode(id) ?: return
            p = lib.podcast(e.podcastId) ?: run {
                lib.updateEpisode(id) { it.copy(editRequested = false, state = EditState()) }
                return
            }
            if (isStopped()) return
            val snap4 = settings.v
            step = WorkService.planStep(p.rules, a.showChapters.isNotEmpty(), snap4.geminiKey, snap4.groqKey)

            // 4. The AI editor decides the cuts (none for Chapters only) and chapters.
            var note: String? = null
            // Gemini's free daily allowance used up: the edit waits for its reset instead of failing.
            var waitUntil: Long? = null
            if (step.needsAi) {
                try {
                    val rules = step.rules
                    val instructions = listOf(snap4.globalInstructions, p.rules.customInstructions, com.slowpixels.compactcast.model.Lesson.prompt(p.rules.lessons)).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
                    // Split at sentence ends, so cuts can start and end between sentences (CutEdges).
                    val aiLines = CutEdges.sentences(a.transcript, a.wordTimings)
                    val request = EditRequest(p.title, e.title, Html.plain(lib.notes(e.id)), a.duration, aiLines, instructions,
                        rules.aiEnabled && (rules.chapterMode == "always" || a.showChapters.isEmpty()),
                        wantCuts = rules.aiEnabled && !rules.chaptersOnly, showChapters = a.showChapters, findScripture = rules.scripture)
                    val (result, providerLabel) = if (snap4.editor == "gemini") {
                        val key = snap4.geminiKey
                        if (key.isBlank()) throw java.io.IOException(Words.of(S.work_error_add_gemini_key))
                        setState(id, EditState("running", "Editing with Gemini"), status)
                        // The best Flash model with free requests left today; the edit keeps which one wrote it.
                        val (edited, model) = Gemini.edit(request, key)
                        edited to "Gemini ($model)"
                    } else throw java.io.IOException(Words.of(S.work_error_add_gemini_key))
                    val previous = a.segments
                    val length = a.duration
                    // "Custom" means the listener's instructions asked for it; with none, such a cut is invented (it has
                    // cut real discussion), so it goes.
                    val asked = instructions.isNotBlank()
                    val fresh = CutEdges.align(AIEditor.extendOverSponsorLines(result.segments.filter { asked || it.kind != "custom" }, aiLines), aiLines)
                        .filter { it.worthCutting(length) }.toMutableList()
                    // Chapters the show itself titles as sponsors are cut at the show's exact times, unless the AI already covers them.
                    for ((k, c) in a.showChapters.withIndex()) {
                        if (!com.slowpixels.compactcast.feeds.MP3Chapters.isSponsor(c.title)) continue
                        val end = a.showChapters.getOrNull(k + 1)?.start ?: length
                        if (end - c.start < 10 || end - c.start >= 600) continue
                        val covered = fresh.any { it.kind == "ad" && minOf(it.end, end) - maxOf(it.start, c.start) > (end - c.start) * 0.5 }
                        if (!covered) fresh += com.slowpixels.compactcast.model.Segment("chapter-${c.start.toInt()}", c.start, end, "ad", c.title, source = "chapter")
                    }
                    val kept = fresh.map { s ->
                        val old = previous.firstOrNull { kotlin.math.abs(it.start - s.start) < 5 && it.kind == s.kind }
                        if (old?.userChoice != null) s.copy(userChoice = old.userChoice) else s
                    }.sortedBy { it.start }
                    val scripture = if (!rules.scripture) a.scripture else com.slowpixels.compactcast.model.Scripture.fillSkippedVerses(
                        result.scripture.map { if (it.text.isEmpty()) com.slowpixels.compactcast.model.Scripture.withText(it, a.transcript) else it }, a.transcript)
                    a = a.copy(segments = if (rules.aiEnabled && !rules.chaptersOnly) kept else emptyList(),
                        aiChapters = result.chapters.ifEmpty { a.aiChapters }, summary = result.summary.ifBlank { a.summary }, provider = providerLabel,
                        scripture = scripture, scriptureVersion = if (rules.scripture) Scripture.VERSION else a.scriptureVersion,
                        sexual = result.sexual, contentChecked = true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    if (ex is Gemini.DailyLimit) waitUntil = ex.until else com.slowpixels.compactcast.model.Problems.note("Edit (AI step)", ex)
                    note = ex.message ?: Words.of(S.work_error_editing_failed)
                }
            }
            if (isStopped() || lib.episode(id)?.localFile != e.localFile) return
            lib.saveAnalysis(a)
            if (note != null) {
                failEdit(id, note, status, waitUntil)
            } else {
                val finalSnap = settings.v
                val finalStep = lib.podcast(e.podcastId)?.let {
                    WorkService.planStep(it.rules, a.showChapters.isNotEmpty(), finalSnap.geminiKey, finalSnap.groqKey)
                } ?: step
                val cut = if (finalStep.rules.aiEnabled && !finalStep.rules.chaptersOnly) {
                    a.segments.filter { it.isSkipped(finalStep.rules) && it.worthCutting(a.duration) }
                } else emptyList()
                val chapters = a.chapters(finalStep.rules.chapterMode).size
                setState(id, EditState("done", cuts = cut.size, chapters = chapters, savedSeconds = cut.sumOf { it.duration }), status)
                lib.updateEpisode(id) { it.copy(editAttempts = 0, retryAt = null, plain = finalStep.plain) }
                // Pieces from a try whose transcript turned out not to be wanted (the show's settings changed).
                WorkService.dropPieces(id)
            }
            withContext(Dispatchers.Main) { Cast.player.refreshSkips(id) }
        } catch (ce: CancellationException) {
            // Stopped by the user, or Android ended the background job: then it waits in line again.
            if (!stopped.contains(id)) lib.updateEpisode(id) { if (it.editRequested && !it.state.isDone) it.copy(state = EditState("queued")) else it }
            throw ce
        } catch (w: WaitForWifi) {
            waitForWifi(id)
        } catch (se: StoppedException) {
        } catch (ex: Exception) {
            if (!isStopped()) {
                // A download or an upload that broke as Wi-Fi went isn't a failure, with Download on Wi-Fi only on:
                // it waits for Wi-Fi like one that was never picked. The phone is given a moment to say Wi-Fi has
                // gone, without a cancel cutting that short (then the episode would be left looking busy).
                val wifiWent = transfer && withContext(kotlinx.coroutines.NonCancellable) { lostWifi() }
                when {
                    isStopped() -> {}
                    wifiWent -> waitForWifi(id)
                    // The connection went altogether: not this episode's failure. It waits in line, nothing counted.
                    !com.slowpixels.compactcast.feeds.Connection.online -> waitForWifi(id)
                    else -> {
                        com.slowpixels.compactcast.model.Problems.note("Edit", ex)
                        failEdit(id, ex.message ?: Words.of(S.work_error_something_wrong), status)
                    }
                }
            }
        } finally {
            // Stopped by the listener (Stop, Delete, Unsubscribe): its pieces aren't wanted again.
            if (stopped.contains(id)) WorkService.dropPieces(id)
            stopped.remove(id)
        }
    }

    /**
     * Wi-Fi went while [id] was downloading or going up to Groq, and Download on Wi-Fi only is on (David, Dec 8): it
     * goes back in line as it was before it was picked. Nothing is counted against it and nothing has failed; its row
     * reads Waiting for Wi-Fi ([WorkService.heldForWifi]), the queue passes over it ([WorkService.runnable]), and
     * Wi-Fi coming back starts it by itself (Connection.watch in Cast.start). A download starts over then; pieces Groq
     * has already heard don't go up again.
     */
    private fun waitForWifi(id: String) {
        if (!stopped.contains(id)) Cast.lib.updateEpisode(id) { if (it.editRequested && !it.state.isDone) it.copy(state = EditState("queued")) else it }
        android.util.Log.i("Clearcast", "Wi-Fi went mid-transfer: the episode waits for it")
    }

    /**
     * After a download or an upload broke: whether that was Wi-Fi going, with Download on Wi-Fi only on. The
     * connection usually dies a moment before the phone reports the network gone, so it's asked for a few seconds.
     * Without that setting it's never asked, and a failure is a failure at once.
     */
    private suspend fun lostWifi(): Boolean {
        if (!Cast.settings.v.wifiOnly) return false
        repeat(6) {
            if (WorkService.transferHeld()) return true
            kotlinx.coroutines.delay(500)
        }
        return WorkService.transferHeld()
    }

    /**
     * The show's own transcript for [e], when it fits the downloaded [file]; null when there's none or it doesn't. A
     * show that puts different sponsor reads into each download gives a file longer than its transcript, and every
     * time after the first one is off: then it doesn't fit ([com.slowpixels.compactcast.feeds.PublishedTranscript.fits]),
     * and the episode is transcribed from its own audio instead. The file never changes once it's downloaded, so a
     * transcript that fits it keeps fitting.
     */
    private suspend fun ownTranscript(e: Episode, file: File, chapters: List<com.slowpixels.compactcast.model.Chapter>): com.slowpixels.compactcast.model.Published? {
        if (e.transcripts.isEmpty()) return null
        val lib = Cast.lib
        return withContext(Dispatchers.IO) {
            val length = fileSeconds(file)
            if (length <= 0) return@withContext null
            val kept = lib.published(e.id)
            val lines = kept?.transcript?.takeIf { it.isNotEmpty() }
                ?: com.slowpixels.compactcast.feeds.PublishedTranscript.fetch(e.transcripts) ?: return@withContext null
            if (!com.slowpixels.compactcast.feeds.PublishedTranscript.fits(lines, length)) return@withContext null
            if (kept != null && kept.transcript.isNotEmpty()) kept
            else com.slowpixels.compactcast.feeds.PublishedTranscript.withSpeakers(com.slowpixels.compactcast.model.Published(kept?.chapters?.ifEmpty { chapters } ?: chapters, lines))
        }
    }

    /** A downloaded file's length in seconds, as the file itself says; 0 when it can't be told. */
    private fun fileSeconds(file: File): Double = runCatching {
        val x = android.media.MediaExtractor()
        try {
            x.setDataSource(file.path)
            (0 until x.trackCount).map { x.getTrackFormat(it) }
                .firstOrNull { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?.getLong(android.media.MediaFormat.KEY_DURATION)?.let { it / 1_000_000.0 } ?: 0.0
        } finally { x.release() }
    }.getOrDefault(0.0)

    /**
     * A failed edit is tried again quietly, after 1, 3 and 9 minutes; only
     * then does it show as failed (in the app, never as a notification).
     */
    private fun failEdit(id: String, message: String, status: (String) -> Unit, waitUntil: Long? = null) {
        val e = Cast.lib.episode(id) ?: return
        if (waitUntil != null && e.editRequested) {
            // A limit that resets on a clock: no attempts counted, and it plays as is meanwhile. A minute past the reset.
            val at = waitUntil + 60_000L
            Cast.lib.updateEpisode(id) { it.copy(retryAt = at, state = EditState("queued", message = message)) }
            WorkService.retryIn(maxOf(60_000L, at - System.currentTimeMillis()))
        } else if (e.editAttempts < 3 && e.editRequested) {
            val wait = longArrayOf(1, 3, 9)[e.editAttempts] * 60_000L
            Cast.lib.updateEpisode(id) {
                it.copy(editAttempts = it.editAttempts + 1, retryAt = System.currentTimeMillis() + wait, state = EditState("queued", message = message))
            }
            WorkService.retryIn(wait)
        } else {
            setState(id, EditState("failed", message = message), status)
        }
    }

}

/**
 * Starts and watches the edit queue. On the Light Phone the queue runs in the tool's own process, in [Cast.scope]; Light's
 * background jobs (Jobs.kt) only keep that process awake while there's work, so an edit carries on with the screen off
 * or the tool closed.
 */
object WorkService {
    /** The episode being edited now. */
    val current get() = EditRunner.current

    /** The queue is being worked on (or a background job is waiting its turn to). */
    val busy = kotlinx.coroutines.flow.MutableStateFlow(false)
    private var running: Job? = null
    private var retry: Job? = null

    /**
     * Episodes waiting to be edited, in the order Edit was tapped, except the one in the player, which goes first:
     * its transcript, muted words and cuts are wanted now. (One already being edited finishes first.)
     */
    fun queue(lib: com.slowpixels.compactcast.model.Library): List<Episode> {
        val due = lib.requested().filter { (it.retryAt ?: 0) <= System.currentTimeMillis() }
        val playing = Cast.player.ui.value.episodeId
        val i = due.indexOfFirst { it.id == playing }
        return if (i <= 0) due else listOf(due[i]) + due.filterIndexed { k, _ -> k != i }
    }

    /**
     * Waits for Wi-Fi: Download on Wi-Fi only is on, the phone isn't on Wi-Fi, and the episode still needs downloading
     * or would go to Groq to be transcribed (the audio, as big as the download). Cheap: rows call it while drawing.
     */
    fun heldForWifi(e: Episode): Boolean {
        val v = Cast.settings.v
        return waitsForWifi(v.wifiOnly, com.slowpixels.compactcast.feeds.Connection.wifi, e.isDownloaded, v.useGroq)
    }

    /** The rule behind [heldForWifi], by itself. Playing isn't in it: Play streams on mobile data by design. */
    internal fun waitsForWifi(wifiOnly: Boolean, wifi: Boolean, downloaded: Boolean, usesGroq: Boolean): Boolean =
        wifiOnly && !wifi && (!downloaded || usesGroq)

    /**
     * A download or an upload to Groq that's under way must stop and wait: the same rule, asked all the way through
     * a transfer and not only when its episode was picked (David, Dec 8). Either transfer is what the rule holds an
     * episode for, so here it comes down to the setting and the network, as they are this moment.
     */
    fun transferHeld(): Boolean =
        waitsForWifi(Cast.settings.v.wifiOnly, com.slowpixels.compactcast.feeds.Connection.wifi, downloaded = false, usesGroq = true)

    /** [queue] without the episodes waiting for Wi-Fi: what can be worked on now. */
    /**
     * What can be worked on now. With no connection at all, nothing: every step needs one, and each try used to fail
     * at once and count, so a quarter of an hour without signal left every queued episode "failed" for good, to be
     * tried again by hand (David, Dec 8, third pass). The connection coming back starts the queue (Connection.watch).
     */
    fun runnable(lib: com.slowpixels.compactcast.model.Library): List<Episode> =
        if (!com.slowpixels.compactcast.feeds.Connection.online) emptyList() else queue(lib).filterNot { heldForWifi(it) }

    internal data class StepPlan(
        val rules: ShowRules,
        val plain: Boolean,
        val needsTranscript: Boolean,
        val needsAi: Boolean,
    )

    internal fun aiReady(geminiKey: String, groqKey: String): Boolean = geminiKey.isNotBlank() && groqKey.isNotBlank()

    internal fun transcribes(groqKey: String): Boolean = groqKey.isNotBlank()

    internal fun needsSetup(r: ShowRules, geminiKey: String, groqKey: String): Boolean = when {
        r.aiEnabled || r.scripture -> !aiReady(geminiKey, groqKey)
        r.transcriptOnly -> !transcribes(groqKey)
        else -> false
    }

    internal fun rulesNow(r: ShowRules, geminiKey: String, groqKey: String): ShowRules =
        if (needsSetup(r, geminiKey, groqKey)) r.withMode("asIs").copy(scripture = false) else r

    /** Computes the effective rules and steps for a show given its current rules, chapter status, and API keys. */
    internal fun planStep(showRules: ShowRules, hasShowChapters: Boolean, geminiKey: String, groqKey: String): StepPlan {
        val plain = needsSetup(showRules, geminiKey, groqKey)
        val rules = rulesNow(showRules, geminiKey, groqKey)
        return StepPlan(
            rules = rules,
            plain = plain,
            needsTranscript = rules.needsTranscript(hasShowChapters),
            needsAi = rules.needsAi(hasShowChapters),
        )
    }

    /** True when an already-downloaded episode is running a transcription/AI step that updated Show Settings no longer want. */
    internal fun shouldReplanOnRulesChange(stepName: String, isDownloaded: Boolean, plan: StepPlan): Boolean {
        if (!isDownloaded) return false
        val abortAi = !plan.needsAi && stepName.startsWith("Editing")
        val abortTranscript = !plan.needsTranscript && (stepName.startsWith("Preparing") || stepName.startsWith("Transcribing") || stepName.startsWith("Waiting"))
        return abortAi || abortTranscript
    }

    /**
     * Both halves of AI editing work: something to write the transcript of a show in [language], and an editor to
     * decide the cuts.
     */
    fun aiReady(language: String? = null): Boolean = Cast.settings.v.let { aiReady(it.geminiKey, it.groqKey) }

    /**
     * Whether a show in [language] (from its feed: "en-us", "pl") can be transcribed now. The speech model built into
     * the phone knows English only, so a show in another language needs Groq, which hears its own language; a show
     * that doesn't say counts as English.
     */
    fun transcribes(language: String?): Boolean = transcribes(Cast.settings.v.groqKey)

    fun isEnglish(language: String?): Boolean =
        language.isNullOrBlank() || language.trim().lowercase(java.util.Locale.ROOT).let { it == "en" || it.startsWith("en-") || it.startsWith("en_") }

    /**
     * What a show's episodes need isn't set up yet: the AI, or for Transcript only, just the transcription. A show
     * in another language with on-phone transcription is handled as is until Groq is set up.
     */
    fun needsSetup(r: ShowRules, language: String? = null): Boolean = Cast.settings.v.let { needsSetup(r, it.geminiKey, it.groqKey) }

    /**
     * The rules an episode is handled by now. Until its show's AI (or, for Transcript only, transcription) is set up,
     * it's handled as is, like any podcast player: downloaded, with the show's own chapters and transcript. The AI only adds.
     */
    fun rulesNow(r: ShowRules, language: String? = null): ShowRules = Cast.settings.v.let { rulesNow(r, it.geminiKey, it.groqKey) }
    fun modeNow(e: Episode): String? = Cast.lib.podcast(e.podcastId)?.let { rulesNow(it.rules, it.language).mode }

    /**
     * Called when Show Settings change for [podcastId]: if an already-downloaded episode of that show is mid-transcription
     * or mid-AI-edit that the new rules no longer want, cancel that step so the runner immediately finishes cleanly with
     * the new settings (in-progress downloads are never disrupted and pick up the new rules before step 3).
     */
    fun rulesChanged(podcastId: String) {
        val cur = EditRunner.current.value ?: return
        val e = Cast.lib.episode(cur) ?: return
        if (e.podcastId != podcastId) return
        val p = Cast.lib.podcast(podcastId) ?: return
        val snap = Cast.settings.v
        val hasChapters = Cast.lib.analysisIfLoaded(cur)?.showChapters?.isNotEmpty() == true
        val plan = planStep(p.rules, hasChapters, snap.geminiKey, snap.groqKey)
        if (shouldReplanOnRulesChange(e.state.step, e.isDownloaded, plan)) {
            EditRunner.replan(cur)
        }
    }

    /** Whether to take the as-is backlog now ([take]), and what to remember it was taken for ([takenFor]). */
    internal data class Backlog(val take: Boolean, val takenFor: String)

    /**
     * The backlog is taken once per set-up, not once per start (David, Dec 8). [editPlain] used to run every time the
     * tool's process started, and Light restarts it often: the five it took stopped being as-is once edited, so each
     * start took the next five, and ones that had failed were asked for again with their tries forgotten. "Only the
     * newest five" became the whole backlog, five at a time.
     *
     * [takenFor] is what's saved ([com.slowpixels.compactcast.model.Settings.plainBacklogFor]): the set-up the
     * backlog was last taken for, "ai=true,transcription=true". It's taken when something is set up now that wasn't
     * then. With nothing set up it's cleared, so setting up again later takes a fresh five; losing only the editor
     * forgets just that, so getting it back does too. Null is an install from before this was saved: whatever it has
     * set up took its backlog long ago, so it's noted without taking one more.
     */
    internal fun backlog(aiReady: Boolean, transcribes: Boolean, takenFor: String?): Backlog {
        if (!aiReady && !transcribes) return Backlog(false, "")
        val now = "ai=$aiReady,transcription=$transcribes"
        if (takenFor == null) return Backlog(false, now)
        val had = takenFor.split(',').toSet()
        return Backlog((aiReady && "ai=true" !in had) || (transcribes && "transcription=true" !in had), now)
    }

    /** At start, and each time AI editing or transcription is set up or stops being: takes the backlog if it's due ([backlog]). */
    fun setUpChanged() {
        val s = Cast.settings
        val was = s.plainBacklogFor
        val move = backlog(aiReady(), s.v.transcriptionReady, was)
        if (move.take) editPlain()
        // Saved after the asking, so a process that dies in between takes the same five again, not none.
        if (move.takenFor != was) s.plainBacklogFor = move.takenFor
    }

    /**
     * Once setup is done, the episodes got as is in the meantime that haven't been played are edited: only the
     * newest [PLAIN_BACKLOG] from the last week, so setting up never sends a whole backlog at once (a free daily
     * allowance can be a handful of episodes). The rest stay as they are; Edit on an episode's page still edits one.
     * Called once per set-up ([setUpChanged]), never at every start.
     */
    fun editPlain() {
        val lib = Cast.lib
        val since = System.currentTimeMillis() - 7 * 86_400_000L
        lib.state.value.episodes.values.asSequence()
            // Not one you deleted (it was downloaded again), nor one hidden as explicit (review 6.3).
            .filter { it.plain && !it.played && !it.dismissed && !it.state.isBusy && it.pubDate >= since && !lib.hidesExplicit(it) }
            .filter { e -> lib.podcast(e.podcastId)?.let { p -> p.rules.mode != "asIs" && !needsSetup(p.rules, p.language) } == true }
            .sortedByDescending { it.pubDate }.take(PLAIN_BACKLOG).toList()
            .forEach { com.slowpixels.compactcast.Actions.requestEdit(it, quiet = true) }
    }

    /** How many episodes got as is before setup are edited once it's done. */
    const val PLAIN_BACKLOG = 5

    /**
     * An episode's folder of pieces on their way to Groq, in the tool's cache: the audio cut up, and what Groq has
     * heard of it so far ([CloudTranscribe.Plan]). Together about the episode's own size.
     */
    fun piecesDir(id: String) = File(Cast.cacheDir, "$PIECES$id")

    /**
     * Lets an episode's pieces go: its transcript is kept, or its edit was stopped or deleted. (Also the "scan-"
     * folder the Kompakt's on-phone transcription used; nothing here writes one, but a leftover would never go.)
     */
    fun dropPieces(id: String) {
        runCatching { piecesDir(id).let { if (it.exists()) it.deleteRecursively() } }
        runCatching { File(Cast.cacheDir, "$SCANS$id").let { if (it.exists()) it.deleteRecursively() } }
    }

    private const val PIECES = "groq-"
    private const val SCANS = "scan-"

    /**
     * Which of the cache's [names] are folders of pieces nothing is waiting for: "groq-<episode>" or "scan-<episode>"
     * whose episode isn't among those [waiting] to be worked on (asked for and not finished: in line, put aside for a
     * limit, or waiting for Wi-Fi). A process that was closed or killed mid-episode never got to tidy its own.
     * Anything else in the cache (artwork, the player's files) is left alone.
     */
    internal fun leftovers(names: List<String>, waiting: Set<String>): List<String> =
        names.filter { n -> listOf(PIECES, SCANS).any { n.startsWith(it) && n.removePrefix(it) !in waiting } }

    /** Sweeps those folders, once, as the tool starts ([EditRunner.sweep]). */
    fun sweepPieces() {
        Cast.scope.launch { runCatching { EditRunner.sweep() } }
    }


    /**
     * Starts editing if anything is waiting and can run now (not held for Wi-Fi), and asks Light for a background job
     * to keep the tool awake meanwhile.
     */
    fun kick() {
        val lib = Cast.lib
        if (runnable(lib).isEmpty()) {
            // Nothing can run now, but an episode may be waiting out Groq's or Gemini's limit, or a quiet retry. Its
            // timer was set by the process that put it aside; a process started since has none, and with nothing
            // else to do would never look again until something else kicked it (David, Dec 8).
            scheduleNextRetry()
            return
        }
        if (running?.isActive != true) running = Cast.scope.launch {
            busy.value = true
            try {
                while (runnable(lib).isNotEmpty()) EditRunner.runQueue(wait = true) {}
            } finally {
                busy.value = false
                scheduleNextRetry()
            }
        }
        Jobs.keepAwake()
    }

    /** Runs the queue again once a failed edit's quiet retry is due (while the tool's process lives; else the refresh job). */
    fun retryIn(delayMs: Long) {
        val now = System.currentTimeMillis()
        val soonest = Cast.lib.requested().mapNotNull { it.retryAt?.takeIf { at -> at > now } }.minOrNull()
        val wait = minOf(delayMs, soonest?.let { it - now } ?: delayMs).coerceAtLeast(0L)
        retry?.cancel()
        retry = Cast.scope.launch { kotlinx.coroutines.delay(wait + 2_000); kick() }
    }

    /** After the queue runs: the soonest retry still waiting gets the timer. */
    private fun scheduleNextRetry() {
        val now = System.currentTimeMillis()
        Cast.lib.requested().mapNotNull { it.retryAt?.takeIf { at -> at > now } }.minOrNull()?.let { retryIn(it - now) }
    }

    fun stop(id: String) = EditRunner.stop(id)
}
