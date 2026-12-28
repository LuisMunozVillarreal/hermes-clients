package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import org.junit.Assert.*
import org.junit.Test

class BridgeLiveStatusTest {
    @Test fun `retry labels previous progress until the new scan catches up`() {
        val prior = RecordProgress(320, 600)
        val restored = RecordProgress(0, 600).afterRetry(prior)
        assertEquals(320, restored.processed)
        assertTrue(restored.label.contains("previous attempt"))
        assertEquals(RecordProgress(384, 600), RecordProgress(384, 600).afterRetry(prior))
        assertEquals(RecordProgress(0, 60), RecordProgress(0, 60).afterRetry(prior))
    }

    @Test fun `network invalidation rejects an old check and retains distinct tunnel state`() {
        val status = BridgeLiveStatus()
        status.vpn("CONNECTED")
        val check = status.checking()
        status.invalidate()
        status.checked(check, null, 1000)
        assertEquals("NOT_CHECKED", status.state.value.service)
        assertEquals("CONNECTED", status.state.value.vpn)
        val next = status.checking()
        status.checked(next, null, 2000)
        assertEquals("REACHABLE", status.state.value.service)
        assertEquals(2000L, status.state.value.checkedAt)
        status.vpn("DISCONNECTED")
        assertEquals("NOT_CHECKED", status.state.value.service)
    }
}
