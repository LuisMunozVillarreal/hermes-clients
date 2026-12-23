package com.lm3labs.hermesbridge.talk

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class VoiceOutboxTest {
    @get:Rule val root = TemporaryFolder()
    private val origin = "https://receiver.example"
    private fun outbox() = VoiceOutbox(root.root)

    @Test fun `reopen offers one finalized note bound to the original origin with the same id and audio`() {
        val box = outbox()
        box.draft.writeText("interrupted")
        assertNull(outbox().pending())
        box.draft.writeText("voice")
        val note = box.finalizeNote(origin)
        val retry = outbox().pending()!!
        assertEquals(note, retry)
        assertEquals("voice", retry.file.readText())
        assertTrue(retry.forOrigin(origin))
        assertFalse(retry.forOrigin("https://other.example"))
        assertFalse(box.draft.exists())
        box.draft.writeText("other")
        assertThrows(IllegalStateException::class.java) { box.finalizeNote(origin) }
        assertTrue(retry.file.delete())
        assertNull(box.pending())
        assertNotEquals(note.id, box.finalizeNote(origin).id)
    }

    @Test fun `rejects empty and oversized recordings and accepts the exact eight MiB boundary`() {
        val box = outbox()
        RandomAccessFile(box.draft, "rw").use {
            for (invalid in listOf(0L, 8388609L)) {
                it.setLength(invalid)
                assertThrows(IllegalArgumentException::class.java) { box.finalizeNote(origin) }
                assertNull(box.pending())
            }
            it.setLength(8388608L)
        }
        assertEquals(8388608L, box.finalizeNote(origin).file.length())
    }
}
