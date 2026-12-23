package com.lm3labs.hermesbridge.talk

import android.annotation.SuppressLint
import android.content.Context
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.SyncConfig
import com.lm3labs.hermesbridge.data.TokenProtector
import com.lm3labs.hermesbridge.data.isValidBearerToken
import com.lm3labs.hermesbridge.data.normalizeHttpsOrigin

internal class VoiceAccess(val bearer: String, val seconds: Int)

@SuppressLint("UseKtx") // Save has to report a failed disk commit.
internal class TalkSettings(
    context: Context,
    private val protector: TokenProtector = AndroidKeystoreTokenProtector("talk_voice_bearer_v1"),
) {
    private val prefs = context.getSharedPreferences("talk", Context.MODE_PRIVATE)

    fun load(receiver: SyncConfig): VoiceAccess? {
        val snapshot = prefs.all
        val seconds = snapshot["seconds"] as? Int ?: DEFAULT_SILENCE_SECONDS
        val envelope = snapshot["credential"] as? String ?: return null
        val bearer = open(receiver, envelope) ?: return null
        return VoiceAccess(bearer, seconds).takeIf { seconds in silenceRange }
    }

    // The origin is inside the authenticated envelope, not an editable companion field.
    private fun open(receiver: SyncConfig, envelope: String): String? {
        val plain = runCatching { protector.decrypt(envelope) }.getOrNull() ?: return null
        if (plain.substringBefore('\n') != receiver.baseOrigin) return null
        return plain.substringAfter('\n', "").takeIf { valid(receiver, it) }
    }

    private fun valid(receiver: SyncConfig, bearer: String) =
        normalizeHttpsOrigin(receiver.baseOrigin).normalized == receiver.baseOrigin &&
            bearer == bearer.trim() && isValidBearerToken(bearer) && bearer != receiver.token.trim()

    fun beginMutation(): Long = synchronized(lock) { ++revision }

    fun save(receiver: SyncConfig, input: String, seconds: Int, mutation: Long = beginMutation()): Boolean {
        if (seconds !in silenceRange) return false
        val bearer = input.trim()
        val envelope = if (bearer.isEmpty()) {
            val current = prefs.getString("credential", null) ?: return false
            open(receiver, current) ?: return false
            current
        } else {
            if (!valid(receiver, bearer)) return false
            runCatching { protector.encrypt("${receiver.baseOrigin}\n$bearer") }.getOrNull() ?: return false
        }
        return synchronized(lock) {
            mutation == revision && prefs.edit().putString("credential", envelope).putInt("seconds", seconds).commit()
        }
    }

    fun forget(mutation: Long = beginMutation()): Boolean = synchronized(lock) {
        mutation == revision && prefs.edit().clear().commit()
    }

    private companion object {
        val lock = Any()
        var revision = 0L
    }
}
