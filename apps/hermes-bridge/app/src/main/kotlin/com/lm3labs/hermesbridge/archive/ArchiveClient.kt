package com.lm3labs.hermesbridge.archive

import com.lm3labs.hermesbridge.data.SyncClient
import kotlinx.serialization.json.*

class ArchiveClient(private val transport: SyncClient, private val environment: String) : ArchiveRemote {
    override suspend fun identity(): String {
        val data = transport.archiveRequest("/v2/archive", environment)
        if (data["protocol"]?.jsonPrimitive?.intOrNull != 2 || data["max_batch"]?.jsonPrimitive?.intOrNull != 128)
            throw ArchiveFailure(ArchiveError.UNSUPPORTED)
        if (data["environment"]?.jsonPrimitive?.content != environment) throw ArchiveFailure(ArchiveError.WRONG_ENVIRONMENT)
        return data["archive_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.length <= 128 }
            ?: throw ArchiveFailure(ArchiveError.UNSUPPORTED)
    }
    override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>): List<JsonObject> {
        val data = transport.archiveRequest("/v2/reconcile", environment, buildJsonObject {
            put("archive_id", archiveId); put("records", JsonArray(records.map { it.identity() }))
        }.toString())
        try {
            require(data["archive_id"]!!.jsonPrimitive.content == archiveId)
            val result = data["records"]!!.jsonArray.map { it.jsonObject }
            require(result.size == records.size)
            require(result.map { it["source_id"]!!.jsonPrimitive.content }.toSet() == records.map { it.sourceId }.toSet())
            result.forEach { row ->
                val source = records.single { it.sourceId == row["source_id"]!!.jsonPrimitive.content }
                val revision = row["revision"]!!.jsonPrimitive.contentOrNull
                require(revision == null || Regex("[a-f0-9]{64}").matches(revision))
                require(row["present"]!!.jsonPrimitive.boolean == (revision == source.revision))
                require(row["ambiguous"]!!.jsonPrimitive.booleanOrNull != null)
            }
            return result
        } catch (_: Exception) { throw ArchiveFailure(ArchiveError.INVALID_ACK) }
    }
    override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject {
        val data = transport.archiveRequest("/v2/batches", environment, buildJsonObject {
            put("archive_id", archiveId); put("batch_id", batchId)
            put("records", JsonArray(records.map { it.observation(expected[it.sourceId]) }))
        }.toString())
        verifyArchiveAck(data, archiveId, batchId, records)
        return data
    }
}
