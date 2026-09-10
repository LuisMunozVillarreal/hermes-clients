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
        NetworkTransportKind.VPN -> ProbeDecision.VERIFY_VPN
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

class WireGuardNetworkResolver(context: Context) {
    private val controller = WireGuardController(context)
    private val verifier = VpnNetworkVerifier(context)
    private val sessionStore = WireGuardSessionStore(context)

    suspend fun resolve(
        tunnelName: String,
        directNetworkAccepted: suspend (Network) -> Boolean,
        stillCurrent: () -> Boolean = { true },
        onStage: suspend (SyncStage) -> Unit = {},
    ): WireGuardNetworkResult = resolutionGate.runExclusive {
        resolveExclusive(tunnelName, directNetworkAccepted, stillCurrent, onStage)
    }

    private suspend fun resolveExclusive(
        tunnelName: String,
        directNetworkAccepted: suspend (Network) -> Boolean,
        stillCurrent: () -> Boolean,
        onStage: suspend (SyncStage) -> Unit,
    ): WireGuardNetworkResult {
        var current = verifier.activeNetwork() ?: return WireGuardNetworkResult.TimedOut
        var handoffs = 0
        while (true) {
            when (verifier.transportKind(current)) {
                NetworkTransportKind.VPN -> return if (missingWireGuardTunnelForFallback(tunnelName)) {
                    WireGuardNetworkResult.TunnelNameMissing
                } else {
                    verifiedVpn(tunnelName, current)
                }
                NetworkTransportKind.UNKNOWN -> return WireGuardNetworkResult.ActivationFailed
                NetworkTransportKind.NON_VPN -> Unit
            }

            onStage(SyncStage.CHECKING_DIRECT)
            val directReachable = directNetworkAccepted(current)
            if (!stillCurrent()) return WireGuardNetworkResult.ActivationFailed
            val activeAfterProbe = verifier.activeNetwork()
            val activeKind = activeAfterProbe?.let(verifier::transportKind)
                ?: NetworkTransportKind.UNKNOWN
            when (
                decideAfterDirectProbe(
                    probedNetwork = current,
                    activeNetwork = activeAfterProbe,
                    activeTransportKind = activeKind,
                    directReceiverReachable = directReachable,
                )
            ) {
                ProbeDecision.USE_DIRECT -> return WireGuardNetworkResult.Ready(
                    current,
                    usedWireGuard = false,
                )
                ProbeDecision.VERIFY_VPN -> return verifiedVpn(tunnelName, activeAfterProbe!!)
                ProbeDecision.REPROBE -> {
                    handoffs += 1
                    if (handoffs > MAX_DIRECT_NETWORK_HANDOFFS) {
                        return WireGuardNetworkResult.TimedOut
                    }
                    current = activeAfterProbe!!
                }
                ProbeDecision.FALLBACK_TO_WIREGUARD -> {
                    var activeBeforeActivation: Network? = null
                    val activationDecision = confirmNetworkAfterActivationStage(
                        probedNetwork = current,
                        publishStage = { onStage(SyncStage.REQUESTING_WIREGUARD) },
                        activeNetwork = {
                            verifier.activeNetwork().also { activeBeforeActivation = it }
                        },
                        transportKind = verifier::transportKind,
                    )
                    when (activationDecision) {
                        ProbeDecision.FALLBACK_TO_WIREGUARD -> break
                        ProbeDecision.VERIFY_VPN -> return verifiedVpn(
                            tunnelName,
                            activeBeforeActivation!!,
                        )
                        ProbeDecision.REPROBE -> {
                            handoffs += 1
                            if (handoffs > MAX_DIRECT_NETWORK_HANDOFFS) {
                                return WireGuardNetworkResult.TimedOut
                            }
                            current = activeBeforeActivation!!
                        }
                        ProbeDecision.RETRY -> return WireGuardNetworkResult.TimedOut
                        ProbeDecision.REJECT -> return WireGuardNetworkResult.ActivationFailed
                        ProbeDecision.USE_DIRECT -> error("Unreachable without a successful probe")
                    }
                }
                ProbeDecision.RETRY -> return WireGuardNetworkResult.TimedOut
                ProbeDecision.REJECT -> return WireGuardNetworkResult.ActivationFailed
            }
        }

        currentCoroutineContext().ensureActive()
        if (!stillCurrent()) return WireGuardNetworkResult.ActivationFailed
        if (missingWireGuardTunnelForFallback(tunnelName)) {
            return WireGuardNetworkResult.TunnelNameMissing
        }
        verifier.activeVpnNetwork()?.let { return verifiedVpn(tunnelName, it) }
        when (controller.setTunnelUp(tunnelName)) {
            WireGuardResult.Success -> Unit
            WireGuardResult.MissingPackage -> return WireGuardNetworkResult.MissingPackage
            WireGuardResult.PermissionMissing -> return WireGuardNetworkResult.PermissionMissing
            WireGuardResult.Unknown -> return WireGuardNetworkResult.ActivationFailed
        }
        if (!sessionStore.markActivationPending(tunnelName)) {
            return WireGuardNetworkResult.PersistenceFailed
        }

        onStage(SyncStage.WAITING_WIREGUARD)
        repeat(10) { index ->
            verifier.activeVpnNetwork()?.let { network ->
                return if (sessionStore.record(tunnelName, network)) {
                    WireGuardNetworkResult.Ready(network, usedWireGuard = true)
                } else {
                    WireGuardNetworkResult.PersistenceFailed
                }
            }
            if (index < 9) delay(500L)
        }
        return WireGuardNetworkResult.TimedOut
    }

    private fun verifiedVpn(tunnelName: String, network: Network): WireGuardNetworkResult =
        if (
            sessionStore.matches(tunnelName, network) ||
            sessionStore.adoptPendingActivation(tunnelName, network)
        ) {
            WireGuardNetworkResult.Ready(network, usedWireGuard = true)
        } else {
            WireGuardNetworkResult.ActiveVpnNotVerified
        }

    private companion object {
        val resolutionGate = WireGuardResolutionGate()
    }
}
