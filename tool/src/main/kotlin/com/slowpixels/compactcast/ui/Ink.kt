package com.slowpixels.compactcast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import com.thelightphone.sdk.ui.LightIconConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.play.Skip
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable

/*
 * CompactCast's monochrome graphical kit for Light Phone III: crisp Braun/Kompakt line work, tactile pills,
 * circular transport controls, hatched cut bars, clear pill switches, and minimal geometric glyphs. Strictly
 * black, white, and tonal ink derived from LightThemeTokens so every element works seamlessly in Dark and Light.
 */

/** The smallest place a finger is given to tap, whatever size the drawing in it is. */
val MinTouch = 48.dp

/** A dotted line across, between rows (the Kompakt's divider). */
@Composable
fun Dotted(modifier: Modifier = Modifier) {
    val ink = LightThemeTokens.colors.content.copy(alpha = 0.28f)
    Canvas(modifier.fillMaxWidth().height(2.dp)) {
        drawLine(
            ink,
            Offset(0f, size.height / 2),
            Offset(size.width, size.height / 2),
            strokeWidth = 2.2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5f, 7f)),
        )
    }
}

/** Slanted lines across a box: a stretch the player skips. */
fun DrawScope.hatch(x: Float, y: Float, w: Float, h: Float, ink: Color, gap: Float = 11f, stroke: Float = 2.5f) {
    if (w <= 0f || h <= 0f) return
    clipRect(x, y, x + w, y + h) {
        var s = x - h
        while (s < x + w) {
            drawLine(ink, Offset(s, y + h), Offset(s + h, y), strokeWidth = stroke)
            s += gap
        }
    }
}

/**
 * Crisp capsule button (outlined by default, or inverted solid when [filled] is true). Replaces plain underlined text
 * actions with a clear, tactile target.
 */
