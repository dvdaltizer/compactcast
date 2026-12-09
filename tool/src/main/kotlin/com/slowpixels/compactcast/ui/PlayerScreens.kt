package com.slowpixels.compactcast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.model.Analysis
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.Profanity
import com.slowpixels.compactcast.play.PlayerHub
import com.slowpixels.compactcast.play.Skip
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

// region Shared

fun speedText(s: Float): String = String.format(Locale.US, "%.2f", s).trimEnd('0').trimEnd('.') + "×"

private fun sleepShort(ui: PlayerHub.Ui): String? = when {
    ui.sleepAt != null -> maxOf(1, kotlin.math.ceil((ui.sleepLeftMs() ?: 0L) / 60_000.0).toInt())
        .let { m -> Words.many(P.player_sleep_short_minutes, m, Words.number(m)) }
    ui.sleepChapterEnd != null -> Words.of(S.player_sleep_short_chapter)
    ui.sleepEndOfEpisode -> Words.of(S.player_sleep_short_episode)
    else -> null
}

/** Position and length on one line. Hours show on both when the episode is an hour or longer. */
internal fun episodePlace(t: Double, duration: Double): String {
    if (duration < 3600.0) return Clock.format(t)
    val s = t.toLong().coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
}

/** A speaker as the transcript shows them: their name, or "Speaker 2" while they have none. */
internal fun speakerLabel(s: com.slowpixels.compactcast.model.Speaker): String =
    s.name.ifBlank { Words.of(S.player_speaker_number, Words.number(s.id)) }

/**
 * Holds a just-committed seek destination across the frame between releasing a drag (`drag = null` / `scrub = null`)
 * and `ui.collectAsState()` + [rememberSmoothPosition] delivering the new playback spot, preventing any 1-frame flash
 * back to the pre-seek position.
 */
data class SeekPin(
    val target: Double,
    val expectedVersion: Long,
    val committedAtMs: Long,
) {
    fun isActive(
        uiSeekVersion: Long,
        now: Double,
        nowMs: Long,
        toleranceSeconds: Double = TOLERANCE_SECONDS,
        timeoutMs: Long = TIMEOUT_MS,
    ): Boolean {
        val elapsed = nowMs - committedAtMs
        if (elapsed < 0L || elapsed >= timeoutMs) return false
        if (uiSeekVersion > expectedVersion) return false
        if (uiSeekVersion < expectedVersion) return true
        return kotlin.math.abs(now - target) >= toleranceSeconds
    }

    companion object {
        const val TOLERANCE_SECONDS = 0.75
        const val TIMEOUT_MS = 500L
    }
}

internal fun resolvePosition(now: Double, uiSeekVersion: Long, pin: SeekPin?, nowMs: Long): Double =
    if (pin != null && pin.isActive(uiSeekVersion, now, nowMs)) pin.target else now

/** Maps a pointer x-coordinate inside a container to a `0..1` fraction across a bar spanning `[barLeft, barLeft + barWidth]`. */
internal fun scrubFraction(x: Float, barLeft: Float, barWidth: Float): Float =
    ((x - barLeft) / maxOf(barWidth, 1f)).coerceIn(0f, 1f)

/**
 * Where playback is, read from the player every frame while it plays (the Light Phone's screen isn't E Ink: the
 * timeline and the chapter's fill move evenly), and not at all while paused or off screen. Updates synchronously on
 * seeks, skips, and play/pause changes so a scrubber release never flashes a stale frame waiting for an effect.
 */
@Composable
fun rememberSmoothPosition(ui: PlayerHub.Ui, everyMs: Long = 250L): State<Double> {
    val ticked = remember { mutableDoubleStateOf(ui.position) }
    val tickKey = remember { mutableStateOf<Triple<String?, Boolean, Long>?>(null) }
    val currentKey = Triple(ui.episodeId, ui.playing, ui.seekVersion)
    val latestKey by rememberUpdatedState(currentKey)
    LaunchedEffect(ui.playing, ui.episodeId) {
        if (!ui.playing) {
            ticked.doubleValue = ui.position
            tickKey.value = latestKey
            return@LaunchedEffect
        }
        ticked.doubleValue = Cast.player.position()
        tickKey.value = latestKey
        while (true) {
            withFrameMillis { }
            ticked.doubleValue = Cast.player.position()
            tickKey.value = latestKey
            // Four times a second by default (David, Dec 8: thirty redrew whole screens for nothing; on a long chapter the
            // bar moves a pixel every few seconds). The transcript asks for ten, for its words lighting up one by one.
            delay(everyMs)
        }
    }
    val displayed = when {
        !ui.playing -> ui.position
        tickKey.value == currentKey -> ticked.doubleValue
        else -> Cast.player.position()
    }
    return rememberUpdatedState(displayed)
}

/** The episode's edit, read off the main thread when it isn't in memory yet. */
@Composable
fun rememberShown(e: Episode): Analysis? {
    val version by Cast.lib.analysisVersion.collectAsState()
    val a by produceState(Cast.lib.shownIfLoaded(e.id), e.id, version, e.localFile) {
        value = withContext(Dispatchers.IO) { Cast.lib.shown(e.id) }
    }
    return a
}

private data class TimelineDrag(val start: Double, val end: Double, val fraction: Float)

/**
 * The chapter's timeline, in Light's lines: a thin track, the part heard thick on it, and each cut a gap with a short
 * mark over it. A tap goes there; a drag follows the finger and goes where it's let go.
 */
@Composable
fun Timeline(
    ui: PlayerHub.Ui,
    now: Double,
    modifier: Modifier = Modifier,
    onSeekCommitted: (SeekPin) -> Unit = {},
) {
    val hub = Cast.player
    var drag by remember { mutableStateOf<TimelineDrag?>(null) }
    var localPin by remember { mutableStateOf<SeekPin?>(null) }
    LaunchedEffect(ui.episodeId) {
        drag = null
        localPin = null
    }
    val effectiveNow = resolvePosition(now, ui.seekVersion, localPin, System.nanoTime() / 1_000_000L)
    LaunchedEffect(localPin) {
        val pin = localPin ?: return@LaunchedEffect
        delay((SeekPin.TIMEOUT_MS - (System.nanoTime() / 1_000_000L - pin.committedAtMs)).coerceAtLeast(0L))
        if (localPin == pin) localPin = null
    }
    val ci = ui.chapters.indexOfLast { it.start <= effectiveNow + 0.5 }.takeIf { it >= 0 }
    val (naturalStart, naturalEnd) = if (ci != null) ui.chapterRange(ci) else 0.0 to maxOf(ui.duration, 1.0)
    val activeDrag = drag
    val start = activeDrag?.start ?: naturalStart
    val end = activeDrag?.end ?: naturalEnd
    val length = maxOf(end - start, 1.0)
    val frac = activeDrag?.fraction ?: ((effectiveNow - start) / length).toFloat().coerceIn(0f, 1f)
    val latestNaturalRange by rememberUpdatedState(naturalStart to naturalEnd)
    val latestOnCommit by rememberUpdatedState(onSeekCommitted)
    val colors = LightThemeTokens.colors
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(3f.gridUnitsAsDp()).semantics { contentDescription = Words.of(S.light_timeline) }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val (dragStart, dragEnd) = latestNaturalRange
                    fun at(x: Float) = scrubFraction(x, 0f, size.width.toFloat())
                    var lastFrac = at(down.position.x)
                    localPin = null
                    drag = TimelineDrag(dragStart, dragEnd, lastFrac)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            lastFrac = at(change.position.x)
                            change.consume()
                            if (!change.pressed) {
                                hub.seek(chapterSeekTime(dragStart, dragEnd, lastFrac))
                                val pin = SeekPin(
                                    target = hub.position(),
                                    expectedVersion = hub.ui.value.seekVersion,
                                    committedAtMs = System.nanoTime() / 1_000_000L,
                                )
                                localPin = pin
                                latestOnCommit(pin)
                                break
                            }
                            drag = TimelineDrag(dragStart, dragEnd, lastFrac)
                        }
                    } finally {
                        drag = null
                    }
                }
            }, contentAlignment = Alignment.Center) {
            // The Kompakt's bar: a rounded outline, solid ink for what's played, slanted lines where a cut is skipped.
            Canvas(Modifier.fillMaxWidth().height(1.1f.gridUnitsAsDp())) {
                val h = size.height
                val r = androidx.compose.ui.geometry.CornerRadius(h / 2, h / 2)
                val bar = androidx.compose.ui.graphics.Path().apply {
                    addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, h, r))
                }
                clipPath(bar) {
                    drawRect(colors.content, Offset.Zero, Size(size.width * frac, h))
                    for (k in ui.skips) {
                        val a0 = ((k.start - start) / length).toFloat()
                        val a1 = ((k.end - start) / length).toFloat()
                        if (a1 <= 0f || a0 >= 1f) continue
                        val x0 = a0.coerceIn(0f, 1f) * size.width
                        val x1 = maxOf(a1.coerceIn(0f, 1f) * size.width, x0 + 8f)
                        drawRect(colors.background, Offset(x0, 0f), Size(x1 - x0, h))
                        hatch(x0, 0f, x1 - x0, h, colors.content)
                    }
                }
                drawRoundRect(colors.content, Offset(1.5f, 1.5f), Size(size.width - 3f, h - 3f), r,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(3f))
            }
        }
        val at = if (activeDrag != null) chapterSeekTime(start, end, frac) else effectiveNow
        Row(Modifier.fillMaxWidth()) {
            LightText(Clock.format(maxOf(0.0, at - start)), LightTextVariant.Fine)
            val place = episodePlace(at, ui.duration)
            LightText(if (ci != null && Cast.settings.v.showEpisodeTime) "$place / ${episodePlace(ui.duration, ui.duration)}" else "",
                LightTextVariant.Fine, Modifier.weight(1f), align = TextAlign.Center, lighten = true, maxLines = 1)
            LightText("−" + Clock.format(maxOf(0.0, end - at)), LightTextVariant.Fine)
        }
    }
}

