package com.lm3labs.calllogcompanion.domain

/** An SMS message as read from Android's Telephony.Sms provider. */
data class SmsMessage(
    val body: String,
    val address: String,
    val timestampMillis: Long,
    val direction: SmsDirection,
    val read: Boolean,
)
