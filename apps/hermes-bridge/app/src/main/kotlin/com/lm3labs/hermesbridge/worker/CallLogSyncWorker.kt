package com.lm3labs.hermesbridge.worker

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.*

fun cancellationOutcome(error: CancellationException): String =
    if (error is UserCancelledOperation) "cancelled" else "interrupted"

fun shouldRetryWorker(runAttemptCount: Int): Boolean = runAttemptCount + 1 < 3
fun receiptPersistenceFailure(receiptSaved: Boolean): SyncFailure? = if(receiptSaved) null else SyncFailure.RECEIPT_PERSISTENCE

class CallLogSyncWorker(context: Context, params: WorkerParameters, private val history: AttemptStore) : CoroutineWorker(context,params) {
    constructor(context: Context, params: WorkerParameters) : this(context, params, AttemptStore(context))
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            BridgeOperation.shared.run("sync:$id") { sync() }
        } catch(e: ArchiveFailure) {
            if(e.reason == ArchiveError.BUSY) {
                // Another owner has not proved this attempt's destination/categories complete.
                if (shouldRetryWorker(runAttemptCount)) Result.retry() else {
                    try {
                        val attempt = history.beginWork(id.toString(), inputData.getString("trigger") ?: "scheduled",
                            SyncConfigStore(applicationContext).loadMeta()?.baseOrigin ?: "Not configured", inputData.getString("parent_attempt"))
                        history.event(attempt, "FAILED")
                        history.finish(attempt, "failed")
                        BridgeNotifications(applicationContext).issue(ArchiveError.BUSY, false)
                        failure(SyncFailure.UPLOAD_REJECTED)
                    } catch (_: ArchiveFailure) {
                        BridgeNotifications(applicationContext).issue(ArchiveError.LOCAL_STORAGE, false)
                        failure(SyncFailure.RECEIPT_PERSISTENCE)
                    }
                }
            }
            else {
                BridgeNotifications(applicationContext).issue(e.reason, false)
                Result.failure(workDataOf(KEY_SYNC_FAILURE to SyncFailure.RECEIPT_PERSISTENCE.name))
            }
        }
    }
    private suspend fun sync(): Result {
        val store = SyncConfigStore(applicationContext)
        val attempt = history.beginWork(id.toString(), inputData.getString("trigger") ?: "scheduled", store.loadMeta()?.baseOrigin ?: "Not configured", inputData.getString("parent_attempt"))
        val alerts = BridgeNotifications(applicationContext, attempt)
        val diagnostics = ConnectionDiagnostics.shared.start(sync = true)
        try {
            diagnostics.stage("QUEUED")
            BridgeLiveStatus.shared.stage("QUEUED")
            alerts.progress(id.toString(), "QUEUED")
            val categories = buildSet {
                if(granted(android.Manifest.permission.READ_CALL_LOG)) add("calls")
                if(granted(android.Manifest.permission.READ_SMS)) add("sms")
            }
            if(categories.isEmpty()) {
                diagnostics.stage("FAILED", reason = ArchiveError.PROVIDER)
                history.finish(attempt,"failed")
                alerts.issue(ArchiveError.PROVIDER, false)
                return failure(SyncFailure.MISSING_PERMISSION)
            }
            val config = store.loadForSync() ?: run {
                diagnostics.stage("FAILED", reason = ArchiveError.AUTHENTICATION)
                history.finish(attempt,"failed")
                alerts.issue(ArchiveError.AUTHENTICATION, false)
                return failure(SyncFailure.MISSING_CONFIG)
            }
            val result = ArchiveSession(applicationContext).use(config, { setProgress(workDataOf(KEY_SYNC_STAGE to it.name)) }, observeService = true, diagnostic = diagnostics::record) { client ->
                val archive = client.identity()
                ArchiveEngine(client, ArchiveProvider(applicationContext)::read,
                    { stage, count ->
                        BridgeLiveStatus.shared.stage(stage)
                        alerts.progress(id.toString(), stage, count)
                        history.event(attempt,stage,count)
                        diagnostics.stage(stage,count)
                        setProgress(workDataOf(KEY_SYNC_STAGE to when(stage) {
                            "READING" -> SyncStage.READING_CALL_LOG.name
                            "UPLOADING" -> SyncStage.UPLOADING.name
                            else -> SyncStage.CHECKING_RECEIVER.name
                        }))
                    }, { records, at -> history.acknowledge(attempt,archive,records,at) }, history.journal(attempt), { skipped -> history.skipped(attempt, skipped) }
                ).sync("$attempt:$runAttemptCount", categories)
            }
            diagnostics.stage("FINISHED", result.confirmed)
            history.finish(attempt,result.outcome,result.completeCategories)
            if(result.outcome in setOf("successful", "up_to_date")) alerts.resolved()
            else alerts.issue(ArchiveError.PROVIDER, false)
            return if(result.outcome == "failed" || result.outcome == "partial") failure(SyncFailure.UPLOAD_REJECTED)
                else Result.success()
        } catch(e: CancellationException) {
            diagnostics.stage(if (cancellationOutcome(e) == "cancelled") "CANCELLING" else "INTERRUPTED")
            withContext(NonCancellable) { history.event(attempt, if (cancellationOutcome(e) == "cancelled") "CANCELLING" else "INTERRUPTED"); history.finish(attempt,cancellationOutcome(e)) }
            throw e
        } catch(e: ArchiveFailure) {
            val retry = e.retryable && shouldRetryWorker(runAttemptCount)
            diagnostics.stage(if(retry) "RETRY_WAITING" else "FAILED", reason = e.reason)
            alerts.issue(e.reason, retry)
            BridgeLiveStatus.shared.stage(if(retry) "RETRY_WAITING" else "FAILED")
            history.event(attempt,if(retry) "RETRY_WAITING" else "FAILED")
            history.finish(attempt,if(retry) "retry_waiting" else "failed")
            return if(retry) Result.retry() else failure(if(e.reason == ArchiveError.LOCAL_STORAGE) SyncFailure.RECEIPT_PERSISTENCE else SyncFailure.UPLOAD_REJECTED)
        } finally { diagnostics.finish(); alerts.finish() }
    }
    private fun granted(permission: String) = ContextCompat.checkSelfPermission(applicationContext,permission) == PackageManager.PERMISSION_GRANTED
    private fun failure(reason: SyncFailure) = Result.failure(workDataOf(KEY_SYNC_FAILURE to reason.name))
}
