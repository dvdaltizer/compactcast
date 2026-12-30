package com.thelightphone.sdk.car

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log

/** Implemented by a tool opting into the SDK's `light-car` capability. */
interface LightCarAppHandler {
    /** The authorized Light Car host first contacted the service; start background state. */
    fun onServiceCreated() {}

    /** Current state for Light Car's next poll. Called on the main thread. */
    fun state(): LightCarAppState

    /** A transport/app command from Light Car; [itemIndex] is set for `play_item`. */
    fun onCommand(command: String, itemIndex: Int = -1)

    /** An address query typed on the projected screen (`search` command). */
    fun onSearch(query: String) {}

    /** Pan the projected map (`map_scroll` command; deltas are fractions of the map frame). */
    fun onMapScroll(dx: Float, dy: Float) {}

    /** Pinch-zoom the projected map (`map_scale` command; focus is normalized 0..1). */
    fun onMapScale(factor: Float, focusX: Float, focusY: Float) {}

    /** Visible map area as fractions of the map frame (`map_viewport` command). */
    fun onMapViewport(left: Float, top: Float, right: Float, bottom: Float) {}

    /**
     * Visible rectangles in the projected video frame and original map-image
     * frame. The default preserves compatibility with handlers implementing
     * the original video-frame-only callback.
     */
    fun onMapViewport(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        mapLeft: Float,
        mapTop: Float,
        mapRight: Float,
        mapBottom: Float,
    ) = onMapViewport(left, top, right, bottom)

    /** Recenter/cycle the map location mode (`map_locate` command). */
    fun onMapLocate() {}
}

/** Process-local registration point for the tool's [LightCarAppHandler]. */
object LightCarAppRegistry {
    @Volatile
    var handler: LightCarAppHandler? = null
        private set

    fun register(handler: LightCarAppHandler) {
        this.handler = handler
    }
}

/**
 * Exported bound service implementing the Light Car app protocol. Declared by
 * the `light-car` capability in the tool's generated manifest; tools only
 * register a [LightCarAppHandler] with [LightCarAppRegistry].
 */
class LightCarAppService : Service() {
    private var handlerInitialized = false

    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        onProtocolMessage(message)
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun onProtocolMessage(message: Message) {
        if (!isAuthorizedHost(message.sendingUid)) {
            Log.w(TAG, "Rejected Light Car protocol message from an unauthorized uid")
            return
        }
        initializeHandler()
        when (message.what) {
            LightCarProtocol.MSG_STATE_REQUEST -> replyState(message)
            LightCarProtocol.MSG_COMMAND -> {
                val command = message.data?.getString(LightCarProtocol.KEY_COMMAND)
                val itemIndex = message.data?.getInt(LightCarProtocol.KEY_ITEM_INDEX, -1) ?: -1
                val data = message.data ?: Bundle()
                val text = data.getString(LightCarProtocol.KEY_TEXT).orEmpty()
                val handler = LightCarAppRegistry.handler
                if (command != null && handler != null) {
                    runCatching {
                        when (command) {
                            LightCarProtocol.CMD_SEARCH -> handler.onSearch(text)
                            LightCarProtocol.CMD_MAP_SCROLL -> handler.onMapScroll(
                                data.getFloat(LightCarProtocol.KEY_MAP_DX),
                                data.getFloat(LightCarProtocol.KEY_MAP_DY),
                            )
                            LightCarProtocol.CMD_MAP_SCALE -> handler.onMapScale(
                                data.getFloat(LightCarProtocol.KEY_MAP_SCALE, 1f),
                                data.getFloat(LightCarProtocol.KEY_MAP_FOCUS_X, 0.5f),
                                data.getFloat(LightCarProtocol.KEY_MAP_FOCUS_Y, 0.5f),
                            )
                            LightCarProtocol.CMD_MAP_VIEWPORT -> dispatchMapViewport(
                                handler = handler,
                                left = data.getFloat(LightCarProtocol.KEY_MAP_LEFT, 0f),
                                top = data.getFloat(LightCarProtocol.KEY_MAP_TOP, 0f),
                                right = data.getFloat(LightCarProtocol.KEY_MAP_RIGHT, 1f),
                                bottom = data.getFloat(LightCarProtocol.KEY_MAP_BOTTOM, 1f),
                                mapLeft = data.getFloat(LightCarProtocol.KEY_MAP_FRAME_LEFT, 0f),
                                mapTop = data.getFloat(LightCarProtocol.KEY_MAP_FRAME_TOP, 0f),
                                mapRight = data.getFloat(LightCarProtocol.KEY_MAP_FRAME_RIGHT, 1f),
                                mapBottom = data.getFloat(LightCarProtocol.KEY_MAP_FRAME_BOTTOM, 1f),
                            )
                            LightCarProtocol.CMD_MAP_LOCATE -> handler.onMapLocate()
                            else -> handler.onCommand(command, itemIndex)
                        }
                    }.onFailure { Log.e(TAG, "Light Car app command failed: $command", it) }
                }
                replyState(message)
            }
        }
    }

