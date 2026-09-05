package com.lm3labs.calllogcompanion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.calllogcompanion.data.LastSyncReceiptStore
import com.lm3labs.calllogcompanion.data.TokenProtector
import com.lm3labs.calllogcompanion.data.formatLastSyncReceipt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastSyncReceiptStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var store: LastSyncReceiptStore

    @Before
    fun setUp() {
        context.getSharedPreferences("last_sync_receipt", Context.MODE_PRIVATE).edit().clear().commit()
        store = LastSyncReceiptStore(context, TestReceiptProtector)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("last_sync_receipt", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `stores and formats the exact last successfully uploaded payload`() {
        val payload = """{"generated_at":"2026-09-03T10:15:30Z","contacts":[{"contact":"Alice","last_call_at":"2026-09-03T09:00:00Z","last_direction":"incoming","call_count":2},{"contact":"Bob","last_call_at":"2026-09-02T18:30:00Z","last_direction":"outgoing","call_count":1}]}"""

        assertTrue(store.saveSuccessfulPayload(payload))
        val receipt = requireNotNull(store.load())
        val rendered = formatLastSyncReceipt(receipt, ZoneId.of("UTC"))

        assertEquals("3 Sep 2026, 10:15 · 2 contacts · 0 messages", rendered.heading)
        assertTrue(rendered.details.contains("Alice · Incoming · 2 calls · 3 Sep 2026, 09:00"))
        assertTrue(rendered.details.contains("Bob · Outgoing · 1 call · 2 Sep 2026, 18:30"))
        assertFalse(rendered.details.contains("+44"))
    }

    @Test
    fun `invalid or absent stored payload is not presented as synced`() {
        assertEquals(null, store.load())

        context.getSharedPreferences("last_sync_receipt", Context.MODE_PRIVATE)
            .edit()
            .putString("payload", "not-json")
            .commit()

        assertEquals(null, store.load())
    }

    @Test
    fun `stored receipt does not expose contact names at rest`() {
        val payload = """{"generated_at":"2026-09-03T10:15:30Z","contacts":[{"contact":"Alice","last_call_at":"2026-09-03T09:00:00Z","last_direction":"incoming","call_count":2}]}"""

        assertTrue(store.saveSuccessfulPayload(payload))

        val stored = context.getSharedPreferences("last_sync_receipt", Context.MODE_PRIVATE)
            .getString("payload", null)
        assertFalse(requireNotNull(stored).contains("Alice"))
    }

    @Test
    fun `successful empty upload is distinct from no upload`() {
        val payload = """{"generated_at":"2026-09-03T10:15:30Z","contacts":[]}"""

        assertTrue(store.saveSuccessfulPayload(payload))
        val rendered = formatLastSyncReceipt(requireNotNull(store.load()), ZoneId.of("UTC"))

        assertEquals("3 Sep 2026, 10:15 · 0 contacts · 0 messages", rendered.heading)
        assertEquals("No calls or SMS were included in this upload.", rendered.details)
    }

    @Test
    fun `receipt shows SMS messages alongside calls`() {
        val payload = """
            {
              "generated_at": "2026-09-03T10:15:30Z",
              "contacts": [{"contact": "Alice", "last_call_at": "2026-09-03T09:00:00Z", "last_direction": "incoming", "call_count": 2}],
              "messages": [
                {"address": "+15551234", "body": "see you soon", "timestamp": "2026-09-03T09:30:00Z", "direction": "incoming", "read": false},
                {"address": "+15559999", "body": "ok", "timestamp": "2026-09-03T09:31:00Z", "direction": "outgoing", "read": true}
              ]
            }
        """.trimIndent()

        assertTrue(store.saveSuccessfulPayload(payload))
        val rendered = formatLastSyncReceipt(requireNotNull(store.load()), ZoneId.of("UTC"))

        assertEquals("3 Sep 2026, 10:15 · 1 contact · 2 messages", rendered.heading)
        assertTrue(rendered.details.contains("Alice · Incoming · 2 calls"))
        assertTrue(rendered.details.contains("+15551234 · Incoming · Unread · 3 Sep 2026, 09:30 — see you soon"))
        assertTrue(rendered.details.contains("+15559999 · Outgoing · Read · 3 Sep 2026, 09:31 — ok"))
    }

    @Test
    fun `sms-only receipt without contacts decodes and formats`() {
        val payload = """
            {
              "generated_at": "2026-09-03T10:15:30Z",
              "messages": [
                {"address": "+155****1234", "body": "hi", "timestamp": "2026-09-03T09:30:00Z", "direction": "incoming", "read": true}
              ]
            }
        """.trimIndent()

        assertTrue(store.saveSuccessfulPayload(payload))
        val rendered = formatLastSyncReceipt(requireNotNull(store.load()), ZoneId.of("UTC"))

        assertEquals("3 Sep 2026, 10:15 · 0 contacts · 1 message", rendered.heading)
        assertTrue(rendered.details.contains("+155****1234 · Incoming · Read · 3 Sep 2026, 09:30 — hi"))
    }

    @Test
    fun `observers receive a newly confirmed receipt`() = runTest {
        val payload = """{"generated_at":"2026-09-03T10:15:30Z","contacts":[]}"""
        val observed = async(start = CoroutineStart.UNDISPATCHED) {
            store.observe().filterNotNull().first()
        }

        assertTrue(store.saveSuccessfulPayload(payload))

        assertEquals("2026-09-03T10:15:30Z", observed.await().payload.generated_at)
    }

    private object TestReceiptProtector : TokenProtector {
        override fun encrypt(token: String): String = token.reversed()
        override fun decrypt(envelope: String): String = envelope.reversed()
    }
}
