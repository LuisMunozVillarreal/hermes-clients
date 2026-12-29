package com.lm3labs.hermesbridge.worker

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.*

fun cancellationOutcome(error: CancellationException): String =
    if (error is UserCancelledOperation) "cancelled" else "interrupted"

internal const val MAX_SYNC_ATTEMPTS = 3
fun shouldRetryWorker(runAttemptCount: Int): Boolean = runAttemptCount + 1 < MAX_SYNC_ATTEMPTS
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
                BridgeLiveStatus.shared.problem(e.reason)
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
        val live = BridgeLiveStatus.shared
        var retryArchive: String? = null
        var waiting = false
        try {
            live.beginSync(id.toString(), runAttemptCount > 0)
            diagnostics.stage("CONNECTING")
            alerts.progress(id.toString(), "CONNECTING", progress = live.state.value.progress)
            val categories = buildSet {
                if(granted(android.Manifest.permission.READ_CALL_LOG)) add("calls")
                if(granted(android.Manifest.permission.READ_SMS)) add("sms")
            }
            if(categories.isEmpty()) {
                BridgeLiveStatus.shared.problem(ArchiveError.PROVIDER)
                diagnostics.stage("FAILED", reason = ArchiveError.PROVIDER)
                history.finish(attempt,"failed")
                alerts.issue(ArchiveError.PROVIDER, false)
                return failure(SyncFailure.MISSING_PERMISSION)
            }
            val config = store.loadForSync() ?: run {
                val reason = if (store.loadMeta() != null) ArchiveError.LOCAL_STORAGE else ArchiveError.AUTHENTICATION
                BridgeLiveStatus.shared.problem(reason)
                diagnostics.stage("FAILED", reason = reason)
                history.finish(attempt,"failed")
                alerts.issue(reason, false)
                return failure(if (reason == ArchiveError.LOCAL_STORAGE) SyncFailure.RECEIPT_PERSISTENCE else SyncFailure.MISSING_CONFIG)
            }
            var archiveIncomplete = false
            val result = ArchiveSession(applicationContext).use(config, { setProgress(workDataOf(KEY_SYNC_STAGE to it.name)) }, observeService = true, diagnostic = diagnostics::record) { client ->
                val archive = client.identity()
                live.preparing(null)
                alerts.progress(id.toString(), "PREPARING")
                diagnostics.stage("PREPARING")
                val context = currentCoroutineContext()
                val journal = history.journal(attempt, onPreparing = { processed, total ->
                    context.ensureActive()
                    val preparation = RecordProgress(processed, total)
                    live.preparing(preparation)
                    alerts.progress(id.toString(), "PREPARING", preparation = preparation)
                    // Give UI Automator time to inspect both callbacks of the single-page fixture.
                    // Only the disposable emulator debug APK pauses, never either phone app.
                    if (BuildConfig.DEBUG && BuildConfig.FLAVOR == "emulator" && total == 1) {
                        repeat(50) {
                            context.ensureActive()
                            Thread.sleep(100)
                        }
                    }
                })
                val prior = if (runAttemptCount > 0) history.retryProgress(attempt, archive) else null
                val source = ArchiveProvider(applicationContext).prepare(categories) { current ->
                    val progress = current.afterRetry(prior)
                    retryArchive = archive
                    live.progress(progress)
                    alerts.progress(id.toString(), live.state.value.stage, progress = progress)
                }
                ArchiveEngine(client, source,
                    { stage, count ->
                        BridgeLiveStatus.shared.stage(stage)
                        alerts.progress(id.toString(), stage, count, live.state.value.progress)
                        history.event(attempt,stage,count)
                        if (stage in setOf("CALLS_READ_FAILED", "SMS_READ_FAILED")) alerts.issue(ArchiveError.PROVIDER, false)
                        if (stage in setOf("ARCHIVE_GAP", "UNCERTAIN")) archiveIncomplete = true
                        diagnostics.stage(stage,count)
                        setProgress(workDataOf(KEY_SYNC_STAGE to when(stage) {
                            "READING" -> SyncStage.READING_CALL_LOG.name
                            "UPLOADING" -> SyncStage.UPLOADING.name
                            else -> SyncStage.CHECKING_RECEIVER.name
                        }))
                    }, { records, at -> history.acknowledge(attempt,archive,records,at) }, journal, { skipped -> history.skipped(attempt, skipped) }
                ).sync("$attempt:$runAttemptCount", categories)
            }
            BridgeLiveStatus.shared.problem(null)
            diagnostics.stage("FINISHED", result.confirmed)
            history.finish(attempt,result.outcome,result.completeCategories)
            // Transport and storage recovered even if a category remains incomplete.
            alerts.resolved(setOf(ArchiveError.AUTHENTICATION, ArchiveError.WRONG_ENVIRONMENT, ArchiveError.UNSUPPORTED,
                ArchiveError.NETWORK, ArchiveError.VPN_CONFIG, ArchiveError.VPN_PERMISSION, ArchiveError.VPN_CONFLICT,
                ArchiveError.VPN_START, ArchiveError.VPN_STOP, ArchiveError.LOCAL_STORAGE, ArchiveError.BUSY))
            if (history.categoryProblems().isEmpty()) alerts.resolved(setOf(ArchiveError.PROVIDER))
            else alerts.issue(ArchiveError.PROVIDER, false)
            if (archiveIncomplete) alerts.issue(ArchiveError.RECONCILE_REQUIRED, false)
            else alerts.resolved(setOf(ArchiveError.RECONCILE_REQUIRED))
            return if(result.outcome == "failed" || result.outcome == "partial") failure(SyncFailure.UPLOAD_REJECTED)
                else Result.success()
        } catch(e: CancellationException) {
            diagnostics.stage(if (cancellationOutcome(e) == "cancelled") "CANCELLING" else "INTERRUPTED")
            withContext(NonCancellable) { history.event(attempt, if (cancellationOutcome(e) == "cancelled") "CANCELLING" else "INTERRUPTED"); history.finish(attempt,cancellationOutcome(e)) }
            throw e
        } catch(e: ArchiveFailure) {
            BridgeLiveStatus.shared.problem(e.reason)
            val retry = e.retryable && shouldRetryWorker(runAttemptCount)
            diagnostics.stage(if(retry) "RETRY_WAITING" else "FAILED", reason = e.reason)
            alerts.issue(e.reason, retry)
            BridgeLiveStatus.shared.stage(if(retry) "RETRY_WAITING" else "FAILED")
            history.event(attempt,if(retry) "RETRY_WAITING" else "FAILED")
            if (retry) retryArchive?.let { archive ->
                live.state.value.progress?.let { history.saveRetryProgress(attempt, archive, it) }
            }
            history.finish(attempt,if(retry) "retry_waiting" else "failed")
            waiting = retry
            return if(retry) Result.retry() else failure(if(e.reason == ArchiveError.LOCAL_STORAGE) SyncFailure.RECEIPT_PERSISTENCE else SyncFailure.UPLOAD_REJECTED)
        } finally {
            if (!waiting) live.progress(null)
            diagnostics.finish(); alerts.finish()
        }
    }
    private fun granted(permission: String) = ContextCompat.checkSelfPermission(applicationContext,permission) == PackageManager.PERMISSION_GRANTED
    private fun failure(reason: SyncFailure) = Result.failure(workDataOf(KEY_SYNC_FAILURE to reason.name))
}
