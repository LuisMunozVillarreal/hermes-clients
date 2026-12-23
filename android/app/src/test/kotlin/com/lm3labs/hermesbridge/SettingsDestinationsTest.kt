package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class SettingsDestinationsTest {
    private fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    @Test fun `Home setup actions open the relevant destination and VPN appears only for a route blocker`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val live = com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared
        try {
            val activity = controller.get()
            fun buttons() = descendants(activity.findViewById(R.id.page_overview)).filterIsInstance<android.widget.Button>()
            val receiver = buttons().firstOrNull { it.text.toString() == "Set up receiver" }
            assertNotNull("Home receiver blocker needs a direct action", receiver)
            receiver!!.performClick()
            assertEquals(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java.name, org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
            assertTrue(buttons().any { it.text.contains("Contacts optional") })
            val vpn = buttons().single { it.text.toString() == "Fix VPN setup" }
            assertEquals(View.GONE, vpn.visibility)
            live.checked(live.checking(), com.lm3labs.hermesbridge.archive.ArchiveError.VPN_PERMISSION)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, vpn.visibility)
            vpn.performClick()
            assertEquals(com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java.name, org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
            live.invalidate()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.GONE, vpn.visibility)
        } finally { live.invalidate(); controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
    @Test fun `setup copy never requires notifications or a removed VPN enable toggle`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(context.getString(R.string.status_test_wireguard_permission).contains("notification permission"))
        assertFalse(context.getString(R.string.status_sync_tunnel_missing).contains("enable"))
        assertTrue(context.getString(R.string.diagnostics_privacy).contains("Sync and Test"))
        assertTrue(context.getString(R.string.diagnostics_privacy).contains("process"))
    }
    @Test fun `saved Receiver observes service status separately with timestamp and invalidation`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java).setup()
        val live = com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared
        try {
            fun text() = descendants(controller.get().window.decorView).filterIsInstance<TextView>().joinToString("\n") { it.text }
            live.checked(live.checking(), null, 1000L)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(text(), text().contains("Service: reachable at 1970-01-01T00:00:01Z"))
            live.invalidate()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(text(), text().contains("Service: not checked"))
            assertFalse(text().contains("Service: reachable"))
        } finally { live.invalidate(); controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
    @Test fun `main destinations contain no hidden receiver forms or local preview`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(descendants(activity.findViewById(R.id.page_settings)).none { it is android.widget.EditText })
            assertTrue(descendants(activity.findViewById(R.id.page_synced)).filterIsInstance<TextView>().none {
                it.text.toString().contains("Local preview", true)
            })
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
    @Test fun `receiver Test diagnostics are available from Home settings after returning`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val receiver = Robolectric.buildActivity(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java).setup()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val receiverModel = androidx.lifecycle.ViewModelProvider(receiver.get())[com.lm3labs.hermesbridge.ui.MainViewModel::class.java]
            val homeModel = androidx.lifecycle.ViewModelProvider(home.get())[com.lm3labs.hermesbridge.ui.MainViewModel::class.java]
            receiverModel.connectionDiagnostics.clear()
            receiverModel.connectionDiagnostics.start().finish()
            assertEquals(receiverModel.connectionDiagnostics.text.value, homeModel.connectionDiagnostics.text.value)
        } finally { receiver.pause().stop().destroy(); home.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
    @Test fun `settings links to separate receiver permissions VPN and help destinations`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val views = descendants(activity.findViewById(R.id.page_settings)).filterIsInstance<TextView>()
            val button = views.singleOrNull { it.text.toString() == "Receiver" && it is android.widget.Button }
            assertNotNull(button)
            button!!.performClick()
            assertEquals("com.lm3labs.hermesbridge.ui.ReceiverActivity", org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
            views.single { it is android.widget.Button && it.text.toString() == "Talk to Hermes" }.performClick()
            assertEquals("com.lm3labs.hermesbridge.talk.TalkSettingsActivity", org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
