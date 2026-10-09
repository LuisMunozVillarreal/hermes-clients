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
        scheduler = SyncScheduler(context, com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        }))
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test fun `stale occurrence cannot cancel a new attempt using the same periodic UUID`() {
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val scheduler = SyncScheduler(context, history)
        scheduler.reconcile(true)
        val id = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single().id
        val old = history.beginWork(id.toString(), "scheduled", "https://example.com")
        history.finish(old, "up_to_date")
        val current = history.beginWork(id.toString(), "scheduled", "https://example.com")
        scheduler.cancelManual(id, old)
        assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(id).get()!!.state)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("running"), history.list().first()["outcome"])
        scheduler.cancelManual(id, current)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("cancelled"), history.list().first()["outcome"])
    }

    @Test fun `cancel before manual worker starts retains its trigger destination and retry parent`() {
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val scheduler = SyncScheduler(context, history)
        val id = scheduler.scheduleManual("previous-attempt")
        scheduler.cancelManual(id)
        val attempt = history.list().single()
        assertEquals(kotlinx.serialization.json.JsonPrimitive("cancelled"), attempt["outcome"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("retry_remaining"), attempt["trigger"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("previous-attempt"), attempt["parent_attempt"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("Not configured"), attempt["destination"])
    }

    @Test fun `replacing queued manual work closes the previous durable attempt`() {
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val scheduler = SyncScheduler(context, history)
        scheduler.scheduleManual()
        scheduler.scheduleManual()
        assertEquals(2, history.list().size)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("cancelled"), history.list().last()["outcome"])
    }
    @Test fun `cancel periodic retry stops exact work and defers the next hourly attempt`() {
        scheduler.reconcile(true)
        val old = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single()
        scheduler.cancelManual(old.id)
        val work = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
        // WorkManager may prune the cancelled predecessor when replacing unique work.
        assertTrue(workManager.getWorkInfoById(old.id).get()?.state.let { it == null || it == WorkInfo.State.CANCELLED })
        val next = work.single { !it.state.isFinished }
        assertTrue(next.id != old.id)
        assertEquals(java.util.concurrent.TimeUnit.HOURS.toMillis(1), next.initialDelayMillis)
        scheduler.cancelManual(old.id)
        assertEquals(next.id, workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single { !it.state.isFinished }.id)
    }

    @Test fun `cancel retry waiting records user cancellation without losing confirmed deltas`() {
        val history = com.lm3labs.hermesbridge.archive.AttemptStore(context, object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val scheduler = SyncScheduler(context, history)
        scheduler.reconcile(true)
        val id = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single().id
        val attempt = history.beginWork(id.toString(), "scheduled", "https://example.com")
        val record = com.lm3labs.hermesbridge.archive.ArchiveRecord.sms("phone:sms:1", 1, null, null, "draft", 3, false, -1)
        history.acknowledge(attempt, "archive", listOf(record), "2026-01-01T00:00:00Z")
        history.finish(attempt, "retry_waiting")
        scheduler.cancelManual(id)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("cancelled"), history.list().single()["outcome"])
        assertEquals(1, history.details(attempt).size)
        scheduler.cancelManual(id)
        assertEquals(1, history.list().size)
    }

    @Test fun `retry waiting periodic work remains cancellable before its backoff expires`() {
        scheduler.reconcile(true)
        val id = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().single().id
        assertEquals(null, scheduler.currentHourlyWork())
        // Room is a WorkManager runtime dependency, not this module's compile API.
        val database = workManager.javaClass.getMethod("getWorkDatabase").invoke(workManager)
        val dao = database.javaClass.getMethod("workSpecDao").invoke(database)
        dao.javaClass.getMethod("incrementWorkSpecRunAttemptCount", String::class.java).invoke(dao, id.toString())
        assertEquals(id, scheduler.currentHourlyWork()?.id)
        assertEquals(1, scheduler.currentHourlyWork()?.runAttemptCount)
        scheduler.cancelManual(id)
        assertEquals(null, scheduler.currentHourlyWork())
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
