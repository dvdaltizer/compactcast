package com.slowpixels.compactcast

import com.slowpixels.compactcast.edit.WorkService
import com.slowpixels.compactcast.feeds.Connection
import com.slowpixels.compactcast.model.EditState
import com.slowpixels.compactcast.model.mode
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.Library
import com.slowpixels.compactcast.model.Problems
import com.slowpixels.compactcast.model.Settings
import com.slowpixels.compactcast.model.SnipStore
import com.slowpixels.compactcast.play.PlayerHub
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.LightAudio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

/**
 * CompactCast for the life of the tool's process: the library, settings, player and background work, as the Kompakt's
 * ClearcastApp held them. LightOS can drop and reopen a screen whenever it likes, and a background job can start the
 * process with no screen at all, so everything here is made once, by whichever comes first ([start]).
 */
object Cast {
    /** As in lighttool.toml. */
    const val VERSION = "1.0.0"

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    lateinit var lib: Library
        private set
    lateinit var settings: Settings
        private set
    lateinit var player: PlayerHub
        private set
    lateinit var snips: SnipStore
        private set
    /** The tool's own folder for things it can throw away (pieces of audio on their way to Groq). */
    lateinit var cacheDir: File
        private set

    /** The newest way to the kit (files, connectivity, jobs): a screen's, or a background job's. */
    @Volatile var context: SealedLightContext? = null
        private set

    /** True while a CompactCast screen is on top (the content notice only counts down then). */
    val resumed = MutableStateFlow(false)
    val foreground get() = resumed

    @Volatile private var started = false

    /** Makes everything once, from the first screen or the first background job. */
    @Synchronized fun start(ctx: SealedLightContext) {
        context = ctx
        if (started) return
        val dir = ctx.filesDir
        Problems.install(dir)
        cacheDir = File(dir, "cache").apply { mkdirs() }
        settings = Settings(File(dir, "settings.properties"))
        lib = Library(dir)
        Problems.secrets = { settings.v.let { listOf(it.groqKey, it.geminiKey, it.notionKey, it.readwiseKey) } }
        snips = SnipStore(dir)
        player = PlayerHub()
        lib.explicitHidden = { settings.v.hideExplicit }
        lib.onNewEpisodes = { eps -> autoEdit(eps) }
        // A hidden explicit episode isn't downloaded or edited by itself: it wouldn't be listed anywhere to play.
        lib.onFollowed = { e -> if (!lib.hidesExplicit(e)) Actions.requestEdit(e, quiet = true) }
        lib.onNotWanted = { id -> WorkService.stop(id) }
        started = true
        // Download on Wi-Fi only: what waited on mobile data starts by itself when Wi-Fi comes back. First of all, as
        // this also takes the first reading of the network: anything asked for below (the scripture check can, from
        // another thread) must find it already taken, or it could be picked as if on Wi-Fi (David, Dec 8).
        Connection.watch(ctx.connectivity) { WorkService.kick() }
        // The last episode waits in the small player, paused, as on the Kompakt.
        player.restoreLast()
        Jobs.scheduleRefresh(ctx)
        lib.cleanUp(keep = null)
        // Pieces of audio on their way to Groq that a closed or killed process left behind, about an episode's size
        // each: they go, unless their episode is still waiting and will carry on from them.
        WorkService.sweepPieces()
        scope.launch(Dispatchers.Default) {
            // Christian shows: episodes edited before scripture was found verse by verse are checked again.
            for (p in lib.shows().filter { it.rules.scripture }) Actions.findScripture(p.id)
        }
        // Edits that were waiting or running when the tool closed pick up again.
        scope.launch { WorkService.kick() }
        // Once AI editing or transcription is set up (a key saved), the newest few episodes got as is meanwhile are
        // edited: once per set-up, which is remembered. It used to be done at every start as well, and Light starts the
        // tool's process often, so "only the newest 5" took five more each time (David, Dec 8). The first value is
        // the start's own, when a set-up whose backlog has been taken changes nothing ([WorkService.setUpChanged]).
        scope.launch {
            settings.values.map { WorkService.aiReady() to it.transcriptionReady }
                .distinctUntilChanged().collect { WorkService.setUpChanged(); WorkService.kick() }
        }
        // Download on Wi-Fi only switched off on mobile data: what was waiting starts now.
        scope.launch { settings.values.map { it.wifiOnly }.distinctUntilChanged().drop(1).collect { WorkService.kick() } }
    }

