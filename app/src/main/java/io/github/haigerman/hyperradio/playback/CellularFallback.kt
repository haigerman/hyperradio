package io.github.haigerman.hyperradio.playback

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper

/**
 * Weicht bei schwachem WLAN auf Mobilfunk aus: fordert das Mobilfunknetz an (auch wenn WLAN
 * verbunden ist) und leitet alle Verbindungen von HyperRadio darüber – das übrige Handy bleibt im
 * WLAN. [onSwitched] meldet auf dem Haupt-Thread, wenn umgeschaltet wurde (true) bzw. zurück (false).
 */
class CellularFallback(
    private val connectivity: ConnectivityManager,
    private val onSwitched: (viaCellular: Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Läuft HyperRadio gerade über Mobilfunk? */
    var active = false
        private set

    /** Wird Mobilfunk gerade angefordert oder genutzt? */
    val requested: Boolean get() = callback != null

    /** Ist das Handy gerade im WLAN (und nutzt HyperRadio es)? */
    fun onWifi(): Boolean {
        if (active) return false
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /** Mobilfunk anfordern; meldet sich über [onSwitched], sobald er bereitsteht. */
    fun activate() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (callback !== this) return@post
                    if (connectivity.bindProcessToNetwork(network)) {
                        active = true
                        onSwitched(true)
                    }
                }
            }

            override fun onLost(network: Network) {
                main.post { if (callback === this) release(notify = true) }
            }

            override fun onUnavailable() {
                // kein Mobilfunk (z. B. mobile Daten aus) – im WLAN bleiben
                main.post { if (callback === this) release(notify = false) }
            }
        }
        callback = cb
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivity.requestNetwork(request, cb, REQUEST_TIMEOUT_MS)
        } catch (_: Exception) {
            callback = null
        }
    }

    /** Zurück ins normale Netz (WLAN). */
    fun deactivate() = release(notify = true)

    private fun release(notify: Boolean) {
        val cb = callback ?: return
        callback = null
        val wasActive = active
        active = false
        try {
            connectivity.bindProcessToNetwork(null)
            connectivity.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        if (notify && wasActive) onSwitched(false)
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000

        /**
         * Auf Mobilfunk ausweichen? Nur im WLAN, wenn erlaubt, noch nicht ausgewichen – und wenn
         * der Sender zu lange puffert oder ein Verbindungsfehler auftrat.
         */
        fun shouldFallBack(enabled: Boolean, onWifi: Boolean, alreadyRequested: Boolean, stalledMs: Long, error: Boolean): Boolean =
            enabled && onWifi && !alreadyRequested && (error || stalledMs >= STALL_MS)

        const val STALL_MS = 8_000L
    }
}
