package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.vpn.ManualVpnConfig
import com.lm3labs.hermesbridge.vpn.VpnField
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NumericAddressShadow::class])
class ManualVpnConfigTest {
    private val valid = mapOf(
        VpnField.PRIVATE_KEY to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        VpnField.ADDRESSES to "10.0.0.2/32",
        VpnField.PEER_PUBLIC_KEY to "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        VpnField.ENDPOINT to "[2001:db8::1]:51820",
        VpnField.ALLOWED_IPS to "10.0.0.0/24"
    )

    @Test fun `blank optional values remain absent and IPv6 endpoint is accepted`() {
        val result = ManualVpnConfig(valid).validate()
        assertTrue(result.errors.isEmpty())
        val config = result.config!!
        assertTrue(config.`interface`.dnsServers.isEmpty())
        assertFalse(config.`interface`.listenPort.isPresent)
        assertFalse(config.`interface`.mtu.isPresent)
        assertFalse(config.peers.single().preSharedKey.isPresent)
        assertFalse(config.peers.single().persistentKeepalive.isPresent)
        assertEquals("[2001:db8::1]:51820", config.peers.single().endpoint.get().toString())
    }

    @Test fun `all fields reject controls before trimming including optional blanks`() {
        for (field in VpnField.entries) {
            for (control in listOf("\n", "\r", "\t", "\u0000", "\u0085", "\u2028", "\u202e")) {
                val result = ManualVpnConfig(valid + (field to ((valid[field] ?: "") + control))).validate()
                assertNull("Control accepted in $field", result.config)
                assertEquals(setOf(field), result.errors)
            }
        }
    }

    @Test fun `invalid fields return only field identifiers without draft or exception text`() {
        val bad = mapOf(
            VpnField.PRIVATE_KEY to listOf("secret", "A".repeat(4097)),
            VpnField.ADDRESSES to listOf("10.0.0.2/99", "10.0.0.2/32,", ","),
            VpnField.DNS to listOf("bad domain", "10.0.0.1,"),
            VpnField.LISTEN_PORT to listOf("-1", "65536"),
            VpnField.MTU to listOf("-1", "bad"),
            VpnField.PEER_PUBLIC_KEY to listOf("secret"),
            VpnField.PRESHARED_KEY to listOf("secret"),
            VpnField.ENDPOINT to listOf("vpn.example.com", "vpn.example.com:65536", "https://vpn.example.com:443"),
            VpnField.ALLOWED_IPS to listOf("0.0.0.0/99", "10.0.0.0/24,", ","),
            VpnField.KEEPALIVE to listOf("-1", "65536")
        )
        for ((field, values) in bad) for (value in values) {
            val result = ManualVpnConfig(valid + (field to value)).validate()
            assertNull("Invalid value accepted in $field", result.config)
            assertEquals(setOf(field), result.errors)
        }
    }
}
