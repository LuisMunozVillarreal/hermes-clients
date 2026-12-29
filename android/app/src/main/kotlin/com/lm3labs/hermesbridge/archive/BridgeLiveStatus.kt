package com.lm3labs.hermesbridge.archive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RecordProgress(val processed: Int, val total: Int, val previous: Boolean = false) {
    val label get() = if (previous) "$processed of $total processed on the previous attempt"
        else "$processed of $total records processed"

    fun afterRetry(prior: RecordProgress?): RecordProgress =
        if (prior != null && prior.total == total && processed < prior.processed) prior.copy(previous = true) else this
}

internal class StageProgress(stage: String, progress: RecordProgress?, preparation: RecordProgress? = null,
    count: Int? = null) {
    private val preparing = stage == "PREPARING"
    val value = if (preparing) preparation?.takeIf { it.total > 0 } else progress
    val label = if (preparing) value?.let { "${it.processed} of ${it.total} preparation steps" }
        else value?.label ?: count?.let { "$it records in this stage" }
}

fun syncStageLabel(stage: String) = when (stage) {
    "CONNECTING", "QUEUED" -> "Connecting to receiver"
    "PREPARING" -> "Preparing sync"
    "RECONCILING" -> "Checking saved records"
    "READING" -> "Reading phone records"
    "RETRY_WAITING" -> "Waiting to retry"
    "ACKNOWLEDGED" -> "Batch saved"
    else -> stage.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
}

data class LiveSnapshot(val vpn: String = "DISCONNECTED", val service: String = "NOT_CHECKED",
    val checkedAt: Long? = null, val reason: ArchiveError? = null, val stage: String = "QUEUED", val blocker: ArchiveError? = null,
    val progress: RecordProgress? = null, val workId: String? = null, val preparation: RecordProgress? = null)

/** Observations only. This model never opens a network connection or establishes a VPN. */
class BridgeLiveStatus {
    private var generation = 0L
    private var observing = false
    @Synchronized fun observeNetwork(context: android.content.Context) {
        if (observing) return
        val cm = context.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        try {
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) = invalidate()
                override fun onLost(network: android.net.Network) = invalidate()
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) = invalidate()
                override fun onLinkPropertiesChanged(network: android.net.Network, properties: android.net.LinkProperties) = invalidate()
            })
            observing = true
        } catch (_: Exception) { invalidate() }
    }
    private val mutable = MutableStateFlow(LiveSnapshot())
    val state = mutable.asStateFlow()
    @Synchronized fun invalidate() { generation++; mutable.value = mutable.value.copy(service = "NOT_CHECKED", checkedAt = null, reason = null) }
    @Synchronized fun checking(): Long {
        generation++; mutable.value = mutable.value.copy(service = "CHECKING", reason = null); return generation
    }
    @Synchronized fun checked(check: Long, reason: ArchiveError?, now: Long = System.currentTimeMillis()) {
        if(check == generation) mutable.value = mutable.value.copy(service = if(reason == null) "REACHABLE" else "CANNOT_CONNECT", checkedAt = now, reason = reason, blocker = null)
    }
    @Synchronized fun vpn(value: String) {
        require(value in setOf("DISCONNECTED", "CONNECTING", "CONNECTED", "DISCONNECTING", "STOP_FAILED"))
        if(value != mutable.value.vpn) { invalidate(); mutable.value = mutable.value.copy(vpn = value) }
    }
    @Synchronized fun problem(reason: ArchiveError?) {
        mutable.value = mutable.value.copy(blocker = reason, reason = reason ?: mutable.value.reason)
    }
    @Synchronized fun route(reason: ArchiveError?) {
        if (reason != null) { generation++; mutable.value = mutable.value.copy(service = "CANNOT_CONNECT", checkedAt = System.currentTimeMillis(), reason = reason) }
        mutable.value = mutable.value.copy(blocker = reason)
    }
    @Synchronized fun beginSync(workId: String, retry: Boolean) {
        val old = mutable.value
        mutable.value = old.copy(stage = "CONNECTING", workId = workId, preparation = null,
            progress = old.progress?.takeIf { retry && workId == old.workId }?.copy(previous = true))
    }
    @Synchronized fun preparing(value: RecordProgress?) {
        mutable.value = mutable.value.copy(stage = "PREPARING", preparation = value)
    }
    @Synchronized fun progress(value: RecordProgress?) {
        mutable.value = mutable.value.copy(progress = value)
    }
    @Synchronized fun stage(value: String) {
        require(value in AttemptStore.safeStages)
        val old = mutable.value
        mutable.value = old.copy(stage = value, preparation = old.preparation.takeIf { value == "PREPARING" })
    }
    companion object { val shared = BridgeLiveStatus() }
}
