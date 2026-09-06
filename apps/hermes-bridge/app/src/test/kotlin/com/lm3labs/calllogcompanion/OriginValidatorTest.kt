package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.normalizeHttpsOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginValidatorTest {
    @Test
    fun `accepts canonical https DNS IPv4 and bracketed IPv6 origins`() {
        val dns = normalizeHttpsOrigin("HTTPS://Gateway:8443")
        val defaultPort = normalizeHttpsOrigin("https://Gateway:443")
        val ipv4 = normalizeHttpsOrigin("https://10.8.0.2:8443")
        val ipv6 = normalizeHttpsOrigin("https://[fd00::1]:8443")

        assertTrue(dns.isValid)
        assertEquals("https://gateway:8443", dns.normalized)
        assertEquals("https://gateway", defaultPort.normalized)
        assertEquals("https://10.8.0.2:8443", ipv4.normalized)
        assertEquals("https://[fd00::1]:8443", ipv6.normalized)
    }

    @Test
    fun `rejects non-origin components and non-https schemes`() {
        listOf(
            "http://example.com",
            "https://example.com/",
            "https://example.com/path",
            "https://example.com?x=1",
            "https://example.com#frag",
            "https://user:pass@example.com",
        ).forEach { assertFalse(it, normalizeHttpsOrigin(it).isValid) }
    }

    @Test
    fun `rejects malformed hosts and ports without throwing`() {
        listOf(
            "https://example.com:",
            "https://example.com:abc",
            "https://example.com:0",
            "https://example.com:65536",
            "https://2001:db8::1",
            "https://[2001:db8::1",
            "https://bad_label",
            "https://-gateway",
            "https://gateway-",
            "https://999.999.999.999",
            "https://010.008.000.002",
            "https://8.8.8.8",
            "https://[2001:4860:4860::8888]",
        ).forEach { assertFalse(it, normalizeHttpsOrigin(it).isValid) }
    }
}
