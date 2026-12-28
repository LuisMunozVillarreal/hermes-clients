package com.lm3labs.hermesbridge.data

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal val bridgeVpnGate = WireGuardResolutionGate()

interface OwnedTunnelControl {
    fun owns(network: Network): Boolean
    fun hasConflictOrUnknown(): Boolean
    suspend fun start(): WireGuardNetworkResult?
    suspend fun stop()
}

/** Single backend and tunnel object for the entire process. No persisted ownership claim. */
class EmbeddedTunnelController private constructor(private val context: Context) : OwnedTunnelControl {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val configStore = EmbeddedConfigStore(context)
    private var backend: GoBackend? = null
    @Volatile private var up = false
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var teardown: Deferred<Unit>? = null
    private val tunnel = object : Tunnel {
        override fun getName() = "bridge-private"
        override fun onStateChange(newState: Tunnel.State) { up = newState == Tunnel.State.UP }
    }

    override fun owns(network: Network): Boolean {
        if (Build.VERSION.SDK_INT < 30 || !up || !EmbeddedVpnLifecycle.isRunning()) return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.ownerUid == Process.myUid()
    }

    @Suppress("DEPRECATION") // Snapshot includes non-default/per-app VPNs before any state change.
    override fun hasConflictOrUnknown(): Boolean = try {
        val networks = cm.allNetworks
        networks.isEmpty() || networks.any {
            val caps = cm.getNetworkCapabilities(it)
            caps == null || (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !owns(it))
        }
    } catch (_: Exception) { true }

    override suspend fun start(): WireGuardNetworkResult? {
        if (synchronized(this) { teardown?.isCompleted == false } || !EmbeddedVpnLifecycle.isStopped() || up)
            return WireGuardNetworkResult.ActivationFailed
        val config = configStore.load() ?: return WireGuardNetworkResult.TunnelNameMissing
        if (Build.VERSION.SDK_INT < 30 || !configStore.isEnabled()) return WireGuardNetworkResult.PermissionMissing
        if (hasConflictOrUnknown() || !EmbeddedVpnLifecycle.noVpnVisible(context)) return WireGuardNetworkResult.ActiveVpnNotVerified
        if (up || EmbeddedVpnLifecycle.isRunning()) return WireGuardNetworkResult.ActivationFailed
        com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("CONNECTING")
        var succeeded = false
        try {
            currentCoroutineContext().ensureActive()
            EmbeddedVpnLifecycle.admit()
            // The local adapter promotes its own VpnService, not a different app's UID.
            runInterruptible(Dispatchers.IO) {
                val ownedBackend = backend ?: GoBackend(context).also { backend = it }
                ownedBackend.setState(tunnel, Tunnel.State.UP, config)
            }
            currentCoroutineContext().ensureActive()
            if (!up || !EmbeddedVpnLifecycle.isRunning()) return WireGuardNetworkResult.ActivationFailed
            com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("CONNECTED")
            succeeded = true
            return null
        } catch (e: CancellationException) { throw e
        } catch (_: Exception) { return WireGuardNetworkResult.ActivationFailed
        } finally {
            EmbeddedVpnLifecycle.cancelAdmission()
            if (!succeeded) withContext(NonCancellable) { stop() }
        }
    }

    override suspend fun stop() {
        com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("DISCONNECTING")
        EmbeddedVpnLifecycle.cancelAdmission()
        // Keep the native task owned after a timeout. No new start may overlap it.
        val pending = synchronized(this) {
            teardown?.takeIf { !it.isCompleted } ?: teardownScope.async {
                try { backend?.setState(tunnel, Tunnel.State.DOWN, null) }
                finally { context.stopService(Intent(context, GoBackend.VpnService::class.java)) }
                Unit
            }.also { teardown = it }
        }
        try {
            withTimeout(5_000) {
                pending.await()
                while (up || !EmbeddedVpnLifecycle.isStopped()) delay(50)
            }
            com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("DISCONNECTED")
        } catch (e: Exception) {
            com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.vpn("STOP_FAILED")
            throw e
        }
    }

    companion object {
        @Volatile private var instance: EmbeddedTunnelController? = null
        fun get(context: Context): EmbeddedTunnelController = instance ?: synchronized(this) {
            instance ?: EmbeddedTunnelController(context.applicationContext).also { instance = it }
        }
    }
}