    /** A screen is up: the player gets Light's lock-screen holder from it ([PlayerHub.attach]). */
    fun attach(by: Any, ctx: SealedLightContext, audio: LightAudio) {
        start(ctx)
        com.slowpixels.compactcast.ui.applyPage(settings.v.lightPage)
        player.attach(by, audio)
    }

    /** That window is closing. Playing goes on without it. */
    fun detach(by: Any) {
        if (::player.isInitialized) player.detach(by)
    }

    /** Edits new releases of Auto-edit shows, newest first, while the show is under its My Feed limit. */
    private fun autoEdit(eps: List<Episode>) {
        val week = System.currentTimeMillis() - 7L * 86_400_000
        for (e in eps.sortedByDescending { it.pubDate }) {
            if (e.pubDate < week || lib.hidesExplicit(e)) continue
            val p = lib.podcast(e.podcastId) ?: continue
            if (p.rules.newEpisodes != "autoEdit") continue
            val limit = lib.feedLimit(p, settings.v.feedLimit)
            if (limit >= 0 && lib.inFeed(p.id) >= limit) continue
            // Quietly: from a refresh, a banner per episode covered the list mid-check (David's rule; review 2.5).
            Actions.requestEdit(e, quiet = true)
        }
    }
}

/** Things the screens ask for. */
object Actions {
    private val actionScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    /** Episodes the user explicitly stopped editing/downloading in this session (tapping Play streams without re-queueing them). */
    private val userStopped: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    /** Preview items currently being added via [takeOne], so rapid double-taps don't push duplicate screens. */
    private val takingOnes: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Adds an episode to My Feed: download if needed, then edit. */
    fun requestEdit(e: Episode, quiet: Boolean = false) {
        userStopped.remove(e.id)
        val lib = Cast.lib
        lib.updateEpisode(e.id) {
            // Asking for it again means you want to hear it: back in My Feed even if it was played before.
            it.copy(editRequested = true, dismissed = false, played = false, playedAt = null, state = EditState("queued"), editAttempts = 0, retryAt = null,
                requestedAt = if (it.editRequested && it.requestedAt != null) it.requestedAt else System.currentTimeMillis())
        }
        WorkService.kick()
        if (quiet) return
        // Its place among everything waiting or being edited (the queue already includes the one in progress).
        val place = WorkService.queue(lib).indexOfFirst { it.id == e.id }
        val mode = WorkService.modeNow(e)
        com.slowpixels.compactcast.ui.Feedback.show(
            if (place <= 0 && mode == "asIs") Words.of(S.app_downloading)
            else if (place <= 0 && mode == "chapters") Words.of(S.app_adding_chapters)
            else if (place <= 0 && mode == "transcript") (if (e.isDownloaded) Words.of(S.app_transcribing) else Words.of(S.app_downloading))
            else if (place <= 0) Words.of(S.app_editing)
            else Words.of(S.app_queued_place, com.slowpixels.compactcast.ui.ordinal(place + 1))
        )
    }

