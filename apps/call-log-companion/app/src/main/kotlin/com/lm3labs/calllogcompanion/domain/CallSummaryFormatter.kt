package com.lm3labs.calllogcompanion.domain

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formats call summaries for display without Android-specific logic. */
object CallSummaryFormatter {

    fun formatDuration(totalSeconds: Long): String {
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return when {
            minutes > 0 && seconds > 0 -> "$minutes min $seconds s"
            minutes > 0 -> "$minutes min"
            else -> "$seconds s"
        }
    }

    fun directionLabel(direction: CallDirection): String = when (direction) {
        CallDirection.INCOMING -> "incoming"
        CallDirection.OUTGOING -> "outgoing"
        CallDirection.MISSED -> "missed"
        CallDirection.OTHER -> "other"
    }

    fun formatList(summaries: List<ContactSummary>): String {
        if (summaries.isEmpty()) return "No named calls."
        val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return summaries.joinToString("\n\n") { summary ->
            val whenText = dateFormat.format(Date(summary.lastDateMillis))
            val duration = formatDuration(summary.totalDurationSeconds)
            "• ${summary.contactName} — ${summary.callCount} call(s), $duration\n" +
                "  Latest: $whenText (${directionLabel(summary.lastDirection)})"
        }
    }
}
