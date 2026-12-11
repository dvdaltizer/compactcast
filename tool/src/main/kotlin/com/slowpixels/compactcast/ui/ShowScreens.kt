package com.slowpixels.compactcast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.Downloads
import com.slowpixels.compactcast.feeds.Html
import com.slowpixels.compactcast.feeds.ParsedFeed
import com.slowpixels.compactcast.feeds.SearchResult
import com.slowpixels.compactcast.model.Clock
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Show notes as plain paragraphs (Light has no browser, so links are only words). */
fun notesText(paragraph: List<Html.Piece>): String = paragraph.joinToString("") { it.text }

fun limitLabel(n: Int) = if (n < 0) Words.of(S.home_limit_all) else "$n"

/** A show you follow: its picture and how its new episodes come, then its episodes. Refresh at the foot; its settings at the top. */
class ShowScreen(sealed: SealedLightActivity, private val id: String) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val hidden by Cast.lib.hiddenShows.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val lib = Cast.lib
        val p = data.podcasts.firstOrNull { it.id == id }
        if (p == null || !p.followed || p.id in hidden) { LaunchedEffect(this@ShowScreen) { goBack() }; return }
        val checkingShows by Actions.checkingShows.collectAsState()
        val checking = id in checkingShows
        val episodes = remember(data, settings.hideExplicit) { lib.shownEpisodes(id) }
        val hiddenExplicit = remember(data, settings.hideExplicit) { lib.hiddenExplicit(id) }
        BackBar(shortShowName(p.title), back = { goBack() },
            right = LightBarButton.LightIcon(LightIcons.SETTINGS, onClick = { open { ShowSettingsScreen(it, id) } }, contentDescription = Words.of(S.home_show_settings)))
        Hairline()
        ScrollList(listPlace()) {
            item {
                val unread = lib.unplayedRecent(p.id)
                Row(Modifier.fillMaxWidth().padding(vertical = 0.7f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(p.artworkUrl, Modifier.size(6.6f.gridUnitsAsDp()), maxPx = 320, corner = 8.dp)
                    Spacer(Modifier.width(1f.gridUnitsAsDp()))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (p.explicit) ExplicitMark(explicitAlign(), variant = LightTextVariant.Copy)
                            LightText(p.title, LightTextVariant.Copy, Modifier.alignByBaseline(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.height(0.45f.gridUnitsAsDp()))
                        StatBadge(policyLabel(p.rules.newEpisodes))
                        if (unread > 0) {
                            Spacer(Modifier.height(0.3f.gridUnitsAsDp()))
                            LightText(Words.many(P.home_show_new_count, unread, Words.number(unread)), LightTextVariant.Detail, lighten = true, maxLines = 1)
                        }
                    }
                }
                Hairline()
            }
            if (hiddenExplicit > 0) item { Item(Words.many(P.home_explicit_hidden, hiddenExplicit, Words.number(hiddenExplicit)), caps = false) { open { FeedSettingsScreen(it) } } }
            items(episodes, key = { it.id }) { e ->
                EpisodeRow(e, { eid -> open { EpisodeScreen(it, eid) } }, {
                    Actions.play(e)
                    open { PlayerScreen(it) }
                }, showPodcast = false)
            }
        }
        // Light's own bar: refresh is greyed while the show is checked and bright again when it's done (nothing spins).
        Foot(listOf(LightBarButton.Icon(lightIconPainter(LightIcons.REFRESH, faded = checking), enabled = !checking,
            contentDescription = Words.of(if (checking) S.home_checking_new else S.home_check_new), onClick = { Actions.checkShow(id)
            }), null))
    }
}

/** What a show's details page takes from its feed, worked out off the main thread: a long-running show has thousands. */
private class ShowDetails(feed: ParsedFeed) {
    val artworkUrl = feed.artworkUrl
    val count = feed.items.size
    val about = Html.paragraphs(feed.summary)
    val latest = feed.newest(20).map { it to feed.explicitOf(it) }
    val explicit = feed.explicit == true
}

/**
 * A show found by search, before it's added: what it's about and what it has put out lately, with ADD at the foot. One
 * episode can be taken without following the show (David, Nov 23: "I may not want to subscribe and only listen to one").
 */
