package com.lm3labs.calllogcompanion.domain

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formats SMS messages for on-device preview without Android-specific logic. */
object SmsMessageFormatter {

    fun formatMessages(messages: List<SmsMessage>): String {
        if (messages.isEmpty()) return "No SMS messages."
        val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return messages.joinToString("\n\n") { message ->
            val whenText = dateFormat.format(Date(message.timestampMillis))
            val direction = when (message.direction) {
                SmsDirection.INCOMING -> "incoming"
                SmsDirection.OUTGOING -> "outgoing"
                SmsDirection.OTHER -> "other"
            }
            val read = if (message.read) "read" else "unread"
            "• ${message.address} — $direction, $read\n  $whenText — ${message.body}"
        }
    }
}