    private fun initializeHandler() {
        if (handlerInitialized) return
        val handler = LightCarAppRegistry.handler ?: return
        handlerInitialized = true
        runCatching { handler.onServiceCreated() }
            .onFailure { Log.e(TAG, "Light Car app setup failed", it) }
    }

    private fun isAuthorizedHost(callingUid: Int): Boolean {
        val hostUid = runCatching {
            packageManager.getPackageUid(LightCarProtocol.HOST_PACKAGE_NAME, 0)
        }.getOrNull() ?: return false
        // Do not authorize a shared UID that also belongs to another package.
        return isAuthorizedLightCarHost(
            callingUid,
            hostUid,
            packageManager.getPackagesForUid(callingUid),
        )
    }

    private fun replyState(message: Message) {
        val replyTo = message.replyTo ?: return
        val raw = runCatching { LightCarAppRegistry.handler?.state() }
            .getOrNull()
        val state = raw?.withBoundedMapImage() ?: LightCarAppState(ready = false, status = "Starting")
        if (raw != null && state.mapImage == null && raw.mapImage?.isNotEmpty() == true) {
            Log.w(TAG, state.error)
        }
        val reply = Message.obtain(null, LightCarProtocol.MSG_STATE_REPLY).apply {
            data = state.toBundle()
        }
        runCatching { replyTo.send(reply) }
            .onFailure { Log.w(TAG, "Light Car app state reply failed: ${it.message}") }
    }

    private fun LightCarAppState.toBundle(): Bundle = Bundle().apply {
        putBoolean(LightCarProtocol.KEY_READY, ready)
        putString(LightCarProtocol.KEY_STATUS, status)
        putString(LightCarProtocol.KEY_TITLE, title)
        putString(LightCarProtocol.KEY_SUBTITLE, subtitle)
        putString(LightCarProtocol.KEY_ALBUM, album)
        putBoolean(LightCarProtocol.KEY_PLAYING, playing)
        putBoolean(LightCarProtocol.KEY_BUFFERING, buffering)
        putBoolean(LightCarProtocol.KEY_HAS_QUEUE, hasQueue)
        putLong(LightCarProtocol.KEY_POSITION_MS, positionMs)
        putLong(LightCarProtocol.KEY_DURATION_MS, durationMs)
        putString(LightCarProtocol.KEY_ERROR, error)
        putStringArrayList(LightCarProtocol.KEY_ITEM_IDS, ArrayList(itemIds))
        putStringArrayList(LightCarProtocol.KEY_ITEM_TITLES, ArrayList(itemTitles))
        putStringArrayList(LightCarProtocol.KEY_ITEM_SUBTITLES, ArrayList(itemSubtitles))
        putInt(LightCarProtocol.KEY_ACTIVE_ITEM, activeItem)
        putBoolean(LightCarProtocol.KEY_SHUFFLE, shuffle)
        putString(LightCarProtocol.KEY_ICON, icon)
        putInt(LightCarProtocol.KEY_MAP_REVISION, mapRevision)
        putString(LightCarProtocol.KEY_MAP_MIME, mapMime)
        putString(LightCarProtocol.KEY_MANEUVER, maneuver)
        putFloat(LightCarProtocol.KEY_SPEED_MPS, speedMps)
        putFloat(LightCarProtocol.KEY_SPEED_LIMIT_MPS, speedLimitMps)
        putString(LightCarProtocol.KEY_DISTANCE_UNIT, distanceUnit)
        if (mapImage != null) putByteArray(LightCarProtocol.KEY_MAP_IMAGE, mapImage)
    }

    private companion object {
        const val TAG = "LightCarAppService"
    }
}
