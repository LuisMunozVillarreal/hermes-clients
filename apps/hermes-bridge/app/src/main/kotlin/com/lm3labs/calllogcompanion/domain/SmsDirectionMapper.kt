package com.lm3labs.calllogcompanion.domain

import android.provider.Telephony

/**
 * Maps `Telephony.Sms.TYPE` integer values to [SmsDirection].
 * Android Telephony.Sms types: inbox is incoming; sent, outbox, failed and queued are outgoing;
 * drafts and all other types map to OTHER.
 */
object SmsDirectionMapper {

    fun fromSmsType(type: Int): SmsDirection = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> SmsDirection.INCOMING
        Telephony.Sms.MESSAGE_TYPE_SENT,
        Telephony.Sms.MESSAGE_TYPE_OUTBOX,
        Telephony.Sms.MESSAGE_TYPE_FAILED,
        Telephony.Sms.MESSAGE_TYPE_QUEUED,
        -> SmsDirection.OUTGOING
        else -> SmsDirection.OTHER
    }
}
