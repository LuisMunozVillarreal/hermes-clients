package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.buildUploadPayloadJson
import com.lm3labs.calllogcompanion.domain.CallDirection
import com.lm3labs.calllogcompanion.domain.ContactSummary
import com.lm3labs.calllogcompanion.domain.SmsDirection
import com.lm3labs.calllogcompanion.domain.SmsMessage
import com.lm3labs.calllogcompanion.domain.UploadPayload
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SmsSerializerTest {

    @Test
    fun `payload includes bounded messages alongside contacts`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val message = SmsMessage(
            body = "hello there",
            address = "+15551234",
            timestampMillis = now.minusSeconds(10).toEpochMilli(),
            direction = SmsDirection.INCOMING,
            read = true,
        )

        val parsed = Json.decodeFromString<UploadPayload>(
            buildUploadPayloadJson(emptyList(), listOf(message), now),
        )

        assertEquals(1, parsed.messages.size)
        val sms = parsed.messages.single()
        assertEquals("hello there", sms.body)
        assertEquals("+15551234", sms.address)
        assertEquals("incoming", sms.direction)
        assertTrue(sms.read)
        assertEquals(now.minusSeconds(10).toString(), sms.timestamp)
    }

    @Test
    fun `serializes newest first and caps at 500 messages`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val messages = (1..520).map {
            SmsMessage(
                body = "body $it",
                address = "+$it",
                timestampMillis = now.minusSeconds(it.toLong()).toEpochMilli(),
                direction = SmsDirection.OUTGOING,
                read = false,
            )
        }

        val parsed = Json.decodeFromString<UploadPayload>(
            buildUploadPayloadJson(emptyList(), messages, now),
        )

        assertEquals(500, parsed.messages.size)
        assertEquals("+1", parsed.messages.first().address)
        assertEquals("+500", parsed.messages.last().address)
    }

    @Test
    fun `filters blank addresses and invalid timestamps`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val parsed = Json.decodeFromString<UploadPayload>(
            buildUploadPayloadJson(
                summaries = emptyList(),
                messages = listOf(
                    SmsMessage("blank", "  ", now.toEpochMilli(), SmsDirection.OTHER, false),
                    SmsMessage("zero", "+1", 0L, SmsDirection.OTHER, false),
                    SmsMessage("too old", "+2", Instant.parse("1999-12-31T23:59:59Z").toEpochMilli(), SmsDirection.OTHER, false),
                    SmsMessage("future", "+3", now.plusSeconds(1).toEpochMilli(), SmsDirection.OTHER, false),
                    SmsMessage("valid", "+4", now.toEpochMilli(), SmsDirection.OTHER, false),
                ),
                generatedAt = now,
            ),
        )

        assertEquals(1, parsed.messages.size)
        assertEquals("+4", parsed.messages.single().address)
    }

    @Test
    fun `bounds address and body to the serialized contract`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val parsed = Json.decodeFromString<UploadPayload>(
            buildUploadPayloadJson(
                summaries = emptyList(),
                messages = listOf(
                    SmsMessage(
                        body = "B".repeat(5000),
                        address = "A".repeat(400),
                        timestampMillis = now.toEpochMilli(),
                        direction = SmsDirection.OTHER,
                        read = false,
                    ),
                ),
                generatedAt = now,
            ),
        )

        assertEquals(320, parsed.messages.single().address.length)
        assertEquals(4000, parsed.messages.single().body.length)
    }

    @Test
    fun `payload without messages still decodes as empty for backward compatibility`() {
        val legacy = """{"generated_at":"2026-01-01T00:00:00Z","contacts":[]}"""
        val parsed = Json.decodeFromString<UploadPayload>(legacy)
        assertEquals(0, parsed.messages.size)
        assertTrue(parsed.contacts.isEmpty())
    }

    @Test
    fun `omits a category whose permission is not granted`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val callOnly = buildUploadPayloadJson(
            summaries = listOf(ContactSummary("Alice", now.toEpochMilli(), CallDirection.INCOMING, 1, 0L)),
            messages = null,
            generatedAt = now,
        )
        assertTrue(callOnly.contains("\"contacts\""))
        assertFalse(callOnly.contains("\"messages\""))

        val smsOnly = buildUploadPayloadJson(
            summaries = null,
            messages = listOf(SmsMessage("hi", "+1", now.toEpochMilli(), SmsDirection.INCOMING, true)),
            generatedAt = now,
        )
        assertFalse(smsOnly.contains("\"contacts\""))
        assertTrue(smsOnly.contains("\"messages\""))
    }
}
