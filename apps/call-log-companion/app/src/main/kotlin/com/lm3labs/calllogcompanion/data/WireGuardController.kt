package com.lm3labs.calllogcompanion.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

const val WG_PACKAGE = "com.wireguard.android"
const val WG_ACTION_SET_TUNNEL_UP = "com.wireguard.android.action.SET_TUNNEL_UP"
const val WG_PERMISSION_CONTROL_TUNNELS = "com.wireguard.android.permission.CONTROL_TUNNELS"
const val WG_TUNNEL_EXTRA_KEY = "tunnel"

data class WireGuardIntentSpec(
    val action: String,
    val packageName: String,
    val tunnelExtraKey: String,
    val tunnelName: String,
)

fun buildSetTunnelUpSpec(tunnelName: String): WireGuardIntentSpec = WireGuardIntentSpec(
    action = WG_ACTION_SET_TUNNEL_UP,
    packageName = WG_PACKAGE,
    tunnelExtraKey = WG_TUNNEL_EXTRA_KEY,
    tunnelName = tunnelName,
)

private fun WireGuardIntentSpec.toIntent(): Intent = Intent(action).apply {
    setPackage(packageName)
    putExtra(tunnelExtraKey, tunnelName)
}

fun buildSetTunnelUpIntent(tunnelName: String): Intent =
    buildSetTunnelUpSpec(tunnelName).toIntent()

sealed class WireGuardResult {
    data object Success : WireGuardResult()
    data object MissingPackage : WireGuardResult()
    data object PermissionMissing : WireGuardResult()
    data object Unknown : WireGuardResult()
}

class WireGuardController(private val context: Context) {
    private val packageManager = context.packageManager

    fun isWireGuardInstalled(): Boolean = try {
        packageManager.getPackageInfo(WG_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun controlPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(context, WG_PERMISSION_CONTROL_TUNNELS) == PackageManager.PERMISSION_GRANTED

    fun setTunnelUp(tunnelName: String): WireGuardResult {
        if (!isWireGuardInstalled()) return WireGuardResult.MissingPackage
        if (!controlPermissionGranted()) return WireGuardResult.PermissionMissing
        if (tunnelName.isBlank()) return WireGuardResult.Unknown

        return try {
            context.sendBroadcast(buildSetTunnelUpIntent(tunnelName.trim()))
            WireGuardResult.Success
        } catch (_: SecurityException) {
            WireGuardResult.PermissionMissing
        } catch (_: Exception) {
            WireGuardResult.Unknown
        }
    }
}
