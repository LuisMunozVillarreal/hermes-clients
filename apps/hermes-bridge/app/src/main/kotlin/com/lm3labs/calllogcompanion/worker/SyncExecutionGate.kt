package com.lm3labs.calllogcompanion.worker

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SyncExecutionGate {
    private val mutex = Mutex()

    suspend fun <T> runExclusive(block: suspend () -> T): T = mutex.withLock { block() }
}
