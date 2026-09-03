package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.worker.shouldRetryWorker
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
