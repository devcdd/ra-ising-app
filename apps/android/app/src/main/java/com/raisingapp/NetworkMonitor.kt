package com.raisingapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import org.json.JSONObject

class NetworkMonitor(context: Context, private val onChange: (status: JSONObject) -> Unit) {
    private val manager = context.getSystemService<ConnectivityManager>()
    private var last: String? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
    }

    val isConnected: Boolean get() = status().optBoolean("isConnected")

    fun status(): JSONObject {
        val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
        val connected = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val type = when {
            capabilities == null || !connected -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        return JSONObject().put("isConnected", connected).put("type", type)
    }

    fun start() {
        last = status().toString()
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
    }

    fun stop() {
        runCatching { manager?.unregisterNetworkCallback(callback) }
    }

    private fun changed() {
        Bridge.onMain(::publish)
        // onLost가 온 순간에는 activeNetwork가 아직 끊긴 망을 가리킬 때가 있어 조금 뒤에 다시 읽는다.
        Bridge.postDelayed(SETTLE_MS, ::publish)
    }

    private fun publish() {
        val status = status()
        val text = status.toString()
        if (text == last) return
        last = text
        onChange(status)
    }

    private companion object {
        const val SETTLE_MS = 500L
    }
}
