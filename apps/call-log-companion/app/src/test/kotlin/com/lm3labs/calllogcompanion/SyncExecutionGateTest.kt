package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.worker.SyncExecutionGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncExecutionGateTest {
    @Test
    fun `serializes manual and hourly worker bodies`() = runBlocking {
        val gate = SyncExecutionGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        val manual = launch {
            gate.runExclusive {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val hourly = launch {
            gate.runExclusive { secondEntered.complete(Unit) }
        }
        yield()

        assertFalse(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        joinAll(manual, hourly)
        assertTrue(secondEntered.isCompleted)
    }
}
