package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArchiveEngineTest {
    @Test fun `a matching snapshot avoids all old pages on retry and still uploads a new row`() = runBlocking {
        val calls = (1..2496).map { ArchiveRecord.call("phone:calls:$it", it.toLong(), null, null, "incoming", 5) }
        val added = ArchiveRecord.sms("phone:sms:1", 2, null, null, "test", 1, true, -1)
        val manifest = calls.sortedBy { it.sourceId }.joinToString("") { "${it.sourceId}\t${it.revision}\n" }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(manifest.toByteArray()).joinToString("") { "%02x".format(it) }
        val journal = object : ArchiveJournal {
            override fun known(archive: String) = calls.map { it.identity() }
        }
        val remote = object : ArchiveRemote {
            override val snapshot = ArchiveSnapshot("archive", digest, 1)
            override suspend fun identity() = "archive"
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>): List<JsonObject> {
                assertEquals(listOf(added), records)
                return listOf(buildJsonObject { put("source_id", added.sourceId); put("revision", JsonNull); put("ambiguous", false) })
            }
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String,String?>): JsonObject {
                assertEquals(listOf(added), records)
                return buildJsonObject { put("accepted", JsonArray(listOf(added.identity()))); put("acknowledged_at", "2026-01-01T00:00:00Z") }
            }
        }
        val events = mutableListOf<Pair<String, Int>>()
        val engine = ArchiveEngine(remote, { category, consume ->
            val records = if (category == "calls") calls else listOf(added)
            records.chunked(64).forEach { consume(ArchivePage(it, 0)) }
        }, { stage, count -> events.add(stage to count) }, { rows, _ -> assertEquals(listOf(added), rows) }, journal)
        assertEquals(1, engine.sync("retry", setOf("calls", "sms")).confirmed)
        assertTrue("AMBIGUOUS" to 1 in events)
        assertEquals(listOf("RECONCILING" to 1), events.filter { it.first == "RECONCILING" })
    }

    @Test fun `resume reaches SMS without requiring a second pass over confirmed calls`() = runBlocking {
        val calls = (1..1500).map { ArchiveRecord.call("phone:calls:$it", 1, null, null, "incoming", 5) }
        val sms = ArchiveRecord.sms("phone:sms:1", 2, null, null, "test", 1, true, -1)
        val journal = object : ArchiveJournal {
            override fun known(archive: String) = calls.map { JsonObject(it.identity() + ("category" to JsonPrimitive("calls"))) }
            override fun observed(archive: String, records: List<ArchiveRecord>) {
                assertTrue("already recorded calls rewritten", records.none { it in calls })
            }
        }
        val checked = mutableSetOf<String>()
        val remote = object : ArchiveRemote {
            override suspend fun identity() = "archive"
            override suspend fun reconcileFingerprints(archiveId: String, fingerprints: List<JsonObject>) = fingerprints.map {
                assertTrue("duplicate reconciliation", checked.add(it.getValue("source_id").jsonPrimitive.content))
                JsonObject(it + ("ambiguous" to JsonPrimitive(false)))
            }
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>) =
                reconcileFingerprints(archiveId, records.map { it.identity() })
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject = error("unexpected upload")
        }
        val engine = ArchiveEngine(remote, { category, consume ->
            val records = if (category == "calls") calls else listOf(sms)
            records.chunked(64).forEach { consume(ArchivePage(it, 0)) }
        }, { _, _ -> }, { _, _ -> fail() }, journal)
        assertEquals("up_to_date", engine.sync("resume", setOf("calls", "sms")).outcome)
        assertEquals(calls.size + 1, checked.size)
    }

    @Test fun `provider failure still sends other category and repeat scan reconciles every record`() = runBlocking {
        val item = ArchiveRecord.sms("phone:sms:1", 0, null, null, "draft", 3, false, -1)
        var stored = false
        var uploads = 0
        var reconciles = 0
        var confirmed = 0
        val remote = object : ArchiveRemote {
            override suspend fun identity() = "archive"
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>): List<JsonObject> {
                reconciles++
                return records.map { buildJsonObject { put("source_id", it.sourceId); put("revision", if(stored) it.revision else null); put("present", stored); put("ambiguous", false) } }
            }
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject {
                uploads++; stored = true
                return buildJsonObject {
                    put("archive_id", archiveId); put("batch_id", batchId)
                    put("acknowledged_at", "2026-01-01T00:00:00Z")
                    put("accepted", JsonArray(records.map { buildJsonObject {
                        put("source_id", it.sourceId); put("revision", it.revision); put("ambiguous", false)
                    } }))
                }
            }
        }
        val events = mutableListOf<String>()
        val engine = ArchiveEngine(remote, { category, consume ->
            if(category == "calls") throw ArchiveFailure(ArchiveError.PROVIDER)
            consume(ArchivePage(listOf(item),0))
        }, { stage, _ -> events += stage }, { records, _ -> confirmed += records.size })
        assertEquals("partial", engine.sync("first", setOf("calls", "sms")).outcome)
        assertTrue(events.toString(), events.contains("CALLS_READ_FAILED"))
        assertEquals(1, confirmed)
        assertEquals("up_to_date", engine.sync("second", setOf("sms")).outcome)
        assertEquals(1, uploads)
        assertEquals(2, reconciles)
        assertEquals(1, confirmed)
    }
}
