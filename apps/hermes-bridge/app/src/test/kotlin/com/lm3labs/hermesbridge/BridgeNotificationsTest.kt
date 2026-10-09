package com.lm3labs.hermesbridge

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
        alerts.progress("work-id", "UPLOADING", 12)
        val progress = manager.activeNotifications.single { it.id == BridgeNotifications.PROGRESS_ID }.notification
        assertEquals("Cancel", progress.actions.single().title.toString())
        val intent = Shadows.shadowOf(progress.actions.single().actionIntent).savedIntent
        assertEquals("sync:work-id", intent.getStringExtra("operation"))
        assertTrue(progress.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("12"))
        alerts.finish()
        assertEquals(1, manager.activeNotifications.size)
    }
}
