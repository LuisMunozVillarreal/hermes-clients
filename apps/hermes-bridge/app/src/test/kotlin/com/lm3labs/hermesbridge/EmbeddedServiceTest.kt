package com.lm3labs.hermesbridge

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.EmbeddedVpnLifecycle
import com.wireguard.android.backend.GoBackend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedServiceTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    @Test fun `admitted service promotes with notification and configured VPN foreground type`() {
        EmbeddedVpnLifecycle.admit()
        val controller = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        val service = controller.get()
        assertTrue(EmbeddedVpnLifecycle.isRunning())
        assertNotNull(shadowOf(service).lastForegroundNotification)
        val info = app.packageManager.getServiceInfo(ComponentName(app, GoBackend.VpnService::class.java), 0)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED, info.foregroundServiceType)
        assertEquals("android.permission.BIND_VPN_SERVICE", info.permission)
        assertFalse(info.exported)
        controller.destroy()
        assertFalse(EmbeddedVpnLifecycle.isRunning())
    }
    @Test fun `a second service cannot replace an admitted instance`() {
        EmbeddedVpnLifecycle.admit()
        val first = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        val second = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        assertTrue("Duplicate service must be rejected", shadowOf(second.get()).isStoppedBySelf)
        EmbeddedVpnLifecycle.revoked(second.get())
        assertTrue("Rejected service must not revoke the admitted owner", EmbeddedVpnLifecycle.isRunning())
        second.destroy()
        first.destroy()
    }

    @Test fun `unadmitted service cannot establish and stops itself`() {
        val controller = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        val service = controller.get()
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(EmbeddedVpnLifecycle.isRunning())
        try { EmbeddedVpnLifecycle.beforeEstablish(service); fail("Unadmitted startup must fail closed") } catch (_: IllegalStateException) { }
        controller.destroy()
    }
    @Test fun `notification denial and revoke prevent tunnel establishment`() {
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        EmbeddedVpnLifecycle.admit()
        val denied = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        assertTrue(shadowOf(denied.get()).isStoppedBySelf)
        denied.destroy()
        EmbeddedVpnLifecycle.cancelAdmission()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        EmbeddedVpnLifecycle.admit()
        val controller = Robolectric.buildService(GoBackend.VpnService::class.java).create()
        controller.get().onRevoke()
        assertFalse(EmbeddedVpnLifecycle.isRunning())
        try { EmbeddedVpnLifecycle.beforeEstablish(controller.get()); fail("Revoked startup must fail closed") } catch (_: IllegalStateException) { }
        controller.destroy()
    }
}
