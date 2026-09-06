package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.WireGuardResolutionGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardResolutionGateTest {
    @Test
    fun `serializes concurrent route resolution`() = runBlocking {
        val gate = WireGuardResolutionGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        val first = launch {
            gate.runExclusive {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = launch {
            gate.runExclusive { secondEntered.complete(Unit) }
        }
        yield()

        assertFalse(secondEntered.isCompleted)
        releaseFirst.complete(Unit)
        joinAll(first, second)
        assertTrue(secondEntered.isCompleted)
    }
}
