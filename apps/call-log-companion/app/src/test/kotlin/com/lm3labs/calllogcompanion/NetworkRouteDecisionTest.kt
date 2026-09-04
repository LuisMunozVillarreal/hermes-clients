package com.lm3labs.calllogcompanion

import android.net.Network
import com.lm3labs.calllogcompanion.data.NetworkTransportKind
import com.lm3labs.calllogcompanion.data.ProbeDecision
import com.lm3labs.calllogcompanion.data.confirmNetworkAfterActivationStage
import com.lm3labs.calllogcompanion.data.decideAfterDirectProbe
import com.lm3labs.calllogcompanion.data.missingWireGuardTunnelForFallback
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkRouteDecisionTest {
    @Test
    fun `stable unreachable non-VPN route falls back to WireGuard`() {
        val network = network(200)
        assertEquals(
            ProbeDecision.FALLBACK_TO_WIREGUARD,
            decideAfterDirectProbe(network, network, NetworkTransportKind.NON_VPN, false),
        )
    }

    @Test
    fun `stable reachable non-VPN route stays direct`() {
        val network = network(201)
        assertEquals(
            ProbeDecision.USE_DIRECT,
            decideAfterDirectProbe(network, network, NetworkTransportKind.NON_VPN, true),
        )
    }

    @Test
    fun `changed non-VPN route is probed again instead of using stale result`() {
        assertEquals(
            ProbeDecision.REPROBE,
            decideAfterDirectProbe(
                network(202),
                network(203),
                NetworkTransportKind.NON_VPN,
                true,
            ),
        )
    }

    @Test
    fun `changed VPN is verified and a lost network is retried`() {
        assertEquals(
            ProbeDecision.VERIFY_VPN,
            decideAfterDirectProbe(
                network(204),
                network(205),
                NetworkTransportKind.VPN,
                false,
            ),
        )
        assertEquals(
            ProbeDecision.RETRY,
            decideAfterDirectProbe(
                network(206),
                null,
                NetworkTransportKind.UNKNOWN,
                false,
            ),
        )
    }

    @Test
    fun `active network is rechecked after publishing the activation stage`() = runBlocking {
        val probed = network(207)
        val replacement = network(208)
        var active = probed

        val decision = confirmNetworkAfterActivationStage(
            probedNetwork = probed,
            publishStage = { active = replacement },
            activeNetwork = { active },
            transportKind = { NetworkTransportKind.NON_VPN },
        )

        assertEquals(ProbeDecision.REPROBE, decision)
    }

    @Test
    fun `WireGuard fallback requires a tunnel name only after direct access fails`() {
        assertFalse(missingWireGuardTunnelForFallback("Home tunnel"))
        assertTrue(missingWireGuardTunnelForFallback("  "))
    }

    private fun network(netId: Int): Network = ShadowNetwork.newInstance(netId)
}
