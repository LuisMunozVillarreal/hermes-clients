package com.lm3labs.calllogcompanion.data

import com.lm3labs.calllogcompanion.domain.ContactSummary
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_ADDRESS_LENGTH
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_BODY_LENGTH
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_CONTACTS
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_CONTACT_NAME_LENGTH
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MAX_SMS_MESSAGES
import com.lm3labs.calllogcompanion.domain.PhoneDataContract.MIN_UPLOAD_INSTANT
import com.lm3labs.calllogcompanion.domain.SmsMessage
import com.lm3labs.calllogcompanion.domain.UploadContact
import com.lm3labs.calllogcompanion.domain.UploadPayload
import com.lm3labs.calllogcompanion.domain.UploadSmsMessage
import com.lm3labs.calllogcompanion.domain.serialized
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Instant

private val PAYLOAD_JSON = Json {
    prettyPrint = false
    encodeDefaults = true
    explicitNulls = false
}

/** Bounds, filters, and orders SMS messages into the serialized contract. */
fun buildSmsUploadMessages(
    messages: List<SmsMessage>,
    generatedAt: Instant,
): List<UploadSmsMessage> = messages
    .filter {
        it.address.isNotBlank() &&
            it.timestampMillis > 0L &&
            it.timestampMillis >= MIN_UPLOAD_INSTANT.toEpochMilli() &&
            it.timestampMillis <= generatedAt.toEpochMilli()
    }
    .sortedByDescending { it.timestampMillis }
    .take(MAX_SMS_MESSAGES)
    .map { message ->
        UploadSmsMessage(
            address = message.address.trim().take(MAX_ADDRESS_LENGTH),
            body = message.body.take(MAX_BODY_LENGTH),
            timestamp = Instant.ofEpochMilli(message.timestampMillis).toString(),
            direction = message.direction.serialized,
            read = message.read,
        )
    }

/**
 * Serializes the upload payload. A category whose permission is not granted is passed as `null`
 * and is omitted from the JSON so the receiver preserves any previously stored data for that
 * category rather than silently wiping it.
 */
fun buildUploadPayloadJson(
    summaries: List<ContactSummary>?,
    messages: List<SmsMessage>? = null,
    generatedAt: Instant = Instant.now(),
): String {
    val orderedContacts = summaries
        ?.filter {
            it.contactName.isNotBlank() &&
                it.callCount > 0 &&
                it.lastDateMillis >= MIN_UPLOAD_INSTANT.toEpochMilli() &&
                it.lastDateMillis <= generatedAt.toEpochMilli()
        }
        ?.sortedWith(
            compareByDescending<ContactSummary> { it.lastDateMillis }
                .thenBy { it.contactName.lowercase() },
        )
        ?.take(MAX_CONTACTS)
        ?.map { summary ->
            UploadContact(
                contact = summary.contactName.trim().take(MAX_CONTACT_NAME_LENGTH),
                last_call_at = Instant.ofEpochMilli(summary.lastDateMillis).toString(),
                last_direction = summary.lastDirection.serialized,
                call_count = summary.callCount.coerceAtMost(10_000),
            )
        }

    val payload = UploadPayload(
        generated_at = generatedAt.toString(),
        contacts = orderedContacts ?: emptyList(),
        messages = messages?.let { buildSmsUploadMessages(it, generatedAt) } ?: emptyList(),
    )
    val encoded = PAYLOAD_JSON.encodeToJsonElement(UploadPayload.serializer(), payload).jsonObject
    return buildJsonObject {
        for ((key, value) in encoded) {
            if (key == "contacts" && summaries == null) continue
            if (key == "messages" && messages == null) continue
            put(key, value)
        }
    }.toString()
}
