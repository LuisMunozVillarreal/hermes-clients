package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerTest {
    private class Backend : VoiceConnection {
        val gate = CompletableDeferred<Unit>()
        var closed = false
        var exchanged = false
        override suspend fun checkStatus() { gate.await() }
        override suspend fun connect() = "runtime-1"
        override suspend fun exchange(sdp: String): VoiceAnswer { exchanged = true; return VoiceAnswer("live-1", "answer") }
        override fun send(frame: JsonObject) = !closed
        override fun close(sessionId: String?) { closed = true }
    }
    private class Media : VoiceMedia {
        var opened = false
        var closed = false
        var muted = false
        override suspend fun offer(): String { opened = true; return "offer" }
        override suspend fun answer(sdp: String) = Unit
        override fun send(frame: JsonObject) = !closed
        override fun mute(value: Boolean) { muted = value }
        override fun close() { closed = true }
    }
    @Test fun `end during readiness cancels startup and ignores late callbacks`() = runTest {
        val backend = Backend(); val media = Media()
        var receive: ((JsonObject) -> Unit)? = null
        val controller = VoiceController(this,
            { _, _, _ -> backend }, { event, _ -> receive = event; media })
        controller.start(VoiceConfig("https://example.com", "default", "test-only-gateway-token-not-real-1234"))
        runCurrent(); controller.end(); backend.gate.complete(Unit); runCurrent()
        receive?.invoke(Json.parseToJsonElement("""{"type":"session.started","session":{"id":"late"}}""").jsonObject)
        runCurrent()
        assertFalse(media.opened); assertTrue(media.closed); assertTrue(backend.closed)
        assertFalse(backend.exchanged); assertFalse(controller.state.value.active)
    }
    @Test fun `foreign completion cannot cancel owned delegation timeout`() = runTest {
        val backend = Backend(); val media = Media(); backend.gate.complete(Unit)
        var live: ((JsonObject) -> Unit)? = null
        var gateway: ((JsonObject) -> Unit)? = null
        val controller = VoiceController(this,
            { _, event, _ -> gateway = event; backend }, { event, _ -> live = event; media })
        controller.start(VoiceConfig("https://example.com", "default", "test-only-gateway-token-not-real-1234"))
        runCurrent()
        live!!(Json.parseToJsonElement("""{"type":"session.started","session":{"id":"live-1"}}""").jsonObject)
        runCurrent()
        live!!(Json.parseToJsonElement("""{"type":"session.input_transcript.delta","delta":"Check this"}""").jsonObject)
        live!!(Json.parseToJsonElement("""{"type":"session.delegation.created","delegation":{"id":"d1"}}""").jsonObject)
        runCurrent()
        gateway!!(Json.parseToJsonElement("""{"method":"event","params":{"type":"message.complete","session_id":"foreign","payload":{"text":"unrelated"}}}""").jsonObject)
        advanceTimeBy(180_001); runCurrent()
        assertFalse(controller.state.value.active)
        assertTrue(controller.state.value.status.contains("timed out"))
        controller.end()
    }
    @Test fun `active start cannot duplicate and mute is applied to microphone`() = runTest {
        val backend = Backend(); val media = Media(); backend.gate.complete(Unit)
        var receive: ((JsonObject) -> Unit)? = null
        var connections = 0
        val controller = VoiceController(this,
            { _, _, _ -> connections++; backend }, { event, _ -> receive = event; media })
        val config = VoiceConfig("https://example.com", "default", "test-only-gateway-token-not-real-1234")
        controller.start(config); controller.start(config); runCurrent()
        receive!!(Json.parseToJsonElement("""{"type":"session.started","session":{"id":"live-1"}}""").jsonObject)
        runCurrent()
        assertEquals(1, connections); assertTrue(controller.state.value.connected)
        controller.toggleMute(); assertTrue(media.muted)
        controller.end(); runCurrent()
        assertTrue(media.closed); assertTrue(backend.closed)
    }
}
