package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedVpnThemeTest {
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test @Config(qualifiers = "night") fun `system dark mode uses dark surfaces and light text`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val surface = ContextCompat.getColor(context, R.color.surface)
        val text = ContextCompat.getColor(context, R.color.on_surface)
        assertTrue(androidx.core.graphics.ColorUtils.calculateLuminance(surface) < 0.1)
        assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(text, surface) >= 4.5)
    }

    @Test fun `VPN setup applies status and navigation insets without accumulating`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val toolbar = activity.findViewById<View>(R.id.vpn_toolbar)
            val scroll = activity.findViewById<View>(R.id.vpn_scroll)
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, 36, 0, 0))
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, 24)).build()
            repeat(2) { androidx.core.view.ViewCompat.dispatchApplyWindowInsets(activity.findViewById(R.id.vpn_root), insets) }
            assertEquals(36, toolbar.paddingTop)
            assertEquals(24, scroll.paddingBottom)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `create from scratch opens a dedicated editor`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val button = descendants(activity.window.decorView).filterIsInstance<MaterialButton>()
                .singleOrNull { it.text.toString() == "Create from scratch" }
            assertNotNull("A manual tunnel entry must be available beside import", button)
            button!!.performClick()
            assertEquals("com.lm3labs.hermesbridge.vpn.ManualVpnActivity",
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `return from editor refreshes setup status`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.vpn_feedback)
            activity.findViewById<MaterialButton>(R.id.vpn_create_button).performClick()
            val shadow = org.robolectric.Shadows.shadowOf(activity)
            val intent = shadow.nextStartedActivity
            status.text = "old status"
            shadow.receiveResult(intent, android.app.Activity.RESULT_OK, android.content.Intent())
            repeat(200) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (status.text.toString() == activity.getString(R.string.vpn_unavailable)) return@repeat
                Thread.sleep(10)
            }
            assertEquals(activity.getString(R.string.vpn_unavailable), status.text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun `editor return waits for in-flight durable configuration change before reading status`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            kotlinx.coroutines.runBlocking {
                com.lm3labs.hermesbridge.data.bridgeVpnGate.runExclusive {
                    entered.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }.apply { start() }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.vpn_feedback)
            activity.findViewById<MaterialButton>(R.id.vpn_create_button).performClick()
            val shadow = org.robolectric.Shadows.shadowOf(activity)
            val intent = shadow.nextStartedActivity
            status.text = "pending write"
            shadow.receiveResult(intent, android.app.Activity.RESULT_OK, android.content.Intent())
            repeat(30) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals("pending write", status.text.toString())
            release.countDown()
            repeat(200) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (status.text.toString() != "pending write") return@repeat
                Thread.sleep(10)
            }
            assertEquals(activity.getString(R.string.vpn_unavailable), status.text.toString())
        } finally { release.countDown(); writer.join(5000); controller.pause().stop().destroy() }
    }

    @Test fun `VPN setup uses the app toolbar cards palette and action hierarchy`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        val activity = controller.get()
        try {
            val views = descendants(activity.window.decorView)
            val toolbar = views.filterIsInstance<MaterialToolbar>().singleOrNull()
            assertNotNull("VPN setup must share the main screen Material toolbar", toolbar)
            assertEquals(activity.getString(R.string.vpn_settings), toolbar!!.title.toString())
            assertNotNull("Use a navigation arrow, not a full-size Back button", toolbar.navigationIcon)
            assertEquals(activity.getString(R.string.vpn_back), toolbar.navigationContentDescription)
            val cards = views.filterIsInstance<MaterialCardView>()
            assertEquals(3, cards.size)
            assertEquals(ContextCompat.getColor(activity, R.color.primary_container), cards.first().cardBackgroundColor.defaultColor)
            assertTrue(cards.drop(1).all { it.cardBackgroundColor.defaultColor == ContextCompat.getColor(activity, R.color.surface_container) })
            val buttons = views.filterIsInstance<MaterialButton>()
            val enable = buttons.single { it.text.toString() == activity.getString(R.string.vpn_enable) }
            val importButton = buttons.single { it.text.toString() == activity.getString(R.string.vpn_import) }
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, enable.layoutParams.width)
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, enable.layoutParams.height)
            assertEquals(ContextCompat.getColor(activity, R.color.primary), enable.backgroundTintList!!.defaultColor)
            assertTrue("Import is a secondary outlined action", importButton.strokeWidth > 0)
            val status = views.filterIsInstance<TextView>().single { it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE }
            assertEquals(ContextCompat.getColor(activity, R.color.on_primary_container), status.currentTextColor)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(buttons.any { it.text.toString() == activity.getString(R.string.vpn_back) })
        } finally { controller.pause().stop().destroy() }
    }
}
