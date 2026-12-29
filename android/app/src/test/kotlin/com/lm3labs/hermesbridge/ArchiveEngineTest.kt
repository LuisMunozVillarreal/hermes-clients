package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArchiveEngineTest {
    @Test fun `provider failure still sends other category and empty repeat sends no requests`() = runBlocking {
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
            if (!stored) consume(ArchivePage(listOf(item),0))
        }, { stage, _ -> events += stage }, { records, _ -> confirmed += records.size })
        assertEquals("partial", engine.sync("first", setOf("calls", "sms")).outcome)
        assertTrue(events.toString(), events.contains("CALLS_READ_FAILED"))
        assertEquals(1, confirmed)
        assertEquals("up_to_date", engine.sync("second", setOf("sms")).outcome)
        assertEquals(1, uploads)
        assertEquals(0, reconciles)
        assertEquals(1, confirmed)
    }
}