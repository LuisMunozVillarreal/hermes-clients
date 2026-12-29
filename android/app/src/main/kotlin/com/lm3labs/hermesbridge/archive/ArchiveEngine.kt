package com.lm3labs.hermesbridge.archive

import kotlinx.coroutines.*
import kotlinx.serialization.json.*

interface ArchiveRemote {
    val latest: Map<String, LatestRecord?> get() = emptyMap()
    suspend fun identity(): String
    suspend fun reconcileFingerprints(archiveId: String, fingerprints: List<JsonObject>): List<JsonObject> = throw ArchiveFailure(ArchiveError.UNSUPPORTED)
    suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>): List<JsonObject>
    suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String,String?>): JsonObject
}
data class ArchiveResult(val outcome: String, val completeCategories: Set<String>, val confirmed: Int, val skipped: Int)
class ArchiveEngine(private val remote: ArchiveRemote,
                    private val source: suspend (String, suspend (ArchivePage) -> Unit) -> Unit,
                    private val event: suspend (String, Int) -> Unit,
                    private val acknowledge: suspend (List<ArchiveRecord>, String) -> Unit,
                    private val skippedRecord: suspend (SkippedRecord) -> Unit = {}) {
    suspend fun sync(attempt: String, categories: Set<String>): ArchiveResult {
        val archive = remote.identity()
        var confirmed = 0
        var skipped = 0
        var batch = 0
        val complete = mutableSetOf<String>()
        for(category in categories) {
            currentCoroutineContext().ensureActive()
            var categorySkipped = 0
            try {
                event("READING", 0)
                source(category) { page ->
                    categorySkipped += page.skipped; skipped += page.skipped
                    if(page.skipped > 0) event("SKIPPED",page.skipped)
                    page.skippedRecords.forEach { skipped ->
                        skippedRecord(skipped)
                        event("SKIP_${skipped.reason.name}", 1)
                    }
                    for (records in page.records.chunked(64)) {
                        currentCoroutineContext().ensureActive()
                        event("UPLOADING", records.size)
                        val ack = remote.upload(archive, "$attempt:${batch++}", records,
                            records.associate { it.sourceId to null })
                        acknowledge(records, ack["acknowledged_at"]!!.jsonPrimitive.content)
                        val ambiguous = ack["accepted"]!!.jsonArray.count {
                            it.jsonObject["ambiguous"]?.jsonPrimitive?.boolean == true
                        }
                        if (ambiguous > 0) event("AMBIGUOUS", ambiguous)
                        confirmed += records.size
                        event("ACKNOWLEDGED", records.size)
                    }
                }
                if(categorySkipped == 0) complete.add(category)
                else event("${category.uppercase()}_READ_FAILED", categorySkipped)
            } catch(e: ArchiveFailure) {
                if(e.reason != ArchiveError.PROVIDER) throw e
                event("READ_FAILED",0)
                event("${category.uppercase()}_READ_FAILED",0)
            }
        }
        val outcome = when {
            complete.isEmpty() && confirmed == 0 -> "failed"
            complete.size != categories.size || skipped > 0 -> "partial"
            confirmed == 0 -> "up_to_date"
            else -> "successful"
        }
        return ArchiveResult(outcome, complete, confirmed, skipped)
    }
}