package com.lm3labs.calllogcompanion.domain

import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/** Formats SMS messages for on-device preview without Android-specific logic. */
object SmsMessageFormatter {

    private const val MAX_ADDRESS_LENGTH = 320
    private const val MAX_BODY_LENGTH = 4000
    private val MIN_UPLOAD_INSTANT: Instant = Instant.parse("2000-01-01T00:00:00Z")

    fun formatMessages(
        messages: List<SmsMessage>,
        generatedAt: Instant = Instant.now(),
    ): String {
        val bounded = messages.filter {
            it.timestampMillis >= MIN_UPLOAD_INSTANT.toEpochMilli() &&
                it.timestampMillis <= generatedAt.toEpochMilli()
        }
        if (bounded.isEmpty()) return "No SMS messages."
        val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return bounded.joinToString("\n\n") { message ->
            val whenText = dateFormat.format(Date(message.timestampMillis))
            val direction = when (message.direction) {
                SmsDirection.INCOMING -> "incoming"
                SmsDirection.OUTGOING -> "outgoing"
                SmsDirection.OTHER -> "other"
            }
            val read = if (message.read) "read" else "unread"
            val address = message.address.trim().take(MAX_ADDRESS_LENGTH)
            val body = message.body.take(MAX_BODY_LENGTH)
            "• $address — $direction, $read\n  $whenText — $body"
        }
    }
}
