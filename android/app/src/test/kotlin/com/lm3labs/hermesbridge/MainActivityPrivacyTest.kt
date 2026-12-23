package com.lm3labs.hermesbridge

import android.app.Activity
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.lm3labs.hermesbridge.ui.HelpActivity
import com.lm3labs.hermesbridge.ui.PermissionsActivity
import com.lm3labs.hermesbridge.ui.ReceiverActivity
import com.lm3labs.hermesbridge.voice.VoiceActivity
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import com.lm3labs.hermesbridge.vpn.ManualVpnActivity
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityPrivacyTest {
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

    private fun assertScreenshotsAllowed(activity: Activity) {
        assertEquals(
            "${activity.javaClass.simpleName} must allow screenshots",
            0,
            activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE,
        )
    }

    private fun <T : Activity> assertScreenAllowsScreenshots(type: Class<T>) {
        val controller = Robolectric.buildActivity(type).setup()
        try {
            assertScreenshotsAllowed(controller.get())
            controller.recreate()
            assertScreenshotsAllowed(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `Home History and Settings allow screenshots after navigation and recreation`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            for (destination in listOf(R.id.nav_overview, R.id.nav_synced, R.id.nav_settings)) {
                controller.get().findViewById<BottomNavigationView>(R.id.bottom_navigation)
                    .selectedItemId = destination
                assertScreenshotsAllowed(controller.get())
                controller.recreate()
                assertScreenshotsAllowed(controller.get())
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `Receiver allows screenshots`() = assertScreenAllowsScreenshots(ReceiverActivity::class.java)
    @Test fun `Permissions allows screenshots`() = assertScreenAllowsScreenshots(PermissionsActivity::class.java)
    @Test fun `Help allows screenshots`() = assertScreenAllowsScreenshots(HelpActivity::class.java)
    @Test fun `VPN settings allows screenshots`() = assertScreenAllowsScreenshots(EmbeddedVpnSettingsActivity::class.java)
    @Test fun `VPN editor allows screenshots`() = assertScreenAllowsScreenshots(ManualVpnActivity::class.java)
    @Test fun `Live voice allows screenshots`() = assertScreenAllowsScreenshots(VoiceActivity::class.java)
}
