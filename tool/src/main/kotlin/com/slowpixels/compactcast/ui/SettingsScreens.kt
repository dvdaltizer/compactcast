package com.slowpixels.compactcast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun secondsText(n: Int) = Words.many(P.settings_seconds, n, Words.number(n))
private fun refreshLabel(h: Int) = Words.many(P.settings_every_hours, h, Words.number(h))
private val feedOrders: List<Pair<String, Int>> get() = listOf("newest" to S.settings_order_newest, "oldest" to S.settings_order_oldest,
    "shortest" to S.settings_order_shortest, "show" to S.settings_order_show)

/** The page LightOS's way: dark, or light (a tool can't follow LightOS's own setting, so it offers its own). */
fun applyPage(light: Boolean) = if (light) LightThemeController.setLightTheme() else LightThemeController.setDarkTheme()

/**
 * Settings, as the Kompakt has it: a short list of one-line rows, each opening its own screen, and search at the top.
 * Playback, My Feed, Display, About.
 */
class SettingsScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        BackBar(Words.of(S.common_settings), back = { goBack() },
            right = LightBarButton.LightIcon(LightIcons.SEARCH, onClick = { open { SettingsSearchScreen(it) } }, contentDescription = Words.of(S.settings_search)))
        Hairline()
        Rows(rowsPlace) {
            val speed = if (kotlin.math.abs(settings.speed - 1f) < 0.01f) null else speedText(settings.speed)
            Item(Words.of(S.settings_playback), detail = listOfNotNull(speed, Words.of(S.settings_playback_back_value, settings.skipBack),
                Words.of(S.settings_playback_ahead_value, settings.skipForward)).joinToString(" · "), leading = Glyph.PLAYBACK, chevron = true) { open { PlaybackSettingsScreen(it) } }
            Dotted()
            Item(Words.of(S.settings_tab_my_feed), detail = feedSummary(), leading = Glyph.FEED, chevron = true) { open { FeedSettingsScreen(it) } }
            Dotted()
            Item(Words.of(S.settings_display), detail = Words.of(if (settings.lightPage) S.light_page_light else S.light_page_dark), leading = Glyph.DISPLAY, chevron = true) { open { DisplayScreen(it) } }
            Dotted()
            Item(Words.of(S.settings_about), detail = "CompactCast ${Cast.VERSION}", leading = Glyph.ABOUT, chevron = true) { open { AboutScreen(it) } }
        }
    }
}

private fun feedSummary(): String {
    val s = Cast.settings.v
    return listOfNotNull(Words.of(feedOrders.firstOrNull { it.first == s.feedSort }?.second ?: S.settings_order_newest),
        if (s.wifiOnly) Words.of(S.settings_wifi_only) else null, if (s.hideExplicit) Words.of(S.light_explicit_hidden) else null).joinToString(" · ")
}

/** Picking one of several (speed, skip lengths, order…): the one in use underlined; a choice goes back. */
class PickScreen(sealed: SealedLightActivity, private val which: String) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        val s = Cast.settings
        fun done() = goBack()
        BackBar(Words.of(when (which) {
            "speed" -> S.settings_speed
            "skipBack" -> S.settings_skip_back
            "skipAhead" -> S.settings_skip_ahead
            "order" -> S.settings_order
            "perShow" -> S.settings_per_show
            "newEpisodes" -> S.home_show_new_episodes
            else -> S.settings_check_new
        }), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            when (which) {
                "speed" -> for (v in listOf(0.8f, 1f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2f, 2.5f)) Choice(if (v == 1f) Words.of(S.settings_speed_normal) else speedText(v), kotlin.math.abs(settings.speed - v) < 0.01f) {
                    s.update { it.copy(speed = v) }
                    val p = Cast.player.ui.value.episodeId?.let { Cast.lib.episode(it) }?.let { Cast.lib.podcast(it.podcastId) }
                    if (p?.rules?.speed == null) Cast.player.setSpeed(v)
                    done()
                }
                "skipBack" -> for (b in listOf(5, 10, 15, 30, 45, 60)) Choice(secondsText(b), settings.skipBack == b) { s.update { it.copy(skipBack = b) }; done() }
                "skipAhead" -> for (f in listOf(10, 15, 30, 45, 60, 90)) Choice(secondsText(f), settings.skipForward == f) { s.update { it.copy(skipForward = f) }; done() }
                "order" -> for ((v, label) in feedOrders) Choice(Words.of(label), settings.feedSort == v) { s.update { it.copy(feedSort = v) }; done() }
                "perShow" -> for (n in listOf(1, 2, 3, 5, 10, -1)) Choice(if (n < 0) Words.of(S.settings_per_show_all) else "$n", settings.feedLimit == n) { s.update { it.copy(feedLimit = n) }; done() }
                "newEpisodes" -> {
                    Note(Words.of(S.settings_new_episodes_note), lighten = true)
                    for ((v, detail) in listOf("auto" to S.home_new_auto_as_is, "ask" to S.home_new_ask_detail, "ignore" to S.home_new_ignore_detail))
                        Choice(policyLabel(v), settings.newEpisodes == v, Words.of(detail)) {
                            s.update { it.copy(newEpisodes = v) }
                            Cast.lib.setNewEpisodesForAll(v)
                            done()
                        }
                }
                else -> for (h in listOf(1, 2, 4, 8, 12, 24)) Choice(refreshLabel(h), settings.refreshHours == h) {
                    s.update { it.copy(refreshHours = h) }
                    Cast.context?.let { com.slowpixels.compactcast.Jobs.scheduleRefresh(it) }
                    done()
                }
            }
        }
    }
}

class PlaybackSettingsScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        BackBar(Words.of(S.settings_playback), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            Item(Words.of(S.settings_speed), if (kotlin.math.abs(settings.speed - 1f) < 0.01f) Words.of(S.settings_speed_normal) else speedText(settings.speed)) { open { PickScreen(it, "speed") } }
            Item(Words.of(S.settings_skip_back), secondsText(settings.skipBack)) { open { PickScreen(it, "skipBack") } }
            Item(Words.of(S.settings_skip_ahead), secondsText(settings.skipForward)) { open { PickScreen(it, "skipAhead") } }
            Toggle(Words.of(S.settings_smart_speed), settings.smartSpeed, Words.of(S.settings_smart_speed_detail)) { on ->
                Cast.settings.update { it.copy(smartSpeed = on) }; Cast.player.setSmartSpeed(on)
            }
            Toggle(Words.of(S.player_voice_boost), settings.voiceBoost, Words.of(S.player_voice_boost_detail)) { on ->
                Cast.settings.update { it.copy(voiceBoost = on) }; Cast.player.setVoiceBoost(on)
            }
            Toggle(Words.of(S.settings_play_next), settings.continuousPlayback) { on -> Cast.settings.update { it.copy(continuousPlayback = on) } }
            Toggle(Words.of(S.settings_full_time), settings.showEpisodeTime, Words.of(S.settings_full_time_detail)) { on -> Cast.settings.update { it.copy(showEpisodeTime = on) } }
        }
    }
}

class FeedSettingsScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        BackBar(Words.of(S.settings_tab_my_feed), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            Item(Words.of(S.settings_order), Words.of(feedOrders.firstOrNull { it.first == settings.feedSort }?.second ?: S.settings_order_newest)) { open { PickScreen(it, "order") } }
            Item(Words.of(S.settings_per_show), if (settings.feedLimit < 0) Words.of(S.settings_per_show_all) else "${settings.feedLimit}") { open { PickScreen(it, "perShow") } }
            Toggle(Words.of(S.settings_group_feed), settings.groupFeed) { on -> Cast.settings.update { it.copy(groupFeed = on) } }
            Item(Words.of(S.home_show_new_episodes), policyLabel(settings.newEpisodes)) { open { PickScreen(it, "newEpisodes") } }
            Item(Words.of(S.settings_check_new), refreshLabel(settings.refreshHours)) { open { PickScreen(it, "refresh") } }
            Toggle(Words.of(S.settings_wifi_only), settings.wifiOnly, Words.of(S.settings_wifi_only_detail)) { on -> Cast.settings.update { it.copy(wifiOnly = on) } }
            Toggle(Words.of(S.settings_hide_explicit), settings.hideExplicit, Words.of(S.settings_hide_explicit_detail)) { on -> Cast.settings.update { it.copy(hideExplicit = on) } }
        }
    }
}

/** Display: visual Dark / Light preview cards plus live-updating artwork mockups. */
class DisplayScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val settings by Cast.settings.values.collectAsState()
        BackBar(Words.of(S.settings_display), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            LightText(
                Words.of(S.light_page).uppercase(),
                LightTextVariant.Detail,
                Modifier.fillMaxWidth().padding(top = 0.55f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()).semantics { heading() },
                lighten = true,
            )
            Spacer(Modifier.height(0.25f.gridUnitsAsDp()))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.85f.gridUnitsAsDp())) {
                ThemePreviewCard(
                    label = Words.of(S.light_page_dark),
                    darkPreview = true,
                    showArt = settings.playerArt,
                    selected = !settings.lightPage,
                    modifier = Modifier.weight(1f),
                ) { Cast.settings.update { it.copy(lightPage = false) }; applyPage(false) }
                ThemePreviewCard(
                    label = Words.of(S.light_page_light),
                    darkPreview = false,
                    showArt = settings.playerArt,
                    selected = settings.lightPage,
                    modifier = Modifier.weight(1f),
                ) { Cast.settings.update { it.copy(lightPage = true) }; applyPage(true) }
            }
            Spacer(Modifier.height(0.55f.gridUnitsAsDp()))
            Dotted()
            DisplaySizeSelector(
                selected = settings.displaySize,
                onSelect = { size -> Cast.settings.update { it.copy(displaySize = size) } },
            )
            Dotted()
            ArtworkPreviewToggle(
                label = Words.of(S.settings_art_player),
                detail = Words.of(S.settings_art_player_detail),
                checked = settings.playerArt,
                onCheckedChange = { on -> Cast.settings.update { it.copy(playerArt = on) } },
            ) { PlayerLayoutMock(showArt = settings.playerArt) }
            Dotted()
            ArtworkPreviewToggle(
                label = Words.of(S.settings_art_feed),
                checked = settings.feedLook == "art",
                onCheckedChange = { on -> Cast.settings.update { it.copy(feedLook = if (on) "art" else "list") } },
            ) { FeedLayoutMock(showArt = settings.feedLook == "art", displaySize = settings.displaySize) }
            Dotted()
            ArtworkPreviewToggle(
                label = Words.of(S.settings_art_shows),
                checked = settings.showsLook == "art",
                onCheckedChange = { on -> Cast.settings.update { it.copy(showsLook = if (on) "art" else "list") } },
            ) { ShowsLayoutMock(showArt = settings.showsLook == "art", displaySize = settings.displaySize) }
        }
    }
}

