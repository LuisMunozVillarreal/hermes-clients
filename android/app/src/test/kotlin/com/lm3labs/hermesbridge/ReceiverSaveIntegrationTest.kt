package com.lm3labs.hermesbridge

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.lifecycle.ViewModelStore
import com.lm3labs.hermesbridge.data.*
import com.lm3labs.hermesbridge.ui.MainViewModel
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import android.net.ConnectivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceiverSaveIntegrationTest {
    @Test fun `confirmed candidate failure cancels queued old work and defers periodic admission`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(app, protector)
        val store = SyncConfigStore(app, protector)
        assertTrue(store.save("", "https://old.example", "a".repeat(32)).saved)
        val model = MainViewModel(app, history)
        MainViewModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(model, store)
        val owner = ViewModelStore().apply { put("model", model) }
        val scheduler = SyncScheduler(app, history)
        try {
            val ready = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!model.uiState.value.configLoaded && System.nanoTime() < ready) Thread.sleep(10)
            val queued = scheduler.queueManualForTest()
            scheduler.reconcile(true)
            val wm = androidx.work.WorkManager.getInstance(app)
            val hourly = wm.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single().id
            model.saveConfig("", "https://candidate.example", "b".repeat(32), cancelActive = true)
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (model.uiState.value.settingsFeedback == app.getString(R.string.status_saving_configuration) && System.nanoTime() < end) Thread.sleep(10)
            assertEquals("https://old.example", store.loadForSync()!!.baseOrigin)
            assertEquals(androidx.work.WorkInfo.State.CANCELLED, wm.getWorkInfoById(queued).get()?.state)
            assertTrue(wm.getWorkInfoById(hourly).get()?.state.let { it == null || it == androidx.work.WorkInfo.State.CANCELLED })
            assertEquals(kotlinx.serialization.json.JsonPrimitive("cancelled"), history.list().single()["outcome"])
            val next = wm.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single { !it.state.isFinished }
            assertEquals(java.util.concurrent.TimeUnit.HOURS.toMillis(1), next.initialDelayMillis)
        } finally { owner.clear(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `invalid candidate token does not interrupt queued work`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(app, protector)
        val model = MainViewModel(app, history)
        val owner = ViewModelStore().apply { put("model", model) }
        try {
            val scheduler = SyncScheduler(app, history)
            val id = scheduler.queueManualForTest()
            model.saveConfig("", "https://candidate.example", "invalid", cancelActive = true)
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (model.uiState.value.settingsFeedback == app.getString(R.string.status_saving_configuration) && System.nanoTime() < end) Thread.sleep(10)
            assertEquals(androidx.work.WorkInfo.State.ENQUEUED, scheduler.workInfo(id)?.state)
        } finally { owner.clear(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `candidate must validate remotely before replacing committed receiver`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val store = SyncConfigStore(app, object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        assertTrue(store.save("", "https://old.example", "a".repeat(32)).saved)
        val model = MainViewModel(app)
        MainViewModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(model, store)
        val owner = ViewModelStore().apply { put("model", model) }
        try {
            model.saveConfig("", "https://candidate.example", "b".repeat(32))
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4)
            while (model.uiState.value.settingsFeedback == app.getString(R.string.status_saving_configuration) && System.nanoTime() < end) Thread.sleep(10)
            assertEquals("https://old.example", store.loadForSync()!!.baseOrigin)
            assertEquals("a".repeat(32), store.loadForSync()!!.token)
            assertEquals(0, model.uiState.value.savedConfigRevision)
        } finally { owner.clear(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
