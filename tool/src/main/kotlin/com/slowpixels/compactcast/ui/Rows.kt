package com.slowpixels.compactcast.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.edit.WorkService
import com.slowpixels.compactcast.feeds.Net
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.Podcast
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// region Words for rows (the Kompakt's own, from its Common.kt)

fun shortDate(ms: Long): String {
    val days = ((System.currentTimeMillis() - ms) / 86_400_000).toInt()
    return when {
        days <= 0 -> Words.of(S.home_today)
        days == 1 -> Words.of(S.home_yesterday)
        days < 7 -> SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(ms))
        else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ms))
    }
}

/** [shortDate], with the year once it's nearly a year old. */
fun longDate(ms: Long): String =
    if (System.currentTimeMillis() - ms < 300L * 86_400_000) shortDate(ms)
    else SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(ms))

/** An edit waiting to try again: until Gemini's free daily allowance resets, or a quiet retry in a few minutes. */
private fun waitingText(s: com.slowpixels.compactcast.model.EditState) =
    if (s.message == com.slowpixels.compactcast.edit.Gemini.DAILY_LIMIT) Words.of(S.home_wait_daily_limit) else Words.of(S.home_trying_again_soon)

/** "6 cuts · 12 chapters · 1 h 10 min", or what the editor is doing. [withSaved] false where time saved is shown apart. */
fun status(e: Episode, withSaved: Boolean = true): String {
    val s = e.state
    val length = (if (e.isInProgress) e.remaining else e.duration)?.let { if (e.isInProgress) Words.of(S.home_time_left, Clock.minutes(it)) else Clock.minutes(it) }
    return when (s.kind) {
        "queued" -> if ((e.retryAt ?: 0) > System.currentTimeMillis()) waitingText(s)
        else if (WorkService.heldForWifi(e)) Words.of(S.home_waiting_wifi) else {
            val i = WorkService.queue(Cast.lib).indexOfFirst { it.id == e.id }
            if (i <= 0) Words.of(S.home_waiting_next) else Words.of(S.home_waiting_in_line, ordinal(i + 1))
        }
        "running" -> listOfNotNull(
            if (s.progress >= 0) Words.of(S.home_step_percent, s.stepText, (s.progress * 100).toInt()) else s.stepText,
            if (s.eta > 0) Words.of(S.home_about_left, Clock.minutes(maxOf(60.0, s.eta))) else null,
        ).joinToString(" · ")
        "done" -> listOfNotNull(
            if (withSaved) savedText(e) else null,
            if (s.cuts > 0) Words.many(P.home_cuts_count, s.cuts, Words.number(s.cuts))
            else when (WorkService.modeNow(e)) { "asIs" -> Words.of(S.home_mode_as_is); "chapters", "transcript" -> null; else -> Words.of(S.home_no_cuts) },
            if (s.chapters > 0) Words.many(P.home_chapters_count, s.chapters, Words.number(s.chapters)) else null, length,
        ).joinToString(" · ")
        "failed" -> s.messageText
        else -> listOfNotNull(length, if (e.isDownloaded) Words.of(S.home_downloaded) else null).joinToString(" · ")
    }
}

/** A show's name, shortened for lists: "The Diary Of A CEO with Steven Bartlett" → "Diary Of A CEO". */
fun shortShowName(title: String): String = shortNames.getOrPut(title) {
    var t = title.trim()
    t = t.replace(bracketsAtEnd, "")
    t = t.replace(hostedBy, "")
    t = t.replace(afterDash, "")
    t = t.removePrefix("The ")
    t.ifBlank { title }
}

private val shortNames = java.util.concurrent.ConcurrentHashMap<String, String>()
private val bracketsAtEnd = Regex("\\s*[(\\[][^)\\]]*[)\\]]\\s*$")
private val hostedBy = Regex("(?i)\\s+(with|w/|hosted by|featuring)\\s+.*$")
private val afterDash = Regex("\\s+[|–—-]\\s+.*$")

