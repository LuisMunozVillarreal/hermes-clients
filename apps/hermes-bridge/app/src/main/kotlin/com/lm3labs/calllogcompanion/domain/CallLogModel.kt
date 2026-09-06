package com.lm3labs.calllogcompanion.domain

/** A call row as read from Android's system call log. */
data class Call(
    val name: String?,
    val dateMillis: Long,
    val direction: CallDirection,
    val durationSeconds: Long,
) {
    val hasContact: Boolean get() = !name.isNullOrBlank()
}

/** Aggregated contact summary: cached name plus call totals. */
data class ContactSummary(
    val contactName: String,
    val lastDateMillis: Long,
    val lastDirection: CallDirection,
    val callCount: Int,
    val totalDurationSeconds: Long,
)

/** Aggregates named calls by contact and excludes unnamed rows. */
class CallLogAggregator {

    fun aggregate(calls: List<Call>): List<ContactSummary> {
        return calls
            .filter { it.hasContact }
            .groupBy { it.name!!.trim().lowercase() }
            .map { (_, group) ->
                val latest = group.maxByOrNull { it.dateMillis }!!
                ContactSummary(
                    contactName = latest.name!!.trim(),
                    lastDateMillis = latest.dateMillis,
                    lastDirection = latest.direction,
                    callCount = group.size,
                    totalDurationSeconds = group.sumOf { maxOf(0L, it.durationSeconds) },
                )
            }
            .sortedByDescending { it.lastDateMillis }
    }
}
