package com.lm3labs.hermesbridge.voice

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class VoiceFailure(message: String) : IOException(message)
data class VoiceAnswer(val id: String, val sdp: String)

/** Authenticated dashboard protocol, not the unrelated call-log receiver or OpenAI API. */
class VoiceGateway(
    private val config: VoiceConfig,
    private val scope: CoroutineScope,
    private val onFrame: (JsonObject) -> Unit,
    private val onFailure: () -> Unit,
    client: OkHttpClient = OkHttpClient(),
) : VoiceConnection {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var closed = false
    private var sequence = 0
    private val ready = CompletableDeferred<Unit>()
    private val pending = mutableMapOf<String, CompletableDeferred<JsonObject>>()
    private var heartbeat: Job? = null
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()

    private fun request(path: String, body: JsonObject? = null): Request {
        val url = config.origin.toHttpUrl().newBuilder().encodedPath(path)
            .addQueryParameter("profile", config.profile).build()
        return Request.Builder().url(url).header("Authorization", "Bearer ${config.token}")
            .header("Accept", "application/json")
            .apply { if (body != null) post(body.toString().toRequestBody("application/json".toMediaType())) }.build()
    }
    private suspend fun json(path: String, body: JsonObject? = null): JsonObject {
        if (closed) throw CancellationException()
        val call = http.newCall(request(path, body)); calls.add(call)
        return try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(VoiceFailure("Gateway connection failed. Check HTTPS, network and authorization."))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                if (!it.isSuccessful) throw VoiceFailure(when (it.code) {
                                    401, 403 -> "Gateway authorization expired or was refused. Enter a new gateway access token."
                                    404 -> "This gateway lacks the required Live voice or authentication route."
                                    else -> "Gateway request failed (HTTP ${it.code})."
                                })
                                val source = it.body?.source() ?: throw VoiceFailure("Empty gateway response.")
                                if (source.request(262145)) throw VoiceFailure("Gateway response exceeded the voice limit.")
                                Json.parseToJsonElement(source.readUtf8()).jsonObject
                            }
                        }
                        if (cont.isActive) result.fold({ cont.resume(it) }, {
                            cont.resumeWithException(if (it is VoiceFailure) it else VoiceFailure("Invalid gateway response."))
                        })
                    }
                })
            }
        } finally { calls.remove(call) }
    }
    override suspend fun checkStatus() {
        val status = json("/api/audio/voice-live/status")
        if (status["ok"] != JsonPrimitive(true)) throw VoiceFailure("Gateway Live voice status is unavailable.")
        if (status.text("mode") != "gpt-live") throw VoiceFailure("Enable gpt-live voice mode on the selected gateway profile.")
        if (status["available"] != JsonPrimitive(true)) throw VoiceFailure("The selected gateway profile needs a server-side OpenAI Live API key.")
    }
    override suspend fun exchange(sdp: String): VoiceAnswer {
        require(sdp.isNotBlank() && sdp.length <= 131072)
        val response = json("/api/audio/voice-live/session", buildJsonObject {
            put("sdp", sdp); put("history", JsonArray(emptyList()))
        })
        val id = response.obj("session").text("id")
        val answer = response.obj("transport").text("sdp")
        if (response["ok"] != JsonPrimitive(true) || id.isBlank() || answer.isBlank()) throw VoiceFailure("Invalid Live session answer.")
        return VoiceAnswer(id, answer)
    }
    override suspend fun connect(): String {
        // A new single-use ticket binds the socket to the server-verified user identity.
        val ticket = json("/api/auth/ws-ticket", buildJsonObject {}).text("ticket")
        if (ticket.isBlank() || ticket.length > 4096) throw VoiceFailure("Gateway did not issue an authenticated WebSocket ticket.")
        val url = config.origin.toHttpUrl().newBuilder().encodedPath("/api/ws")
            .addQueryParameter("profile", config.profile).addQueryParameter("ticket", ticket).build()
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 262144) { scope.launch { failed() }; return }
                scope.launch {
                    if (closed) return@launch
                    try {
                        // The upstream writer may coalesce newline-delimited notification frames.
                        for (line in text.lineSequence().filter { it.isNotBlank() }) {
                            val frame = Json.parseToJsonElement(line).jsonObject
                            if (frame.text("method") == "event" && frame.obj("params").text("type") == "gateway.ready") ready.complete(Unit)
                            val waiter = if (!frame.containsKey("method")) pending.remove(frame.text("id")) else null
                            if (waiter != null) {
                                if (frame.containsKey("error")) waiter.completeExceptionally(VoiceFailure("Gateway refused a voice session operation."))
                                else waiter.complete(frame.obj("result"))
                            } else onFrame(frame)
                        }
                    } catch (_: Exception) { failed() }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { scope.launch { failed() } }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { scope.launch { failed() } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); scope.launch { failed() } }
        })
        withTimeout(30_000) { ready.await() }
        // Without this advertisement the gateway fails interactive requests before
        // they reach our explicit deny-and-end handler.
        rpc("client.capabilities", fields = buildJsonObject { put("server_requests", true) })
        val result = rpc("session.create", fields = buildJsonObject {
            put("source", "bridge"); put("title", "Hermes Bridge voice")
            put("close_on_disconnect", true); put("follow_profile_config", true)
        })
        val sid = result.text("session_id")
        if (sid.isBlank()) throw VoiceFailure("Gateway did not return a runtime session ID.")
        heartbeat = scope.launch {
            try { while (isActive) { delay(15_000); rpc("gateway.ping") } }
            catch (_: CancellationException) { }
            catch (_: Exception) { failed() }
        }
        return sid
    }
    private suspend fun rpc(method: String, sessionId: String? = null, fields: JsonObject = buildJsonObject {}): JsonObject {
        val id = "gateway-${++sequence}"
        val result = CompletableDeferred<JsonObject>(); pending[id] = result
        try {
            if (!send(VoiceProtocol.rpc(id, method, config.profile, sessionId, fields))) throw VoiceFailure("Gateway socket is closed.")
            return withTimeout(30_000) { result.await() }
        } finally { pending.remove(id) }
    }
    override fun send(frame: JsonObject): Boolean = !closed && socket?.send(frame.toString()) == true
    private fun failed() {
        if (closed) return
        ready.completeExceptionally(VoiceFailure("Gateway socket failed."))
        pending.values.forEach { it.completeExceptionally(VoiceFailure("Gateway socket failed.")) }; pending.clear()
        onFailure()
    }
    override fun close(sessionId: String?) {
        if (closed) return
        sessionId?.let {
            send(VoiceProtocol.rpc("close-interrupt", "session.interrupt", config.profile, it))
            send(VoiceProtocol.rpc("close-session", "session.close", config.profile, it))
        }
        closed = true; heartbeat?.cancel(); calls.forEach { it.cancel() }; calls.clear()
        pending.values.forEach { it.cancel() }; pending.clear(); ready.cancel()
        // Graceful WS close flushes the teardown RPCs; close_on_disconnect is the server-side backstop.
        socket?.close(1000, "Voice ended"); socket = null
    }
}