class ShowPreviewScreen(sealed: SealedLightActivity, private val show: SearchResult) : Page(sealed) {
    private val read = Actions.readFeed(show.feedUrl)
    private var adding by mutableStateOf(false)

    @Composable
    override fun ColumnScope.Body() {
        val details by produceState<Result<ShowDetails>?>(null, read) { value = read.await().map { withContext(Dispatchers.Default) { ShowDetails(it) } } }
        val d = details?.getOrNull()
        val scope = rememberCoroutineScope()
        val data by Cast.lib.state.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val kept = data.podcasts.firstOrNull { it.feedUrl == show.feedUrl }
        val latest = d?.latest?.let { all -> if (settings.hideExplicit) all.filterNot { it.second } else all }.orEmpty()
        val hiddenLatest = (d?.latest?.size ?: 0) - latest.size
        BackBar(Words.of(S.home_show_title), back = { goBack() })
        Hairline()
        ScrollList(listPlace()) {
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 0.7f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(show.artworkUrl ?: d?.artworkUrl, Modifier.size(6.6f.gridUnitsAsDp()), maxPx = 320, corner = 8.dp)
                    Spacer(Modifier.width(1f.gridUnitsAsDp()))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (show.explicit || d?.explicit == true) ExplicitMark(explicitAlign(), variant = LightTextVariant.Copy)
                            LightText(show.title, LightTextVariant.Copy, Modifier.alignByBaseline(), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                        if (show.author.isNotBlank()) LightText(show.author, LightTextVariant.Fine, lighten = true, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        LightText(when {
                            details == null -> Words.of(S.home_loading)
                            d == null -> Words.of(S.home_feed_load_failed)
                            else -> Words.many(P.home_episodes, d.count, Words.number(d.count))
                        }, LightTextVariant.Fine, lighten = true)
                    }
                }
            }
            if (d != null) {
                items(d.about) { para -> LightText(notesText(para), LightTextVariant.Paragraph, Modifier.padding(vertical = 0.3f.gridUnitsAsDp())) }
                if (d.latest.isNotEmpty()) item { Heading(Words.of(S.home_latest_episodes)) }
                if (hiddenLatest > 0) item { Item(Words.many(P.home_explicit_hidden, hiddenLatest, Words.number(hiddenLatest)), caps = false) { open { FeedSettingsScreen(it) } } }
                items(latest) { (item, explicit) ->
                    val eid = remember(item, data.podcasts) { Cast.lib.episodeId(show.feedUrl, item) }
                    val e = eid?.let { data.episodes[it] }
                    Row(Modifier.fillMaxWidth().press({
                        if (e != null) open { EpisodeScreen(it, e.id) }
                        else Actions.takeOne(show.feedUrl, read, item, get = false) { x -> navigateTo({ EpisodeScreen(it, x) }) }
                    }).padding(vertical = 0.6f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 1f.gridUnitsAsDp())) {
                            LightText(item.title, LightTextVariant.Copy, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (explicit) ExplicitMark(explicitAlign(), variant = LightTextVariant.Fine)
                                LightText(listOfNotNull(item.pubDate?.let { longDate(it) }, e?.let { brief(it).ifBlank { null } }
                                    ?: item.duration?.takeIf { it > 0 }?.let { Clock.minutes(it) }).joinToString(" · "), LightTextVariant.Fine, Modifier.alignByBaseline(), lighten = true, maxLines = 1)
                            }
                        }
                        if (e != null) RowAction(e) { Actions.play(e); open { PlayerScreen(it) } }
                        else if (eid != null && !item.audioUrl.isNullOrBlank()) CirclePlayButton(
                            playing = false,
                            label = Words.of(S.common_play),
                            modifier = Modifier.size(MinTouch),
                            filled = false,
                        ) {
                            Actions.takeOne(show.feedUrl, read, item, get = false, play = true) { navigateTo({ PlayerScreen(it) }) }
                        }
                    }
                    Dotted()
                }
            }
        }
        Band()
        ownFoot()
        LightBottomBar(listOf(LightBarButton.Text(Words.of(if (kept?.followed == true) S.common_open else S.common_add).uppercase(), enabled = !adding, onClick = {
            if (kept?.followed == true) { goBack(); navigateTo({ ShowScreen(it, kept.id) }); return@Text }
            adding = true
            scope.launch {
                val added = try {
                    Actions.follow(show.feedUrl, read).await().first
                } finally {
                    // Also when the page is left mid-follow (this is cancelled then; the follow carries on).
                    adding = false
                }
                if (added != null) { goBack(); navigateTo({ ShowScreen(it, added.id) }) }
            }
        })))
    }
}

