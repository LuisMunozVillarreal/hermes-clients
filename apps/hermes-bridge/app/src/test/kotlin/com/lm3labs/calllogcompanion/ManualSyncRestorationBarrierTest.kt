package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.ui.ManualSyncRestorationBarrier
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualSyncRestorationBarrierTest {
    @Test
    fun `new sync admission waits until startup restoration completes`() = runTest {
        val barrier = ManualSyncRestorationBarrier()
        var admitted = false
        val admission = async(start = CoroutineStart.UNDISPATCHED) {
            admitted = barrier.awaitRestored()
        }

        assertFalse(admitted)

        barrier.complete(admissionAllowed = true)
        admission.await()
        assertTrue(admitted)
    }

    @Test
    fun `failed ownership resolution keeps new sync admission blocked`() = runTest {
        val barrier = ManualSyncRestorationBarrier()
        barrier.complete(admissionAllowed = false)

        assertFalse(barrier.awaitRestored())
    }
}
