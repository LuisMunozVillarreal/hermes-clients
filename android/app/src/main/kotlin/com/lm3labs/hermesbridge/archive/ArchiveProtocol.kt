package com.lm3labs.hermesbridge.archive

import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.*

/** Error text is an enum only. Never carry a URL, response body, or provider value. */
enum class ArchiveError { AUTHENTICATION, WRONG_ENVIRONMENT, UNSUPPORTED, NETWORK, RECONCILE_REQUIRED, INVALID_ACK, INVALID_RECORD, LOCAL_STORAGE, PROVIDER, BUSY, INTERRUPTED, VPN_CONFIG, VPN_PERMISSION, VPN_CONFLICT, VPN_START, VPN_STOP }
class ArchiveFailure(val reason: ArchiveError, val retryable: Boolean = false) : Exception(reason.name)

data class ArchiveRecord(val sourceId: String, val data: JsonObject) {
    val content: String by lazy { data.toString() }
    val revision: String by lazy {
        val bytes = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
        val hex = "0123456789abcdef"
        buildString(64) {
            for (byte in bytes) {
                append(hex[(byte.toInt() ushr 4) and 15])
                append(hex[byte.toInt() and 15])
            }
        }
    }
    fun identity() = buildJsonObject { put("source_id", sourceId); put("revision", revision) }
    fun observation(expected: String?) = buildJsonObject {
        put("source_id", sourceId); put("revision", revision); put("content", content); put("expected_revision", expected)
    }
    companion object {
        fun call(id: String, timestamp: Long, address: String?, label: String?, direction: String, duration: Long) =
            ArchiveRecord(id, buildJsonObject {
                put("category", "calls"); put("timestamp", timestamp); put("address", address); put("label", label)
                put("direction", direction); put("duration", duration)
            })
        fun sms(id: String, timestamp: Long, address: String?, label: String?, body: String, type: Int, read: Boolean, deliveryStatus: Int) =
            ArchiveRecord(id, buildJsonObject {
                put("category", "sms"); put("timestamp", timestamp); put("address", address); put("label", label); put("body", body)
                put("state", when(type) { 1 -> "inbox"; 2 -> "sent"; 3 -> "draft"; 4 -> "outbox"; 5 -> "failed"; 6 -> "queued"; else -> "other" })
                put("direction", when(type) { 1 -> "incoming"; 2,4,5,6 -> "outgoing"; 3 -> "unsent"; else -> "other" })
                put("read", read); put("delivery_status", deliveryStatus)
            })
    }
}

fun verifyArchiveAck(response: JsonObject, archiveId: String, batchId: String, records: List<ArchiveRecord>): List<JsonObject> {
    try {
        require(response["archive_id"]!!.jsonPrimitive.content == archiveId)
        require(response["batch_id"]!!.jsonPrimitive.content == batchId)
        Instant.parse(response["acknowledged_at"]!!.jsonPrimitive.content)
        val accepted = response["accepted"]!!.jsonArray.map { it.jsonObject }
        require(accepted.size == records.size && accepted.map { it["source_id"] }.distinct().size == accepted.size)
        require(accepted.associate { it["source_id"]!!.jsonPrimitive.content to it["revision"]!!.jsonPrimitive.content } == records.associate { it.sourceId to it.revision })
        accepted.forEach { require(it["ambiguous"]!!.jsonPrimitive.booleanOrNull != null) }
        return accepted
    } catch (_: Exception) { throw ArchiveFailure(ArchiveError.INVALID_ACK) }
}
