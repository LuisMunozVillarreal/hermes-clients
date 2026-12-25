package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverProgressTest {
    @Test fun `candidate compares known pending and current fingerprints without uploading or mutating journal`() = runBlocking {
        val known = (1..130).map { ArchiveRecord.sms("phone:sms:$it", 1, null, null, "private", 3, false, -1) }
        val current = ArchiveRecord.sms("phone:sms:current", 2, "private-number", null, "private-body", 1, false, -1)
        val requests = mutableListOf<List<JsonObject>>()
        val remote = object : ArchiveRemote {
            override suspend fun identity() = "authenticated-archive"
            override suspend fun reconcileFingerprints(archiveId: String, fingerprints: List<JsonObject>): List<JsonObject> {
                assertEquals("authenticated-archive", archiveId)
                assertTrue(fingerprints.size <= 64)
                requests += fingerprints
                return fingerprints
            }
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>) = reconcileFingerprints(archiveId, records.map { it.identity() })
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject = error("Save must not upload")
        }
        val journal = object : ArchiveJournal {
            override fun known(archive: String): List<JsonObject> { assertEquals("authenticated-archive", archive); return known.dropLast(1).map { it.identity() } }
            override fun pending(archive: String) = listOf(known.last().identity())
            override fun observed(archive: String, records: List<ArchiveRecord>) = error("no candidate commit")
            override fun recovered(archive: String, identities: List<JsonObject>) = error("no history rewrite")
        }
        val categories = mutableListOf<String>()
        validateReceiverProgress(remote, journal, setOf("sms")) { category, consume ->
            categories += category; consume(ArchivePage(listOf(current), 0))
        }
        assertEquals(listOf("sms"), categories)
        assertEquals((known + current).map { it.identity() }.toSet(), requests.flatten().toSet())
    }
}
