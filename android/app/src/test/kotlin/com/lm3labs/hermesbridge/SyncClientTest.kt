package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.ArchiveError
import com.lm3labs.hermesbridge.archive.ArchiveFailure
import com.lm3labs.hermesbridge.data.NetworkOutcome
import com.lm3labs.hermesbridge.data.SyncClient
import com.lm3labs.hermesbridge.data.indicatesReachableReceiver
import okhttp3.OkHttpClient
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class SyncClientTest {
    @Test fun `nested TLS failures are terminal even with a socket cause`() = runBlocking {
        var attempts = 0
        val http = OkHttpClient.Builder().addInterceptor {
            attempts++
            throw java.io.IOException(javax.net.ssl.SSLHandshakeException("private").apply {
                initCause(java.net.SocketException())
            })
        }.build()
        val transport = SyncClient("https://example.com", testToken, http.socketFactory, http)
        val error = runCatching { transport.archiveRequest("/archive", "sandbox") }.exceptionOrNull()
        assertTrue(error is ArchiveFailure && !error.retryable)
        assertEquals(1, attempts)
    }

    @Test fun `cancelled read never opens a replacement connection`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val request = launch(Dispatchers.IO) { client.archiveRequest("/archive", "sandbox") }
        withTimeout(2_000) { while (server.requestCount == 0) delay(10) }
        withTimeout(1_000) { request.cancelAndJoin() }
        assertTrue(request.isCancelled)
        assertEquals(1, server.requestCount)
    }

    @Test fun `network diagnostics bound identity reconnect and exclude exception details`() = runBlocking {
        val diagnostics = com.lm3labs.hermesbridge.data.ConnectionDiagnostics.shared
        diagnostics.clear()
        val session = diagnostics.start(sync = true)
        try {
            var attempts = 0
            val http = OkHttpClient.Builder().addInterceptor {
                attempts++
                throw java.net.SocketException("private $testToken")
            }.build()
            val transport = SyncClient("https://example.com", testToken, http.socketFactory, http)
            val error = runCatching { transport.archiveRequest("/archive", "sandbox") }.exceptionOrNull()
            assertTrue(error is ArchiveFailure && error.retryable)
            assertEquals(2, attempts)
            val log = diagnostics.text.value
            assertTrue(log, log.contains("IDENTITY | failure=SOCKET | reconnect=true"))
            assertTrue(log, log.contains("IDENTITY | failure=SOCKET | reconnect=false"))
            assertFalse(log.contains(testToken))
            assertFalse(log.contains("example.com"))
            session.finish()
            runCatching { transport.archiveRequest("/batches", "sandbox", "{}") }
            assertEquals(3, attempts)
        } finally {
            session.finish()
            diagnostics.clear()
        }
    }

    @Test fun `uploads never replay even for an immediate server retry hint`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("{}"))
        val error = runCatching { client.archiveRequest("/batches", "sandbox", "{}") }.exceptionOrNull()
        assertEquals(1, server.requestCount)
        assertTrue(error is ArchiveFailure && error.retryable)
    }

    @Test
    fun `only successful authenticated receiver health proves route acceptance`() {
        assertTrue(indicatesReachableReceiver(NetworkOutcome.Success))
        assertFalse(indicatesReachableReceiver(NetworkOutcome.Failure("forbidden", 401)))
        assertFalse(indicatesReachableReceiver(NetworkOutcome.Failure("unknown")))
        assertFalse(indicatesReachableReceiver(NetworkOutcome.Retryable("io")))
    }

    private lateinit var server: MockWebServer
    private lateinit var client: SyncClient
    private val testToken = UUID.randomUUID().toString()

    @Before
    fun setUp() {
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        val httpClient = OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .build()
        client = SyncClient(
            configOrigin = server.url("/").toString().removeSuffix("/"),
            token = testToken,
            socketFactory = httpClient.socketFactory,
            client = httpClient,
            dns = Dns.SYSTEM,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `archive requests use authenticated HTTPS and JSON`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        client.archiveRequest("/archive", "sandbox")
        val identity = server.takeRequest()
        assertEquals("GET", identity.method)
        assertEquals("/archive", identity.path)
        assertEquals("Bearer $testToken", identity.getHeader("Authorization"))
        assertEquals("sandbox", identity.getHeader("X-Bridge-Environment"))

        server.enqueue(MockResponse().setResponseCode(201).setBody("{}"))
        val payload = """{"records":[]}"""
        client.archiveRequest("/batches", "sandbox", payload)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/batches", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals(payload, request.body.readUtf8())
    }

    @Test
    fun `archive requests classify failures without following redirects`() = runBlocking {
        val codes = listOf(401, 403, 404, 409, 422, 408, 429, 503, 418, 302)
        for (code in codes) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/redirected"))
            val error = runCatching { client.archiveRequest("/archive", "sandbox") }.exceptionOrNull() as ArchiveFailure
            assertEquals(code in setOf(408, 429, 503), error.retryable)
            when (code) {
                401 -> assertEquals(ArchiveError.AUTHENTICATION, error.reason)
                403 -> assertEquals(ArchiveError.WRONG_ENVIRONMENT, error.reason)
                404 -> assertEquals(ArchiveError.UNSUPPORTED, error.reason)
                409 -> assertEquals(ArchiveError.RECONCILE_REQUIRED, error.reason)
            }
        }
        assertEquals(codes.size, server.requestCount)
    }

    @Test
    fun `cancelling a coroutine cancels an in-flight HTTP call promptly`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val request = launch(Dispatchers.IO) { client.archiveRequest("/batches", "sandbox", "{}") }
        withTimeout(2_000) {
            while (server.requestCount == 0) delay(10)
        }

        withTimeout(1_000) { request.cancelAndJoin() }

        assertTrue(request.isCancelled)
    }
}