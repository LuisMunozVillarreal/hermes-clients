package com.lm3labs.hermesbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.data.HOURLY_SYNC_WORK_NAME
import com.lm3labs.hermesbridge.data.SyncScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncSchedulerTest {
    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var scheduler: SyncScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val configuration = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        workManager = WorkManager.getInstance(context)
        scheduler = SyncScheduler(context)
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test fun `new periodic work is delayed so saving never uploads immediately`() {
        scheduler.reconcile(true)
        val info = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single()
        assertEquals(java.util.concurrent.TimeUnit.HOURS.toMillis(1), info.initialDelayMillis)
    }

    @Test
    fun `reconcile schedules and cancels one unique hourly worker`() {
        assertEquals("scheduled", scheduler.reconcile(true))
        val scheduled = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
        assertEquals(1, scheduled.size)
        assertEquals(WorkInfo.State.ENQUEUED, scheduled.single().state)

        assertEquals("cancelled", scheduler.reconcile(false))
        val cancelled = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
        assertTrue(cancelled.all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `manual sync replaces previous work and returns the observable request ID`() {
        val first = scheduler.scheduleManual()
        val second = scheduler.scheduleManual()
        assertTrue(first != second)
        assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(second).get()!!.state)
        assertEquals(second, scheduler.currentManualWorkId())
    }

    @Test
    fun `cancel manual sync cancels only the captured request and clears its ID`() {
        val first = scheduler.scheduleManual()
        val second = scheduler.scheduleManual()

        scheduler.cancelManual(first)

        assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(second).get()!!.state)
        assertEquals(second, scheduler.currentManualWorkId())

        scheduler.cancelManual(second)
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(second).get()!!.state)
        assertEquals(null, scheduler.currentManualWorkId())
    }
}
