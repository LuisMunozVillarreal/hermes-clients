package com.lm3labs.hermesbridge.data

import android.content.Context
import android.net.Network
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_DIRECT_NETWORK_HANDOFFS = 3

sealed class WireGuardNetworkResult {
    data class Ready(val network: Network, val usedWireGuard: Boolean) : WireGuardNetworkResult()
    data object ActiveVpnNotVerified : WireGuardNetworkResult()
    data object MissingPackage : WireGuardNetworkResult()
    data object PermissionMissing : WireGuardNetworkResult()
    data object TunnelNameMissing : WireGuardNetworkResult()
    data object ActivationFailed : WireGuardNetworkResult()
    data object TimedOut : WireGuardNetworkResult()
    data object PersistenceFailed : WireGuardNetworkResult()
}

enum class ProbeDecision { USE_DIRECT, VERIFY_VPN, REPROBE, FALLBACK_TO_WIREGUARD, RETRY, REJECT }

fun missingWireGuardTunnelForFallback(tunnelName: String): Boolean = tunnelName.isBlank()

fun decideAfterDirectProbe(
    probedNetwork: Network,
    activeNetwork: Network?,
    activeTransportKind: NetworkTransportKind,
    directReceiverReachable: Boolean,
): ProbeDecision {
    if (activeNetwork == null) return ProbeDecision.RETRY
    if (activeNetwork != probedNetwork) {
        return when (activeTransportKind) {
            NetworkTransportKind.VPN -> ProbeDecision.VERIFY_VPN
            NetworkTransportKind.NON_VPN -> ProbeDecision.REPROBE
            NetworkTransportKind.UNKNOWN -> ProbeDecision.REJECT
        }
    }
    return when (activeTransportKind) {
        NetworkTransportKind.VPN -> if (directReceiverReachable) ProbeDecision.USE_DIRECT else ProbeDecision.VERIFY_VPN
        NetworkTransportKind.NON_VPN -> if (directReceiverReachable) {
            ProbeDecision.USE_DIRECT
        } else {
            ProbeDecision.FALLBACK_TO_WIREGUARD
        }
        NetworkTransportKind.UNKNOWN -> ProbeDecision.REJECT
    }
}

suspend fun confirmNetworkAfterActivationStage(
    probedNetwork: Network,
    publishStage: suspend () -> Unit,
    activeNetwork: () -> Network?,
    transportKind: (Network) -> NetworkTransportKind,
): ProbeDecision {
    publishStage()
    val current = activeNetwork()
    return decideAfterDirectProbe(
        probedNetwork = probedNetwork,
        activeNetwork = current,
        activeTransportKind = current?.let(transportKind) ?: NetworkTransportKind.UNKNOWN,
        directReceiverReachable = false,
    )
}

class WireGuardResolutionGate {
    private val mutex = Mutex()

    suspend fun <T> runExclusive(block: suspend () -> T): T = mutex.withLock { block() }
}