@Composable
fun ActionPill(
    label: String,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    /** The pill as wide as its place (a grid of them), not just its word. */
    stretch: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val alpha = if (enabled) 1f else 0.38f
    val bg = if (filled) colors.content.copy(alpha = alpha) else colors.background
    val fg = if (filled) colors.background else colors.content.copy(alpha = alpha)
    val border = colors.content.copy(alpha = if (filled) alpha else alpha * 0.85f)
    val font = LightThemeTokens.typography.detail.fontFamily
    val style = TextStyle(
        fontFamily = font,
        fontSize = (if (compact) 15.5f else 17f).designVerticalPxToSp(),
        lineHeight = (if (compact) 18.5f else 21f).designVerticalPxToSp(),
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.7.sp,
    )
    Box(
        modifier
            .defaultMinSize(minWidth = MinTouch, minHeight = MinTouch)
            .then(if (enabled) Modifier.lightClickable(onClick = onClick) else Modifier)
            .semantics { role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                // Stretched, the pill fills its 48 dp tap area but for a thin margin, so a grid of them sits close.
                .then(if (stretch) Modifier.fillMaxWidth().heightIn(min = MinTouch - 10.dp) else Modifier)
                .clip(CircleShape)
                .background(bg, CircleShape)
                .border(1.5.dp, border, CircleShape)
                .padding(
                    horizontal = (if (compact) 0.75f else 1.0f).gridUnitsAsDp(),
                    vertical = (if (compact) 0.32f else 0.45f).gridUnitsAsDp(),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.uppercase(),
                style = style,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Quiet non-interactive metadata pill (e.g. "AI EDITS", "15 MIN SAVED", "8 CUTS"). */
@Composable
fun StatBadge(
    label: String,
    modifier: Modifier = Modifier,
    strong: Boolean = false,
) {
    val colors = LightThemeTokens.colors
    val font = LightThemeTokens.typography.detail.fontFamily
    val style = TextStyle(
        fontFamily = font,
        fontSize = 15f.designVerticalPxToSp(),
        lineHeight = 18f.designVerticalPxToSp(),
        fontWeight = if (strong) FontWeight.Medium else FontWeight.Normal,
        letterSpacing = 0.5.sp,
    )
    val border = colors.content.copy(alpha = if (strong) 0.75f else 0.35f)
    val fg = colors.content.copy(alpha = if (strong) 0.95f else 0.75f)
    Box(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .border(1.dp, border, RoundedCornerShape(6.dp))
            .padding(horizontal = 0.55f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label.uppercase(), style = style, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Iconic circular Play/Pause control: solid inverted circle when [filled] is true (Now Playing hero & active row),
 * crisp outlined circle when false (ready-to-play episode rows).
 */
@Composable
fun CirclePlayButton(
    playing: Boolean,
    label: String,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    diameter: Dp = 2.9f.gridUnitsAsDp(),
    onClick: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val fg = if (filled) colors.background else colors.content
    val bg = if (filled) colors.content else colors.background
    Box(
        modifier
            .defaultMinSize(minWidth = MinTouch, minHeight = MinTouch)
            .lightClickable(onClick = onClick)
            .semantics { contentDescription = label; role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(diameter)) {
            val r = size.minDimension / 2f
            val stroke = 1.75.dp.toPx()
            if (filled) {
                drawCircle(bg, radius = r)
            } else {
                drawCircle(bg, radius = r)
                drawCircle(colors.content, radius = r - stroke / 2f, style = Stroke(stroke))
            }
            if (playing) {
                val barW = size.width * 0.125f
                val barH = size.height * 0.38f
                val gap = size.width * 0.11f
                val top = (size.height - barH) / 2f
                val leftX = size.width / 2f - gap / 2f - barW
                val rightX = size.width / 2f + gap / 2f
                val cr = CornerRadius(barW * 0.25f, barW * 0.25f)
                drawRoundRect(fg, Offset(leftX, top), Size(barW, barH), cr)
                drawRoundRect(fg, Offset(rightX, top), Size(barW, barH), cr)
            } else {
                val triH = size.height * 0.40f
                val triW = triH * 0.86f
                // Slight visual offset right so triangle optical center sits dead center in the circle.
                val left = size.width / 2f - triW * 0.40f
                val top = (size.height - triH) / 2f
                val path = Path().apply {
                    moveTo(left, top)
                    lineTo(left + triW, size.height / 2f)
                    lineTo(left, top + triH)
                    close()
                }
                drawPath(path, fg)
            }
        }
    }
}

/** Circular outline button for + / − steppers in Audio and Show settings, drawn with dead-center vector strokes. */
@Composable
fun CircleStepButton(
    symbol: String,
    label: String,
    modifier: Modifier = Modifier,
    diameter: Dp = 2.8f.gridUnitsAsDp(),
    onClick: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val plus = symbol == "+"
    Box(
        modifier
            .defaultMinSize(minWidth = MinTouch, minHeight = MinTouch)
            .lightClickable(onClick = onClick)
            .semantics { contentDescription = label; role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(diameter)) {
            val r = size.minDimension / 2f
            val borderStroke = 1.6.dp.toPx()
            val glyphStroke = 2.0.dp.toPx()
            drawCircle(colors.content, radius = r - borderStroke / 2f, style = Stroke(borderStroke))
            val arm = size.minDimension * 0.21f
            val cx = size.width / 2f
            val cy = size.height / 2f
            drawLine(colors.content, Offset(cx - arm, cy), Offset(cx + arm, cy), strokeWidth = glyphStroke, cap = StrokeCap.Round)
            if (plus) {
                drawLine(colors.content, Offset(cx, cy - arm), Offset(cx, cy + arm), strokeWidth = glyphStroke, cap = StrokeCap.Round)
            }
        }
    }
}

/** Sleek miniature Kompakt rounded progress bar for episode rows and the mini-player. */
@Composable
fun MiniBar(fraction: Float, modifier: Modifier = Modifier, height: Dp = 0.42f.gridUnitsAsDp()) {
    val colors = LightThemeTokens.colors
    val frac = fraction.coerceIn(0f, 1f)
    Canvas(modifier.height(height)) {
        val h = size.height
        val r = CornerRadius(h / 2f, h / 2f)
        val stroke = 1.25.dp.toPx()
        val bar = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, h, r)) }
        clipPath(bar) {
            if (frac > 0f) drawRect(colors.content, Offset.Zero, Size(size.width * frac, h))
        }
        drawRoundRect(
            color = colors.content.copy(alpha = 0.8f),
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, h - stroke),
            cornerRadius = r,
            style = Stroke(stroke),
        )
    }
}

/** Full-episode visual cut map for EpisodeScreen: rounded bar with every skipped cut hatched where it lands. */
@Composable
fun CutMapBar(duration: Double, skips: List<Skip>, progress: Float = 0f, modifier: Modifier = Modifier) {
    if (duration <= 0.0) return
    val colors = LightThemeTokens.colors
    Canvas(modifier.fillMaxWidth().height(0.85f.gridUnitsAsDp())) {
        val h = size.height
        val r = CornerRadius(h / 2f, h / 2f)
        val stroke = 1.5.dp.toPx()
        val bar = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, h, r)) }
        clipPath(bar) {
            if (progress > 0f) {
                drawRect(colors.content.copy(alpha = 0.25f), Offset.Zero, Size(size.width * progress.coerceIn(0f, 1f), h))
            }
            for (k in skips) {
                val a0 = (k.start / duration).toFloat()
                val a1 = (k.end / duration).toFloat()
                if (a1 <= 0f || a0 >= 1f) continue
                val x0 = a0.coerceIn(0f, 1f) * size.width
                val x1 = maxOf(a1.coerceIn(0f, 1f) * size.width, x0 + 6f)
                drawRect(colors.background, Offset(x0, 0f), Size(x1 - x0, h))
                hatch(x0, 0f, x1 - x0, h, colors.content, gap = 7f, stroke = 2.2f)
            }
        }
        drawRoundRect(
            color = colors.content,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, h - stroke),
            cornerRadius = r,
            style = Stroke(stroke),
        )
    }
}

