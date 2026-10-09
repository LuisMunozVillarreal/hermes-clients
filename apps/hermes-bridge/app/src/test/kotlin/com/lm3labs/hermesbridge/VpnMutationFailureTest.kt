package com.lm3labs.hermesbridge

import android.content.DialogInterface
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.*
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NumericAddressShadow::class])
class VpnMutationFailureTest {
    private val config = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.2/32
        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = 10.0.0.0/24
        Endpoint = 192.0.2.1:51820
    """.trimIndent()
    private fun waitFor(check: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
        while (!check() && System.nanoTime() < end) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(check())
    }
    @Test fun `declined delete leaves active owner and both configurations untouched`() = runBlocking {
        deletionFixture { activity, store, receiver ->
            val before = appPrefs(activity)
            BridgeOperation.shared.run("sync:held") {
                activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).performClick()
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals("sync:held", BridgeOperation.shared.state.value)
                assertEquals(before, appPrefs(activity))
                assertNotNull(store.load())
                assertEquals("a".repeat(32), receiver.loadForSync()!!.token)
            }
        }
    }

    @Test fun `confirmed delete waits for owned stop then clears only VPN and survives reopen`() = runBlocking {
        deletionFixture { activity, store, receiver ->
            val held = CompletableDeferred<Unit>()
            val owned = EmbeddedTunnelController.get(activity)
            EmbeddedTunnelController::class.java.getDeclaredField("teardown").apply { isAccessible = true }.set(owned, held)
            try {
                activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).performClick()
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                waitFor { BridgeOperation.shared.state.value == "save_vpn" && BridgeLiveStatus.shared.state.value.vpn == "DISCONNECTING" }
                assertNotNull(store.load())
                assertEquals("save_vpn", BridgeOperation.shared.state.value)
                assertEquals("https://example.com", receiver.loadForSync()!!.baseOrigin)
                held.complete(Unit)
                waitFor { activity.findViewById<TextView>(R.id.vpn_feedback).text.toString() == activity.getString(R.string.vpn_forgotten) }
                waitFor { !activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).isEnabled }
                assertNull(store.load())
                assertFalse(store.isEnabled())
                assertEquals("DISCONNECTED", BridgeLiveStatus.shared.state.value.vpn)
                assertNull(BridgeOperation.shared.state.value)
                assertEquals("a".repeat(32), receiver.loadForSync()!!.token)
                val reopened = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
                try {
                    waitFor { reopened.get().findViewById<TextView>(R.id.vpn_saved_values).text.toString() == "No saved VPN" }
                    assertFalse(reopened.get().findViewById<android.widget.Button>(R.id.vpn_forget_button).isEnabled)
                } finally { reopened.pause().stop().destroy() }
            } finally { held.complete(Unit); owned.stop() }
        }
    }

    private fun appPrefs(context: android.content.Context) = context.getSharedPreferences("embedded_wireguard", 0).all
    private suspend fun deletionFixture(block: suspend (EmbeddedVpnSettingsActivity, EmbeddedConfigStore, SyncConfigStore) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }
        val store = EmbeddedConfigStore(app, protector)
        assertTrue(store.importConfig(config.byteInputStream(), store.beginMutation()))
        val receiver = SyncConfigStore(app, protector)
        assertTrue(receiver.save("", "https://example.com", "a".repeat(32)).saved)
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            EmbeddedVpnSettingsActivity::class.java.getDeclaredField("store\$delegate").apply { isAccessible = true }.set(activity, lazy { store })
            EmbeddedVpnSettingsActivity::class.java.getDeclaredMethod("refreshStatus").apply { isAccessible = true }.invoke(activity)
            waitFor { activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).isEnabled }
            block(activity, store, receiver)
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `invalid import never interrupts active work or requests replacement`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            BridgeOperation.shared.run("sync:held") {
                val uri = android.net.Uri.parse("content://fixture/invalid")
                Shadows.shadowOf(activity.contentResolver).registerInputStream(uri, "not a config".byteInputStream())
                activity.findViewById<android.widget.Button>(R.id.vpn_import_button).performClick()
                val launched = Shadows.shadowOf(activity).nextStartedActivityForResult
                Shadows.shadowOf(activity).receiveResult(launched.intent, android.app.Activity.RESULT_OK, android.content.Intent().setData(uri))
                waitFor { activity.findViewById<TextView>(R.id.vpn_feedback).text.toString() == activity.getString(R.string.vpn_import_failed) }
                assertEquals("sync:held", BridgeOperation.shared.state.value)
                assertTrue(org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing != true)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `import persistence failure retains the old configuration and its failure feedback`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        var fail = false
        val store = EmbeddedConfigStore(app, object : TokenProtector {
            override fun encrypt(token: String): String { check(!fail); return token }
            override fun decrypt(envelope: String) = envelope
        })
        assertTrue(store.importConfig(config.byteInputStream(), store.beginMutation()))
        val before = app.getSharedPreferences("embedded_wireguard", 0).all
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            EmbeddedVpnSettingsActivity::class.java.getDeclaredField("store\$delegate").apply { isAccessible = true }.set(activity, lazy { store })
            val uri = android.net.Uri.parse("content://fixture/import")
            Shadows.shadowOf(activity.contentResolver).registerInputStream(uri, config.replace("10.0.0.2", "10.0.0.3").byteInputStream())
            activity.findViewById<android.widget.Button>(R.id.vpn_import_button).performClick()
            val launched = Shadows.shadowOf(activity).nextStartedActivityForResult
            Shadows.shadowOf(activity).receiveResult(launched.intent, android.app.Activity.RESULT_OK, android.content.Intent().setData(uri))
            waitFor { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            assertEquals(before, app.getSharedPreferences("embedded_wireguard", 0).all)
            fail = true
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            waitFor { activity.findViewById<TextView>(R.id.vpn_feedback).text.toString() == activity.getString(R.string.vpn_import_failed) }
            repeat(20) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertEquals(before, app.getSharedPreferences("embedded_wireguard", 0).all)
            assertEquals(activity.getString(R.string.vpn_import_failed), activity.findViewById<TextView>(R.id.vpn_feedback).text.toString())
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `delete timeout preserves both configurations and retains actionable failure feedback`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }
        val store = EmbeddedConfigStore(app, protector)
        assertTrue(store.importConfig(config.byteInputStream(), store.beginMutation()))
        val receiver = SyncConfigStore(app, protector)
        assertTrue(receiver.save("", "https://example.com", "a".repeat(32)).saved)
        val before = app.getSharedPreferences("embedded_wireguard", 0).all
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        val heldNativeDown = CompletableDeferred<Unit>()
        val owned = EmbeddedTunnelController.get(app)
        val field = EmbeddedTunnelController::class.java.getDeclaredField("teardown").apply { isAccessible = true }
        field.set(owned, heldNativeDown)
        try {
            val activity = controller.get()
            EmbeddedVpnSettingsActivity::class.java.getDeclaredField("store\$delegate").apply { isAccessible = true }.set(activity, lazy { store })
            EmbeddedVpnSettingsActivity::class.java.getDeclaredMethod("refreshStatus").apply { isAccessible = true }.invoke(activity)
            waitFor { activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).isEnabled }
            activity.findViewById<android.widget.Button>(R.id.vpn_forget_button).performClick()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            waitFor { BridgeLiveStatus.shared.state.value.vpn == "STOP_FAILED" }
            repeat(30) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertEquals(before, app.getSharedPreferences("embedded_wireguard", 0).all)
            assertEquals("https://example.com", receiver.loadForSync()!!.baseOrigin)
            assertEquals("The owned connection did not finish stopping. Configuration is unchanged. Retry in VPN settings.", activity.findViewById<TextView>(R.id.vpn_feedback).text.toString())
            runBlocking {
                try { BridgeOperation.shared.run("validate_receiver") { fail("Must remain quarantined") } }
                catch (e: ArchiveFailure) { assertEquals(ArchiveError.VPN_STOP, e.reason) }
            }
        } finally {
            heldNativeDown.complete(Unit)
            runBlocking { owned.stop() }
            controller.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}
