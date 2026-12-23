package com.lm3labs.hermesbridge.conversations

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ConversationApiTest {
    private val server = MockWebServer()
    private lateinit var api: ConversationApi
    private val token = "synthetic-test-token"

    @Before fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        server.useHttps(keys.sslSocketFactory(), false)
        server.start()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        api = ConversationApi(server.url("/").toString(), token, http)
    }

    @After fun stop() = server.shutdown()

    @Test fun `list uses bearer auth and grants write access only to API and bot room sessions`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{
            "object":"list", "data":[
                {"id":"tip","_lineage_root_id":"root","source":"api_server","title":"Plans"},
                {"id":"room","source":"bot_room","title":null,"preview":"Notes"},
                {"id":"archive","source":"discord","title":"  "},
                {"id":"legacy"}, {"id":"other","source":"API_SERVER"}
            ], "has_more":true
        }"""))
        assertEquals(listOf(
            ChatSession("tip", "Plans"), ChatSession("room", "Notes"),
            ChatSession("archive", "archive", false), ChatSession("legacy", "legacy", false),
            ChatSession("other", "other", false),
        ), api.sessions())
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/sessions?limit=100", request.path)
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `latest history includes compacted turns in server order but not internal or tool content`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{
            "object":"list", "session_id":"tip", "pagination":{"has_more":true}, "data":[
                {"role":"system","content":"instructions"},
                {"role":"user","content":"  hello  "},
                {"role":"user","display_kind":"hidden","content":"kickoff"},
                {"role":"user","display_kind":"internal_notification","content":"update"},
                {"role":"assistant","content":null,"tool_calls":[{"id":"x"}]},
                {"role":"tool","content":"raw result"},
                {"role":"assistant","reasoning":"private","content":[
                    {"type":"text","text":"One"}, {"type":"tool_result","text":"hidden"},
                    {"type":"image_url","image_url":{"url":"data:image/png;base64,AA"}},
                    "Two", {"type":"output_text","text":"Three"}]},
                {"role":"user","content":[{"type":"input_text","text":"Next"}]},
                {"role":"user","content":[{"type":"input_image"}]}
            ]
        }"""))
        assertEquals(listOf(ChatMessage("user", "  hello  "), ChatMessage("assistant", "One\nTwo\nThree"),
            ChatMessage("user", "Next")), api.messages("old ?#"))
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        val url = request.requestUrl!!
        assertEquals("/api/sessions/old%20%3F%23/messages", url.encodedPath)
        assertEquals("latest", url.queryParameter("order"))
        assertEquals("true", url.queryParameter("include_compacted"))
        assertEquals("200", url.queryParameter("limit"))
        assertEquals("Bearer $token", request.getHeader("Authorization"))
    }

    @Test fun `create supplies API source and accepts the new server assigned session`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{
            "object":"hermes.session", "session":{"id":"api_new","source":"api_server","title":null}
        }"""))
        assertEquals(ChatSession("api_new", "api_new"), api.create())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/sessions", request.path)
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("""{"source":"api_server"}""", request.body.readUtf8())
    }

    @Test fun `chat addresses the resolved session and follows the returned continuation`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"tip","data":[]}"""))
        server.enqueue(MockResponse().setBody("""{
            "object":"hermes.session.chat.completion", "status":"completed", "session_id":"new",
            "message":{"role":"assistant","content":"Done"}
        }"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"new","data":[]}"""))
        api.messages("old")
        api.send("old", "Say \"hello\"\n世界")
        api.messages("old")
        server.takeRequest()
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/sessions/tip/chat", request.path)
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertNull(request.getHeader("X-Hermes-Session-Key"))
        assertEquals("""{"message":"Say \"hello\"\n世界"}""", request.body.readUtf8())
        assertEquals("/api/sessions/new/messages", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun `an HTTP 200 with a failed cancelled or incomplete turn is a send failure`() {
        for (status in listOf("failed", "cancelled", "incomplete", "unexpected")) {
            server.enqueue(MockResponse().setBody("""{
                "object":"hermes.session.chat.completion", "status":"$status", "session_id":"s",
                "message":{"role":"assistant","content":"private"}
            }"""))
            val failure = assertThrows(IOException::class.java) { runBlocking { api.send("s", "hello") } }
            assertFalse(failure.stackTraceToString().contains("private"))
        }
    }

    @Test fun `live room queued and settled deliveries are accepted without resending`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{
            "object":"hermes.session.chat.queued", "status":"queued", "session_id":"room", "delivery_id":"a"
        }"""))
        server.enqueue(MockResponse().setBody("""{
            "object":"hermes.session.chat.completion", "session_id":"room", "delivery_id":"b",
            "message":{"role":"assistant","content":"Done"}
        }"""))
        api.send("room", "first")
        api.send("room", "second")
        assertEquals(2, server.requestCount)
    }

    @Test fun `neither create nor send replays a POST on immediate retry after`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0")) }
        assertThrows(IOException::class.java) { runBlocking { api.create() } }
        assertEquals(1, server.requestCount)
        assertThrows(IOException::class.java) { runBlocking { api.send("s", "hi") } }
        assertEquals(2, server.requestCount)
    }

    @Test fun `redirects are refused without sending credentials to a second path`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        assertThrows(IOException::class.java) { runBlocking { api.sessions() } }
        assertEquals(1, server.requestCount)
    }

    @Test fun `error bodies malformed JSON and missing data cannot expose the key or look like empty history`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody(token))
        server.enqueue(MockResponse().setBody("""{"data":[$token"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s", "error":"$token"}"""))
        repeat(3) {
            val failure = assertThrows(IOException::class.java) { runBlocking { api.messages("s") } }
            assertFalse(failure.stackTraceToString().contains(token))
        }
    }

    @Test fun `only HTTPS roots and nonempty safe tokens are allowed`() {
        for (url in listOf("http://example.com", "https://$token@example.com", "https://example.com/v1",
            "https://example.com/..", "https://example.com/?key=$token", "https://example.com/#$token")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { ConversationApi(url, token) }
            assertFalse(failure.stackTraceToString().contains(token))
        }
        for (key in listOf("", " ", "$token\nX-Header: 1")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { ConversationApi("https://example.com", key) }
            assertFalse(failure.stackTraceToString().contains(token))
        }
    }

    @Test fun `unsafe session ids and empty messages never hit the network`() {
        for (id in listOf("", ".", "..", "../admin", "a/b", "a\\b")) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { api.send(id, "hello") } }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { api.send("s", "  ") } }
        assertEquals(0, server.requestCount)
    }

    @Test fun `unexpected protocol errors do not disclose reflected credentials`() {
        server.enqueue(MockResponse().setStatus("BROKEN $token"))
        val failure = assertThrows(IOException::class.java) { runBlocking { api.sessions() } }
        assertFalse(failure.stackTraceToString().contains(token))
    }
}