/** A show's settings, as Settings is: a short list, each row its own screen. */
class ShowSettingsScreen(sealed: SealedLightActivity, private val id: String) : Page(sealed) {
    private var confirm by mutableStateOf(false)

    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val p = data.podcasts.firstOrNull { it.id == id }
        if (p == null) { LaunchedEffect(this@ShowSettingsScreen) { goBack() }; return }
        val r = p.rules
        LaunchedEffect(this@ShowSettingsScreen, confirm) { if (confirm) { kotlinx.coroutines.delay(4000); confirm = false } }
        BackBar(Words.of(S.home_show_settings), back = { goBack() })
        Hairline()
        Rows(rowsPlace) {
            LightText(p.title, LightTextVariant.Fine, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val limit = r.feedLimit ?: settings.feedLimit
            Item(Words.of(S.home_show_new_episodes), detail = policyLabel(r.newEpisodes) + if (r.newEpisodes == "ignore") "" else " · " +
                (if (limit < 0) Words.of(S.home_feed_all) else Words.many(P.home_feed_up_to, limit, Words.number(limit)))) { open { ShowPartScreen(it, id, "episodes") } }
            val speed = r.speed?.let { if (it == 1f) Words.of(S.home_speed_normal) else speedText(it) } ?: Words.of(S.home_speed_usual)
            val skips = listOfNotNull(
                r.skipIntroSeconds.takeIf { it > 0 }?.let { Words.of(S.home_skip_first) + " " + secondsShort(it.toInt()) },
                r.skipOutroSeconds.takeIf { it > 0 }?.let { Words.of(S.home_skip_last) + " " + secondsShort(it.toInt()) },
            )
            Item(Words.of(S.home_show_listening), detail = (listOf(speed) + skips).joinToString(" · ")) { open { ShowPartScreen(it, id, "listening") } }
            Dotted()
            Gap()
            Item(if (confirm) Words.of(S.home_unsubscribe_confirm) else Words.of(S.home_unsubscribe)) {
                if (confirm) { goBack(); Actions.deleteShow(p) } else confirm = true
            }
        }
    }
}

