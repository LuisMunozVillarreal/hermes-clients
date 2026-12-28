package com.lm3labs.hermesbridge

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.text.InputType
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.appbar.MaterialToolbar
import com.lm3labs.hermesbridge.vpn.ManualVpnActivity
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NumericAddressShadow::class])
class ManualVpnActivityTest {
    @org.junit.Before fun workManager() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(androidx.test.core.app.ApplicationProvider.getApplicationContext(), androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
    }
    @org.junit.After fun closeWorkManager() { androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase() }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    class TestActivity : ManualVpnActivity() {
        var stops = 0
        var writes = 0
        var ioOnly = true
        var failEncryption = false
        var generateRelease: java.util.concurrent.CountDownLatch? = null
        override fun generatePrivateKey(): String {
            generateRelease?.await(10, java.util.concurrent.TimeUnit.SECONDS)
            return super.generatePrivateKey()
        }
        var encryptEntered: java.util.concurrent.CountDownLatch? = null
        var encryptRelease: java.util.concurrent.CountDownLatch? = null
        val protector = object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String): String {
                writes++
                encryptEntered?.countDown()
                encryptRelease?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                if (failEncryption) error("synthetic secret must not escape")
                ioOnly = ioOnly && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
                return "cipher:" + java.util.Base64.getEncoder().encodeToString(token.toByteArray())
            }
            override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope.removePrefix("cipher:")))
        }
        override fun createScheduler() = com.lm3labs.hermesbridge.data.SyncScheduler(this, com.lm3labs.hermesbridge.archive.AttemptStore(this, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }))
        override fun createStore() = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(this, protector)
        override suspend fun stopOwnedTunnel() { stops++ }
        override fun onCreate(state: Bundle?) { setTheme(R.style.Theme_HermesClients); super.onCreate(state) }
        fun loaded() = createStore().load()
        fun enabled() = createStore().isEnabled()
    }

    private fun populate(activity: ManualVpnActivity) {
        val values = mapOf(
            R.id.vpn_private_key_input to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            R.id.vpn_addresses_input to "10.0.0.2/32, fd00::2/128",
            R.id.vpn_dns_input to "10.0.0.1, example.com",
            R.id.vpn_listen_port_input to "51821",
            R.id.vpn_mtu_input to "1380",
            R.id.vpn_peer_public_key_input to "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
            R.id.vpn_preshared_key_input to "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=",
            R.id.vpn_endpoint_input to "vpn.example.com:51820",
            R.id.vpn_allowed_ips_input to "10.0.0.0/24, fd00::/64",
            R.id.vpn_keepalive_input to "25"
        )
        values.forEach { (id, value) -> activity.findViewById<TextInputEditText>(id).setText(value) }
    }

    private fun draft(activity: ManualVpnActivity) =
        descendants(activity.window.decorView).filterIsInstance<TextInputEditText>()
            .associate { it.id to it.text.toString() }

    @Test fun `queued work needs confirmation before VPN edit and is cancelled before commit`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(app, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val scheduler = com.lm3labs.hermesbridge.data.SyncScheduler(app, history)
        val queued = scheduler.queueManualForTest()
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            populate(activity)
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true || activity.writes > 0 }
            assertEquals("Queued work is active even without a coroutine owner", 0, activity.writes)
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { activity.isFinishing }
            assertEquals(androidx.work.WorkInfo.State.CANCELLED, scheduler.workInfo(queued)?.state)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `save during active operation asks before stopping and awaits cleanup`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val started = java.util.concurrent.CountDownLatch(1)
        val cleaned = java.util.concurrent.atomic.AtomicBoolean(false)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val job = scope.launch {
            com.lm3labs.hermesbridge.archive.BridgeOperation.shared.run("sync") {
                try { started.countDown(); kotlinx.coroutines.awaitCancellation() }
                finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    kotlinx.coroutines.delay(100); cleaned.set(true)
                } }
            }
        }
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val activity = controller.get()
            populate(activity)
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true || activity.writes > 0 }
            assertEquals("Must not write before confirmation", 0, activity.writes)
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            await { activity.isFinishing }
            assertTrue(cleaned.get())
            assertEquals(1, activity.writes)
        } finally { kotlinx.coroutines.runBlocking { job.cancel(); job.join() }; controller.pause().stop().destroy() }
    }

    @Test fun `valid save returns to saved view and preserves consent without starting or double saving`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            populate(activity)
            val entered = draft(activity)
            val copy = activity.findViewById<MaterialButton>(R.id.vpn_copy_public_button)
            await { copy.isEnabled }
            val publicKey = activity.findViewById<TextView>(R.id.vpn_public_preview).text.toString()
            activity.getSharedPreferences("embedded_wireguard", 0).edit().putBoolean("enabled", true).commit()
            val save = activity.findViewById<MaterialButton>(R.id.vpn_save_button)
            save.performClick()
            save.performClick()
            await { activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.toString() == activity.getString(R.string.vpn_manual_saved) }
            val config = activity.loaded()!!
            assertTrue(activity.enabled())
            assertTrue(activity.isFinishing)
            assertEquals(1, activity.stops)
            assertEquals(1, activity.writes)
            assertTrue(activity.ioOnly)
            assertEquals(2, config.`interface`.addresses.size)
            assertEquals(51821, config.`interface`.listenPort.get())
            assertEquals(1380, config.`interface`.mtu.get())
            assertEquals(setOf("example.com"), config.`interface`.dnsSearchDomains)
            assertEquals("10.0.0.1", config.`interface`.dnsServers.single().hostAddress)
            assertEquals(setOf(activity.packageName), config.`interface`.includedApplications)
            val peer = config.peers.single()
            assertEquals("vpn.example.com:51820", peer.endpoint.get().toString())
            assertEquals(2, peer.allowedIps.size)
            assertEquals(25, peer.persistentKeepalive.get())
            assertEquals("AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=", peer.preSharedKey.get().toBase64())
            assertNull(org.robolectric.Shadows.shadowOf(activity).nextStartedActivity)
            val prefs = activity.getSharedPreferences("embedded_wireguard", 0)
            assertEquals(setOf("config", "enabled"), prefs.all.keys)
            assertTrue(prefs.getString("config", "")!!.startsWith("cipher:"))
            assertFalse(prefs.getString("config", "")!!.contains(entered.getValue(R.id.vpn_private_key_input)))
            assertEquals(entered, draft(activity))
            assertTrue(save.isEnabled)
            assertTrue(copy.isEnabled)
            assertEquals(publicKey, activity.findViewById<TextView>(R.id.vpn_public_preview).text.toString())
            copy.performClick()
            assertEquals(publicKey, activity.getSystemService(android.content.ClipboardManager::class.java)
                .primaryClip!!.getItemAt(0).text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `immediate save leaves derived public key available to copy`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            populate(activity)
            // Do not drain the main looper: Save can cancel pending key derivation.
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.toString() == activity.getString(R.string.vpn_manual_saved) }
            val copy = activity.findViewById<MaterialButton>(R.id.vpn_copy_public_button)
            await { copy.isEnabled }
            val expected = activity.loaded()!!.`interface`.keyPair.publicKey.toBase64()
            assertEquals(expected, activity.findViewById<TextView>(R.id.vpn_public_preview).text.toString())
            copy.performClick()
            assertEquals(expected, activity.getSystemService(android.content.ClipboardManager::class.java)
                .primaryClip!!.getItemAt(0).text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `repeat save updates optional fields while recreation retains the editor draft`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            populate(activity)
            val save = activity.findViewById<MaterialButton>(R.id.vpn_save_button)
            save.performClick()
            await { save.isEnabled }
            activity.findViewById<TextInputEditText>(R.id.vpn_mtu_input).setText("1420")
            activity.findViewById<TextInputEditText>(R.id.vpn_dns_input).setText("")
            activity.findViewById<TextInputEditText>(R.id.vpn_preshared_key_input).setText("")
            val updated = draft(activity)
            save.performClick()
            await { save.isEnabled }
            assertEquals(activity.getString(R.string.vpn_manual_saved),
                activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.toString())
            assertEquals(updated, draft(activity))
            assertEquals(2, activity.writes)
            assertEquals(2, activity.stops)
            assertFalse(activity.enabled())
            val saved = activity.loaded()!!
            assertEquals(1420, saved.`interface`.mtu.get())
            assertTrue(saved.`interface`.dnsServers.isEmpty())
            assertTrue(saved.`interface`.dnsSearchDomains.isEmpty())
            assertFalse(saved.peers.single().preSharedKey.isPresent)
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                activity.findViewById<TextInputEditText>(R.id.vpn_private_key_input).inputType and InputType.TYPE_MASK_VARIATION)
            val envelope = activity.getSharedPreferences("embedded_wireguard", 0).getString("config", null)
            controller.recreate()
            val recreated = controller.get()
            assertEquals(updated, draft(recreated))
            assertEquals(envelope, recreated.getSharedPreferences("embedded_wireguard", 0).getString("config", null))
            assertEquals(saved.toWgQuickString(), recreated.loaded()!!.toWgQuickString())
            assertFalse(recreated.enabled())
            await { recreated.findViewById<MaterialButton>(R.id.vpn_copy_public_button).isEnabled }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `invalid input preserves enabled saved configuration and never stops tunnel`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            val prefs = activity.getSharedPreferences("embedded_wireguard", 0)
            prefs.edit().putString("config", "existing-envelope").putBoolean("enabled", true).commit()
            val before = prefs.all
            populate(activity)
            activity.findViewById<TextInputEditText>(R.id.vpn_endpoint_input).setText("vpn.example.com:70000")
            val entered = draft(activity)
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { activity.findViewById<TextInputLayout>(R.id.vpn_endpoint_layout).error != null }
            assertEquals(before, prefs.all)
            assertEquals(0, activity.stops)
            assertEquals(0, activity.writes)
            assertEquals(entered, draft(activity))
            await { activity.findViewById<MaterialButton>(R.id.vpn_copy_public_button).isEnabled }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `superseded save waiting at gate never stops tunnel or overwrites forget`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val locked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val gate = Thread {
            kotlinx.coroutines.runBlocking {
                com.lm3labs.hermesbridge.data.bridgeVpnGate.runExclusive {
                    locked.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }.apply { start() }
        try {
            assertTrue(locked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val activity = controller.get()
            populate(activity)
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            val store = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(activity, activity.protector)
            assertTrue(store.clear(store.beginMutation()))
            release.countDown()
            await { activity.findViewById<MaterialButton>(R.id.vpn_save_button).isEnabled }
            assertNull(activity.loaded())
            assertEquals(0, activity.stops)
            assertEquals(0, activity.writes)
        } finally { release.countDown(); gate.join(5000); controller.pause().stop().destroy() }
    }

    @Test fun `accepted newer forget wins after recreation while old encryption completes`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val old = controller.get()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        old.encryptEntered = entered
        old.encryptRelease = release
        try {
            populate(old)
            old.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { entered.count == 0L }
            controller.recreate()
            val activity = controller.get()
            val store = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(activity, activity.protector)
            assertTrue(store.clear(store.beginMutation()))
            release.countDown()
            kotlinx.coroutines.runBlocking { com.lm3labs.hermesbridge.data.bridgeVpnGate.runExclusive { } }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull(activity.loaded())
            assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", activity.findViewById<TextInputEditText>(R.id.vpn_private_key_input).text.toString())
            assertEquals("", activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.toString())
        } finally { release.countDown(); controller.pause().stop().destroy() }
    }

    @Test fun `encryption failure shows generic feedback and preserves old envelope`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        try {
            val activity = controller.get()
            val prefs = activity.getSharedPreferences("embedded_wireguard", 0)
            prefs.edit().putString("config", "old-envelope").putBoolean("enabled", true).commit()
            val before = prefs.all
            populate(activity)
            val entered = draft(activity)
            activity.failEncryption = true
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.toString() == activity.getString(R.string.vpn_manual_failed) }
            assertEquals(before, prefs.all)
            assertFalse(activity.findViewById<TextView>(R.id.vpn_editor_feedback).text.contains("synthetic secret"))
            assertEquals(entered, draft(activity))
            await { activity.findViewById<MaterialButton>(R.id.vpn_copy_public_button).isEnabled }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `save cancels pending generation so locked fields still match accepted draft`() {
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val activity = controller.get()
            activity.encryptEntered = java.util.concurrent.CountDownLatch(1)
            activity.encryptRelease = release
            populate(activity)
            val original = activity.findViewById<TextInputEditText>(R.id.vpn_private_key_input).text.toString()
            val generateRelease = java.util.concurrent.CountDownLatch(1)
            activity.generateRelease = generateRelease
            activity.findViewById<MaterialButton>(R.id.vpn_generate_button).performClick()
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            generateRelease.countDown()
            await { activity.encryptEntered!!.count == 0L }
            assertEquals(original, activity.findViewById<TextInputEditText>(R.id.vpn_private_key_input).text.toString())
            release.countDown()
            await { activity.findViewById<MaterialButton>(R.id.vpn_save_button).isEnabled }
        } finally { release.countDown(); controller.pause().stop().destroy() }
    }

    @Test fun `editor consumes IME and bottom insets without accumulating`() {
        val controller = Robolectric.buildActivity(ManualVpnActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<View>(R.id.vpn_editor_root)
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, 30, 0, 0))
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, 24))
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, 300)).build()
            repeat(2) { androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, insets) }
            assertEquals(30, activity.findViewById<View>(R.id.vpn_editor_toolbar).paddingTop)
            assertEquals(300, activity.findViewById<View>(R.id.vpn_editor_scroll).paddingBottom)
        } finally { controller.pause().stop().destroy() }
    }

    private fun await(check: () -> Boolean) {
        repeat(200) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for editor feedback", check())
    }

    @Test fun `empty save identifies required fields without changing saved data`() {
        val controller = Robolectric.buildActivity(ManualVpnActivity::class.java).setup()
        try {
            val activity = controller.get()
            val prefs = activity.getSharedPreferences("embedded_wireguard", 0)
            prefs.edit().putString("config", "existing-envelope").putBoolean("enabled", true).commit()
            val before = prefs.all
            activity.findViewById<MaterialButton>(R.id.vpn_save_button).performClick()
            await { activity.findViewById<TextInputLayout>(R.id.vpn_private_key_layout).error != null }
            assertEquals(activity.getString(R.string.vpn_error_private_key), activity.findViewById<TextInputLayout>(R.id.vpn_private_key_layout).error)
            for (id in listOf(R.id.vpn_addresses_layout, R.id.vpn_peer_public_key_layout, R.id.vpn_endpoint_layout, R.id.vpn_allowed_ips_layout))
                assertNotNull(activity.findViewById<TextInputLayout>(id).error)
            assertEquals(before, prefs.all)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `generate derives public key and copies only public key`() {
        val controller = Robolectric.buildActivity(ManualVpnActivity::class.java).setup()
        try {
            val activity = controller.get()
            val privateKey = activity.findViewById<TextInputEditText>(R.id.vpn_private_key_input)
            activity.findViewById<MaterialButton>(R.id.vpn_generate_button).performClick()
            val copy = activity.findViewById<MaterialButton>(R.id.vpn_copy_public_button)
            await { copy.isEnabled }
            val expected = com.wireguard.crypto.KeyPair(com.wireguard.crypto.Key.fromBase64(privateKey.text.toString())).publicKey.toBase64()
            assertEquals(expected, activity.findViewById<TextView>(R.id.vpn_public_preview).text.toString())
            copy.performClick()
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(expected, clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertNotEquals(privateKey.text.toString(), expected)
            privateKey.setText("invalid")
            assertFalse(copy.isEnabled)
            await { activity.findViewById<TextView>(R.id.vpn_public_preview).text.toString() == activity.getString(R.string.vpn_public_key_empty) }
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(sdk = [28, 29, 35], shadows = [NumericAddressShadow::class])
    fun `editor has all manual fields with secure draft lifecycle`() {
        val controller = Robolectric.buildActivity(ManualVpnActivity::class.java).setup()
        try {
            val activity = controller.get()
            val views = descendants(activity.window.decorView)
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals("Create from scratch", views.filterIsInstance<MaterialToolbar>().single().title.toString())
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                assertEquals(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS,
                    activity.findViewById<View>(R.id.vpn_editor_root).importantForContentCapture)
            }
            val fields = views.filterIsInstance<TextInputLayout>()
            assertEquals(listOf("Private key", "Addresses", "DNS servers (optional)", "Listen port (optional)", "MTU (optional)",
                "Peer public key", "Preshared key (optional)", "Endpoint", "Allowed IPs", "Persistent keepalive (optional)"), fields.map { it.hint.toString() })
            for (field in fields) {
                val edit = field.editText!!
                assertFalse(edit.isSaveEnabled)
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, edit.importantForAutofill)
                assertTrue(edit.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
                edit.setText("draft-secret")
            }
            for (index in listOf(0, 6)) assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                fields[index].editText!!.inputType and InputType.TYPE_MASK_VARIATION)
            controller.recreate()
            assertTrue(descendants(controller.get().window.decorView).filterIsInstance<TextInputEditText>().all { it.text.toString() == "draft-secret" })
        } finally { controller.pause().stop().destroy() }
    }
}