/** Vertical hatched swatch beside an individual cut toggle row: hatched when skipped, quiet outline when kept. */
@Composable
fun CutSwatch(skipped: Boolean, modifier: Modifier = Modifier) {
    val colors = LightThemeTokens.colors
    Canvas(modifier.size(width = 0.55f.gridUnitsAsDp(), height = 2.4f.gridUnitsAsDp())) {
        val stroke = 1.25.dp.toPx()
        val r = CornerRadius(3.dp.toPx(), 3.dp.toPx())
        if (skipped) {
            val box = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, r)) }
            clipPath(box) {
                hatch(0f, 0f, size.width, size.height, colors.content, gap = 7f, stroke = 2f)
            }
            drawRoundRect(colors.content, Offset(stroke / 2f, stroke / 2f), Size(size.width - stroke, size.height - stroke), r, style = Stroke(stroke))
        } else {
            drawRoundRect(
                colors.content.copy(alpha = 0.35f),
                Offset(stroke / 2f, stroke / 2f),
                Size(size.width - stroke, size.height - stroke),
                r,
                style = Stroke(stroke),
            )
        }
    }
}

/** Minimal geometric monochrome icons matching LightOS stroke weight for Lists and Settings. */
enum class Glyph {
    FEED, NEW, SHOWS, DOWNLOADS, PLAYLISTS, SNIPS,
    PLAYBACK, DISPLAY, CLEAN, AI, ABOUT, CHEVRON,
}