class WireGuardNetworkResolver(
    private val context: Context,
    private val owned: OwnedTunnelControl = EmbeddedTunnelController.get(context),
) {
    private val verifier = VpnNetworkVerifier(context)

    @Suppress("UNUSED_PARAMETER") // Retained metadata for existing encrypted receiver settings.
    suspend fun resolve(
        tunnelName: String,
        directNetworkAccepted: suspend (Network) -> Boolean,
        stillCurrent: () -> Boolean = { true },
        onStage: suspend (SyncStage) -> Unit = {},
        onDiagnostic: ((ConnectionDiagnosticEvent, Long?) -> Unit)? = null,
    ): WireGuardNetworkResult = bridgeVpnGate.runExclusive {
        fun event(value: ConnectionDiagnosticEvent) { onDiagnostic?.invoke(value, null) }
        fun conflict(): WireGuardNetworkResult {
            event(ConnectionDiagnosticEvent.VPN_UNVERIFIED)
            return WireGuardNetworkResult.ActiveVpnNotVerified
        }
        // Always authenticate the currently usable route, including another app's VPN.
        repeat(MAX_DIRECT_NETWORK_HANDOFFS + 1) {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return@runExclusive WireGuardNetworkResult.ActivationFailed
            val network = verifier.activeNetwork() ?: return@runExclusive WireGuardNetworkResult.TimedOut.also {
                event(ConnectionDiagnosticEvent.NETWORK_NONE)
            }
            when (verifier.transportKind(network)) {
                NetworkTransportKind.UNKNOWN -> return@runExclusive WireGuardNetworkResult.ActivationFailed.also {
                    event(ConnectionDiagnosticEvent.NETWORK_UNKNOWN)
                }
                NetworkTransportKind.VPN -> event(ConnectionDiagnosticEvent.VPN_OBSERVED)
                NetworkTransportKind.NON_VPN -> event(ConnectionDiagnosticEvent.NETWORK_DIRECT)
            }
            onStage(SyncStage.CHECKING_DIRECT)
            event(ConnectionDiagnosticEvent.DIRECT_CHECK)
            val reachable = directNetworkAccepted(network)
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return@runExclusive WireGuardNetworkResult.ActivationFailed
            if (verifier.activeNetwork() != network) return@repeat
            if (verifier.transportKind(network) == NetworkTransportKind.UNKNOWN) {
                return@runExclusive WireGuardNetworkResult.ActivationFailed
            }
            if (reachable) {
                event(ConnectionDiagnosticEvent.DIRECT_SELECTED)
                return@runExclusive WireGuardNetworkResult.Ready(network, usedWireGuard = owned.owns(network))
            }
            event(ConnectionDiagnosticEvent.DIRECT_UNREACHABLE)
            if (owned.hasConflictOrUnknown()) return@runExclusive conflict()
            if (owned.owns(network)) return@runExclusive WireGuardNetworkResult.TimedOut
            onStage(SyncStage.REQUESTING_WIREGUARD)
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return@runExclusive WireGuardNetworkResult.ActivationFailed
            // Stage publication can suspend. Recheck both route and all visible VPNs afterward.
            if (verifier.activeNetwork() != network) return@repeat
            if (owned.hasConflictOrUnknown()) return@runExclusive conflict()
            val failure = owned.start()
            if (failure != null) return@runExclusive if (failure == WireGuardNetworkResult.ActiveVpnNotVerified) conflict() else failure
            val waitStarted = System.nanoTime()
            var accepted = false
            try {
                event(ConnectionDiagnosticEvent.REQUEST_SENT)
                onStage(SyncStage.WAITING_WIREGUARD)
                repeat(20) {
                    currentCoroutineContext().ensureActive()
                    if (!stillCurrent()) return@runExclusive WireGuardNetworkResult.ActivationFailed
                    if (owned.hasConflictOrUnknown()) return@runExclusive conflict()
                    val vpn = verifier.activeNetwork()
                    if (vpn != null && owned.owns(vpn)) {
                        onStage(SyncStage.CHECKING_RECEIVER)
                        event(ConnectionDiagnosticEvent.RECEIVER_CHECK)
                        val healthy = directNetworkAccepted(vpn)
                        currentCoroutineContext().ensureActive()
                        if (!stillCurrent()) return@runExclusive WireGuardNetworkResult.ActivationFailed
                        if (healthy && verifier.activeNetwork() == vpn && owned.owns(vpn)) {
                            accepted = true
                            event(ConnectionDiagnosticEvent.VPN_SELECTED)
                            return@runExclusive WireGuardNetworkResult.Ready(vpn, true)
                        }
                    }
                    onDiagnostic?.invoke(ConnectionDiagnosticEvent.VPN_WAIT, (System.nanoTime() - waitStarted) / 1_000_000)
                    delay(250)
                }
                onDiagnostic?.invoke(ConnectionDiagnosticEvent.VPN_TIMEOUT, (System.nanoTime() - waitStarted) / 1_000_000)
                WireGuardNetworkResult.TimedOut
            } finally {
                // Only this attempt's newly started owned service is cleaned up.
                if (!accepted) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    try { owned.stop() }
                    catch (_: Exception) { throw com.lm3labs.hermesbridge.archive.ArchiveFailure(com.lm3labs.hermesbridge.archive.ArchiveError.VPN_STOP) }
                }
            }.let { return@runExclusive it }
        }
        WireGuardNetworkResult.TimedOut
    }.also { result ->
        if (stillCurrent()) com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.route(result.failureReason())
    }
}

fun WireGuardNetworkResult.failureReason(): com.lm3labs.hermesbridge.archive.ArchiveError? = when (this) {
    is WireGuardNetworkResult.Ready -> null
    WireGuardNetworkResult.ActiveVpnNotVerified -> com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFLICT
    WireGuardNetworkResult.PermissionMissing -> com.lm3labs.hermesbridge.archive.ArchiveError.VPN_PERMISSION
    WireGuardNetworkResult.TunnelNameMissing, WireGuardNetworkResult.MissingPackage -> com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFIG
    WireGuardNetworkResult.ActivationFailed, WireGuardNetworkResult.PersistenceFailed -> com.lm3labs.hermesbridge.archive.ArchiveError.VPN_START
    WireGuardNetworkResult.TimedOut -> com.lm3labs.hermesbridge.archive.ArchiveError.NETWORK
}
