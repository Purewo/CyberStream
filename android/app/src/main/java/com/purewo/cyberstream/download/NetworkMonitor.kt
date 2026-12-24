package com.purewo.cyberstream.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 默认网络的类型，决定下载能否继续。 */
class NetworkMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mutableKind = MutableStateFlow(kindOf(connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)))
    val kind = mutableKind.asStateFlow()

    init {
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                mutableKind.value = kindOf(networkCapabilities)
            }

            override fun onLost(network: Network) {
                mutableKind.value = NetworkKind.None
            }
        })
    }

    private fun kindOf(capabilities: NetworkCapabilities?) = when {
        capabilities == null -> NetworkKind.None
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
        else -> NetworkKind.Other
    }
}
