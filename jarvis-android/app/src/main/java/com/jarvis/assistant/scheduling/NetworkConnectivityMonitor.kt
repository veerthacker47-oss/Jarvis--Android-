package com.jarvis.assistant.scheduling

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

interface NetworkConnectivityChecker {
    fun isOnline(): Boolean
}

/**
 * Monitors Android network connectivity honestly using ConnectivityManager so
 * online scheduled tasks can pause into WAITING_NETWORK when offline and
 * resume automatically once validated connectivity returns.
 */
class NetworkConnectivityMonitor(
    context: Context
) : NetworkConnectivityChecker {

    private val appContext = context.applicationContext
    private val connectivityManager: ConnectivityManager? =
        appContext.getSystemService(ConnectivityManager::class.java)

    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun isOnline(): Boolean {
        val cm = connectivityManager ?: return true
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun registerReconnectionListener(onOnlineChanged: (Boolean) -> Unit) {
        val cm = connectivityManager ?: return
        unregister()
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onOnlineChanged(isOnline())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                onOnlineChanged(validated)
            }

            override fun onLost(network: Network) {
                onOnlineChanged(isOnline())
            }
        }
        callback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    fun unregister() {
        val cm = connectivityManager ?: return
        val cb = callback ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
        callback = null
    }
}