@Composable
fun GlyphIcon(glyph: Glyph, modifier: Modifier = Modifier, size: Dp = 1.65f.gridUnitsAsDp(), alpha: Float = 1f) {
    val ink = LightThemeTokens.colors.content.copy(alpha = alpha)
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val s = 1.75.dp.toPx()
        val st = Stroke(width = s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            Glyph.FEED -> {
                // Three minimalist sound-wave / feed bars
                drawLine(ink, Offset(w * 0.2f, h * 0.32f), Offset(w * 0.2f, h * 0.68f), s, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.5f, h * 0.16f), Offset(w * 0.5f, h * 0.84f), s, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.8f, h * 0.26f), Offset(w * 0.8f, h * 0.74f), s, StrokeCap.Round)
            }
            Glyph.NEW -> {
                // Clean 4-point star / fresh release spark
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.12f)
                    quadraticTo(w * 0.5f, h * 0.5f, w * 0.88f, h * 0.5f)
                    quadraticTo(w * 0.5f, h * 0.5f, w * 0.5f, h * 0.88f)
                    quadraticTo(w * 0.5f, h * 0.5f, w * 0.12f, h * 0.5f)
                    quadraticTo(w * 0.5f, h * 0.5f, w * 0.5f, h * 0.12f)
                    close()
                }
                drawPath(p, ink, style = st)
            }
            Glyph.SHOWS -> {
                // 2x2 gallery squares
                val box = w * 0.34f
                val gap = w * 0.12f
                val start = (w - box * 2 - gap) / 2f
                val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                for (row in 0..1) for (col in 0..1) {
                    drawRoundRect(ink, Offset(start + col * (box + gap), start + row * (box + gap)), Size(box, box), r, style = st)
                }
            }
            Glyph.DOWNLOADS -> {
                // Down arrow into tray
                drawLine(ink, Offset(w * 0.5f, h * 0.16f), Offset(w * 0.5f, h * 0.66f), s, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.28f, h * 0.46f)
                    lineTo(w * 0.5f, h * 0.68f)
                    lineTo(w * 0.72f, h * 0.46f)
                }
                drawPath(arrow, ink, style = st)
                drawLine(ink, Offset(w * 0.2f, h * 0.84f), Offset(w * 0.8f, h * 0.84f), s, StrokeCap.Round)
            }
            Glyph.PLAYLISTS -> {
                // Three clean lines with small play accent
                drawLine(ink, Offset(w * 0.16f, h * 0.26f), Offset(w * 0.84f, h * 0.26f), s, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.16f, h * 0.52f), Offset(w * 0.84f, h * 0.52f), s, StrokeCap.Round)
                drawLine(ink, Offset(w * 0.16f, h * 0.78f), Offset(w * 0.56f, h * 0.78f), s, StrokeCap.Round)
                val tri = Path().apply {
                    moveTo(w * 0.70f, h * 0.66f)
                    lineTo(w * 0.88f, h * 0.78f)
                    lineTo(w * 0.70f, h * 0.90f)
                    close()
                }
                drawPath(tri, ink)
            }
            Glyph.SNIPS -> {
                // Clean bookmark ribbon
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.16f)
                    lineTo(w * 0.74f, h * 0.16f)
                    lineTo(w * 0.74f, h * 0.86f)
                    lineTo(w * 0.50f, h * 0.68f)
                    lineTo(w * 0.26f, h * 0.86f)
                    close()
                }
                drawPath(p, ink, style = st)
            }
            Glyph.PLAYBACK -> {
                // Play triangle inside circle
                drawCircle(ink, radius = w * 0.40f, style = st)
                val tri = Path().apply {
                    moveTo(w * 0.42f, h * 0.34f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.66f)
                    close()
                }
                drawPath(tri, ink)
            }
            Glyph.DISPLAY -> {
                // Half-filled contrast circle (Dark / Light)
                drawCircle(ink, radius = w * 0.40f, style = st)
                val half = Path().apply {
                    addArc(androidx.compose.ui.geometry.Rect(w * 0.10f, h * 0.10f, w * 0.90f, h * 0.90f), -90f, 180f)
                    close()
                }
                drawPath(half, ink)
            }
            Glyph.CLEAN -> {
                // Minimal shield with check
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.26f)
                    lineTo(w * 0.82f, h * 0.52f)
                    quadraticTo(w * 0.82f, h * 0.76f, w * 0.5f, h * 0.88f)
                    quadraticTo(w * 0.18f, h * 0.76f, w * 0.18f, h * 0.52f)
                    lineTo(w * 0.18f, h * 0.26f)
                    close()
                }
                drawPath(p, ink, style = st)
                val chk = Path().apply {
                    moveTo(w * 0.36f, h * 0.52f)
                    lineTo(w * 0.46f, h * 0.62f)
                    lineTo(w * 0.66f, h * 0.40f)
                }
                drawPath(chk, ink, style = st)
            }
            Glyph.AI -> {
                // Scissors / clean waveform sparkle
                val big = Path().apply {
                    moveTo(w * 0.44f, h * 0.14f)
                    quadraticTo(w * 0.44f, h * 0.46f, w * 0.76f, h * 0.46f)
                    quadraticTo(w * 0.44f, h * 0.46f, w * 0.44f, h * 0.78f)
                    quadraticTo(w * 0.44f, h * 0.46f, w * 0.12f, h * 0.46f)
                    quadraticTo(w * 0.44f, h * 0.46f, w * 0.44f, h * 0.14f)
                    close()
                }
                drawPath(big, ink, style = st)
                drawCircle(ink, radius = w * 0.08f, center = Offset(w * 0.78f, h * 0.76f))
            }
            Glyph.ABOUT -> {
                // Minimal info circle
                drawCircle(ink, radius = w * 0.40f, style = st)
                drawCircle(ink, radius = s * 0.65f, center = Offset(w * 0.5f, h * 0.33f))
                drawLine(ink, Offset(w * 0.5f, h * 0.48f), Offset(w * 0.5f, h * 0.70f), s, StrokeCap.Round)
            }
            Glyph.CHEVRON -> {
                val p = Path().apply {
                    moveTo(w * 0.36f, h * 0.24f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.36f, h * 0.76f)
                }
                drawPath(p, ink, style = st)
            }
        }
    }
}

