package com.lm3labs.hermesbridge.data

import android.content.Context
import androidx.lifecycle.asFlow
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

class SyncScheduler(private val context: Context, private val history: com.lm3labs.hermesbridge.archive.AttemptStore = com.lm3labs.hermesbridge.archive.AttemptStore(context)) {
    private val workManager = WorkManager.getInstance(context)

    fun reconcile(prerequisitesSatisfied: Boolean): String = synchronized(scheduleLock) {
        if (com.lm3labs.hermesbridge.archive.BridgeOperation.shared.isMutating) return@synchronized "deferred"
        workManager.cancelUniqueWork(LEGACY_DAILY_SYNC_WORK_NAME).result.get()
        if (prerequisitesSatisfied) {
            scheduleHourly()
            "scheduled"
        } else {
            cancelHourly()
            "cancelled"
        }
    }

    fun scheduleManual(parentAttempt: String? = null, initialDelayMillis: Long = 0): UUID = synchronized(scheduleLock) {
        if (com.lm3labs.hermesbridge.archive.BridgeOperation.shared.isMutating)
            throw com.lm3labs.hermesbridge.archive.ArchiveFailure(com.lm3labs.hermesbridge.archive.ArchiveError.BUSY)
        currentManualWorkId()?.let { cancelManual(it) }
        // CONNECTED can hold work until Android validates public internet access,
        // or stop it during VPN handoff. Let ArchiveSession probe the private route.
        val request = OneTimeWorkRequestBuilder<CallLogSyncWorker>()
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .setInputData(androidx.work.workDataOf("trigger" to if (parentAttempt == null) "manual" else "retry_remaining", "parent_attempt" to parentAttempt))
            .build()
        val attempt = history.queueWork(request.id.toString(), if (parentAttempt == null) "manual" else "retry_remaining",
            SyncConfigStore(context).loadMeta()?.baseOrigin ?: "Not configured", parentAttempt)
        try {
            workManager.enqueueUniqueWork(MANUAL_SYNC_WORK_NAME, ExistingWorkPolicy.REPLACE, request).result.get()
        } catch (e: Exception) {
            history.event(attempt, "FAILED"); history.finish(attempt, "failed")
            throw e
        }
        request.id
    }

    fun currentManualWorkId(): UUID? = workManager
        .getWorkInfosForUniqueWork(MANUAL_SYNC_WORK_NAME)
        .get()
        .firstOrNull { !it.state.isFinished }
        ?.id

    fun workInfo(id: UUID): WorkInfo? = workManager.getWorkInfoById(id).get()

    fun currentHourlyWork(): WorkInfo? = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
        .firstOrNull { !it.state.isFinished && (it.state == WorkInfo.State.RUNNING ||
            // Android also increments the count on system stops. A future job beyond
            // our retry budget isn't an active sync and must not lock out Sync now.
            it.runAttemptCount in 1 until com.lm3labs.hermesbridge.worker.MAX_SYNC_ATTEMPTS ||
            it.nextScheduleTimeMillis <= System.currentTimeMillis()) }


    fun observeWork(id: UUID): Flow<WorkInfo?> = workManager.getWorkInfoByIdLiveData(id).asFlow()

    // IO-only: stop queued admission first, then await this exact owner's cleanup.
    fun cancelManual(id: UUID, expectedAttempt: String? = null) = synchronized(scheduleLock) {
        val hourly = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
            .any { it.id == id && !it.state.isFinished }
        if (expectedAttempt != null) {
            if (!history.stopIfCurrent(id.toString(), expectedAttempt) { workManager.cancelWorkById(id).result.get() }) return@synchronized
        } else workManager.cancelWorkById(id).result.get()
        kotlinx.coroutines.runBlocking {
            com.lm3labs.hermesbridge.archive.BridgeOperation.shared.cancelAndAwait("sync:$id")
        }
        history.cancelWork(id.toString())
        // Cancel this occurrence, not the user's future hourly schedule.
        if (hourly) scheduleHourly()
    }

    fun hasActiveWork(): Boolean = currentManualWorkId() != null || currentHourlyWork() != null ||
        com.lm3labs.hermesbridge.archive.BridgeOperation.shared.state.value != null

    suspend fun <T> mutateConfiguration(name: String, cancelActive: Boolean, block: suspend () -> T): T {
        var resumeHourly = false
        val stopped = mutableListOf<UUID>()
        try {
            return com.lm3labs.hermesbridge.archive.BridgeOperation.shared.mutate(name, cancelActive, {
                synchronized(scheduleLock) {
                    if (!cancelActive && (currentManualWorkId() != null || currentHourlyWork() != null))
                        throw com.lm3labs.hermesbridge.archive.ArchiveFailure(com.lm3labs.hermesbridge.archive.ArchiveError.BUSY)
                    val hourly = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get().filter { !it.state.isFinished }
                    resumeHourly = hourly.isNotEmpty()
                    stopped.addAll(hourly.map { it.id })
                    currentManualWorkId()?.let { stopped.add(it) }
                    stopped.forEach { workManager.cancelWorkById(it).result.get() }
                }
            }) {
                stopped.forEach { history.cancelWork(it.toString()) }
                block()
            }
        } finally {
            // Resume only a future opportunity. No cancelled request can read the new authority.
            if (resumeHourly) synchronized(scheduleLock) { scheduleHourly() }
        }
    }

    companion object { private val scheduleLock = Any() }

    private fun scheduleHourly() {
        // Upgrade older CONNECTED jobs once. Updating on every resume reschedules
        // the job even when nothing changed. Both entry points probe the receiver.
        val current = workManager.getWorkInfosForUniqueWork(HOURLY_SYNC_WORK_NAME).get()
            .firstOrNull { !it.state.isFinished }
        if (current?.constraints?.requiredNetworkType == NetworkType.NOT_REQUIRED) return
        val request = PeriodicWorkRequestBuilder<CallLogSyncWorker>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS)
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
