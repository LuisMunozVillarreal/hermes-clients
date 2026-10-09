package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.data.ConnectionDiagnostics
import com.lm3labs.hermesbridge.data.ConnectionDiagnosticEvent
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class ConnectionDiagnosticsTest {
    @Test fun `sync export allows only stages counts and reason enums and rejects late callbacks`() {
        val history = ConnectionDiagnostics()
        val session = history.start(sync = true)
        val secret = "https://private.example phone-number SMS-body private-key"
        session.stage(secret, 12)
        session.stage("ACKNOWLEDGED", 12)
        session.stage("FAILED", reason = com.lm3labs.hermesbridge.archive.ArchiveError.INVALID_ACK)
        assertFalse(history.text.value.contains(secret))
        assertTrue(history.text.value.contains("ACKNOWLEDGED | count=12"))
        assertTrue(history.text.value.contains("reason=INVALID_ACK"))
        session.finish()
        val before = history.text.value
        session.stage("ACKNOWLEDGED", 99)
        assertEquals(before, history.text.value)
        val active = history.start(sync = true)
        history.clear()
        active.stage("FAILED")
        assertEquals("", history.text.value)
    }
    @Test fun `an unadmitted Test or candidate Save cannot close the active sync export`() {
        val history = ConnectionDiagnostics()
        val sync = history.start(sync = true)
        history.cancelActive()
        val refusedTest = history.start()
        refusedTest.finish()
        sync.stage("ACKNOWLEDGED", 5)
        assertTrue(history.text.value, history.text.value.endsWith("ACKNOWLEDGED | count=5"))
        assertFalse(history.text.value.contains("Connection test started"))
        sync.finish()
        history.start().finish()
        assertTrue(history.text.value.contains("Connection test started"))
    }
    @Test fun `Clear invalidates old callbacks but accepts a fresh test`() {
        val history = ConnectionDiagnostics()
        val old = history.start()
        history.clear()
        old.record(ConnectionDiagnosticEvent.VPN_WAIT, 500)
        old.finish()
        assertEquals("", history.text.value)
        history.start()
        assertTrue(history.text.value.contains("Connection test started"))
    }

    @Test fun `closed sessions cannot append late receiver results`() {
        val history = ConnectionDiagnostics()
        val session = history.start()
        session.finish()
        val before = history.text.value
        session.recordReceiverOutcome(com.lm3labs.hermesbridge.data.NetworkOutcome.Success)
        session.finish(cancelled = true)
        assertEquals(before, history.text.value)
    }

    @Test fun `elapsed clock is independent of wall clock adjustments`() {
        var wall = Instant.parse("2026-01-01T00:00:00Z")
        var elapsed = 100L
        val history = ConnectionDiagnostics({ wall }, { elapsed })
        val session = history.start()
        wall = wall.minusSeconds(3600)
        elapsed += 750
        session.record(ConnectionDiagnosticEvent.VPN_WAIT, 500)
        assertTrue(history.text.value, history.text.value.endsWith("+750 ms | Android has not exposed an active VPN; waiting | VPN wait: 500 ms"))
    }

    @Test fun `receiver outcomes are allowlisted and never include arbitrary reason strings`() {
        val history = ConnectionDiagnostics()
        val session = history.start()
        val secret = "receiver.example private-tunnel token-123 sms-body phone-number key-material"
        listOf(
            com.lm3labs.hermesbridge.data.NetworkOutcome.Success to "Receiver health check succeeded",
            com.lm3labs.hermesbridge.data.NetworkOutcome.Failure("forbidden", 403) to "Receiver rejected authentication",
            com.lm3labs.hermesbridge.data.NetworkOutcome.Failure("validation", 422) to "Receiver rejected the request",
            com.lm3labs.hermesbridge.data.NetworkOutcome.Failure(secret, 499) to "Receiver check failed",
            com.lm3labs.hermesbridge.data.NetworkOutcome.Retryable(secret) to "Receiver unavailable or transport check failed",
        ).forEach { (outcome, expected) ->
            session.recordReceiverOutcome(outcome)
            assertTrue(history.text.value, history.text.value.lines().last().contains(expected))
        }
        assertFalse(history.text.value, history.text.value.contains(secret))
    }

    @Test fun `new test closes the old session so late events cannot mix into it`() {
        val history = ConnectionDiagnostics()
        val old = history.start()
        history.start()
        val before = history.text.value
        old.record(ConnectionDiagnosticEvent.VPN_WAIT, 999)
        assertEquals(before, history.text.value)
        assertTrue(before, before.contains("Connection test cancelled; new unverified owned startup is cleaned up"))
    }

    @Test fun `history retains only the latest 100 timestamped events`() {
        var time = 0L
        val history = ConnectionDiagnostics(wallClock = { Instant.ofEpochMilli(time) }, elapsedClock = { time })
        val session = history.start()
        repeat(110) { time += 500; session.record(ConnectionDiagnosticEvent.STARTED) }
        val lines = history.text.value.lines()
        assertEquals(100, lines.size)
        assertTrue(lines.first(), lines.first().startsWith("1970-01-01T00:00:05.500Z +5500 ms"))
        assertTrue(lines.last(), lines.last().startsWith("1970-01-01T00:00:55Z +55000 ms"))
    }
}
