package com.slowpixels.compactcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import com.thelightphone.sdk.ui.LightBottomBar
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.model.Line
import com.slowpixels.compactcast.model.Scripture
import com.slowpixels.compactcast.model.ScriptureRef
import com.slowpixels.compactcast.play.PlayerHub
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlin.math.abs

/** Seconds a passage stays on screen after its last word, so the listener can finish reading it. */
internal const val SCRIPTURE_LINGER = 10.0

/**
 * Where the passage being read at [t] ends: verses less than 15 seconds apart count as one passage.
 * Closing scripture with × keeps it closed until the next passage starts after this time.
 */
internal fun passageEnd(passages: List<Scripture.Passage>, t: Double): Double =
    passages.lastOrNull { it.start <= t + 0.5 }?.takeIf { t <= it.end + 15.0 }?.end ?: -1.0

/** Resolved live scripture display state for [PlayerScreen]. */
internal data class ActiveScriptureState(
    val nowPassage: Int,
    val nowRefIndex: Int,
    val readerPassageIndex: Int?,
    val readerHeldPage: Int?,
    val cardRefIndex: Int?,
    val cardHeldPage: Int?,
    val closedNow: Boolean,
    val canFollow: Boolean,
)

/**
 * Resolves whether [PlayerScreen] should show the full-page [ScriptureReader], the in-place [ScriptureCard],
 * or the normal artwork + `Show scripture` pill, honoring [SCRIPTURE_LINGER], [closedUntil], and held pages.
 */
internal fun activeScriptureState(
    refs: List<ScriptureRef>,
    passages: List<Scripture.Passage>,
    position: Double,
    fullPage: Boolean,
    hold: Pair<Int, Int>?,
    readerHold: Pair<Int, Int>?,
    closedUntil: Double,
): ActiveScriptureState {
    val nowPassage = passages.indexOfLast { it.start <= position + 0.5 && position < it.end + SCRIPTURE_LINGER }
    val exactRef = if (refs.isEmpty()) -1 else refs.indexOfLast { it.start <= position + 0.5 && position < it.end }
    val nowRefIndex = when {
        exactRef >= 0 -> exactRef
        nowPassage in passages.indices -> {
            val ps = passages[nowPassage]
            val limit = minOf(refs.size, ps.first + ps.count)
            (limit - 1 downTo ps.first).firstOrNull { refs[it].start <= position + 0.5 } ?: -1
        }
        else -> -1
    }
    val nowRef = refs.getOrNull(nowRefIndex)
    val following = nowPassage >= 0 && nowRef != null && nowRef.start >= closedUntil
    val validReaderHold = readerHold?.takeIf { it.first in passages.indices }
    val readerPassageIndex = validReaderHold?.first ?: nowPassage.takeIf { following && fullPage }
    val validHold = hold?.takeIf { it.first in refs.indices }
    val cardRefIndex = validHold?.first ?: nowRefIndex.takeIf { it >= 0 && refs[it].start >= closedUntil }
    val closedNow = cardRefIndex == null && nowRef != null
    return ActiveScriptureState(
        nowPassage = nowPassage,
        nowRefIndex = nowRefIndex,
        readerPassageIndex = readerPassageIndex,
        readerHeldPage = validReaderHold?.second,
        cardRefIndex = cardRefIndex,
        cardHeldPage = validHold?.second,
        closedNow = closedNow,
        canFollow = nowPassage >= 0,
    )
}

/**
 * Converts a held position between card mode (`hold`: refIndex -> cardPage) and full-page Scripture mode
 * (`readerHold`: passageIndex -> bookPage) when toggling ˄ / ˅.
 */
internal fun convertHoldForMode(
    toFullPage: Boolean,
    passages: List<Scripture.Passage>,
    hold: Pair<Int, Int>?,
    readerHold: Pair<Int, Int>?,
): Pair<Pair<Int, Int>?, Pair<Int, Int>?> = if (toFullPage) {
    val converted = hold?.let { h ->
        passages.indexOfFirst { h.first >= it.first && h.first < it.first + it.count }
    }?.takeIf { it >= 0 }?.let { it to 0 }
    null to converted
} else {
    val converted = readerHold?.let { h ->
        passages.getOrNull(h.first)?.let { it.first to 0 }
    }
    converted to null
}

private val bibleRefPattern = Regex("^(.+?) (\\d+):(\\S+)$")
private val wordTokenPattern = Regex("[\\p{L}\\p{N}'’]+")

