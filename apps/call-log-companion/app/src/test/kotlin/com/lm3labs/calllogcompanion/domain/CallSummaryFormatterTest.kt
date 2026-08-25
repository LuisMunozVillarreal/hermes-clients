package com.lm3labs.calllogcompanion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSummaryFormatterTest {

    @Test
    fun `formats durations as minutes and seconds`() {
        assertEquals("0 s", CallSummaryFormatter.formatDuration(0L))
        assertEquals("30 s", CallSummaryFormatter.formatDuration(30L))
        assertEquals("1 min", CallSummaryFormatter.formatDuration(60L))
        assertEquals("1 min 30 s", CallSummaryFormatter.formatDuration(90L))
        assertEquals("2 min 5 s", CallSummaryFormatter.formatDuration(125L))
    }

    @Test
    fun `labels directions in Spanish`() {
        assertEquals("entrante", CallSummaryFormatter.directionLabel(CallDirection.INCOMING))
        assertEquals("saliente", CallSummaryFormatter.directionLabel(CallDirection.OUTGOING))
        assertEquals("perdida", CallSummaryFormatter.directionLabel(CallDirection.MISSED))
        assertEquals("otra", CallSummaryFormatter.directionLabel(CallDirection.OTHER))
    }

    @Test
    fun `formats an empty summary list with a placeholder`() {
        assertEquals("Sin llamadas con contacto.", CallSummaryFormatter.formatList(emptyList()))
    }

    @Test
    fun `formats a summary with contact name count and direction`() {
        val summaries = listOf(
            ContactSummary(
                contactName = "Alice",
                lastDateMillis = 0L,
                lastDirection = CallDirection.OUTGOING,
                callCount = 3,
                totalDurationSeconds = 90L,
            )
        )
        val text = CallSummaryFormatter.formatList(summaries)
        assertTrue(text.contains("Alice"))
        assertTrue(text.contains("3"))
        assertTrue(text.contains("saliente"))
        assertTrue(text.contains("1 min 30 s"))
    }
}
