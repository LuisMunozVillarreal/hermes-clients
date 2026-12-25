package com.lm3labs.hermesbridge.archive

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.ensureActive

/** Read-only candidate check; neither committed settings nor acknowledged history are changed. */
suspend fun validateReceiverProgress(
    remote: ArchiveRemote,
    journal: ArchiveJournal,
) {
    val archive = remote.identity()
    // Check the protocol even on a fresh install. Reconcile existing progress here;
    // reading the phone belongs to sync, not to saving credentials.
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
}
