package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.SyncClient
import java.net.InetAddress
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ArchiveClientTest {
    @Test fun `fingerprint reconciliation sends no local history metadata and verifies exact revisions`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val transport = SyncClient(server.url("/").toString().removeSuffix("/"), "x".repeat(32), SocketFactory.getDefault(), dns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
            val client = ArchiveClient(transport, "sandbox")
            val revision = "a".repeat(64)
            val identity = buildJsonObject { put("source_id", "phone:sms:1"); put("revision", revision); put("attempt", "old-attempt"); put("category", "sms"); put("archive_id", "archive") }
            server.enqueue(MockResponse().setBody("""{"archive_id":"archive","records":[{"source_id":"phone:sms:1","revision":"$revision","present":true,"ambiguous":false}]}"""))
            assertTrue(client.reconcileFingerprints("archive", listOf(identity)).single().getValue("present").jsonPrimitive.boolean)
            val request = server.takeRequest()
            assertEquals("/v2/reconcile", request.path)
            val sent = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("records").jsonArray.single().jsonObject
            assertEquals(setOf("source_id", "revision"), sent.keys)
            server.enqueue(MockResponse().setBody("""{"archive_id":"archive","records":[{"source_id":"wrong","revision":"$revision","present":true,"ambiguous":false}]}"""))
            try { client.reconcileFingerprints("archive", listOf(identity)); fail("wrong identity accepted") }
            catch (e: ArchiveFailure) { assertEquals(ArchiveError.INVALID_ACK, e.reason) }
        }
    }

    @Test fun `archive authentication rejects wrong environment and unsupported legacy receiver`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val transport = SyncClient(server.url("/").toString().removeSuffix("/"), "x".repeat(32), SocketFactory.getDefault(), dns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
            val client = ArchiveClient(transport, "sandbox")
            server.enqueue(MockResponse().setBody("""{"protocol":2,"environment":"sandbox","archive_id":"archive","max_batch":128}"""))
            assertEquals("archive", client.identity())
            val request = server.takeRequest()
            assertEquals("/v2/archive", request.path)
            assertEquals("sandbox", request.getHeader("X-Bridge-Environment"))
            server.enqueue(MockResponse().setBody("""{"protocol":2,"environment":"production","archive_id":"other","max_batch":128}"""))
            try { client.identity(); fail("wrong environment accepted") } catch (e: ArchiveFailure) { assertEquals(ArchiveError.WRONG_ENVIRONMENT, e.reason) }
            server.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
            try { client.identity(); fail("legacy accepted") } catch (e: ArchiveFailure) { assertEquals(ArchiveError.UNSUPPORTED, e.reason) }
        }
    }
}