/** Splits `"Psalm 23:4"` into `("Psalm 23", "4")`; falls back to `(reference, "")` when unparsed. */
internal fun bibleRefParts(reference: String): Pair<String, String> {
    val trimmed = reference.trim()
    val m = bibleRefPattern.find(trimmed) ?: return trimmed to ""
    return "${m.groupValues[1]} ${m.groupValues[2]}" to m.groupValues[3]
}

/** Lowercased words without punctuation, each with its starting character offset in [text]. */
internal fun tokenizeWords(text: String): List<Pair<String, Int>> =
    wordTokenPattern.findAll(text).map { it.value.lowercase().replace('’', '\'') to it.range.first }.toList()

/**
 * Estimates when spoken audio reaches character [charOffset] inside a [ScriptureBook]: starts with linear
 * interpolation through the verse's time span, then snaps to matching spoken words from [lines] when available.
 */
internal fun estimateCharTime(
    fullText: String,
    charOffset: Int,
    words: List<IntRange>,
    verses: List<ScriptureRef>,
    lines: List<Line>,
): Double {
    if (verses.isEmpty() || words.isEmpty()) return 0.0
    val k = words.indexOfFirst { charOffset <= it.last }.let { if (it < 0) words.lastIndex else it }
    val v = verses[k]
    val r = words[k]
    if (r.isEmpty() || charOffset <= r.first) return v.start
    val guess = v.start + (v.end - v.start) * (charOffset - r.first) / maxOf(1, r.last - r.first)
    val endIdx = minOf(fullText.length, r.last + 1)
    if (charOffset >= endIdx) return guess
    val printed = tokenizeWords(fullText.substring(charOffset, endIdx)).map { it.first }
    if (printed.isEmpty()) return guess
    val said = lines.filter { it.end > v.start - 1.0 && it.start < v.end + 1.0 }.flatMap { l ->
        val n = maxOf(1, l.text.length)
        tokenizeWords(l.text).map { (w, at) -> w to l.start + (l.end - l.start) * at / n }
    }.filter { it.second >= v.start - 1.0 && it.second <= v.end + 1.0 }
    for (len in minOf(3, printed.size) downTo 1) {
        val want = printed.take(len)
        val found = (0..said.size - len)
            .filter { i -> (0 until len).all { said[i + it].first == want[it] } }
            .map { said[it].second }
            // A single common word ("and", "the") is only trusted near the linear guess.
            .filter { len > 1 || abs(it - guess) < 4.0 }
        val best = found.minByOrNull { abs(it - guess) } ?: continue
        return best.coerceIn(v.start, v.end)
    }
    return guess
}

/** Page index for playback position [t] given sorted page-turn timestamps [turns]. */
internal fun pageIndexAt(turns: List<Double>, t: Double): Int =
    turns.indexOfLast { it <= t + 0.001 }.coerceAtLeast(0)

/** Start timestamps for each card page based on character offsets within a verse. */
internal fun cardPageMarks(pages: List<Pair<Int, String>>, start: Double, end: Double, textLength: Int): List<Double> {
    val total = textLength.coerceAtLeast(1)
    return pages.map { start + (end - start) * it.first / total }
}

/**
 * A passage laid out as Bible text, split into pages that fit: each page's character range and where each verse's
 * words sit, for live shading and page turning.
 */
internal class ScriptureBook(
    val text: AnnotatedString,
    val words: List<IntRange>,
    val pages: List<Pair<Int, Int>>,
    verses: List<ScriptureRef>,
    lines: List<Line>,
) {
    /** When each page turns: when the reading reaches its first word. */
    val turns: List<Double> = pages.map { estimateCharTime(text.text, it.first, words, verses, lines) }

    /** The page for the reading at [t]. */
    fun pageAt(t: Double): Int = pageIndexAt(turns, t)

    /** Returns [text] with verse [k] subtly shaded (none when [k] < 0), preserving exact line wraps. */
    fun shaded(k: Int, highlight: Color): AnnotatedString {
        val r = words.getOrNull(k) ?: return text
        if (r.isEmpty()) return text
        val start = r.first.coerceIn(0, text.length)
        val end = (r.last + 1).coerceIn(start, text.length)
        if (start >= end) return text
        return buildAnnotatedString {
            append(text)
            addStyle(SpanStyle(background = highlight), start, end)
        }
    }
}

