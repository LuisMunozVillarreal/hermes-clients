package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.WG_ACTION_SET_TUNNEL_UP
import com.lm3labs.calllogcompanion.data.WG_PACKAGE
import com.lm3labs.calllogcompanion.data.WG_TUNNEL_EXTRA_KEY
import com.lm3labs.calllogcompanion.data.buildSetTunnelUpIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WireGuardControllerTest {
    @Test
    fun `actual Android intent targets official UP action package and tunnel extra`() {
        val intent = buildSetTunnelUpIntent("my-tunnel")

        assertEquals(WG_ACTION_SET_TUNNEL_UP, intent.action)
        assertEquals(WG_PACKAGE, intent.`package`)
        assertEquals("my-tunnel", intent.getStringExtra(WG_TUNNEL_EXTRA_KEY))
        assertFalse(intent.action.orEmpty().contains("DOWN"))
    }
}
