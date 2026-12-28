package com.lm3labs.hermesbridge

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29, 35])
class EmbeddedRouteTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    @Test fun `authenticated external VPN is probed first and retained without broadcast`() = runTest {
        val network = cm.activeNetwork!!
        shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        })
        var probes = 0
        val result = WireGuardNetworkResolver(app).resolve("", { probes++; true })
        assertEquals(1, probes)
        assertEquals(WireGuardNetworkResult.Ready(network, false), result)
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `failed direct route never sends legacy external activation`() = runTest {
        val network = cm.activeNetwork!!
        shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        })
        shadowOf(app.packageManager).installPackage(android.content.pm.PackageInfo().apply {
            packageName = WG_PACKAGE
        })
        shadowOf(app).grantPermissions(WG_PERMISSION_CONTROL_TUNNELS)
        val result = WireGuardNetworkResolver(app).resolve("legacy-name", { false })
        assertTrue("External VPN activation is prohibited", shadowOf(app).broadcastIntents.isEmpty())
        assertEquals(WireGuardNetworkResult.TunnelNameMissing, result)
    }

    @Test fun `recorded external session cannot bypass failed receiver check`() = runTest {
        val network = cm.activeNetwork!!
        shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        })
        WireGuardSessionStore(app).record("legacy-name", network)
        var probes = 0
        val result = WireGuardNetworkResolver(app).resolve("legacy-name", { probes++; false })
        assertEquals(1, probes)
        assertEquals(WireGuardNetworkResult.ActiveVpnNotVerified, result)
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `authentication rejection is not an authenticated route`() {
        assertFalse(indicatesReachableReceiver(NetworkOutcome.Failure("forbidden", 401)))
        assertFalse(indicatesReachableReceiver(NetworkOutcome.Failure("route_not_found", 404)))
        assertTrue(indicatesReachableReceiver(NetworkOutcome.Success))
    }
}