/** "Skipped sponsor · 1:20", with PLAY ANYWAY. */
@Composable
fun SkippedLine(ui: PlayerHub.Ui) {
    Box(Modifier.fillMaxWidth().height(2.0f.gridUnitsAsDp()), contentAlignment = Alignment.Center) {
        val text = ui.lastSkip ?: return@Box
        Row(verticalAlignment = Alignment.CenterVertically) {
            LightText(text, LightTextVariant.Detail, Modifier.weight(1f, fill = false), lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ui.lastSkipId?.let { id ->
                Spacer(Modifier.width(0.6f.gridUnitsAsDp()))
                ActionPill(Words.of(S.player_play_anyway), compact = true) { Cast.player.playCut(id) }
            }
        }
    }
}

/** Back, iconic solid circular Play/Pause, ahead: tactile focal controls with skip seconds under each side. */
@Composable
fun Transport(ui: PlayerHub.Ui, big: Boolean) {
    val hub = Cast.player
    val settings by Cast.settings.values.collectAsState()
    val back = Words.many(P.player_back_seconds, settings.skipBack, Words.number(settings.skipBack))
    val forward = Words.many(P.player_forward_seconds, settings.skipForward, Words.number(settings.skipForward))
    Row(Modifier.fillMaxWidth().padding(horizontal = 2f.gridUnitsAsDp()), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Skip(LightIcons.REWIND, settings.skipBack, back) { hub.skipBy(-settings.skipBack) }
        CirclePlayButton(
            playing = ui.playing,
            label = Words.of(if (ui.playing) S.common_pause else S.common_play),
            modifier = Modifier.size((if (big) 5f else 4f).gridUnitsAsDp()),
            filled = true,
            diameter = (if (big) 4.35f else 3.5f).gridUnitsAsDp(),
        ) { hub.toggle() }
        Skip(LightIcons.FAST_FORWARD, settings.skipForward, forward) { hub.skipBy(settings.skipForward) }
    }
}

@Composable
private fun Skip(icon: com.thelightphone.sdk.ui.LightIconConfiguration, seconds: Int, label: String, onClick: () -> Unit) {
    Column(Modifier.size(5f.gridUnitsAsDp()).lightClickable(onClick = onClick).semantics(mergeDescendants = true) { contentDescription = label; role = Role.Button },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        com.thelightphone.sdk.ui.LightIcon(icon, size = 2.4f, contentDescription = null)
        LightText(seconds.toString(), LightTextVariant.Detail)
    }
}

/** The transport at the foot of Chapters and Transcript, matching Light's bar with skip seconds always shown. */
@Composable
fun TransportBar(ui: PlayerHub.Ui) {
    // Light's own bar, as LightOS's players have it: back, play or pause, ahead.
    val hub = Cast.player
    val settings by Cast.settings.values.collectAsState()
    LightBottomBar(listOf(
        LightBarButton.LightIcon(LightIcons.REWIND, onClick = { hub.skipBy(-settings.skipBack) },
            contentDescription = Words.many(P.player_back_seconds, settings.skipBack, Words.number(settings.skipBack))),
        LightBarButton.LightIcon(if (ui.playing) LightIcons.PAUSE else LightIcons.PLAY, onClick = { hub.toggle() },
            contentDescription = Words.of(if (ui.playing) S.common_pause else S.common_play)),
        LightBarButton.LightIcon(LightIcons.FAST_FORWARD, onClick = { hub.skipBy(settings.skipForward) },
            contentDescription = Words.many(P.player_forward_seconds, settings.skipForward, Words.number(settings.skipForward))),
    ))
}

// endregion

/**
 * Now Playing: the show's picture (in greys) or its name and title in large type, the chapter playing with its
 * timeline, and the three keys. Chapters beside the chapter's name; Audio, Transcript and Sleep along the foot,
 * Light's way (icons at the sides, one word between); More at the top right.
 */
class PlayerScreen(sealed: SealedLightActivity) : Page(sealed) {
    private var stateEpisodeId: String? = null
    private var hold by mutableStateOf<Pair<Int, Int>?>(null)
    private var readerHold by mutableStateOf<Pair<Int, Int>?>(null)
    private var closedUntil by mutableDoubleStateOf(-1.0)

    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@PlayerScreen) { goBack() }; return }
        if (stateEpisodeId != e.id) {
            stateEpisodeId = e.id
            hold = null
            readerHold = null
            closedUntil = -1.0
        }
        val p = data.podcasts.firstOrNull { it.id == e.podcastId }
        val settings by Cast.settings.values.collectAsState()
        val analysis = rememberShown(e)
        val notice by Actions.notice.collectAsState()
        LaunchedEffect(this@PlayerScreen, notice?.id) { notice?.takeIf { it.episode == e.id }?.let { t -> open { NoticeScreen(it, t) } } }
        val rawNow by rememberSmoothPosition(ui)
        var seekPin by remember { mutableStateOf<SeekPin?>(null) }
        LaunchedEffect(ui.episodeId) { seekPin = null }
        val now = resolvePosition(rawNow, ui.seekVersion, seekPin, System.nanoTime() / 1_000_000L)
        // The pin only matters until the player catches up (resolvePosition already ignores it then): it's let go at
        // its timeout, by one wait, not by an effect started again on every tick of the clock.
        LaunchedEffect(seekPin) {
            val pin = seekPin ?: return@LaunchedEffect
            delay((SeekPin.TIMEOUT_MS - (System.nanoTime() / 1_000_000L - pin.committedAtMs)).coerceAtLeast(0L))
            if (seekPin == pin) seekPin = null
        }
        val refs = remember(analysis, p?.rules?.scripture) {
            if (p?.rules?.scripture == true) analysis?.scripture.orEmpty() else emptyList()
        }
        val passages = remember(refs) {
            com.slowpixels.compactcast.model.Scripture.passages(refs)
        }
        val fullPage = p?.rules?.scriptureMode == true
        val scriptureState = activeScriptureState(
            refs = refs,
            passages = passages,
            position = now,
            fullPage = fullPage,
            hold = hold,
            readerHold = readerHold,
            closedUntil = closedUntil,
        )
        fun setFullPage(on: Boolean) {
            val show = p ?: return
            Cast.lib.updateRules(show.id) { it.copy(scriptureMode = on) }
            val (nextHold, nextReaderHold) = convertHoldForMode(on, passages, hold, readerHold)
            hold = nextHold
            readerHold = nextReaderHold
            Feedback.show(Words.of(if (on) S.player_scripture_mode_on else S.player_scripture_mode_off), 3)
        }
        fun closeScripture() {
            hold = null
            readerHold = null
            closedUntil = passageEnd(passages, now)
        }
        fun followAgain() {
            hold = null
            readerHold = null
            closedUntil = -1.0
        }
        val onScripturePick: (Int, Boolean) -> Unit = { k, play ->
            val ps = passages.getOrNull(k)
            if (ps != null) {
                if (play) {
                    followAgain()
                    hub.seek(ps.start)
                    if (!hub.isPlaying) hub.toggle()
                } else {
                    if (fullPage) {
                        readerHold = k to 0
                        hold = null
                    } else {
                        hold = ps.first to 0
                        readerHold = null
                    }
                    closedUntil = -1.0
                }
            }
        }
        val readerIdx = scriptureState.readerPassageIndex
        if (readerIdx != null && readerIdx in passages.indices) {
            ScriptureReader(
                refs = refs,
                passages = passages,
                lines = analysis?.transcript.orEmpty(),
                index = readerIdx,
                ui = ui,
                now = now,
                heldPage = scriptureState.readerHeldPage,
                canFollow = scriptureState.canFollow,
                onHold = { k, page -> readerHold = k to page },
                onFollow = { followAgain() },
                onCollapse = { setFullPage(false) },
                onClose = { closeScripture() },
                onList = { open { ScriptureScreen(it, onScripturePick) } },
                onFoot = { ownFoot() },
                modifier = Modifier.fillMaxSize(),
            )
            return
        }
        LightTopBar(
            leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = { goBack() }, contentDescription = Words.of(S.common_back)),
            center = LightTopBarCenter.TwoLineDetail((p?.let { shortShowName(it.title) } ?: "").uppercase(), e.title, onClick = p?.takeIf { it.followed }?.let { { open { ShowScreen(it, p.id) } } }),
            rightButton = LightBarButton.LightIcon(LightIcons.ELLIPSES, onClick = { open { MoreScreen(it, onScripturePick) } }, contentDescription = Words.of(S.player_more_options)),
            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
        )
        val cardIdx = scriptureState.cardRefIndex
        val showingCard = cardIdx != null && cardIdx in refs.indices
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(
                horizontal = (if (showingCard) 1.0f else 1.5f).gridUnitsAsDp(),
                vertical = (if (showingCard) 0.1f else 0.25f).gridUnitsAsDp(),
            ),
            contentAlignment = Alignment.Center,
        ) {
            if (showingCard) {
                ScriptureCard(
                    refs = refs,
                    index = cardIdx,
                    now = now,
                    heldPage = scriptureState.cardHeldPage,
                    canFollow = scriptureState.canFollow,
                    onHold = { i, page -> hold = i to page },
                    onFollow = { followAgain() },
                    onClose = { closeScripture() },
                    onExpand = { setFullPage(true) },
                    onList = { open { ScriptureScreen(it, onScripturePick) } },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                if (settings.playerArt) Artwork(e.artworkUrl ?: p?.artworkUrl, Modifier.fillMaxSize().aspectRatio(1f, matchHeightConstraintsFirst = true), corner = 8.dp)
                else Column(Modifier.padding(vertical = 2.4f.gridUnitsAsDp()), horizontalAlignment = Alignment.CenterHorizontally) {
                    LightText((p?.title ?: "").uppercase(), LightTextVariant.Detail, lighten = true, align = TextAlign.Center)
                    LightText(e.title, LightTextVariant.Heading, align = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis)
                }
                if (passages.isNotEmpty()) ActionPill(
                    Words.of(S.player_show_scripture),
                    modifier = Modifier.align(Alignment.TopStart).padding(0.4f.gridUnitsAsDp()),
                    compact = true,
                ) {
                    if (scriptureState.closedNow) closedUntil = -1.0
                    else open { ScriptureScreen(it, onScripturePick) }
                }
            }
            hub.skippableIntro(now)?.let { intro ->
                ActionPill(
                    Words.of(when (intro.kind) { "themeSong" -> S.player_skip_theme; "outro" -> S.player_skip_outro; else -> S.player_skip_intro }),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(0.4f.gridUnitsAsDp()),
                    filled = true,
                    compact = true,
                ) { hub.seek(intro.end) }
            }
        }
        Spacer(Modifier.height(0.35f.gridUnitsAsDp()))
        Column(Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
            val ci = ui.chapters.indexOfLast { it.start <= now + 0.5 }.takeIf { it >= 0 }
            val colors = LightThemeTokens.colors
            if (ui.chapters.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(LightIcons.LIST, Words.of(S.player_chapters), Modifier.size(MinTouch), size = 1.7f) { open { ChaptersScreen(it) } }
                    Box(
                        Modifier.weight(1f)
                            .clip(CircleShape)
                            .border(1.dp, colors.content.copy(alpha = 0.32f), CircleShape)
                            .lightClickable { open { ChaptersScreen(it) } }
                            .semantics { role = Role.Button }
                            .padding(horizontal = 0.8f.gridUnitsAsDp(), vertical = 0.28f.gridUnitsAsDp()),
                        contentAlignment = Alignment.Center,
                    ) {
                        val chapterLabel = if (ci != null) "${ci + 1}/${ui.chapters.size} · ${ui.chapters[ci].title}" else Words.of(S.player_chapters)
                        LightText(
                            chapterLabel.uppercase(),
                            LightTextVariant.Detail,
                            align = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (ci == null || ci < ui.chapters.lastIndex)
                        IconButton(LightIcons.ARROW_RIGHT, Words.of(S.player_next_chapter), Modifier.size(MinTouch), size = 1.7f) { hub.nextChapter() }
                    else Spacer(Modifier.size(MinTouch))
                }
            }
            Timeline(ui, now, onSeekCommitted = { seekPin = it })
            when {
                ui.lastSkip != null -> SkippedLine(ui)
                ui.sleepOn -> Box(Modifier.fillMaxWidth().height(2.0f.gridUnitsAsDp()), contentAlignment = Alignment.Center) {
                    LightText((Words.of(S.player_sleep_label) + " · " + sleepShort(ui)).uppercase(), LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                else -> Spacer(Modifier.height((if (showingCard) 0.45f else 2.0f).gridUnitsAsDp()))
            }
        }
        Transport(ui, big = true)
        Spacer(Modifier.height(0.25f.gridUnitsAsDp()))
        Band()
        ownFoot()
        LightBottomBar(listOf(
            LightBarButton.LightIcon(LightIcons.SPEAKER, onClick = { open { AudioScreen(it) } },
                contentDescription = Words.of(S.player_audio_settings) + ", " + Words.of(S.player_speed_value, speedText(ui.speed))),
            LightBarButton.Text(Words.of(S.player_transcript).uppercase(), onClick = { open { TranscriptScreen(it) } }),
            LightBarButton.LightIcon(LightIcons.ALARM, onClick = { open { SleepScreen(it) } },
                contentDescription = Words.of(S.player_sleep_timer) + (sleepShort(ui)?.let { ", $it" } ?: "")),
        ))
    }
}

/** Maps a horizontal slide fraction (`0..1`) across a chapter (`[start, end]`) to its seek target in seconds. */
internal fun chapterSeekTime(start: Double, end: Double, fraction: Float): Double {
    val span = maxOf(0.0, end - start)
    // A slide let go at the very end lands a moment before it, in this chapter, not at the next one's start.
    return minOf(start + span * fraction.coerceIn(0f, 1f), maxOf(start, end - CHAPTER_END_MARGIN))
}

/** How far before a chapter's end a scrub let go at its end lands. */
internal const val CHAPTER_END_MARGIN = 1.0

/**
 * A chapter's own Kompakt-style progress and scrub bar: rounded outline, solid ink for what's played (or where your
 * finger is sliding), and slanted hatching for any skipped cuts inside that chapter.
 */
@Composable
private fun ChapterBar(
    frac: Float,
    start: Double,
    end: Double,
    skips: List<Skip>,
    scrubbing: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LightThemeTokens.colors
    val len = maxOf(1.0, end - start)
    val clamped = frac.coerceIn(0f, 1f)
    Canvas(modifier.fillMaxWidth().height((if (scrubbing) 1.05f else 0.7f).gridUnitsAsDp())) {
        val h = size.height
        val r = androidx.compose.ui.geometry.CornerRadius(h / 2, h / 2)
        val bar = androidx.compose.ui.graphics.Path().apply {
            addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, h, r))
        }
        clipPath(bar) {
            drawRect(colors.content, Offset.Zero, Size(size.width * clamped, h))
            for (k in skips) {
                val a0 = ((k.start - start) / len).toFloat()
                val a1 = ((k.end - start) / len).toFloat()
                if (a1 <= 0f || a0 >= 1f) continue
                val x0 = a0.coerceIn(0f, 1f) * size.width
                val x1 = maxOf(a1.coerceIn(0f, 1f) * size.width, x0 + 6f)
                drawRect(colors.background, Offset(x0, 0f), Size(x1 - x0, h))
                hatch(x0, 0f, x1 - x0, h, colors.content, gap = 9f, stroke = 2f)
            }
        }
        drawRoundRect(colors.content, Offset(1.25f, 1.25f), Size(size.width - 2.5f, h - 2.5f), r,
            style = androidx.compose.ui.graphics.drawscope.Stroke(2.5f))
    }
}