/** Builds a [ScriptureBook] with centered chapter headings, bold superscript verse numbers, and line-aligned pages. */
internal fun buildScriptureBook(
    verses: List<ScriptureRef>,
    lines: List<Line>,
    measurer: TextMeasurer,
    style: TextStyle,
    headingSize: TextUnit,
    headingLineHeight: TextUnit,
    verseNumberSize: TextUnit,
    width: Int,
    height: Int,
): ScriptureBook {
    val words = mutableListOf<IntRange>()
    var chapter: String? = null
    val text = buildAnnotatedString {
        var open = false
        for (v in verses) {
            val (heading, number) = bibleRefParts(v.reference)
            if (heading != chapter) {
                if (open) {
                    pop()
                    open = false
                }
                withStyle(ParagraphStyle(textAlign = TextAlign.Center, lineHeight = headingLineHeight)) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = headingSize)) {
                        append(heading)
                    }
                }
                chapter = heading
            }
            if (!open) {
                pushStyle(ParagraphStyle(textAlign = TextAlign.Start))
                open = true
            }
            if (number.isNotEmpty()) {
                withStyle(
                    SpanStyle(
                        fontWeight = FontWeight.Bold,
                        fontSize = verseNumberSize,
                        baselineShift = BaselineShift.Superscript,
                    ),
                ) {
                    append(number)
                }
                append('\u00A0')
            }
            val a = length
            append(v.text.trim())
            words += a until length
            append(" ")
        }
        if (open) pop()
    }
    val safeWidth = maxOf(1, width)
    val safeHeight = maxOf(1, height)
    val layout = measurer.measure(text, style, constraints = Constraints(maxWidth = safeWidth))
    val pages = mutableListOf<Pair<Int, Int>>()
    var first = 0
    while (first < layout.lineCount) {
        var last = first
        while (last + 1 < layout.lineCount && layout.getLineBottom(last + 1) - layout.getLineTop(first) <= safeHeight) {
            last++
        }
        pages += layout.getLineStart(first) to layout.getLineEnd(last)
        first = last + 1
    }
    return ScriptureBook(text, words, pages.ifEmpty { listOf(0 to text.length) }, verses, lines)
}

/** A verse split into card pages that each fit [width] × [height], aligned cleanly at line breaks. */
internal fun scripturePages(
    text: String,
    measurer: TextMeasurer,
    style: TextStyle,
    width: Int,
    height: Int,
): List<Pair<Int, String>> {
    val safeWidth = maxOf(1, width)
    val safeHeight = maxOf(1, height)
    val layout = measurer.measure(text, style, constraints = Constraints(maxWidth = safeWidth))
    if (layout.size.height <= safeHeight) return listOf(0 to text)
    val out = mutableListOf<Pair<Int, String>>()
    var first = 0
    while (first < layout.lineCount) {
        var last = first
        while (last + 1 < layout.lineCount && layout.getLineBottom(last + 1) - layout.getLineTop(first) <= safeHeight) {
            last++
        }
        val a = layout.getLineStart(first)
        val b = layout.getLineEnd(last)
        out += a to text.substring(a, b).trim()
        first = last + 1
    }
    return out.ifEmpty { listOf(0 to text) }
}

/**
 * The one control for following: `Hold page` keeps what's on screen; once held (or paged manually),
 * `Follow` returns to the active reading, or `Done` dismisses back to the player once reading has ended.
 */
@Composable
fun ScripturePill(
    held: Boolean,
    canFollow: Boolean,
    onHold: () -> Unit,
    onFollow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = Words.of(
        when {
            !held -> S.player_hold_page
            canFollow -> S.player_follow
            else -> S.common_done
        },
    )
    ActionPill(
        label = label,
        modifier = modifier,
        filled = held,
        compact = true,
        onClick = { if (held) onFollow() else onHold() },
    )
}

/** The page-turn spots beside a reading on the full page: 48 dp wide, the least a finger is given. */
private const val SIDE_UNITS = 3.6f

/**
 * The same spots, and the card's header and foot, on the small card over the artwork. The card is about 125 dp tall
 * beside the chapter row: at 48 dp each, its header and foot left one line of scripture a page (third pass, Dec 8).
 * So these keep the Kompakt's compact measures; a finger still gets its 48 dp, since Compose gives a small tap
 * target the touches that land within 48 dp of it when nothing else is nearer.
 */
