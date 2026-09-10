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

    @Test fun `retesting cancels obsolete direct probe so configured tunnel can start`() {
        val model = model()
        assertFalse(model.hasReadPermission())
        assertFalse(model.hasSmsPermission())
        model.testConnection()
        assertTrue("first direct probe started", ProbeNetwork.first.await(3, TimeUnit.SECONDS))
        model.testConnection()
        assertTrue("new test must not wait behind obsolete direct probe", ProbeNetwork.second.await(3, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (shadowOf(app).broadcastIntents.none { it.action == WG_ACTION_SET_TUNNEL_UP } && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        val up = shadowOf(app).broadcastIntents.single { it.action == WG_ACTION_SET_TUNNEL_UP }
        assertEquals(WG_PACKAGE, up.`package`)
        assertEquals("test-tunnel", up.getStringExtra(WG_TUNNEL_EXTRA_KEY))
        val waiting = app.getString(R.string.status_sync_waiting_wireguard)
        val stageDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != waiting && System.nanoTime() < stageDeadline) Thread.sleep(10)
        assertEquals(waiting, model.uiState.value.settingsFeedback)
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
        assertEquals(app.getString(R.string.status_sync_checking_receiver), model.uiState.value.settingsFeedback)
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
        val expected = app.getString(R.string.status_test_wireguard_permission)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (model.uiState.value.settingsFeedback != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, model.uiState.value.settingsFeedback)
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
