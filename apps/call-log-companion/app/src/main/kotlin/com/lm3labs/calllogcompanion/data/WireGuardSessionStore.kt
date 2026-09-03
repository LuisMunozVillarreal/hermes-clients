package com.lm3labs.calllogcompanion.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.Network

private const val VPN_SESSION_PREFS = "wireguard_session"
private const val PREF_TUNNEL_NAME = "tunnel_name"
private const val PREF_NETWORK_HANDLE = "network_handle"
private const val PREF_PENDING_TUNNEL_NAME = "pending_tunnel_name"
private const val PREF_PENDING_STARTED_AT = "pending_started_at"
private const val PENDING_ACTIVATION_TTL_MILLIS = 120_000L

@SuppressLint("UseKtx")
class WireGuardSessionStore(context: Context) {
    private val preferences = context.getSharedPreferences(VPN_SESSION_PREFS, Context.MODE_PRIVATE)

    fun matches(tunnelName: String, network: Network): Boolean =
        preferences.getString(PREF_TUNNEL_NAME, null) == tunnelName &&
            preferences.getLong(PREF_NETWORK_HANDLE, Long.MIN_VALUE) == network.networkHandle

    fun markActivationPending(
        tunnelName: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = preferences.edit()
        .putString(PREF_PENDING_TUNNEL_NAME, tunnelName)
        .putLong(PREF_PENDING_STARTED_AT, nowMillis)
        .commit()

    fun adoptPendingActivation(
        tunnelName: String,
        network: Network,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val pendingName = preferences.getString(PREF_PENDING_TUNNEL_NAME, null)
        val pendingAt = preferences.getLong(PREF_PENDING_STARTED_AT, Long.MIN_VALUE)
        val age = nowMillis - pendingAt
        if (pendingName != tunnelName || age !in 0..PENDING_ACTIVATION_TTL_MILLIS) return false
        return record(tunnelName, network)
    }

    fun record(tunnelName: String, network: Network): Boolean = preferences.edit()
        .putString(PREF_TUNNEL_NAME, tunnelName)
        .putLong(PREF_NETWORK_HANDLE, network.networkHandle)
        .remove(PREF_PENDING_TUNNEL_NAME)
        .remove(PREF_PENDING_STARTED_AT)
        .commit()

    fun clear(): Boolean = preferences.edit().clear().commit()
}