private const val CARD_SIDE_UNITS = 2.4f
private const val CARD_HEAD_UNITS = 2.4f
private const val CARD_FOOT_UNITS = 2.55f

@Composable
private fun SideSpot(
    enabled: Boolean,
    icon: LightIconConfiguration,
    label: String,
    widthUnits: Float = SIDE_UNITS,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .width(widthUnits.gridUnitsAsDp())
            .fillMaxHeight()
            .then(
                if (enabled) Modifier.lightClickable(onClick = onClick).semantics {
                    contentDescription = label
                    role = Role.Button
                } else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (enabled) LightIcon(icon, size = 1.45f, contentDescription = null)
    }
}

/**
 * A Bible reading in place of the artwork on [PlayerScreen]: expand (`˄`), reference + translation (tap for every
 * passage), close (`×`), line-paginated verse text with left/right page turn zones, and `Hold page` / `Follow` / `Done`.
 */
@Composable
fun ScriptureCard(
    refs: List<ScriptureRef>,
    index: Int,
    now: Double,
    heldPage: Int?,
    canFollow: Boolean,
    onHold: (Int, Int) -> Unit,
    onFollow: () -> Unit,
    onClose: () -> Unit,
    onExpand: () -> Unit,
    onList: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val r = refs[index]
    val colors = LightThemeTokens.colors
    val font = LightThemeTokens.typography.paragraph.fontFamily
    val shape = RoundedCornerShape(8.dp)
    val headerRefStyle = TextStyle(
        fontFamily = font,
        fontSize = 18f.designVerticalPxToSp(),
        lineHeight = 22f.designVerticalPxToSp(),
        fontWeight = FontWeight.Medium,
    )
    val bodyStyle = TextStyle(
        fontFamily = font,
        fontSize = 20.5f.designVerticalPxToSp(),
        lineHeight = 30f.designVerticalPxToSp(),
        fontWeight = FontWeight.Normal,
        textAlign = TextAlign.Center,
    )
    val headerTitle = remember(r.reference, r.translation, colors.content, colors.contentSecondary) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = colors.content, fontWeight = FontWeight.Medium)) {
                append(r.reference)
            }
            if (r.translation.isNotBlank()) {
                withStyle(SpanStyle(color = colors.contentSecondary, fontWeight = FontWeight.Normal)) {
                    append(" · ${r.translation}")
                }
            }
        }
    }

    Column(
        modifier
            .clip(shape)
            .background(colors.background, shape)
            .border(1.25.dp, colors.content.copy(alpha = 0.45f), shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(CARD_HEAD_UNITS.gridUnitsAsDp())
                .padding(horizontal = 0.25f.gridUnitsAsDp()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                LightIcons.UP,
                Words.of(S.player_scripture_mode),
                Modifier.size(width = 2.6f.gridUnitsAsDp(), height = CARD_HEAD_UNITS.gridUnitsAsDp()),
                size = 1.35f,
                onClick = onExpand,
            )
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .lightClickable(onClick = onList)
                    .semantics {
                        contentDescription = Words.of(S.player_scripture_in_episode)
                        role = Role.Button
                    }
                    .padding(horizontal = 0.25f.gridUnitsAsDp()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = headerTitle,
                    style = headerRefStyle,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                LightIcons.CLOSE,
                Words.of(S.player_close_scripture),
                Modifier.size(width = 2.6f.gridUnitsAsDp(), height = CARD_HEAD_UNITS.gridUnitsAsDp()),
                size = 1.25f,
                onClick = onClose,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 0.6f.gridUnitsAsDp())
                .height(1.dp)
                .background(colors.content.copy(alpha = 0.16f)),
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val density = LocalDensity.current
            val sideWidth = CARD_SIDE_UNITS.gridUnitsAsDp()
            val bottomHeight = CARD_FOOT_UNITS.gridUnitsAsDp()
            val vertPad = 4.dp
            val sidePx = with(density) { sideWidth.roundToPx() }
            val bottomPx = with(density) { bottomHeight.roundToPx() }
            val vertPadPx = with(density) { (vertPad * 2 + 2.dp).roundToPx() }
            val width = (constraints.maxWidth - 2 * sidePx).coerceAtLeast(1)
            val height = (constraints.maxHeight - bottomPx - vertPadPx).coerceAtLeast(1)
            val measurer = rememberTextMeasurer()
            fun pagesOf(ref: ScriptureRef) = scripturePages(ref.text.ifBlank { " " }, measurer, bodyStyle, width, height)
            val pages = remember(r.text, width, height, bodyStyle) { pagesOf(r) }
            val marks = remember(pages, r.start, r.end, r.text.length) { cardPageMarks(pages, r.start, r.end, r.text.length) }
            val page = (heldPage ?: pageIndexAt(marks, now)).coerceIn(0, pages.lastIndex)
            val canBack = page > 0 || index > 0
            val canAhead = page < pages.lastIndex || index < refs.lastIndex
            fun back() {
                if (page > 0) onHold(index, page - 1)
                else if (index > 0) onHold(index - 1, pagesOf(refs[index - 1]).lastIndex)
            }
            fun ahead() {
                if (page < pages.lastIndex) onHold(index, page + 1)
                else if (index < refs.lastIndex) onHold(index + 1, 0)
            }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    SideSpot(canBack, LightIcons.BACK, Words.of(S.common_previous_page), CARD_SIDE_UNITS, ::back)
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(vertical = vertPad),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = pages[page].second,
                            style = bodyStyle,
                            color = colors.content,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SideSpot(canAhead, LightIcons.ARROW_RIGHT, Words.of(S.common_next_page), CARD_SIDE_UNITS, ::ahead)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(bottomHeight)
                        .padding(bottom = 0.25f.gridUnitsAsDp()),
                ) {
                    ScripturePill(
                        held = heldPage != null,
                        canFollow = canFollow,
                        onHold = { onHold(index, page) },
                        onFollow = onFollow,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    if (pages.size > 1) {
                        LightText(
                            Words.of(S.player_page_of, Words.number(page + 1), Words.number(pages.size)),
                            LightTextVariant.Superfine,
                            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 0.75f.gridUnitsAsDp()),
                            lighten = true,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-page Scripture mode taking over [PlayerScreen]: collapse (`˅`), passage reference + translation (tap for every
 * passage), close (`×`), Bible-formatted text with centered chapter heading, bold superscript verse numbers, subtle
 * active-verse shading, left/right page turn zones, `1 of N` indicator, and bottom control bar (`Hold page` / `Follow`
 * / `Done`, skip-back with seconds, and Play/Pause).
 */
@Composable
fun ScriptureReader(
    refs: List<ScriptureRef>,
    passages: List<Scripture.Passage>,
    lines: List<Line>,
    index: Int,
    ui: PlayerHub.Ui,
    now: Double,
    heldPage: Int?,
    canFollow: Boolean,
    onHold: (Int, Int) -> Unit,
    onFollow: () -> Unit,
    onCollapse: () -> Unit,
    onClose: () -> Unit,
    onList: () -> Unit,
    onFoot: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hub = Cast.player
    val settings by Cast.settings.values.collectAsState()
    val colors = LightThemeTokens.colors
    val font = LightThemeTokens.typography.paragraph.fontFamily
    val ps = passages[index]
    val verses = remember(refs, ps) { refs.subList(ps.first, minOf(refs.size, ps.first + ps.count)) }
    val bodyStyle = TextStyle(
        fontFamily = font,
        fontSize = 22.5f.designVerticalPxToSp(),
        lineHeight = 34f.designVerticalPxToSp(),
        fontWeight = FontWeight.Normal,
    )
    val headingSize = 28f.designVerticalPxToSp()
    val headingLineHeight = 40f.designVerticalPxToSp()
    val verseNumSize = 13.5f.designVerticalPxToSp()
    val highlightColor = colors.content.copy(alpha = 0.22f)
    val titleText = (ps.reference + if (ps.translation.isNotBlank()) " · ${ps.translation}" else "").uppercase()
    var livePage by remember(ps) { mutableIntStateOf(0) }

    Column(modifier.fillMaxSize()) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                LightIcons.DOWN,
                onClick = onCollapse,
                contentDescription = Words.of(S.player_scripture_mode),
            ),
            center = LightTopBarCenter.Text(titleText, onClick = onList),
            rightButton = LightBarButton.LightIcon(
                LightIcons.CLOSE,
                onClick = onClose,
                contentDescription = Words.of(S.player_close_scripture),
            ),
        )
        Hairline()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = LocalDensity.current
                val sideWidth = SIDE_UNITS.gridUnitsAsDp()
                val counterHeight = 1.65f.gridUnitsAsDp()
                val topPad = 0.7f.gridUnitsAsDp()
                val bottomPad = 0.25f.gridUnitsAsDp()
                val sidePx = with(density) { sideWidth.roundToPx() }
                val counterPx = with(density) { counterHeight.roundToPx() }
                val vertPadPx = with(density) { (topPad + bottomPad + 2.dp).roundToPx() }
                val width = (constraints.maxWidth - 2 * sidePx).coerceAtLeast(1)
                val height = (constraints.maxHeight - counterPx - vertPadPx).coerceAtLeast(1)
                val measurer = rememberTextMeasurer()
                fun layoutOf(k: Int): ScriptureBook {
                    val target = passages[k]
                    val slice = refs.subList(target.first, minOf(refs.size, target.first + target.count))
                    return buildScriptureBook(
                        verses = slice,
                        lines = lines,
                        measurer = measurer,
                        style = bodyStyle,
                        headingSize = headingSize,
                        headingLineHeight = headingLineHeight,
                        verseNumberSize = verseNumSize,
                        width = width,
                        height = height,
                    )
                }
                val book = remember(ps, verses, lines, width, height, bodyStyle, headingSize, headingLineHeight, verseNumSize) {
                    layoutOf(index)
                }
                val currentVerse = verses.indexOfLast { it.start <= now + 0.5 }
                val autoPage = book.pageAt(now).coerceIn(0, book.pages.lastIndex)
                SideEffect { livePage = autoPage }
                val page = (heldPage ?: autoPage).coerceIn(0, book.pages.lastIndex)
                val canBack = page > 0 || index > 0
                val canAhead = page < book.pages.lastIndex || index < passages.lastIndex
                fun back() {
                    if (page > 0) onHold(index, page - 1)
                    else if (index > 0) onHold(index - 1, layoutOf(index - 1).pages.lastIndex)
                }
                fun ahead() {
                    if (page < book.pages.lastIndex) onHold(index, page + 1)
                    else if (index < passages.lastIndex) onHold(index + 1, 0)
                }
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        SideSpot(canBack, LightIcons.BACK, Words.of(S.common_previous_page), onClick = ::back)
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .padding(top = topPad, bottom = bottomPad),
                        ) {
                            val (rawA, rawB) = book.pages[page]
                            val readingHere = now in (ps.start - 1.0)..(ps.end + SCRIPTURE_LINGER)
                            val shadeVerse = if (heldPage == null || readingHere) currentVerse else -1
                            val shaded = remember(book, shadeVerse, highlightColor) { book.shaded(shadeVerse, highlightColor) }
                            val a = rawA.coerceIn(0, shaded.length)
                            val b = rawB.coerceIn(a, shaded.length)
                            Text(
                                text = shaded.subSequence(a, b),
                                style = bodyStyle,
                                color = colors.content,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        SideSpot(canAhead, LightIcons.ARROW_RIGHT, Words.of(S.common_next_page), onClick = ::ahead)
                    }
                    Box(Modifier.fillMaxWidth().height(counterHeight), contentAlignment = Alignment.Center) {
                        if (book.pages.size > 1) {
                            LightText(
                                Words.of(S.player_page_of, Words.number(page + 1), Words.number(book.pages.size)),
                                LightTextVariant.Detail,
                                align = TextAlign.Center,
                                lighten = true,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            // Feedback banner overlays the foot of the page so 3 s toasts never re-paginate the Bible text.
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(colors.background)) {
                Band()
            }
        }
        Hairline()
        onFoot()
        val backLabel = Words.many(P.player_back_seconds, settings.skipBack, Words.number(settings.skipBack))
        val held = heldPage != null
        LightBottomBar(listOf(
            LightBarButton.LightIcon(LightIcons.REWIND, onClick = { hub.skipBy(-settings.skipBack) }, contentDescription = backLabel),
            LightBarButton.Text(Words.of(when { !held -> S.player_hold_page; canFollow -> S.player_follow; else -> S.common_done }).uppercase(),
                onClick = { if (held) onFollow() else onHold(index, livePage) }),
            LightBarButton.LightIcon(if (ui.playing) LightIcons.PAUSE else LightIcons.PLAY, onClick = { hub.toggle() },
                contentDescription = Words.of(if (ui.playing) S.common_pause else S.common_play)),
        ))
    }
}
