package com.lm3labs.calllogcompanion.data

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.Base64

private const val MIN_IV_BYTES = 12
private const val MAX_IV_BYTES = 16
private const val GCM_TAG_BYTES = 16
private const val MAX_ENVELOPE_BYTES = 16 * 1024

data class TokenEnvelope(val iv: ByteArray, val ciphertext: ByteArray)

object TokenEnvelopeCodec {
    fun encode(iv: ByteArray, ciphertext: ByteArray): String {
        validate(iv, ciphertext)
        val payload = ByteBuffer.allocate(Int.SIZE_BYTES + iv.size + ciphertext.size)
            .putInt(iv.size)
            .put(iv)
            .put(ciphertext)
            .array()
        return Base64.getEncoder().encodeToString(payload)
    }

    @Throws(GeneralSecurityException::class)
    fun decode(encoded: String): TokenEnvelope {
        val payload = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw GeneralSecurityException("invalid token envelope")
        }
        if (payload.size !in (Int.SIZE_BYTES + MIN_IV_BYTES + GCM_TAG_BYTES)..MAX_ENVELOPE_BYTES) {
            throw GeneralSecurityException("invalid token envelope")
        }
        val buffer = ByteBuffer.wrap(payload)
        val ivLength = buffer.int
        if (ivLength !in MIN_IV_BYTES..MAX_IV_BYTES || buffer.remaining() < ivLength + GCM_TAG_BYTES) {
            throw GeneralSecurityException("invalid token envelope")
        }
        val iv = ByteArray(ivLength).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        validate(iv, ciphertext)
        return TokenEnvelope(iv, ciphertext)
    }

    private fun validate(iv: ByteArray, ciphertext: ByteArray) {
        if (iv.size !in MIN_IV_BYTES..MAX_IV_BYTES || ciphertext.size < GCM_TAG_BYTES) {
            throw GeneralSecurityException("invalid token envelope")
        }
        if (Int.SIZE_BYTES + iv.size + ciphertext.size > MAX_ENVELOPE_BYTES) {
            throw GeneralSecurityException("invalid token envelope")
        }
    }
}
