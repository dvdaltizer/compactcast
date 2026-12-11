package com.slowpixels.compactcast.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slowpixels.compactcast.Actions
import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.feeds.Directory
import com.slowpixels.compactcast.feeds.Opml
import com.slowpixels.compactcast.feeds.SearchResult
import com.slowpixels.compactcast.model.Clock
import com.slowpixels.compactcast.model.SearchFold
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** What Add a podcast found, for the life of the tool, so coming back to it finds the same results. */
private object Found {
    var query by mutableStateOf("")
    var searchedQuery by mutableStateOf<String?>(null)
    var results by mutableStateOf<List<SearchResult>?>(null)
    var message by mutableStateOf<String?>(null)
}

/**
 * Add a podcast: a search of Apple's directory (in the listener's own country first), each result opening the show's
 * page before it's added. OPML files put in CompactCast's Shows folder with Light's Tool Manager are offered to
 * import, and the shows followed now can be saved there.
 */
class AddScreen(sealed: SealedLightActivity) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        var searching by remember { mutableStateOf(false) }
        var retry by remember { mutableIntStateOf(0) }
        LaunchedEffect(this@AddScreen, Found.query, retry) {
            val q = Found.query.trim()
            if (q.isEmpty()) {
                Found.searchedQuery = null
                Found.results = null
                Found.message = null
                searching = false
                return@LaunchedEffect
            }
            if (q == Found.searchedQuery && Found.results != null) return@LaunchedEffect
            searching = true
            Found.message = null
            val r = withContext(Dispatchers.IO) { runCatching { Directory.search(q) } }
            searching = false
            r.onSuccess {
                Found.searchedQuery = q
                Found.results = it
                if (it.isEmpty()) Found.message = Words.of(S.settings_add_none_found)
            }.onFailure {
                Found.searchedQuery = null
                Found.results = emptyList()
                Found.message = it.message ?: Words.of(S.home_no_connection)
            }
        }
        val opmls = remember(data) { Opmls.files() }
        BackBar(Words.of(S.home_add_podcast), back = { goBack() })
        Hairline()
        ScrollList(listPlace(Found.searchedQuery)) {
            item {
                Field(Found.query, Words.of(S.common_search)) {
                    type(Words.of(S.home_add_podcast), Found.query, Words.of(S.common_search), submitIcon = LightIcons.SEARCH) { q ->
                        if (q.trim() == Found.query.trim() && Found.searchedQuery == null) retry++
                        Found.query = q
                    }
                }
            }
            if (searching) item { Note(Words.of(S.settings_add_searching), lighten = true) }
            Found.message?.let { m -> item { Note(m, lighten = true) } }
            val results = Found.results
            if (results != null && !searching) items(results, key = { it.feedUrl }) { r ->
                val kept = data.podcasts.firstOrNull { it.feedUrl == r.feedUrl && it.followed }
                val followed = kept != null
                Row(
                    Modifier.fillMaxWidth()
                        .press({ if (kept != null) open { ShowScreen(it, kept.id) } else open { ShowPreviewScreen(it, r) } })
                        .padding(vertical = 0.6f.gridUnitsAsDp()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(r.artworkUrl, Modifier.size(ROW_ART.gridUnitsAsDp()), maxPx = ROW_ART_PX, corner = 6.dp)
                    Spacer(Modifier.width(0.95f.gridUnitsAsDp()))
                    Column(Modifier.weight(1f).padding(end = 0.65f.gridUnitsAsDp())) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (r.explicit) ExplicitMark(explicitAlign(), variant = LightTextVariant.Subheading)
                            LightText(r.title, LightTextVariant.Subheading, Modifier.alignByBaseline(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (r.author.isNotBlank()) LightText(r.author, LightTextVariant.Fine, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (followed) StatBadge(Words.of(S.common_open), strong = true)
                    else GlyphIcon(Glyph.CHEVRON, size = 1.2f.gridUnitsAsDp(), alpha = 0.42f)
                }
                Dotted(Modifier.padding(start = (ROW_ART + 0.95f).gridUnitsAsDp()))
            }
            if (Found.query.isBlank()) item {
                Heading(Words.of(S.light_opml_title))
                if (opmls.isEmpty()) Note(Words.of(S.light_opml_how), lighten = true)
                for (f in opmls) Item(f.name, value = Words.of(S.light_import).uppercase(), caps = false) {
                    val feeds = runCatching { Opml.parse(f.readText()) }.getOrDefault(emptyList())
                    if (feeds.isEmpty()) Feedback.show(Words.of(S.light_opml_empty)) else Actions.importOpml(feeds)
                }
            }
        }
        Foot(null, player = false)
    }
}

/** OPML files in the Shows folder Light's Tool Manager shows on a computer (ToolEntryPoint). */
object Opmls {
    const val FOLDER = "shows"
    private fun dir() = File(Cast.context?.filesDir ?: File("."), "shared/$FOLDER").apply { mkdirs() }

    fun files(): List<File> = dir().listFiles { f -> f.isFile && (f.name.endsWith(".opml", true) || f.name.endsWith(".xml", true)) }
        ?.sortedByDescending { it.lastModified() }.orEmpty()

    /** Saves the shows followed now as "CompactCast shows.opml" in the Shows folder. */
    fun export(): Boolean {
        val shows = Cast.lib.shows().map { it.title to it.feedUrl }
        return com.slowpixels.compactcast.model.writeWhole(File(dir(), Words.of(S.settings_export_file)), Opml.write(shows))
    }
}

/**
 * Search your shows (Kompakt 1.0.58): every episode of the shows you follow, by words that begin words in its title, its
 * show's name or its notes; title matches first, newest first.
 */
object EpisodeSearch {
    class Entry(val id: String, val pub: Long, val head: String, val notes: String)

    const val MAX = 100

    suspend fun entries(notes: Map<String, String>?): List<Entry> = withContext(Dispatchers.Default) {
        val lib = Cast.lib
        lib.awaitArchive()
        val data = lib.data
        val shows = data.podcasts.filter { it.followed }.associate { it.id to SearchFold.fold(it.title) }
        data.episodes.values.mapNotNull { e ->
            val show = shows[e.podcastId] ?: return@mapNotNull null
            if (lib.hidesExplicit(e)) return@mapNotNull null
            Entry(e.id, e.pubDate, SearchFold.fold(e.title) + show, notes?.get(e.id).orEmpty())
        }
    }

    fun search(index: List<Entry>, query: String): List<String> {
        val typed = SearchFold.typed(query)
        if (typed.isEmpty()) return emptyList()
        val inTitle = ArrayList<Entry>()
        val inNotes = ArrayList<Entry>()
        for (e in index) {
            if (typed.all { e.head.contains(it) }) inTitle += e
            else if (typed.all { e.head.contains(it) || e.notes.contains(it) }) inNotes += e
        }
        return (inTitle.sortedByDescending { it.pub } + inNotes.sortedByDescending { it.pub }).take(MAX).map { it.id }
    }
}

class EpisodeSearchScreen(sealed: SealedLightActivity) : Page(sealed) {
    private var query by mutableStateOf("")
    private var asked = false

    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        LaunchedEffect(this@EpisodeSearchScreen) {
            if (!asked) {
                asked = true
                type(Words.of(S.home_search_hint), query, Words.of(S.common_search), submitIcon = LightIcons.SEARCH) { q -> query = q }
            }
        }
        val index by produceState<List<EpisodeSearch.Entry>?>(null) {
            value = EpisodeSearch.entries(null)
            value = EpisodeSearch.entries(Cast.lib.searchNotesIndex())
        }
        val found by produceState(emptyList<String>(), index, query) {
            val i = index ?: return@produceState
            value = withContext(Dispatchers.Default) { EpisodeSearch.search(i, query) }
        }
        BackBar(Words.of(S.home_search_hint), back = { goBack() })
        Hairline()
        ScrollList(listPlace(query)) {
            item { Field(query, Words.of(S.common_search)) { type(Words.of(S.home_search_hint), query, Words.of(S.common_search), submitIcon = LightIcons.SEARCH) { q -> query = q } } }
            if (query.isNotBlank() && index != null && found.isEmpty()) item { Note(Words.of(S.home_search_none), lighten = true) }
            items(found, key = { it }) { id ->
                val e = data.episodes[id] ?: return@items
                EpisodeRow(e, { x -> open { EpisodeScreen(it, x) } }, { Actions.play(e); open { PlayerScreen(it) } })
            }
        }
        Foot(null)
    }
}

/** A playlist: Play plays it through in its order (David, Nov 26), from the first not yet played. */
class PlaylistScreen(sealed: SealedLightActivity, private val id: String) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        val settings by Cast.settings.values.collectAsState()
        val pl = data.playlists.firstOrNull { it.id == id }
        if (pl == null) { LaunchedEffect(this@PlaylistScreen) { goBack() }; return }
        val eps = remember(data, settings.hideExplicit, pl.episodeIds) {
            pl.episodeIds.mapNotNull { data.episodes[it] }.filterNot { Cast.lib.hidesExplicit(it) }
        }
        BackBar(pl.name, back = { goBack() })
        Hairline()
        ScrollList(listPlace()) {
            if (eps.isEmpty()) item { Note(Words.of(S.home_playlist_empty)) }
            items(eps, key = { it.id }) { e ->
                EpisodeRow(e, { x -> open { EpisodeScreen(it, x) } }, { Actions.play(e); open { PlayerScreen(it) } })
            }
        }
        Foot(listOf(
            LightBarButton.LightIcon(LightIcons.TRASH, onClick = {
                open { AskScreen(it, Words.of(S.light_delete_playlist_question, pl.name), null, Words.of(S.common_delete)) { Cast.lib.deletePlaylistWithUndo(id) } }
            }, contentDescription = Words.of(S.common_delete)),
            if (eps.isEmpty()) null else LightBarButton.Text(Words.of(S.common_play).uppercase(), onClick = {
                val first = eps.firstOrNull { !it.played } ?: eps.first()
                val rest = eps.map { it.id }.let { ids -> ids.drop(ids.indexOf(first.id) + 1) }
                Cast.lib.edit { d -> d.copy(upNext = rest) }
                Actions.play(first, inPlaylist = true)
                open { PlayerScreen(it) }
            }),
            null,
        ))
    }
}

/** Adding episodes to a playlist: one of yours, or a new one. */
class AddToPlaylistScreen(sealed: SealedLightActivity, private val ids: List<String>) : Page(sealed) {
    @Composable
    override fun ColumnScope.Body() {
        val data by Cast.lib.state.collectAsState()
        BackBar(Words.many(P.home_add_to_playlist, ids.size, Words.number(ids.size)), back = { goBack() })
        Hairline()
        Rows {
            Item(Words.of(S.home_new_playlist)) {
                type(Words.of(S.home_playlist_name), "", Words.of(S.home_create_playlist)) { name ->
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) {
                        Cast.lib.newPlaylist(trimmed, ids)
                        Feedback.show(Words.of(S.home_added_to_new))
                        goBack()
                    }
                }
            }
            for (pl in data.playlists) Item(pl.name, detail = Words.many(P.home_episodes, pl.episodeIds.size, Words.number(pl.episodeIds.size)), caps = false) {
                Cast.lib.addToPlaylist(pl.id, ids); Feedback.show(Words.of(S.home_added_to, pl.name)); goBack()
            }
        }
    }
}
