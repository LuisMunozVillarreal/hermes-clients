package com.lm3labs.calllogcompanion.worker

import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lm3labs.calllogcompanion.data.CallLogReadResult
import com.lm3labs.calllogcompanion.data.CallLogRepository
import com.lm3labs.calllogcompanion.data.KEY_SYNC_FAILURE
import com.lm3labs.calllogcompanion.data.KEY_SYNC_STAGE
import com.lm3labs.calllogcompanion.data.LastSyncReceiptStore
import com.lm3labs.calllogcompanion.data.NetworkOutcome
import com.lm3labs.calllogcompanion.data.NetworkPrivateDns
import com.lm3labs.calllogcompanion.data.SmsReadResult
import com.lm3labs.calllogcompanion.data.SmsRepository
import com.lm3labs.calllogcompanion.data.SyncClient
import com.lm3labs.calllogcompanion.data.SyncConfig
import com.lm3labs.calllogcompanion.data.SyncConfigStore
import com.lm3labs.calllogcompanion.data.SyncFailure
import com.lm3labs.calllogcompanion.data.SyncStage
import com.lm3labs.calllogcompanion.data.WireGuardNetworkResolver
import com.lm3labs.calllogcompanion.data.WireGuardNetworkResult
import com.lm3labs.calllogcompanion.data.buildReceiverTlsConfig
import com.lm3labs.calllogcompanion.data.buildUploadPayloadJson
import com.lm3labs.calllogcompanion.data.indicatesReachableReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MAX_HEALTH_PROBES = 3
private const val MAX_WORKER_ATTEMPTS = 3
private const val PERMISSION_READ_CALL_LOG = android.Manifest.permission.READ_CALL_LOG
private const val PERMISSION_READ_SMS = android.Manifest.permission.READ_SMS

fun shouldRetryWorker(runAttemptCount: Int): Boolean =
    runAttemptCount + 1 < MAX_WORKER_ATTEMPTS

fun receiptPersistenceFailure(receiptSaved: Boolean): SyncFailure? =
    if (receiptSaved) null else SyncFailure.RECEIPT_PERSISTENCE

class CallLogSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val store = SyncConfigStore(context)
    private val repository = CallLogRepository(context)
    private val smsRepository = SmsRepository(context)
    private val wireGuardNetworkResolver = WireGuardNetworkResolver(context)
    private val receiverTls = buildReceiverTlsConfig(context)
    private val lastSyncReceiptStore = LastSyncReceiptStore(context)

    override suspend fun doWork(): Result = executionGate.runExclusive {
        withContext(Dispatchers.IO) {
        val hasCallLog = hasCallLogPermission()
        val hasSms = hasSmsPermission()
        if (!hasCallLog && !hasSms) return@withContext fail(SyncFailure.MISSING_PERMISSION)
        val config = store.loadForSync() ?: return@withContext fail(SyncFailure.MISSING_CONFIG)
        val selectedNetwork = when (
            val result = wireGuardNetworkResolver.resolve(
                tunnelName = config.tunnelName,
                directNetworkAccepted = { network ->
                    indicatesReachableReceiver(createClient(config, network).checkHealth())
                },
                onStage = ::publishStage,
            )
        ) {
            is WireGuardNetworkResult.Ready -> result.network
            WireGuardNetworkResult.MissingPackage -> return@withContext fail(SyncFailure.WIREGUARD_MISSING)
            WireGuardNetworkResult.PermissionMissing -> return@withContext fail(SyncFailure.WIREGUARD_PERMISSION)
            WireGuardNetworkResult.TunnelNameMissing -> return@withContext fail(
                SyncFailure.WIREGUARD_TUNNEL_MISSING,
            )
            WireGuardNetworkResult.ActiveVpnNotVerified -> return@withContext fail(
                SyncFailure.ACTIVE_VPN_UNVERIFIED,
            )
            WireGuardNetworkResult.ActivationFailed -> return@withContext fail(
                SyncFailure.WIREGUARD_ACTIVATION,
            )
            WireGuardNetworkResult.TimedOut -> return@withContext retryOrFail(
                SyncFailure.WIREGUARD_TIMEOUT,
            )
            WireGuardNetworkResult.PersistenceFailed -> return@withContext fail(
                SyncFailure.WIREGUARD_PERSISTENCE,
            )
        }

        val summaries = if (hasCallLog) {
            publishStage(SyncStage.READING_CALL_LOG)
            when (val readResult = repository.readCallSummary()) {
                is CallLogReadResult.Success -> readResult.summaries
                CallLogReadResult.Unavailable -> return@withContext retryOrFail(
                    SyncFailure.CALL_LOG_UNAVAILABLE,
                )
            }
        } else {
            null
        }

        val messages = if (hasSms) {
            publishStage(SyncStage.READING_SMS)
            when (val readResult = smsRepository.readRecentMessages()) {
                is SmsReadResult.Success -> readResult.messages
                SmsReadResult.Unavailable -> return@withContext retryOrFail(
                    SyncFailure.SMS_UNAVAILABLE,
                )
            }
        } else {
            null
        }

        val client = createClient(config, selectedNetwork)
        val payload = buildUploadPayloadJson(summaries, messages)
        publishStage(SyncStage.CHECKING_RECEIVER)
        return@withContext when (runHealthWithRetry(client)) {
            is NetworkOutcome.Success -> {
                publishStage(SyncStage.UPLOADING)
                when (val outcome = client.upload(payload)) {
                    is NetworkOutcome.Success -> {
                        receiptPersistenceFailure(lastSyncReceiptStore.saveSuccessfulPayload(payload))
                            ?.let(::fail)
                            ?: Result.success()
                    }
                    is NetworkOutcome.Retryable -> retryOrFail(SyncFailure.RECEIVER_UNAVAILABLE)
                    is NetworkOutcome.Failure -> fail(
                        if (outcome.reason == "route_not_found") {
                            SyncFailure.RECEIVER_ROUTE_NOT_FOUND
                        } else {
                            SyncFailure.UPLOAD_REJECTED
                        },
                    )
                }
            }
            is NetworkOutcome.Retryable -> retryOrFail(SyncFailure.RECEIVER_UNAVAILABLE)
            is NetworkOutcome.Failure -> fail(SyncFailure.UPLOAD_REJECTED)
        }
        }
    }

    private fun createClient(config: SyncConfig, network: Network) =
        SyncClient(
            configOrigin = config.baseOrigin,
            token = config.token,
            socketFactory = network.socketFactory,
            dns = NetworkPrivateDns(network),
            sslSocketFactory = receiverTls.socketFactory,
            trustManager = receiverTls.trustManager,
        )

    private suspend fun publishStage(stage: SyncStage) {
        setProgress(workDataOf(KEY_SYNC_STAGE to stage.name))
    }

    private suspend fun runHealthWithRetry(client: SyncClient): NetworkOutcome {
        var outcome: NetworkOutcome = NetworkOutcome.Retryable("not_run")
        repeat(MAX_HEALTH_PROBES) { index ->
            outcome = client.checkHealth()
            if (outcome is NetworkOutcome.Success || outcome is NetworkOutcome.Failure) return outcome
            if (index + 1 < MAX_HEALTH_PROBES) delay(1_000L shl index)
        }
        return outcome
    }

    private fun fail(reason: SyncFailure): Result =
        Result.failure(workDataOf(KEY_SYNC_FAILURE to reason.name))

    private fun retryOrFail(reason: SyncFailure): Result =
        if (shouldRetryWorker(runAttemptCount)) Result.retry() else fail(reason)

    private fun hasCallLogPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            applicationContext,
            PERMISSION_READ_CALL_LOG,
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            applicationContext,
            PERMISSION_READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    private companion object {
        val executionGate = SyncExecutionGate()
    }
}
