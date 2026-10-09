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