/**
 * A chapter's skipped cuts drawn along the foot of a non-active chapter row (the Kompakt & iPhone's `CutStrip`),
 * positioned at the exact fraction of the chapter where each cut sits.
 */
@Composable
private fun CutStrip(start: Double, end: Double, skips: List<Skip>, modifier: Modifier = Modifier) {
    val inside = skips.filter { it.end > start && it.start < end }
    if (inside.isEmpty()) return
    val ink = LightThemeTokens.colors.content
    val bg = LightThemeTokens.colors.background
    val span = maxOf(0.1, end - start)
    Canvas(modifier.fillMaxWidth().height(7.dp)) {
        val minW = 9.dp.toPx()
        for (k in inside) {
            var x0 = (((maxOf(k.start, start) - start) / span) * size.width).toFloat()
            var x1 = (((minOf(k.end, end) - start) / span) * size.width).toFloat()
            if (x1 - x0 < minW) {
                val m = (x0 + x1) / 2f
                x0 = maxOf(0f, m - minW / 2f)
                x1 = minOf(size.width, x0 + minW)
            }
            drawRect(bg, Offset(x0, 0f), Size(x1 - x0, size.height))
            hatch(x0, 0f, x1 - x0, size.height, ink, gap = 8f, stroke = 2f)
            drawRect(ink, Offset(x0, 0f), Size(x1 - x0, size.height), style = androidx.compose.ui.graphics.drawscope.Stroke(2f))
        }
    }
}

