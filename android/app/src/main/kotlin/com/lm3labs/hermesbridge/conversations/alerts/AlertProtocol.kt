package com.lm3labs.hermesbridge.conversations.alerts

import com.lm3labs.hermesbridge.conversations.ClientsTrust
import com.lm3labs.hermesbridge.conversations.WorkspacePolicy.API_PATH
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

internal data class Signal(val type: String, val session: String?, val seq: Long, val quiet: Boolean = false)

private fun JsonObject.string(name: String) = (get(name) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

// Only complete frames advance the cursor. Never keep message text or render deltas.
internal fun readEvents(source: BufferedSource, after: Long, consume: (Signal) -> Unit) {
    var cursor = after
    val data = StringBuilder()
    while (!source.exhausted()) {
        val line = try { source.readUtf8LineStrict(1024 * 1024L) } catch (_: java.io.EOFException) { return }
        if (line == ": ping" && data.isEmpty()) {
            consume(Signal("ping", null, cursor))
        } else if (line.startsWith("data:")) {
            if (data.length + line.length > 1024 * 1024) throw IOException()
            data.appendLine(line.substring(5))
        } else if (line.isEmpty() && data.isNotEmpty()) {
            val event = Json.parseToJsonElement(data.toString()).jsonObject
            data.clear()
            val seq = event.getValue("seq").jsonPrimitive.long
            val type = event.string("type") ?: throw IOException()
            if (seq < 0 || (type != "reset" && seq <= cursor)) continue
            val quiet = event["quiet"] == JsonPrimitive(true) && type in setOf("attention", "done", "refresh")
            val signal = when {
                quiet || type == "request" -> "refresh"
                type == "attention" && event["request"] == JsonPrimitive(true) -> "request"
                else -> type
            }
            consume(Signal(signal, event.string("session"), seq, quiet))
            cursor = seq
        }
    }
}
internal class AlertConfig(settings: JsonObject) {
    private val url = requireNotNull(settings.string("url"))
    private val token = requireNotNull(settings.string("token"))
    private val device = requireNotNull(settings.string("device"))
    private val identity = requireNotNull(settings.string("identity"))
    val base: HttpUrl

    init {
        require(settings["enabled"] == JsonPrimitive(true))
        val uri = runCatching { URI(url) }.getOrNull()
        require(uri != null && uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath in setOf("", "/", API_PATH, "$API_PATH/"))
        require(device.length <= 128)
        require(token.all { it in '!'..'~' })
        base = url.toHttpUrl().newBuilder().encodedPath("$API_PATH/").build()
    }

    // workspace.js scopes the public identity to the canonical URL origin.
    fun matches(server: String): Boolean {
        val origin = base.newBuilder().encodedPath("/").build().toString().trimEnd('/')
        return "$origin:$server".encodeUtf8().sha256().hex() == identity
    }

    private fun authenticated(target: HttpUrl) = Request.Builder().url(target)
        .header("Authorization", "Bearer $token")

    fun endpoint(path: String, session: String? = null) = authenticated(base.newBuilder().addPathSegment(path)
        .apply { if (session != null) addQueryParameter("session", session) }.build())

    fun events(after: Long): Request = authenticated(base.newBuilder().addPathSegment("events")
        .addQueryParameter("after", after.toString()).addQueryParameter("device", device).build())
        .header("Accept", "text/event-stream").build()
}
internal data class PendingTask(
    val session: String, val id: String, val approval: Boolean, val text: String,
    val decisions: Set<String> = setOf("once", "deny"),
) {
    override fun toString() = "PendingTask"
}

internal class Tasks(body: JsonObject) {
    private val sessions = body.getValue("sessions").jsonObject.mapValues { it.value.jsonObject }
    fun idle(session: String): Boolean {
        val work = sessions[session] ?: return false
        fun finished(key: String) = (work[key] as? JsonArray)?.all {
            (it as? JsonObject)?.string("status")?.lowercase() in terminalStates
        } == true
        return work["running"] == JsonPrimitive(false) && work.string("status") == "idle" &&
            work.string("tool") == null && (work["requests"] as? JsonArray)?.isEmpty() == true &&
            finished("agents") && finished("processes")
    }

    val running = sessions.values.count { it["running"] == JsonPrimitive(true) }
    val agents = sessions.values.sumOf { (it["agents"] as? JsonArray)?.size ?: 0 }
    val processes = sessions.values.sumOf { (it["processes"] as? JsonArray)?.size ?: 0 }
    val pending = sessions.flatMap { (session, activity) ->
        (activity["requests"] as? JsonArray).orEmpty().mapNotNull {
            val request = it.jsonObject
            val kind = request.string("kind")
            if (session.isBlank() || kind !in setOf("approval", "clarify")) return@mapNotNull null
            val decisions = (request["choices"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            }?.intersect(setOf("once", "deny")) ?: setOf("once", "deny")
            PendingTask(session, request.string("id") ?: return@mapNotNull null,
                kind == "approval", request.string("text").orEmpty(), decisions)
        }
    }
}
internal class AlertReaders {
    // Main thread only. Read the live selection at delivery, including during presence network delays.
    private val readers = mutableMapOf<String, Pair<String, () -> String?>>()
    fun register(device: String, account: String, reading: () -> String?) { readers[device] = account to reading }
    fun remove(device: String) { readers.remove(device) }
    fun active(account: String?, session: String) = readers.values.any { (identity, reading) ->
        account == identity && reading() == session
    }
}

private val terminalStates = setOf("completed", "finished", "failed", "exited", "stopped", "cancelled", "killed", "done")

private fun JsonObject.snoozed(now: Long) = ((get("snooze") as? JsonPrimitive)?.doubleOrNull ?: 0.0) > now

// Only an explicit completion can arm a review. Activity snapshots alone never do.
internal class ReviewQueue {
    private val sent = mutableMapOf<String, String>()
    private val pending = linkedSetOf<String>()
    val waiting get() = pending.isNotEmpty()

    fun receive(event: Signal) {
        if (event.type == "reset") pending.clear()
        val session = event.session ?: return
        if (event.quiet) {
            pending.remove(session)
            return
        }
        when (event.type) {
            "done" -> pending.add(session)
            "attention", "request" -> pending.remove(session)
        }
    }

    fun ready(api: AlertApi, tasks: Tasks): List<String> {
        val rows = pending.associateWith { api.session(it) }
        val now = System.currentTimeMillis() / 1000
        return buildList {
            for ((session, row) in rows) {
                val tail = row?.string("lastId")
                if (row == null || row.snoozed(now) || tail == null || sent[session] == tail ||
                    ((row["unread"] as? JsonPrimitive)?.intOrNull ?: 0) <= 0) {
                    pending.remove(session)
                } else if (row.string("firstUnreadId") != null && tasks.idle(session)) {
                    sent[session] = tail
                    pending.remove(session)
                    add(session)
                }
            }
        }
    }
}

internal class AlertRejected : IOException()

internal class AlertApi(private val config: AlertConfig, client: OkHttpClient) {
    constructor(config: AlertConfig, trust: ClientsTrust) : this(config, trust.client(config.base))

    @Volatile private var stopped = false
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .addInterceptor { chain ->
            if (stopped) throw IOException()
            chain.proceed(chain.request())
        }
        .retryOnConnectionFailure(false).callTimeout(18, TimeUnit.SECONDS).build()
    private val stream = http.newBuilder().callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(75, TimeUnit.SECONDS).build()

    fun cancel() {
        stopped = true
        http.dispatcher.cancelAll() // The event stream shares this private dispatcher.
    }

    private fun json(path: String, post: JsonObject? = null, session: String? = null): JsonObject {
        val request = config.endpoint(path, session)
        if (post != null) request.post(object : RequestBody() {
            private val bytes = post.toString().toByteArray()
            override fun contentType() = "application/json; charset=utf-8".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true // Also prevents OkHttp replay on Retry-After: 0.
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        })
        return http.newCall(request.build()).execute().use { response ->
            if (response.code in 400..499 && response.code !in setOf(408, 429)) throw AlertRejected()
            if (!response.isSuccessful) throw IOException()
            val source = response.body?.source() ?: throw IOException()
            if (source.request(4 * 1024 * 1024L + 1)) throw IOException()
            Json.parseToJsonElement(source.readUtf8()).jsonObject.also {
                if ("error" in it) throw AlertRejected()
            }
        }
    }

    fun hello(): Long {
        val hello = json("hello")
        if (hello.string("identity")?.let(config::matches) != true || hello["version"] != JsonPrimitive(1)) {
            throw AlertRejected()
        }
        return hello.getValue("seq").jsonPrimitive.long.takeIf { it >= 0 } ?: throw IOException()
    }

    fun tasks() = Tasks(json("activity"))

    fun session(id: String) = json("sessions", session = id).getValue("sessions").jsonArray.singleOrNull()?.jsonObject

    fun snoozed(session: String, now: Long): Boolean = session(session)?.snoozed(now) == true

    fun listen(after: Long, connected: () -> Unit = {}, consume: (Signal) -> Unit) {
        stream.newCall(config.events(after)).execute().use { response ->
            if (response.code in listOf(401, 403)) throw AlertRejected()
            val body = response.body ?: throw IOException()
            if (!response.isSuccessful || body.contentType()?.subtype != "event-stream") throw IOException()
            connected()
            readEvents(body.source(), after, consume)
        }
    }

    fun reply(session: String, text: String, requestId: UUID) {
        require(session.isNotBlank() && text.isNotBlank())
        val result = json("send", buildJsonObject {
            put("session", session); put("text", text); put("requestId", requestId.toString()); put("mode", "queue")
        })
        if (result.string("status") !in setOf("accepted", "queued", "scheduled", "completed")) throw IOException()
    }

    fun decide(task: PendingTask, allow: Boolean) {
        val decision = if (allow) "once" else "deny"
        if (!task.approval || task.text.isBlank() || decision !in task.decisions || task !in tasks().pending) {
            throw AlertRejected()
        }
        json("action", buildJsonObject {
            put("session", task.session); put("action", "approve"); put("id", task.id)
            put("decision", decision)
        })
    }
}
