package com.music.spotui.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot

/**
 * Data saver (a switch in the profile menu): on mobile data or another metered network
 * (never on Wi-Fi) the app uses no data at all, as if offline. Every connection is
 * refused ([check], [interceptor], the WebView and Glide guards), the hidden Spotify
 * player is shut down, and only downloaded songs and Local Files play. Back on Wi-Fi,
 * the player is rebuilt.
 */
object DataSaver {
    private const val PREFS = "myspoti_prefs"
    private const val KEY = "DataSaver"

    /** The user's switch. */
    var enabled by mutableStateOf(false)
        private set
    /** The current network costs data (mobile data, a hotspot). */
    var metered by mutableStateOf(false)
        private set
    /** True when the device has a validated internet connection. */
    var online by mutableStateOf(true)
        private set
    private var context: Context? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile private var wasActive = false

    /** The saver is on and applies right now. */
    val active: Boolean get() = enabled && metered

    /** True when the app cannot stream online (either offline or Data Saver on mobile data). */
    val effectiveOffline: Boolean get() = active || !online

    /** A connection refused by the data saver. */
    class Blocked : java.io.IOException("Data saver: no mobile data")

    /** Throws [Blocked] while the saver applies: call before opening any connection. */
    fun check() {
        if (active) throw Blocked()
    }

    /** For OkHttp clients (and Ktor's OkHttp engine). */
    val interceptor = okhttp3.Interceptor { chain -> check(); chain.proceed(chain.request()) }

    /** Shuts the hidden Spotify player down when the saver starts applying, rebuilds it when it stops. */
    private fun changed() {
        val now = active
        if (now == wasActive) return
        wasActive = now
        main.post {
            if (now) app.myspoti.host.android.MyspotiRuntime.suspendPlayer()
            else app.myspoti.host.android.MyspotiRuntime.resume()
        }
    }

    fun init(c: Context) {
        if (context != null) return
        val app = c.applicationContext
        context = app
        enabled = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        metered = cm.isActiveNetworkMetered
        online = hasInternet(cm)
        wasActive = active
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val isOnline = hasInternet(cm)
                    main.post { Snapshot.withMutableSnapshot { online = isOnline } }
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val newMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val newOnline = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    main.post {
                        val was = metered
                        Snapshot.withMutableSnapshot {
                            metered = newMetered
                            online = newOnline
                        }
                        if (was && !newMetered) com.music.spotui.data.offline.OfflineCollections.onUnmetered(app)
                        if (was != newMetered) { com.music.spotui.data.preferences.applyStreamingQuality(app); com.music.spotui.extensions.Extensions.networkChanged() }
                        changed()
                    }
                }
                override fun onLost(network: Network) {
                    val newMetered = cm.isActiveNetworkMetered
                    val newOnline = hasInternet(cm, lost = network)
                    main.post {
                        val was = metered
                        Snapshot.withMutableSnapshot {
                            metered = newMetered
                            online = newOnline
                        }
                        if (was != newMetered) { com.music.spotui.data.preferences.applyStreamingQuality(app); com.music.spotui.extensions.Extensions.networkChanged() }
                        changed()
                    }
                }
                override fun onUnavailable() {
                    main.post {
                        Snapshot.withMutableSnapshot { online = false }
                        changed()
                    }
                }
            })
        }
    }

    private fun hasInternet(cm: ConnectivityManager, lost: Network? = null): Boolean {
        val net = cm.activeNetwork ?: return false
        if (net == lost) return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun set(on: Boolean) {
        Snapshot.withMutableSnapshot { enabled = on }
        changed()
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY, on)?.apply()
    }
}
