package com.lm3labs.hermesbridge.data

import android.content.Context
import androidx.lifecycle.asFlow
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lm3labs.hermesbridge.worker.CallLogSyncWorker
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import java.util.concurrent.TimeUnit

const val HOURLY_SYNC_WORK_NAME = "call-log-companion-hourly-sync"
const val MANUAL_SYNC_WORK_NAME = "call-log-companion-manual-sync"
private const val LEGACY_DAILY_SYNC_WORK_NAME = "call-log-companion-daily-sync"

class SyncScheduler(context: Context, private val history: com.lm3labs.hermesbridge.archive.AttemptStore = com.lm3labs.hermesbridge.archive.AttemptStore(context)) {
    private val workManager = WorkManager.getInstance(context)
    private val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun reconcile(prerequisitesSatisfied: Boolean): String = synchronized(scheduleLock) {
        workManager.cancelUniqueWork(LEGACY_DAILY_SYNC_WORK_NAME).result.get()
        if (prerequisitesSatisfied) {
            scheduleHourly()
            "scheduled"
        } else {
            cancelHourly()
            "cancelled"
        }
    }

    fun scheduleManual(parentAttempt: String? = null): UUID {
        val request = OneTimeWorkRequestBuilder<CallLogSyncWorker>()
            .setInputData(androidx.work.workDataOf("trigger" to if (parentAttempt == null) "manual" else "retry_remaining", "parent_attempt" to parentAttempt))
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniqueWork(
            MANUAL_SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        ).result.get()
        return request.id
    }

    fun currentManualWorkId(): UUID? = workManager
        .getWorkInfosForUniqueWork(MANUAL_SYNC_WORK_NAME)
        .get()
        .firstOrNull { !it.state.isFinished }
        ?.id

    fun workInfo(id: UUID): WorkInfo? = workManager.getWorkInfoById(id).get()

    fun currentHourlyWork(): WorkInfo? = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
        .firstOrNull { !it.state.isFinished && (it.state == WorkInfo.State.RUNNING || it.runAttemptCount > 0 ||
            it.nextScheduleTimeMillis <= System.currentTimeMillis()) }


    fun observeWork(id: UUID): Flow<WorkInfo?> = workManager.getWorkInfoByIdLiveData(id).asFlow()

    // IO-only: stop queued admission first, then await this exact owner's cleanup.
    fun cancelManual(id: UUID) = synchronized(scheduleLock) {
        val hourly = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
            .any { it.id == id && !it.state.isFinished }
        workManager.cancelWorkById(id).result.get()
        kotlinx.coroutines.runBlocking {
            com.lm3labs.hermesbridge.archive.BridgeOperation.shared.cancelAndAwait("sync:$id")
        }
        history.cancelWork(id.toString())
        // Cancel this occurrence, not the user's future hourly schedule.
        if (hourly) scheduleHourly()
    }

    companion object { private val scheduleLock = Any() }

    private fun scheduleHourly() {
        val request = PeriodicWorkRequestBuilder<CallLogSyncWorker>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(
            HOURLY_SYNC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        ).result.get()
    }

    fun cancelHourly() = synchronized(scheduleLock) {
        workManager.cancelUniqueWork(HOURLY_SYNC_WORK_NAME).result.get()
    }
}
