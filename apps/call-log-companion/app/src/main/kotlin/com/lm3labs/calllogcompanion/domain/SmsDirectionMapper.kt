package com.lm3labs.calllogcompanion.domain

import android.provider.Telephony

/**
 * Maps `Telephony.Sms.TYPE` integer values to [SmsDirection].
 * Android Telephony.Sms types: 1 = inbox (incoming), 2 = sent (outgoing);
 * drafts and all other types map to OTHER.
 */
object SmsDirectionMapper {

    const val TYPE_INCOMING = Telephony.Sms.MESSAGE_TYPE_INBOX
    const val TYPE_OUTGOING = Telephony.Sms.MESSAGE_TYPE_SENT

    fun fromSmsType(type: Int): SmsDirection = when (type) {
        TYPE_INCOMING -> SmsDirection.INCOMING
        TYPE_OUTGOING -> SmsDirection.OUTGOING
        else -> SmsDirection.OTHER
    }
}
