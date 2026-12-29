package com.lm3labs.hermesbridge

import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.TokenProtector
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class ArchiveRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val protector = object : TokenProtector {
        override fun encrypt(token: String) = java.util.Base64.getEncoder().encodeToString(token.toByteArray())
        override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope))
    }
    @Test fun `retry counts survive reopening but never cross archive or work boundaries`() {
        val store = AttemptStore(context, protector)
        val id = store.beginWork("job", "manual", "destination")
        store.saveRetryProgress(id, "archive", RecordProgress(128, 300))
        store.finish(id, "retry_waiting")
        val reopened = AttemptStore(context, protector)
        val resumed = reopened.beginWork("job", "manual", "destination")
        assertEquals(RecordProgress(128, 300), reopened.retryProgress(resumed, "archive"))
        assertNull(reopened.retryProgress(resumed, "different"))
        reopened.finish(resumed, "successful")
        assertNull(reopened.retryProgress(reopened.beginWork("job", "scheduled", "destination"), "archive"))
    }
    private val item = ArchiveRecord.sms("phone:sms:1", 1, null, null, "draft", 3, false, -1)
    private class Remote : ArchiveRemote {
        val records = mutableMapOf<String, String>()
        var loseAck = false
        var ambiguousAck = false
        var uploads = 0
        override suspend fun identity() = "archive"
        override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>) =
            reconcileFingerprints(archiveId, records.map { it.identity() })
        override suspend fun reconcileFingerprints(archiveId: String, fingerprints: List<JsonObject>) = fingerprints.map { item ->
            val id = item.getValue("source_id").jsonPrimitive.content
            buildJsonObject { put("source_id", id); put("revision", records[id]); put("present", records[id] == item.getValue("revision").jsonPrimitive.content); put("ambiguous", false) }
        }
        override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject {
            uploads++
            records.forEach { this.records[it.sourceId] = it.revision }
            if (loseAck) throw ArchiveFailure(ArchiveError.NETWORK, true)
            return buildJsonObject {
                put("archive_id", archiveId); put("batch_id", batchId); put("acknowledged_at", "2026-01-01T00:00:00Z")
                put("accepted", JsonArray(records.map { buildJsonObject { put("source_id", it.sourceId); put("revision", it.revision); put("ambiguous", ambiguousAck) } }))
            }
        }
    }
    private fun engine(remote: Remote, store: AttemptStore, attempt: String, phone: List<ArchiveRecord>) = ArchiveEngine(remote,
        { _, consume -> consume(ArchivePage(phone, 0)) }, { stage, count -> store.event(attempt, stage, count) },
        { records, at -> store.acknowledge(attempt, "archive", records, at) })

    @Test fun `newly acknowledged ambiguous observation is visible in the attempt`() = runBlocking {
        context.deleteDatabase("bridge_history_v2.db")
        val store = AttemptStore(context, protector)
        store.start("first", "manual", "https://example.com")
        engine(Remote().apply { ambiguousAck = true }, store, "first", listOf(item)).sync("first", setOf("sms"))
        assertTrue(store.list().single().getValue("events").jsonArray.any { it.jsonObject["stage"] == JsonPrimitive("AMBIGUOUS") })
    }

    @Test fun `empty cursor result after reinstall leaves saved duplicates alone`() = runBlocking {
        context.deleteDatabase("bridge_history_v2.db")
        val firstStore = AttemptStore(context, protector)
        val phone = listOf(item, item.copy(sourceId = "phone:sms:2"))
        val remote = Remote()
        firstStore.start("first", "manual", "https://example.com")
        engine(remote, firstStore, "first", phone).sync("first", setOf("sms"))
        context.deleteDatabase("bridge_history_v2.db")
        val reinstalled = AttemptStore(context, protector)
        reinstalled.start("reinstalled", "manual", "https://example.com")
        val result = engine(remote, reinstalled, "reinstalled", emptyList()).sync("reinstalled", setOf("sms"))
        assertEquals("up_to_date", result.outcome)
        assertEquals(0, result.confirmed)
        assertEquals(1, remote.uploads)
        assertEquals(0, reinstalled.known("archive").size)
        assertEquals(2, remote.records.size)
        assertTrue(reinstalled.details("reinstalled").isEmpty())
    }

    @Test fun `old history is not audited when the provider has no newer rows`() = runBlocking {
        context.deleteDatabase("bridge_history_v2.db")
        val store = AttemptStore(context, protector)
        val remote = Remote()
        store.start("first", "manual", "https://example.com")
        engine(remote, store, "first", listOf(item)).sync("first", setOf("sms"))
        store.finish("first", "successful", setOf("sms"))
        remote.records.clear()
        store.start("second", "manual", "https://example.com")
        val result = engine(remote, store, "second", emptyList()).sync("second", setOf("sms"))
        assertEquals("up_to_date", result.outcome)
        assertEquals(setOf("sms"), result.completeCategories)
        assertEquals(1, remote.uploads)
        assertEquals("successful", store.list().last().getValue("outcome").jsonPrimitive.content)
        assertEquals(1, store.details("first").size)
        assertFalse(store.list().first().getValue("events").jsonArray.any { it.jsonObject["stage"] == JsonPrimitive("ARCHIVE_GAP") })
    }

    @Test fun `lost acknowledgement does not cause a reupload when receiver position advanced`() = runBlocking {
        context.deleteDatabase("bridge_history_v2.db")
        val original = AttemptStore(context, protector)
        val remote = Remote().apply { loseAck = true }
        original.start("first", "manual", "https://example.com")
        try { engine(remote, original, "first", listOf(item)).sync("first", setOf("sms")); fail() }
        catch (e: ArchiveFailure) { assertEquals(ArchiveError.NETWORK, e.reason) }
        original.finish("first", "failed")
        assertEquals(0, original.list().single().getValue("sms").jsonPrimitive.int)
        val reopened = AttemptStore(context, protector)
        reopened.start("second", "manual", "https://example.com")
        val result = engine(remote, reopened, "second", emptyList()).sync("second", setOf("sms"))
        assertEquals(1, remote.uploads)
        assertEquals(0, result.confirmed)
        assertEquals(0, reopened.known("archive").size)
        assertEquals("failed", reopened.list().last().getValue("outcome").jsonPrimitive.content)
        assertEquals("up_to_date", result.outcome)
        assertTrue(reopened.details("first").isEmpty())
    }
}