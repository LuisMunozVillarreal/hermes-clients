package com.lm3labs.calllogcompanion

import androidx.work.WorkInfo
import com.lm3labs.calllogcompanion.data.SyncFailure
import com.lm3labs.calllogcompanion.data.SyncStage
import com.lm3labs.calllogcompanion.data.syncStatusResource
import com.lm3labs.calllogcompanion.ui.preserveManualSyncStatus
import com.lm3labs.calllogcompanion.ui.statusAfterMissingManualWork
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncProgressTest {
    @Test
    fun `unrelated operations cannot overwrite active manual sync progress`() {
        assertEquals("Uploading", preserveManualSyncStatus(true, "Uploading", "Summary loaded"))
        assertEquals("Summary loaded", preserveManualSyncStatus(false, "Idle", "Summary loaded"))
    }

    @Test
    fun `missing restored work clears temporary queued and cancelling states`() {
        assertEquals("", statusAfterMissingManualWork("Queued", "Queued", "Cancelling"))
        assertEquals("", statusAfterMissingManualWork("Cancelling", "Queued", "Cancelling"))
        assertEquals("Saved", statusAfterMissingManualWork("Saved", "Queued", "Cancelling"))
    }

    @Test
    fun `running work exposes network and WireGuard stages`() {
        assertEquals(
            R.string.status_sync_checking_direct,
            syncStatusResource(WorkInfo.State.RUNNING, SyncStage.CHECKING_DIRECT, null),
        )
        assertEquals(
            R.string.status_sync_requesting_wireguard,
            syncStatusResource(WorkInfo.State.RUNNING, SyncStage.REQUESTING_WIREGUARD, null),
        )
        assertEquals(
            R.string.status_sync_waiting_wireguard,
            syncStatusResource(WorkInfo.State.RUNNING, SyncStage.WAITING_WIREGUARD, null),
        )
        assertEquals(
            R.string.status_sync_uploading,
            syncStatusResource(WorkInfo.State.RUNNING, SyncStage.UPLOADING, null),
        )
    }

    @Test
    fun `failed work exposes why WireGuard did not activate`() {
        assertEquals(
            R.string.status_sync_wireguard_permission,
            syncStatusResource(WorkInfo.State.FAILED, null, SyncFailure.WIREGUARD_PERMISSION),
        )
        assertEquals(
            R.string.status_sync_tunnel_missing,
            syncStatusResource(WorkInfo.State.FAILED, null, SyncFailure.WIREGUARD_TUNNEL_MISSING),
        )
        assertEquals(
            R.string.status_sync_wireguard_timeout,
            syncStatusResource(WorkInfo.State.FAILED, null, SyncFailure.WIREGUARD_TIMEOUT),
        )
    }

    @Test
    fun `running work exposes the SMS reading stage`() {
        assertEquals(
            R.string.status_sync_reading_sms,
            syncStatusResource(WorkInfo.State.RUNNING, SyncStage.READING_SMS, null),
        )
    }

    @Test
    fun `failed work exposes SMS read failure`() {
        assertEquals(
            R.string.status_sms_unavailable,
            syncStatusResource(WorkInfo.State.FAILED, null, SyncFailure.SMS_UNAVAILABLE),
        )
    }
}
