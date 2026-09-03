package com.lm3labs.calllogcompanion.data

import com.lm3labs.calllogcompanion.domain.ContactSummary
import com.lm3labs.calllogcompanion.domain.UploadContact
import com.lm3labs.calllogcompanion.domain.UploadPayload
import com.lm3labs.calllogcompanion.domain.serialized
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant

private const val MAX_CONTACTS = 500
private const val MAX_CONTACT_NAME_LENGTH = 120
private val MIN_UPLOAD_INSTANT: Instant = Instant.parse("2000-01-01T00:00:00Z")

private val PAYLOAD_JSON = Json {
    prettyPrint = false
    encodeDefaults = true
    explicitNulls = false
}

fun buildUploadPayloadJson(
    summaries: List<ContactSummary>,
    generatedAt: Instant = Instant.now(),
): String {
    val ordered = summaries
        .filter {
            it.contactName.isNotBlank() &&
                it.callCount > 0 &&
                it.lastDateMillis >= MIN_UPLOAD_INSTANT.toEpochMilli() &&
                it.lastDateMillis <= generatedAt.toEpochMilli()
        }
        .sortedWith(
            compareByDescending<ContactSummary> { it.lastDateMillis }
                .thenBy { it.contactName.lowercase() },
        )
        .take(MAX_CONTACTS)
        .map { summary ->
            UploadContact(
                contact = summary.contactName.trim().take(MAX_CONTACT_NAME_LENGTH),
                last_call_at = Instant.ofEpochMilli(summary.lastDateMillis).toString(),
                last_direction = summary.lastDirection.serialized,
                call_count = summary.callCount.coerceAtMost(10_000),
            )
        }

    return PAYLOAD_JSON.encodeToString(
        UploadPayload(
            generated_at = generatedAt.toString(),
            contacts = ordered,
        ),
    )
}
