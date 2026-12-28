package com.lm3labs.hermesbridge.archive

import kotlinx.coroutines.*
import kotlinx.serialization.json.*

data class ArchiveSnapshot(val archiveId: String, val digest: String, val ambiguousCount: Int) {
    fun matches(archive: String, known: List<JsonObject>): Boolean {
        if (archive != archiveId || ambiguousCount !in 0..known.size) return false
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        for (record in known.sortedBy { it.getValue("source_id").jsonPrimitive.content }) {
            val id = record.getValue("source_id").jsonPrimitive.content
            val revision = record.getValue("revision").jsonPrimitive.content
            hash.update("$id\t$revision\n".toByteArray())
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == digest
    }
}

interface ArchiveRemote {
    val snapshot: ArchiveSnapshot? get() = null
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
                    private val journal: ArchiveJournal = object : ArchiveJournal {},
                    private val skippedRecord: suspend (SkippedRecord) -> Unit = {}) {
    suspend fun sync(attempt: String, categories: Set<String>): ArchiveResult {
        val archive = remote.identity()
        var confirmed = 0
        var skipped = 0
        var batch = 0
        val pending = journal.pending(archive).groupBy { it.getValue("source_id") }
        for (group in pending.values.chunked(64)) {
            val identities = group.map { it.first() }
            currentCoroutineContext().ensureActive()
            event("RECONCILING", identities.size)
            val state = remote.reconcileFingerprints(archive, identities)
            journal.recovered(archive, group.flatten().filter { identity -> state.any {
                it["source_id"] == identity["source_id"] && it["revision"] == identity["revision"]
            } })
        }
        val gaps = mutableMapOf<String, String?>()
        // Only reuse confirmations obtained in this run, never a prior local checkpoint.
        val verified = mutableMapOf<String, String>()
        val known = journal.known(archive)
        val snapshot = remote.snapshot
        if (snapshot != null && snapshot.matches(archive, known)) {
            // The authenticated receiver confirmed every revision, including any recovered writes.
            if (snapshot.ambiguousCount > 0) event("AMBIGUOUS", snapshot.ambiguousCount)
            for (row in known) verified[row.getValue("source_id").jsonPrimitive.content] = row.getValue("revision").jsonPrimitive.content
        } else for (identities in known.chunked(128)) {
            currentCoroutineContext().ensureActive()
            event("RECONCILING", identities.size)
            val state = remote.reconcileFingerprints(archive, identities)
            identities.forEach { identity ->
                val id = identity.getValue("source_id").jsonPrimitive.content
                val match = state.firstOrNull { it["source_id"] == identity["source_id"] && it["revision"] == identity["revision"] }
                if (match == null) gaps[id] = identity["category"]?.jsonPrimitive?.content
                else if (match["ambiguous"]?.jsonPrimitive?.booleanOrNull == false)
                    verified[id] = identity.getValue("revision").jsonPrimitive.content
            }
        }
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
                    // Skip duplicate network requests and Keystore writes for unchanged rows.
                    // New, changed, missing and ambiguous records still take the full path.
                    currentCoroutineContext().ensureActive()
                    val unchecked = page.records.filterNot { record ->
                        verified[record.sourceId]?.let { it == record.revision } ?: false
                    }
                    for(records in unchecked.chunked(64)) {
                        currentCoroutineContext().ensureActive()
                        event("RECONCILING",records.size)
                        val state = remote.reconcile(archive,records)
                        val ambiguous = state.count { it["ambiguous"]!!.jsonPrimitive.boolean }
                        if(ambiguous > 0) event("AMBIGUOUS", ambiguous)
                        val expected = state.associate { it["source_id"]!!.jsonPrimitive.content to it["revision"]!!.jsonPrimitive.contentOrNull }
                        val present = records.filter { expected[it.sourceId] == it.revision }
                        journal.observed(archive, present)
                        present.forEach { gaps.remove(it.sourceId) }
                        val changed = records.filter { expected[it.sourceId] != it.revision }
                        if(changed.isNotEmpty()) {
                            event("UPLOADING",changed.size)
                            journal.sending(archive, changed)
                            val ack = remote.upload(archive,"$attempt:${batch++}",changed,expected)
                            // The remote implementation verifies exact IDs/revisions before returning.
                            acknowledge(changed,ack["acknowledged_at"]!!.jsonPrimitive.content)
                            val ambiguousAck = ack["accepted"]!!.jsonArray.count { it.jsonObject["ambiguous"]?.jsonPrimitive?.boolean == true }
                            if (ambiguousAck > 0) event("AMBIGUOUS", ambiguousAck)
                            changed.forEach { gaps.remove(it.sourceId) }
                            confirmed += changed.size
                            event("ACKNOWLEDGED",changed.size)
                        }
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
        if (gaps.isNotEmpty()) {
            event("ARCHIVE_GAP", gaps.size)
            if (gaps.values.any { it == null }) complete.clear() else complete.removeAll(gaps.values.toSet())
        }
        val uncertain = journal.pending(archive)
        if (uncertain.isNotEmpty()) {
            event("UNCERTAIN", uncertain.size)
            complete.removeAll(uncertain.mapNotNull { it["category"]?.jsonPrimitive?.content }.toSet())
        }
        val outcome = when {
            uncertain.isNotEmpty() -> "partial"
            gaps.isNotEmpty() -> "partial"
            complete.isEmpty() && confirmed == 0 -> "failed"
            complete.size != categories.size || skipped > 0 -> "partial"
            confirmed == 0 -> "up_to_date"
            else -> "successful"
        }
        return ArchiveResult(outcome, complete, confirmed, skipped)
    }
}
