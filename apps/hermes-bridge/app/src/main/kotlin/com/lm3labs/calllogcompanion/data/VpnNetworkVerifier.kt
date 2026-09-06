package com.lm3labs.calllogcompanion.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

enum class NetworkTransportKind { VPN, NON_VPN, UNKNOWN }

class VpnNetworkVerifier(context: Context) {
    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)

    fun activeNetwork(): Network? = connectivityManager.activeNetwork

    fun transportKind(network: Network): NetworkTransportKind {
        val capabilities = connectivityManager.getNetworkCapabilities(network)
            ?: return NetworkTransportKind.UNKNOWN
        return if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            NetworkTransportKind.VPN
        } else {
            NetworkTransportKind.NON_VPN
        }
    }

    fun activeVpnNetwork(): Network? {
        val activeNetwork = activeNetwork() ?: return null
        return activeNetwork.takeIf { transportKind(it) == NetworkTransportKind.VPN }
    }

    fun isVpnActive(): Boolean = activeVpnNetwork() != null
}
