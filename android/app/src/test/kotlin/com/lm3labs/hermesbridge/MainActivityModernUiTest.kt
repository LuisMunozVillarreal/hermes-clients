package com.lm3labs.hermesbridge

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.lm3labs.hermesbridge.archive.BridgeLiveStatus
import com.lm3labs.hermesbridge.archive.BridgeOperation
import com.lm3labs.hermesbridge.archive.RecordProgress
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
        com.lm3labs.hermesbridge.data.ConnectionDiagnostics.shared.clear()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test fun `Home hides phone progress during preparation and restores it for the scan`() = kotlinx.coroutines.runBlocking {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val status = BridgeLiveStatus.shared
        val bar = controller.get().findViewById<LinearProgressIndicator>(R.id.progress_sync)
        val text = controller.get().findViewById<TextView>(R.id.tv_status)
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            BridgeOperation.shared.run("sync:work-id") {
                status.beginSync("work-id", retry = false)
                status.progress(RecordProgress(64, 131, previous = true))
                main.idle()
                assertFalse(bar.isIndeterminate)
                status.stage("PREPARING")
                main.idle()
                assertEquals("Preparing sync", text.text.toString())
                assertTrue(bar.isShown && bar.isIndeterminate)

                status.preparing(RecordProgress(2, 5))
                main.idle()
                assertEquals("Preparing sync\n2 of 5 preparation steps", text.text.toString())
                assertTrue(bar.isShown && !bar.isIndeterminate)
                assertEquals(5, bar.max)
                assertEquals(2, bar.progress)

                status.stage("READING")
                main.idle()
                assertFalse(bar.isIndeterminate)
                assertEquals(131, bar.max)
                assertEquals(64, bar.progress)
                assertTrue(text.text.contains("64 of 131 processed on the previous attempt"))
            }
        } finally {
            status.stage("QUEUED")
            status.progress(null)
            controller.pause().stop().destroy()
        }
    }

    @Test fun `Home opens conversations without receiver setup or phone permissions`() {
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val content = home.get().findViewById<android.view.ViewGroup>(android.R.id.content)
            assertFalse(content.descendants.filterIsInstance<TextView>().any { it.text.toString() == "Basic chat" })
            val full = home.get().findViewById<Button>(R.id.open_workspace)
            assertTrue(full.isShown)
            assertEquals("Conversations", full.text.toString())
            full.performClick()
            val workspace = org.robolectric.Shadows.shadowOf(home.get()).nextStartedActivity
            assertEquals(com.lm3labs.hermesbridge.conversations.WorkspaceActivity::class.java.name,
                workspace.component?.className)
            assertFalse(home.get().packageManager.getActivityInfo(workspace.component!!, 0).exported)
            assertTrue(workspace.flags and android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
            assertTrue(workspace.flags and android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        } finally {
            home.pause().stop().destroy()

        }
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
            val status = com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared
            status.stage("RECONCILING")
            status.progress(com.lm3labs.hermesbridge.archive.RecordProgress(64, 131))
            repeat(50) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            val bar = controller.get().findViewById<LinearProgressIndicator>(R.id.progress_sync)
            assertFalse(bar.isIndeterminate)
            assertEquals(131, bar.max)
            assertEquals(64, bar.progress)
            assertTrue(controller.get().findViewById<TextView>(R.id.tv_status).text.contains("64 of 131"))
            assertTrue(controller.get().findViewById<TextView>(R.id.tv_status).text.contains("Checking saved records"))
            status.progress(null)
            val cancel = controller.get().findViewById<Button>(R.id.btn_cancel_sync)
            assertTrue(cancel.isShown && cancel.isEnabled)
            val nav = controller.get().findViewById<BottomNavigationView>(R.id.bottom_navigation)
            nav.selectedItemId = R.id.nav_synced
            assertTrue(cancel.isShown)
            nav.selectedItemId = R.id.nav_settings
            assertFalse(cancel.isShown)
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
        com.lm3labs.hermesbridge.ui.ReceiverDraft().apply { token = "never-copy-this-token"; origin = "https://never-copy.example" }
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
        androidx.lifecycle.ViewModelProvider(activity)[com.lm3labs.hermesbridge.ui.MainViewModel::class.java].testConnection()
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
    fun `idle Home prioritises setup and hides inactive cancellation`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val about = activity.findViewById<Button>(R.id.btn_about)
        val cancel = activity.findViewById<Button>(R.id.btn_cancel_sync)
        val persistentControls = activity.findViewById<View>(R.id.persistent_sync_controls)
        val navigation = activity.findViewById<BottomNavigationView>(R.id.bottom_navigation)

        assertEquals("About", about.text.toString())
        assertFalse(cancel.isShown)
        assertTrue(activity.findViewById<Button>(R.id.btn_receiver_setup).isShown)
        assertFalse(activity.findViewById<Button>(R.id.btn_sync).isShown)
        activity.findViewById<Button>(R.id.btn_view_synced).performClick()
        assertEquals(R.id.nav_synced, navigation.selectedItemId)
        assertFalse(cancel.isEnabled)
        assertEquals(persistentControls, cancel.parent)

        navigation.selectedItemId = R.id.nav_synced
        assertFalse(cancel.isShown)
        navigation.selectedItemId = R.id.nav_settings
        assertEquals(View.GONE, persistentControls.visibility)

        about.performClick()
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        val installedVersion = formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        assertTrue(dialog.findViewById<android.widget.TextView>(android.R.id.message).text.contains(installedVersion))
    }

    @Test
    fun `sms permission is a separate control from call log permission`() {
        val activity = Robolectric.buildActivity(com.lm3labs.hermesbridge.ui.PermissionsActivity::class.java).setup().get()
        val callLog = activity.findViewById<Button>(R.id.btn_permission)
        val sms = activity.findViewById<Button>(R.id.btn_sms_permission)

        assertEquals("Calls: allow", callLog.text.toString())
        assertEquals("SMS: allow", sms.text.toString())
    }

    @Test
    fun `phone data copy describes archival calls and all SMS including drafts`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val expectedName = when (BuildConfig.FLAVOR) {
            "emulator" -> "Hermes Clients Emulator"
            "sandbox" -> "Hermes Clients Testing"
            else -> "Hermes Clients"
        }
        assertEquals(expectedName, context.getString(R.string.app_name))

        assertEquals(
            "Archive individual calls and all available SMS, including drafts, to your private receiver.",
            context.getString(R.string.overview_subtitle),
        )
        assertTrue(context.getString(R.string.about_message).contains("including drafts"))
        assertEquals("Home",context.getString(R.string.nav_overview))
        assertEquals("History",context.getString(R.string.nav_synced))
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-xhdpi")
    fun `Sunset icon aligns with all three pages and leaves room for the title and About`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<View>(android.R.id.content)
            val bar = activity.findViewById<android.view.ViewGroup>(R.id.top_app_bar)
            val title = bar.descendants.filterIsInstance<TextView>().single { it.text == activity.getString(R.string.app_name) }
            val icon = bar.descendants.filterIsInstance<android.widget.ImageView>().single()
            val about = activity.findViewById<Button>(R.id.btn_about)
            val density = activity.resources.displayMetrics.density
            val nav = activity.findViewById<BottomNavigationView>(R.id.bottom_navigation)
            fun start(view: View) = IntArray(2).also { view.getLocationInWindow(it) }[0]
            for ((tab, page) in listOf(R.id.nav_overview to R.id.page_overview,
                R.id.nav_synced to R.id.page_synced, R.id.nav_settings to R.id.page_settings)) {
                nav.selectedItemId = tab
                root.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1688, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 780, 1688)
                val column = activity.findViewById<android.widget.ScrollView>(page).getChildAt(0) as android.view.ViewGroup
                assertEquals(activity.resources.getResourceEntryName(page), start(column.getChildAt(0)), start(icon))
                assertTrue(icon.isShown && icon.drawable is android.graphics.drawable.AdaptiveIconDrawable)
                assertEquals((28 * density).toInt(), icon.width)
                assertEquals(icon.width, icon.height)
                assertEquals((10 * density).toInt(), start(title) - start(icon) - icon.width)
                assertTrue(about.isShown && start(title) + title.width <= start(about))
            }
        } finally {
            controller.pause().stop().destroy()
        }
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
        val activity = Robolectric.buildActivity(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java).setup().get()
        val feedback = activity.findViewById<TextView>(R.id.tv_settings_feedback)
        assertNotNull(feedback)

        activity.findViewById<Button>(R.id.receiver_edit).performClick()
        activity.findViewById<Button>(R.id.btn_save).performClick()

        assertEquals(
            activity.getString(R.string.status_invalid_origin),
            feedback.text.toString(),
        )
    }

    @Test
    fun `test connection reports feedback inside settings`() {
        val activity = Robolectric.buildActivity(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java).setup().get()
        val feedback = activity.findViewById<TextView>(R.id.tv_settings_feedback)
        assertNotNull(feedback)

        activity.findViewById<Button>(R.id.btn_test).performClick()

        assertEquals(
            activity.getString(R.string.status_testing_connection),
            feedback.text.toString(),
        )
    }
}
