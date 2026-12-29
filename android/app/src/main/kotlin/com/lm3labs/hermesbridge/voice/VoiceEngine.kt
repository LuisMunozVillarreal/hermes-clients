package com.lm3labs.hermesbridge.voice

import kotlinx.serialization.json.*

/** Main-thread confined. A dedicated runtime session prevents unrelated chat turns leaking into speech. */
class VoiceEngine(
    private val sessionId: String,
    private val profile: String,
    private val sendRpc: (JsonObject) -> Unit,
    private val sendLive: (JsonObject) -> Unit,
    private val notice: (String) -> Unit,
) {
    val transcript = VoiceTranscript()
    var closed = false
        private set
    private var sequence = 0
    private var delegation: String? = null
    val busy: Boolean get() = delegation != null
    private var queued: Pair<String, JsonObject>? = null
    private var promptRequest: String? = null
    private var text = ""
    private var spoken = 0
    private val seen = LinkedHashSet<String>()
    private fun id() = "bridge-${++sequence}"

    fun live(event: JsonObject) {
        if (closed) return
        when (event.text("type")) {
            "session.input_transcript.delta", "session.output_transcript.delta" -> transcript.add(
                if (event.text("type").contains("input")) "user" else "assistant",
                event.text("delta"), event.text("end_ms").toLongOrNull() ?: 0,
            )
            "session.delegation.created" -> {
                val next = event.obj("delegation").text("id")
                if (next.isBlank() || next.length > 256 || next in seen) return
                // Bound IDs; ending is safer than accepting a replay after evicting its ID.
                if (seen.size >= 1000) { fail("Voice session limit reached. Start a new conversation."); return }
                seen.add(next)
                if (transcript.prompt().isBlank()) {
                    append("session.commentary.append", next, "I did not catch that request. Please repeat it.")
                    return
                }
                val request = VoiceProtocol.prompt(id(), sessionId, profile, transcript)
                if (delegation == null) submit(next, request) else {
                    val alreadyWaiting = queued != null
                    queued = next to request
                    if (!alreadyWaiting) sendRpc(VoiceProtocol.rpc(id(), "session.interrupt", profile, sessionId))
                }
            }
            "session.closed" -> fail("Voice session ended.")
            "error" -> if (event.obj("error").text("code") != "context_injection_incomplete") {
                fail("Voice provider reported an error. Session ended.")
            }
        }
    }

    private fun submit(next: String, request: JsonObject) {
        delegation = next; promptRequest = request.text("id"); text = ""; spoken = 0
        sendRpc(request)
    }

    fun gateway(frame: JsonObject) {
        if (closed) return
        val method = frame.text("method")
        if (method.isNotBlank() && frame.containsKey("id")) {
            // This first slice never grants approvals or collects secrets via speech.
            val params = frame.obj("params")
            val owned = params.text("session_id") == sessionId &&
                (!params.containsKey("profile") || params.text("profile") == profile)
            sendRpc(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", frame.getValue("id"))
                if (method == "approval" && owned) putJsonObject("result") { put("choice", "deny") }
                else putJsonObject("error") { put("code", -32601); put("message", "Unsupported on Hermes Bridge voice") }
            })
            if (owned) fail("An approval or interactive request needs the Hermes desktop. Request denied; voice ended.")
            return
        }
        if (frame.text("id") == promptRequest && frame.containsKey("error")) {
            fail("Hermes rejected the delegated request. Voice ended."); return
        }
        if (method != "event") return
        val params = frame.obj("params")
        if (params.text("session_id") != sessionId) return
        if (params.containsKey("profile") && params.text("profile") != profile) return
        val payload = params.obj("payload")
        if (params.text("type") == "error") { fail("Hermes session failed. Voice ended."); return }
        val active = delegation ?: return
        when (params.text("type")) {
            "message.delta" -> if (queued == null) {
                text += payload.text("text")
                if (text.length > 100_000) { fail("Hermes response exceeded the voice limit."); return }
                flush(active, false)
            }
            "message.interim" -> if (queued == null) {
                if (text.isEmpty()) text = payload.text("text")
                flush(active, true); text = ""; spoken = 0
            }
            "tool.start" -> if (queued == null) append("session.thinking.append", active, "Hermes is using a tool. Not done yet.")
            "message.complete" -> {
                if (queued == null) {
                    if (payload.text("status") in setOf("error", "interrupted")) {
                        append("session.thinking.append", active, "Hermes did not complete that request.")
                    } else {
                        val final = payload.text("text")
                        if (text.isEmpty() || final.startsWith(text)) text = final.take(100_000)
                        flush(active, true)
                    }
                }
                delegation = null; promptRequest = null
                val next = queued; queued = null
                if (next != null) submit(next.first, next.second)
            }
        }
    }

    private fun flush(active: String, final: Boolean) {
        val boundary = if (final) text.length else {
            val sentence = Regex("[.!?]\\s").findAll(text).lastOrNull()?.range?.first?.plus(1) ?: spoken
            maxOf(sentence, if (text.length - spoken >= 1400) spoken + 1400 else spoken)
        }
        if (boundary <= spoken) return
        text.substring(spoken, boundary).chunked(1400).forEach { append("session.commentary.append", active, it) }
        spoken = boundary
    }
    private fun append(type: String, active: String, content: String) {
        val clean = content.replace(Regex("\\s+"), " ").trim()
        if (clean.isNotEmpty()) sendLive(buildJsonObject {
            put("type", type); put("delegation_id", active); put("event_id", id()); put("content", clean)
        })
    }
    private fun fail(message: String) { close(); notice(message) }
    fun close() {
        if (closed) return
        closed = true; queued = null; delegation = null; transcript.clear(); text = ""
        sendRpc(VoiceProtocol.rpc(id(), "session.interrupt", profile, sessionId))
    }
}
