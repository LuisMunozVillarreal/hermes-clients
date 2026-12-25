package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArchiveProtocolTest {
    @Test fun `individual unknown calls and recipientless drafts retain full content`() {
        val call = ArchiveRecord.call("phone:calls:1", 0, null, null, "missed", 0)
        val draft = ArchiveRecord.sms("phone:sms:2", 0, null, null, "x".repeat(5000), 3, false, -1)
        assertEquals("calls", call.data["category"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, call.data["address"])
        assertEquals("unsent", draft.data["direction"]!!.jsonPrimitive.content)
        assertEquals("draft", draft.data["state"]!!.jsonPrimitive.content)
        assertEquals(5000, draft.data["body"]!!.jsonPrimitive.content.length)
        assertEquals(64, draft.revision.length)
        assertNotEquals(draft.revision, ArchiveRecord.sms("phone:sms:2", 0, null, null, "edit", 2, true, 0).revision)
    }

    @Test fun `acknowledgement must name exact batch archive and record revisions`() {
        val item = ArchiveRecord.call("phone:calls:1", 0, null, null, "missed", 0)
        val ack = buildJsonObject {
            put("archive_id", "archive"); put("batch_id", "batch"); put("acknowledged_at", "2026-01-01T00:00:00Z")
            putJsonArray("accepted") { add(buildJsonObject { put("source_id", item.sourceId); put("revision", item.revision); put("ambiguous", false) }) }
        }
        assertEquals(1, verifyArchiveAck(ack, "archive", "batch", listOf(item)).size)
        assertThrows(ArchiveFailure::class.java) { verifyArchiveAck(ack, "wrong", "batch", listOf(item)) }
        assertThrows(ArchiveFailure::class.java) { verifyArchiveAck(ack, "archive", "other", listOf(item)) }
        assertThrows(ArchiveFailure::class.java) { verifyArchiveAck(ack, "archive", "batch", emptyList()) }
    }
}
