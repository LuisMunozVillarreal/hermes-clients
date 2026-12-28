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
        assertEquals("610aa1254ac2682dfb2894408f870c6b64a703cc1f6c3bff84cc9bec53d1d852", hash)
        val activity = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
        val button = descendants(activity.get().window.decorView).filterIsInstance<Button>().single { it.text.toString() == "Open-source notices" }
        button.performClick()
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        activity.pause().stop().destroy()
    }
}
