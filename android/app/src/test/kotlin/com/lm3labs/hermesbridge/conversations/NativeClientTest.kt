package com.lm3labs.hermesbridge.conversations

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeClientTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val url = server.url("/").toString()
    private val api: NativeApi = NativeClient(url, "fixture", http)

    @After fun cleanup() {
        api.close()
        server.shutdown()
    }

    @Test fun authenticatedRead() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"version":1}"""))
        assertEquals(1, api.get("/sessions", mapOf("query" to "a+b & #")).getInt("version"))
        val req = server.takeRequest()
        assertEquals("/api/plugins/hermes-clients/v1/sessions", req.requestUrl!!.encodedPath)
        assertEquals("a+b & #", req.requestUrl!!.queryParameter("query"))
        assertEquals("Bearer fixture", req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))
        assertEquals(url.dropLast(1), api.origin)
    }

    @Test fun rejectsUnsafeDestinationsAndCredentials() = runBlocking {
        for (bad in listOf("http://example.com", "https://x@host", "https://host/a/..", "${url}?q=x", "${url}#a")) {
            assertThrows(NativeFailure::class.java) { NativeClient(bad, "fixture") }
        }
        for (bad in listOf("", "bad token", "bad\nheader")) {
            assertThrows(NativeFailure::class.java) { NativeClient(url, bad) }
        }
        assertTrue(runCatching { api.get("/../hello") }.exceptionOrNull() is NativeFailure)
        assertTrue(runCatching { api.download("../hello") }.exceptionOrNull() is NativeFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun offlineBeforeWritingCanBeQueued() = runBlocking {
        val offline = NativeClient(url, "fixture", http.newBuilder().addInterceptor {
            throw java.net.UnknownHostException()
        }.build())
        try {
            val error = runCatching { offline.post("/send", JSONObject()) }.exceptionOrNull() as NativeFailure
            assertEquals(0, error.status)
            assertFalse(error.uncertain)
        } finally { offline.close() }
    }

    @Test fun writeIsNeverReplayedOrRedirected() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("secret"))
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", url))
        server.enqueue(MockResponse().setBody("{}"))
        val failure = runCatching { api.post("/send", JSONObject().put("text", "hi")) }.exceptionOrNull() as NativeFailure
        assertTrue(failure.uncertain)
        assertEquals(503, failure.status)
        assertFalse(failure.message!!.contains("secret"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("hi", JSONObject(req.body.readUtf8()).getString("text"))
        val redirect = runCatching { api.get("/hello") }.exceptionOrNull() as NativeFailure
        assertEquals(307, redirect.status)
        assertEquals(2, server.requestCount)
    }

    @Test fun distinguishesRejectionFromUnreadableWriteReceipt() = runBlocking {
        for (status in listOf(401, 409, 200)) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("private response"))
            val e = runCatching { api.post("/action", JSONObject()) }.exceptionOrNull() as NativeFailure
            assertEquals(status, e.status)
            assertEquals(status != 401, e.uncertain)
            assertFalse(e.message!!.contains("private"))
            assertNull(e.cause)
        }
    }

    @Test fun filesUseRawBytes() = runBlocking {
        val bytes = byteArrayOf(-1, 0, 3)
        server.enqueue(MockResponse().setBody("""{"id":"a_b-1"}"""))
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        val file = api.upload("a & b", "audio/mp4", bytes, true)
        val req = server.takeRequest()
        assertEquals("audio/mp4", req.getHeader("Content-Type"))
        assertEquals("a & b", req.requestUrl!!.queryParameter("name"))
        assertEquals("1", req.requestUrl!!.queryParameter("voice"))
        assertArrayEquals(bytes, req.body.readByteArray())
        assertArrayEquals(bytes, api.download(file.getString("id")))
        assertEquals("${WorkspacePolicy.API_PATH}/files/a_b-1", server.takeRequest().path)
    }

    @Test fun streamOnCallerWithCompleteFramesOnly() = runBlocking {
        val body = ": ping\n\ndata: {\r\ndata: \"seq\":1}\r\n\r\ndata:{\"seq\":2}\n\ndata:{\"seq\":3}\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream; charset=utf-8").setChunkedBody(body, 3))
        val caller = Thread.currentThread()
        val received = mutableListOf<Int>()
        api.events(5, "x+y") {
            yield()
            assertSame(caller, Thread.currentThread())
            received.add(it.getInt("seq"))
        }
        assertEquals(listOf(1, 2), received)
        val req = server.takeRequest()
        assertEquals("text/event-stream", req.getHeader("Accept"))
        assertEquals("Bearer fixture", req.getHeader("Authorization"))
        assertEquals("5", req.requestUrl!!.queryParameter("after"))
        assertEquals("x+y", req.requestUrl!!.queryParameter("device"))
    }

    @Test fun cancellationStopsNetworkAndCloseRejectsFurtherRequests() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch { api.get("/hello") }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(3000) {
            job.cancelAndJoin()
            while (http.dispatcher.runningCallsCount() > 0) delay(10)
        }
        api.close()
        assertTrue(runCatching { api.get("/hello") }.exceptionOrNull() is NativeFailure)
        assertEquals(1, server.requestCount)
    }
}
