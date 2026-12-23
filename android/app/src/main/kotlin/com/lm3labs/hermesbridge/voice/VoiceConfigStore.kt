package com.lm3labs.hermesbridge.voice

import android.annotation.SuppressLint
import android.content.Context
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.TokenProtector

/** Separate preferences, Keystore alias and authorization from phone-data ingestion. */
@SuppressLint("UseKtx") // commit's Boolean is required before reporting a durable save.
class VoiceConfigStore(context: Context, private val protector: TokenProtector =
    AndroidKeystoreTokenProtector("bridge_voice_gateway_v1")) {
    private val prefs = context.getSharedPreferences("bridge_voice", Context.MODE_PRIVATE)
    fun metadata(): Pair<String, String> = snapshot().let { it.origin to it.profile }
    fun load(): VoiceConfig? = runCatching {
        val stored = snapshot()
        val envelope = stored.envelope ?: return null
        VoiceConfig(stored.origin, stored.profile, protector.decrypt(envelope))
    }.getOrNull() // Keep ciphertext on transient Keystore failure.

    private class Snapshot(val origin: String, val profile: String, val envelope: String?)
    private fun snapshot(): Snapshot {
        // SharedPreferences copies its map atomically; crypto must not block mutations.
        val values = prefs.all
        return Snapshot(values["origin"] as? String ?: "", values["profile"] as? String ?: "default",
            values["credential"] as? String)
    }
    // Reserve at user-action acceptance, before dispatching synchronous IO work.
    fun beginMutation(): Long = synchronized(mutationLock) { ++mutationGeneration }
    fun save(origin: String, profile: String, token: String, mutation: Long = beginMutation()): Boolean = runCatching {
        val stored = if (token.isBlank()) snapshot() else null
        val old = stored?.let {
            VoiceConfig(it.origin, it.profile, protector.decrypt(it.envelope ?: return false))
        }
        if (old != null && old.origin != origin) return false
        val config = VoiceConfig(origin, profile, if (old != null) old.token else token)
        // Reuse only the captured envelope whose plaintext was just validated.
        val envelope = stored?.envelope ?: protector.encrypt(config.token)
        // Encryption/decryption can outlive coroutine cancellation. Keep it outside
        // the lock so newer actions need not wait for it, then validate atomically with commit.
        synchronized(mutationLock) {
            if (mutation != mutationGeneration) return false
            prefs.edit().putString("origin", config.origin).putString("profile", config.profile)
                .putString("credential", envelope).commit()
        }
    }.getOrDefault(false)
    fun clear(mutation: Long = beginMutation()): Boolean = synchronized(mutationLock) {
        if (mutation != mutationGeneration) return false
        prefs.edit().clear().commit()
    }

    private companion object {
        // Shared across store/activity instances; old IO can survive activity recreation.
        val mutationLock = Any()
        var mutationGeneration = 0L
    }
}
