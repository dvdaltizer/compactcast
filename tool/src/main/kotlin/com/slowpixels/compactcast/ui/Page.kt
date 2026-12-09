package com.slowpixels.compactcast.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToDp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable

/**
 * LightOS's theme on a full screen, drawn in greys only. Light's screens are black and white, but a show's own words can
 * carry color emoji (a chapter called "You're welcome, 🇬🇧"), which Android draws in color; drawn through this, every
 * one comes out in greys, as LightOS's own screens show them (David, Dec 8). Pictures were greys already.
 */
@Composable
fun Themed(content: @Composable ColumnScope.() -> Unit) {
    val colors by LightThemeController.colors.collectAsState()
    LightTheme(colors = colors) {
        Column(
            Modifier.fillMaxSize().graphicsLayer { renderEffect = Greys }.background(LightThemeTokens.colors.background),
            content = content,
        )
    }
}

/** Everything drawn through it loses its color. */
private val Greys = android.graphics.RenderEffect.createColorFilterEffect(
    android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(0f) }),
).asComposeRenderEffect()

/**
 * Every screen of the tool. The kit draws every screen from the same spot, so what's remembered here is keyed on the
 * screen itself: an effect from the screen before would otherwise be taken as this one's and never run again.
 */
abstract class Page(sealed: SealedLightActivity) : SimpleLightScreen<Unit>(sealed) {
    private val shown = mutableIntStateOf(0)

    override fun willShow() {
        Cast.resumed.value = true
        shown.intValue++
    }

    /** The tool has left the screen: an Undo still on offer is done with, as on the Kompakt when it went to the background. */
    override fun onAppPause() {
        Cast.resumed.value = false
        Actions.commitPending()
        Cast.lib.saveNow()
    }

    /** Set while drawing when the screen drew its own foot (with the message line in it). */
    private var footDrawn = false

    private var listState = LazyListState()
    private var listShows: Any? = null

    /**
     * This screen's place in its list for as long as it's on the stack, so Back keeps your place (David's rule on the
     * Kompakt). LightActivity draws only the screen on top, so anything a screen remembers while drawing is forgotten
     * when another opens over it; this is kept on the screen itself. [what] names what the list is showing (a search's
     * words, which of Home's lists): when that changes, the list starts at its top again.
     */
    fun listPlace(what: Any? = null): LazyListState {
        if (what != listShows) { listShows = what; listState = LazyListState(); listFirstKnown = false }
        return listState
    }

    private var listFirst: Any? = null
    private var listFirstKnown = false

    /**
     * Call while drawing with the list's first row ([first]: its key, or null for an empty list). A list resting at
     * its very top stays at its top when rows arrive above that row: a refresh's new episodes, or a new order. A
     * lazy list otherwise holds on to the row that was first, so the new ones landed out of sight above it and the
     * list looked unchanged (third pass, Dec 8). A list that's been scrolled down keeps its place, as before.
     */
    fun topStays(first: Any?) {
        if (listFirstKnown && first == listFirst) return
        val moved = listFirstKnown
        listFirst = first
        listFirstKnown = true
        if (!moved) return
        val atTop = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
        if (atTop) listState.requestScrollToItem(0)
    }

    /** The same for a short screen of rows ([Rows]). */
    val rowsPlace = ScrollState(0)

    @Composable
    override fun Content() {
        @Suppress("UNUSED_VARIABLE") val n = shown.intValue
        key(this) {
            Themed {
                footDrawn = false
                Body()
                // A screen of rows with no foot of its own still shows the message line at the bottom.
                if (!footDrawn) Band()
            }
        }
    }

    /** A screen that draws Light's bar itself says so, after drawing [Band] above it. */
    fun ownFoot() { footDrawn = true }

    @Composable
    abstract fun ColumnScope.Body()

    fun open(screen: (SealedLightActivity) -> SimpleLightScreen<Unit>) { navigateTo(screen) }

