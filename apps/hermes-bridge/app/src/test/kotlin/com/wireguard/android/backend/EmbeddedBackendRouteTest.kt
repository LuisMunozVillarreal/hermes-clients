package com.wireguard.android.backend

import android.net.RouteInfo
import com.lm3labs.hermesbridge.NumericAddressShadow
import com.wireguard.config.InetNetwork
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NumericAddressShadow::class])
class EmbeddedBackendRouteTest {
    @Test fun `startup installs the exact allowed prefix even when the peer specifies host bits`() {
        val builder = GoBackend.VpnService().builder
        GoBackend.addAllowedIp(builder, InetNetwork.parse("192.0.2.157/25"))
        GoBackend.addAllowedIp(builder, InetNetwork.parse("2001:db8::17/64"))
        GoBackend.addAllowedIp(builder, InetNetwork.parse("192.0.2.7/32"))

        val routes = ReflectionHelpers.getField<List<RouteInfo>>(builder, "mRoutes")
        assertEquals(
            listOf("192.0.2.128" to 25, "2001:db8::" to 64, "192.0.2.7" to 32)
                .map { (address, mask) -> InetAddress.getByName(address) to mask },
            routes.map { it.destination.address to it.destination.prefixLength },
        )
    }
}
