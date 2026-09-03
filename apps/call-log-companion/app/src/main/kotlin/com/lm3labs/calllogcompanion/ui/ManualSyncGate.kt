package com.lm3labs.calllogcompanion.ui

import java.util.concurrent.atomic.AtomicInteger

class ManualSyncGate {
    private val state = AtomicInteger(IDLE)

    fun tryStart(): Boolean = state.compareAndSet(IDLE, ACTIVE)

    fun requestCancel(): Boolean {
        return state.compareAndSet(ACTIVE, CANCELLING)
    }

    fun isCancelling(): Boolean = state.get() == CANCELLING

    fun canSchedule(): Boolean = state.get() == ACTIVE

    fun finish() {
        state.set(IDLE)
    }

    private companion object {
        const val IDLE = 0
        const val ACTIVE = 1
        const val CANCELLING = 2
    }
}
