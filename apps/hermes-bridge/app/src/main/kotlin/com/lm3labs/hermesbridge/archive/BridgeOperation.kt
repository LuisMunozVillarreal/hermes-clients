package com.lm3labs.hermesbridge.archive

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class UserCancelledOperation : CancellationException("User cancelled operation")

/** One owner spans reading, transport and native cleanup, not merely route selection. */
class BridgeOperation {
    private val lock = Any()
    private var owner: Job? = null
    private var mutation: Job? = null
    val isMutating: Boolean get() = synchronized(lock) { mutation != null }

    /** Reserve admission before stopping queued work or waiting for the previous owner. */
    suspend fun <T> mutate(name: String, cancelActive: Boolean, stopQueued: suspend () -> Unit, block: suspend () -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) {
            if (mutation != null || (owner != null && !cancelActive)) throw ArchiveFailure(ArchiveError.BUSY)
            mutation = job
        }
        try {
            stopQueued()
            if (cancelActive) cancelAndAwait()
            runOwned(name, job, block)
        } finally { synchronized(lock) { mutation = null } }
    }
    private val mutable = MutableStateFlow<String?>(null)
    val state = mutable.asStateFlow()
    suspend fun <T> run(name: String, block: suspend () -> T): T = runOwned(name, null, block)
    private suspend fun <T> runOwned(name: String, reservation: Job?, block: suspend () -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) {
            if(owner != null || (mutation != null && mutation !== reservation)) throw ArchiveFailure(ArchiveError.BUSY)
            if (this@BridgeOperation === shared && BridgeLiveStatus.shared.state.value.vpn == "STOP_FAILED" && name != "save_vpn")
                throw ArchiveFailure(ArchiveError.VPN_STOP)
            owner = job; mutable.value = name
        }
        try { block() }
        finally { synchronized(lock) { owner = null; mutable.value = null } }
    }
    suspend fun cancelAndAwait(expectedName: String? = null) {
        val job = synchronized(lock) {
            if (expectedName != null && mutable.value != expectedName) return
            owner?.also { mutable.value = "CANCELLING" }
        } ?: return
        try { withTimeout(30_000) { job.cancel(UserCancelledOperation()); job.join() } }
        catch (_: TimeoutCancellationException) { throw ArchiveFailure(ArchiveError.VPN_STOP) }
        if (this === shared && BridgeLiveStatus.shared.state.value.vpn == "STOP_FAILED") throw ArchiveFailure(ArchiveError.VPN_STOP)
    }
    companion object { val shared = BridgeOperation() }
}
