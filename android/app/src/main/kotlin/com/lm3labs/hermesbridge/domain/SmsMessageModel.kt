package com.lm3labs.hermesbridge.domain

/** An SMS message as read from Android's Telephony.Sms provider. */
data class SmsMessage(
    val body: String,
    val address: String,
    val timestampMillis: Long,
    val direction: SmsDirection,
    val read: Boolean,
)