    /** Stops a download or edit in progress; downloaded audio is kept. */
    fun stopEditing(e: Episode) {
        userStopped.add(e.id)
        WorkService.stop(e.id)
        Cast.lib.updateEpisode(e.id) { it.copy(editRequested = false, state = if (it.state.isBusy) EditState() else it.state) }
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_stopped))
    }

    /** Done with this episode: delete it and take it out of My Feed. */
    fun removeDownload(e: Episode) {
        WorkService.stop(e.id)
        if (Cast.player.ui.value.episodeId == e.id) Cast.player.stop()
        val lib = Cast.lib
        lib.deleteDownload(e.id)
        lib.updateEpisode(e.id) { it.copy(editRequested = false, dismissed = true, state = EditState()) }
        lib.edit { it.copy(upNext = it.upNext - e.id) }
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_download_removed))
    }

    private val pending = mutableMapOf<Long, () -> Unit>()
    private var nextUndo = 0L

    /** The delete's timer belongs to its visible Undo offer, not a competing background timer. */
    private fun offerUndo(text: String, commit: () -> Unit, restore: () -> Unit) {
        val token = ++nextUndo
        pending[token] = commit
        com.slowpixels.compactcast.ui.Feedback.show(text, UNDO_SECONDS, Words.of(S.common_undo),
            onExpire = { pending.remove(token)?.invoke() }) {
            if (pending.remove(token) != null) restore()
        }
    }

    /** Leaving the activity finishes pending deletes once, as before; queued offers cannot be orphaned. */
    fun commitPending() {
        com.slowpixels.compactcast.ui.Feedback.finishActions()
        val all = pending.values.toList()
        pending.clear()
        all.forEach { it() }
    }

    /**
     * Swipe-to-delete: takes the episode out of the feed at once, but keeps
     * the audio for the few seconds Undo is offered, so an accidental swipe
     * costs nothing.
     */
    fun deleteFromFeed(e: Episode) = deleteMany(setOf(e.id))

    /** Several at once (Select): one Undo puts them all back. */
    fun deleteMany(ids: Set<String>) {
        val lib = Cast.lib
        val eps = ids.mapNotNull { lib.episode(it) }
        if (eps.isEmpty()) return
        val restores = eps.map { hideForDelete(it) }
        offerUndo(com.slowpixels.compactcast.ui.deletedText(eps.size),
            commit = {
                lib.deleteDownloads(eps.filter { lib.episode(it.id)?.dismissed == true }.map { it.id })
                lib.awaitingUndo.removeAll(eps.map { it.id }.toSet())
            }) {
            restores.forEach { it() }
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_restored))
        }
    }

    /** Takes an episode out of the lists for a delete (its audio goes once Undo has gone); returns how to put it back. */
    private fun hideForDelete(e: Episode): () -> Unit {
        val lib = Cast.lib
        val before = lib.episode(e.id) ?: return {}
        val wasBusy = before.state.isBusy
        // Only the one being worked on this moment is stopped now. One that's only waiting keeps the pieces Groq has
        // already heard until the delete is final (the start-up sweep takes them then), so Undo doesn't send them
        // all up again (third pass).
        if (wasBusy && WorkService.current.value == e.id) WorkService.stop(e.id)
        if (Cast.player.ui.value.episodeId == e.id) Cast.player.stop()
        val inUpNext = e.id in lib.data.upNext
        lib.awaitingUndo += e.id
        lib.updateEpisode(e.id) { it.copy(editRequested = false, dismissed = true, state = if (it.state.isBusy) EditState() else it.state) }
        lib.edit { it.copy(upNext = it.upNext - e.id) }
        return {
            lib.awaitingUndo -= e.id
            lib.updateEpisode(e.id) {
                it.copy(editRequested = before.editRequested, dismissed = before.dismissed, requestedAt = before.requestedAt,
                    state = if (wasBusy) EditState("queued") else before.state)
            }
            if (inUpNext) lib.edit { it.copy(upNext = it.upNext + e.id) }
            if (before.editRequested && !before.state.isDone) WorkService.kick()
        }
    }

    /**
     * Unsubscribes (a swipe on Shows, or Unsubscribe in its settings): its downloads and edits are deleted, except
     * episodes downloaded and ready to play, which stay ([com.slowpixels.compactcast.model.Library.unsubscribe]). The show
     * disappears at once; the deleting waits until Undo has gone.
     */
    fun deleteShow(p: com.slowpixels.compactcast.model.Podcast) {
        val lib = Cast.lib
        val ids = lib.episodes(p.id).filterNot { com.slowpixels.compactcast.model.keptAfterUnfollow(it) }.map { it.id }.toSet()
        if (Cast.player.ui.value.episodeId in ids) Cast.player.stop()
        lib.hiddenShows.value = lib.hiddenShows.value + p.id
        WorkService.current.value?.let { if (it in ids) WorkService.stop(it) }
        offerUndo(Words.of(S.app_unsubscribed), commit = {
            lib.unsubscribe(p.id)
            lib.hiddenShows.value = lib.hiddenShows.value - p.id
        }) {
            lib.hiddenShows.value = lib.hiddenShows.value - p.id
            WorkService.kick()
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_kept))
        }
    }

    /** Swipe › Played, with Undo. */
    fun markPlayedFromFeed(e: Episode) = markPlayedMany(setOf(e.id))

    /** Several at once (Select), with one Undo. */
    fun markPlayedMany(ids: Set<String>) {
        val lib = Cast.lib
        val befores = ids.mapNotNull { lib.episode(it) }
        if (befores.isEmpty()) return
        if (Cast.player.ui.value.episodeId in ids) Cast.player.stop()
        lib.markPlayedAll(befores.map { it.id })
        val n = befores.size
        com.slowpixels.compactcast.ui.Feedback.show(if (n == 1) Words.of(S.app_marked_played) else Words.many(P.app_marked_n_played, n, Words.number(n)),
            UNDO_SECONDS, Words.of(S.common_undo)) {
            lib.restoreEpisodes(befores)
            com.slowpixels.compactcast.ui.Feedback.show(if (n == 1) Words.of(S.app_marked_unplayed) else Words.many(P.app_marked_n_unplayed, n, Words.number(n)))
        }
    }

    private const val UNDO_SECONDS = 8L

    /** Whether the refresh button's check of every show is running. */
    val checking = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Checks every show, carrying on if you leave the screen. The icon fades meanwhile; the banner only says what came of it. */
    fun checkForNew() {
        if (checking.value) return
        checking.value = true
        actionScope.launch {
            val checked = Cast.lib.refreshAll()
            checking.value = false
            com.slowpixels.compactcast.ui.Feedback.show(com.slowpixels.compactcast.ui.checkedText(checked, Connection.online))
            WorkService.kick()
        }
    }


    /** The shows whose own page's refresh is running. */
    val checkingShows = kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>())

    /** Checks one show for new episodes, from its page, carrying on if the page is left (as [checkForNew] does). */
    fun checkShow(id: String) {
        if (id in checkingShows.value) return
        checkingShows.value = checkingShows.value + id
        actionScope.launch {
            try {
                val r = runCatching { Cast.lib.refresh(id) }
                com.slowpixels.compactcast.ui.Feedback.show(com.slowpixels.compactcast.ui.checkedText(
                    com.slowpixels.compactcast.model.Library.Checked(r.getOrDefault(0), shows = 1, failed = if (r.isFailure) 1 else 0), Connection.online))
                WorkService.kick()
            } finally {
                checkingShows.value = checkingShows.value - id
            }
        }
    }

    /** A show's feed, for its details page. It's kept for adding the show, so it finishes even if the page is left. */
    fun readFeed(url: String) = actionScope.async(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { com.slowpixels.compactcast.feeds.FeedParser.fetch(url) }.onFailure { Problems.note("Show details", it) }
    }

    /**
     * One episode from a show's details page, without following the show ([Library.addOne]). With [play] it starts
     * streaming immediately and hands its id to [open]; with [get] it's asked for straight away (edited, or downloaded
     * for a show played as is) and comes into My Feed; otherwise its page opens, with nothing done until you choose.
     * Carries on if you leave the page. [read] is the feed the page is reading.
     */
    fun takeOne(feedUrl: String, read: kotlinx.coroutines.Deferred<Result<com.slowpixels.compactcast.feeds.ParsedFeed>>,
                item: com.slowpixels.compactcast.feeds.ParsedItem, get: Boolean = false, play: Boolean = false, open: (String) -> Unit) {
        val key = "$feedUrl\u001F${item.guid.ifBlank { item.audioUrl ?: item.title }}"
        if (!takingOnes.add(key)) return
        actionScope.launch {
            try {
                val feed = read.await().getOrNull()
                if (feed == null) { com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_couldnt_load_feed)); return@launch }
                val e = runCatching { Cast.lib.addOne(feedUrl, feed, item) }.onFailure { Problems.note("One episode", it) }.getOrNull()
                if (e == null) { com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_couldnt_get_episode)); return@launch }
                if (play) {
                    play(e)
                    open(e.id)
                    return@launch
                }
                if (!get) { open(e.id); return@launch }
                requestEdit(e, quiet = true)
                com.slowpixels.compactcast.ui.Feedback.show(when (WorkService.modeNow(e)) {
                    "asIs", "transcript" -> Words.of(S.app_one_downloading)
                    "chapters" -> Words.of(S.app_one_adding_chapters)
                    else -> Words.of(S.app_one_editing)
                })
            } finally {
                takingOnes.remove(key)
            }
        }
    }

    /**
     * Follows a show, carrying on if you leave the screen. [read] is its feed, if its details page is reading it.
     * [rulesOverride], when given, sets the initial rules for a brand-new show instead of auto-applying feed defaults.
     * Gives the show, if that worked, and what to say about it (which the feedback bar has already said).
     */
    fun follow(
        url: String,
        read: kotlinx.coroutines.Deferred<Result<com.slowpixels.compactcast.feeds.ParsedFeed>>? = null,
        rulesOverride: ((com.slowpixels.compactcast.model.ShowRules) -> com.slowpixels.compactcast.model.ShowRules)? = null,
    ) = actionScope.async {
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_adding), 30)
        val show = runCatching { Cast.lib.subscribe(url, known = read?.await()?.getOrNull(), rulesOverride = rulesOverride) }
            .onFailure { Problems.note("Subscribe", it) }
        val said = show.fold({ followed(it) }, { Words.of(S.app_couldnt_subscribe, it.message ?: it.toString().substringBefore(':').substringAfterLast('.')) })
        com.slowpixels.compactcast.ui.Feedback.show(said)
        show.getOrNull() to said
    }

    internal fun followedSentence(newEpisodes: String, mode: String, queuedNewest: Boolean = true): Int =
        if (newEpisodes != "autoEdit" || !queuedNewest) S.light_following
        else when (mode) {
            "asIs" -> S.app_following_downloading
            "chapters" -> S.app_following_adding_chapters
            "transcript" -> S.app_following_transcribing
            else -> S.app_following_editing
        }

    private fun followed(show: com.slowpixels.compactcast.model.Podcast): String {
        // Whole sentences, the show's name and what happens to its newest together, so a language can order them.
        val queuedNewest = Cast.lib.episodes(show.id).any { it.editRequested && it.state.isBusy }
        val mode = WorkService.rulesNow(show.rules, show.language).mode
        return Words.of(followedSentence(show.rules.newEpisodes, mode, queuedNewest), show.title)
    }

    /** Subscribes to every show in an OPML file; carries on if you leave the Add screen. */
    fun importOpml(feeds: List<Pair<String, String>>) {
        actionScope.launch {
            var ok = 0
            for ((i, f) in feeds.withIndex()) {
                com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_importing, Words.number(i + 1), Words.number(feeds.size)), 60)
                if (runCatching { Cast.lib.subscribe(f.second, editNewest = false) }.isSuccess) ok++
            }
            com.slowpixels.compactcast.ui.Feedback.show(Words.many(P.app_imported, feeds.size, Words.number(ok), Words.number(feeds.size)))
        }
    }

    /** The episode whose content notice the player shows (paused) before it first plays. */
    private val noticeGate = com.slowpixels.compactcast.play.NoticeGate()
    val notice = kotlinx.coroutines.flow.MutableStateFlow<com.slowpixels.compactcast.play.NoticeGate.Ticket?>(null)
    fun cancelNotice(id: Long? = null) { noticeGate.cancel(id); notice.value = noticeGate.current }
    fun beginNotice(id: Long): Boolean = Cast.resumed.value && noticeGate.begin(id, android.os.SystemClock.elapsedRealtime())
    /** The tool left the screen during the countdown: it counts from 5 again on return. */
    fun restNotice(id: Long) = noticeGate.rest(id)
    fun noticeSeconds(id: Long) = noticeGate.remaining(id, android.os.SystemClock.elapsedRealtime())
    fun playNotice(id: Long, manual: Boolean): Boolean {
        val hub = Cast.player
        if (hub.playWhenReady) { cancelNotice(id); return false }
        val episode = hub.ui.value.episodeId ?: return false
        val go = noticeGate.consume(id, episode, android.os.SystemClock.elapsedRealtime(), Cast.resumed.value, manual)
        notice.value = noticeGate.current
        if (go) hub.resume()
        return go
    }

    internal fun shouldAutoRequestEdit(e: Episode, wasStoppedByUser: Boolean): Boolean =
        !e.state.isDone && !e.state.isBusy && !e.editRequested && !wasStoppedByUser

    /** [inPlaylist]: started by a playlist's Play, which has just set what follows; anything else ends a playlist. */
    fun play(e: Episode, inPlaylist: Boolean = false) {
        if (!inPlaylist && Cast.lib.data.upNext.isNotEmpty()) Cast.lib.edit { it.copy(upNext = emptyList()) }
        val stoppedByUser = e.id in userStopped
        // No waiting: an episode that isn't edited yet plays at once (from the web if it isn't downloaded) while it
        // downloads and edits in the background; its cuts, chapters and transcript fill in when the edit is done.
        // Respect explicit Stop Editing so pressing Play streams without re-triggering the edit the listener just stopped.
        if (shouldAutoRequestEdit(e, stoppedByUser)) requestEdit(e, quiet = true)
        // Transcript only: playing it asks for its transcript too, after a failure or when it finished before its show
        // switched (that's read off the main thread: a tap mustn't wait for an edit).
        else if (!stoppedByUser && WorkService.modeNow(e) == "transcript" && !e.state.isBusy) {
            if (!e.state.isDone) requestEdit(e, quiet = true)
            else actionScope.launch {
                val (a, own) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Cast.lib.analysis(e.id) to Cast.lib.published(e.id) }
                val now = Cast.lib.episode(e.id)
                // The show's own transcript is enough (1.0.60) unless Clean listening is on now: muting needs ours.
                val needsOurs = a?.transcript.isNullOrEmpty() && (own?.transcript.isNullOrEmpty() || (now != null && isClean(now)))
                if (needsOurs && now != null && now.state.isDone && now.id !in userStopped) requestEdit(now, quiet = true)
            }
        }
        val first = Cast.settings.v.contentNotice && !e.played && e.position < 5 && e.lastPlayedAt == null
        val a = if (first) Cast.lib.analysis(e.id)?.takeIf { it.transcript.isNotEmpty() } else null
        if (a == null) return Cast.player.play(e)
        val t = com.slowpixels.compactcast.model.Profanity.tallyOf(a.transcript)
        if (t.swearCount > 0 || t.godsName > 0 || a.sexual.isNotEmpty()) {
            // Like VidAngel before a film: what's in it, and Clean listening, before you press Play.
            Cast.player.play(e, autoplay = false)
            notice.value = noticeGate.offer(e.id)
        } else {
            Cast.player.play(e)
            com.slowpixels.compactcast.ui.Feedback.show(if (a.contentChecked) Words.of(S.app_clean_episode) else Words.of(S.app_no_swearing))
        }
    }

    fun markPlayed(e: Episode, played: Boolean) {
        Cast.lib.markPlayed(e.id, played)
        com.slowpixels.compactcast.ui.Feedback.show(if (played) Words.of(S.app_marked_played) else Words.of(S.app_marked_unplayed))
    }

    fun setCut(episodeId: String, segmentId: String, cut: Boolean) {
        val lib = Cast.lib
        val a = lib.analysis(episodeId) ?: return
        val updated = a.copy(segments = a.segments.map { if (it.id == segmentId) it.copy(userChoice = cut) else it })
        lib.saveAnalysis(updated)
        retally(episodeId, updated)
        Cast.player.refreshSkips(episodeId)
    }

    /** Keeps the row's "Saves N min" and cut count in step with the switches. */
    private fun retally(episodeId: String, a: com.slowpixels.compactcast.model.Analysis) {
        val lib = Cast.lib
        val rules = lib.episode(episodeId)?.let { lib.podcast(it.podcastId)?.rules } ?: return
        lib.updateEpisode(episodeId) { e ->
            if (!e.state.isDone) e else {
                val cuts = a.segments.filter { it.isSkipped(rules) }
                e.copy(state = e.state.copy(cuts = cuts.size, savedSeconds = cuts.sumOf { it.duration }))
            }
        }
    }

    /**
     * Snip this moment: with a transcript, the snip editor opens on the lines
     * around now to choose exactly what to keep. Without one, the last 30
     * seconds are saved straight away.
     */
    fun snip(edit: (episodeId: String, at: Double) -> Unit) {
        val ui = Cast.player.ui.value
        val e = ui.episodeId?.let { Cast.lib.episode(it) } ?: return
        val now = Cast.player.position()
        if (Cast.lib.analysis(e.id)?.transcript?.isNotEmpty() == true) { edit(e.id, now); return }
        saveSnip(e.id, maxOf(0.0, now - 30), now, "", null)
    }

    /**
     * Saves a snip (or changes [existing]): the words, then a title and summary
     * from the AI, then on to the connected tools.
     */
    fun saveSnip(episodeId: String, start: Double, end: Double, words: String, existing: String?) {
        val e = Cast.lib.episode(episodeId) ?: return
        val p = Cast.lib.podcast(e.podcastId)
        val quote = if (isClean(e)) com.slowpixels.compactcast.model.Profanity.censor(words, Cast.settings.v.muteGodsName) else words
        val old = existing?.let { id -> Cast.snips.all.value.firstOrNull { it.id == id } }
        val s = old?.copy(start = start, end = end, quote = quote)
            ?: com.slowpixels.compactcast.model.Snip(episodeId = e.id, showTitle = p?.title ?: "", episodeTitle = e.title,
                start = start, end = end, quote = quote, title = com.slowpixels.compactcast.edit.SnipWriter.fallbackTitle(quote))
        if (old != null) Cast.snips.update(old.id) { s } else Cast.snips.add(s)
        // Say where it went: the Snips tab, or the player's More menu when that tab is off.
        com.slowpixels.compactcast.ui.Feedback.show(if (old != null) Words.of(S.snips_changed)
            else if (Cast.settings.v.snipsTab) Words.of(S.snips_snipped_tab) else Words.of(S.snips_snipped_more))
        actionScope.launch {
            val (title, summary) = com.slowpixels.compactcast.edit.SnipWriter.write(quote, s.showTitle, s.episodeTitle)
            Cast.snips.update(s.id) { it.copy(title = title, summary = summary) }
        }
    }

    /** Plays a snip from its start. False when its episode isn't downloaded any more. */
    fun playSnip(s: com.slowpixels.compactcast.model.Snip): Boolean {
        val hub = Cast.player
        val e = Cast.lib.episode(s.episodeId)
        if (e == null || !e.isDownloaded) { com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.snips_not_downloaded)); return false }
        if (hub.ui.value.episodeId != e.id) hub.play(e)
        hub.seek(s.start)
        if (!hub.isPlaying) hub.toggle()
        return true
    }

    /** Deletes a snip, with Undo. */
    fun deleteSnip(s: com.slowpixels.compactcast.model.Snip) {
        val at = Cast.snips.all.value.indexOfFirst { it.id == s.id }
        Cast.snips.remove(s.id)
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.snips_deleted), UNDO_SECONDS, Words.of(S.common_undo)) { Cast.snips.restore(s, at) }
    }

    /** Clean listening on or off, for whatever is playing too. */
    /** Whether an episode plays clean: its own choice, else its show's, else the setting in Settings. */
    fun isClean(e: com.slowpixels.compactcast.model.Episode) = e.cleanListening ?: isShowClean(e.podcastId)

    /** Whether a show plays clean: its own choice, else the setting in Settings. */
    fun isShowClean(podcastId: String) = Cast.lib.podcast(podcastId)?.rules?.cleanListening ?: Cast.settings.v.cleanListening

    /** Clean listening for one episode (the player's switch). Matching its show again makes it follow the show. */
    fun setCleanListening(episodeId: String, on: Boolean) {
        val e = Cast.lib.episode(episodeId) ?: return
        val follows = on == isShowClean(e.podcastId)
        Cast.lib.updateEpisode(episodeId) { it.copy(cleanListening = if (follows) null else on) }
        Cast.player.refreshSkips(episodeId)
    }

    /** Clean listening for a whole show (show settings). Matching Settings again makes it follow Settings. */
    fun setShowCleanListening(podcastId: String, on: Boolean) {
        Cast.lib.updateRules(podcastId) { it.copy(cleanListening = if (on == Cast.settings.v.cleanListening) null else on) }
        Cast.player.ui.value.episodeId?.let { Cast.player.refreshSkips(it) }
    }

    fun setCleanListening(on: Boolean) {
        Cast.settings.update { it.copy(cleanListening = on) }
        Cast.player.ui.value.episodeId?.let { Cast.player.refreshSkips(it) }
        com.slowpixels.compactcast.ui.Feedback.show(if (on) Words.of(S.app_clean_listening_on) else Words.of(S.app_clean_listening_off))
    }

    /**
     * Christian shows: downloaded episodes without verse-by-verse scripture are
     * edited again to find it (transcribed first if they never were).
     */
    fun findScripture(podcastId: String) {
        val lib = Cast.lib
        for (e in lib.episodes(podcastId)) {
            if (!e.isDownloaded || e.played || e.state.isBusy || e.state.kind == "failed") continue
            if ((lib.analysis(e.id)?.scriptureVersion ?: 0) < com.slowpixels.compactcast.model.Scripture.VERSION) requestEdit(e, quiet = true)
        }
    }

    /** Stops cutting one stretch (it plays after all), with Undo. */
    fun removeCut(episodeId: String, segmentId: String, label: String) {
        val before = Cast.lib.analysis(episodeId)?.segments?.firstOrNull { it.id == segmentId } ?: run {
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_cut_cant_remove))
            return
        }
        setCut(episodeId, segmentId, false)
        com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_wont_cut, label), UNDO_SECONDS, Words.of(S.common_undo)) {
            val a = Cast.lib.analysis(episodeId) ?: return@show
            val restored = a.copy(segments = a.segments.map { if (it.id == segmentId) it.copy(userChoice = before.userChoice) else it })
            Cast.lib.saveAnalysis(restored)
            retally(episodeId, restored) // the count and time saved come back too (review 8.6)
            Cast.player.refreshSkips(episodeId)
            com.slowpixels.compactcast.ui.Feedback.show(Words.of(S.app_cut_again))
        }
    }

    /** Switches every chapter you turned off back on. */
    fun enableAllChapters(episodeId: String) {
        val a = Cast.lib.analysis(episodeId) ?: return
        for (start in a.disabledChapterStarts) setChapterEnabled(episodeId, start, true)
    }

    fun setChapterEnabled(episodeId: String, start: Double, enabled: Boolean) {
        val lib = Cast.lib
        val a = lib.analysis(episodeId) ?: return
        // The tick changes at once; the cuts, the file and what the show learns follow once the taps stop.
        val off = a.disabledChapterStarts.filter { kotlin.math.abs(it - start) >= 0.5 } + if (enabled) emptyList() else listOf(start)
        lib.saveAnalysis(a.copy(disabledChapterStarts = off))
        val hub = Cast.player
        val chapters = if (hub.ui.value.episodeId == episodeId) hub.ui.value.chapters else lib.episode(episodeId)?.let(hub::chaptersFor).orEmpty()
        chapters.firstOrNull { kotlin.math.abs(it.start - start) < 0.5 }
            ?.let { Learn.chapterSoon(episodeId, it.title, enabled) }
        hub.refreshSkipsSoon(episodeId)
    }
}
