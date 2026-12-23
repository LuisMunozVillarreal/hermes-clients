package com.lm3labs.hermesbridge.conversations

import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

data class ChatSession(val id: String, val title: String, val writable: Boolean = true)

data class ChatMessage(val role: String, val text: String)

class ConversationApi internal constructor(baseUrl: String, private val token: String, http: OkHttpClient) {
    constructor(baseUrl: String, token: String) : this(baseUrl, token, OkHttpClient())

    private val sessionsUrl: HttpUrl
    // The gateway resolves a compressed session to its current continuation on history reads.
    private val continuations = ConcurrentHashMap<String, String>()
    private val client = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    // Unlike a history read, /chat waits for the agent to finish a turn.
    private val chatClient = client.newBuilder()
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(6, TimeUnit.MINUTES)
        .build()

    init {
        val uri = runCatching { URI(baseUrl) }.getOrNull()
        val url = baseUrl.toHttpUrlOrNull()
        require(uri != null && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
            uri.rawPath in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null &&
            url != null && url.isHttps) { "Expected an HTTPS server root" }
        require(token.isNotEmpty() && token.all { it in '!'..'~' }) { "Invalid API key" }
        sessionsUrl = url.newBuilder().addPathSegments("api/sessions").build()
    }

    suspend fun sessions(): List<ChatSession> {
        val url = sessionsUrl.newBuilder().addQueryParameter("limit", "100").build()
        return request(url).rows().map { it.toSession() }
    }

    suspend fun messages(id: String): List<ChatMessage> {
        val url = sessionUrl(id, "messages")
            .addQueryParameter("order", "latest")
            .addQueryParameter("limit", "200")
            .addQueryParameter("include_compacted", "true")
            .addQueryParameter("tool_preview_chars", "1")
            .build()
        val response = request(url)
        val messages = response.rows().mapNotNull { it.toMessage() }
        continuations[id] = response.sessionId()
        return messages
    }

    suspend fun send(id: String, text: String) {
        require(text.isNotBlank()) { "Empty chat message" }
        val body = buildJsonObject { put("message", text) }
        val response = request(sessionUrl(id, "chat").build(), body, chatClient)
        val status = response.string("status")
        val accepted = when (response.string("object")) {
            "hermes.session.chat.completion" -> status == "completed" ||
                ("status" !in response && response.string("delivery_id") != null)
            "hermes.session.chat.queued" -> status == "queued" || status == "claimed"
            else -> false
        }
        if (!accepted) throw IOException("Hermes turn did not complete")
        continuations[id] = response.sessionId()
    }

    suspend fun create(): ChatSession {
        val response = request(sessionsUrl, buildJsonObject { put("source", "api_server") })
        return (response["session"] as? JsonObject)?.toSession() ?: invalidResponse()
    }

    private fun sessionUrl(id: String, action: String): HttpUrl.Builder {
        val target = continuations[id] ?: id
        require(target.isNotBlank() && target != "." && ".." !in target && '/' !in target && '\\' !in target) {
            "Invalid session ID"
        }
        return sessionsUrl.newBuilder().addPathSegment(target).addPathSegment(action)
    }

    private suspend fun request(
        url: HttpUrl,
        body: JsonObject? = null,
        http: OkHttpClient = client,
    ): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .apply { if (body != null) post(OneShotJson(body)) }
            .build()
        val call = http.newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching { readResponse(call) })
        }
    }
}

// OkHttp can otherwise replay a POST on 503 with Retry-After: 0, even with connection retries off.
private class OneShotJson(body: JsonObject) : RequestBody() {
    private val bytes = body.toString().toByteArray()
    override fun isOneShot() = true
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

private class ResponseFailure(message: String) : IOException(message)

private fun invalidResponse(): Nothing = throw ResponseFailure("Invalid Hermes response")

private fun readResponse(call: Call): JsonObject = try {
    call.execute().use { response ->
        if (!response.isSuccessful) throw ResponseFailure("Hermes HTTP ${response.code}")
        val source = response.body?.source() ?: invalidResponse()
        if (source.request(16L * 1024 * 1024 + 1)) throw ResponseFailure("Hermes response too large")
        Json.parseToJsonElement(source.readUtf8()) as? JsonObject ?: invalidResponse()
    }
} catch (failure: ResponseFailure) {
    throw failure
} catch (_: IOException) {
    // Raw protocol errors and JSON diagnostics may include private server output.
    throw IOException("Hermes connection failed")
} catch (_: IllegalArgumentException) {
    invalidResponse()
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.rows() = (get("data") as? JsonArray)?.map { it as? JsonObject ?: invalidResponse() }
    ?: invalidResponse()

private fun JsonObject.sessionId() = string("session_id")?.takeIf { it.isNotBlank() } ?: invalidResponse()

private fun JsonObject.toMessage(): ChatMessage? {
    val role = string("role") ?: return null
    if (role != "user" && role != "assistant") return null
    if (!string("display_kind").isNullOrBlank()) return null
    val text = get("content")?.visibleText()?.takeIf { it.isNotBlank() } ?: return null
    return ChatMessage(role, text)
}

private fun JsonElement.visibleText(): String? = when (this) {
    is JsonPrimitive -> content.takeIf { isString }
    is JsonArray -> mapNotNull { it.visibleText() }.joinToString("\n")
    is JsonObject -> when (string("type")) {
        "text", "input_text", "output_text" -> string("text")
        else -> null
    }
}

private fun JsonObject.toSession(): ChatSession {
    val id = string("id")?.takeIf { it.isNotBlank() } ?: invalidResponse()
    val title = string("title")?.takeIf { it.isNotBlank() } ?: string("preview")?.takeIf { it.isNotBlank() } ?: id
    val source = string("source")
    return ChatSession(id, title, writable = source == "api_server" || source == "bot_room")
}
