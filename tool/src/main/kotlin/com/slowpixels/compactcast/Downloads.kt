package com.slowpixels.compactcast

import com.slowpixels.compactcast.feeds.Connection
import com.slowpixels.compactcast.feeds.Extras
import com.slowpixels.compactcast.feeds.Net
import com.slowpixels.compactcast.feeds.StoppedException
import com.slowpixels.compactcast.feeds.WaitForWifi
import com.slowpixels.compactcast.model.DownloadState
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.Library
import com.slowpixels.compactcast.model.Problems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Downloads the episodes asked for, one at a time, in the tool's own process. Light's background jobs (Jobs.kt) keep
 * that process awake while there's work, since a Light tool can't start a service of its own: a download carries on
 * with the screen off or the tool closed.
 */
object Downloads {
    /** The episode being downloaded now. */
    val current = MutableStateFlow<String?>(null)
    /** The queue is being worked on (or a background job is waiting its turn to). */
    val busy = MutableStateFlow(false)

    @Volatile private var currentJob: Job? = null
    private val stopped: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val lock = Mutex()
    private var running: Job? = null
    private var retry: Job? = null

    /** Episodes waiting to be downloaded, in the order they were asked for, except the one in the player, which goes first. */
    fun queue(lib: Library): List<Episode> {
        val due = lib.requested().filter { (it.retryAt ?: 0) <= System.currentTimeMillis() }
        val playing = Cast.player.ui.value.episodeId
        val i = due.indexOfFirst { it.id == playing }
        return if (i <= 0) due else listOf(due[i]) + due.filterIndexed { k, _ -> k != i }
    }

    /** Waits for Wi-Fi: Download on Wi-Fi only is on and the phone isn't on Wi-Fi. Cheap: rows call it while drawing. */
    fun heldForWifi(e: Episode): Boolean = waitsForWifi(Cast.settings.v.wifiOnly, Connection.wifi, e.isDownloaded)

    /** The rule behind [heldForWifi], by itself. Playing isn't in it: Play streams on mobile data by design. */
    internal fun waitsForWifi(wifiOnly: Boolean, wifi: Boolean, downloaded: Boolean): Boolean = wifiOnly && !wifi && !downloaded

    /** A download that's under way must stop and wait: the same rule, asked all the way through. */
    fun transferHeld(): Boolean = waitsForWifi(Cast.settings.v.wifiOnly, Connection.wifi, downloaded = false)

    /**
     * What can be downloaded now. With no connection at all, nothing: each try would fail at once and count, so a
     * quarter of an hour without signal would leave every episode in line "failed" for good. The connection coming back
     * starts the queue (Connection.watch).
     */
    fun runnable(lib: Library): List<Episode> =
        if (!Connection.online) emptyList() else queue(lib).filterNot { heldForWifi(it) }

    /** Starts downloading if anything can be, and asks Light for a background job to keep the tool awake meanwhile. */
    fun kick() {
        val lib = Cast.lib
        if (runnable(lib).isEmpty()) {
            // Nothing can run now, but an episode may be waiting out a quiet retry. Its timer was set by the process
            // that put it aside; a process started since has none.
            scheduleNextRetry()
            return
        }
        if (running?.isActive != true) running = Cast.scope.launch {
            busy.value = true
            try {
                while (runnable(lib).isNotEmpty()) runQueue()
            } finally {
                busy.value = false
                scheduleNextRetry()
            }
        }
        Jobs.keepAwake()
    }

    /** Stops an episode's download. */
    fun stop(id: String) {
        if (current.value == id) {
            stopped += id
            currentJob?.cancel()
        }
    }

    /** Runs the queue again once a failed download's quiet retry is due (while the tool's process lives; else the refresh job). */
    private fun retryIn(delayMs: Long) {
        val now = System.currentTimeMillis()
        val soonest = Cast.lib.requested().mapNotNull { it.retryAt?.takeIf { at -> at > now } }.minOrNull()
        val wait = minOf(delayMs, soonest?.let { it - now } ?: delayMs).coerceAtLeast(0L)
        retry?.cancel()
        retry = Cast.scope.launch { delay(wait + 2_000); kick() }
    }

    /** After the queue runs: the soonest retry still waiting gets the timer. */
    private fun scheduleNextRetry() {
        val now = System.currentTimeMillis()
        Cast.lib.requested().mapNotNull { it.retryAt?.takeIf { at -> at > now } }.minOrNull()?.let { retryIn(it - now) }
    }

    /** Downloads until nothing more can be. */
    private suspend fun runQueue() = lock.withLock {
        coroutineScope {
            while (isActive) {
                val next = runnable(Cast.lib).firstOrNull() ?: break
                current.value = next.id
                val job = launch(Dispatchers.Default) { download(next.id) }
                currentJob = job
                job.join()
                currentJob = null
                current.value = null
            }
        }
    }

