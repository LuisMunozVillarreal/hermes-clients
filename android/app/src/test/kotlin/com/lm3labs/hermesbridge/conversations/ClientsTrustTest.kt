package com.lm3labs.hermesbridge.conversations

import com.lm3labs.hermesbridge.conversations.alerts.AlertApi
import com.lm3labs.hermesbridge.conversations.alerts.AlertConfig
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientsTrustTest {
    private val trust get() = ClientsTrust(RuntimeEnvironment.getApplication())
    private fun leaf() = HeldCertificate.Builder().addSubjectAlternativeName("localhost")
    private fun server(cert: HeldCertificate, vararg issuers: java.security.cert.X509Certificate) = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(cert, *issuers).build().sslSocketFactory(), false)
        start()
    }

    private fun MockWebServer.hello(client: OkHttpClient = OkHttpClient()): Throwable? = runBlocking {
        val api = NativeClient(url("/").toString(), "fixture", client, trust)
        try { runCatching { api.get("/hello") }.exceptionOrNull() } finally { api.close() }
    }

    @Test fun alertsUseTheApprovedLeafAndCannotReuseARevokedConnection() {
        server(leaf().build()).use { server ->
            val offer = server.hello() as TrustOffer
            trust.accept(offer)
            val config = AlertConfig(buildJsonObject {
                put("enabled", true); put("url", offer.server); put("token", "background-fixture")
                put("device", "test"); put("identity", "fixture")
            })
            val api = AlertApi(config, trust)
            server.enqueue(MockResponse().setBody("""{"sessions":{}}"""))
            assertEquals(0, api.tasks().running)
            assertEquals("Bearer background-fixture", server.takeRequest().getHeader("Authorization"))
            trust.revoke(offer.server)
            server.enqueue(MockResponse().setBody("""{"sessions":{}}"""))
            assertThrows(IOException::class.java) { api.tasks() }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun changedLeafBlocksEvenWhenTrustedByPlatformAndUsingTheSameKey() {
        val original = leaf().build()
        val replacement = leaf().keyPair(original.keyPair).serialNumber(22).build()
        val keys = HandshakeCertificates.Builder().addTrustedCertificate(replacement.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(keys.sslSocketFactory(), keys.trustManager).build()
        val offer = server(original).use { it.hello() as TrustOffer }
        server(replacement).use { server ->
            val origin = server.url("/").toString().dropLast(1)
            server.enqueue(MockResponse().setBody("{}"))
            assertNull(server.hello(client))
            trust.accept(TrustOffer(origin, offer.fingerprint))
            server.enqueue(MockResponse().setBody("{}"))
            assertTrue(server.hello(client) is CertificateChanged)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun sameLeafAtAnotherHostCannotReuseApprovalEvenWithMatchingSan() {
        server(leaf().addSubjectAlternativeName("127.0.0.1").build()).use { server ->
            val offer = server.hello() as TrustOffer
            trust.accept(offer)
            val other = NativeClient("https://127.0.0.1:${server.port}", "fixture", trust = trust)
            try {
                val next = runBlocking { runCatching { other.get("/hello") }.exceptionOrNull() } as TrustOffer
                assertEquals(offer.fingerprint, next.fingerprint)
                assertNotEquals(offer.server, next.server)
                assertEquals(0, server.requestCount)
            } finally { other.close() }
        }
    }

    @Test fun brokenPrivateChainCannotBeApproved() {
        val signer = HeldCertificate.Builder().commonName("issuer").certificateAuthority(0).build()
        val wrong = HeldCertificate.Builder().commonName("issuer").certificateAuthority(0).build()
        server(leaf().signedBy(signer).build(), wrong.certificate).use { server ->
            assertTrue(server.hello() is NativeFailure)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun privateIssuerIsScopedToExactServerAndPort() {
        val issuer = HeldCertificate.Builder().certificateAuthority(0).build()
        val cert = leaf().signedBy(issuer).build()
        server(cert, issuer.certificate).use { first ->
            val offer = first.hello() as TrustOffer
            trust.accept(offer)
            first.enqueue(MockResponse().setBody("{}"))
            assertNull(first.hello())
            server(cert, issuer.certificate).use { other ->
                assertTrue(other.hello() is TrustOffer)
                assertEquals(0, other.requestCount)
            }
        }
    }

    @Test fun noTrustForWrongNameExpiredFutureOrCaLeaf() {
        val now = System.currentTimeMillis()
        for (cert in listOf(
            HeldCertificate.Builder().addSubjectAlternativeName("example.org"),
            leaf().validityInterval(now - 60000, now - 30000),
            leaf().validityInterval(now + 60000, now + 120000),
            leaf().certificateAuthority(0),
        )) server(cert.build()).use { server ->
            assertTrue(server.hello() is NativeFailure)
            assertEquals(0, server.requestCount)
        }
    }
}