/** Small / Medium / Large for artwork and grid sizing on Settings › Display, the chosen one underlined. */
@Composable
private fun DisplaySizeSelector(selected: String, onSelect: (String) -> Unit) {
    val colors = LightThemeTokens.colors
    val choices = listOf(
        "small" to Words.of(S.light_size_small),
        "medium" to Words.of(S.light_size_medium),
        "large" to Words.of(S.light_size_large),
    )
    Column(Modifier.fillMaxWidth().padding(vertical = 0.55f.gridUnitsAsDp())) {
        LightText(
            Words.of(S.light_display_size).uppercase(),
            LightTextVariant.Detail,
            Modifier.fillMaxWidth().padding(bottom = 0.4f.gridUnitsAsDp()).semantics { heading() },
            lighten = true,
        )
        ChoiceRow(choices, selected, onSelect)
    }
}

/** Miniature graphical Dark/Light preview tile for Settings › Display, synced with player artwork. */
@Composable
private fun ThemePreviewCard(
    label: String,
    darkPreview: Boolean,
    showArt: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val cardBg = if (darkPreview) Color.Black else Color.White
    val cardFg = if (darkPreview) Color.White else Color.Black
    val shape = RoundedCornerShape(10.dp)
    val innerShape = RoundedCornerShape(7.dp)
    val outerBorder = if (selected) colors.content else colors.content.copy(alpha = 0.35f)
    Column(
        modifier
            .clip(shape)
            .border(if (selected) 2.5.dp else 1.dp, outerBorder, shape)
            .lightClickable(onClick = onClick)
            .semantics(mergeDescendants = true) { role = Role.Tab; this.selected = selected }
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.4f.gridUnitsAsDp())
                .clip(innerShape)
                .background(cardBg, innerShape)
                .border(1.dp, cardFg.copy(alpha = 0.30f), innerShape),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                drawPlayerMock(ink = cardFg, bg = cardBg, showArt = showArt, maxContentWidth = size.height * 1.15f)
            }
        }
        Spacer(Modifier.height(0.35f.gridUnitsAsDp()))
        LightText(label.uppercase(), LightTextVariant.Detail, underline = selected)
        Spacer(Modifier.height(0.12f.gridUnitsAsDp()))
    }
}

