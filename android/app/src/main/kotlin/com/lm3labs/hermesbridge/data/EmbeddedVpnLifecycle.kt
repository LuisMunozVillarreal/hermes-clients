package com.lm3labs.hermesbridge.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R

/** Process-local admission. Never infer ownership from a saved name or a VPN icon. */
object EmbeddedVpnLifecycle {
    private const val CHANNEL = "bridge_vpn"
    private const val FOREGROUND_ID = 4301
    private const val CONFLICT_ID = 4302
    @Volatile private var admittedUntil = 0L
    @Volatile private var service: Service? = null
    @Volatile private var revoked = false

    @Synchronized fun admit() {
        check(service == null)
        revoked = false
        admittedUntil = SystemClock.elapsedRealtime() + 15_000
    }

    @Synchronized fun cancelAdmission() { admittedUntil = 0 }

    @JvmStatic @Synchronized fun created(candidate: Service): Boolean {
        if (service != null || admittedUntil == 0L || SystemClock.elapsedRealtime() >= admittedUntil || revoked) return false
        return try {
            val manager = candidate.getSystemService(NotificationManager::class.java)
            channel(manager)
            val notification = notification(candidate, "Private connection active", "Hermes Clients owns this temporary VPN. Open Home to cancel active work.")
            if (Build.VERSION.SDK_INT >= 34) {
                candidate.startForeground(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            } else candidate.startForeground(FOREGROUND_ID, notification)
            service = candidate
            true
        } catch (_: Exception) { false }
    }

    @JvmStatic fun beforeEstablish(candidate: Service) {
        check(service === candidate && !revoked && admittedUntil != 0L &&
            SystemClock.elapsedRealtime() < admittedUntil) { "VPN startup cancelled" }
        // No prepare() here. establish() performs the final atomic prepared-owner check.
        check(noVpnVisible(candidate)) { "VPN conflict or network state unavailable" }
    }

    @JvmStatic @Synchronized fun revoked(candidate: Service) {
        if (service === candidate) {
            revoked = true; admittedUntil = 0
            com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("DISCONNECTING")
        }
    }

    @JvmStatic @Synchronized fun destroyed(candidate: Service) {
        if (service === candidate) {
            revoked = true
            admittedUntil = 0
            service = null
            if(com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.value.vpn != "STOP_FAILED")
                com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("DISCONNECTING")
        }
    }

    fun isRunning(): Boolean = service != null && !revoked
    fun isStopped(): Boolean = service == null

    @Suppress("DEPRECATION") // Includes non-default networks in the safety snapshot.
    fun noVpnVisible(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val networks = cm.allNetworks
        networks.isNotEmpty() && networks.all { network ->
            val caps = cm.getNetworkCapabilities(network)
            caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    } catch (_: Exception) { false }

    fun notificationsEnabled(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        channel(manager)
        notificationsAllowed(manager)
    } catch (_: Exception) { false }

    fun notifyConflict(context: Context) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            channel(manager)
            if (notificationsAllowed(manager)) manager.notify(CONFLICT_ID,
                notification(context, "Sync skipped: VPN conflict", "The receiver did not respond. Your other VPN was left unchanged. Open Hermes Clients Settings to retry."))
        } catch (_: Exception) { /* Inline result remains available when Android blocks notifications. */ }
    }

    private fun notificationsAllowed(manager: NotificationManager): Boolean =
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun channel(manager: NotificationManager) {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Private connection", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(context: Context, title: String, text: String): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title).setContentText(text)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(PendingIntent.getActivity(context, 4300,
                Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setOngoing(title == "Private connection active")
            .build()
}
