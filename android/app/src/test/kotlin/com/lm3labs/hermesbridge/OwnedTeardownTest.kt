package com.lm3labs.hermesbridge

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class OwnedTeardownTest {
    class HeldService : Service() { override fun onBind(intent: Intent?): IBinder? = null }
    @Test fun `notification denial does not prevent service foreground admission`() {
        val service = Robolectric.buildService(HeldService::class.java).create().get()
        org.robolectric.Shadows.shadowOf(service.getSystemService(android.app.NotificationManager::class.java)).setNotificationsEnabled(false)
        EmbeddedVpnLifecycle.admit()
        try { assertTrue(EmbeddedVpnLifecycle.created(service)) }
        finally { EmbeddedVpnLifecycle.destroyed(service); EmbeddedVpnLifecycle.cancelAdmission() }
    }
    @Test fun `stop fails closed until actual service destruction even after revocation`() = runBlocking {
        val service = Robolectric.buildService(HeldService::class.java).create().get()
        EmbeddedVpnLifecycle.admit()
        assertTrue(EmbeddedVpnLifecycle.created(service))
        EmbeddedVpnLifecycle.revoked(service)
        try {
            var refused = false
            try { EmbeddedTunnelController.get(service).stop() } catch (_: Exception) { refused = true }
            assertTrue("Revocation is not confirmed teardown", refused)
        } finally { EmbeddedVpnLifecycle.destroyed(service) }
        EmbeddedTunnelController.get(service).stop()
    }
}
