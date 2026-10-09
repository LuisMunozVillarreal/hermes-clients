package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BridgeOperationTest {
    @Test fun `system interruption and explicit cancellation are distinct`() = runTest {
        val operation = BridgeOperation()
        suspend fun outcome(user: Boolean): String {
            val started = CompletableDeferred<Unit>()
            val result = CompletableDeferred<String>()
            val worker = launch {
                try { operation.run("sync") { started.complete(Unit); awaitCancellation() } }
                catch (e: CancellationException) { result.complete(com.lm3labs.hermesbridge.worker.cancellationOutcome(e)) }
            }
            started.await()
            if(user) operation.cancelAndAwait() else worker.cancelAndJoin()
            return result.await()
        }
        assertEquals("cancelled", outcome(true))
        assertEquals("interrupted", outcome(false))
    }

    @Test fun `failed native stop blocks receiver mutation and new sync`() = runTest {
        val shared = BridgeOperation.shared
        BridgeLiveStatus.shared.vpn("STOP_FAILED")
        try {
            for (name in listOf("validate_receiver", "sync:new")) {
                var entered = false
                try { shared.run(name) { entered = true } } catch (_: ArchiveFailure) { }
                assertFalse("Teardown failure must quarantine new authority", entered)
            }
        } finally { BridgeLiveStatus.shared.vpn("DISCONNECTED") }
    }
    @Test fun `duplicate admission fails and cancellation awaits cleanup`() = runTest {
        val operation = BridgeOperation()
        val started = CompletableDeferred<Unit>()
        var stopped = false
        val worker = launch {
            operation.run("sync") {
                try { started.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { delay(100); stopped = true } }
            }
        }
        started.await()
        try { operation.run("test") {}; fail("duplicate admitted") } catch(e: ArchiveFailure) { assertEquals(ArchiveError.BUSY,e.reason) }
        operation.cancelAndAwait()
        assertTrue(stopped)
        worker.join()
        operation.run("save") {}
    }
}
