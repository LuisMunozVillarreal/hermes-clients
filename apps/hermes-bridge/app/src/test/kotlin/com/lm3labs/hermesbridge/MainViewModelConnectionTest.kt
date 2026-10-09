package com.lm3labs.hermesbridge

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.data.*
import com.lm3labs.hermesbridge.ui.MainViewModel
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [MainViewModelConnectionTest.ProbeNetwork::class])
class MainViewModelConnectionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val models = ViewModelStore()
    private val modelJobs = mutableListOf<kotlinx.coroutines.Job>()

    @Before fun setup() {
        com.lm3labs.hermesbridge.data.ConnectionDiagnostics.shared.clear()
        ProbeNetwork.first = CountDownLatch(1)
        ProbeNetwork.release = CountDownLatch(1)
        ProbeNetwork.second = CountDownLatch(1)
        ProbeNetwork.calls.set(0)
        WorkManagerTestInitHelper.initializeTestWorkManager(app,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = WG_PACKAGE })
        shadowOf(app).grantPermissions(WG_PERMISSION_CONTROL_TUNNELS)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        // Recreate the default Network after this test's custom shadow is installed.
        shadowOf(cm).setActiveNetworkInfo(cm.activeNetworkInfo)
        val network = cm.activeNetwork!!
        shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI) })
        shadowOf(network).setSocketFactory(javax.net.SocketFactory.getDefault())
    }

    @After fun cleanup() {
        models.clear()
        ProbeNetwork.release.countDown()
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { modelJobs.forEach { it.join() } }
        }
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private fun model(): MainViewModel {
        val store = SyncConfigStore(app, object : TokenProtector {
            override fun encrypt(token: String) = "test-envelope"
            override fun decrypt(envelope: String) = "a".repeat(32)
        })
        assertTrue(store.save("test-tunnel", "https://receiver.example", "a".repeat(32)).saved)
        return MainViewModel(app).also { model ->
            // Replace only the platform Keystore adapter; route resolution and HTTP are real.
            MainViewModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(model, store)
            models.put("test", model)
            modelJobs += model.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!
        }
    }

    @Test fun `test cannot acquire network while sync owns operation`() = kotlinx.coroutines.runBlocking {
        val model = model()
        com.lm3labs.hermesbridge.archive.BridgeOperation.shared.run("sync") {
            model.testConnection()
            kotlinx.coroutines.delay(300)
            assertEquals(0, ProbeNetwork.calls.get())
            assertTrue(model.uiState.value.settingsFeedback.contains("busy", ignoreCase = true))
        }
    }

    @Test fun `clearing model during current-route probe closes history without activation`() = kotlinx.coroutines.runBlocking {
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        models.clear()
        modelJobs.forEach { it.join() }
        val text = model.connectionDiagnostics.text.value
        assertTrue(text, text.contains(ConnectionDiagnosticEvent.CANCELLED.message))
        assertFalse(text, text.contains(ConnectionDiagnosticEvent.VPN_TIMEOUT.message))
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `missing external package does not affect embedded configuration guidance`() {
        shadowOf(app.packageManager).removePackage(WG_PACKAGE)
        ProbeNetwork.release.countDown()
        val model = model()
        model.testConnection()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val expected = app.getString(R.string.status_sync_tunnel_missing)
        while (model.uiState.value.settingsFeedback != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, model.uiState.value.settingsFeedback)
        assertEquals(com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFIG, com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.value.reason)
        assertFalse(model.connectionDiagnostics.text.value.contains(ConnectionDiagnosticEvent.REQUEST_SENT.message))
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `saving closes cancelled diagnostics before an obsolete probe can finish`() = kotlinx.coroutines.runBlocking {
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        model.saveConfig("test-tunnel", "https://receiver.example", "")
        val result = kotlinx.coroutines.withTimeout(3_000) {
            WireGuardNetworkResolver(app).resolve("", directNetworkAccepted = { false })
        }
        assertEquals(WireGuardNetworkResult.TunnelNameMissing, result)
        val before = model.connectionDiagnostics.text.value
        assertTrue(before, before.contains("Connection test cancelled; new unverified owned startup is cleaned up"))
        ProbeNetwork.release.countDown()
        models.clear()
        modelJobs.forEach { it.join() }
        assertEquals(before, model.connectionDiagnostics.text.value)
        assertFalse(before, before.contains("request sent"))
    }

    @Test fun `receiver diagnostics follow verified VPN observation without leaking DNS errors`() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork!!
        shadowOf(cm).setNetworkCapabilities(network,
            NetworkCapabilities().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) })
        assertTrue(WireGuardSessionStore(app).record("test-tunnel", network))
        ProbeNetwork.release.countDown()
        val model = model()
        model.testConnection()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (model.uiState.value.settingsFeedback != app.getString(R.string.status_test_vpn_unverified) && System.nanoTime() < deadline) Thread.sleep(10)
        val text = model.connectionDiagnostics.text.value
        assertTrue(text, text.contains("Android active network: VPN observed; tunnel identity is not confirmed by Android"))
        assertTrue(text, text.contains(ConnectionDiagnosticEvent.VPN_UNVERIFIED.message))
        assertEquals(text, 1, text.lines().count { it.contains("Direct receiver check started") })
        assertEquals(text, 1, text.lines().count { it.contains("Receiver unavailable or transport check failed") })
        assertFalse(text, text.contains("request sent"))
        assertFalse(text, text.contains("fixture unreachable"))
        assertFalse(text, text.contains("receiver.example"))
        assertFalse(text, text.contains("test-tunnel"))
    }

    @Test fun `no usable network never reports a sent request or receiver check`() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        shadowOf(cm).setActiveNetworkInfo(null)
        val model = model()
        model.testConnection()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != app.getString(R.string.status_test_vpn_missing) && System.nanoTime() < deadline) Thread.sleep(10)
        val text = model.connectionDiagnostics.text.value
        assertTrue(text, text.contains("Android active network: none"))
        assertFalse(text, text.contains("request sent"))
        assertFalse(text, text.contains("receiver check started", ignoreCase = true))
        assertEquals(0, ProbeNetwork.calls.get())
    }

    @Test fun `unconfigured embedded fallback diagnostics report direct failure without activation`() {
        ProbeNetwork.release.countDown()
        val model = model()
        model.testConnection()
        val expected = app.getString(R.string.status_sync_tunnel_missing)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != expected && System.nanoTime() < deadline) Thread.sleep(10)
        val text = model.connectionDiagnostics.text.value
        assertTrue(text, text.contains(ConnectionDiagnosticEvent.DIRECT_UNREACHABLE.message))
        assertFalse(text, text.contains(ConnectionDiagnosticEvent.REQUEST_SENT.message))
        assertFalse(text, text.contains("test-tunnel"))
        assertFalse(text, text.contains("receiver.example"))
        assertFalse(text, text.contains("a".repeat(32)))
        assertEquals(expected, model.uiState.value.settingsFeedback)
    }

    @Test fun `retesting cancels obsolete direct probe and new test reaches fallback guidance`() {
        val model = model()
        assertFalse(model.hasReadPermission())
        assertFalse(model.hasSmsPermission())
        model.testConnection()
        assertTrue("first direct probe started", ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        model.testConnection()
        assertTrue("new test must not wait behind obsolete direct probe", ProbeNetwork.second.await(3, TimeUnit.SECONDS))
        val expected = app.getString(R.string.status_sync_tunnel_missing)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, model.uiState.value.settingsFeedback)
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test fun `direct probe progress is visible inline in settings`() {
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        assertEquals(app.getString(R.string.status_sync_checking_direct), model.uiState.value.settingsFeedback)
    }

    @Test fun `saving cancels the obsolete probe and releases shared route resolution`() = kotlinx.coroutines.runBlocking {
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        model.saveConfig("test-tunnel", "https://receiver.example", "")
        val result = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            WireGuardNetworkResolver(app).resolve("", directNetworkAccepted = { false })
        }
        assertEquals("save must release the route gate without awaiting obsolete HTTP", WireGuardNetworkResult.TunnelNameMissing, result)
    }

    @Test fun `cancellation at requesting stage does not broadcast tunnel activation`() = kotlinx.coroutines.runBlocking {
        val job = launch {
            WireGuardNetworkResolver(app).resolve("test-tunnel", directNetworkAccepted = { false }, onStage = {
                if (it == SyncStage.REQUESTING_WIREGUARD) {
                    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                }
            })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue("cancelled diagnostic must not activate a tunnel", shadowOf(app).broadcastIntents.none { it.action == WG_ACTION_SET_TUNNEL_UP })
    }

    @Test fun `verified VPN health probe reports checking receiver inline`() {
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork!!
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setNetworkCapabilities(network,
            NetworkCapabilities().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) })
        assertTrue(WireGuardSessionStore(app).record("test-tunnel", network))
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        assertEquals(app.getString(R.string.status_sync_checking_direct), model.uiState.value.settingsFeedback)
    }

    @Test fun `clearing view model cancels probe and releases shared resolver`() = kotlinx.coroutines.runBlocking {
        val model = model()
        model.testConnection()
        assertTrue(ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        models.clear()
        val result = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            WireGuardNetworkResolver(app).resolve("", directNetworkAccepted = { false })
        }
        assertEquals(WireGuardNetworkResult.TunnelNameMissing, result)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == WG_ACTION_SET_TUNNEL_UP })
    }

    @Test fun `missing WireGuard control permission is reported inline without a broadcast`() {
        shadowOf(app).denyPermissions(WG_PERMISSION_CONTROL_TUNNELS)
        ProbeNetwork.release.countDown()
        val model = model()
        model.testConnection()
        val expected = app.getString(R.string.status_sync_tunnel_missing)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, model.uiState.value.settingsFeedback)
        assertFalse(model.connectionDiagnostics.text.value.contains("WireGuard control permission:"))
        assertFalse(model.connectionDiagnostics.text.value.contains("request sent"))
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == WG_ACTION_SET_TUNNEL_UP })
    }

    @Implements(Network::class)
    class ProbeNetwork : ShadowNetwork() {
        @Implementation fun getAllByName(host: String): Array<InetAddress> {
            if (calls.incrementAndGet() == 1) {
                first.countDown()
                release.await(15, TimeUnit.SECONDS)
            } else second.countDown()
            throw UnknownHostException("fixture unreachable")
        }
        companion object {
            var first = CountDownLatch(1)
            var second = CountDownLatch(1)
            var release = CountDownLatch(1)
            val calls = AtomicInteger()
        }
    }
}