    /**
     * Text entry through Light's recommended [editText] API: opens LightOS's system-wide keyboard app when available,
     * falling back to the SDK's embedded keyboard otherwise.
     */
    fun type(
        title: String,
        initial: String,
        submit: String,
        singleLine: Boolean = true,
        password: Boolean = false,
        submitIcon: LightIconConfiguration? = null,
        onDone: (String) -> Unit,
    ) {
        editText(
            title = title,
            text = initial,
            singleLine = singleLine,
            autoCapitalize = !password && !singleLine,
            password = password,
            submitLabel = submit.uppercase(),
            submitIcon = submitIcon,
        ) { result ->
            // After the editor has closed, not inside its own hand-back: the kit's built-in keyboard screen (used
            // when LightOS has no keyboard app) goes back as soon as this returns, and a screen opened from here (the
            // "Send to Gemini?" question after a key is typed) was the one that went (third pass).
            if (result is LightTextEditResult.Submitted) android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(result.text) }
        }
    }

    /** Edits either global AI instructions (`id == null`) or a show's custom instructions through [editText]. */
    fun editInstructions(id: String?) {
        val current = if (id == null) Cast.settings.v.globalInstructions
        else Cast.lib.podcast(id)?.rules?.customInstructions.orEmpty()
        type(
            title = Words.of(if (id == null) S.home_your_instructions else S.home_show_instructions),
            initial = current,
            submit = Words.of(S.common_save),
            singleLine = false,
        ) { typed ->
            val text = typed.trim()
            if (id == null) Cast.settings.update { it.copy(globalInstructions = text) }
            else Cast.lib.updateRules(id) { it.copy(customInstructions = text) }
        }
    }

    /** The foot of most screens: a message if there is one, the small player, then Light's bar. */
    @Composable
    fun ColumnScope.Foot(bar: List<LightBarButton?>?, player: Boolean = true) {
        footDrawn = true
        Band()
        if (player) SmallPlayer { open { PlayerScreen(it) } }
        if (bar != null) LightBottomBar(bar)
    }
}

/** A sub-screen's top, Light's own bar: a back arrow, the title, and maybe one button on the right. */
@Composable
fun BackBar(
    title: String,
    back: () -> Unit,
    right: LightBarButton? = null,
    onTitle: (() -> Unit)? = null,
) {
    LightTopBar(
        leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = back, contentDescription = Words.of(S.common_back)),
        center = LightTopBarCenter.Text(title.uppercase(), onClick = onTitle),
        rightButton = right,
        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
    )
}

/** A short screen of rows that scrolls if it must, with Light's own scroll bar. */
@Composable
fun ColumnScope.Rows(scroll: ScrollState = rememberScrollState(), rows: @Composable ColumnScope.() -> Unit) =
    LightScrollView(Modifier.fillMaxWidth().weight(1f).padding(start = 1f.gridUnitsAsDp(), end = 0.5f.gridUnitsAsDp()), scrollState = scroll, content = rows)

/**
 * A long list (My Feed, a show's hundreds of episodes): only the rows on screen are made, and it scrolls under the
 * finger, as David asked for the Light Phone (Nov 23: "scrolling should be a normal behavior"). A thin rail on the
 * right, as Light's own lists have, says where you are; it's drawn from the list's place, so nothing is composed again
 * as it moves.
 */
@Composable
fun ColumnScope.ScrollList(
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    startPadding: Dp? = null,
    endPadding: Dp? = null,
    content: LazyListScope.() -> Unit,
) {
    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(
                start = startPadding ?: 1f.gridUnitsAsDp(),
                end = endPadding ?: 1.25f.gridUnitsAsDp(),
            ),
            state = state,
            contentPadding = contentPadding,
            content = content,
        )
        Rail(state, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(0.75f.gridUnitsAsDp()))
    }
}

@Composable
private fun Rail(state: LazyListState, modifier: Modifier) {
    val color = LightThemeTokens.colors.content
    val track = LightThemeTokens.colors.contentSecondary
    val place by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val total = info.totalItemsCount
            val visible = info.visibleItemsInfo
            if (total == 0 || visible.isEmpty() || (state.firstVisibleItemIndex == 0 && !state.canScrollForward)) null
            else {
                val shown = visible.size.toFloat()
                val first = state.firstVisibleItemIndex + (state.firstVisibleItemScrollOffset.toFloat() / (visible.first().size.coerceAtLeast(1)))
                (first / total).coerceIn(0f, 1f) to (shown / total).coerceIn(0.05f, 1f)
            }
        }
    }
    Canvas(modifier) {
        val p = place ?: return@Canvas
        val x = size.width / 2
        drawLine(track, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
        val top = p.first * size.height
        val h = (p.second * size.height).coerceAtLeast(24f)
        drawRect(color, Offset(x - 2.5f, top.coerceAtMost(size.height - h)), Size(5f, h))
    }
}

