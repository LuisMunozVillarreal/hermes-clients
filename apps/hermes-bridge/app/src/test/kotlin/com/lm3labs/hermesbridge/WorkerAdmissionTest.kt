package com.lm3labs.hermesbridge

import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.lm3labs.hermesbridge.archive.BridgeOperation
import com.lm3labs.hermesbridge.worker.CallLogSyncWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class WorkerAdmissionTest {
    @Test fun `busy worker waits instead of reporting successful sync`() = runBlocking {
        val worker = TestListenableWorkerBuilder<CallLogSyncWorker>(ApplicationProvider.getApplicationContext()).build()
        BridgeOperation.shared.run("test-owner") {
            assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        }
    }
}
