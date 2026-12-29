package com.lm3labs.hermesbridge.archive

import com.lm3labs.hermesbridge.data.SyncClient
import kotlinx.serialization.json.*

class ArchiveClient(private val transport: SyncClient, private val environment: String, private val device: String? = null) : ArchiveRemote {
    override var latest: Map<String, LatestRecord?> = emptyMap()
        private set

    override suspend fun identity(): String {
        latest = emptyMap()
        val data = transport.archiveRequest("/archive", environment, device = device)
        if (data["max_batch"]?.jsonPrimitive?.intOrNull != 128)
            throw ArchiveFailure(ArchiveError.UNSUPPORTED)
        if (data["environment"]?.jsonPrimitive?.content != environment) throw ArchiveFailure(ArchiveError.WRONG_ENVIRONMENT)
        val archive = data["archive_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.length <= 128 }
            ?: throw ArchiveFailure(ArchiveError.UNSUPPORTED)
        if (device != null) {
            // An old receiver is not an empty archive. Never fall back to scanning the phone.
            val positions = data["latest"] as? JsonObject ?: throw ArchiveFailure(ArchiveError.UNSUPPORTED)
            latest = listOf("calls", "sms").associateWith { category ->
                val value = positions[category]
                if (value === JsonNull) return@associateWith null
                val row = value as? JsonObject ?: throw ArchiveFailure(ArchiveError.UNSUPPORTED)
                fun number(key: String) = (row[key] as? JsonPrimitive)?.takeUnless { it.isString }
                    ?.longOrNull?.takeIf { it >= 0 } ?: throw ArchiveFailure(ArchiveError.UNSUPPORTED)
                LatestRecord(number("timestamp"), number("id"))
            }
        }
        return archive
    }
    override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>): List<JsonObject> =
        reconcileFingerprints(archiveId, records.map { it.identity() })
    override suspend fun reconcileFingerprints(archiveId: String, fingerprints: List<JsonObject>): List<JsonObject> {
        val records = fingerprints.map { JsonObject(it.filterKeys { key -> key in setOf("source_id", "revision") }) }
        val data = transport.archiveRequest("/reconcile", environment, buildJsonObject {
            put("archive_id", archiveId); put("records", JsonArray(records))
        }.toString())
        try {
            require(data["archive_id"]!!.jsonPrimitive.content == archiveId)
            val result = data["records"]!!.jsonArray.map { it.jsonObject }
            require(result.size == records.size)
            require(result.map { it["source_id"]!!.jsonPrimitive.content }.toSet() == records.map { it.getValue("source_id").jsonPrimitive.content }.toSet())
            result.forEach { row ->
                val source = records.single { it["source_id"] == row["source_id"] }
                val revision = row["revision"]!!.jsonPrimitive.contentOrNull
                require(revision == null || Regex("[a-f0-9]{64}").matches(revision))
                require(row["present"]!!.jsonPrimitive.boolean == (revision == source.getValue("revision").jsonPrimitive.content))
                require(row["ambiguous"]!!.jsonPrimitive.booleanOrNull != null)
            }
            return result
        } catch (_: Exception) { throw ArchiveFailure(ArchiveError.INVALID_ACK) }
    }
    override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): JsonObject {
        val data = transport.archiveRequest("/batches", environment, buildJsonObject {
            put("archive_id", archiveId); put("batch_id", batchId)
            put("records", JsonArray(records.map { it.observation(expected[it.sourceId]) }))
        }.toString())
        verifyArchiveAck(data, archiveId, batchId, records)
        return data
    }
}