/** One choice in a list; the one in use is underlined, as LightOS's own settings lists do (Joe, Nov 7). */
@Composable
fun Choice(label: String, selected: Boolean = false, detail: String? = null, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().press(onClick).semantics(mergeDescendants = true) { this.selected = selected }
            .padding(vertical = 0.6f.gridUnitsAsDp()),
    ) {
        LightText(label.uppercase(), LightTextVariant.Copy, underline = selected)
        if (detail != null) LightText(detail, LightTextVariant.Fine, lighten = true)
    }
}

/**
 * A few choices side by side (speeds, sizes): the chosen one underlined, as LightOS's own lists mark it (Joe, Nov 7),
 * each at least 48 dp tall to tap.
 */
@Composable
fun <T> ChoiceRow(options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        for ((value, label) in options) {
            val chosen = value == selected
            Box(
                Modifier.weight(1f).heightIn(min = MinTouch).press({ onSelect(value) })
                    .semantics(mergeDescendants = true) { role = Role.Tab; this.selected = chosen },
                contentAlignment = Alignment.Center,
            ) {
                LightText(label.uppercase(), LightTextVariant.Copy, underline = chosen, align = TextAlign.Center, maxLines = 1)
            }
        }
    }
}

/**
 * A row: what it is on the left and, if given, what it's set to on the right. Tappable when [onClick] is given.
 * [caps] off for things that are names rather than labels (a show, an episode).
 */
@Composable
fun Item(label: String, value: String? = null, detail: String? = null, caps: Boolean = true, lighten: Boolean = false,
         detailLines: Int = Int.MAX_VALUE, leading: Glyph? = null, chevron: Boolean = false,
         onLongClick: (() -> Unit)? = null, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.press(onClick, onLongClick) else Modifier)
            .semantics(mergeDescendants = true) {}.padding(vertical = 0.6f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            GlyphIcon(leading, alpha = if (lighten) 0.45f else 0.9f)
            Spacer(Modifier.width(0.9f.gridUnitsAsDp()))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val text = if (caps) label.uppercase() else label
                if (value == null) {
                    LightText(text, LightTextVariant.Copy, Modifier.weight(1f, fill = false), lighten = lighten, maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    LightText(text, LightTextVariant.Copy, Modifier.weight(1f).padding(end = 1f.gridUnitsAsDp()), lighten = lighten, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    LightText(value, LightTextVariant.Copy, align = TextAlign.End, lighten = true, maxLines = 1)
                }
            }
            if (!detail.isNullOrEmpty()) LightText(detail, LightTextVariant.Fine, lighten = true, maxLines = detailLines, overflow = TextOverflow.Ellipsis)
        }
        if (chevron) {
            Spacer(Modifier.width(0.5f.gridUnitsAsDp()))
            GlyphIcon(Glyph.CHEVRON, size = 1.25f.gridUnitsAsDp(), alpha = 0.42f)
        }
    }
}

/** A setting that's on or off: Light's own switch at the right, as LightOS's settings have it; the whole row one control. */
@Composable
fun Toggle(label: String, on: Boolean, detail: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().then(if (enabled) Modifier.press({ onChange(!on) }) else Modifier)
            .semantics(mergeDescendants = true) { role = Role.Switch; stateDescription = Words.of(if (on) S.common_on else S.common_off) }
            .padding(vertical = 0.6f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 1f.gridUnitsAsDp())) {
            LightText(label.uppercase(), LightTextVariant.Copy, lighten = !enabled, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) LightText(detail, LightTextVariant.Fine, lighten = true)
        }
        LightSwitch(on, enabled)
    }
}

/** Light's own switch, as LightOS's settings draw it. Faded when it can't be changed now. */
@Composable
fun LightSwitch(on: Boolean, enabled: Boolean = true) {
    LightIcon(
        if (on) LightIcons.TOGGLE_STATE_ON else LightIcons.TOGGLE_STATE_OFF, size = 2.2f, contentDescription = null,
        modifier = if (enabled) Modifier else Modifier.alpha(0.4f),
    )
}

/**
 * Something of the listener's that can be changed, shown as a field (Joe's note on Memo, Nov 9): its value in Heading
 * type over a line, a small label under it; a tap changes it.
 */
@Composable
fun Field(value: String, label: String, onClick: () -> Unit) {
    val colors = LightThemeTokens.colors
    Column(Modifier.fillMaxWidth().padding(top = 0.75f.gridUnitsAsDp(), bottom = 1f.gridUnitsAsDp()).lightClickable(onClick = onClick)
        .semantics(mergeDescendants = true) { role = Role.Button }) {
        LightText(value.ifEmpty { " " }, LightTextVariant.Heading, maxLines = 1, overflow = TextOverflow.Ellipsis, lighten = value.isEmpty())
        Spacer(Modifier.height(0.5f.gridUnitsAsDp()))
        Box(Modifier.fillMaxWidth().height(3f.designVerticalPxToDp()).background(colors.content))
        LightText(label, LightTextVariant.Detail, Modifier.padding(top = 0.4f.gridUnitsAsDp()), lighten = true)
    }
}

