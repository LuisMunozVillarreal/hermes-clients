package com.lm3labs.hermesbridge.archive

import kotlinx.serialization.json.JsonObject

/** Durable hashes only. This is not a second, unbounded phone-data archive. */
interface ArchiveJournal {
    fun known(archive: String): List<JsonObject> = emptyList()
    fun pending(archive: String): List<JsonObject> = emptyList()
    fun sending(archive: String, records: List<ArchiveRecord>) {}
    fun observed(archive: String, records: List<ArchiveRecord>) {}
    fun recovered(archive: String, identities: List<JsonObject>) {}
}
