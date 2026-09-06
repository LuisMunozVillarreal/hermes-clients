package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.PrivateOnlyDns
import com.lm3labs.calllogcompanion.data.isPrivateTunnelAddress
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class PrivateNetworkPolicyTest {
    private fun dns(answers: List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = answers
    }

    @Test
    fun `accepts RFC1918 and unique-local addresses only`() {
        listOf("10.0.0.2", "172.16.0.1", "172.31.255.254", "192.168.1.2", "fd00::2")
            .forEach { assertTrue(it, isPrivateTunnelAddress(InetAddress.getByName(it))) }
        listOf("8.8.8.8", "1.1.1.1", "127.0.0.1", "169.254.1.1", "2001:4860:4860::8888")
            .forEach { assertFalse(it, isPrivateTunnelAddress(InetAddress.getByName(it))) }
    }

    @Test
    fun `DNS pins only private answers and rejects mixed or public answers`() {
        val privateAddress = InetAddress.getByName("10.0.0.2")
        val publicAddress = InetAddress.getByName("8.8.8.8")
        assertEquals(
            listOf(privateAddress),
            PrivateOnlyDns(dns(listOf(privateAddress))).lookup("gateway"),
        )
        for (answers in listOf(listOf(publicAddress), listOf(privateAddress, publicAddress), emptyList())) {
            try {
                PrivateOnlyDns(dns(answers)).lookup("gateway")
                throw AssertionError("expected public DNS answer rejection")
            } catch (_: UnknownHostException) {
                // Expected.
            }
        }
    }
}