/**
 * The chapters, the Kompakt & iPhone way: pure chapter rows with a sleek hatched cut strip along any chapter that has
 * skipped ads, the playing chapter underlined with its Kompakt bar, and its include/skip switch on the left. Tap a
 * chapter to play from its start, or push and slide horizontally across any chapter to scrub straight to any spot
 * inside it. The list comes back to the playing chapter 5 s after the last touch.
 */
class ChaptersScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@ChaptersScreen) { goBack() }; return }
        val p = data.podcasts.firstOrNull { it.id == e.podcastId }
        val analysis = rememberShown(e)
        val passages = remember(analysis, p?.rules?.scripture) {
            if (p?.rules?.scripture == true) com.slowpixels.compactcast.model.Scripture.passages(analysis?.scripture.orEmpty())
            else emptyList()
        }
        val canToggleChapters = analysis?.fileName?.isNotEmpty() == true
        val settings by Cast.settings.values.collectAsState()
        val rawNow by rememberSmoothPosition(ui)
        var seekPin by remember { mutableStateOf<SeekPin?>(null) }
        val now = resolvePosition(rawNow, ui.seekVersion, seekPin, System.nanoTime() / 1_000_000L)
        // The pin only matters until the player catches up (resolvePosition already ignores it then): it's let go at
        // its timeout, by one wait, not by an effect started again on every tick of the clock.
        LaunchedEffect(seekPin) {
            val pin = seekPin ?: return@LaunchedEffect
            delay((SeekPin.TIMEOUT_MS - (System.nanoTime() / 1_000_000L - pin.committedAtMs)).coerceAtLeast(0L))
            if (seekPin == pin) seekPin = null
        }
        BackBar(Words.of(S.player_chapters), back = { goBack() },
            right = LightBarButton.Icon(transcriptPainter(), onClick = { open { TranscriptScreen(it) } }, contentDescription = Words.of(S.player_transcript)))
        Hairline()
        val current = ui.chapters.indexOfLast { it.start <= now + 0.5 }
        val off = analysis?.disabledChapterStarts.orEmpty()
        // Active push-and-slide scrub across a chapter row: (chapterIndex, fraction 0..1).
        var scrub by remember { mutableStateOf<Pair<Int, Float>?>(null) }
        LaunchedEffect(ui.episodeId) { scrub = null; seekPin = null }
        val list = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, current - 1))
        var touched by remember { mutableLongStateOf(0L) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(this@ChaptersScreen, current, touched, scrub != null, dragging, ui.playing) {
            if (!ui.playing || current < 0 || scrub != null || dragging) return@LaunchedEffect
            delay(5_000)
            list.animateScrollToItem(maxOf(0, current - 1))
        }
        LaunchedEffect(this@ChaptersScreen, list) {
            list.interactionSource.interactions.collect {
                when (it) {
                    is DragInteraction.Start -> { dragging = true; touched = System.currentTimeMillis() }
                    is DragInteraction.Stop, is DragInteraction.Cancel -> { dragging = false; touched = System.currentTimeMillis() }
                }
            }
        }
        if (ui.chapters.isEmpty()) Rows { Note(Words.of(if (e.state.isBusy) S.home_processing_chapters else S.home_no_chapters)) }
        else {
            ScrollList(list) {
                items(ui.chapters.size, key = { i -> "ch:$i:${ui.chapters[i].start}" }) { i ->
                    val c = ui.chapters[i]
                    val skipped = off.any { kotlin.math.abs(it - c.start) < 0.5 }
                    val (s, end) = ui.chapterRange(i)
                    val activeScrub = scrub?.takeIf { it.first == i }?.second
                    val isScrubbing = activeScrub != null
                    val isCurrent = i == current
                    val showBar = isCurrent || isScrubbing
                    val hasCuts = ui.skips.any { it.end > s && it.start < end }
                    val barFrac = activeScrub ?: ((now - s) / maxOf(1.0, end - s)).toFloat().coerceIn(0f, 1f)
                    val displayAt = if (activeScrub != null) chapterSeekTime(s, end, activeScrub) else now
                    val onTapRow by rememberUpdatedState {
                        touched = System.currentTimeMillis()
                        hub.seek(c.start)
                        val landed = hub.position()
                        if (!hub.isPlaying) hub.toggle()
                        seekPin = SeekPin(landed, hub.ui.value.seekVersion, System.nanoTime() / 1_000_000L)
                    }
                    val onScrubRow by rememberUpdatedState { f: Float ->
                        touched = System.currentTimeMillis()
                        seekPin = null
                        scrub = i to f
                    }
                    val onCommitRow by rememberUpdatedState { f: Float ->
                        touched = System.currentTimeMillis()
                        hub.seek(chapterSeekTime(s, end, f))
                        val landed = hub.position()
                        if (!hub.isPlaying) hub.toggle()
                        seekPin = SeekPin(landed, hub.ui.value.seekVersion, System.nanoTime() / 1_000_000L)
                        scrub = null
                    }
                    val onCancelRow by rememberUpdatedState {
                        if (scrub?.first == i) scrub = null
                    }
                    var rowWindowX by remember { mutableFloatStateOf(0f) }
                    var barWindowX by remember { mutableFloatStateOf(0f) }
                    var barWidthPx by remember { mutableFloatStateOf(0f) }
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 0.7f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                            if (canToggleChapters) {
                                IconButton(if (skipped) LightIcons.SELECT_OFF else LightIcons.SELECT_ON,
                                    Words.of(if (skipped) S.player_chapter_skipped else S.player_chapter_included), Modifier.size(MinTouch), size = 1.4f) {
                                    touched = System.currentTimeMillis()
                                    Actions.setChapterEnabled(e.id, c.start, skipped)
                                }
                            }
                            Row(
                                Modifier.weight(1f)
                                    .onGloballyPositioned { rowWindowX = it.positionInWindow().x }
                                    .pointerInput(i, s, end) {
                                        val slop = viewConfiguration.touchSlop
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            if (down.isConsumed) return@awaitEachGesture
                                            fun fracAt(x: Float): Float {
                                                val bWidth = if (barWidthPx > 1f) barWidthPx else size.width.toFloat().coerceAtLeast(1f)
                                                val bLeft = if (barWidthPx > 1f) (barWindowX - rowWindowX).coerceAtLeast(0f) else 0f
                                                return scrubFraction(x, bLeft, bWidth)
                                            }
                                            var lastX = down.position.x
                                            // A tap plays the chapter from its start, however long the finger rests; only a
                                            // slide sideways scrubs (David, Dec 8: a slow tap used to scrub and play from
                                            // wherever the finger was). An up-and-down move is the list's, to scroll.
                                            var outcome = 2
                                            while (outcome == 2) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change == null || change.isConsumed) { outcome = -1; break }
                                                if (!change.pressed) { outcome = 0; break }
                                                val dx = change.position.x - down.position.x
                                                val dy = change.position.y - down.position.y
                                                lastX = change.position.x
                                                if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) outcome = -1
                                                else if (kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
                                                    change.consume()
                                                    outcome = 1
                                                }
                                            }
                                            when (outcome) {
                                                -1 -> return@awaitEachGesture
                                                0 -> {
                                                    onTapRow()
                                                    return@awaitEachGesture
                                                }
                                            }
                                            // A slide sideways: scrub straight across this chapter.
                                            onScrubRow(fracAt(lastX))
                                            var committed = false
                                            try {
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                    if (change.isConsumed) break
                                                    if (!change.pressed) {
                                                        change.consume()
                                                        committed = true
                                                        onCommitRow(fracAt(change.position.x))
                                                        break
                                                    }
                                                    lastX = change.position.x
                                                    change.consume()
                                                    onScrubRow(fracAt(lastX))
                                                }
                                            } finally {
                                                if (!committed) onCancelRow()
                                            }
                                        }
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    Modifier.weight(1f)
                                        .padding(start = if (canToggleChapters) 0.75f.gridUnitsAsDp() else 0.dp, end = 0.75f.gridUnitsAsDp())
                                        .onGloballyPositioned { coords ->
                                            barWindowX = coords.positionInWindow().x
                                            barWidthPx = coords.size.width.toFloat()
                                        },
                                ) {
                                    LightText(c.title, LightTextVariant.Subheading, underline = isCurrent || isScrubbing, strikethrough = skipped, lighten = skipped && !isScrubbing,
                                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    val reads = passages.filter { it.start >= s && it.start < end }
                                    if (reads.isNotEmpty()) {
                                        LightText(
                                            Words.of(S.player_reads, reads.joinToString(", ") { it.reference }),
                                            LightTextVariant.Detail,
                                            Modifier.padding(top = 0.15f.gridUnitsAsDp()),
                                            lighten = true,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (showBar) {
                                        Spacer(Modifier.height(0.45f.gridUnitsAsDp()))
                                        ChapterBar(barFrac, s, end, ui.skips, scrubbing = isScrubbing)
                                        if (isScrubbing) {
                                            Spacer(Modifier.height(0.25f.gridUnitsAsDp()))
                                            LightText(
                                                "${Clock.format(maxOf(0.0, displayAt - s))} / ${Clock.format(maxOf(0.0, end - s))}",
                                                LightTextVariant.Detail,
                                            )
                                        }
                                    } else if (hasCuts) {
                                        Spacer(Modifier.height(0.35f.gridUnitsAsDp()))
                                        CutStrip(s, end, ui.skips)
                                    }
                                }
                                LightText(
                                    when {
                                        isScrubbing -> "−" + Clock.format(maxOf(0.0, end - displayAt))
                                        isCurrent -> "−" + Clock.format(maxOf(0.0, end - now))
                                        else -> Clock.format(end - s)
                                    },
                                    LightTextVariant.Fine,
                                    lighten = !isCurrent && !isScrubbing,
                                )
                            }
                        }
                        if (i < ui.chapters.lastIndex) Dotted()
                    }
                }
            }
        }
        Band()
        if (ui.duration > 0.0 && settings.showEpisodeTime) {
            val validScrub = scrub?.takeIf { it.first in ui.chapters.indices }
            val episodeAt = validScrub?.let { (ci, f) ->
                val (cs, ce) = ui.chapterRange(ci)
                chapterSeekTime(cs, ce, f)
            } ?: now
            Column(Modifier.fillMaxWidth().background(LightThemeTokens.colors.background)) {
                Hairline()
                LightText(
                    "${episodePlace(episodeAt, ui.duration)} / ${episodePlace(ui.duration, ui.duration)}",
                    LightTextVariant.Fine,
                    Modifier.fillMaxWidth().padding(top = 0.45f.gridUnitsAsDp(), bottom = 0.05f.gridUnitsAsDp()),
                    align = TextAlign.Center,
                    lighten = validScrub == null,
                    maxLines = 1,
                )
            }
        }
        ownFoot()
        TransportBar(ui)
    }
}