/** One part of a show's settings: plain lists of choices and switches. */
class ShowPartScreen(sealed: SealedLightActivity, private val id: String, private val part: String) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val p = data.podcasts.firstOrNull { it.id == id }
        if (p == null) { LaunchedEffect(this@ShowPartScreen) { goBack() }; return }
        val lib = Cast.lib
        val routes by lib.playlistRoutes.collectAsState()
        val r = p.rules
        fun loadedForShow(): String? = Cast.player.ui.value.episodeId?.takeIf { lib.episode(it)?.podcastId == id }
        when (part) {
            "episodes" -> {
                BackBar(Words.of(S.home_show_new_episodes), back = { goBack() })
                Hairline()
                Rows(rowsPlace) {
                    Heading(Words.of(S.home_when_one_comes_out))
                    for ((v, label, detail) in listOf(
                        Triple("auto", S.home_policy_automatic, S.home_new_auto_as_is),
                        Triple("ask", S.home_policy_ask, S.home_new_ask_detail), Triple("ignore", S.home_policy_ignore, S.home_new_ignore_detail),
                    )) Choice(Words.of(label), r.newEpisodes == v, Words.of(detail)) { lib.updateRules(id) { it.copy(newEpisodes = v) } }
                    if (r.newEpisodes != "ignore") {
                        Heading(Words.of(S.home_most_in_feed))
                        for (n in listOf<Int?>(null, 1, 3, 5, -1)) Choice(if (n == null) Words.of(S.home_usual_value, limitLabel(settings.feedLimit)) else limitLabel(n), r.feedLimit == n) {
                            lib.updateRules(id) { it.copy(feedLimit = n) }
                        }
                    }
                    val chosen = data.playlists.firstOrNull { it.id == routes[id] }
                    Heading(Words.of(S.home_also_playlist))
                    if (data.playlists.isEmpty()) Note(Words.of(S.home_also_playlist_none))
                    else {
                        for (pl in listOf(null) + data.playlists) Choice(pl?.name ?: Words.of(S.home_playlist_none), chosen?.id == pl?.id) { lib.routeShow(id, pl?.id) }
                        if (chosen != null) Item(Words.of(S.home_add_existing)) { lib.addExistingToRoute(id); Feedback.show(Words.of(S.home_added_to, chosen.name)) }
                    }
                }
            }
            else -> {
                BackBar(Words.of(S.home_show_listening), back = { goBack() })
                Hairline()
                Rows(rowsPlace) {
                    Heading(Words.of(S.home_speed))
                    for (s in listOf<Float?>(null, 1f, 1.2f, 1.5f, 1.8f, 2f)) Choice(when (s) {
                        null -> Words.of(S.home_usual_value, if (settings.speed == 1f) Words.of(S.home_speed_normal) else speedText(settings.speed))
                        1f -> Words.of(S.home_speed_normal); else -> speedText(s)
                    }, r.speed == s) {
                        lib.updateRules(id) { it.copy(speed = s) }
                        if (loadedForShow() != null) Cast.player.setSpeed(s ?: Cast.settings.v.speed)
                    }
                    Heading(Words.of(S.home_always_skip))
                    Item(Words.of(S.home_skip_first), secondsShort(r.skipIntroSeconds.toInt()))
                    Row {
                        WordButton("−5") {
                            lib.updateRules(id) { it.copy(skipIntroSeconds = maxOf(0.0, it.skipIntroSeconds - 5)) }
                            loadedForShow()?.let { Cast.player.refreshSkips(it) }
                        }
                        Spacer(Modifier.width(2f.gridUnitsAsDp()))
                        WordButton("+5") {
                            lib.updateRules(id) { it.copy(skipIntroSeconds = it.skipIntroSeconds + 5) }
                            loadedForShow()?.let { Cast.player.refreshSkips(it) }
                        }
                    }
                    Item(Words.of(S.home_skip_last), secondsShort(r.skipOutroSeconds.toInt()))
                    Row {
                        WordButton("−5") {
                            lib.updateRules(id) { it.copy(skipOutroSeconds = maxOf(0.0, it.skipOutroSeconds - 5)) }
                            loadedForShow()?.let { Cast.player.refreshSkips(it) }
                        }
                        Spacer(Modifier.width(2f.gridUnitsAsDp()))
                        WordButton("+5") {
                            lib.updateRules(id) { it.copy(skipOutroSeconds = it.skipOutroSeconds + 5) }
                            loadedForShow()?.let { Cast.player.refreshSkips(it) }
                        }
                    }
                }
            }
        }
    }
}

/** "15 s", for the seconds always skipped. */
private fun secondsShort(n: Int) = Words.many(P.home_seconds_short, n, Words.number(n))

/**
 * An episode: its title and show, how it's doing, PLAY at the foot, then what you can do with it, its chapters and its
 * show notes.
 */
