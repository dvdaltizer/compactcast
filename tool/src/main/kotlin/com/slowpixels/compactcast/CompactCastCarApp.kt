package com.slowpixels.compactcast

import com.slowpixels.compactcast.model.Episode
import com.thelightphone.sdk.LightSdkApplication
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.lightAudio
import com.thelightphone.sdk.car.LightCarAppHandler
import com.thelightphone.sdk.car.LightCarAppState
import com.thelightphone.sdk.car.LightCarProtocol

/**
 * CompactCast on Light Car's projected Android Auto screen (Light Car app protocol v1).
 * The car page shows what [PlayerHub] is playing, offers My Feed as a tappable library, and its
 * transport controls map to the same actions as CompactCast's own buttons and lock screen. Light
 * Car may bind the service with no screen open, so the first call boots [Cast] headlessly with a
 * detached Light player for the lock screen and background playback.
 */
object CompactCastCarApp : LightCarAppHandler {
    private const val MAX_ITEMS = 8
    private val HEADLESS = Any()
    private var headlessAudio: LightAudio? = null

    override fun onServiceCreated() {
        val app = LightSdkApplication.appContext
        Cast.start(SealedLightContext(app))
        if (!Cast.player.hasAudio) {
            val audio = headlessAudio ?: app.lightAudio().also { headlessAudio = it }
            Cast.player.attach(HEADLESS, audio)
        }
    }

    override fun state(): LightCarAppState {
        if (!ready()) return LightCarAppState(ready = false, status = "Starting")
        val lib = Cast.lib
        val hub = Cast.player
        val ui = hub.ui.value
        val episode = ui.episodeId?.let(lib::episode)
        val show = episode?.let { lib.podcast(it.podcastId) }
        val items = libraryItems()
        val playing = hub.isPlaying || ui.playing
        return LightCarAppState(
            ready = true,
            status = when {
                playing -> "Playing"
                episode != null -> "Paused"
                else -> "Nothing playing"
            },
            title = episode?.title.orEmpty(),
            subtitle = show?.title.orEmpty(),
            album = "",
            playing = playing,
            buffering = false,
            hasQueue = episode != null || items.isNotEmpty(),
            positionMs = (hub.position() * 1000).toLong().coerceAtLeast(0L),
            durationMs = (ui.duration * 1000).toLong().coerceAtLeast(0L),
            itemIds = items.map { it.id },
            itemTitles = items.map { it.title },
            itemSubtitles = items.map { e -> lib.podcast(e.podcastId)?.title.orEmpty() },
            activeItem = items.indexOfFirst { it.id == episode?.id },
            shuffle = false,
            icon = LightCarProtocol.ICON_PODCAST,
        )
    }

    override fun onCommand(command: String, itemIndex: Int) {
        if (!ready()) return
        val hub = Cast.player
        when (command) {
            LightCarProtocol.CMD_TOGGLE -> hub.toggle()
            LightCarProtocol.CMD_PLAY -> if (!hub.isPlaying) hub.toggle()
            LightCarProtocol.CMD_PAUSE -> if (hub.isPlaying) hub.toggle()
            // Like the lock screen and headset buttons: next and previous skip by the listener's skip lengths.
            LightCarProtocol.CMD_NEXT -> hub.skipBy(Cast.settings.v.skipForward)
            LightCarProtocol.CMD_PREVIOUS -> hub.skipBy(-Cast.settings.v.skipBack)
            LightCarProtocol.CMD_PLAY_ITEM -> libraryItems().getOrNull(itemIndex)?.let { hub.play(it) }
        }
    }

    private fun libraryItems(): List<Episode> = Cast.lib.myFeed().take(MAX_ITEMS)

    private fun ready(): Boolean = runCatching {
        Cast.lib
        Cast.player
        true
    }.getOrDefault(false)
}