    private fun setState(id: String, s: DownloadState) {
        // Late progress from a download that was stopped or has finished is ignored.
        if (stopped.contains(id) || current.value != id) return
        Cast.lib.updateEpisode(id) { it.copy(state = s) }
    }

    private suspend fun download(id: String) {
        val lib = Cast.lib
        val job = coroutineContext[Job]!!
        val isStopped = { job.isCancelled || stopped.contains(id) }
        var transfer = false
        try {
            val e = lib.episode(id) ?: return
            // Its show is gone: it's taken out of the queue, which otherwise would pick it again at once, forever.
            if (lib.podcast(e.podcastId) == null) {
                lib.updateEpisode(id) { it.copy(requested = false, state = DownloadState()) }
                return
            }
            if (!e.isDownloaded) {
                setState(id, DownloadState("running", 0.0))
                val ext = e.audioUrl.substringBefore('?').substringAfterLast('.', "mp3").lowercase().takeIf { it.length in 2..4 } ?: "mp3"
                val name = "$id-${System.currentTimeMillis() / 1000}.$ext"
                val start = System.currentTimeMillis()
                var lastUpdate = start
                transfer = true
                withContext(Dispatchers.IO) {
                    Net.download(e.audioUrl, File(lib.episodesDir, name), isStopped, { transferHeld() }) { p ->
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate >= PROGRESS_MS) {
                            lastUpdate = now
                            // Time left, once there's enough progress to judge the pace.
                            val elapsed = (now - start) / 1000.0
                            setState(id, DownloadState("running", p, eta = if (p > 0.02 && elapsed > 10) elapsed * (1 - p) / p else -1.0))
                        }
                    }
                }
                transfer = false
                lib.updateEpisode(id) { it.copy(localFile = name, state = DownloadState("done"), attempts = 0, retryAt = null) }
                // Playing it from the web? Carry on from this copy.
                withContext(Dispatchers.Main) { Cast.player.adoptDownload(id) }
            } else lib.updateEpisode(id) { it.copy(state = DownloadState("done"), attempts = 0, retryAt = null) }
            // Its chapters and transcript, so they're there with no connection too. Never a reason for it to fail.
            val more = runCatching { Extras.read(id) }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
            if (more) withContext(Dispatchers.Main) { Cast.player.refreshSkips(id) }
        } catch (ce: CancellationException) {
            // Stopped by the listener, or the background job ended: then it waits in line again.
            if (!stopped.contains(id)) waitInLine(id)
            throw ce
        } catch (w: WaitForWifi) {
            waitInLine(id)
        } catch (se: StoppedException) {
        } catch (ex: Exception) {
            if (isStopped()) return
            // A download that broke as Wi-Fi went, with Download on Wi-Fi only on, or with the connection gone
            // altogether, isn't this episode's failure: it waits in line, nothing counted. The phone is given a moment
            // to say so, without a cancel cutting that short (the episode would be left looking busy).
            val wifiWent = transfer && withContext(NonCancellable) { lostWifi() }
            when {
                isStopped() -> {}
                wifiWent || !Connection.online -> waitInLine(id)
                else -> {
                    Problems.note("Download", ex)
                    failed(id, ex.message ?: Words.of(S.work_error_something_wrong))
                }
            }
        } finally {
            stopped.remove(id)
        }
    }

    /** Back in line as it was before it was picked: nothing has failed, and the connection coming back starts it by itself. */
    private fun waitInLine(id: String) {
        if (!stopped.contains(id)) Cast.lib.updateEpisode(id) { if (it.requested && !it.state.isDone) it.copy(state = DownloadState("queued")) else it }
    }

    /**
     * After a download broke: whether that was Wi-Fi going, with Download on Wi-Fi only on. The connection usually dies
     * a moment before the phone reports the network gone, so it's asked for a few seconds.
     */
    private suspend fun lostWifi(): Boolean {
        if (!Cast.settings.v.wifiOnly) return false
        repeat(6) {
            if (transferHeld()) return true
            delay(500)
        }
        return transferHeld()
    }

    /** A failed download is tried again quietly, after 1, 3 and 9 minutes; only then does it show as failed. */
    private fun failed(id: String, message: String) {
        val e = Cast.lib.episode(id) ?: return
        if (e.attempts < RETRY_MINUTES.size && e.requested) {
            val wait = RETRY_MINUTES[e.attempts] * 60_000L
            Cast.lib.updateEpisode(id) {
                it.copy(attempts = it.attempts + 1, retryAt = System.currentTimeMillis() + wait, state = DownloadState("queued", message = message))
            }
            retryIn(wait)
        } else setState(id, DownloadState("failed", message = message))
    }

    private val RETRY_MINUTES = longArrayOf(1, 3, 9)
    /** How often a row's "Downloading 40%" moves on. */
    private const val PROGRESS_MS = 2_000L
}
