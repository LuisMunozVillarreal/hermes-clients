package com.lm3labs.hermesbridge.conversations.alerts

import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AlertProtocolTest {
    @Test fun onlyExplicitInputEventsGetQuestionSoundsEvenBeforeRequestDetailsArrive() {
        val stream = Buffer().writeUtf8("""
            data: {"type":"attention","session":"s","seq":1,"request":true}

            data: {"type":"attention","session":"s","seq":2}

            data: {"type":"refresh","session":"s","seq":3,"request":true,"quiet":true}

            data: {"type":"attention","session":"s","seq":4,"request":true,"quiet":true}

        """.trimIndent() + "\n")
        val events = mutableListOf<String>()
        readEvents(stream, 0) { events.add(it.type) }
        assertEquals(listOf("request", "attention", "refresh", "refresh"), events)
    }

    @Test fun localPresenceSuppressesOnlyTheCurrentlyReadChatInTheSameAccount() {
        val readers = AlertReaders()
        var reading: String? = "s"
        readers.register("device", "account") { reading }
        assertTrue(readers.active("account", "s"))
        assertFalse(readers.active("other", "s"))
        assertFalse(readers.active("account", "different"))
        reading = null
        assertFalse(readers.active("account", "s"))
        reading = "s"
        readers.remove("device")
        assertFalse(readers.active("account", "s"))
    }

    @Test fun heartbeatRechecksWorkWithoutAdvancingTheCursorOrReplayingQuietCompletions() {
        val stream = Buffer().writeUtf8("data: {\"type\":\"done\",\"session\":\"s\",\"seq\":1}\n\n" +
            ": ping\n\ndata: {\"type\":\"refresh\",\"quiet\":true,\"session\":\"s\",\"seq\":2}\n\n")
        val reviews = ReviewQueue()
        val events = mutableListOf<Signal>()
        readEvents(stream, 0) { events.add(it); reviews.receive(it) }
        assertEquals(Signal("ping", null, 1), events[1])
        assertFalse(reviews.waiting)
    }

    @Test fun reviewWaitsForIdleUnreadTailAndNeverReplaysIt() = withServer { server, api ->
        val reviews = ReviewQueue()
        fun check(status: String, tail: String, expected: Boolean, unread: Int = 1, snooze: Long = 0) {
            val tasks = Tasks(Json.parseToJsonElement("""{"sessions":{"s":{"running":false,"status":"idle",
                "requests":[],"agents":[],"processes":[{"status":"$status"}]}}}""").jsonObject)
            server.enqueue(MockResponse().setBody("""{"sessions":[{"id":"s","unread":$unread,"snooze":$snooze,
                "firstUnreadId":"first","lastId":"$tail"}]}"""))
            assertEquals(if (expected) listOf("s") else emptyList<String>(), reviews.ready(api, tasks))
        }
        reviews.receive(Signal("done", "s", 1))
        check("running", "message", false)
        assertTrue(reviews.waiting)
        check("completed", "message", true)
        reviews.receive(Signal("done", "s", 2))
        check("completed", "message", false)
        reviews.receive(Signal("done", "s", 3))
        check("completed", "next", true)
        reviews.receive(Signal("done", "s", 4))
        check("completed", "read", false, unread = 0)
        assertFalse(reviews.waiting)
        reviews.receive(Signal("done", "s", 5))
        check("completed", "later", false, snooze = Long.MAX_VALUE)
        assertFalse(reviews.waiting)
        reviews.receive(Signal("done", "s", 6))
        reviews.receive(Signal("request", "s", 7))
        assertFalse(reviews.waiting)
    }

    @Test fun announcesConnectionOnlyAfterSseHeadersAndNeverAlertsOnQuietFrames() = withServer { server, api ->
        val updates = mutableListOf<String>()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("not a stream"))
        assertThrows(java.io.IOException::class.java) {
            api.listen(3, { updates.add("open") }) { updates.add(it.type) }
        }
        assertTrue(updates.isEmpty())
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            "data: {\"type\":\"attention\",\"session\":\"s\",\"quiet\":true,\"seq\":4}\n\n"))
        api.listen(3, { updates.add("open") }) { updates.add(it.type) }
        assertEquals(listOf("open", "refresh"), updates)
    }

    @Test fun denyOnlyRequestCannotBeApproved() = withServer { server, api ->
        val body = """{"sessions":{"s":{"requests":[{"id":"a","kind":"approval","text":"private","choices":["deny"]}]}}}"""
        server.enqueue(MockResponse().setBody(body))
        val task = api.tasks().pending.single()
        server.enqueue(MockResponse().setBody(body))
        server.enqueue(MockResponse().setBody("{}"))
        assertThrows(AlertRejected::class.java) { api.decide(task, true) }
        assertEquals(1, server.requestCount)
    }

    @Test fun observesScopedSnoozeAndRefusesNetworkAfterStop() = withServer { server, api ->
        server.enqueue(MockResponse().setBody("""{"sessions":[{"snooze":900}]}"""))
        assertTrue(api.snoozed("x&y", 500))
        assertEquals("/api/plugins/hermes-clients/v1/sessions?session=x%26y", server.takeRequest().path)
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"type\":\"done\",\"seq\":8,\"session\":\"s\"}\n\n"))
        val events = mutableListOf<Signal>()
        api.listen(7) { events.add(it) }
        assertEquals(listOf(Signal("done", "s", 8)), events)
        assertEquals("/api/plugins/hermes-clients/v1/events?after=7&device=device%20%26%201", server.takeRequest().path)
        api.cancel()
        server.enqueue(MockResponse().setBody("""{"status":"accepted"}"""))
        assertThrows(java.io.IOException::class.java) { api.reply("s", "late", java.util.UUID.randomUUID()) }
        assertEquals(2, server.requestCount)
    }

    private fun withServer(block: (MockWebServer, AlertApi) -> Unit) {
        val certificate = okhttp3.tls.HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            val http = okhttp3.OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
            val origin = server.url("/").toString().trimEnd('/')
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest("$origin:private".toByteArray())
            val settings = settings(origin).toMutableMap()
            settings["identity"] = JsonPrimitive(hash.joinToString("") { "%02x".format(it) })
            val config = AlertConfig(JsonObject(settings))
            block(server, AlertApi(config, http))
        }
    }

    @Test fun authenticatesAndDoesNotFollowRedirectsOrReplayReplies() = withServer { server, api ->
        server.enqueue(MockResponse().setBody("""{"version":1,"identity":"private","seq":81}"""))
        assertEquals(81L, api.hello())
        assertEquals("/api/plugins/hermes-clients/v1/hello", server.takeRequest().path)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/unexpected"))
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("{}"))
        assertThrows(java.io.IOException::class.java) { api.tasks() }
        assertEquals(2, server.requestCount)
        assertEquals("/api/plugins/hermes-clients/v1/activity", server.takeRequest().path)
        val requestId = java.util.UUID.randomUUID()
        assertThrows(java.io.IOException::class.java) { api.reply("s", "Reply", requestId) }
        val send = server.takeRequest()
        assertEquals("Bearer test-secret", send.getHeader("Authorization"))
        assertEquals("/api/plugins/hermes-clients/v1/send", send.path)
        assertEquals(Json.parseToJsonElement("""{"session":"s","mode":"queue","text":"Reply","requestId":"$requestId"}"""),
            Json.parseToJsonElement(send.body.readUtf8()))
        assertEquals(3, server.requestCount)
    }

    @Test fun refusesWrongIdentityAndStaleApproval() = withServer { server, api ->
        server.enqueue(MockResponse().setBody("""{"version":1,"identity":"wrong","seq":81}"""))
        assertThrows(AlertRejected::class.java) { api.hello() }
        server.enqueue(MockResponse().setBody("""{"sessions":{"s":{"requests":[{"id":"a","kind":"approval","text":"changed"}]}}}"""))
        val task = PendingTask("s", "a", true, "original")
        assertThrows(AlertRejected::class.java) { api.decide(task, true) }
        assertEquals(2, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"sessions":{"s":{"requests":[{"id":"a","kind":"approval","text":"original"}]}}}"""))
        server.enqueue(MockResponse().setBody("{}"))
        api.decide(task, false)
        repeat(3) { server.takeRequest() }
        val action = server.takeRequest()
        assertEquals("/api/plugins/hermes-clients/v1/action", action.path)
        assertEquals(Json.parseToJsonElement("""{"session":"s","action":"approve","id":"a","decision":"deny"}"""),
            Json.parseToJsonElement(action.body.readUtf8()))
    }

    @Test fun snapshotCountsTasksAndMatchesExactPendingRequest() {
        val snapshot = Tasks(Json.parseToJsonElement("""{"sessions":{
            "one":{"running":true,"agents":[{"id":"a"}],"requests":[
              {"id":"17","kind":"approval","text":"Run the tool?"}]},
            "two":{"running":false,"processes":[{"id":"p"}],"requests":[
              {"id":"17","kind":"clarify","text":"Which one?"}]}
        }}""").jsonObject)
        assertEquals(1, snapshot.running)
        assertEquals(1, snapshot.agents)
        assertEquals(1, snapshot.processes)
        assertEquals(2, snapshot.pending.size)
        val approval = snapshot.pending.single { it.session == "one" }
        assertEquals("17", approval.id)
        assertTrue(approval.approval)
        assertFalse(approval.toString().contains("Run the tool?"))
        assertFalse(snapshot.pending.single { it.session == "two" }.approval)
        assertFalse(Tasks(buildJsonObject { putJsonObject("sessions") {} }).pending.contains(approval))
    }

    private fun settings(url: String) = buildJsonObject {
        put("url", url); put("token", "test-secret"); put("device", "device & 1")
        put("identity", "private"); put("enabled", true)
    }

    @Test fun onlyExplicitOptInToAnHttpsWebapp() {
        for (url in listOf("http://example.org", "https://user@example.org", "https://example.org/other",
            "https://example.org/clients/v1/", "https://example.org/api/plugins/other/v1",
            "https://example.org?key=1", "https://example.org/../", "https://example.org/#private")) {
            assertThrows(IllegalArgumentException::class.java) { AlertConfig(settings(url)) }
        }
        val root = settings("https://example.org/api/plugins/hermes-clients/v1/")
        for (key in listOf("enabled", "token", "identity", "device")) {
            assertThrows(IllegalArgumentException::class.java) { AlertConfig(JsonObject(root - key)) }
        }
        val config = AlertConfig(root)
        val request = config.events(53)
        assertEquals("https://example.org/api/plugins/hermes-clients/v1/events?after=53&device=device%20%26%201", request.url.toString())
        assertEquals("Bearer test-secret", request.header("Authorization"))
        assertEquals("text/event-stream", request.header("Accept"))
        assertFalse(config.toString().contains("test-secret"))
    }

    @Test fun replayAdvancesPastSilentEventsAndResetCanMoveBackwards() {
        val stream = Buffer().writeUtf8("""
            : heartbeat

            data: {"type":"done","session":"duplicate","seq":7}

            data: {"type":"delta","session":"s","seq":8,"text":"private"}

            data: {"type":"attention",
            data: "session":"s","seq":9}

            data: {"type":"reset","seq":0}

            data: {"type":"done","session":"s","seq":1}

            data: {"type":"done","session":"partial","seq":2}
        """.trimIndent())
        val events = mutableListOf<Signal>()
        readEvents(stream, 7) { events.add(it) }
        assertEquals(listOf(Signal("delta", "s", 8), Signal("attention", "s", 9),
            Signal("reset", null, 0), Signal("done", "s", 1)), events)
    }
}
