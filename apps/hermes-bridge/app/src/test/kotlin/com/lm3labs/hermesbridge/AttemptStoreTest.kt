package com.lm3labs.hermesbridge

import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.TokenProtector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class AttemptStoreTest {
    private val protector = object : TokenProtector {
        override fun encrypt(token: String) = java.util.Base64.getEncoder().encodeToString(token.toByteArray())
        override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope))
    }
    @Test fun `last success is category specific and survives history clear and retention`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("bridge_history_v2.db")
        var now = 1000L
        val store = AttemptStore(context, protector) { now }
        store.start("first", "manual", "https://example.com")
        store.finish("first", "partial", setOf("calls"))
        assertEquals(1000L, store.lastSuccess()["calls"])
        assertNull(store.lastSuccess()["sms"])
        now += 31L * 24 * 60 * 60 * 1000
        store.clear()
        assertEquals(1000L, store.lastSuccess()["calls"])
        store.start("second", "scheduled", "https://example.com")
        store.finish("second", "up_to_date", setOf("sms"))
        assertEquals(now, store.lastSuccess()["sms"])
        assertEquals(1000L, store.lastSuccess()["calls"])
    }
    @Test fun `history retains independent attempts with acknowledged deltas and expires locally`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("bridge_history_v2.db")
        var now = 1000L
        val store = AttemptStore(context, protector) { now }
        store.start("first", "manual", "https://example.com")
        val item = ArchiveRecord.sms("phone:sms:1", 1, "number", null, "private message", 3, false, -1)
        store.acknowledge("first", "archive", listOf(item), "2026-01-01T00:00:00Z")
        store.finish("first", "partial")
        store.start("second", "scheduled", "https://example.org")
        store.finish("second", "up_to_date")
        assertEquals(2, store.list().size)
        assertEquals("private message", store.details("first").single().data["body"].toString().trim('"'))
        assertEquals(1, store.known("archive").size)
        now += 31L * 24 * 60 * 60 * 1000
        assertTrue(store.list().isEmpty())
        assertTrue(store.details("first").isEmpty())
        assertEquals(1, store.known("archive").size)
        store.clear()
        assertEquals(1, store.known("archive").size)
    }
}
