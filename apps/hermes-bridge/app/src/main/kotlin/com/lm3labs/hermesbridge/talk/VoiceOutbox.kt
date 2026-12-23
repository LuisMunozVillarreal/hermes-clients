package com.lm3labs.hermesbridge.talk

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal const val MAX_NOTE_BYTES = 8L * 1024 * 1024

private fun fingerprint(origin: String): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(origin.toByteArray()))

internal data class VoiceNote(val id: UUID, val file: File) {
    fun forOrigin(origin: String) = file.name == "$id.${fingerprint(origin)}.m4a"
}

/** A single atomic rename publishes both the audio and the retry identity. */
internal class VoiceOutbox(noBackupDir: File) {
    private val directory = File(noBackupDir, "talk").apply { check(isDirectory || mkdir()) }
    val draft = File(directory, "recording.part")

    fun pending(): VoiceNote? {
        val files = checkNotNull(directory.listFiles { f -> f.extension == "m4a" })
        if (files.isEmpty()) return null
        val file = files.single()
        return VoiceNote(UUID.fromString(file.name.substringBefore('.')), file)
    }

    fun finalizeNote(origin: String): VoiceNote {
        check(pending() == null)
        require(draft.length() in 1..MAX_NOTE_BYTES)
        val id = UUID.randomUUID()
        val file = File(directory, "$id.${fingerprint(origin)}.m4a")
        check(draft.renameTo(file))
        return VoiceNote(id, file)
    }
}
