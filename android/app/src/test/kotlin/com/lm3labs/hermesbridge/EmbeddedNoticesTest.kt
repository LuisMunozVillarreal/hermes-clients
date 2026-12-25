package com.lm3labs.hermesbridge

import android.app.Application
import android.widget.Button
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedNoticesTest {
    @Test fun `complete pinned upstream and native notices are packaged and accessible`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val bytes = app.assets.open("wireguard-notices.txt").use { it.readBytes() }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("4dbaef47adf05dc22c6176c85bb30912c98f40d6acf4e056100ae229e4d6b34e", hash)
        val activity = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
        val button = descendants(activity.get().window.decorView).filterIsInstance<Button>().single { it.text.toString() == "Open-source notices" }
        button.performClick()
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        activity.pause().stop().destroy()
    }
}
