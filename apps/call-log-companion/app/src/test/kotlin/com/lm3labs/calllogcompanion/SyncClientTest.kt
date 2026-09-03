package com.lm3labs.calllogcompanion

import com.lm3labs.calllogcompanion.data.NetworkOutcome
import com.lm3labs.calllogcompanion.data.SyncClient
import com.lm3labs.calllogcompanion.data.indicatesReachableReceiver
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
    @Test
    fun `any authenticated TLS HTTP response proves the direct receiver is reachable`() {
        assertTrue(indicatesReachableReceiver(NetworkOutcome.Success))
        assertTrue(indicatesReachableReceiver(NetworkOutcome.Failure("forbidden", 401)))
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
    fun `health uses fixed authenticated endpoint`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ignored"))

        assertEquals(NetworkOutcome.Success, client.checkHealth())
        val request = server.takeRequest()
        assertEquals("/v1/health", request.path)
        assertEquals("Bearer $testToken", request.getHeader("Authorization"))
    }

    @Test
    fun `upload uses fixed JSON endpoint and classifies responses`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201))
        assertEquals(NetworkOutcome.Success, client.upload("{\"contacts\":[]}"))
        val request = server.takeRequest()
        assertEquals("/v1/call-summaries", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("{\"contacts\":[]}", request.body.readUtf8())

        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(client.checkHealth() is NetworkOutcome.Failure)
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(client.checkHealth() is NetworkOutcome.Failure)
        server.enqueue(MockResponse().setResponseCode(422))
        assertTrue(client.checkHealth() is NetworkOutcome.Failure)
        server.enqueue(MockResponse().setResponseCode(408))
        assertTrue(client.checkHealth() is NetworkOutcome.Retryable)
        server.enqueue(MockResponse().setResponseCode(429))
        assertTrue(client.checkHealth() is NetworkOutcome.Retryable)
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(client.checkHealth() is NetworkOutcome.Retryable)
        server.enqueue(MockResponse().setResponseCode(418))
        assertTrue(client.checkHealth() is NetworkOutcome.Failure)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/redirected"))
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(client.checkHealth() is NetworkOutcome.Failure)
        assertEquals(9, server.requestCount)
    }

    @Test
    fun `cancelling a coroutine cancels an in-flight HTTP call promptly`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val request = launch(Dispatchers.IO) { client.upload("{\"contacts\":[]}") }
        withTimeout(2_000) {
            while (server.requestCount == 0) delay(10)
        }

        withTimeout(1_000) { request.cancelAndJoin() }

        assertTrue(request.isCancelled)
    }
}
