package com.lm3labs.hermesbridge

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.archive.AttemptStore
import com.lm3labs.hermesbridge.data.TokenProtector
import com.lm3labs.hermesbridge.ui.MainViewModel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class ManualAttemptHistoryTest {
    @Test fun `Home restores queued periodic work and cancels it with the exact ID`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val model = MainViewModel(app)
        val owner = ViewModelStore().apply { put("model", model) }
        fun drain() {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        try {
            repeat(30) { drain() } // Let initial prerequisite reconciliation finish.
            val request = androidx.work.PeriodicWorkRequestBuilder<com.lm3labs.hermesbridge.worker.CallLogSyncWorker>(1, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
            val wm = androidx.work.WorkManager.getInstance(app)
            wm.enqueueUniquePeriodicWork(com.lm3labs.hermesbridge.data.HOURLY_SYNC_WORK_NAME, androidx.work.ExistingPeriodicWorkPolicy.UPDATE, request).result.get()
            repeat(100) { drain() }
            assertTrue("Due automatic work must offer Cancel even before its worker starts", model.uiState.value.manualSyncActive)
            model.cancelSync()
            repeat(100) { drain() }
            assertTrue(wm.getWorkInfoById(request.id).get()?.state.let { it == null || it == androidx.work.WorkInfo.State.CANCELLED })
            val next = wm.getWorkInfosForUniqueWork(com.lm3labs.hermesbridge.data.HOURLY_SYNC_WORK_NAME).get().single { !it.state.isFinished }
            assertEquals(java.util.concurrent.TimeUnit.HOURS.toMillis(1), next.initialDelayMillis)
            assertFalse(model.uiState.value.manualSyncActive)
        } finally { owner.clear(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `manual missing permission preflight has durable failed history`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.deleteDatabase("bridge_history_v2.db")
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = java.util.Base64.getEncoder().encodeToString(token.toByteArray())
            override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope))
        }
        val history = AttemptStore(app, protector)
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val model = MainViewModel(app, history)
        val owner = ViewModelStore().apply { put("model", model) }
        try {
            model.syncNow()
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (history.list().isEmpty() && System.nanoTime() < end) Thread.sleep(10)
            val attempt = AttemptStore(app, protector).list().single()
            assertEquals("failed", attempt.getValue("outcome").jsonPrimitive.content)
            assertEquals("manual", attempt.getValue("trigger").jsonPrimitive.content)
            assertEquals(0, attempt.getValue("calls").jsonPrimitive.int)
            assertTrue(history.details(attempt.getValue("id").jsonPrimitive.content).isEmpty())
            val originalId = attempt.getValue("id").jsonPrimitive.content
            model.syncNow(originalId)
            val retryEnd = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (history.list().size < 2 && System.nanoTime() < retryEnd) Thread.sleep(10)
            val retry = history.list().first()
            assertNotEquals(originalId, retry.getValue("id").jsonPrimitive.content)
            assertEquals("retry_remaining", retry.getValue("trigger").jsonPrimitive.content)
            assertEquals(JsonPrimitive(originalId), retry["parent_attempt"])
            assertEquals(attempt, history.list().last())
        } finally { owner.clear(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
