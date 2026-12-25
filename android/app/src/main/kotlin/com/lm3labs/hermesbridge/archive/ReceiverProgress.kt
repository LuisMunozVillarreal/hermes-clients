package com.lm3labs.hermesbridge.archive

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.ensureActive

/** Read-only candidate check; neither committed settings nor acknowledged history are changed. */
suspend fun validateReceiverProgress(
    remote: ArchiveRemote,
    journal: ArchiveJournal,
    categories: Set<String>,
    source: suspend (String, suspend (ArchivePage) -> Unit) -> Unit,
) {
    val archive = remote.identity()
    // Validate the protocol even on a fresh install with no permitted provider.
    remote.reconcile(archive, emptyList())
    val batch = mutableListOf<JsonObject>()
    suspend fun flush() {
        if (batch.isEmpty()) return
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        remote.reconcileFingerprints(archive, batch.toList())
        batch.clear()
    }
    for (identity in (journal.known(archive) + journal.pending(archive))
        .distinctBy { it["source_id"] to it["revision"] }) {
        if (batch.size == 64 || batch.any { it["source_id"] == identity["source_id"] }) flush()
        batch.add(identity)
    }
    flush()
    for (category in categories) {
        source(category) { page ->
            for (records in page.records.chunked(64)) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                remote.reconcile(archive, records)
            }
        }
    }
}