class EpisodeScreen(sealed: SealedLightActivity, private val id: String) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val e = data.episodes[id]
        if (e == null) { LaunchedEffect(this@EpisodeScreen) { goBack() }; return }
        val p = data.podcasts.firstOrNull { it.id == e.podcastId }
        val published = rememberPublished(e)
        val notes by Cast.lib.notes.collectAsState()
        LaunchedEffect(this@EpisodeScreen) { Cast.lib.readNotesNow() }
        val playerUi by Cast.player.loaded.collectAsState()
        val playingThis = playerUi.episodeId == e.id && playerUi.playing
        val noteText = notes?.get(e.id).orEmpty()
        val paragraphs by produceState(emptyList<List<Html.Piece>>(), noteText) { value = withContext(Dispatchers.Default) { Html.withoutLinks(Html.paragraphs(noteText)) } }
        val colors = LightThemeTokens.colors
        val notesStyle = TextStyle(
            fontFamily = LightThemeTokens.typography.paragraph.fontFamily,
            fontSize = 21f.designVerticalPxToSp(),
            lineHeight = 31f.designVerticalPxToSp(),
            fontWeight = FontWeight.Normal,
        )
        BackBar(Words.of(S.home_episode_title), back = { goBack() })
        Hairline()
        ScrollList(listPlace(), contentPadding = PaddingValues(top = 0.7f.gridUnitsAsDp(), bottom = 1.5f.gridUnitsAsDp())) {
            item {
                Row(Modifier.fillMaxWidth().padding(bottom = 0.65f.gridUnitsAsDp()), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(e.artworkUrl ?: p?.artworkUrl, Modifier.size(5.4f.gridUnitsAsDp()), maxPx = 280, corner = 7.dp)
                    Spacer(Modifier.width(0.95f.gridUnitsAsDp()))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (e.explicit) ExplicitMark(explicitAlign(lift = false))
                            LightText(
                                listOf(p?.title?.let { shortShowName(it) }.orEmpty(), shortDate(e.pubDate))
                                    .filter { it.isNotBlank() }.joinToString(" · ").uppercase(),
                                LightTextVariant.Detail,
                                Modifier.alignByBaseline(),
                                lighten = true,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(0.15f.gridUnitsAsDp()))
                        LightText(e.title, LightTextVariant.Copy, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        val meta = status(e)
                        if (meta.isNotBlank()) {
                            Spacer(Modifier.height(0.15f.gridUnitsAsDp()))
                            LightText(meta, LightTextVariant.Detail, lighten = true, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            item {
                val actionButtons = buildList {
                    when {
                        e.state.isBusy -> add(Words.of(S.home_stop_download) to { Actions.stopDownload(e) })
                        e.state.kind == "failed" -> add(Words.of(S.common_try_again) to { Actions.download(e) })
                        !e.isDownloaded -> add(Words.of(S.home_download) to { Actions.download(e) })
                    }
                    add(Words.of(if (e.played) S.home_mark_unplayed else S.home_mark_played) to { Actions.markPlayed(e, !e.played) })
                    add(Words.of(S.light_add_to_playlist) to { open { AddToPlaylistScreen(it, listOf(e.id)) } })
                    if (e.isDownloaded) add(Words.of(S.home_remove_download) to { Actions.removeDownload(e) })
                }
                // Each pill's 48 dp tap area is its row's height: no gap added on top.
                Column(Modifier.fillMaxWidth().padding(bottom = 0.5f.gridUnitsAsDp())) {
                    for (pair in actionButtons.chunked(2)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.55f.gridUnitsAsDp())) {
                            for ((label, click) in pair) {
                                ActionPill(label, Modifier.weight(1f), compact = true, stretch = true, onClick = click)
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
                Hairline()
            }
            val chapters = published?.chapters.orEmpty()
            if (chapters.isNotEmpty()) {
                item { Heading(Words.of(S.home_chapters_title)) }
                items(chapters) { c ->
                    Item(c.title, value = Clock.format(c.start), caps = false, chevron = true) {
                        if (Cast.player.ui.value.episodeId != id) Actions.play(e)
                        Cast.player.seek(c.start)
                        open { PlayerScreen(it) }
                    }
                    Dotted()
                }
            }
            if (paragraphs.isNotEmpty()) item { Heading(Words.of(S.home_show_notes)) }
            items(paragraphs) { para ->
                Text(
                    text = notesText(para),
                    style = notesStyle,
                    color = colors.content.copy(alpha = 0.82f),
                    modifier = Modifier.padding(vertical = 0.45f.gridUnitsAsDp()),
                )
            }
        }
        val canPlay = e.canPlay || playerUi.episodeId == e.id
        if (canPlay) Hairline()
        Foot(if (canPlay) listOf(LightBarButton.Text(Words.of(if (playingThis) S.common_pause else if (e.isInProgress) S.common_resume else S.common_play).uppercase(), onClick = {
            if (playingThis) Cast.player.toggle()
            else if (playerUi.episodeId == e.id) { Cast.player.toggle(); open { PlayerScreen(it) } }
            else { Actions.play(e); open { PlayerScreen(it) } }
        })) else null, player = false)
    }
}
