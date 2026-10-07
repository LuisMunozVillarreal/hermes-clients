package com.lm3labs.hermesbridge

import android.content.Intent
import android.widget.Button
import android.view.View
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedSettingsEntryTest {
    @Test fun `settings opens owned VPN setup rather than external app permission`() {
        try { WorkManager.initialize(ApplicationProvider.getApplicationContext(), Configuration.Builder().build()) } catch (_: IllegalStateException) { }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val button = activity.findViewById<Button>(R.id.btn_wireguard_permission)
        assertTrue(button.isEnabled)
        button.performClick()
        val intent: Intent? = shadowOf(activity).nextStartedActivity
        assertNotNull("Owned VPN import and consent screen must open", intent)
        assertEquals("com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity", intent?.component?.className)
        assertEquals(View.GONE, (activity.findViewById<View>(R.id.edit_tunnel_name).parent.parent as View).visibility)
        controller.pause().stop().destroy()
    }
}
