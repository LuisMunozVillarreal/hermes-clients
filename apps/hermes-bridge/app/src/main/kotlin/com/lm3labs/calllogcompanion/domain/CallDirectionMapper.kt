package com.lm3labs.calllogcompanion.domain

import android.provider.CallLog

/**
 * Maps `CallLog.Calls.TYPE` integer values to [CallDirection].
 * Android CallLog types: 1 = incoming, 2 = outgoing, 3 = missed; all others map to OTHER.
 */
object CallDirectionMapper {

    const val TYPE_INCOMING = CallLog.Calls.INCOMING_TYPE
    const val TYPE_OUTGOING = CallLog.Calls.OUTGOING_TYPE
    const val TYPE_MISSED = CallLog.Calls.MISSED_TYPE

    fun fromCallLogType(type: Int): CallDirection = when (type) {
        TYPE_INCOMING -> CallDirection.INCOMING
        TYPE_OUTGOING -> CallDirection.OUTGOING
        TYPE_MISSED -> CallDirection.MISSED
        else -> CallDirection.OTHER
    }
}
