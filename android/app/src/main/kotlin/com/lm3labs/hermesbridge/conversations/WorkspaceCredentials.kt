package com.lm3labs.hermesbridge.conversations

import android.annotation.SuppressLint
import android.content.SharedPreferences
import com.lm3labs.hermesbridge.data.TokenProtector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The plain address is only a form hint, never authority for a stored token. */
internal class WorkspaceCredentials(private val prefs: SharedPreferences, private val protector: TokenProtector) {
    val address get() = prefs.all[ADDRESS] as? String
    val hasCredential get() = prefs.contains(CREDENTIAL)

    internal class Login(val origin: String, val token: String)

    suspend fun read(): Login = withContext(Dispatchers.IO) {
        val snapshot = prefs.all
        val payload = JSONObject(protector.decrypt(snapshot[CREDENTIAL] as String))
        val origin = payload.getString("origin")
        val token = payload.getString("token")
        require(origin == snapshot[ADDRESS] && token.isNotBlank())
        Login(origin, token)
    }

    @SuppressLint("ApplySharedPref") // Do not report a durable login until the write succeeds.
    suspend fun save(origin: String, token: String): Boolean {
        val request = synchronized(lock) { ++generation }
        return withContext(Dispatchers.IO) {
            val encrypted = try {
                protector.encrypt(JSONObject().put("origin", origin).put("token", token).toString())
            } catch (_: Exception) {
                // A new validated session must not leave a previous account set to auto-connect.
                null
            }
            synchronized(lock) {
                ensureActive()
                if (generation != request) return@synchronized false
                val written = prefs.edit().putString(ADDRESS, origin).putString(CREDENTIAL, encrypted).commit()
                if (!written) prefs.edit().remove(CREDENTIAL).apply()
                written && encrypted != null
            }
        }
    }

    fun clear(forgetAddress: Boolean = false) = synchronized(lock) {
        generation++
        val edit = prefs.edit().remove(CREDENTIAL)
        if (forgetAddress) edit.remove(ADDRESS)
        edit.apply()
    }

    private companion object {
        const val ADDRESS = "address"
        const val CREDENTIAL = "encrypted_login"
        val lock = Any()
        var generation = 0L
    }
}
