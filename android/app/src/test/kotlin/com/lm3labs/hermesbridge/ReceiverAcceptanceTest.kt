package com.lm3labs.hermesbridge

import android.app.Application
import android.content.res.Resources
import android.net.*
import android.view.View
import android.widget.*
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.*
import com.lm3labs.hermesbridge.ui.*
import com.lm3labs.hermesbridge.talk.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.net.*
import java.io.InputStream
import java.util.concurrent.*
import javax.net.SocketFactory

/** Real TLS/HTTP, candidate validation, storage and WorkManager. Only platform boundaries are replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ReceiverAcceptanceTest.FixtureResources::class, ReceiverAcceptanceTest.FixtureNetwork::class, ReceiverAcceptanceTest.NativeBackend::class, NumericAddressShadow::class])
class ReceiverAcceptanceTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val protector = object : TokenProtector {
        override fun encrypt(token: String) = token
        override fun decrypt(envelope: String) = envelope
    }
    private lateinit var server: MockWebServer
    private lateinit var store: SyncConfigStore
    private lateinit var history: AttemptStore
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private var holdReconcile = CountDownLatch(1)
    private val reconcileEntered = CountDownLatch(1)
    private lateinit var origin: String
    private var latestModel: MainViewModel? = null
    @Volatile private var legacyReceiver = false
    @Volatile private var probeFailure = false
    @Volatile private var directRejected = false
    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("receiver.example").build()
        FixtureResources.certificate = certificate.certificatePem()
        server = MockWebServer().apply { protocols = listOf(okhttp3.Protocol.HTTP_1_1) }
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (legacyReceiver) return MockResponse().setResponseCode(404)
                if (directRejected && requests.size == 1) return MockResponse().setResponseCode(503)
                if (probeFailure && requests.count { it.path == "/archive" } >= 3) return MockResponse().setResponseCode(401)
                assertEquals("Bearer " + "a".repeat(32), request.getHeader("Authorization"))
                assertEquals(BuildConfig.CLIENT_ENVIRONMENT, request.getHeader("X-Bridge-Environment"))
                return when (request.path) {
                    "/archive" -> MockResponse().setBody("""{"environment":"${BuildConfig.CLIENT_ENVIRONMENT}","archive_id":"archive","max_batch":128}""")
                    "/reconcile" -> {
                        reconcileEntered.countDown()
                        if (!holdReconcile.await(30, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                        val records = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject.getValue("records").jsonArray
                        MockResponse().setBody(buildJsonObject {
                            put("archive_id", "archive")
                            put("records", JsonArray(records.map { JsonObject(it.jsonObject + mapOf("present" to JsonPrimitive(true), "ambiguous" to JsonPrimitive(false))) }))
                        }.toString())
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        server.start()
        origin = "https://receiver.example:${server.port}"
        val cm = app.getSystemService(ConnectivityManager::class.java)
        Shadows.shadowOf(cm).setActiveNetworkInfo(cm.activeNetworkInfo)
        val network = cm.activeNetwork!!
        Shadows.shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also { Shadows.shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI) })
        Shadows.shadowOf(network).setSocketFactory(object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) = super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.port), timeout)
            }
            override fun createSocket(h: String, p: Int): Socket = error("unused")
            override fun createSocket(h: String, p: Int, l: InetAddress, lp: Int): Socket = error("unused")
            override fun createSocket(h: InetAddress, p: Int): Socket = error("unused")
            override fun createSocket(h: InetAddress, p: Int, l: InetAddress, lp: Int): Socket = error("unused")
        })
        store = SyncConfigStore(app, protector)
        history = AttemptStore(app, protector)
    }
    @After fun cleanup() { holdReconcile.countDown(); server.shutdown(); WorkManagerTestInitHelper.closeWorkDatabase() }
    private fun waitFor(check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check() && System.nanoTime() < end) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue("requests=${requests.map { it.path }} live=${BridgeLiveStatus.shared.state.value} ui=${latestModel?.uiState?.value}", check())
    }
    private fun open(): org.robolectric.android.controller.ActivityController<ReceiverActivity> {
        val controller = Robolectric.buildActivity(ReceiverActivity::class.java).setup()
        val model = ViewModelProvider(controller.get())[MainViewModel::class.java]
        latestModel = model
        MainViewModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(model, store)
        MainViewModel::class.java.getDeclaredField("history").apply { isAccessible = true }.set(model, history)
        model.refreshStaticState()
        waitFor { model.uiState.value.configLoaded }
        return controller
    }
    @Test @Config(shadows = [TestKeyStore::class, TestRecorder::class])
    fun `voice launcher waits for one acknowledged upload through rotation before closing`() {
        val receiver = SyncConfigStore(app)
        assertTrue(receiver.save("", origin, "a".repeat(32)).saved)
        assertTrue(TalkSettings(app).save(receiver.loadForSync()!!, "v".repeat(32), 3))
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (request.path == "/archive") return MockResponse().setBody(
                    """{"environment":"${BuildConfig.CLIENT_ENVIRONMENT}","archive_id":"archive","max_batch":128}"""
                )
                arrived.countDown()
                if (!release.await(25, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                val id = request.path!!.substringAfterLast('/')
                return MockResponse().setBody("""{"id":"$id","thread_id":"1234567890123456789"}""")
            }
        }
        val controller = Robolectric.buildActivity(TalkActivity::class.java).setup()
        try {
            fun send() = controller.get().findViewById<Button>(R.id.talk_send)
            waitFor { send().isEnabled }
            send().performClick()
            send().performClick()
            waitFor { arrived.count == 0L }
            val box = VoiceOutbox(app.noBackupFilesDir)
            val note = box.pending()!!
            assertEquals("talk:${note.id}", BridgeOperation.shared.state.value)
            assertFalse(controller.get().isFinishing)
            controller.recreate()
            assertFalse(send().isEnabled)
            assertEquals(note, box.pending())
            release.countDown()
            waitFor { controller.get().isFinishing }
            assertNull(box.pending())
            assertEquals(listOf("/archive", "/voice-notes/${note.id}"), requests.map { it.path })
        } finally { release.countDown(); controller.pause().stop().destroy() }
    }

    @Test fun `voice retries reuse private route, distinct credentials and bytes until exact thread acknowledgement`() = runBlocking {
        val voice = "v".repeat(32)
        assertTrue(store.save("", origin, "a".repeat(32)).saved)
        val settings = TalkSettings(app, protector)
        assertTrue(settings.save(store.loadForSync()!!, voice, 3))
        val box = VoiceOutbox(app.noBackupFilesDir)
        val audio = byteArrayOf(0, 1, -1, 100)
        box.draft.writeBytes(audio)
        val note = box.finalizeNote(origin)
        val delivery = VoiceDelivery(app, store, settings)
        val response = java.util.concurrent.atomic.AtomicReference<MockResponse>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return if (request.path == "/archive") {
                    MockResponse().setBody("""{"environment":"${BuildConfig.CLIENT_ENVIRONMENT}","archive_id":"archive","max_batch":128}""")
                } else response.get()
            }
        }
        val ack = """{"id":"${note.id}","thread_id":"1234567890123456789"}"""
        val rejected = listOf(
            MockResponse().setResponseCode(201).setBody(ack),
            MockResponse().setResponseCode(401),
            MockResponse().setResponseCode(307).setHeader("Location", "$origin/untrusted"),
            MockResponse().setBody("not JSON"),
            MockResponse().setBody(ack + " trailing"),
            MockResponse().setBody(ack.replace(note.id.toString(), java.util.UUID.randomUUID().toString())),
            MockResponse().setBody(ack.replace("1234567890123456789", "18446744073709551616")),
            MockResponse().setBody(ack.replace("1234567890123456789", "not-a-thread")),
            MockResponse().setBody(ack.replace("\"1234567890123456789\"", "1234567890123456789")),
            MockResponse().setBody("""{"id":"${note.id}"}"""),
        )
        BridgeOperation.shared.run("sync:other") {
            assertTrue(runCatching { delivery.send(note) }.isFailure)
        }
        assertTrue(store.save("", "https://other.example", "a".repeat(32)).saved)
        assertTrue(settings.save(store.loadForSync()!!, voice, 3))
        assertTrue(runCatching { delivery.send(note) }.isFailure)
        assertTrue(store.save("", origin, "a".repeat(32)).saved)
        assertTrue(runCatching { delivery.send(note) }.isFailure)
        assertTrue(requests.isEmpty())
        assertTrue(settings.save(store.loadForSync()!!, voice, 3))
        for (bad in rejected) {
            response.set(bad)
            assertTrue(runCatching { delivery.send(note) }.isFailure)
            assertEquals(note, VoiceOutbox(app.noBackupFilesDir).pending())
        }
        response.set(MockResponse().setBody(ack))
        delivery.send(note)
        assertNull(box.pending())
        assertNull(BridgeOperation.shared.state.value)
        assertEquals((rejected.size + 1) * 2, requests.size)
        for ((probe, post) in requests.chunked(2)) {
            assertEquals("/archive", probe.path)
            assertEquals("Bearer " + "a".repeat(32), probe.getHeader("Authorization"))
            assertEquals("POST", post.method)
            assertEquals("/voice-notes/${note.id}", post.path)
            assertEquals("Bearer $voice", post.getHeader("Authorization"))
            assertEquals("audio/mp4", post.getHeader("Content-Type"))
            assertArrayEquals(audio, post.body.readByteArray())
        }
    }

    @Test fun `successful Save authenticates reconciles before commit and blank token survives reopen without upload`() {
        val known = ArchiveRecord.sms("phone:sms:known", 1, null, null, "private-known", 3, false, -1)
        val pending = ArchiveRecord.call("phone:calls:pending", 1, null, null, "incoming", 1)
        history.start("old", "manual", origin)
        history.acknowledge("old", "archive", listOf(known), "2026-01-01T00:00:00Z")
        history.journal("old").sending("archive", listOf(pending))
        history.finish("old", "partial")
        val before = history.list()
        val details = history.details("old")
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.READ_SMS)
        android.provider.Settings.Secure.putString(app.contentResolver, android.provider.Settings.Secure.ANDROID_ID, "phone")
        // Provider boundary is synthetic; the production reader and reconciliation run unchanged.
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("sms", CurrentSmsProvider())
        var controller = open()
        try {
            val activity = controller.get()
            activity.findViewById<Button>(R.id.receiver_edit).performClick()
            activity.findViewById<EditText>(R.id.edit_base_origin).setText(origin)
            activity.findViewById<EditText>(R.id.edit_bearer_token).setText("a".repeat(32))
            activity.findViewById<Button>(R.id.btn_save).performClick()
            waitFor { reconcileEntered.count == 0L }
            assertNull(store.loadForSync())
            assertEquals("validate_receiver", BridgeOperation.shared.state.value)
            val wm = androidx.work.WorkManager.getInstance(app)
            assertTrue(wm.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().none { !it.state.isFinished })
            holdReconcile.countDown()
            waitFor { activity.findViewById<Button>(R.id.btn_save).visibility == View.GONE }
            assertEquals(origin, store.loadForSync()!!.baseOrigin)
            assertEquals("", activity.findViewById<EditText>(R.id.edit_bearer_token).text.toString())
            val hourly = wm.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single { !it.state.isFinished }
            assertEquals(TimeUnit.HOURS.toMillis(1), hourly.initialDelayMillis)
            assertEquals(androidx.work.WorkInfo.State.ENQUEUED, hourly.state)
            controller.pause().stop().destroy()
            controller = open()
            val reopened = controller.get()
            val model = ViewModelProvider(reopened)[MainViewModel::class.java]
            waitFor { model.uiState.value.baseOrigin == origin && model.uiState.value.hasStoredConfig }
            reopened.findViewById<Button>(R.id.receiver_edit).performClick()
            assertEquals(origin, reopened.findViewById<EditText>(R.id.edit_base_origin).text.toString())
            assertEquals("", reopened.findViewById<EditText>(R.id.edit_bearer_token).text.toString())
            assertNotNull(reopened.findViewById<EditText>(R.id.edit_bearer_token).transformationMethod)
            reopened.findViewById<Button>(R.id.btn_save).performClick()
            waitFor { model.uiState.value.savedConfigRevision == 1 }
            assertEquals("a".repeat(32), store.loadForSync()!!.token)
            assertEquals(before, history.list())
            assertEquals(details, history.details("old"))
            assertEquals(listOf(pending.identity()["source_id"]), history.journal("old").pending("archive").map { it["source_id"] })
            assertTrue(requests.all { it.path in setOf("/archive", "/reconcile") })
            val sent = requests.filter { it.path == "/reconcile" }.flatMap { Json.parseToJsonElement(it.body.clone().readUtf8()).jsonObject.getValue("records").jsonArray }
            assertEquals(setOf(known.identity(), pending.identity(), ArchiveRecord.sms("phone:sms:1", 1, null, null, "current-body", 3, false, -1).identity()), sent.toSet())
        } finally { controller.pause().stop().destroy() }
    }
    private fun externalVpn() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork!!, NetworkCapabilities().also {
            Shadows.shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        })
    }

    @Test fun `Test accepts one authenticated check on an external VPN`() {
        externalVpn()
        holdReconcile.countDown()
        assertTrue(store.save("", origin, "a".repeat(32)).saved)
        val controller = open()
        try {
            val model = ViewModelProvider(controller.get())[MainViewModel::class.java]
            model.testConnection()
            waitFor { model.uiState.value.settingsFeedback == app.getString(R.string.status_test_ok) }
            assertEquals(listOf("/archive", "/reconcile"), requests.map { it.path })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `legacy receiver over external VPN reports incompatibility for sync and Test`() {
        legacyReceiver = true
        externalVpn()
        val cfg = SyncConfig("", origin, "a".repeat(32))
        val failure = assertThrows(ArchiveFailure::class.java) {
            kotlinx.coroutines.runBlocking { ArchiveSession(app).use(cfg) { fail("must not upload") } }
        }
        assertEquals(ArchiveError.UNSUPPORTED, failure.reason)
        assertTrue(store.save("", origin, cfg.token).saved)
        val controller = open()
        try {
            val model = ViewModelProvider(controller.get())[MainViewModel::class.java]
            model.testConnection()
            waitFor { model.uiState.value.settingsFeedback == ArchiveError.UNSUPPORTED.guidance() }
            assertEquals(listOf("/archive", "/archive"), requests.map { it.path })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `Test success retains operation until native down and service destruction`() = ownedTest("success")
    @Test fun `Test receiver failure still waits for native down and service destruction`() = ownedTest("failure")
    @Test fun `Test cancellation still waits for native down and service destruction`() = ownedTest("cancel")
    @Test fun `Test native down timeout reports VPN stop and quarantines admission`() = ownedTest("timeout")
    @Test fun `Test native down failure reports VPN stop and quarantines admission`() = ownedTest("native_failure")

    @Test fun `Test cancelled startup cleanup failure reports VPN stop rather than escaping`() = ownedTest("startup_failure")

    private fun ownedTest(mode: String) {
        val cancelled = mode == "cancel" || mode == "startup_failure"
        val stopFailure = mode in setOf("timeout", "native_failure", "startup_failure")
        holdReconcile.countDown()
        directRejected = true
        probeFailure = mode == "failure"
        NativeBackend.downEntered = CountDownLatch(1)
        NativeBackend.downRelease = CountDownLatch(1)
        NativeBackend.failDown = mode == "native_failure" || mode == "startup_failure"
        NativeBackend.starts = 0
        val serviceController = Robolectric.buildService(OwnedTeardownTest.HeldService::class.java).create()
        NativeBackend.service = serviceController.get()
        val owned = EmbeddedTunnelController.get(app)
        val vpn = EmbeddedConfigStore(app, protector)
        assertTrue(vpn.importConfig("""
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.0.0.2/32
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 10.0.0.0/24
            Endpoint = 192.0.2.1:51820
        """.trimIndent().byteInputStream(), vpn.beginMutation()))
        assertTrue(vpn.setEnabled(true, vpn.beginMutation()))
        EmbeddedTunnelController::class.java.getDeclaredField("configStore").apply { isAccessible = true }.set(owned, vpn)
        EmbeddedTunnelController::class.java.getDeclaredField("backend").apply { isAccessible = true }.set(owned, Shadow.newInstanceOf(com.wireguard.android.backend.GoBackend::class.java))
        assertTrue(store.save("", origin, "a".repeat(32)).saved)
        val controller = open()
        val model = ViewModelProvider(controller.get())[MainViewModel::class.java]
        try {
            if (cancelled) {
                holdReconcile = CountDownLatch(1)
            }
            controller.get().findViewById<Button>(R.id.btn_test).performClick()
            if (cancelled) {
                waitFor { reconcileEntered.count == 0L }
                model.cancelSync()
            }
            waitFor { NativeBackend.downEntered.count == 0L }
            assertEquals(1, NativeBackend.starts)
            assertNotNull(BridgeOperation.shared.state.value)
            assertNotNull(store.loadForSync())
            if (mode == "timeout") {
                waitFor { BridgeLiveStatus.shared.state.value.vpn == "STOP_FAILED" }
            } else {
                NativeBackend.downRelease.countDown()
                if (!stopFailure) {
                    waitFor { !owned.owns(app.getSystemService(ConnectivityManager::class.java).activeNetwork!!) }
                    assertNotNull("service still owns cleanup", BridgeOperation.shared.state.value)
                    assertFalse(EmbeddedVpnLifecycle.isStopped())
                    EmbeddedVpnLifecycle.destroyed(NativeBackend.service)
                }
            }
            if (stopFailure) {
                waitFor { model.uiState.value.settingsFeedback == ArchiveError.VPN_STOP.guidance() }
                assertEquals(ArchiveError.VPN_STOP, BridgeLiveStatus.shared.state.value.reason)
                kotlinx.coroutines.runBlocking {
                    try { BridgeOperation.shared.run("validate_receiver") { fail("must stay quarantined") } }
                    catch (e: ArchiveFailure) { assertEquals(ArchiveError.VPN_STOP, e.reason) }
                }
            } else {
                waitFor { BridgeOperation.shared.state.value == null }
                assertEquals("DISCONNECTED", BridgeLiveStatus.shared.state.value.vpn)
                if (mode == "success") assertEquals(app.getString(R.string.status_test_ok), model.uiState.value.settingsFeedback)
                if (mode == "failure") assertEquals(ArchiveError.AUTHENTICATION.guidance(), model.uiState.value.settingsFeedback)
                if (mode == "cancel") waitFor { model.connectionDiagnostics.text.value.contains(ConnectionDiagnosticEvent.CANCELLED.message) }
            }
            assertTrue(history.list().isEmpty())
            assertTrue(requests.all { it.path in setOf("/archive", "/reconcile") })
        } finally {
            holdReconcile.countDown()
            NativeBackend.failDown = false
            NativeBackend.downRelease.countDown()
            EmbeddedVpnLifecycle.destroyed(NativeBackend.service)
            // Wait for a timed-out native task before retrying teardown.
            val deferred = EmbeddedTunnelController::class.java.getDeclaredField("teardown").apply { isAccessible = true }.get(owned) as? kotlinx.coroutines.Deferred<*>
            kotlinx.coroutines.runBlocking { try { deferred?.join() } catch (_: Exception) {}; owned.stop() }
            controller.pause().stop().destroy()
            serviceController.destroy()
        }
    }

    /** Simulated JNI boundary; resolver, controller, operation and service barrier are production code. */
    @Implements(value = com.wireguard.android.backend.GoBackend::class, isInAndroidSdk = false)
    class NativeBackend {
        @Implementation fun setState(tunnel: com.wireguard.android.backend.Tunnel, state: com.wireguard.android.backend.Tunnel.State, config: com.wireguard.config.Config?): com.wireguard.android.backend.Tunnel.State {
            if (state == com.wireguard.android.backend.Tunnel.State.UP) {
                starts++
                check(EmbeddedVpnLifecycle.created(service))
                val cm = service.getSystemService(ConnectivityManager::class.java)
                val caps = NetworkCapabilities().also { Shadows.shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) }
                NetworkCapabilities::class.java.getDeclaredField("mOwnerUid").apply { isAccessible = true }.setInt(caps, android.os.Process.myUid())
                Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork!!, caps)
            } else {
                downEntered.countDown()
                check(downRelease.await(20, TimeUnit.SECONDS))
                check(!failDown) { "synthetic native failure" }
            }
            tunnel.onStateChange(state)
            return state
        }
        companion object {
            lateinit var service: android.app.Service
            var downEntered = CountDownLatch(1)
            var downRelease = CountDownLatch(1)
            @Volatile var failDown = false
            @Volatile var starts = 0
        }
    }

    class CurrentSmsProvider : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = android.database.MatrixCursor(projection!!).apply {
            if (args == null || args.first().toLong() < 1) addRow(projection.map { when(it) {
                "_id", "date" -> 1L; "body" -> "current-body"; "type" -> 3; "read" -> 0; "status" -> -1; else -> null
            } }.toTypedArray())
        }
        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: android.content.ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
    }
    @Implements(Network::class) class FixtureNetwork : ShadowNetwork() {
        @Implementation fun getAllByName(host: String): Array<InetAddress> = arrayOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)))
    }
    @Implements(Resources::class) class FixtureResources {
        @RealObject lateinit var real: Resources
        @Implementation fun openRawResource(id: Int): InputStream =
            if (id == R.raw.call_log_receiver_ca) certificate.byteInputStream()
            else Shadow.directlyOn(real, Resources::class.java, "openRawResource", ClassParameter.from(Int::class.javaPrimitiveType, id))
        companion object { lateinit var certificate: String }
    }
}
