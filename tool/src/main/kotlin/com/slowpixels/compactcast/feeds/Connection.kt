package com.slowpixels.compactcast.feeds

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.thelightphone.sdk.LightConnectivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Whether the phone is on Wi-Fi (any network that isn't metered), for "Download on Wi-Fi only". Kept as state, so the
 * rows that say "Waiting for Wi-Fi" can read it while drawing, and they change when it does. On the Light Phone it
 * follows the kit's own [LightConnectivity].
 */
object Connection {
    /**
     * An unmetered network that reaches the internet is up. False until the phone has said so ([watch]'s first reading):
     * it used to start as true, so anything picked before that reading went out as if on Wi-Fi, mobile data or not
     * (David, Dec 8). Not knowing counts as not on Wi-Fi: with Download on Wi-Fi only on, waiting costs nothing.
     */
    var wifi by mutableStateOf(false)
        private set

    /** Any network that reaches the internet is up. */
    var online by mutableStateOf(true)
        private set

    private var job: Job? = null

    /** What a reading of the network means for [wifi]: connected, and not metered. */
    internal fun isWifi(connected: Boolean, metered: Boolean) = connected && !metered

    /**
     * Starts following the network (once); [onWifi] runs on the main thread each time Wi-Fi comes back. The first
     * reading is taken here and now, before this returns, so call it before anything can be picked to download.
     */
    fun watch(net: LightConnectivity, onWifi: () -> Unit) {
        if (job != null) return
        runCatching { net.currentStatus }
            .onSuccess { wifi = isWifi(it.isConnected, it.isMetered); online = it.isConnected }
            // Then nothing counts as Wi-Fi, and with Download on Wi-Fi only on everything waits; this says why.
            .onFailure { android.util.Log.w("CompactCast", "The network can't be read", it) }
        job = CoroutineScope(Dispatchers.Main).launch {
            runCatching {
                net.observeNetworkStatus().map { isWifi(it.isConnected, it.isMetered) to it.isConnected }.distinctUntilChanged().collect { (now, on) ->
                    val was = wifi
                    val wasOnline = online
                    wifi = now
                    online = on
                    // Wi-Fi back, or any connection back after none: what was waiting can go on.
                    if ((now && !was) || (on && !wasOnline)) onWifi()
                }
            }
        }
    }
}