/** A key shown in a field without giving it away: dots, then its last four. */
fun hidden(code: String) = "•••• " + code.takeLast(4)

/** The space between two groups of rows, where a heading would say less than the gap. */
@Composable
fun Gap() = Spacer(Modifier.height(1.25f.gridUnitsAsDp()))

/** A few sentences of explanation. */
@Composable
fun Note(text: String, modifier: Modifier = Modifier, center: Boolean = false, lighten: Boolean = false) =
    LightText(text, LightTextVariant.Paragraph, modifier.fillMaxWidth().padding(vertical = 0.5f.gridUnitsAsDp()),
        align = if (center) TextAlign.Center else null, lighten = lighten)

/** A short line that heads a few rows. */
@Composable
fun Heading(text: String, modifier: Modifier = Modifier) = LightText(text.uppercase(), LightTextVariant.Detail,
    modifier.fillMaxWidth().padding(top = 1.25f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()).semantics { heading() }, lighten = true)

/** A fact shown, as LightOS's About does: a small label over its value. */
@Composable
fun Fact(label: String, value: String) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 0.5f.gridUnitsAsDp())) {
        LightText(label.uppercase(), LightTextVariant.Detail, lighten = true)
        LightText(value, LightTextVariant.Paragraph)
    }
}

/** A thin line across, between groups. */
@Composable
fun Hairline(modifier: Modifier = Modifier) =
    Box(modifier.fillMaxWidth().height(1.dp).background(LightThemeTokens.colors.content.copy(alpha = 0.30f)))

/** Tap, and hold when there's something to hold for. No press shading, as LightOS has none. */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.press(onClick: () -> Unit, onLongClick: (() -> Unit)? = null): Modifier =
    if (onLongClick == null) lightClickable(onClick = onClick)
    else combinedClickable(interactionSource = null, indication = null, onLongClick = onLongClick, onClick = onClick)

/**
 * The tool's message line ([Feedback]): just above the foot, a few seconds, with at most one word to tap on its right
 * (UNDO). A tap anywhere else on it puts it away.
 */
@Composable
fun Band() {
    val entry by Feedback.state.collectAsState()
    val current = entry ?: return
    Column(Modifier.fillMaxWidth().lightClickable { Feedback.dismiss() }) {
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.6f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
            LightText(bannerText(current.text), LightTextVariant.Paragraph, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
            val label = current.actionLabel
            // Undo: at least 48 dp to tap, whatever the word's size.
            if (label != null) Box(
                Modifier.padding(start = 0.5f.gridUnitsAsDp()).defaultMinSize(minWidth = MinTouch, minHeight = MinTouch)
                    .lightClickable { Feedback.runAction() }.semantics { role = Role.Button },
                contentAlignment = Alignment.Center,
            ) { LightText(label.uppercase(), LightTextVariant.Copy, underline = true) }
        }
    }
}

/** A screen that asks before doing something that can't be undone, or before anything is sent somewhere. */
class AskScreen(
    sealed: SealedLightActivity,
    private val question: String,
    private val detail: String?,
    private val yes: String,
    private val no: String = Words.of(S.common_cancel),
    private val onNo: () -> Unit = {},
    private val onYes: () -> Unit,
) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        BackBar("", back = { goBack(); onNo() })
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2f.gridUnitsAsDp()), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LightText(question, LightTextVariant.Copy, align = TextAlign.Center)
                if (detail != null) LightText(detail, LightTextVariant.Paragraph, Modifier.padding(top = 1f.gridUnitsAsDp()), align = TextAlign.Center, lighten = true)
            }
        }
        ownFoot()
        LightBottomBar(listOf(
            LightBarButton.Text(no.uppercase(), onClick = { goBack(); onNo() }),
            LightBarButton.Text(yes.uppercase(), onClick = { goBack(); onYes() }),
        ))
    }
}

/** Runs [block] once each time this screen comes back (keyed on the screen, as [Page.Content] says). */
@Composable
fun OnShow(page: Any, block: suspend () -> Unit) {
    LaunchedEffect(page) { block() }
}
