package com.slowpixels.compactcast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.edit.WorkService
import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.LibraryData
import com.slowpixels.compactcast.model.Podcast
import com.slowpixels.compactcast.model.Settings
import com.slowpixels.compactcast.model.mode
import com.slowpixels.compactcast.play.PlayerHub
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable

/** Which of the home lists is showing, for the life of the tool: the Kompakt's tabs, by its numbers (Settings.TAB_NAMES). */
object Home {
    var list by mutableIntStateOf(0)
}

/**
 * Home: one of the Kompakt's lists (My Feed, New, Shows, Downloads, Playlists, Snips), its name at the top. A tap on the
 * name chooses another, as the Kompakt's tabs do; the lists scroll under the finger. Refresh at the top left and Settings
 * at the right, as Light's tools keep their two most used buttons; search and Add at the foot, with the small player.
 */
@InitialScreen
class HomeScreen(sealed: SealedLightActivity) : Page(sealed) {
    init { Cast.attach(this, lightContext, DefaultLightAudio(sealed)) }

    override fun willShow() {
        super.willShow()
        if (Pick.on) Pick.end()
    }

    override fun onScreenDestroy() { Cast.detach(this) }

    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val hidden by Cast.lib.hiddenShows.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val checking by Actions.checking.collectAsState()
        val snips by Cast.snips.all.collectAsState()
        val lists = Settings.availableTabs(settings.tabOrder, data.playlists.isNotEmpty(), snips.isNotEmpty())
        val tab = Home.list.takeIf { it in lists } ?: 0
        val names = Settings.TAB_NAMES
        // Light's own bar. Refresh is greyed while new episodes are being checked for and comes back bright when it's
        // done: nothing spins (David, Dec 8), since LightOS can turn animation off.
        LightTopBar(
            leftButton = LightBarButton.Icon(lightIconPainter(LightIcons.REFRESH, faded = checking), onClick = { Actions.checkForNew() },
                enabled = !checking, contentDescription = Words.of(if (checking) S.home_checking_new else S.home_check_new)),
            center = LightTopBarCenter.Text(names[tab].uppercase(), onClick = { open { ListsScreen(it) } }),
            rightButton = LightBarButton.LightIcon(LightIcons.SETTINGS, onClick = { open { SettingsScreen(it) } }, contentDescription = Words.of(S.common_settings)),
            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
        )
        Hairline()
        val lib = Cast.lib
        val openEpisode: (String) -> Unit = { id -> open { EpisodeScreen(it, id) } }
        fun play(e: Episode) {
            Actions.play(e)
            open { PlayerScreen(it) }
        }
        // A list of its own per list: each opens at the top.
        key(tab) {
            val state = listPlace(tab)
            val startPick: () -> Unit = { open { HomePickScreen(it, tab, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) } }
            when (tab) {
                0, 5, 2 -> HomePickableList(tab, state, data, hidden, settings, { open(it) }, openEpisode, { play(it) }, onPick = startPick)
                    .also { shown -> topStays(shown.firstOrNull()) }
                1 -> {
                    val shows = remember(data, hidden) { lib.shows().sortedBy { it.title.trim().lowercase().removePrefix("the ") } }
                    if (settings.showsLook == "art") {
                        val cols = settings.showColumns
                        val rows = remember(shows, cols) { shows.chunked(cols) }
                        val colGap = when (cols) { 4 -> 0.4f; 3 -> 0.55f; else -> 0.9f }.gridUnitsAsDp()
                        val rowGap = when (cols) { 4 -> 0.55f; 3 -> 0.75f; else -> 1.0f }.gridUnitsAsDp()
                        ScrollList(
                            state = state,
                            contentPadding = PaddingValues(top = 0.85f.gridUnitsAsDp(), bottom = 1.2f.gridUnitsAsDp()),
                        ) {
                            if (shows.isEmpty()) item { Note(Words.of(S.home_empty_add)) }
                            items(rows, key = { row -> "$cols:" + row.joinToString(":") { it.id } }) { row ->
                                Row(
                                    Modifier.fillMaxWidth().padding(bottom = rowGap),
                                    horizontalArrangement = Arrangement.spacedBy(colGap),
                                ) {
                                    for (p in row) {
                                        ShowTile(p, settings.displaySize, Modifier.weight(1f)) { open { ShowScreen(it, p.id) } }
                                    }
                                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    } else {
                        ScrollList(state) {
                            if (shows.isEmpty()) item { Note(Words.of(S.home_empty_add)) }
                            items(shows, key = { it.id }) { p -> ShowRow(p, showSummary(p), art = false) { open { ShowScreen(it, p.id) } } }
                        }
                    }
                }
                3 -> ScrollList(state) {
                    items(data.playlists, key = { "pl" + it.id }) { pl ->
                        Item(pl.name, detail = Words.many(P.home_episodes, pl.episodeIds.size, Words.number(pl.episodeIds.size)), caps = false) {
                            open { PlaylistScreen(it, pl.id) }
                        }
                        Dotted()
                    }
                }
                4 -> ScrollList(state) {
                    items(snips, key = { "s" + it.id }) { s -> SnipRow(s) { open { SnipScreen(it, s.id) } } }
                }
            }
        }
        // Light's own bar: search at the left, Add at the right. Where the episode is shows in the small player above.
        Foot(listOf(
            LightBarButton.LightIcon(LightIcons.SEARCH, onClick = { open { EpisodeSearchScreen(it) } }, contentDescription = Words.of(S.home_search_hint)),
            LightBarButton.LightIcon(LightIcons.ADD, onClick = { open { AddScreen(it) } }, contentDescription = Words.of(S.home_add_podcast)),
        ))
    }
}

/**
 * Multi-select on a home list (My Feed, New, Downloads): pushed as its own page on LightActivity's back stack so
 * system Back exits Pick mode cleanly without closing the app, and cancelling Delete keeps the selection intact.
 */
class HomePickScreen(
    sealed: SealedLightActivity,
    private val tab: Int,
    private val initialIndex: Int = 0,
    private val initialOffset: Int = 0,
) : Page(sealed) {
    override fun onScreenDestroy() {
        Pick.end()
    }

    /** Kept on the screen, not remembered while drawing: Delete › Cancel comes back to where the list was. */
    private val pickList = LazyListState(initialIndex, initialOffset)

    @Composable
    override fun ColumnScope.Body() {
        if (!Pick.on) { LaunchedEffect(this@HomePickScreen) { goBack() }; return }
        val data by Cast.lib.state.collectAsState()
        val hidden by Cast.lib.hiddenShows.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val ids = Pick.ids
        LightTopBar(
            leftButton = LightBarButton.LightIcon(LightIcons.CLOSE, onClick = { goBack() }, contentDescription = Words.of(S.common_close)),
            center = LightTopBarCenter.Text(Words.many(P.home_episodes, ids.size, Words.number(ids.size)).uppercase()),
            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
        )
        Hairline()
        val state = pickList
        val shown = HomePickableList(tab, state, data, hidden, settings, { open(it) }, {}, {})
        // An episode that leaves the list while it's chosen (New drops it once played) is no longer counted or acted on.
        LaunchedEffect(shown) { Pick.keepOnly(shown) }
        val allPicked = shown.isNotEmpty() && ids.containsAll(shown)
        Foot(listOf(
            LightBarButton.Icon(lightIconPainter(LightIcons.TRASH, faded = ids.isEmpty()), enabled = ids.isNotEmpty(), contentDescription = Words.of(S.common_delete), onClick = {
                val chosen = ids
                open { AskScreen(it, deleteQuestion(chosen.size), Words.many(P.home_delete_sheet_detail, chosen.size), Words.of(S.common_delete)) {
                    Actions.deleteMany(chosen)
                    Pick.end()
                    this@HomePickScreen.goBack()
                } }
            }),
            LightBarButton.Text(Words.of(S.home_played).uppercase(), enabled = ids.isNotEmpty(), onClick = {
                Actions.markPlayedMany(ids)
                Pick.end()
                goBack()
            }),
            LightBarButton.Text(Words.of(if (allPicked) S.home_pick_none else S.home_pick_all).uppercase(), onClick = { Pick.all(shown) }),
        ), player = false)
    }
}

/** One pickable home episode list (0 = My Feed, 5 = New, 2 = Downloads); returns the ordered shown episode IDs. */
@Composable
private fun ColumnScope.HomePickableList(
    tab: Int,
    state: LazyListState,
    data: LibraryData,
    hidden: Set<String>,
    settings: Settings.Values,
    open: ((SealedLightActivity) -> SimpleLightScreen<Unit>) -> Unit,
    openEpisode: (String) -> Unit,
    play: (Episode) -> Unit,
    onPick: (() -> Unit)? = null,
): List<String> {
    val lib = Cast.lib
    return when (tab) {
        0 -> {
            val feed = remember(data, hidden) { lib.myFeed() }
            val fresh = remember(data, hidden, settings.feedLimit) { lib.newEpisodes(settings.feedLimit) }
            val inProgressAll = remember(data, hidden) { lib.inProgress() }
            val ready = lib.sortFeed(feed.filter { it.state.isDone }, settings.feedSort)
            val editing = lib.sortFeed(feed.filter { !it.state.isDone }, settings.feedSort)
            val inProgress = inProgressAll.filter { e -> feed.none { it.id == e.id } && fresh.none { it.id == e.id } }
            val freshSorted = lib.sortFeed(fresh, settings.feedSort)
            val all = if (settings.groupFeed) emptyList() else lib.sortFeed((ready + editing + inProgress + freshSorted).distinctBy { it.id }, settings.feedSort)
            val shown = if (settings.groupFeed) (ready + editing + inProgress + freshSorted).map { it.id }.distinct() else all.map { it.id }
            ScrollList(state) {
                if (data.podcasts.none { it.followed } && feed.isEmpty()) item { Welcome(open = open) }
                else if (feed.isEmpty() && fresh.isEmpty() && inProgress.isEmpty()) item {
                    Note(if (data.episodes.values.any { it.state.isDone || it.played }) Words.of(S.home_feed_caught_up) else Words.of(S.home_feed_nothing_edited))
                }
                fun section(label: String, list: List<Episode>, k: String) {
                    if (list.isEmpty()) return
                    item(key = "label-$k") { Heading(label) }
                    items(list, key = { k + it.id }) { EpisodeRow(it, openEpisode, { play(it) }, pickable = true, onPick = onPick) }
                }
                if (settings.groupFeed) {
                    section(Words.of(S.home_group_ready), ready, "r")
                    section(Words.of(S.home_group_editing), editing, "e")
                    section(Words.of(S.home_group_in_progress), inProgress, "p")
                    section(Words.of(S.home_group_not_edited), freshSorted, "n")
                } else {
                    items(all, key = { "a" + it.id }) { EpisodeRow(it, openEpisode, { play(it) }, pickable = true, onPick = onPick) }
                }
            }
            shown
        }
        5 -> {
            val newest = remember(data, hidden) { lib.newReleases() }
            ScrollList(state) {
                if (newest.isEmpty()) item { Note(if (data.podcasts.none { it.followed }) Words.of(S.home_empty_add) else Words.of(S.home_new_empty)) }
                items(newest, key = { "w" + it.id }) { EpisodeRow(it, openEpisode, { play(it) }, showDay = true, pickable = true, onPick = onPick) }
            }
            newest.map { it.id }
        }
        2 -> {
            val downloads = remember(data, hidden) { lib.downloads() }
            val sizes = remember(data) { lib.downloadSizes() }
            ScrollList(state) {
                if (downloads.isEmpty()) item { Note(Words.of(S.home_downloads_empty)) }
                else item { Heading("${Words.many(P.home_episodes, downloads.size, Words.number(downloads.size))} · ${sizeText(sizes.values.sum())}") }
                items(downloads, key = { "d" + it.id }) { EpisodeRow(it, openEpisode, { play(it) }, note = sizeText(sizes[it.id] ?: 0), pickable = true, onPick = onPick) }
            }
            downloads.map { it.id }
        }
        else -> emptyList()
    }
}

/** The first thing a new listener sees on My Feed: what CompactCast is, and the two first steps. */
@Composable
private fun Welcome(open: ((SealedLightActivity) -> SimpleLightScreen<Unit>) -> Unit) {
    val s = Cast.settings.v
    Heading(Words.of(S.home_welcome_title))
    Note(Words.of(S.home_welcome_intro))
    Item(Words.of(S.home_add_podcast)) { open { AddScreen(it) } }
    Gap()
    Heading(Words.of(S.home_welcome_ai_title))
    Note(if (WorkService.aiReady()) Words.of(S.home_welcome_ai_ready) else Words.of(S.home_welcome_ai_needs))
    if (!WorkService.aiReady() || !s.transcriptionReady) Item(Words.of(S.home_welcome_set_up_ai)) { open { AiEditingScreen(it) } }
}

/** A show's quiet facts in a list: what's done to it, how new episodes arrive, how many came out lately. */
fun showSummary(p: com.slowpixels.compactcast.model.Podcast): String {
    val n = Cast.lib.unplayedRecent(p.id)
    val mode = WorkService.rulesNow(p.rules, p.language).mode
    return listOf(modeName(mode), policyLabel(p.rules.newEpisodes),
        if (n > 0) Words.many(P.home_show_new_count, n, Words.number(n)) else "").filter { it.isNotBlank() }.joinToString(" · ")
}

fun modeName(mode: String) = when (mode) {
    "asIs" -> Words.of(S.home_mode_as_is)
    "chapters" -> Words.of(S.home_mode_chapters)
    "transcript" -> Words.of(S.home_mode_transcript)
    else -> Words.of(S.home_mode_ai)
}

fun policyLabel(p: String) = when (p) {
    "autoEdit" -> Words.of(S.home_policy_automatic)
    "ask" -> Words.of(S.home_policy_ask)
    else -> Words.of(S.home_policy_ignore)
}

/** One square artwork card in the Shows gallery (4-across small, 3-across medium, 2-across large). */
@Composable
private fun ShowTile(p: Podcast, displaySize: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val unread = Cast.lib.unplayedRecent(p.id)
    val mode = WorkService.rulesNow(p.rules, p.language).mode
    val colors = LightThemeTokens.colors
    val isSmall = displaySize == "small"
    val isLarge = displaySize == "large"
    val badgeStyle = TextStyle(
        fontFamily = LightThemeTokens.typography.detail.fontFamily,
        fontSize = (if (isSmall) 12f else if (isLarge) 15.5f else 13.5f).designVerticalPxToSp(),
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    )
    Column(modifier.press(onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Artwork(
                p.artworkUrl,
                Modifier.fillMaxWidth().aspectRatio(1f),
                maxPx = if (isSmall) 220 else if (isLarge) 420 else 280,
                corner = if (isSmall) 5.dp else if (isLarge) 8.dp else 6.dp,
            )
            if (unread > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding((if (isSmall) 0.2f else if (isLarge) 0.4f else 0.28f).gridUnitsAsDp())
                        .clip(CircleShape)
                        .background(colors.content, CircleShape)
                        .border(1.5.dp, colors.background, CircleShape)
                        .padding(
                            horizontal = (if (isSmall) 0.24f else if (isLarge) 0.45f else 0.32f).gridUnitsAsDp(),
                            vertical = (if (isSmall) 0.05f else if (isLarge) 0.12f else 0.08f).gridUnitsAsDp(),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(unread.toString(), style = badgeStyle, color = colors.background, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height((if (isSmall) 0.2f else if (isLarge) 0.35f else 0.25f).gridUnitsAsDp()))
        val titleVariant = if (isLarge) LightTextVariant.Fine else LightTextVariant.Detail
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (p.explicit) ExplicitMark(explicitAlign(lift = isLarge), variant = titleVariant)
            if (isSmall) {
                Text(
                    text = shortShowName(p.title),
                    style = TextStyle(
                        fontFamily = LightThemeTokens.typography.detail.fontFamily,
                        fontSize = 15.5f.designVerticalPxToSp(),
                        fontWeight = FontWeight.Normal,
                    ),
                    color = colors.content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.alignByBaseline(),
                )
            } else {
                LightText(
                    shortShowName(p.title),
                    titleVariant,
                    Modifier.alignByBaseline(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isLarge) {
            LightText(modeName(mode), LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The home lists to choose from: minimal monochrome icons, live counts, and clear active indicator. */
class ListsScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val hidden by Cast.lib.hiddenShows.collectAsState()
        val snips by Cast.snips.all.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val lib = Cast.lib
        val lists = Settings.availableTabs(settings.tabOrder, data.playlists.isNotEmpty(), snips.isNotEmpty())
        val counts = remember(data, hidden, snips, settings.feedLimit) {
            val feed = lib.myFeed()
            val fresh = lib.newEpisodes(settings.feedLimit)
            val inProgress = lib.inProgress().filter { e -> feed.none { it.id == e.id } && fresh.none { it.id == e.id } }
            val myFeedCount = (feed + fresh + inProgress).mapTo(HashSet()) { it.id }.size
            mapOf(
                0 to myFeedCount,
                5 to lib.newReleases().size,
                1 to lib.shows().size,
                2 to lib.downloads().size,
                3 to data.playlists.size,
                4 to snips.size,
            )
        }
        val colors = LightThemeTokens.colors
        val countStyle = TextStyle(
            fontFamily = LightThemeTokens.typography.fine.fontFamily,
            fontSize = 20f.designVerticalPxToSp(),
            fontFeatureSettings = "tnum",
        )
        BackBar(Words.of(S.app_name), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            for ((idx, t) in lists.withIndex()) {
                val active = Home.list == t
                val glyph = when (t) {
                    0 -> Glyph.FEED
                    5 -> Glyph.NEW
                    1 -> Glyph.SHOWS
                    2 -> Glyph.DOWNLOADS
                    3 -> Glyph.PLAYLISTS
                    else -> Glyph.SNIPS
                }
                Row(
                    Modifier.fillMaxWidth()
                        .press({ Home.list = t; goBack() })
                        .semantics(mergeDescendants = true) { selected = active }
                        .padding(vertical = 0.8f.gridUnitsAsDp()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(glyph, size = 1.75f.gridUnitsAsDp(), alpha = if (active) 1f else 0.72f)
                    Spacer(Modifier.width(1.0f.gridUnitsAsDp()))
                    LightText(Settings.TAB_NAMES[t].uppercase(), LightTextVariant.Copy, Modifier.weight(1f), underline = active)
                    val n = counts[t] ?: 0
                    if (n > 0) {
                        Box(
                            Modifier.clip(CircleShape)
                                .then(
                                    if (active) Modifier.background(colors.content, CircleShape)
                                    else Modifier.border(1.dp, colors.content.copy(alpha = 0.35f), CircleShape),
                                )
                                .padding(horizontal = 0.6f.gridUnitsAsDp(), vertical = 0.14f.gridUnitsAsDp()),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = n.toString(),
                                style = countStyle,
                                color = if (active) colors.background else colors.content.copy(alpha = 0.78f),
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (idx < lists.lastIndex) Dotted()
            }
        }
    }
}
