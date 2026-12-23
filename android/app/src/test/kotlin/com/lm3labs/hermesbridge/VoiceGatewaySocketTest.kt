package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import org.junit.Assert.*
import org.junit.Test

/** Local TLS/WebSocket contract fixtures, never a provider session or a real gateway credential. */
class VoiceGatewaySocketTest {
    private fun clientAndServer(): Pair<OkHttpClient, MockWebServer> {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val server = MockWebServer(); server.useHttps(serverTls.sslSocketFactory(), false); server.start()
        return OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build() to server
    }
    @Test fun `single use authenticated ticket opens profile scoped chat and newline event stream`() = runBlocking {
        val (client, server) = clientAndServer()
        val requests = Channel<JsonObject>(Channel.UNLIMITED)
        val frames = Channel<JsonObject>(Channel.UNLIMITED)
        var failed = false
        val gateway = VoiceGateway(VoiceConfig(server.url("/").toString().removeSuffix("/"), "work", "test-only-gateway-token-not-real-1234"), this,
            { frames.trySend(it) }, { failed = true }, client)
        try {
            server.enqueue(MockResponse().setBody("""{"ticket":"single-use-test-ticket","ttl_seconds":30}"""))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val request = Json.parseToJsonElement(text).jsonObject
                    requests.trySend(request)
                    if (request["method"]?.jsonPrimitive?.content == "client.capabilities") {
                        webSocket.send(buildJsonObject {
                            put("jsonrpc", "2.0"); put("id", request.getValue("id"))
                            putJsonObject("result") { putJsonArray("server_requests") { add("approval"); add("clarify") } }
                        }.toString())
                    }
                    if (request["method"]?.jsonPrimitive?.content == "session.create") {
                        webSocket.send(buildJsonObject {
                            put("jsonrpc", "2.0"); put("id", request.getValue("id"))
                            putJsonObject("result") { put("session_id", "owned-runtime"); put("stored_session_id", "owned-stored") }
                        }.toString())
                        webSocket.send("""{"method":"event","params":{"type":"message.delta","session_id":"owned-runtime","payload":{"text":"hello"}}}""" + "\n" +
                            """{"method":"event","params":{"type":"message.complete","session_id":"owned-runtime","payload":{"text":"hello","status":"complete"}}}""")
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            }))
            assertEquals("owned-runtime", withTimeout(5000) { gateway.connect() })
            val capabilities = withTimeout(5000) { requests.receive() }
            assertEquals("client.capabilities", capabilities["method"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), capabilities["params"]!!.jsonObject["server_requests"])
            val create = withTimeout(5000) { requests.receive() }
            assertEquals("session.create", create["method"]!!.jsonPrimitive.content)
            assertEquals("work", create["params"]!!.jsonObject["profile"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), create["params"]!!.jsonObject["close_on_disconnect"])
            val received = mutableListOf<JsonObject>()
            withTimeout(5000) { while (received.none { it["params"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "message.complete" }) received.add(frames.receive()) }
            assertEquals(1, received.count { it["params"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "message.delta" })
            val auth = server.takeRequest(); val upgrade = server.takeRequest()
            assertEquals("/api/auth/ws-ticket?profile=work", auth.path)
            assertNotNull(auth.getHeader("Authorization"))
            assertEquals("/api/ws?profile=work&ticket=single-use-test-ticket", upgrade.path)
            assertNull(upgrade.getHeader("Authorization"))
            gateway.close("owned-runtime")
            val interrupt = withTimeout(5000) { requests.receive() }
            val close = withTimeout(5000) { requests.receive() }
            assertEquals("session.interrupt", interrupt["method"]!!.jsonPrimitive.content)
            assertEquals("session.close", close["method"]!!.jsonPrimitive.content)
            assertEquals("owned-runtime", close["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
            assertFalse(failed)
        } finally { gateway.close(); server.shutdown() }
    }
    @Test fun `HTTP errors are redacted and redirects are not followed`() = runBlocking {
        val (client, server) = clientAndServer()
        val gateway = VoiceGateway(VoiceConfig(server.url("/").toString().removeSuffix("/"), "work", "test-only-gateway-token-not-real-1234"), this, {}, {}, client)
        try {
            server.enqueue(MockResponse().setResponseCode(401).setBody("private upstream message"))
            val denied = runCatching { gateway.checkStatus() }.exceptionOrNull()
            assertTrue(denied is VoiceFailure); assertFalse(denied!!.message!!.contains("private"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
            val redirect = runCatching { gateway.checkStatus() }.exceptionOrNull()
            assertTrue(redirect is VoiceFailure)
            assertEquals(2, server.requestCount)
        } finally { gateway.close(); server.shutdown() }
    }
}
