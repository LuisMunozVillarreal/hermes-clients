package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApprovedVpnUiTest {
    private fun views(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    @Test fun `VPN page has permission action but no fallback toggles or tutorial`() {
        val controller = Robolectric.buildActivity(EmbeddedVpnSettingsActivity::class.java).setup()
        try {
            val visible = views(controller.get().window.decorView).filter { it.visibility == View.VISIBLE }
            assertFalse(visible.filterIsInstance<TextView>().any { it.text.toString() == "How private VPN works" })
            assertFalse(visible.filterIsInstance<MaterialButton>().any { it.id == R.id.vpn_disable_button })
            assertEquals("Grant VPN permission", controller.get().findViewById<MaterialButton>(R.id.vpn_enable_button).text.toString())
        } finally { controller.pause().stop().destroy() }
    }
}
