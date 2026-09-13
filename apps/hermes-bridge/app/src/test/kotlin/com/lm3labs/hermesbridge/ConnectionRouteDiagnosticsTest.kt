package com.lm3labs.hermesbridge

import android.app.Application
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionRouteDiagnosticsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val messages = mutableListOf<String>()
    private val network get() = cm.activeNetwork!!
    private val diagnostic: (ConnectionDiagnosticEvent, Long?) -> Unit = { event, _ -> messages += event.message }

    @Before fun setup() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = WG_PACKAGE })
        shadowOf(app).grantPermissions(WG_PERMISSION_CONTROL_TUNNELS)
        transport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun transport(kind: Int) {
        shadowOf(cm).setNetworkCapabilities(network,
            NetworkCapabilities().also { shadowOf(it).addTransportType(kind) })
    }

    @Test fun `active VPN observation is recorded even when fallback configuration is missing`() = runTest {
        transport(NetworkCapabilities.TRANSPORT_VPN)
        val result = WireGuardNetworkResolver(app).resolve("", { error("No usable route") }, onDiagnostic = diagnostic)
        assertEquals(WireGuardNetworkResult.TunnelNameMissing, result)
        assertTrue(messages.toString(), messages.contains(ConnectionDiagnosticEvent.VPN_OBSERVED.message))
    }

    @Test fun `direct route reports a usable network without a WireGuard request`() = runTest {
        val result = WireGuardNetworkResolver(app).resolve("", { true }, onDiagnostic = diagnostic)
        assertEquals(WireGuardNetworkResult.Ready(network, false), result)
        assertTrue(messages.toString(), messages.contains("Direct receiver responded; selected direct network"))
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `unverified VPN is observed but never receiver checked`() = runTest {
        transport(NetworkCapabilities.TRANSPORT_VPN)
        val result = WireGuardNetworkResolver(app).resolve("test-tunnel", { error("No usable route") }, onDiagnostic = diagnostic)
        assertEquals(WireGuardNetworkResult.ActiveVpnNotVerified, result)
        assertTrue(messages.toString(), messages.contains("Active VPN does not match the locally recorded session; receiver check skipped"))
        assertTrue(messages.none { it.contains("check started") })
    }

    @Test fun `unknown capabilities are reported without probing or broadcasting`() = runTest {
        shadowOf(cm).setNetworkCapabilities(network, null)
        val result = WireGuardNetworkResolver(app).resolve("test-tunnel", { error("No usable route") }, onDiagnostic = diagnostic)
        assertEquals(WireGuardNetworkResult.ActivationFailed, result)
        assertTrue(messages.toString(), messages.contains("Android active network capabilities unavailable; receiver check skipped"))
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `VPN appearing after the request includes elapsed observation not activation confirmation`() = runTest {
        val result = WireGuardNetworkResolver(app).resolve("test-tunnel", { false }, onDiagnostic = { event, wait ->
            diagnostic(event, wait)
            if (event == ConnectionDiagnosticEvent.VPN_WAIT) transport(NetworkCapabilities.TRANSPORT_VPN)
        })
        assertEquals(WireGuardNetworkResult.Ready(network, true), result)
        assertTrue(messages.toString(), messages.contains(ConnectionDiagnosticEvent.VPN_OBSERVED.message))
        assertTrue(messages.toString(), messages.contains("Newly observed VPN recorded locally; WireGuard sent no activation acknowledgement"))
        assertFalse(messages.contains(ConnectionDiagnosticEvent.VPN_TIMEOUT.message))
    }
}
