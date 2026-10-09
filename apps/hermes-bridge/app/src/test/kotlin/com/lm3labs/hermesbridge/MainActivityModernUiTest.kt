package com.lm3labs.hermesbridge

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityModernUiTest {
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test fun `Home shows automatic operation and Cancel without a manual work ID`() = kotlinx.coroutines.runBlocking {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            com.lm3labs.hermesbridge.archive.BridgeOperation.shared.run("sync:periodic-id") {
                started.complete(Unit); kotlinx.coroutines.awaitCancellation()
            }
        }
        try {
            started.await()
            repeat(50) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertTrue(controller.get().findViewById<Button>(R.id.btn_cancel_sync).isEnabled)
            assertFalse(controller.get().findViewById<Button>(R.id.btn_sync).isEnabled)
        } finally { job.cancel(); job.join(); controller.pause().stop().destroy() }
    }

    @Test
    fun `diagnostics survive rotation and remain observable after restart`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val model = androidx.lifecycle.ViewModelProvider(activity)[com.lm3labs.hermesbridge.ui.MainViewModel::class.java]
        activity.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId = R.id.nav_settings
        val session = model.connectionDiagnostics.start()
        controller.configurationChange()
        session.record(com.lm3labs.hermesbridge.data.ConnectionDiagnosticEvent.VPN_WAIT, 500)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(model.connectionDiagnostics.text.value, controller.get().findViewById<TextView>(R.id.tv_connection_diagnostics).text.toString())
        controller.pause().stop().destroy()
    }

    @Test
    fun `copy diagnostics copies only history and Clear removes it`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val model = androidx.lifecycle.ViewModelProvider(activity)[com.lm3labs.hermesbridge.ui.MainViewModel::class.java]
        activity.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId = R.id.nav_settings
        val session = model.connectionDiagnostics.start()
        activity.findViewById<android.widget.EditText>(R.id.edit_bearer_token).setText("never-copy-this-token")
        activity.findViewById<android.widget.EditText>(R.id.edit_tunnel_name).setText("never-copy-this-tunnel")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val copyId = activity.resources.getIdentifier("btn_copy_diagnostics", "id", activity.packageName)
        val clearId = activity.resources.getIdentifier("btn_clear_diagnostics", "id", activity.packageName)
        assertTrue("Copy diagnostics control is required", copyId != 0)
        assertTrue("Clear control is required", clearId != 0)
        activity.findViewById<Button>(copyId).performClick()
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(model.connectionDiagnostics.text.value, clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertFalse(clipboard.primaryClip!!.getItemAt(0).text.contains("never-copy"))
        activity.findViewById<Button>(clearId).performClick()
        // A delayed callback from an in-flight operation must not repopulate cleared history.
        session.record(com.lm3labs.hermesbridge.data.ConnectionDiagnosticEvent.VPN_WAIT, 500)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("", model.connectionDiagnostics.text.value)
        assertEquals("No connection diagnostics yet.", activity.findViewById<TextView>(R.id.tv_connection_diagnostics).text.toString())
        assertFalse(activity.findViewById<Button>(copyId).isEnabled)
        controller.pause().stop().destroy()
    }

    @Test
    fun `connection test displays timestamped diagnostics without phone permissions`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId = R.id.nav_settings
        activity.findViewById<Button>(R.id.btn_test).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val text = activity.findViewById<TextView>(R.id.tv_connection_diagnostics).text.toString()
        assertTrue(text, text.contains("Connection test started"))
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!activity.findViewById<TextView>(R.id.tv_connection_diagnostics).text.contains("Saved connection configuration unavailable") && System.nanoTime() < deadline) {
            Thread.sleep(10)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        assertTrue(activity.findViewById<TextView>(R.id.tv_connection_diagnostics).text.contains("Saved connection configuration unavailable"))
        assertTrue(text, Regex("\\d{4}-\\d{2}-\\d{2}T.*Z.*\\+0 ms").containsMatchIn(text))
    }

    @Test
    fun `settings exposes an empty connection diagnostics panel`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId = R.id.nav_settings
        val id = activity.resources.getIdentifier("tv_connection_diagnostics", "id", activity.packageName)
        assertTrue("Settings needs a diagnostics panel", id != 0)
        val panel = activity.findViewById<TextView>(id)
        assertTrue(panel.isShown)
        assertEquals("No connection diagnostics yet.", panel.text.toString())
    }

    @Test
    fun `primary controls are separate from synced data and settings`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val navigation = activity.findViewById<BottomNavigationView>(R.id.bottom_navigation)

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_overview).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_synced).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_settings).visibility)

        navigation.selectedItemId = R.id.nav_synced
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_overview).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_synced).visibility)

        navigation.selectedItemId = R.id.nav_settings
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_settings).visibility)
    }

    @Test
    fun `SMS-only permission enables the local preview`() {
        assertTrue(isPreviewAvailable(hasCallLogPermission = false, hasSmsPermission = true, loading = false))
        assertTrue(isPreviewAvailable(hasCallLogPermission = true, hasSmsPermission = false, loading = false))
        assertFalse(isPreviewAvailable(hasCallLogPermission = false, hasSmsPermission = false, loading = false))
        assertFalse(isPreviewAvailable(hasCallLogPermission = false, hasSmsPermission = true, loading = true))
    }

    @Test
    fun `permission status treats SMS-only access as a valid data source`() {
        assertEquals(
            R.string.status_sms_only,
            permissionStatusResource(
                hasCallLogPermission = false,
                hasSmsPermission = true,
                hasControlPermission = false,
                shouldShowCallRationale = false,
            ),
        )
        assertEquals(
            R.string.status_sms_wireguard,
            permissionStatusResource(
                hasCallLogPermission = false,
                hasSmsPermission = true,
                hasControlPermission = true,
                shouldShowCallRationale = false,
            ),
        )
        assertEquals(
            R.string.permission_call_sms_direct_only,
            permissionStatusResource(
                hasCallLogPermission = true,
                hasSmsPermission = true,
                hasControlPermission = false,
                shouldShowCallRationale = false,
            ),
        )
    }

    @Test
    fun `summary settings shortcut accepts either phone-data permission`() {
        assertFalse(
            shouldOpenAppSettings(
                hasControlPermission = true,
                hasCallLogPermission = false,
                hasSmsPermission = true,
            ),
        )
        assertTrue(
            shouldOpenAppSettings(
                hasControlPermission = false,
                hasCallLogPermission = false,
                hasSmsPermission = true,
            ),
        )
        assertTrue(
            shouldOpenAppSettings(
                hasControlPermission = true,
                hasCallLogPermission = false,
                hasSmsPermission = false,
            ),
        )
    }

    @Test
    fun `sync progress uses a Material linear indicator`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

        assertTrue(activity.findViewById<View>(R.id.progress_sync) is LinearProgressIndicator)
    }

    @Test
    fun `selected page survives activity recreation`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.get().findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId =
            R.id.nav_settings
        val state = Bundle()
        controller.saveInstanceState(state).pause().stop().destroy()

        val recreated = Robolectric.buildActivity(MainActivity::class.java)
            .create(state)
            .start()
            .restoreInstanceState(state)
            .resume()
            .visible()
            .get()

        assertEquals(
            R.id.nav_settings,
            recreated.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId,
        )
        assertEquals(View.VISIBLE, recreated.findViewById<View>(R.id.page_settings).visibility)
    }

    @Test
    fun `an empty restored activity state does not suppress persisted configuration hydration`() {
        assertNull(restoredConfigDraft(Bundle()))

        val savedState = Bundle().apply {
            putString(STATE_DRAFT_TUNNEL_NAME, "Home tunnel")
            putString(STATE_DRAFT_BASE_ORIGIN, "https://gateway")
        }

        assertEquals(
            ConfigDraft("Home tunnel", "https://gateway"),
            restoredConfigDraft(savedState),
        )
    }

    @Test
    fun `about remains discoverable and cancel is hidden only in settings`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val about = activity.findViewById<Button>(R.id.btn_about)
        val cancel = activity.findViewById<Button>(R.id.btn_cancel_sync)
        val persistentControls = activity.findViewById<View>(R.id.persistent_sync_controls)
        val navigation = activity.findViewById<BottomNavigationView>(R.id.bottom_navigation)

        assertEquals("About", about.text.toString())
        assertEquals(View.VISIBLE, cancel.visibility)
        assertFalse(cancel.isEnabled)
        assertEquals(persistentControls, cancel.parent)

        navigation.selectedItemId = R.id.nav_synced
        assertEquals(View.VISIBLE, persistentControls.visibility)
        navigation.selectedItemId = R.id.nav_settings
        assertEquals(View.GONE, persistentControls.visibility)

        about.performClick()
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        val installedVersion = formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        assertTrue(dialog.findViewById<android.widget.TextView>(android.R.id.message).text.contains(installedVersion))
    }

    @Test
    fun `sms permission is a separate control from call log permission`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val callLog = activity.findViewById<Button>(R.id.btn_permission)
        val sms = activity.findViewById<Button>(R.id.btn_sms_permission)

        assertEquals("Allow call log access", callLog.text.toString())
        assertEquals("Allow SMS access", sms.text.toString())
    }

    @Test
    fun `phone data copy describes archival calls and all SMS including drafts`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        assertEquals(if(BuildConfig.BRIDGE_ENVIRONMENT == "sandbox") "Hermes Bridge Testing" else "Hermes Bridge", context.getString(R.string.app_name))
        assertEquals(
            "Archive individual calls and all available SMS, including drafts, to your private receiver.",
            context.getString(R.string.overview_subtitle),
        )
        assertTrue(context.getString(R.string.about_message).contains("including drafts"))
        assertEquals("Home",context.getString(R.string.nav_overview))
        assertEquals("History",context.getString(R.string.nav_synced))
    }

    @Test
    fun `toolbar title is inset below the status bar`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val toolbar = activity.findViewById<View>(R.id.top_app_bar)
        val initialTop = toolbar.paddingTop

        ViewCompat.dispatchApplyWindowInsets(
            toolbar,
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 36, 0, 0))
                .build(),
        )

        assertEquals(initialTop + 36, toolbar.paddingTop)
    }

    @Test
    fun `save configuration reports feedback inside settings`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val feedback = activity.findViewById<TextView>(R.id.tv_settings_feedback)
        assertNotNull(feedback)

        activity.findViewById<Button>(R.id.btn_save).performClick()

        assertEquals(
            activity.getString(R.string.status_invalid_origin),
            feedback.text.toString(),
        )
    }

    @Test
    fun `test connection reports feedback inside settings`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val feedback = activity.findViewById<TextView>(R.id.tv_settings_feedback)
        assertNotNull(feedback)

        activity.findViewById<Button>(R.id.btn_test).performClick()

        assertEquals(
            activity.getString(R.string.status_testing_connection),
            feedback.text.toString(),
        )
    }
}
