package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.buildUploadPayloadJson
import com.lm3labs.calllogcompanion.domain.CallDirection
import com.lm3labs.calllogcompanion.domain.ContactSummary
import com.lm3labs.calllogcompanion.domain.UploadPayload
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CallSummarySerializerTest {
    @Test
    fun `serializes at most 500 newest contacts deterministically`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val summaries = (1..520).map {
            ContactSummary(
                contactName = "contact ${it.toString().padStart(3, '0')}",
                lastDateMillis = now.minusSeconds(it.toLong()).toEpochMilli(),
                lastDirection = CallDirection.OUTGOING,
                callCount = it,
                totalDurationSeconds = 99_999L,
            )
        }

        val parsed = Json.decodeFromString<UploadPayload>(buildUploadPayloadJson(summaries, generatedAt = now))

        assertEquals(500, parsed.contacts.size)
        assertEquals("2026-01-01T00:00:00Z", parsed.generated_at)
        assertEquals("contact 001", parsed.contacts.first().contact)
        assertEquals("contact 500", parsed.contacts.last().contact)
    }

    @Test
    fun `payload is minimized and excludes duration and phone fields`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val summary = ContactSummary("Alice", now.toEpochMilli(), CallDirection.INCOMING, 2, 500L)

        val json = buildUploadPayloadJson(listOf(summary), generatedAt = now)

        assertTrue(json.contains("\"contact\":\"Alice\""))
        assertTrue(json.contains("\"call_count\":2"))
        assertFalse(json.contains("duration"))
        assertFalse(json.contains("number"))
    }

    @Test
    fun `filters invalid summaries and truncates long names`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val parsed = Json.decodeFromString<UploadPayload>(
            buildUploadPayloadJson(
                listOf(
                    ContactSummary(" ", now.toEpochMilli(), CallDirection.OTHER, 1, 0L),
                    ContactSummary("A".repeat(140), now.toEpochMilli(), CallDirection.MISSED, 1, 0L),
                    ContactSummary("Old", 0L, CallDirection.OTHER, 1, 0L),
                    ContactSummary(
                        "Before contract",
                        Instant.parse("1999-12-31T23:59:59Z").toEpochMilli(),
                        CallDirection.OTHER,
                        1,
                        0L,
                    ),
                    ContactSummary(
                        "After generation",
                        now.plusSeconds(1).toEpochMilli(),
                        CallDirection.OTHER,
                        1,
                        0L,
                    ),
                ),
                generatedAt = now,
            ),
        )

        assertEquals(1, parsed.contacts.size)
        assertEquals(120, parsed.contacts.single().contact.length)
    }
}