/**
 * The transcript, formatted for calm long-form reading on Light Phone III: raw caption chunks are stitched into
 * complete, bite-sized paragraphs with generous line height and margins, inline chapter headings, quiet speaker and
 * minute markers, and word-by-word highlight + a crisp left gutter rail on the active paragraph. Scroll freely and
 * surrounding text brightens for effortless reading; tap any sentence to play from there; hold to rename a speaker.
 */
class TranscriptScreen(sealed: SealedLightActivity) : Page(sealed) {
    private var following by mutableStateOf(true)

    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@TranscriptScreen) { goBack() }; return }
        val analysis = rememberShown(e)
        val settings by Cast.settings.values.collectAsState()
        val clean = Actions.isClean(e)
        val godsName = clean && settings.muteGodsName
        // The show's own transcript that can't follow (timed to another cut of the audio) isn't on the Light Phone yet.
        val lines = analysis?.transcript.orEmpty()
        val blocks = remember(analysis, ui.skips, ui.chapters, clean, godsName) {
            analysis?.let { TranscriptFormat.build(it, ui.skips, ui.chapters, lines, clean = clean, godsName = godsName) } ?: emptyList()
        }
        BackBar(Words.of(S.player_transcript), back = { goBack() },
            right = if (blocks.isEmpty() || following) null else LightBarButton.Text(Words.of(S.player_follow).uppercase(), onClick = { following = true }))
        Hairline()
        if (blocks.isEmpty()) {
            Rows { Note(Words.of(if (e.state.isBusy) S.home_processing_transcript else S.home_no_transcript)) }
            Band()
            ownFoot()
            TransportBar(ui)
            return
        }
        val now by rememberSmoothPosition(ui, everyMs = 100L)
        // Pin focus and displayed position to a tapped paragraph until the player's next frame catches up, avoiding any flash.
        var tappedPin by remember { mutableStateOf<Triple<Int, Double, Long>?>(null) }
        val naturalCurrent = TranscriptFormat.currentPlayableIndex(blocks, now).coerceAtLeast(0)
        val activePin = tappedPin?.takeIf { (idx, _, atMs) ->
            System.currentTimeMillis() - atMs < 500L && idx in blocks.indices && naturalCurrent != idx
        }
        val current = activePin?.first ?: naturalCurrent
        val displayNow = activePin?.second ?: now
        LaunchedEffect(tappedPin, naturalCurrent) {
            val pin = tappedPin ?: return@LaunchedEffect
            if (naturalCurrent == pin.first) {
                tappedPin = null
                return@LaunchedEffect
            }
            delay(500L)
            if (tappedPin == pin) tappedPin = null
        }
        val list = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, current - 1))
        // Only a real finger drag turns off Follow (never programmatic scroll or tapping a paragraph).
        LaunchedEffect(this@TranscriptScreen, list) {
            list.interactionSource.interactions.collect { if (it is DragInteraction.Start) following = false }
        }
        LaunchedEffect(this@TranscriptScreen, current, following) {
            if (!following || current !in blocks.indices) return@LaunchedEffect
            val info = list.layoutInfo
            val view = info.viewportEndOffset - info.viewportStartOffset
            list.animateScrollToItem(current, -(view / 4))
        }

        val colors = LightThemeTokens.colors
        val font = LightThemeTokens.typography.paragraph.fontFamily
        val bodyStyle = TextStyle(
            fontFamily = font,
            fontSize = 21.5f.designVerticalPxToSp(),
            lineHeight = 32.5f.designVerticalPxToSp(),
            fontWeight = FontWeight.Normal,
        )
        val speakerStyle = TextStyle(
            fontFamily = font,
            fontSize = 16f.designVerticalPxToSp(),
            lineHeight = 21f.designVerticalPxToSp(),
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.7.sp,
        )
        val stampStyle = TextStyle(
            fontFamily = font,
            fontSize = 15.5f.designVerticalPxToSp(),
            lineHeight = 21f.designVerticalPxToSp(),
            fontWeight = FontWeight.Normal,
            fontFeatureSettings = "tnum",
        )
        val chapterStyle = TextStyle(
            fontFamily = font,
            fontSize = 16.5f.designVerticalPxToSp(),
            lineHeight = 22.5f.designVerticalPxToSp(),
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.6.sp,
        )
        val gutterPad = 0.85f.gridUnitsAsDp()
        val gutterPadPx = with(LocalDensity.current) { gutterPad.toPx() }
        val barOffsetX = 0.12f.gridUnitsAsDp()
        val spokenColor = colors.content
        val activeAheadColor = colors.content.copy(alpha = 0.50f)
        val upcomingColor = colors.content.copy(alpha = if (following) 0.48f else 0.78f)
        val pastColor = colors.content.copy(alpha = if (following) 0.34f else 0.76f)
        val metaSpeakerColor = colors.content.copy(alpha = if (following) 0.80f else 0.90f)
        val metaStampColor = colors.content.copy(alpha = 0.42f)

        ScrollList(
            state = list,
            contentPadding = PaddingValues(top = 0.9f.gridUnitsAsDp(), bottom = 8f.gridUnitsAsDp()),
            startPadding = 0.65f.gridUnitsAsDp(),
            endPadding = 1.75f.gridUnitsAsDp(),
        ) {
            itemsIndexed(blocks, key = { i, b ->
                val tag = when (b) {
                    is TranscriptBlock.Heading -> "h"
                    is TranscriptBlock.Paragraph -> "p"
                    is TranscriptBlock.Music -> "m"
                    is TranscriptBlock.Cut -> "c"
                }
                "$i:$tag:${b.start}"
            }) { i, b ->
                when (b) {
                    is TranscriptBlock.Heading -> {
                        val afterCut = blocks.getOrNull(i - 1) is TranscriptBlock.Cut
                        Column(
                            Modifier.fillMaxWidth().padding(
                                start = gutterPad,
                                top = if (i == 0) 0.2f.gridUnitsAsDp() else if (afterCut) 0.45f.gridUnitsAsDp() else 1.25f.gridUnitsAsDp(),
                                bottom = 0.45f.gridUnitsAsDp(),
                            )
                        ) {
                            if (i > 0 && !afterCut) {
                                Dotted()
                                Spacer(Modifier.height(0.8f.gridUnitsAsDp()))
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Text(
                                    text = b.chapter.title.uppercase(),
                                    style = chapterStyle,
                                    color = colors.content.copy(alpha = 0.72f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 0.75f.gridUnitsAsDp()),
                                )
                                Text(
                                    text = Clock.format(b.chapter.start),
                                    style = stampStyle,
                                    color = metaStampColor,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    is TranscriptBlock.Paragraph -> {
                        val isCurrent = i == current
                        val isPast = i < current
                        val displayText = b.text
                        var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                        var textTop by remember { mutableFloatStateOf(0f) }
                        val onTapParagraph by rememberUpdatedState { tap: Offset ->
                            following = true
                            val layout = textLayout
                            val target = if (layout != null && tap.y >= textTop) {
                                val charIdx = layout.getOffsetForPosition(Offset((tap.x - gutterPadPx).coerceAtLeast(0f), tap.y - textTop))
                                TranscriptFormat.seekTimeAtOffset(b, charIdx)
                            } else b.start
                            tappedPin = Triple(i, target, System.currentTimeMillis())
                            hub.seek(target)
                            if (!hub.isPlaying) hub.toggle()
                        }
                        val onHoldParagraph by rememberUpdatedState(
                            b.who?.let { w ->
                                {
                                    val currentName = Cast.lib.shownIfLoaded(e.id)?.speakers?.firstOrNull { it.id == w }?.name.orEmpty()
                                    type(Words.of(S.player_rename_speaker), currentName, Words.of(S.common_save)) { name ->
                                        com.slowpixels.compactcast.edit.Speakers.rename(e.id, w, name)
                                    }
                                }
                            },
                        )
                        val hasMeta = b.name != null || b.stamp
                        Column(
                            Modifier.fillMaxWidth()
                                .padding(
                                    top = if (hasMeta) 1.0f.gridUnitsAsDp() else 0.6f.gridUnitsAsDp(),
                                    bottom = 0.65f.gridUnitsAsDp(),
                                )
                                .pointerInput(b.start, b.text.length, b.who) {
                                    detectTapGestures(
                                        onTap = { onTapParagraph(it) },
                                        onLongPress = onHoldParagraph?.let { hold -> { hold() } },
                                    )
                                }
                                .semantics {
                                    stateDescription = Words.of(
                                        if (isCurrent) S.player_passage_current
                                        else if (isPast) S.player_already_heard
                                        else S.player_passage_upcoming,
                                    )
                                },
                        ) {
                            if (hasMeta) {
                                Row(
                                    Modifier.fillMaxWidth().padding(start = gutterPad, bottom = 0.3f.gridUnitsAsDp()),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (b.name != null) {
                                        Text(
                                            text = b.name.uppercase(),
                                            style = speakerStyle,
                                            color = if (isCurrent) spokenColor else metaSpeakerColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                    }
                                    if (b.stamp) {
                                        Text(
                                            text = if (b.name != null) "  ·  ${Clock.format(b.start)}" else Clock.format(b.start),
                                            style = stampStyle,
                                            color = metaStampColor,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            Box(
                                Modifier.fillMaxWidth()
                                    .onGloballyPositioned { textTop = it.positionInParent().y }
                                    .then(
                                        if (isCurrent) Modifier.drawBehind {
                                            val w = 2.5.dp.toPx()
                                            val insetY = 3.dp.toPx()
                                            val h = (size.height - insetY * 2).coerceAtLeast(w)
                                            drawRoundRect(
                                                color = spokenColor,
                                                topLeft = Offset(barOffsetX.toPx(), insetY),
                                                size = Size(w, h),
                                                cornerRadius = CornerRadius(w / 2f, w / 2f),
                                            )
                                        } else Modifier,
                                    )
                                    .padding(start = gutterPad),
                            ) {
                                if (isCurrent) {
                                    val spoken = TranscriptFormat.spokenCharCount(b, displayNow).coerceIn(0, displayText.length)
                                    val annotated = remember(displayText, spoken, b.music, spokenColor, activeAheadColor) {
                                        buildAnnotatedString {
                                            if (spoken > 0) {
                                                withStyle(SpanStyle(color = spokenColor)) { append(displayText.substring(0, spoken)) }
                                            }
                                            if (spoken < displayText.length) {
                                                withStyle(SpanStyle(color = activeAheadColor)) { append(displayText.substring(spoken)) }
                                            }
                                            if (b.music) {
                                                withStyle(SpanStyle(color = activeAheadColor)) { append("  ♪") }
                                            }
                                        }
                                    }
                                    Text(
                                        text = annotated,
                                        style = bodyStyle,
                                        onTextLayout = { textLayout = it },
                                    )
                                } else {
                                    Text(
                                        text = if (b.music) "$displayText  ♪" else displayText,
                                        style = bodyStyle,
                                        color = if (isPast) pastColor else upcomingColor,
                                        onTextLayout = { textLayout = it },
                                    )
                                }
                            }
                        }
                    }

                    is TranscriptBlock.Music -> Text(
                        text = "♪",
                        style = bodyStyle,
                        color = if (i == current) spokenColor else if (i < current) pastColor else upcomingColor,
                        modifier = Modifier.padding(start = gutterPad, top = 0.5f.gridUnitsAsDp(), bottom = 0.5f.gridUnitsAsDp()),
                    )

                    is TranscriptBlock.Cut -> {
                        val cutText = b.text
                        val ink = colors.content
                        val label = b.skip.shownLabel.replaceFirstChar { it.uppercase() }
                        val removable = analysis?.segments?.any { it.id == b.skip.id } == true
                        Column(Modifier.fillMaxWidth().padding(start = gutterPad, top = 0.55f.gridUnitsAsDp(), bottom = 0.55f.gridUnitsAsDp())) {
                            Dotted()
                            Row(Modifier.fillMaxWidth().padding(top = 0.6f.gridUnitsAsDp(), bottom = 0.35f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                                Canvas(Modifier.size(2.2f.gridUnitsAsDp(), 1.4f.gridUnitsAsDp())) {
                                    hatch(0f, 0f, size.width, size.height, ink)
                                    drawRect(ink, Offset.Zero, size, style = androidx.compose.ui.graphics.drawscope.Stroke(2.5f))
                                }
                                Spacer(Modifier.width(0.75f.gridUnitsAsDp()))
                                LightText("$label · ${Clock.format(b.skip.end - b.skip.start)}".uppercase(), LightTextVariant.Detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (cutText.isNotBlank()) LightText(cutText, LightTextVariant.Detail, lighten = true, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(Modifier.padding(top = 0.45f.gridUnitsAsDp(), bottom = 0.55f.gridUnitsAsDp()), horizontalArrangement = Arrangement.spacedBy(0.6f.gridUnitsAsDp())) {
                                ActionPill(Words.of(S.player_play_anyway), compact = true) { following = true; hub.playCut(b.skip.id) }
                                if (removable) {
                                    ActionPill(Words.of(S.player_keep_section), compact = true) { Actions.removeCut(e.id, b.skip.id, label) }
                                }
                            }
                            Dotted()
                        }
                    }
                }
            }
        }
        Band()
        Column(Modifier.fillMaxWidth().background(colors.background)) {
            Hairline()
            if (ui.duration > 0.0 && settings.showEpisodeTime) {
                LightText(
                    "${episodePlace(displayNow, ui.duration)} / ${episodePlace(ui.duration, ui.duration)}",
                    LightTextVariant.Fine,
                    Modifier.fillMaxWidth().padding(top = 0.45f.gridUnitsAsDp(), bottom = 0.05f.gridUnitsAsDp()),
                    align = TextAlign.Center,
                    lighten = true,
                    maxLines = 1,
                )
            }
        }
        ownFoot()
        TransportBar(ui)
    }
}

/** Audio: segmented speed control, circular steppers, Smart Speed, Voice Boost, and Skip cuts. */
class AudioScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        val p = e?.let { ep -> data.podcasts.firstOrNull { it.id == ep.podcastId } }
        val custom = p?.rules?.speed != null
        val colors = LightThemeTokens.colors
        fun apply(speed: Float) {
            val s = (Math.round(speed * 20) / 20f).coerceIn(0.5f, 3f)
            hub.setSpeed(s)
            if (custom && p != null) Cast.lib.updateRules(p.id) { it.copy(speed = s) } else Cast.settings.update { it.copy(speed = s) }
        }
        BackBar(Words.of(S.player_audio), back = { goBack() })
        Hairline()
        Rows {
            Heading(Words.of(S.player_speed))
            Spacer(Modifier.height(0.35f.gridUnitsAsDp()))
            // The four common speeds, the one playing underlined.
            val speeds = listOf(1f, 1.2f, 1.5f, 2f)
            ChoiceRow(speeds.map { it to (if (it == 1f) "1×" else speedText(it)) }, speeds.firstOrNull { kotlin.math.abs(ui.speed - it) < 0.01f }) { apply(it) }
            Spacer(Modifier.height(0.9f.gridUnitsAsDp()))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 0.75f.gridUnitsAsDp()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleStepButton("−", Words.of(S.player_slower)) { apply(ui.speed - 0.1f) }
                LightText(
                    if (kotlin.math.abs(ui.speed - 1f) < 0.01f) Words.of(S.player_speed_normal).uppercase() else speedText(ui.speed),
                    LightTextVariant.Heading,
                    Modifier.weight(1f),
                    align = TextAlign.Center,
                )
                CircleStepButton("+", Words.of(S.player_faster)) { apply(ui.speed + 0.1f) }
            }
            Spacer(Modifier.height(0.6f.gridUnitsAsDp()))
            if (p != null) {
                Dotted()
                Toggle(Words.of(S.player_custom_speed), custom, Words.of(S.player_custom_speed_detail)) { on ->
                    Cast.lib.updateRules(p.id) { it.copy(speed = if (on) ui.speed else null) }
                    if (!on) hub.setSpeed(settings.speed)
                    Feedback.show(Words.of(if (on) S.player_custom_speed_on else S.player_custom_speed_off, p.title))
                }
            }
            Dotted()
            Toggle(Words.of(S.player_smart_speed), settings.smartSpeed, Words.of(S.player_smart_speed_detail)) { on ->
                Cast.settings.update { it.copy(smartSpeed = on) }
                hub.setSmartSpeed(on)
            }
            Dotted()
            Toggle(Words.of(S.player_voice_boost), settings.voiceBoost, Words.of(S.player_voice_boost_detail)) { on ->
                Cast.settings.update { it.copy(voiceBoost = on) }
                hub.setVoiceBoost(on)
            }
            Dotted()
            Toggle(Words.of(S.player_skip_cuts), settings.autoSkip, Words.of(S.player_skip_cuts_detail)) { on ->
                Cast.settings.update { it.copy(autoSkip = on) }
                e?.let { hub.refreshSkips(it.id) }
            }
        }
    }
}

/** The sleep timer: a clean list of durations plus chapter and episode stops. */
class SleepScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        BackBar(Words.of(S.player_sleep_timer), back = { goBack() })
        Hairline()
        Rows {
            ui.sleepLeftMs()?.let {
                Choice(Words.of(S.player_sleep_stopping_in, Clock.format(it / 1000.0)), true) {}
                Dotted()
            }
            for (m in listOf(5, 10, 15, 30, 60)) {
                val label = if (m == 60) Words.of(S.player_sleep_in_hour) else Words.many(P.player_sleep_in_minutes, m, Words.number(m))
                Choice(label, false) {
                    hub.setSleep(m); Feedback.show(Words.many(P.player_sleep_stopping_minutes, m, Words.number(m))); goBack()
                }
                Dotted()
            }
            if (ui.chapters.isNotEmpty()) {
                Choice(Words.of(S.player_sleep_after_chapter), ui.sleepChapterEnd != null) {
                    hub.setSleepEndOfChapter(); Feedback.show(Words.of(S.player_sleep_chapter_set)); goBack()
                }
                Dotted()
            }
            Choice(Words.of(S.player_sleep_after_episode), ui.sleepEndOfEpisode) {
                hub.setSleep(null, endOfEpisode = true); Feedback.show(Words.of(S.player_sleep_episode_set)); goBack()
            }
            if (ui.sleepOn) {
                Dotted()
                Item(Words.of(S.player_sleep_turn_off)) {
                    hub.setSleep(null); Feedback.show(Words.of(S.player_sleep_off)); goBack()
                }
            }
        }
    }
}

/** More: snip this moment, scripture passages, Clean listening for this episode, the episode and its show, played, stop. */
class MoreScreen(
    sealed: SealedLightActivity,
    private val onScripturePick: ((Int, Boolean) -> Unit)? = null,
) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@MoreScreen) { goBack() }; return }
        val p = data.podcasts.firstOrNull { it.id == e.podcastId }
        val settings by Cast.settings.values.collectAsState()
        val snips by Cast.snips.all.collectAsState()
        val analysis = rememberShown(e)
        val passages = remember(analysis, p?.rules?.scripture) {
            if (p?.rules?.scripture == true) com.slowpixels.compactcast.model.Scripture.passages(analysis?.scripture.orEmpty())
            else emptyList()
        }
        BackBar(Words.of(S.player_more_options), back = { goBack() })
        Hairline()
        Rows {
            Item(Words.of(S.player_snip_moment)) {
                goBack()
                Actions.snip { id, at -> navigateTo({ SnipEditScreen(it, id, at, null) }) }
            }
            if (passages.isNotEmpty()) {
                Item(Words.of(S.player_scripture_count, Words.number(passages.size))) {
                    goBack()
                    navigateTo({ ScriptureScreen(it, onScripturePick) })
                }
            }
            if (snips.isNotEmpty()) Item(Words.of(S.player_snips_count, Words.number(snips.size))) { open { SnipsScreen(it) } }
            Toggle(Words.of(S.player_clean_listening), data.episodes[e.id]?.let { Actions.isClean(it) } ?: settings.cleanListening,
                Words.of(S.player_this_episode)) { on -> Actions.setCleanListening(e.id, on) }
            if (analysis?.disabledChapterStarts?.isNotEmpty() == true) Item(Words.of(S.player_all_chapters_on_action)) {
                Actions.enableAllChapters(e.id); Feedback.show(Words.of(S.player_all_chapters_on)); goBack()
            }
            Gap()
            Item(Words.of(S.player_episode_details)) { open { EpisodeScreen(it, e.id) } }
            if (Cast.lib.following(e.podcastId) != null) {
                Item(Words.of(S.player_go_to_show)) { open { ShowScreen(it, e.podcastId) } }
                Item(Words.of(S.player_show_settings)) { open { ShowSettingsScreen(it, e.podcastId) } }
            }
            Item(Words.of(S.player_mark_played)) { Actions.markPlayedFromFeed(e); goBack() }
            Item(Words.of(S.player_stop_playing)) { hub.stop(); goBack() }
        }
    }
}

/**
 * What an episode holds, as VidAngel shows before a film: swearing, God's name in vain and sexual content (Clean
 * listening's words come from the transcript; sexual content from the AI editor).
 */
class Content(a: Analysis) {
    val tally = Profanity.tallyOf(a.transcript)
    val sexual = a.sexual
    val checked = a.contentChecked
    val edited = a.provider.isNotEmpty()

    val language: String get() = when (val n = tally.swearCount) {
        0 -> Words.of(S.player_content_none)
        else -> Words.many(P.player_content_swear_words, n, Words.number(n),
            tally.swearing.take(4).joinToString(", ") { (w, k) -> "$w $k" } + if (tally.swearing.size > 4) ", …" else "")
    }
    val godsName: String get() = when (val n = tally.godsName) {
        0 -> Words.of(S.player_content_none)
        1 -> Words.of(S.player_content_once)
        else -> Words.many(P.player_content_times, n, Words.number(n))
    }
    val sexualText: String get() = when {
        !edited && sexual.isEmpty() -> Words.of(S.player_content_not_checked_no_ai)
        !checked && sexual.isEmpty() -> Words.of(S.player_content_not_checked_old)
        sexual.isEmpty() -> Words.of(S.player_content_none)
        else -> Words.many(P.player_content_moments, sexual.size, Words.number(sexual.size)) + " · " +
            Clock.minutes(sexual.sumOf { it.end - it.start }.coerceAtLeast(60.0))
    }
}

/** What Clean listening does with the settings now. */
fun cleanDetail(muteGodsName: Boolean, skipSexual: Boolean): String =
    Words.of(if (muteGodsName) S.player_clean_mutes_swearing_gods_name else S.player_clean_mutes_swearing) +
        if (skipSexual) " · " + Words.of(S.player_clean_skips_sexual) else ""

/**
 * Before a new episode first plays: what's in it, Clean listening for it, and Play, with the Kompakt's five-second
 * countdown (David, Nov 18: someone pressing Play in the car shouldn't have to touch the screen again).
 */
class NoticeScreen(sealed: SealedLightActivity, private val ticket: com.slowpixels.compactcast.play.NoticeGate.Ticket) : Page(sealed) {
    override fun onScreenDestroy() {
        Actions.cancelNotice(ticket.id)
    }

    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val resumed by Cast.resumed.collectAsState()
        val e = data.episodes[ticket.episode]
        val notice by Actions.notice.collectAsState()
        if (e == null || notice?.id != ticket.id) { LaunchedEffect(this@NoticeScreen) { goBack() }; return }
        val analysis = rememberShown(e)
        val content = remember(analysis) { analysis?.let { Content(it) } }
        val auto = settings.noticeAutoplay
        var seconds by remember { mutableIntStateOf(5) }
        LaunchedEffect(this@NoticeScreen, resumed, auto) {
            // Away (the phone locked, a call): the countdown starts over when the tool is back, never plays at once.
            if (!resumed) { Actions.restNotice(ticket.id); return@LaunchedEffect }
            if (!Actions.beginNotice(ticket.id)) return@LaunchedEffect
            if (!auto) return@LaunchedEffect
            while (true) {
                seconds = Actions.noticeSeconds(ticket.id) ?: return@LaunchedEffect
                if (seconds == 0) { Actions.playNotice(ticket.id, manual = false); return@LaunchedEffect }
                delay(100)
            }
        }
        BackBar(Words.of(S.player_in_this_episode), back = { Actions.cancelNotice(ticket.id); goBack() })
        Hairline()
        Rows {
            if (content != null) {
                Fact(Words.of(S.player_content_language), content.language)
                Fact(Words.of(S.player_content_gods_name), content.godsName)
                Fact(Words.of(S.player_content_sexual), content.sexualText)
            }
            if (analysis != null && analysis.profanityTimingVersion < 2) Note(Words.of(S.player_muting_less_exact), lighten = true)
            Gap()
            Toggle(Words.of(S.player_clean_listening), Actions.isClean(e), cleanDetail(settings.muteGodsName, settings.skipSexual)) { on -> Actions.setCleanListening(e.id, on) }
            if (auto) Note(Words.many(P.player_playing_in_seconds, seconds, Words.number(seconds)), center = true)
        }
        Band()
        ownFoot()
        LightBottomBar(listOf(
            LightBarButton.Text(Words.of(S.common_cancel).uppercase(), onClick = { Actions.cancelNotice(ticket.id); goBack() }),
            LightBarButton.Text(Words.of(if (auto) S.player_play_now else S.common_play).uppercase(), onClick = { Actions.playNotice(ticket.id, manual = true); goBack() }),
        ))
    }
}