/** Tactile Display setting row with a live miniature Light Phone screen preview on the left and a pill switch on the right. */
@Composable
private fun ArtworkPreviewToggle(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    detail: String? = null,
    preview: @Composable () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val frameShape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .lightClickable(onClick = { onCheckedChange(!checked) })
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                stateDescription = Words.of(if (checked) S.common_on else S.common_off)
            }
            .padding(vertical = 0.42f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = 4.5f.gridUnitsAsDp(), height = 4.4f.gridUnitsAsDp())
                .clip(frameShape)
                .background(colors.background, frameShape)
                .border(1.25.dp, colors.content.copy(alpha = 0.55f), frameShape),
        ) {
            preview()
        }
        Spacer(Modifier.width(0.85f.gridUnitsAsDp()))
        Column(Modifier.weight(1f).padding(end = 0.75f.gridUnitsAsDp())) {
            LightText(label.uppercase(), LightTextVariant.Copy, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) {
                LightText(detail, LightTextVariant.Fine, lighten = true, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        LightSwitch(checked)
    }
}

/** Live miniature Now Playing screen mockup: square cover-art emblem when ON, centered title stack when OFF. */
@Composable
private fun PlayerLayoutMock(showArt: Boolean) {
    val colors = LightThemeTokens.colors
    Canvas(Modifier.fillMaxSize()) {
        drawPlayerMock(ink = colors.content, bg = colors.background, showArt = showArt)
    }
}

/** Live miniature My Feed mockup: artwork-led rows scaled to Small/Medium/Large when ON, 3 text-only rows when OFF. */
@Composable
private fun FeedLayoutMock(showArt: Boolean, displaySize: String) {
    val colors = LightThemeTokens.colors
    Canvas(Modifier.fillMaxSize()) {
        val ink = colors.content
        val bg = colors.background
        val w = size.width
        val h = size.height
        val padH = w * 0.075f
        val padV = h * 0.075f
        val innerW = w - padH * 2f
        val innerH = h - padV * 2f
        val divider = ink.copy(alpha = 0.25f)
        val dividerStroke = 0.9.dp.toPx()

        if (showArt) {
            val rowCount = when (displaySize) { "small" -> 4; "large" -> 2; else -> 3 }
            val rowH = innerH / rowCount
            val artSide = when (displaySize) {
                "small" -> minOf(rowH * 0.62f, innerW * 0.16f)
                "large" -> minOf(rowH * 0.64f, innerW * 0.30f)
                else -> minOf(rowH * 0.62f, innerW * 0.21f)
            }
            val playR = minOf(rowH * (if (displaySize == "large") 0.16f else 0.21f), innerW * (if (displaySize == "small") 0.062f else 0.075f))
            val gap = w * (if (displaySize == "small") 0.044f else 0.052f)
            val textLeft = padH + artSide + gap
            val textMaxW = (w - padH - playR * 2f - gap - textLeft).coerceAtLeast(4f)
            val titleH = (h * (when (displaySize) { "small" -> 0.028f; "large" -> 0.042f; else -> 0.034f })).coerceAtLeast(1.5.dp.toPx())
            val subH = (h * (when (displaySize) { "small" -> 0.020f; "large" -> 0.030f; else -> 0.024f })).coerceAtLeast(1.1.dp.toPx())
            val textGap = h * (when (displaySize) { "small" -> 0.024f; "large" -> 0.042f; else -> 0.032f })
            val widths = arrayOf(0.94f to 0.66f, 0.78f to 0.54f, 0.86f to 0.60f, 0.72f to 0.48f)

            for (i in 0 until rowCount) {
                val rowTop = padV + i * rowH
                val cy = rowTop + rowH / 2f
                drawCoverArtTile(padH, cy - artSide / 2f, artSide, ink, (when (displaySize) { "small" -> 1.8f; "large" -> 3f; else -> 2.2f }).dp.toPx(), variant = i % 4)
                val textTop = cy - (titleH + textGap + subH) / 2f
                drawPillBar(textLeft, textTop, textMaxW * widths[i].first, titleH, ink.copy(alpha = 0.92f))
                drawPillBar(textLeft, textTop + titleH + textGap, textMaxW * widths[i].second, subH, ink.copy(alpha = 0.42f))
                drawMiniPlayCircle(w - padH - playR, cy, playR, ink, bg, filled = false)
                if (i < rowCount - 1) {
                    val y = padV + (i + 1) * rowH
                    drawLine(divider, Offset(padH, y), Offset(w - padH, y), strokeWidth = dividerStroke)
                }
            }
        } else {
            val rowH = innerH / 3f
            val playR = minOf(rowH * 0.21f, innerW * 0.072f)
            val textMaxW = (innerW - playR * 2f - w * 0.065f).coerceAtLeast(4f)
            val titleH = (h * 0.038f).coerceAtLeast(1.8.dp.toPx())
            val subH = (h * 0.026f).coerceAtLeast(1.2.dp.toPx())
            val textGap = h * 0.036f
            val widths = arrayOf(0.88f to 0.58f, 0.72f to 0.46f, 0.82f to 0.62f)

            for (i in 0..2) {
                val rowTop = padV + i * rowH
                val cy = rowTop + rowH / 2f
                val textTop = cy - (titleH + textGap + subH) / 2f
                drawPillBar(padH, textTop, textMaxW * widths[i].first, titleH, ink.copy(alpha = 0.92f))
                drawPillBar(padH, textTop + titleH + textGap, textMaxW * widths[i].second, subH, ink.copy(alpha = 0.42f))
                drawMiniPlayCircle(w - padH - playR, cy, playR, ink, bg, filled = false)
                if (i < 2) {
                    val y = padV + (i + 1) * rowH
                    drawLine(divider, Offset(padH, y), Offset(w - padH, y), strokeWidth = dividerStroke)
                }
            }
        }
    }
}

/** Live miniature Shows mockup: 4x4 (small), 3x3 (medium), or 2x2 (large) when ON; 3 text rows when OFF. */
@Composable
private fun ShowsLayoutMock(showArt: Boolean, displaySize: String) {
    val colors = LightThemeTokens.colors
    Canvas(Modifier.fillMaxSize()) {
        val ink = colors.content
        val bg = colors.background
        val w = size.width
        val h = size.height

        if (showArt) {
            when (displaySize) {
                "small" -> {
                    val pad = minOf(w, h) * 0.068f
                    val gap = minOf(w, h) * 0.042f
                    val side = minOf((w - pad * 2f - gap * 3f) / 4f, (h - pad * 2f - gap * 3f) / 4f)
                    val gridW = side * 4f + gap * 3f
                    val gridH = side * 4f + gap * 3f
                    val startX = (w - gridW) / 2f
                    val startY = (h - gridH) / 2f
                    for (row in 0..3) {
                        for (col in 0..3) {
                            val idx = row * 4 + col
                            val x = startX + col * (side + gap)
                            val y = startY + row * (side + gap)
                            drawCoverArtTile(x, y, side, ink, 1.6.dp.toPx(), variant = idx % 4)
                            if (idx == 0) {
                                val badgeR = (side * 0.16f).coerceAtLeast(1.2.dp.toPx())
                                val bx = x + side - badgeR * 0.85f
                                val by = y + badgeR * 0.85f
                                drawCircle(bg, radius = badgeR + 0.8.dp.toPx(), center = Offset(bx, by))
                                drawCircle(ink, radius = badgeR, center = Offset(bx, by))
                            }
                        }
                    }
                }
                "large" -> {
                    val padV = h * 0.075f
                    val rowGap = h * 0.065f
                    val colGap = w * 0.085f
                    val titleGap = h * 0.030f
                    val titleH = (h * 0.028f).coerceAtLeast(1.4.dp.toPx())
                    val cellH = (h - padV * 2f - rowGap) / 2f
                    val side = minOf(cellH - titleGap - titleH, (w - padV * 2f - colGap) / 2f)
                    val gridW = side * 2f + colGap
                    val startX = (w - gridW) / 2f
                    val titleFracs = floatArrayOf(0.78f, 0.62f, 0.86f, 0.70f)

                    for (row in 0..1) {
                        for (col in 0..1) {
                            val idx = row * 2 + col
                            val x = startX + col * (side + colGap)
                            val y = padV + row * (cellH + rowGap)
                            drawCoverArtTile(x, y, side, ink, 3.2.dp.toPx(), variant = idx)
                            if (idx == 0) {
                                val badgeR = (side * 0.095f).coerceAtLeast(1.7.dp.toPx())
                                val haloR = badgeR + 1.1.dp.toPx()
                                val bx = x + side - badgeR * 0.9f
                                val by = y + badgeR * 0.9f
                                drawCircle(bg, radius = haloR, center = Offset(bx, by))
                                drawCircle(ink, radius = badgeR, center = Offset(bx, by))
                            }
                            drawPillBar(x, y + side + titleGap, side * titleFracs[idx], titleH, ink.copy(alpha = 0.85f))
                        }
                    }
                }
                else -> {
                    val pad = minOf(w, h) * 0.075f
                    val gap = minOf(w, h) * 0.055f
                    val side = minOf((w - pad * 2f - gap * 2f) / 3f, (h - pad * 2f - gap * 2f) / 3f)
                    val gridW = side * 3f + gap * 2f
                    val gridH = side * 3f + gap * 2f
                    val startX = (w - gridW) / 2f
                    val startY = (h - gridH) / 2f
                    for (row in 0..2) {
                        for (col in 0..2) {
                            val idx = row * 3 + col
                            val x = startX + col * (side + gap)
                            val y = startY + row * (side + gap)
                            drawCoverArtTile(x, y, side, ink, 2.2.dp.toPx(), variant = idx % 4)
                            if (idx == 0) {
                                val badgeR = (side * 0.13f).coerceAtLeast(1.4.dp.toPx())
                                val bx = x + side - badgeR * 0.85f
                                val by = y + badgeR * 0.85f
                                drawCircle(bg, radius = badgeR + 0.9.dp.toPx(), center = Offset(bx, by))
                                drawCircle(ink, radius = badgeR, center = Offset(bx, by))
                            }
                        }
                    }
                }
            }
        } else {
            val padH = w * 0.075f
            val padV = h * 0.075f
            val innerW = w - padH * 2f
            val innerH = h - padV * 2f
            val rowH = innerH / 3f
            val divider = ink.copy(alpha = 0.25f)
            val dividerStroke = 0.9.dp.toPx()
            val chevW = w * 0.042f
            val chevH = h * 0.052f
            val chevStroke = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val textMaxW = (innerW - chevW - w * 0.08f).coerceAtLeast(4f)
            val titleH = (h * 0.038f).coerceAtLeast(1.8.dp.toPx())
            val subH = (h * 0.026f).coerceAtLeast(1.2.dp.toPx())
            val textGap = h * 0.036f
            val widths = arrayOf(0.80f to 0.52f, 0.66f to 0.42f, 0.88f to 0.58f)

            for (i in 0..2) {
                val rowTop = padV + i * rowH
                val cy = rowTop + rowH / 2f
                val textTop = cy - (titleH + textGap + subH) / 2f
                drawPillBar(padH, textTop, textMaxW * widths[i].first, titleH, ink.copy(alpha = 0.92f))
                drawPillBar(padH, textTop + titleH + textGap, textMaxW * widths[i].second, subH, ink.copy(alpha = 0.42f))
                val cx = w - padH - chevW
                val chev = Path().apply {
                    moveTo(cx, cy - chevH / 2f)
                    lineTo(cx + chevW, cy)
                    lineTo(cx, cy + chevH / 2f)
                }
                drawPath(chev, ink.copy(alpha = 0.42f), style = chevStroke)
                if (i < 2) {
                    val y = padV + (i + 1) * rowH
                    drawLine(divider, Offset(padH, y), Offset(w - padH, y), strokeWidth = dividerStroke)
                }
            }
        }
    }
}

/** Shared miniature Now Playing renderer used by both PlayerLayoutMock and the Dark/Light ThemePreviewCards. */
private fun DrawScope.drawPlayerMock(ink: Color, bg: Color, showArt: Boolean, maxContentWidth: Float = size.width) {
    val h = size.height
    val cx = size.width / 2f
    val contentW = minOf(size.width, maxContentWidth)
    val padV = h * 0.075f
    val innerW = contentW * 0.80f
    val left = cx - innerW / 2f

    // Hero zone: ~46% height so lower controls stay locked in place when toggling artwork ON/OFF.
    val heroTop = padV
    val heroH = h * 0.46f
    val heroBottom = heroTop + heroH
    val heroCenterY = heroTop + heroH / 2f
    if (showArt) {
        val artSide = minOf(heroH, innerW * 0.62f)
        drawCoverArtTile(cx - artSide / 2f, heroCenterY - artSide / 2f, artSide, ink, 4.dp.toPx(), variant = 0)
    } else {
        val showH = (h * 0.026f).coerceAtLeast(1.2.dp.toPx())
        val titleH = (h * 0.048f).coerceAtLeast(2.dp.toPx())
        val gap1 = h * 0.055f
        val gap2 = h * 0.042f
        val stackH = showH + gap1 + titleH + gap2 + titleH
        val stackTop = heroCenterY - stackH / 2f
        val showW = innerW * 0.40f
        val title1W = innerW * 0.86f
        val title2W = innerW * 0.62f
        drawPillBar(cx - showW / 2f, stackTop, showW, showH, ink.copy(alpha = 0.45f))
        drawPillBar(cx - title1W / 2f, stackTop + showH + gap1, title1W, titleH, ink)
        drawPillBar(cx - title2W / 2f, stackTop + showH + gap1 + titleH + gap2, title2W, titleH, ink)
    }

    // Thin chapter pill outline
    val chapTop = heroBottom + h * 0.055f
    val chapH = (h * 0.068f).coerceAtLeast(3.dp.toPx())
    val chapW = innerW * 0.56f
    val chapR = CornerRadius(chapH / 2f, chapH / 2f)
    val chapStroke = 0.9.dp.toPx()
    drawRoundRect(
        color = ink.copy(alpha = 0.48f),
        topLeft = Offset(cx - chapW / 2f, chapTop),
        size = Size(chapW, chapH),
        cornerRadius = chapR,
        style = Stroke(chapStroke),
    )
    val dashW = chapW * 0.52f
    val dashH = (chapH * 0.28f).coerceAtLeast(1.dp.toPx())
    drawPillBar(cx - dashW / 2f, chapTop + (chapH - dashH) / 2f, dashW, dashH, ink.copy(alpha = 0.52f))

    // Miniature progress bar filled ~55%
    val barTop = chapTop + chapH + h * 0.052f
    val barH = (h * 0.058f).coerceAtLeast(2.8.dp.toPx())
    val barR = CornerRadius(barH / 2f, barH / 2f)
    val barStroke = 1.dp.toPx()
    val barPath = Path().apply { addRoundRect(RoundRect(left, barTop, left + innerW, barTop + barH, barR)) }
    clipPath(barPath) {
        drawRect(ink, Offset(left, barTop), Size(innerW * 0.55f, barH))
    }
    drawRoundRect(
        color = ink.copy(alpha = 0.90f),
        topLeft = Offset(left + barStroke / 2f, barTop + barStroke / 2f),
        size = Size(innerW - barStroke, barH - barStroke),
        cornerRadius = barR,
        style = Stroke(barStroke),
    )

    // Solid circular Play dot flanked by tiny skip marks
    val transY = (barTop + barH + (h - padV)) / 2f
    val playR = minOf(h * 0.072f, (h - padV - (barTop + barH)) * 0.44f)
    drawMiniPlayCircle(cx, transY, playR, ink, bg, filled = true)

    val skipStroke = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val skipColor = ink.copy(alpha = 0.82f)
    val skipHalfH = playR * 0.42f
    val skipStep = playR * 0.34f
    val leftSkipX = cx - innerW * 0.34f
    val rightSkipX = cx + innerW * 0.34f
    for (k in 0..1) {
        val lx = leftSkipX + (k - 0.5f) * skipStep
        val back = Path().apply {
            moveTo(lx + skipStep * 0.45f, transY - skipHalfH)
            lineTo(lx - skipStep * 0.45f, transY)
            lineTo(lx + skipStep * 0.45f, transY + skipHalfH)
        }
        drawPath(back, skipColor, style = skipStroke)

        val rx = rightSkipX + (k - 0.5f) * skipStep
        val fwd = Path().apply {
            moveTo(rx - skipStep * 0.45f, transY - skipHalfH)
            lineTo(rx + skipStep * 0.45f, transY)
            lineTo(rx - skipStep * 0.45f, transY + skipHalfH)
        }
        drawPath(fwd, skipColor, style = skipStroke)
    }
}

/** Crisp monochrome cover-art square with subtle fill, sharp outline, and minimalist geometric emblem inside. */
private fun DrawScope.drawCoverArtTile(
    left: Float,
    top: Float,
    side: Float,
    ink: Color,
    cornerRadiusPx: Float,
    variant: Int = 0,
) {
    val cr = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val clipShape = Path().apply { addRoundRect(RoundRect(left, top, left + side, top + side, cr)) }
    clipPath(clipShape) {
        drawRect(ink.copy(alpha = 0.14f), Offset(left, top), Size(side, side))
        when (variant % 4) {
            0 -> {
                // Minimalist horizon wave + upper-left sun disc
                drawCircle(ink, radius = side * 0.115f, center = Offset(left + side * 0.31f, top + side * 0.32f))
                val wave = Path().apply {
                    moveTo(left - 1f, top + side + 1f)
                    lineTo(left - 1f, top + side * 0.72f)
                    quadraticTo(left + side * 0.30f, top + side * 0.50f, left + side * 0.58f, top + side * 0.64f)
                    quadraticTo(left + side * 0.80f, top + side * 0.75f, left + side + 1f, top + side * 0.56f)
                    lineTo(left + side + 1f, top + side + 1f)
                    close()
                }
                drawPath(wave, ink.copy(alpha = 0.82f))
            }
            1 -> {
                // Minimalist vinyl / concentric audio disc
                val center = Offset(left + side / 2f, top + side / 2f)
                val ringStroke = (side * 0.085f).coerceAtLeast(1.1.dp.toPx())
                drawCircle(ink.copy(alpha = 0.82f), radius = side * 0.30f, center = center, style = Stroke(ringStroke))
                drawCircle(ink, radius = side * 0.105f, center = center)
            }
            2 -> {
                // Twin minimalist ridges + upper-right moon dot
                drawCircle(ink, radius = side * 0.10f, center = Offset(left + side * 0.71f, top + side * 0.30f))
                val ridges = Path().apply {
                    moveTo(left - 1f, top + side + 1f)
                    lineTo(left - 1f, top + side * 0.74f)
                    lineTo(left + side * 0.34f, top + side * 0.44f)
                    lineTo(left + side * 0.58f, top + side * 0.68f)
                    lineTo(left + side * 0.78f, top + side * 0.54f)
                    lineTo(left + side + 1f, top + side * 0.72f)
                    lineTo(left + side + 1f, top + side + 1f)
                    close()
                }
                drawPath(ridges, ink.copy(alpha = 0.82f))
            }
            else -> {
                // Swiss Bauhaus rising arch over horizon base
                val baseY = top + side * 0.68f
                drawCircle(ink.copy(alpha = 0.82f), radius = side * 0.27f, center = Offset(left + side * 0.5f, baseY))
                drawRect(ink.copy(alpha = 0.86f), Offset(left - 1f, baseY), Size(side + 2f, side - (baseY - top) + 2f))
            }
        }
    }
    val stroke = 1.2.dp.toPx()
    drawRoundRect(
        color = ink,
        topLeft = Offset(left + stroke / 2f, top + stroke / 2f),
        size = Size(side - stroke, side - stroke),
        cornerRadius = cr,
        style = Stroke(stroke),
    )
}

/** Miniature circular Play indicator: solid when [filled] (Now Playing), crisp outline when false (My Feed rows). */
private fun DrawScope.drawMiniPlayCircle(
    cx: Float,
    cy: Float,
    radius: Float,
    ink: Color,
    bg: Color,
    filled: Boolean,
) {
    val triColor = if (filled) bg else ink
    if (filled) {
        drawCircle(ink, radius = radius, center = Offset(cx, cy))
    } else {
        val stroke = 1.15.dp.toPx()
        drawCircle(ink, radius = radius - stroke / 2f, center = Offset(cx, cy), style = Stroke(stroke))
    }
    val triH = radius * (if (filled) 0.90f else 0.82f)
    val triW = triH * 0.86f
    val left = cx - triW * 0.38f
    val top = cy - triH / 2f
    val tri = Path().apply {
        moveTo(left, top)
        lineTo(left + triW, cy)
        lineTo(left, top + triH)
        close()
    }
    drawPath(tri, triColor)
}

/** Rounded-cap horizontal text bar for miniature UI wireframes. */
private fun DrawScope.drawPillBar(left: Float, top: Float, width: Float, height: Float, color: Color) {
    val r = height / 2f
    drawRoundRect(color, Offset(left, top), Size(width, height), CornerRadius(r, r))
}

/** About: the version, your shows saved as OPML, and who made it. */
class AboutScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        BackBar(Words.of(S.settings_about), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            Fact(Words.of(S.settings_version), "CompactCast ${Cast.VERSION}")
            val shows = data.podcasts.count { it.followed }
            Item(Words.of(S.settings_export_shows), detail = showsText(shows)) {
                Feedback.show(if (Opmls.export()) Words.of(S.light_exported) else Words.of(S.settings_export_failed))
            }
            Dotted()
            Item(Words.of(S.light_privacy_title)) { open { PrivacyScreen(it) } }
            Dotted()
            Fact(Words.of(S.settings_made_by), Words.of(S.settings_made_by_value))
            Note(Words.of(S.light_about_credits), lighten = true)
        }
    }
}

