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
    @Test fun `reconcile reconnects once when pooled socket closes before headers`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val transport = SyncClient(server.url("/").toString().removeSuffix("/"), "test", SocketFactory.getDefault(), dns = Dns.SYSTEM)
            val client = ArchiveClient(transport, "sandbox")
            server.enqueue(MockResponse().setBody("""{"environment":"sandbox","archive_id":"archive","max_batch":128}"""))
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody("""{"archive_id":"archive","records":[]}"""))
            assertEquals("archive", client.identity())
            assertTrue(client.reconcileFingerprints("archive", emptyList()).isEmpty())
            assertEquals(3, server.requestCount)
            server.takeRequest()
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals(1, first.sequenceNumber)
            assertEquals(0, second.sequenceNumber)
            assertEquals("POST", second.method)
            assertEquals("/reconcile", second.path)
            assertEquals(first.body.readUtf8(), second.body.readUtf8())
        }
    }

    @Test fun `matching receiver snapshot skips known requests but changed phone records still reconcile`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = ArchiveClient(SyncClient(server.url("/").toString().removeSuffix("/"), "x".repeat(32),
                SocketFactory.getDefault(), dns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) }), "sandbox")
            val old = "a".repeat(64)
            val item = ArchiveRecord.sms("phone:sms:1", 1, null, null, "changed", 1, true, -1)
            val digest = "3b568d577a31630fbbd9137e95541c821850933346df9aa76b6106dbd8d53826"
            val journal = object : ArchiveJournal {
                override fun known(archive: String) = listOf(buildJsonObject { put("source_id", item.sourceId); put("revision", old) })
            }
            fun state(revision: String) = MockResponse().setBody("""{"archive_id":"archive","records":[{"source_id":"phone:sms:1","revision":"$revision","present":true,"ambiguous":false}]}""")
            for (current in listOf(digest, "b".repeat(64))) {
                server.enqueue(MockResponse().setBody("""{"archive_id":"archive","environment":"sandbox","max_batch":128,"records_digest":"$current","ambiguous_count":0}"""))
                if (current != digest) server.enqueue(state(old))
                server.enqueue(state(item.revision))
                val before = server.requestCount
                val result = ArchiveEngine(client, { _, consume -> consume(ArchivePage(listOf(item), 0)) },
                    { _, _ -> }, { _, _ -> fail() }, journal).sync("run", setOf("sms"))
                assertEquals("up_to_date", result.outcome)
                assertEquals(if (current == digest) 2 else 3, server.requestCount - before)
            }
        }
    }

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
            assertEquals("/reconcile", request.path)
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
            server.enqueue(MockResponse().setBody("""{"environment":"sandbox","archive_id":"archive","max_batch":128}"""))
            assertEquals("archive", client.identity())
            val request = server.takeRequest()
            assertEquals("/archive", request.path)
            assertEquals("sandbox", request.getHeader("X-Bridge-Environment"))
            server.enqueue(MockResponse().setBody("""{"environment":"production","archive_id":"other","max_batch":128}"""))
            try { client.identity(); fail("wrong environment accepted") } catch (e: ArchiveFailure) { assertEquals(ArchiveError.WRONG_ENVIRONMENT, e.reason) }
            server.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
            try { client.identity(); fail("legacy accepted") } catch (e: ArchiveFailure) { assertEquals(ArchiveError.UNSUPPORTED, e.reason) }
        }
    }
}