package com.lm3labs.calllogcompanion.data

import androidx.annotation.StringRes
import androidx.work.WorkInfo
import com.lm3labs.calllogcompanion.R

const val KEY_SYNC_STAGE = "sync_stage"
const val KEY_SYNC_FAILURE = "sync_failure"

enum class SyncStage {
    CHECKING_DIRECT,
    REQUESTING_WIREGUARD,
    WAITING_WIREGUARD,
    READING_CALL_LOG,
    READING_SMS,
    CHECKING_RECEIVER,
    UPLOADING,
    ;

    companion object {
        fun fromWireValue(value: String?): SyncStage? = entries.firstOrNull { it.name == value }
    }
}

enum class SyncFailure {
    MISSING_PERMISSION,
    MISSING_CONFIG,
    WIREGUARD_MISSING,
    WIREGUARD_PERMISSION,
    WIREGUARD_TUNNEL_MISSING,
    ACTIVE_VPN_UNVERIFIED,
    WIREGUARD_ACTIVATION,
    WIREGUARD_TIMEOUT,
    WIREGUARD_PERSISTENCE,
    CALL_LOG_UNAVAILABLE,
    SMS_UNAVAILABLE,
    RECEIVER_UNAVAILABLE,
    UPLOAD_REJECTED,
    RECEIVER_ROUTE_NOT_FOUND,
    RECEIPT_PERSISTENCE,
    ;

    companion object {
        fun fromWireValue(value: String?): SyncFailure? = entries.firstOrNull { it.name == value }
    }
}

@StringRes
fun syncStatusResource(
    state: WorkInfo.State,
    stage: SyncStage?,
    failure: SyncFailure?,
): Int = when (state) {
    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> R.string.status_sync_queued
    WorkInfo.State.RUNNING -> when (stage) {
        SyncStage.CHECKING_DIRECT -> R.string.status_sync_checking_direct
        SyncStage.REQUESTING_WIREGUARD -> R.string.status_sync_requesting_wireguard
        SyncStage.WAITING_WIREGUARD -> R.string.status_sync_waiting_wireguard
        SyncStage.READING_CALL_LOG -> R.string.status_sync_reading_calls
        SyncStage.READING_SMS -> R.string.status_sync_reading_sms
        SyncStage.CHECKING_RECEIVER -> R.string.status_sync_checking_receiver
        SyncStage.UPLOADING -> R.string.status_sync_uploading
        null -> R.string.status_sync_running
    }
    WorkInfo.State.SUCCEEDED -> R.string.status_sync_succeeded
    WorkInfo.State.CANCELLED -> R.string.status_sync_cancelled
    WorkInfo.State.FAILED -> when (failure) {
        SyncFailure.WIREGUARD_MISSING -> R.string.status_test_wireguard_missing
        SyncFailure.WIREGUARD_PERMISSION -> R.string.status_sync_wireguard_permission
        SyncFailure.WIREGUARD_TUNNEL_MISSING -> R.string.status_sync_tunnel_missing
        SyncFailure.ACTIVE_VPN_UNVERIFIED -> R.string.status_test_vpn_unverified
        SyncFailure.WIREGUARD_ACTIVATION,
        SyncFailure.WIREGUARD_PERSISTENCE,
        -> R.string.status_test_wireguard_unknown
        SyncFailure.WIREGUARD_TIMEOUT -> R.string.status_sync_wireguard_timeout
        SyncFailure.CALL_LOG_UNAVAILABLE -> R.string.status_call_log_unavailable
        SyncFailure.SMS_UNAVAILABLE -> R.string.status_sms_unavailable
        SyncFailure.MISSING_PERMISSION -> R.string.status_denied
        SyncFailure.MISSING_CONFIG -> R.string.status_config_missing
        SyncFailure.RECEIVER_UNAVAILABLE,
        SyncFailure.UPLOAD_REJECTED,
        null,
        -> R.string.status_sync_failed
        SyncFailure.RECEIVER_ROUTE_NOT_FOUND -> R.string.status_sync_receiver_upgrade
        SyncFailure.RECEIPT_PERSISTENCE -> R.string.status_sync_receipt_failed
    }
}