/** The one short status for lists: what's happening to the episode, else how long it is. */
fun brief(e: Episode): String {
    val s = e.state
    val mode = WorkService.modeNow(e)
    return when (s.kind) {
        "queued" -> if ((e.retryAt ?: 0) > System.currentTimeMillis()) waitingText(s)
        else if (WorkService.heldForWifi(e)) Words.of(S.home_waiting_wifi) else {
            val i = WorkService.queue(Cast.lib).indexOfFirst { it.id == e.id }
            if (i <= 0) Words.of(S.home_up_next) else Words.of(S.home_in_line, ordinal(i + 1))
        }
        "running" -> {
            val p = s.progress.coerceIn(0.0, 1.0)
            val overall = when {
                s.step.startsWith("Downloading") -> return Words.of(S.home_downloading_percent, (p * 100).toInt())
                s.step.startsWith("Preparing") -> 0.05 + p * 0.65
                s.step.startsWith("Transcribing with") || s.step.startsWith("Waiting") -> 0.7 + p * 0.15
                s.step.startsWith("Editing") -> 0.9
                else -> 0.03
            }
            Words.of(when (mode) {
                "asIs" -> S.home_getting_percent; "chapters" -> S.home_adding_chapters_percent
                "transcript" -> S.home_transcribing_percent; else -> S.home_editing_percent
            }, (overall * 100).toInt())
        }
        "failed" -> Words.of(S.home_couldnt_finish)
        "done" -> listOfNotNull(
            savedText(e),
            if (e.isInProgress) e.remaining?.let { Words.of(S.home_time_left, Clock.minutes(it)) } else e.duration?.let { Clock.minutes(it) },
        ).joinToString(" · ")
        else -> (if (e.isInProgress) e.remaining?.let { Words.of(S.home_time_left, Clock.minutes(it)) } else e.duration?.let { Clock.minutes(it) }) ?: ""
    }
}

/** "Saves 8 min" for an edited episode. */
fun savedText(e: Episode): String? {
    var saved = e.state.savedSeconds
    if (saved <= 0 && e.state.isDone) {
        val rules = Cast.lib.podcast(e.podcastId)?.rules
        val a = Cast.lib.analysisIfLoaded(e.id)
        if (rules != null && a != null) saved = a.segments.filter { it.isSkipped(rules) }.sumOf { it.duration }
    }
    return when {
        saved >= 60 -> Words.of(S.home_saves, Clock.minutes(saved))
        saved > 0 -> Words.many(P.home_saves_seconds, saved.toInt(), Words.number(saved.toInt()))
        else -> null
    }
}

/** "48 MB" or "1.2 GB". */
fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.getDefault(), "%.1f GB", bytes / 1e9)
    else -> "${maxOf(1, Math.round(bytes / 1e6))} MB"
}

// endregion

// region Rows

/**
 * One episode in a list, as Light's own lists show things: the show and day small and quiet, the title, what's happening
 * to it. On the right, circular PLAY or PAUSE so every episode plays immediately (streaming when not yet downloaded). A
 * tap on the row opens the episode's page for Edit with AI / Download / Stop editing.
 */
