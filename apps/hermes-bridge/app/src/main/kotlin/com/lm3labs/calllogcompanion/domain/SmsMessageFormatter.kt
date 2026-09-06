package com.lm3labs.calllogcompanion.domain

import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/** Formats SMS messages for on-device preview without Android-specific logic. */
object SmsMessageFormatter {

    fun formatMessages(
        messages: List<SmsMessage>,
        generatedAt: Instant = Instant.now(),
    ): String {
        val bounded = messages.filter {
            it.timestampMillis >= PhoneDataContract.MIN_UPLOAD_INSTANT.toEpochMilli() &&
                it.timestampMillis <= generatedAt.toEpochMilli()
        }
        if (bounded.isEmpty()) return "No SMS messages."
        val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return bounded.joinToString("\n\n") { message ->
            val whenText = dateFormat.format(Date(message.timestampMillis))
            val direction = message.direction.serialized
            val read = if (message.read) "read" else "unread"
            val address = message.address.trim().take(PhoneDataContract.MAX_ADDRESS_LENGTH)
            val body = message.body.take(PhoneDataContract.MAX_BODY_LENGTH)
            "• $address — $direction, $read\n  $whenText — $body"
        }
    }
}
