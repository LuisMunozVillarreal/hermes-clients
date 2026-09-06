package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.ui.ManualSyncGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualSyncGateTest {
    @Test
    fun `only one manual sync request can start until terminal work is observed`() {
        val gate = ManualSyncGate()

        assertTrue(gate.tryStart())
        assertFalse(gate.tryStart())
        gate.finish()
        assertTrue(gate.tryStart())
    }

    @Test
    fun `cancellation is accepted once and prevents scheduling`() {
        val gate = ManualSyncGate()

        assertTrue(gate.tryStart())
        assertTrue(gate.requestCancel())
        assertTrue(gate.isCancelling())
        assertFalse(gate.requestCancel())
        assertFalse(gate.canSchedule())
    }
}
