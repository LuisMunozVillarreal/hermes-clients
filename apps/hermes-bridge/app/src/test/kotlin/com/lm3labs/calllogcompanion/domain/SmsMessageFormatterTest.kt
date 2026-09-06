package com.lm3labs.calllogcompanion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SmsMessageFormatterTest {

    @Test
    fun `omits messages outside the upload timestamp bounds`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val messages = listOf(
            SmsMessage("future", "+1", now.plusSeconds(1).toEpochMilli(), SmsDirection.INCOMING, true),
            SmsMessage("too old", "+2", Instant.parse("1999-12-31T23:59:59Z").toEpochMilli(), SmsDirection.INCOMING, true),
            SmsMessage("valid", "+3", now.toEpochMilli(), SmsDirection.INCOMING, true),
        )

        val rendered = SmsMessageFormatter.formatMessages(messages, generatedAt = now)

        assertTrue(rendered.contains("+3"))
        assertFalse(rendered.contains("+1"))
        assertFalse(rendered.contains("+2"))
    }

    @Test
    fun `truncates address and body to the upload bounds`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val message = SmsMessage(
            body = "B".repeat(5000),
            address = "A".repeat(400),
            timestampMillis = now.toEpochMilli(),
            direction = SmsDirection.INCOMING,
            read = true,
        )

        val rendered = SmsMessageFormatter.formatMessages(listOf(message), generatedAt = now)

        assertTrue(rendered.contains("A".repeat(320)))
        assertFalse(rendered.contains("A".repeat(321)))
        assertTrue(rendered.contains("B".repeat(4000)))
        assertFalse(rendered.contains("B".repeat(4001)))
    }

    @Test
    fun `renders an empty list as an explicit no-messages message`() {
        assertEquals("No SMS messages.", SmsMessageFormatter.formatMessages(emptyList()))
    }
}
