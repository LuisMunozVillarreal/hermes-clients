package com.lm3labs.hermesbridge.archive

import android.content.Context
import android.net.Network
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.*

/** Caller holds BridgeOperation for the entire lease, including teardown. */
class ArchiveSession(private val context: Context) {
    suspend fun <T> use(config: SyncConfig, stage: suspend (SyncStage) -> Unit = {}, observeService: Boolean = false, diagnostic: (ConnectionDiagnosticEvent, Long?) -> Unit = { _, _ -> }, block: suspend (ArchiveClient) -> T): T {
        return useRoute(config, stage, observeService, diagnostic) { network, tls ->
            block(client(config, network, tls))
        }
    }

    private fun client(config: SyncConfig, network: Network, tls: ReceiverTlsConfig) =
        ArchiveClient(SyncClient(config.baseOrigin, config.token,
            network.socketFactory, dns = NetworkPrivateDns(network), sslSocketFactory = tls.socketFactory,
            trustManager = tls.trustManager), BuildConfig.CLIENT_ENVIRONMENT)

    /** Authenticate the archive/environment, then lend only the network and TLS policy. */
    internal suspend fun <T> useRoute(
        config: SyncConfig,
        stage: suspend (SyncStage) -> Unit = {},
        observeService: Boolean = false,
        diagnostic: (ConnectionDiagnosticEvent, Long?) -> Unit = { _, _ -> },
        block: suspend (Network, ReceiverTlsConfig) -> T,
    ): T {
        BridgeLiveStatus.shared.observeNetwork(context)
        val tls = buildReceiverTlsConfig(context)
        var failure: ArchiveFailure? = null
        val route = WireGuardNetworkResolver(context).resolve(config.tunnelName, { network ->
            val check = if(observeService) BridgeLiveStatus.shared.checking() else -1L
            try { client(config, network, tls).identity(); BridgeLiveStatus.shared.checked(check, null); true }
            catch (e: ArchiveFailure) {
                BridgeLiveStatus.shared.checked(check, e.reason)
                if (!e.retryable) throw e
                failure = e
                false
            }
        }, onStage = stage, onDiagnostic = diagnostic)
        if(route !is WireGuardNetworkResult.Ready) throw when(route) {
            WireGuardNetworkResult.ActiveVpnNotVerified -> ArchiveFailure(ArchiveError.VPN_CONFLICT)
            WireGuardNetworkResult.PermissionMissing -> ArchiveFailure(ArchiveError.VPN_PERMISSION)
            WireGuardNetworkResult.TunnelNameMissing -> ArchiveFailure(ArchiveError.VPN_CONFIG)
            WireGuardNetworkResult.ActivationFailed, WireGuardNetworkResult.PersistenceFailed -> ArchiveFailure(ArchiveError.VPN_START)
            else -> failure ?: ArchiveFailure(ArchiveError.NETWORK, true)
        }
        try { return block(route.network, tls) }
        finally {
            if(route.usedWireGuard) withContext(NonCancellable) {
                BridgeLiveStatus.shared.stage("STOPPING")
                try { EmbeddedTunnelController.get(context).stop() }
                catch (_: Exception) { throw ArchiveFailure(ArchiveError.VPN_STOP) }
            }
        }
    }
}
