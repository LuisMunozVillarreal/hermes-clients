package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.voice.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceEngineTest {
    private val rpc = mutableListOf<JsonObject>()
    private val live = mutableListOf<JsonObject>()
    private val notices = mutableListOf<String>()
    private fun engine() = VoiceEngine("runtime-1", "work", { rpc.add(it) }, { live.add(it) }, { notices.add(it) })
    private fun event(type: String, sid: String = "runtime-1", text: String = "") = buildJsonObject {
        put("method", "event"); putJsonObject("params") {
            put("type", type); put("session_id", sid); putJsonObject("payload") { put("text", text); put("status", "complete") }
        }
    }
    private fun delegate(e: VoiceEngine, id: String) {
        e.live(Json.parseToJsonElement("""{"type":"session.input_transcript.delta","delta":"Check my memory.","end_ms":100}""").jsonObject)
        e.live(Json.parseToJsonElement("""{"type":"session.delegation.created","delegation":{"id":"$id"}}""").jsonObject)
    }
    @Test fun `only owned session replies stream to matching delegation`() {
        val e = engine(); delegate(e, "d1")
        e.gateway(event("message.delta", "foreign", "Secret."))
        assertTrue(live.isEmpty())
        e.gateway(event("message.delta", text = "One sentence. More"))
        assertEquals("One sentence.", live.single()["content"]!!.jsonPrimitive.content)
        assertEquals("d1", live.single()["delegation_id"]!!.jsonPrimitive.content)
        e.gateway(event("message.complete", text = "One sentence. More"))
        assertEquals("More", live.last()["content"]!!.jsonPrimitive.content)
    }
    @Test fun `superseded request waits for old completion and never speaks old reply`() {
        val e = engine(); delegate(e, "d1"); delegate(e, "d2")
        assertEquals(listOf("prompt.submit", "session.interrupt"), rpc.map { it["method"]!!.jsonPrimitive.content })
        e.gateway(event("message.delta", text = "Old answer. "))
        assertTrue(live.isEmpty())
        e.gateway(event("message.complete", text = "Old answer."))
        assertEquals("prompt.submit", rpc.last()["method"]!!.jsonPrimitive.content)
        e.gateway(event("message.complete", text = "New answer."))
        assertEquals("d2", live.single()["delegation_id"]!!.jsonPrimitive.content)
        e.close(); e.gateway(event("message.delta", text = "Late. "))
        assertEquals(1, live.size)
    }
    @Test fun `stale completion does not clear current reply after a duplicate completion`() {
        val e = engine(); delegate(e, "d1")
        e.gateway(event("message.complete", text = "Done."))
        e.gateway(event("message.complete", text = "Duplicate."))
        assertEquals(1, live.size)
        assertEquals("Done.", live.single()["content"]!!.jsonPrimitive.content)
    }
    @Test fun `foreign profile interactive request cannot terminate owned conversation`() {
        val e = engine(); delegate(e, "d1")
        e.gateway(Json.parseToJsonElement("""{"jsonrpc":"2.0","id":"foreign-approval","method":"approval","params":{"session_id":"runtime-1","profile":"other"}}""").jsonObject)
        assertFalse(e.closed)
        assertTrue(notices.isEmpty())
        val response = rpc.first { it["id"]?.jsonPrimitive?.content == "foreign-approval" }
        assertTrue(response.containsKey("error"))
        assertFalse(response.containsKey("result"))
        e.gateway(event("message.complete", text = "Owned result."))
        assertEquals("Owned result.", live.single()["content"]!!.jsonPrimitive.content)
    }

    @Test fun `approval is denied rather than answered from voice or allowed automatically`() {
        val e = engine(); delegate(e, "d1")
        e.gateway(Json.parseToJsonElement("""{"jsonrpc":"2.0","id":"server-approval","method":"approval","params":{"session_id":"runtime-1","request_id":"a1"}}""").jsonObject)
        val denial = rpc.first { it["id"]?.jsonPrimitive?.content == "server-approval" }
        assertEquals("deny", denial["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        assertTrue(notices.any { it.contains("approval", ignoreCase = true) })
        assertTrue(e.closed)
    }
}