/** Settings › About › Privacy: clear offline disclosure of what stays on the phone and what leaves it. */
class PrivacyScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        BackBar(Words.of(S.light_privacy_title), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            Note(Words.of(S.light_privacy_summary))
            Heading(Words.of(S.light_privacy_network_heading))
            Note(Words.of(S.light_privacy_apple))
            Dotted()
            Note(Words.of(S.light_privacy_feeds))
        }
    }
}

/**
 * Search in Settings (the Kompakt's, Nov 27): every setting, with where it is and other words someone might type. Each
 * word typed must begin a word of the name, the place or those words; names come first.
 */
class SettingsSearchScreen(sealed: SealedLightActivity) : Page(sealed) {
    private var query by mutableStateOf("")
    private var asked = false

    private class Entry(val name: String, val place: String, val words: String, val run: () -> Unit)

    private fun entries(): List<Entry> {
        val play = Words.of(S.settings_playback)
        val feed = Words.of(S.settings_tab_my_feed)
        val display = Words.of(S.settings_display)
        val about = Words.of(S.settings_about)
        return listOf(
            Entry(Words.of(S.settings_speed), play, Words.of(S.search_words_speed)) { open { PickScreen(it, "speed") } },
            Entry(Words.of(S.settings_skip_back), play, Words.of(S.search_words_skip_back)) { open { PickScreen(it, "skipBack") } },
            Entry(Words.of(S.settings_skip_ahead), play, Words.of(S.search_words_skip_ahead)) { open { PickScreen(it, "skipAhead") } },
            Entry(Words.of(S.settings_smart_speed), play, Words.of(S.search_words_smart_speed)) { open { PlaybackSettingsScreen(it) } },
            Entry(Words.of(S.player_voice_boost), play, Words.of(S.search_words_voice_boost)) { open { PlaybackSettingsScreen(it) } },
            Entry(Words.of(S.settings_play_next), play, Words.of(S.search_words_play_next)) { open { PlaybackSettingsScreen(it) } },
            Entry(Words.of(S.settings_full_time), play, Words.of(S.search_words_full_time)) { open { PlaybackSettingsScreen(it) } },
            Entry(Words.of(S.settings_order), feed, Words.of(S.search_words_order)) { open { PickScreen(it, "order") } },
            Entry(Words.of(S.settings_per_show), feed, Words.of(S.search_words_per_show)) { open { PickScreen(it, "perShow") } },
            Entry(Words.of(S.settings_group_feed), feed, Words.of(S.search_words_group_feed)) { open { FeedSettingsScreen(it) } },
            Entry(Words.of(S.home_show_new_episodes), feed, Words.of(S.search_words_new_episodes)) { open { PickScreen(it, "newEpisodes") } },
            Entry(Words.of(S.settings_check_new), feed, Words.of(S.search_words_check_new)) { open { PickScreen(it, "refresh") } },
            Entry(Words.of(S.settings_wifi_only), feed, Words.of(S.search_words_wifi_only)) { open { FeedSettingsScreen(it) } },
            Entry(Words.of(S.light_page), display, Words.of(S.search_words_light_page)) { open { DisplayScreen(it) } },
            Entry(Words.of(S.settings_art_player), display, Words.of(S.search_words_player_art)) { open { DisplayScreen(it) } },
            Entry(Words.of(S.settings_art_feed), display, Words.of(S.search_words_look_feed)) { open { DisplayScreen(it) } },
            Entry(Words.of(S.settings_art_shows), display, Words.of(S.search_words_look_shows)) { open { DisplayScreen(it) } },
            Entry(Words.of(S.settings_hide_explicit), feed, Words.of(S.search_words_hide_explicit)) { open { FeedSettingsScreen(it) } },
            Entry(Words.of(S.settings_version), about, Words.of(S.search_words_version)) { open { AboutScreen(it) } },
            Entry(Words.of(S.settings_export_shows), about, Words.of(S.search_words_export_shows)) { open { AboutScreen(it) } },
            Entry(Words.of(S.light_privacy_title), about, Words.of(S.search_words_light_privacy)) { open { PrivacyScreen(it) } },
        )
    }

