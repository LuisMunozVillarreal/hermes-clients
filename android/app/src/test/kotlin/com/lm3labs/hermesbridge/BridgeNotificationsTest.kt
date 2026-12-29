package com.lm3labs.hermesbridge

import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class BridgeNotificationsTest {
    @Test fun `preparation notification hides zero counts and prior phone progress`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        for (phone in listOf(null, RecordProgress(0, 131), RecordProgress(64, 131, previous = true))) {
            alerts.progress("work-id", "PREPARING", progress = phone)
            val extras = manager.activeNotifications.single().notification.extras
            assertEquals("Preparing sync", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertTrue(extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            assertEquals(0, extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        }
        alerts.finish()
    }

    @Test fun `preparation notification counts steps independently of phone progress`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        val phone = RecordProgress(64, 131, previous = true)
        val steps = RecordProgress(2, 5)
        alerts.progress("work-id", "PREPARING", progress = phone, preparation = steps)
        val extras = manager.activeNotifications.single().notification.extras
        assertEquals("Preparing sync · 2 of 5 preparation steps", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertFalse(extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(5, extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(2, extras.getInt(Notification.EXTRA_PROGRESS))

        alerts.progress("work-id", "READING", progress = phone, preparation = steps)
        val reading = manager.activeNotifications.single().notification.extras
        assertEquals(131, reading.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(64, reading.getInt(Notification.EXTRA_PROGRESS))
        assertTrue(reading.getCharSequence(Notification.EXTRA_TEXT).toString().contains(phone.label))
        alerts.finish()
    }

    @Test fun `notification cancels queued work after its coroutine owner is gone`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        try {
            val scheduler = com.lm3labs.hermesbridge.data.SyncScheduler(context)
            scheduler.reconcile(true)
            val wm = androidx.work.WorkManager.getInstance(context)
            val id = wm.getWorkInfosForUniqueWork(com.lm3labs.hermesbridge.data.HOURLY_SYNC_WORK_NAME).get().single().id
            val alerts = BridgeNotifications(context)
            alerts.progress(id.toString(), "RETRY_WAITING")
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.single().notification.actions.single().actionIntent.send()
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (wm.getWorkInfoById(id).get()?.state == androidx.work.WorkInfo.State.ENQUEUED && System.nanoTime() < end) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20)
            }
            assertTrue(wm.getWorkInfoById(id).get()?.state.let { it == null || it == androidx.work.WorkInfo.State.CANCELLED })
        } finally { androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `progress updates cannot retarget an issue tap away from History`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.issue(ArchiveError.LOCAL_STORAGE, false)
        val issue = manager.activeNotifications.single().notification.contentIntent
        alerts.progress("work-id", "READING")
        assertTrue(Shadows.shadowOf(issue).savedIntent.getBooleanExtra("history", false))
        val progress = manager.activeNotifications.single { it.id == BridgeNotifications.PROGRESS_ID }.notification.contentIntent
        assertNotEquals(issue, progress)
        alerts.issue(ArchiveError.AUTHENTICATION, false)
        assertTrue(manager.activeNotifications.any { Shadows.shadowOf(it.notification.contentIntent).savedIntent.component?.className == com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java.name })
        alerts.finish()
    }
    @Test fun `completed periodic occurrence cannot leave a cancel token for the next occurrence`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.progress("recurring-id", "READING")
        val old = manager.activeNotifications.single().notification.actions.single().actionIntent
        alerts.finish()
        alerts.progress("recurring-id", "READING")
        val next = manager.activeNotifications.single().notification.actions.single().actionIntent
        assertNotEquals(old, next)
    }
    @Test fun `a stale cancel notification cannot retarget a newer operation`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.progress("old-id", "READING")
        val oldCancel = manager.activeNotifications.single().notification.actions.single().actionIntent
        alerts.progress("new-id", "READING")
        val newCancel = manager.activeNotifications.single().notification.actions.single().actionIntent
        assertNotEquals(oldCancel, newCancel)
        assertEquals("sync:old-id", Shadows.shadowOf(oldCancel).savedIntent.getStringExtra("operation"))
    }
    @Test fun `partial resolution clears only verified reasons without a success alert`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.issue(ArchiveError.AUTHENTICATION, false)
        alerts.issue(ArchiveError.PROVIDER, false)
        alerts.issue(ArchiveError.RECONCILE_REQUIRED, false)
        alerts.resolved(setOf(ArchiveError.AUTHENTICATION))
        assertEquals(2, manager.activeNotifications.size)
        alerts.resolved(setOf(ArchiveError.PROVIDER))
        assertEquals(1, manager.activeNotifications.size)
        assertTrue(manager.activeNotifications.single().notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("RECONCILE_REQUIRED"))
        alerts.resolved(setOf(ArchiveError.RECONCILE_REQUIRED))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun `route recovery does not dismiss unresolved provider problems`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.issue(ArchiveError.AUTHENTICATION, false)
        alerts.issue(ArchiveError.PROVIDER, false)
        alerts.resolved()
        assertEquals(1, manager.activeNotifications.size)
        assertTrue(manager.activeNotifications.single().notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("Phone data"))
    }

    @Test fun `transient retry is quiet exhaustion updates one issue and success clears`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.issue(ArchiveError.NETWORK, retrying = true)
        assertEquals(0, manager.activeNotifications.size)
        repeat(3) { alerts.issue(ArchiveError.NETWORK, retrying = false) }
        assertEquals(1, manager.activeNotifications.size)
        assertNotNull(manager.activeNotifications.single().notification.contentIntent)
        alerts.resolved()
        assertEquals(0, manager.activeNotifications.size)
    }
    @Test fun `actionable issue alerts immediately and progress has exact cancel without sensitive text`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = BridgeNotifications(context)
        alerts.issue(ArchiveError.AUTHENTICATION, retrying = true)
        assertEquals(1, manager.activeNotifications.size)
        alerts.progress("work-id", "UPLOADING", 12, RecordProgress(12, 87))
        val progress = manager.activeNotifications.single { it.id == BridgeNotifications.PROGRESS_ID }.notification
        assertEquals(87, progress.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX))
        assertEquals(12, progress.extras.getInt(android.app.Notification.EXTRA_PROGRESS))
        assertTrue(progress.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("12 of 87"))
        assertEquals("Cancel", progress.actions.single().title.toString())
        val intent = Shadows.shadowOf(progress.actions.single().actionIntent).savedIntent
        assertEquals("sync:work-id", intent.getStringExtra("operation"))
        assertTrue(progress.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("12"))
        alerts.finish()
        assertEquals(1, manager.activeNotifications.size)
    }
}
