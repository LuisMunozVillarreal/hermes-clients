package com.lm3labs.hermesbridge.voice

import com.lm3labs.hermesbridge.data.normalizeHttpsOrigin
import com.lm3labs.hermesbridge.data.isValidBearerToken

/** Deliberately not a data class: toString must not disclose the credential. */
class VoiceConfig(val origin: String, val profile: String, internal val token: String) {
    init {
        val validated = normalizeHttpsOrigin(origin)
        require(validated.isValid && validated.normalized == origin) { "Use an HTTPS gateway origin without a path." }
        require(Regex("[A-Za-z0-9_-]{1,64}").matches(profile)) { "Enter a valid gateway profile name." }
        require(isValidBearerToken(token) && token == token.trim()) { "Enter a valid gateway access token." }
    }
}