/**
 * Light's own icon as a bar button's picture, greyed while it can't be used: the kit greys a word that's switched off
 * but not an icon. Refresh uses it, grey while new episodes are checked for and bright again when that's done
 * (David, Dec 8), since nothing spins on the Light Phone.
 */
@Composable
fun lightIconPainter(icon: LightIconConfiguration, faded: Boolean): Painter {
    val base = painterResource(icon.drawableResource)
    val color = LightThemeTokens.colors.content
    return remember(base, color, faded) { TintedPainter(base, color, if (faded) 0.35f else 1f) }
}

private class TintedPainter(private val base: Painter, private val color: Color, private val strength: Float) : Painter() {
    override val intrinsicSize get() = base.intrinsicSize
    override fun DrawScope.onDraw() {
        with(base) { draw(size, alpha = strength, colorFilter = ColorFilter.tint(color)) }
    }
}

/**
 * The transcript's sign, a speech bubble with two lines, as the picture of a button in Light's own top bar (Chapters'
 * way to the transcript). Light's icons have none for a transcript, so it's drawn here in their one weight of line.
 */
@Composable
fun transcriptPainter(): Painter {
    val ink = LightThemeTokens.colors.content
    return remember(ink) { TranscriptPainter(ink) }
}

private class TranscriptPainter(private val ink: Color) : Painter() {
    override val intrinsicSize = Size.Unspecified
    override fun DrawScope.onDraw() {
        val s = size.minDimension
        val stroke = 2.2.dp.toPx()
        val bubble = Path().apply {
            val l = s * 0.10f; val t = s * 0.14f; val r = s * 0.90f; val b = s * 0.72f; val k = s * 0.12f
            moveTo(l + k, t)
            lineTo(r - k, t)
            quadraticTo(r, t, r, t + k)
            lineTo(r, b - k)
            quadraticTo(r, b, r - k, b)
            lineTo(s * 0.42f, b)
            lineTo(s * 0.26f, s * 0.90f)
            lineTo(s * 0.28f, b)
            lineTo(l + k, b)
            quadraticTo(l, b, l, b - k)
            lineTo(l, t + k)
            quadraticTo(l, t, l + k, t)
            close()
        }
        drawPath(bubble, ink, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(ink, Offset(s * 0.26f, s * 0.34f), Offset(s * 0.74f, s * 0.34f), stroke, StrokeCap.Round)
        drawLine(ink, Offset(s * 0.26f, s * 0.52f), Offset(s * 0.60f, s * 0.52f), stroke, StrokeCap.Round)
    }
}

