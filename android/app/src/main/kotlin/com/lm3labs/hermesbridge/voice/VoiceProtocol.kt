package com.lm3labs.hermesbridge.voice

import kotlinx.serialization.json.*

/** Adapted from Nous Research Hermes voice-live.ts; see assets/voice-notices.txt. */
class VoiceTranscript {
    private data class Fragment(val role: String, val text: String, val endMs: Long)
    private val fragments = ArrayDeque<Fragment>()
    fun add(role: String, text: String, endMs: Long) {
        if (role !in setOf("user", "assistant") || text.isEmpty()) return
        fragments.addLast(Fragment(role, text.take(1200), endMs))
        while (fragments.size > 80 || (fragments.firstOrNull()?.endMs ?: endMs) < endMs - 300_000) {
            fragments.removeFirst()
        }
    }
    fun turns(): List<Pair<String, String>> {
        val turns = mutableListOf<Pair<String, String>>()
        for (f in fragments) {
            if (turns.lastOrNull()?.first == f.role) {
                val last = turns.removeAt(turns.lastIndex)
                turns.add(f.role to (last.second + f.text))
            } else turns.add(f.role to f.text)
        }
        return turns.map { it.first to it.second.replace(Regex("\\s+"), " ").trim() }
    }
    fun prompt(): String = turns().lastOrNull { it.first == "user" }?.second?.takeLast(4000).orEmpty()
    fun context(): String = turns().joinToString("\n") {
        "${if (it.first == "user") "User" else "Voice assistant"}: ${it.second}"
    }.takeLast(6000)
    fun clear() = fragments.clear()
}

object VoiceProtocol {
    fun rpc(id: String, method: String, profile: String, sessionId: String? = null,
            fields: JsonObject = buildJsonObject {}): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("method", method)
        putJsonObject("params") {
            put("profile", profile)
            sessionId?.let { put("session_id", it) }
            fields.forEach { (k, v) -> put(k, v) }
        }
    }
    fun prompt(id: String, sessionId: String, profile: String, transcript: VoiceTranscript) =
        rpc(id, "prompt.submit", profile, sessionId, buildJsonObject {
            put("text", transcript.prompt()); put("voice_context", transcript.context()); put("surface", "voice-live")
        })
}

internal fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: buildJsonObject {}
