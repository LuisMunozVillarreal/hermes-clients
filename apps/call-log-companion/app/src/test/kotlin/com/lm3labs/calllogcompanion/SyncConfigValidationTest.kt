package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.TokenEnvelopeCodec
import com.lm3labs.calllogcompanion.data.isValidBearerToken
import com.lm3labs.calllogcompanion.ui.defaultPrivateOrigin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.Base64

class SyncConfigValidationTest {
    @Test
    fun `receiver origin is never prefilled with deployment data`() {
        assertEquals("", defaultPrivateOrigin())
    }

    @Test
    fun `bearer token length and HTTP header alphabet are bounded`() {
        assertFalse(isValidBearerToken(""))
        assertFalse(isValidBearerToken("a".repeat(31)))
        assertTrue(isValidBearerToken("  ${"a".repeat(32)}  "))
        assertTrue(isValidBearerToken("a".repeat(4096)))
        assertFalse(isValidBearerToken("a".repeat(4097)))
        assertFalse(isValidBearerToken("a".repeat(16) + "\n" + "a".repeat(16)))
        assertFalse(isValidBearerToken("a".repeat(31) + ":"))
        assertTrue(isValidBearerToken("A_b-9.~+/" + "x".repeat(24) + "=="))
    }

    @Test
    fun `token envelope round trips bounded IV and ciphertext`() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(32) { (it + 1).toByte() }

        val decoded = TokenEnvelopeCodec.decode(TokenEnvelopeCodec.encode(iv, ciphertext))

        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertext, decoded.ciphertext)
    }

    @Test
    fun `token envelope rejects malformed base64 lengths and truncated ciphertext`() {
        val malformed = listOf(
            "not-base64!",
            Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)),
            Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(4 + 12 + 8)
                    .putInt(12)
                    .put(ByteArray(12))
                    .put(ByteArray(8))
                    .array(),
            ),
            Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(4 + 17 + 16)
                    .putInt(17)
                    .put(ByteArray(17))
                    .put(ByteArray(16))
                    .array(),
            ),
        )

        malformed.forEach { encoded ->
            try {
                TokenEnvelopeCodec.decode(encoded)
                throw AssertionError("expected malformed envelope rejection")
            } catch (_: GeneralSecurityException) {
                // Expected.
            }
        }
    }
}
