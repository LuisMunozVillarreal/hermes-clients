package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.worker.shouldRetryWorker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerRetryPolicyTest {
    @Test
    fun `worker retries only within three total attempts`() {
        assertTrue(shouldRetryWorker(0))
        assertTrue(shouldRetryWorker(1))
        assertFalse(shouldRetryWorker(2))
        assertFalse(shouldRetryWorker(3))
    }
}