    @Composable
    override fun ColumnScope.Body() {
        LaunchedEffect(this@SettingsSearchScreen) {
            if (!asked) {
                asked = true
                type(Words.of(S.settings_search), query, Words.of(S.common_search), submitIcon = LightIcons.SEARCH) { q -> query = q }
            }
        }
        val found by produceState(emptyList<Entry>(), query) {
            val typed = com.slowpixels.compactcast.model.SearchFold.typed(query)
            value = if (typed.isEmpty()) emptyList() else {
                val all = entries()
                fun words(s: String) = com.slowpixels.compactcast.model.SearchFold.fold(s)
                val byName = all.filter { e -> typed.all { words(e.name).contains(it) } }
                byName + all.filter { e -> e !in byName && typed.all { words(e.name + " " + e.place + " " + e.words).contains(it) } }
            }
        }
        BackBar(Words.of(S.settings_search), back = { goBack() })
        Hairline()
        ScrollList(listPlace(query)) {
            item { Field(query, Words.of(S.common_search)) { type(Words.of(S.settings_search), query, Words.of(S.common_search), submitIcon = LightIcons.SEARCH) { q -> query = q } } }
            if (query.isNotBlank() && found.isEmpty()) item { Note(Words.of(S.settings_search_none), lighten = true) }
            items(found, key = { it.name + it.place }) { e -> Item(e.name, detail = e.place) { e.run() }; Dotted() }
        }
    }
}