@Composable
fun EpisodeRow(e: Episode, open: (String) -> Unit, play: () -> Unit, showPodcast: Boolean = true, showDay: Boolean = false, note: String? = null,
               pickable: Boolean = false, line: Boolean = true, onPick: (() -> Unit)? = null) {
    val podcast = Cast.lib.podcast(e.podcastId)
    val settings by Cast.settings.values.collectAsState()
    val art = settings.feedLook == "art"
    val size = settings.displaySize
    val isSmall = size == "small"
    val isLarge = size == "large"
    val artUnits = settings.rowArtUnits
    val artPx = settings.rowArtPx
    val artCorner = when (size) { "small" -> 4.dp; "large" -> 6.dp; else -> 5.dp }
    val artGap = when (size) { "small" -> 0.7f; "large" -> 0.95f; else -> 0.85f }
    val rowPadV = when (size) { "small" -> 0.42f; "large" -> 0.7f; else -> 0.55f }.gridUnitsAsDp()
    val actionSize = when (size) { "small" -> 2.5f; "large" -> 3.2f; else -> 2.9f }
    val picking = pickable && Pick.on
    val picked = picking && e.id in Pick.ids
    val tap = { if (picking) Pick.toggle(e.id) else open(e.id) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().press(tap, if (pickable && !picking) ({ Pick.start(e.id); onPick?.invoke() }) else null)
            .padding(vertical = rowPadV), verticalAlignment = Alignment.CenterVertically) {
            if (art) {
                Artwork(e.artworkUrl ?: podcast?.artworkUrl, Modifier.size(artUnits.gridUnitsAsDp()), maxPx = artPx, corner = artCorner)
                Spacer(Modifier.width(artGap.gridUnitsAsDp()))
            }
            Column(Modifier.weight(1f).padding(end = 0.75f.gridUnitsAsDp())) {
                val top = listOfNotNull(if (showPodcast) podcast?.let { shortShowName(it.title) } else shortDate(e.pubDate),
                    if (showDay && showPodcast) shortDate(e.pubDate) else null).joinToString(" · ")
                val brief = (note ?: brief(e))
                if (isSmall) {
                    // Compact 2-line block matching the small artwork height 1:1.
                    LightText(e.title, LightTextVariant.Paragraph, lighten = e.played, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val meta = listOf(top.uppercase(), brief).filter { it.isNotBlank() }.joinToString(" · ")
                    if (meta.isNotBlank() || e.explicit) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (e.explicit) ExplicitMark(explicitAlign(lift = false))
                            LightText(meta, LightTextVariant.Detail, Modifier.alignByBaseline(), lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (e.explicit) ExplicitMark(explicitAlign(lift = false))
                        LightText(top.uppercase(), LightTextVariant.Detail, Modifier.alignByBaseline(), lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    LightText(
                        e.title,
                        if (isLarge) LightTextVariant.Subheading else LightTextVariant.Paragraph,
                        lighten = e.played,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (brief.isNotBlank()) {
                        LightText(
                            brief,
                            if (isLarge) LightTextVariant.Fine else LightTextVariant.Detail,
                            lighten = true,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val d = e.duration
                if (e.isInProgress && !e.state.isBusy && d != null && d > 0) {
                    Spacer(Modifier.height((if (isSmall) 0.22f else 0.35f).gridUnitsAsDp()))
                    MiniBar((e.position / d).toFloat(), Modifier.fillMaxWidth(0.68f))
                }
            }
            // Choosing puts the tick where the button was, so nothing moves.
            if (picking) IconButton(if (picked) LightIcons.SELECT_ON else LightIcons.SELECT_OFF,
                Words.of(if (picked) S.light_selected else S.light_not_selected), Modifier.size(maxOf(actionSize.gridUnitsAsDp(), MinTouch))) { Pick.toggle(e.id) }
            else RowAction(e, actionSize, play)
        }
        if (line) Dotted(Modifier.padding(start = if (art) (artUnits + artGap).gridUnitsAsDp() else 0.dp))
    }
}

/** Artwork beside an episode row, in grid units: the Kompakt's picture at the margin. */
const val ROW_ART = 4.5f

/**
 * Choosing several episodes, as on the Kompakt: press and hold one to start, tap others to tick them, then Played or
 * Delete at the foot. One choice at a time across the lists; switching list or ✕ ends it.
 */
object Pick {
    var ids by androidx.compose.runtime.mutableStateOf(emptySet<String>())
        private set
    var on by androidx.compose.runtime.mutableStateOf(false)
        private set
    fun start(id: String) { ids = setOf(id); on = true }
    fun toggle(id: String) { ids = if (id in ids) ids - id else ids + id }
    fun all(list: Collection<String>) { ids = if (ids.containsAll(list)) emptySet() else list.toSet() }
    /** Only what's still in the list on screen stays chosen: an episode that leaves it (played to the end, cleaned up) is let go. */
    fun keepOnly(list: Collection<String>) { if (!list.containsAll(ids)) ids = ids intersect list.toSet() }
    fun end() { on = false; ids = emptySet() }
}

/** The row's tactile control: circular Play/Pause (solid when loaded/playing) for instant playback on every playable episode. */
@Composable
fun RowAction(e: Episode, sizeUnits: Float = 3.2f, play: () -> Unit) {
    val ui by Cast.player.loaded.collectAsState()
    val current = ui.episodeId == e.id
    if (!e.canPlay && !current) return
    // The drawing keeps its size; the place to tap is at least 48 dp.
    val mod = Modifier.size(maxOf(sizeUnits.gridUnitsAsDp(), MinTouch))
    val diameter = (sizeUnits * 0.80f).gridUnitsAsDp()
    if (current && ui.playing) {
        CirclePlayButton(playing = true, label = Words.of(S.common_pause), modifier = mod, filled = true, diameter = diameter) { Cast.player.toggle() }
    } else {
        CirclePlayButton(playing = false, label = Words.of(S.common_play), modifier = mod, filled = current, diameter = diameter) {
            if (current) Cast.player.toggle() else play()
        }
    }
}

@Composable
fun IconButton(icon: com.thelightphone.sdk.ui.LightIconConfiguration, label: String, modifier: Modifier = Modifier, size: Float = 2f, onClick: () -> Unit) {
    Box(modifier.defaultMinSize(minWidth = MinTouch, minHeight = MinTouch).lightClickable(onClick = onClick)
        .semantics { contentDescription = label; role = Role.Button }, contentAlignment = Alignment.Center) {
        LightIcon(icon, size = size, contentDescription = null)
    }
}

@Composable
fun WordButton(word: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.defaultMinSize(minWidth = MinTouch, minHeight = MinTouch).lightClickable(onClick = onClick).semantics { role = Role.Button },
        contentAlignment = Alignment.Center) {
        LightText(word, LightTextVariant.Copy, Modifier.padding(vertical = 0.75f.gridUnitsAsDp(), horizontal = 0.25f.gridUnitsAsDp()), underline = true)
    }
}

/** A show in a list: its picture, its name, and what's done to it. */
@Composable
fun ShowRow(p: Podcast, detail: String, art: Boolean = true, line: Boolean = true, onClick: () -> Unit) {
    val settings by Cast.settings.values.collectAsState()
    val size = settings.displaySize
    val isSmall = size == "small"
    val isLarge = size == "large"
    val artUnits = settings.rowArtUnits
    val artPx = settings.rowArtPx
    val artCorner = when (size) { "small" -> 4.dp; "large" -> 6.dp; else -> 5.dp }
    val artGap = when (size) { "small" -> 0.7f; "large" -> 0.95f; else -> 0.85f }
    val rowPadV = when (size) { "small" -> 0.36f; "large" -> 0.6f; else -> 0.48f }.gridUnitsAsDp()
    val titleVariant = if (isLarge) LightTextVariant.Subheading else LightTextVariant.Paragraph
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().press(onClick).padding(vertical = rowPadV), verticalAlignment = Alignment.CenterVertically) {
            if (art) {
                Artwork(p.artworkUrl, Modifier.size(artUnits.gridUnitsAsDp()), maxPx = artPx, corner = artCorner)
                Spacer(Modifier.width(artGap.gridUnitsAsDp()))
            }
            Column(Modifier.weight(1f).padding(end = 0.5f.gridUnitsAsDp())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (p.explicit) ExplicitMark(explicitAlign(lift = isLarge), variant = titleVariant)
                    LightText(p.title, titleVariant, Modifier.alignByBaseline(), maxLines = if (isSmall) 1 else 2, overflow = TextOverflow.Ellipsis)
                }
                if (detail.isNotBlank()) LightText(detail, if (isLarge) LightTextVariant.Fine else LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            GlyphIcon(Glyph.CHEVRON, size = 1.2f.gridUnitsAsDp(), alpha = 0.4f)
        }
        if (line) Dotted(Modifier.padding(start = if (art) (artUnits + artGap).gridUnitsAsDp() else 0.dp))
    }
}

/** Aligns an [ExplicitMark] with the first line's baseline of the [LightText] beside it (stays on line 1 when titles wrap). */
internal fun RowScope.explicitAlign(lift: Boolean = true): Modifier =
    Modifier.alignBy { if (lift) it.measuredHeight + it.measuredHeight / 14 else it.measuredHeight }

/** The mark for explicit that Apple Podcasts and Spotify use: an E in a crisp rounded square, read out as "Explicit". */
@Composable
fun ExplicitMark(
    modifier: Modifier = Modifier,
    variant: LightTextVariant = LightTextVariant.Detail,
) {
    val c = LightThemeTokens.colors
    val (units, gapUnits, corner) = when (variant) {
        LightTextVariant.Copy, LightTextVariant.Subheading -> Triple(0.98f, 0.40f, 3.dp)
        LightTextVariant.Fine -> Triple(0.88f, 0.36f, 2.5.dp)
        else -> Triple(0.76f, 0.32f, 2.dp)
    }
    val boxSize = units.gridUnitsAsDp()
    val fontSize = with(LocalDensity.current) { (boxSize * 0.78f).toSp() }
    val shape = RoundedCornerShape(corner)
    Box(
        modifier
            .padding(end = gapUnits.gridUnitsAsDp())
            .size(boxSize)
            .clip(shape)
            .background(c.content, shape)
            .semantics { contentDescription = Words.of(S.home_explicit) },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "E",
            style = TextStyle(
                fontFamily = LightThemeTokens.typography.detail.fontFamily,
                fontSize = fontSize,
                lineHeight = fontSize,
                fontWeight = FontWeight.Bold,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
            color = c.background,
            maxLines = 1,
        )
    }
}

/** Light's progress line: a thin track with the part done thick on it. */
@Composable
fun Progress(fraction: Float, modifier: Modifier = Modifier) {
    val c = LightThemeTokens.colors
    Box(modifier.height(0.5f.gridUnitsAsDp()), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.contentSecondary))
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(0.35f.gridUnitsAsDp()).background(c.content))
    }
}

/**
 * The small player above the foot of the home screens: mini rounded artwork, show + episode title, sleek progress pill,
 * and circular solid Play/Pause button. Separated from scrolling lists above by a crisp top ink rule.
 */
@Composable
fun SmallPlayer(open: () -> Unit) {
    val ui by Cast.player.ui.collectAsState()
    val id = ui.episodeId ?: return
    val e = Cast.lib.episode(id) ?: return
    val podcast = Cast.lib.podcast(e.podcastId)
    val c = LightThemeTokens.colors
    val d = ui.duration
    val frac = if (d > 0) (ui.position / d).toFloat().coerceIn(0f, 1f) else 0f
    Column(Modifier.fillMaxWidth().background(c.background)) {
        Box(Modifier.fillMaxWidth().height(1.5.dp).background(c.content))
        Row(
            Modifier.fillMaxWidth().padding(
                start = 0.9f.gridUnitsAsDp(),
                end = 0.75f.gridUnitsAsDp(),
                top = 0.45f.gridUnitsAsDp(),
                bottom = 0.45f.gridUnitsAsDp(),
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).press(open).semantics(mergeDescendants = true) { role = Role.Button },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(e.artworkUrl ?: podcast?.artworkUrl, Modifier.size(2.85f.gridUnitsAsDp()), maxPx = ROW_ART_PX, corner = 5.dp)
                Spacer(Modifier.width(0.75f.gridUnitsAsDp()))
                Column(Modifier.weight(1f).padding(end = 0.75f.gridUnitsAsDp())) {
                    LightText((podcast?.let { shortShowName(it.title) } ?: "").uppercase(), LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    LightText(e.title, LightTextVariant.Copy, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (frac > 0f) {
                        Spacer(Modifier.height(0.25f.gridUnitsAsDp()))
                        MiniBar(frac, Modifier.fillMaxWidth(), height = 0.34f.gridUnitsAsDp())
                    }
                }
            }
            CirclePlayButton(
                playing = ui.playing,
                label = Words.of(if (ui.playing) S.common_pause else S.common_play),
                modifier = Modifier.size(MinTouch),
                filled = true,
                diameter = 2.65f.gridUnitsAsDp(),
            ) { Cast.player.toggle() }
        }
    }
}

// endregion

// region Artwork

/**
 * Show artwork, fetched once into the tool's cache folder and shown in greys: Light's tools are black and white, and a
 * show's picture in colour would be the only colour on the phone.
 */
object ArtCache {
    private val memory = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    val grey = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

    fun cached(url: String, maxPx: Int): ImageBitmap? = memory.get("$url@$maxPx")

    private val fetching = java.util.concurrent.ConcurrentHashMap<String, Any>()

    suspend fun load(url: String, maxPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = "$url@$maxPx"
        memory.get(key)?.let { return@withContext it }
        runCatching {
            val name = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
            val file = File(File(Cast.cacheDir, "art").apply { mkdirs() }, name)
            synchronized(fetching.getOrPut(name) { Any() }) {
                if (!file.exists() || file.length() == 0L) {
                    val tmp = File(file.path + ".part")
                    runCatching { tmp.writeBytes(Net.getBytes(url)); if (!tmp.renameTo(file)) tmp.delete() }.onFailure { tmp.delete() }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxPx) sample *= 2
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
                ?: run { file.delete(); null }
        }.getOrNull()?.also { memory.put(key, it) }
    }
}

/** Square artwork, in greys, with refined rounded corners and subtle frame; the frame alone until it loads. */
@Composable
fun Artwork(url: String?, modifier: Modifier, maxPx: Int = 720, corner: Dp = 6.dp) {
    val image by produceState(url?.let { ArtCache.cached(it, maxPx) }, url) { value = url?.let { ArtCache.load(it, maxPx) } }
    val line = LightThemeTokens.colors.content.copy(alpha = 0.30f)
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(corner)
    Box(modifier.clip(shape).border(1.dp, line, shape)) {
        image?.let {
            val square = kotlin.math.abs(it.width - it.height) <= maxOf(it.width, it.height) / 50
            Image(it, contentDescription = null, contentScale = if (square) ContentScale.Crop else ContentScale.Fit, colorFilter = ArtCache.grey,
                modifier = Modifier.matchParentSize())
        }
    }
}

const val ROW_ART_PX = 160

// endregion
