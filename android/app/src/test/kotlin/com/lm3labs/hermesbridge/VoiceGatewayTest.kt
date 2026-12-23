package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.voice.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class VoiceGatewayTest {
    @Test fun `status and SDP use authenticated owner scoped routes without exposing provider keys`() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val server = MockWebServer(); server.useHttps(serverTls.sslSocketFactory(), false); server.start()
        try {
            val client = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
            val config = VoiceConfig(server.url("/").toString().removeSuffix("/"), "worker", "test-only-token-not-a-real-secret-1234")
            val gateway = VoiceGateway(config, this, {}, {}, client)
            server.enqueue(MockResponse().setBody("""{"ok":true,"mode":"gpt-live","available":true}"""))
            gateway.checkStatus()
            val status = server.takeRequest()
            assertEquals("/api/audio/voice-live/status?profile=worker", status.path)
            assertEquals("Bearer test-only-token-not-a-real-secret-1234", status.getHeader("Authorization"))
            server.enqueue(MockResponse().setBody("""{"ok":true,"session":{"id":"live-1"},"transport":{"type":"webrtc","sdp":"answer\r\n"}}"""))
            assertEquals("answer\r\n", gateway.exchange("offer\r\n").sdp)
            val request = server.takeRequest()
            assertEquals("/api/audio/voice-live/session?profile=worker", request.path)
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("offer\r\n", body["sdp"]!!.jsonPrimitive.content)
            assertEquals(JsonArray(emptyList()), body["history"])
            gateway.close()
        } finally { server.shutdown() }
    }
    @Test fun `invalid origin and profile are rejected before any credential is sent`() {
        for (origin in listOf("http://example.com", "https://user:pass@example.com", "https://example.com/path", "https://example.com?token=x")) {
            assertThrows(IllegalArgumentException::class.java) { VoiceConfig(origin, "default", "test-only-token-not-a-real-secret-1234") }
        }
        assertThrows(IllegalArgumentException::class.java) { VoiceConfig("https://example.com", "../other", "test-only-token-not-a-real-secret-1234") }
    }
}
