package com.lm3labs.hermesbridge

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedOwnershipTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val network get() = cm.activeNetwork!!
    private fun transport(vpn: Boolean) { shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also {
        shadowOf(it).addTransportType(if (vpn) NetworkCapabilities.TRANSPORT_VPN else NetworkCapabilities.TRANSPORT_WIFI)
    }) }
    private inner class Owned : OwnedTunnelControl {
        var up = false
        var conflict = false
        var starts = 0
        var stops = 0
        var onStart: () -> Unit = { up = true; transport(true) }
        override fun owns(network: Network) = up && network == this@EmbeddedOwnershipTest.network
        override fun hasConflictOrUnknown() = conflict
        override suspend fun start(): WireGuardNetworkResult? { starts++; onStart(); return null }
        override suspend fun stop() { stops++; up = false }
    }

    @Test fun `owned startup is authenticated before selection and healthy owned route is reused`() = runTest {
        transport(false)
        val owned = Owned()
        var probes = 0
        val resolver = WireGuardNetworkResolver(app, owned)
        val result = resolver.resolve("", { probes++; owned.up })
        assertEquals(WireGuardNetworkResult.Ready(network, true), result)
        assertEquals(2, probes)
        assertEquals(1, owned.starts)
        assertEquals(0, owned.stops)
        assertEquals(WireGuardNetworkResult.Ready(network, false), resolver.resolve("", { true }))
        assertEquals(1, owned.starts)
    }

    @Test fun `reachable receiver needs no VPN ownership or conflict query`() = runTest {
        transport(true)
        val untouched = object : OwnedTunnelControl by Owned() {
            override fun owns(network: Network): Boolean = error("ownership queried")
            override fun hasConflictOrUnknown(): Boolean = error("conflict queried")
        }
        val result = WireGuardNetworkResolver(app, untouched).resolve("", { true })
        assertEquals(WireGuardNetworkResult.Ready(network, false), result)
    }

    @Test fun `competing VPN at suspending stage prevents startup`() = runTest {
        transport(false)
        val owned = Owned()
        val result = WireGuardNetworkResolver(app, owned).resolve("", { false }, onStage = {
            if (it == SyncStage.REQUESTING_WIREGUARD) owned.conflict = true
        })
        assertEquals(WireGuardNetworkResult.ActiveVpnNotVerified, result)
        assertEquals(0, owned.starts)
        assertEquals(0, owned.stops)
    }

    @Test fun `competing VPN during owned startup stops only new owned attempt`() = runTest {
        transport(false)
        val owned = Owned().apply { onStart = { conflict = true } }
        assertEquals(WireGuardNetworkResult.ActiveVpnNotVerified, WireGuardNetworkResolver(app, owned).resolve("", { false }))
        assertEquals(1, owned.starts)
        assertEquals(1, owned.stops)
    }

    @Test fun `cancellation during owned authentication cleans up while existing owned reuse is untouched`() = runTest {
        transport(false)
        val owned = Owned()
        val started = CompletableDeferred<Unit>()
        val job = launch {
            WireGuardNetworkResolver(app, owned).resolve("", {
                if (owned.up) { started.complete(Unit); CompletableDeferred<Boolean>().await() } else false
            })
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(1, owned.stops)
        owned.up = true
        val reuse = launch { WireGuardNetworkResolver(app, owned).resolve("", { CompletableDeferred<Boolean>().await() }) }
        runCurrent()
        reuse.cancelAndJoin()
        assertEquals(1, owned.stops)
    }

    @Test fun `missing capabilities prevent startup after a failed receiver probe`() = runTest {
        shadowOf(cm).setNetworkCapabilities(network, null)
        val owned = Owned()
        assertEquals(WireGuardNetworkResult.ActivationFailed,
            WireGuardNetworkResolver(app, owned).resolve("", { false }))
        assertEquals(0, owned.starts)
    }
}
