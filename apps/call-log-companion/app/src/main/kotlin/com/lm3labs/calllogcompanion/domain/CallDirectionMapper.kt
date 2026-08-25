package com.lm3labs.calllogcompanion.domain

/**
 * Traduce los códigos de tipo de CallLog.Calls.TYPE a [CallDirection].
 *
 * Los valores siguen el contrato de `android.provider.CallLog.Calls`:
 * 1 = entrante, 2 = saliente, 3 = perdida; el resto (buzón, rechazada,
 * bloqueada, respondida externamente) se trata como OTRAS.
 */
object CallDirectionMapper {

    const val TYPE_INCOMING = 1
    const val TYPE_OUTGOING = 2
    const val TYPE_MISSED = 3

    fun fromCallLogType(type: Int): CallDirection = when (type) {
        TYPE_INCOMING -> CallDirection.INCOMING
        TYPE_OUTGOING -> CallDirection.OUTGOING
        TYPE_MISSED -> CallDirection.MISSED
        else -> CallDirection.OTHER
    }
}
