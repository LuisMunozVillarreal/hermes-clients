package com.lm3labs.hermesbridge

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Guard the platform-sensitive deviations from the pinned official adapter. */
class EmbeddedBackendContractTest {
    private val source = File("src/main/java/com/wireguard/android/backend/GoBackend.java")

    @Test fun `unattended startup never prepares or takes VPN ownership`() {
        assertTrue("Embedded backend adapter is missing", source.isFile)
        val text = source.readText()
        assertFalse("prepare can revoke an external VPN even when it returns null", text.contains("VpnService.prepare("))
        assertTrue(text.contains("builder.establish()"))
        assertTrue(text.contains("EmbeddedVpnLifecycle.beforeEstablish(service)"))
    }

    @Test fun `teardown is complete before a new service can be admitted`() {
        val text = source.readText().substringAfter("public void onDestroy()")
        assertTrue(text.indexOf("previousOwner.currentConfig = null") < text.indexOf("EmbeddedVpnLifecycle.destroyed(this)"))
    }

    @Test fun `cold service starts foreground and promotes before backend is released`() {
        assertTrue("Embedded backend adapter is missing", source.isFile)
        val text = source.readText()
        assertFalse(text.contains("context.startService("))
        assertTrue(text.contains("context.startForegroundService("))
        assertTrue(text.indexOf("EmbeddedVpnLifecycle.created(this)") < text.indexOf("vpnService.complete(this)"))
        assertTrue(text.contains("EmbeddedVpnLifecycle.destroyed(this)"))
        assertFalse("No tunnel or endpoint logs", text.contains("Log."))
        assertFalse("The upstream extraction fallback logs raw loading exceptions", text.contains("SharedLibraryLoader"))
    }
}
