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
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.Published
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

/** What the episode's show publishes with it (chapters, a transcript), read off the main thread when it isn't in memory yet. */
@Composable
fun rememberPublished(e: Episode): Published? {
    val version by Cast.lib.publishedVersion.collectAsState()
    val p by produceState(Cast.lib.publishedIfLoaded(e.id), e.id, version) {
        value = withContext(Dispatchers.IO) { Cast.lib.published(e.id) }
    }
    return p
}

/**
 * Whether a show's timed transcript follows this episode as it plays: only when it covers the same length as the sound
 * loaded ([PlayerHub.Ui.soundLength], 0 until the sound says). Some shows put different sound into each download, and
 * then every later time is off; such a transcript is there to read.
 */
fun followsAlong(p: Published?, ui: PlayerHub.Ui): Boolean =
    p != null && p.transcript.isNotEmpty() && ui.soundLength > 0 &&
        com.slowpixels.compactcast.feeds.PublishedTranscript.fits(p.transcript, ui.soundLength)

private data class TimelineDrag(val start: Double, val end: Double, val fraction: Float)

/**
 * The chapter's timeline, in Light's lines: a rounded outline, the part heard solid, and anything skipped hatched. A tap
 * goes there; a drag follows the finger and goes where it's let go.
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
            // The Kompakt's bar: a rounded outline, solid ink for what's played, slanted lines where something is skipped.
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

/** "Skipped intro · 0:30", with PLAY ANYWAY. */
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
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@PlayerScreen) { goBack() }; return }
        val p = data.podcasts.firstOrNull { it.id == e.podcastId }
        val settings by Cast.settings.values.collectAsState()
        val published = rememberPublished(e)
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
        LightTopBar(
            leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = { goBack() }, contentDescription = Words.of(S.common_back)),
            center = LightTopBarCenter.TwoLineDetail((p?.let { shortShowName(it.title) } ?: "").uppercase(), e.title, onClick = p?.takeIf { it.followed }?.let { { open { ShowScreen(it, p.id) } } }),
            rightButton = LightBarButton.LightIcon(LightIcons.ELLIPSES, onClick = { open { MoreScreen(it) } }, contentDescription = Words.of(S.player_more_options)),
            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
        )
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1.5f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
            contentAlignment = Alignment.Center,
        ) {
            if (settings.playerArt) Artwork(e.artworkUrl ?: p?.artworkUrl, Modifier.fillMaxSize().aspectRatio(1f, matchHeightConstraintsFirst = true), corner = 8.dp)
            else Column(Modifier.padding(vertical = 2.4f.gridUnitsAsDp()), horizontalAlignment = Alignment.CenterHorizontally) {
                LightText((p?.title ?: "").uppercase(), LightTextVariant.Detail, lighten = true, align = TextAlign.Center)
                LightText(e.title, LightTextVariant.Heading, align = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(0.35f.gridUnitsAsDp()))
        Column(Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
            val ci = ui.chapters.indexOfLast { it.start <= now + 0.5 }.takeIf { it >= 0 }
            val colors = LightThemeTokens.colors
            // Only when the show gives chapters: the chapter row and its list.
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
                else -> Spacer(Modifier.height(2.0f.gridUnitsAsDp()))
            }
        }
        Transport(ui, big = true)
        Spacer(Modifier.height(0.25f.gridUnitsAsDp()))
        Band()
        ownFoot()
        // Transcript only when the show gives one; the bar keeps its two icons at the sides either way.
        LightBottomBar(listOf(
            LightBarButton.LightIcon(LightIcons.SPEAKER, onClick = { open { AudioScreen(it) } },
                contentDescription = Words.of(S.player_audio_settings) + ", " + Words.of(S.player_speed_value, speedText(ui.speed))),
            if (published?.hasTranscript == true) LightBarButton.Text(Words.of(S.player_transcript).uppercase(), onClick = { open { TranscriptScreen(it) } }) else null,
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
 * finger is sliding), and slanted hatching for anything skipped inside that chapter.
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
 * The chapters the show gives, the Kompakt & iPhone way: the playing chapter underlined with its Kompakt bar, and each
 * chapter's include/skip switch on the left. Tap a chapter to play from its start, or push and slide horizontally across
 * any chapter to scrub straight to any spot inside it. The list comes back to the playing chapter 5 s after the last touch.
 */
class ChaptersScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@ChaptersScreen) { goBack() }; return }
        val published = rememberPublished(e)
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
            right = if (published?.hasTranscript != true) null
            else LightBarButton.Icon(transcriptPainter(), onClick = { open { TranscriptScreen(it) } }, contentDescription = Words.of(S.player_transcript)))
        Hairline()
        val current = ui.chapters.indexOfLast { it.start <= now + 0.5 }
        val off = e.skippedChapters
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
        if (ui.chapters.isEmpty()) Rows { Note(Words.of(S.home_no_chapters)) }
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
                            IconButton(if (skipped) LightIcons.SELECT_OFF else LightIcons.SELECT_ON,
                                Words.of(if (skipped) S.player_chapter_skipped else S.player_chapter_included), Modifier.size(MinTouch), size = 1.4f) {
                                touched = System.currentTimeMillis()
                                Actions.setChapterEnabled(e.id, c.start, skipped)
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
                                        .padding(start = 0.75f.gridUnitsAsDp(), end = 0.75f.gridUnitsAsDp())
                                        .onGloballyPositioned { coords ->
                                            barWindowX = coords.positionInWindow().x
                                            barWidthPx = coords.size.width.toFloat()
                                        },
                                ) {
                                    LightText(c.title, LightTextVariant.Subheading, underline = isCurrent || isScrubbing, strikethrough = skipped, lighten = skipped && !isScrubbing,
                                        maxLines = 3, overflow = TextOverflow.Ellipsis)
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
 * The show's own transcript, formatted for calm long-form reading on Light Phone III: its caption chunks are stitched
 * into complete, bite-sized paragraphs with generous line height and margins. When it fits the sound it follows along:
 * inline chapter headings, quiet speaker and minute markers, word-by-word highlight and a crisp left rail on the
 * paragraph being said; scroll freely and the text around brightens; tap any sentence to play from there. When it
 * doesn't (timed to another copy of the sound, or with no times at all) it's simply there to read.
 */
class TranscriptScreen(sealed: SealedLightActivity) : Page(sealed) {
    private var following by mutableStateOf(true)

    /**
     * A transcript that doesn't follow along, to read: its paragraphs, scrolling freely. A timed one opens near where the
     * episode is (its times are only a little off); one with no times opens at its top.
     */
    @Composable
    private fun ColumnScope.ReadingTranscript(blocks: List<TranscriptBlock>, ui: PlayerHub.Ui, timed: Boolean) {
        val colors = LightThemeTokens.colors
        val font = LightThemeTokens.typography.paragraph.fontFamily
        val bodyStyle = TextStyle(fontFamily = font, fontSize = 21.5f.designVerticalPxToSp(), lineHeight = 32.5f.designVerticalPxToSp())
        val speakerStyle = TextStyle(fontFamily = font, fontSize = 16f.designVerticalPxToSp(), lineHeight = 21f.designVerticalPxToSp(),
            fontWeight = FontWeight.Medium, letterSpacing = 0.7.sp)
        val near = if (timed) blocks.indexOfLast { it.start <= ui.position }.coerceAtLeast(0) else 0
        val list = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, near - 1))
        ScrollList(
            state = list,
            contentPadding = PaddingValues(top = 0.9f.gridUnitsAsDp(), bottom = 4f.gridUnitsAsDp()),
            startPadding = 1.5f.gridUnitsAsDp(),
            endPadding = 1.75f.gridUnitsAsDp(),
        ) {
            itemsIndexed(blocks, key = { i, _ -> i }) { _, b ->
                if (b is TranscriptBlock.Paragraph) Column(Modifier.fillMaxWidth().padding(top = 0.6f.gridUnitsAsDp(), bottom = 0.65f.gridUnitsAsDp())) {
                    if (b.name != null) Text(b.name.uppercase(), style = speakerStyle, color = colors.content.copy(alpha = 0.8f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 0.3f.gridUnitsAsDp()))
                    Text(b.text, style = bodyStyle, color = colors.content.copy(alpha = 0.86f))
                }
            }
        }
        Band()
        ownFoot()
        TransportBar(ui)
    }

    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@TranscriptScreen) { goBack() }; return }
        val settings by Cast.settings.values.collectAsState()
        val published = rememberPublished(e)
        val follows = followsAlong(published, ui)
        val blocks = remember(published, ui.chapters, follows) {
            published?.let { TranscriptFormat.build(it, ui.chapters, follows) } ?: emptyList()
        }
        BackBar(Words.of(S.player_transcript), back = { goBack() },
            right = if (blocks.isEmpty() || !follows || following) null else LightBarButton.Text(Words.of(S.player_follow).uppercase(), onClick = { following = true }))
        Hairline()
        if (blocks.isEmpty()) {
            Rows { Note(Words.of(S.home_no_transcript)) }
            Band()
            ownFoot()
            TransportBar(ui)
            return
        }
        if (!follows) {
            ReadingTranscript(blocks, ui, published?.transcript?.isNotEmpty() == true)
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
                }
                "$i:$tag:${b.start}"
            }) { i, b ->
                when (b) {
                    is TranscriptBlock.Heading -> {
                        Column(
                            Modifier.fillMaxWidth().padding(
                                start = gutterPad,
                                top = if (i == 0) 0.2f.gridUnitsAsDp() else 1.25f.gridUnitsAsDp(),
                                bottom = 0.45f.gridUnitsAsDp(),
                            )
                        ) {
                            if (i > 0) {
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
                        val hasMeta = b.name != null || b.stamp
                        Column(
                            Modifier.fillMaxWidth()
                                .padding(
                                    top = if (hasMeta) 1.0f.gridUnitsAsDp() else 0.6f.gridUnitsAsDp(),
                                    bottom = 0.65f.gridUnitsAsDp(),
                                )
                                .pointerInput(b.start, b.text.length) {
                                    detectTapGestures(onTap = { onTapParagraph(it) })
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
                                    val annotated = remember(displayText, spoken, spokenColor, activeAheadColor) {
                                        buildAnnotatedString {
                                            if (spoken > 0) {
                                                withStyle(SpanStyle(color = spokenColor)) { append(displayText.substring(0, spoken)) }
                                            }
                                            if (spoken < displayText.length) {
                                                withStyle(SpanStyle(color = activeAheadColor)) { append(displayText.substring(spoken)) }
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
                                        text = displayText,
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

/** Audio: segmented speed control, circular steppers, Smart Speed and Voice Boost. */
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

/** More: the episode and its show, chapters back on, played, stop. */
class MoreScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val hub = Cast.player
        val ui by hub.ui.collectAsState()
        val data by Cast.lib.state.collectAsState()
        val e = ui.episodeId?.let { data.episodes[it] }
        if (e == null) { LaunchedEffect(this@MoreScreen) { goBack() }; return }
        BackBar(Words.of(S.player_more_options), back = { goBack() })
        Hairline()
        Rows {
            Item(Words.of(S.light_episode_details)) { open { EpisodeScreen(it, e.id) } }
            if (Cast.lib.following(e.podcastId) != null) {
                Item(Words.of(S.player_go_to_show)) { open { ShowScreen(it, e.podcastId) } }
                Item(Words.of(S.player_show_settings)) { open { ShowSettingsScreen(it, e.podcastId) } }
            }
            if (e.skippedChapters.isNotEmpty()) Item(Words.of(S.player_all_chapters_on_action)) {
                Actions.enableAllChapters(e.id); Feedback.show(Words.of(S.player_all_chapters_on)); goBack()
            }
            Item(Words.of(S.player_mark_played)) { Actions.markPlayedFromFeed(e); goBack() }
            Item(Words.of(S.player_stop_playing)) { hub.stop(); goBack() }
        }
    }
}
