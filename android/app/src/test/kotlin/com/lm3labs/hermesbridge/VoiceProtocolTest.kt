package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.voice.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceProtocolTest {
    @Test fun `separate whitespace deltas preserve word boundaries and context remains bounded`() {
        val transcript = VoiceTranscript()
        transcript.add("user", "remember", 1)
        transcript.add("user", " ", 2)
        transcript.add("user", "this", 3)
        assertEquals("remember this", transcript.prompt())
        repeat(200) { transcript.add("assistant", "x".repeat(1200), it.toLong() + 4) }
        assertTrue(transcript.context().length <= 6000)
        assertEquals("", transcript.prompt())
        transcript.add("user", "new", 400_000)
        assertEquals("User: new", transcript.context())
    }

    @Test fun `delegation uses bounded transcript and exact snake case owner routing`() {
        val transcript = VoiceTranscript()
        transcript.add("user", "Remember ", 0)
        transcript.add("user", "my preference.", 10)
        val request = VoiceProtocol.prompt("req-1", "runtime-1", "work", transcript)
        val params = request["params"]!!.jsonObject
        assertEquals("prompt.submit", request["method"]!!.jsonPrimitive.content)
        assertEquals("runtime-1", params["session_id"]!!.jsonPrimitive.content)
        assertEquals("work", params["profile"]!!.jsonPrimitive.content)
        assertEquals("voice-live", params["surface"]!!.jsonPrimitive.content)
        assertEquals("Remember my preference.", params["text"]!!.jsonPrimitive.content)
        assertEquals("User: Remember my preference.", params["voice_context"]!!.jsonPrimitive.content)
        assertFalse(params.containsKey("voiceContext"))
    }
}
