package com.slowpixels.compactcast.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** App-wide preferences, in the tool's own settings file ([Prefs]). */
class Settings(file: File) {
    private val p = Prefs(file)

    data class Values(
        val skipBack: Int = 15,
        val skipForward: Int = 30,
        val speed: Float = 1f,
        /** Pauses longer than a moment are shortened. */
        val smartSpeed: Boolean = true,
        /** Louder, more even voices. Off unless switched on. */
        val voiceBoost: Boolean = false,
        /** How often every show is checked for new episodes, in hours. */
        val refreshHours: Int = 2,
        /** Most episodes of one show waiting in My Feed (-1 = no limit); shows can override it. */
        val feedLimit: Int = 3,
        /** Show where you are in the whole episode beside the chapter times. */
        val showEpisodeTime: Boolean = true,
        /** My Feed's order: "newest", "oldest", "shortest" or "show". */
        val feedSort: String = "newest",
        /** At the end of an episode, the next one downloaded in My Feed plays. */
        val continuousPlayback: Boolean = false,
        /** My Feed in sections (Ready, Downloading, In progress, Not downloaded); off, one list in the chosen order. */
        val groupFeed: Boolean = false,
        /** Downloads wait for Wi-Fi (an unmetered network); Play still streams on mobile data. */
        val wifiOnly: Boolean = true,
        /** My Feed and New as plain rows ("list"), or with each episode's artwork beside it ("art"). */
        val feedLook: String = "art",
        /** Shows as a grid of their artwork ("art"), or as a list ("list"). */
        val showsLook: String = "art",
        /** The player shows the episode's artwork; off, its show and title in large words instead. */
        val playerArt: Boolean = true,
        /** "auto", "ask" or "ignore": what a newly followed show does with its new episodes (Settings › My Feed). */
        val newEpisodes: String = "auto",
        /**
         * Episodes their feed marks explicit are left out of My Feed, New and show pages, and aren't downloaded by
         * themselves. Off on a new install (David, Dec 11): a plain player shows every episode, each explicit one
         * marked with an E, and Settings › My Feed has the switch.
         */
        val hideExplicit: Boolean = false,
        /** The Light Phone's page: dark (LightOS's own start) or light. A tool can't follow LightOS's own setting. */
        val lightPage: Boolean = false,
        /** Artwork and grid sizing in Shows and My Feed: "small", "medium" (default), or "large". */
        val displaySize: String = "medium",
    ) {
        val showColumns: Int get() = when (displaySize) { "small" -> 4; "large" -> 2; else -> 3 }
        val rowArtUnits: Float get() = when (displaySize) { "small" -> 2.3f; "large" -> 4.3f; else -> 3.2f }
        val rowArtPx: Int get() = when (displaySize) { "small" -> 140; "large" -> 240; else -> 200 }
    }

    init {
        // What an earlier version kept and this one has no use for goes, so nothing old is left lying in the file.
        val gone = p.all.keys - KEYS
        if (gone.isNotEmpty()) p.edit().apply { gone.forEach { remove(it) } }.apply()
    }

    private val _values = MutableStateFlow(read())
    val values: StateFlow<Values> = _values
    val v get() = _values.value

    private fun read(): Values {
        val d = Values()
        fun one(key: String, start: String, vararg known: String) = p.getString(key, start)?.takeIf { it in known } ?: start
        return Values(
            skipBack = p.getInt("skipBack", d.skipBack),
            skipForward = p.getInt("skipForward", d.skipForward),
            speed = p.getFloat("speed", d.speed),
            smartSpeed = p.getBoolean("smartSpeed", d.smartSpeed),
            voiceBoost = p.getBoolean("voiceBoost", d.voiceBoost),
            refreshHours = p.getInt("refreshHours", d.refreshHours),
            feedLimit = p.getInt("feedLimit", d.feedLimit),
            showEpisodeTime = p.getBoolean("showEpisodeTime", d.showEpisodeTime),
            feedSort = one("feedSort", d.feedSort, "newest", "oldest", "shortest", "show"),
            continuousPlayback = p.getBoolean("continuousPlayback", d.continuousPlayback),
            groupFeed = p.getBoolean("groupFeed", d.groupFeed),
            wifiOnly = p.getBoolean("wifiOnly", d.wifiOnly),
            feedLook = one("feedLook", d.feedLook, "art", "list"),
            showsLook = one("showsLook", d.showsLook, "art", "list"),
            playerArt = p.getBoolean("playerArt", d.playerArt),
            newEpisodes = newEpisodesChoice(p.getString("newEpisodes", null)) ?: d.newEpisodes,
            hideExplicit = p.getBoolean("hideExplicit", d.hideExplicit),
            lightPage = p.getBoolean("lightPage", d.lightPage),
            displaySize = one("displaySize", d.displaySize, "small", "medium", "large"),
        )
    }

    /** One change at a time: it's called from the main thread and from background work. */
    @Synchronized fun update(change: (Values) -> Values) {
        val n = change(v)
        p.edit()
            .putInt("skipBack", n.skipBack)
            .putInt("skipForward", n.skipForward)
            .putFloat("speed", n.speed)
            .putBoolean("smartSpeed", n.smartSpeed)
            .putBoolean("voiceBoost", n.voiceBoost)
            .putInt("refreshHours", n.refreshHours)
            .putInt("feedLimit", n.feedLimit)
            .putBoolean("showEpisodeTime", n.showEpisodeTime)
            .putString("feedSort", n.feedSort)
            .putBoolean("continuousPlayback", n.continuousPlayback)
            .putBoolean("groupFeed", n.groupFeed)
            .putBoolean("wifiOnly", n.wifiOnly)
            .putString("feedLook", n.feedLook)
            .putString("showsLook", n.showsLook)
            .putBoolean("playerArt", n.playerArt)
            .putString("newEpisodes", n.newEpisodes)
            .putBoolean("hideExplicit", n.hideExplicit)
            .putBoolean("lightPage", n.lightPage)
            .putString("displaySize", n.displaySize)
            .apply()
        _values.value = n
    }

    companion object {
        /** Every setting there is, by the name it's saved under. */
        private val KEYS = setOf(
            "skipBack", "skipForward", "speed", "smartSpeed", "voiceBoost", "refreshHours", "feedLimit", "showEpisodeTime",
            "feedSort", "continuousPlayback", "groupFeed", "wifiOnly", "feedLook", "showsLook", "playerArt", "newEpisodes",
            "hideExplicit", "lightPage", "displaySize",
        )
    }
}
