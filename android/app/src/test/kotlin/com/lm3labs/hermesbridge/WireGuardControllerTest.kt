package com.lm3labs.hermesbridge

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.WG_ACTION_SET_TUNNEL_UP
import com.lm3labs.hermesbridge.data.WG_PACKAGE
import com.lm3labs.hermesbridge.data.WG_PERMISSION_CONTROL_TUNNELS
import com.lm3labs.hermesbridge.data.WG_TUNNEL_EXTRA_KEY
import com.lm3labs.hermesbridge.data.WireGuardController
import com.lm3labs.hermesbridge.data.WireGuardResult
import com.lm3labs.hermesbridge.data.buildSetTunnelUpIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WireGuardControllerTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `actual Android intent targets official UP action package and tunnel extra`() {
        val intent = buildSetTunnelUpIntent("my-tunnel")

        assertEquals(WG_ACTION_SET_TUNNEL_UP, intent.action)
        assertEquals(WG_PACKAGE, intent.`package`)
        assertEquals("my-tunnel", intent.getStringExtra(WG_TUNNEL_EXTRA_KEY))
        assertFalse(intent.action.orEmpty().contains("DOWN"))
    }

    @Test
    fun `activation broadcast explicitly includes stopped WireGuard packages`() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = WG_PACKAGE })
        shadowOf(app).grantPermissions(WG_PERMISSION_CONTROL_TUNNELS)

        val result = WireGuardController(app).setTunnelUp("my-tunnel")

        assertEquals(WireGuardResult.Success, result)
        val up = shadowOf(app).broadcastIntents.single { it.action == WG_ACTION_SET_TUNNEL_UP }
        assertTrue(
            "WireGuard activation must reach a not-yet-launched (stopped) WireGuard package",
            up.flags and Intent.FLAG_INCLUDE_STOPPED_PACKAGES != 0,
        )
    }
}
