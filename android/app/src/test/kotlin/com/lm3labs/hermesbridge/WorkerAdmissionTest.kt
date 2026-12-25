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
    @Test fun `busy exhaustion leaves one durable failed attempt without entering the other owner`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val worker = TestListenableWorkerBuilder<CallLogSyncWorker>(context).setRunAttemptCount(2)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(context: android.content.Context, name: String, params: androidx.work.WorkerParameters) =
                    CallLogSyncWorker(context, params, history)
            }).build()
        BridgeOperation.shared.run("test-owner") {
            assertTrue(worker.doWork() is ListenableWorker.Result.Failure)
            assertEquals("test-owner", BridgeOperation.shared.state.value)
        }
        val attempt = history.list().single()
        assertEquals(kotlinx.serialization.json.JsonPrimitive("failed"), attempt["outcome"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("scheduled"), attempt["trigger"])
        assertTrue(history.details(attempt.getValue("id").let { (it as kotlinx.serialization.json.JsonPrimitive).content }).isEmpty())
    }
    @Test fun `sync preflight exports safe failure diagnostics in the shared Test history`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val diagnostics = com.lm3labs.hermesbridge.data.ConnectionDiagnostics.shared
        diagnostics.clear()
        diagnostics.start().finish()
        val worker = TestListenableWorkerBuilder<CallLogSyncWorker>(context)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(context: android.content.Context, name: String, params: androidx.work.WorkerParameters) =
                    CallLogSyncWorker(context, params, history)
            }).build()
        assertTrue(worker.doWork() is ListenableWorker.Result.Failure)
        assertTrue(diagnostics.text.value, diagnostics.text.value.contains("Connection test started"))
        assertTrue(diagnostics.text.value, diagnostics.text.value.contains("Sync started"))
        assertTrue(diagnostics.text.value, diagnostics.text.value.contains("FAILED | count=0 | reason=PROVIDER"))
        assertTrue(diagnostics.text.value, diagnostics.text.value.contains("Sync ended"))
        assertFalse(diagnostics.text.value.contains("Not configured"))
    }
    @Test fun `unreadable saved receiver is a local storage blocker and preserves ciphertext`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        org.robolectric.Shadows.shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.READ_CALL_LOG)
        val prefs = context.getSharedPreferences("calllog_sync", 0)
        prefs.edit().putString("base_origin", "https://example.com").putString("encrypted_token", "unavailable-envelope").commit()
        val before = prefs.all
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val worker = TestListenableWorkerBuilder<CallLogSyncWorker>(context).setWorkerFactory(object : androidx.work.WorkerFactory() {
            override fun createWorker(context: android.content.Context, name: String, params: androidx.work.WorkerParameters) = CallLogSyncWorker(context, params, history)
        }).build()
        assertTrue(worker.doWork() is ListenableWorker.Result.Failure)
        assertEquals(com.lm3labs.hermesbridge.archive.ArchiveError.LOCAL_STORAGE, com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.value.blocker)
        assertEquals(before, prefs.all)
    }

    @Test fun `busy worker waits instead of reporting successful sync`() = runBlocking {
        val worker = TestListenableWorkerBuilder<CallLogSyncWorker>(ApplicationProvider.getApplicationContext()).build()
        BridgeOperation.shared.run("test-owner") {
            assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        }
    }
}
