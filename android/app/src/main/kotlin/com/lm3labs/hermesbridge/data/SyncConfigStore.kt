package com.lm3labs.hermesbridge.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SyncConfig(val tunnelName: String, val baseOrigin: String, val token: String)
data class SyncConfigMeta(val tunnelName: String, val baseOrigin: String)
data class SyncSaveResult(val saved: Boolean, val paired: Boolean)

private const val PREFS_NAME = "calllog_sync"
private const val PREF_TUNNEL = "tunnel_name"
private const val PREF_ORIGIN = "base_origin"
private const val PREF_TOKEN = "encrypted_token"
private const val KEYS_ALIAS = "calllog_wireguard_token_v1"
private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_BITS = 128
private const val MIN_TOKEN_LENGTH = 32
private const val MAX_TOKEN_LENGTH = 4096
private val BEARER_TOKEN_PATTERN = Regex("^[A-Za-z0-9._~+\\-/]+={0,2}$")

fun isValidBearerToken(token: String): Boolean {
    val trimmed = token.trim()
    return trimmed.length in MIN_TOKEN_LENGTH..MAX_TOKEN_LENGTH && BEARER_TOKEN_PATTERN.matches(trimmed)
}

interface TokenProtector {
    fun encrypt(token: String): String
    fun decrypt(envelope: String): String
}

class AndroidKeystoreTokenProtector internal constructor(
    private val keyAlias: String,
    private val keyBackend: SecretKeyBackend,
) : TokenProtector {
    constructor(keyAlias: String = KEYS_ALIAS) : this(keyAlias, AndroidSecretKeyBackend)

    override fun encrypt(token: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        }
        val encrypted = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        return TokenEnvelopeCodec.encode(cipher.iv, encrypted)
    }

    override fun decrypt(envelope: String): String {
        val decoded = TokenEnvelopeCodec.decode(envelope)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateSecretKey(),
            GCMParameterSpec(GCM_TAG_BITS, decoded.iv),
        )
        return String(cipher.doFinal(decoded.ciphertext), StandardCharsets.UTF_8)
    }

    private fun getOrCreateSecretKey(): SecretKey = synchronized(keyLocks.computeIfAbsent(keyAlias) { Any() }) {
        // Generation replaces an alias. Serialize lookup + creation across instances,
        // including cancelled saves whose synchronous Keystore work can still finish.
        keyBackend.get(keyAlias) ?: keyBackend.generate(keyAlias)
    }

    private companion object {
        // Keep monitors for the process lifetime; removing one could split active users.
        // Cipher operations and preference mutations never hold these monitors.
        val keyLocks = ConcurrentHashMap<String, Any>()
    }
}

internal interface SecretKeyBackend {
    fun get(alias: String): SecretKey?
    fun generate(alias: String): SecretKey
}

private object AndroidSecretKeyBackend : SecretKeyBackend {
    override fun get(alias: String): SecretKey? {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
        keyStore.load(null)
        return keyStore.getKey(alias, null) as SecretKey?
    }

    override fun generate(alias: String): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}

// The KTX edit helper returns Unit; this store needs commit()'s Boolean to fail closed.
@SuppressLint("UseKtx")
class SyncConfigStore(
    context: Context,
    private val tokenProtector: TokenProtector = AndroidKeystoreTokenProtector(),
) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadMeta(): SyncConfigMeta? {
        val snapshot = prefs.all
        val tunnel = (snapshot[PREF_TUNNEL] as? String)?.trim().orEmpty()
        val origin = (snapshot[PREF_ORIGIN] as? String)?.trim()
        return if (origin.isNullOrBlank()) null else SyncConfigMeta(tunnel, origin)
    }

    fun loadForSync(): SyncConfig? {
        val snapshot = prefs.all
        val tunnel = (snapshot[PREF_TUNNEL] as? String)?.trim().orEmpty()
        val origin = (snapshot[PREF_ORIGIN] as? String)?.trim()
        val envelope = snapshot[PREF_TOKEN] as? String
        if (origin.isNullOrBlank() || envelope.isNullOrBlank()) return null
        val validatedOrigin = normalizeHttpsOrigin(origin)
        if (!validatedOrigin.isValid || validatedOrigin.normalized != origin) return null

        val token = runCatching { tokenProtector.decrypt(envelope) }.getOrNull() ?: return null
        return SyncConfig(tunnel, origin, token)
    }

    fun beginMutation(): Long = synchronized(lock) { ++generation }

    fun save(tunnelName: String, baseOrigin: String, token: String, mutation: Long = beginMutation()): SyncSaveResult {
        val tunnel = tunnelName.trim()
        val origin = baseOrigin.trim()
        val trimmedToken = token.trim()
        if (origin.isBlank()) {
            return SyncSaveResult(false, false)
        }
        val envelope = if (trimmedToken.isBlank()) {
            val storedEnvelope = prefs.getString(PREF_TOKEN, null)?.takeIf { it.isNotBlank() }
                ?: return SyncSaveResult(false, false)
            val storedToken = runCatching { tokenProtector.decrypt(storedEnvelope) }.getOrNull()
                ?: return SyncSaveResult(false, false)
            if (!isValidBearerToken(storedToken)) return SyncSaveResult(false, false)
            storedEnvelope
        } else {
            if (!isValidBearerToken(trimmedToken)) return SyncSaveResult(false, false)
            try {
                tokenProtector.encrypt(trimmedToken)
            } catch (_: Exception) {
                return SyncSaveResult(false, false)
            }
        }
        val saved = synchronized(lock) {
            if (mutation != generation) return SyncSaveResult(false, false)
            prefs.edit()
            .putString(PREF_TUNNEL, tunnel)
            .putString(PREF_ORIGIN, origin)
            .putString(PREF_TOKEN, envelope)
            .commit()
        }
        return SyncSaveResult(saved, saved)
    }

    fun clearConfig(): Boolean = synchronized(lock) {
        ++generation
        prefs.edit()
        .remove(PREF_TUNNEL)
        .remove(PREF_ORIGIN)
        .remove(PREF_TOKEN)
        .commit()
    }

    companion object { private val lock = Any(); private var generation = 0L }
}
