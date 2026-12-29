package com.lm3labs.hermesbridge.conversations

import com.lm3labs.hermesbridge.conversations.WorkspacePolicy.API_PATH
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.single
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.BufferedSource
import org.json.JSONObject

internal class NativeClient(
    url: String, token: String, client: OkHttpClient = OkHttpClient(), trust: ClientsTrust? = null,
    private val changed: (NativeApi) -> Unit = {},
) : NativeApi {
    private val base = url.toHttpUrlOrNull() ?: throw NativeFailure("Enter a bare HTTPS origin.")
    override val origin = base.toString().removeSuffix("/")
    private var credential: String? = token
    private val active = mutableSetOf<Call>()

    init {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawQuery != null ||
            uri.rawFragment != null || uri.rawPath !in setOf("", "/") || uri.rawAuthority.endsWith(':')) {
            throw NativeFailure("Enter a bare HTTPS origin.")
        }
        if (!base.isHttps && base.host !in setOf("localhost", "127.0.0.1", "::1")) {
            throw NativeFailure("Use a trusted HTTPS connection.")
        }
        if (token.isEmpty() || token.any { it !in '!'..'~' }) {
            throw NativeFailure("Enter a valid access token.")
        }
    }

    private val http = (trust?.client(base, client, discover = true) ?: client).newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES).cache(null)
        .callTimeout(60, SECONDS).readTimeout(60, SECONDS).writeTimeout(60, SECONDS).build()
    private val files = http.newBuilder().callTimeout(180, SECONDS)
        .readTimeout(180, SECONDS).writeTimeout(180, SECONDS).build()
    private val stream = http.newBuilder().callTimeout(0, SECONDS).readTimeout(45, SECONDS).build()

    override fun close() {
        val calls = synchronized(active) {
            credential = null
            active.toList()
        }
        calls.forEach { it.cancel() }
    }

    override suspend fun get(path: String, params: Map<String, String>) = json(path, params)

    override suspend fun post(path: String, body: JSONObject) =
        json(path, emptyMap(), OneShot("application/json", body.toString().toByteArray()))

    override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean): JSONObject {
        if (data.size > MAX_FILE) throw failure(413, true)
        return json("/files", mapOf("name" to name, "voice" to if (voice) "1" else "0"), OneShot(mime, data))
    }

    private suspend fun json(path: String, params: Map<String, String>, body: OneShot? = null) =
        request<JSONObject>(path, params, body) { source, send ->
            if (source.request(16 * 1024 * 1024L + 1)) throw IOException()
            send(JSONObject(source.readUtf8()))
        }.single()

    override suspend fun download(id: String): ByteArray {
        if (!id.matches(Regex("[a-zA-Z0-9_-]+"))) throw NativeFailure("Invalid file.")
        return request<ByteArray>("/files/$id", emptyMap()) { source, send ->
            if (source.request(MAX_FILE + 1)) throw IOException()
            send(source.readByteArray())
        }.single()
    }

    override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) {
        request<JSONObject>("/events", mapOf("after" to after.toString(), "device" to device), streaming = true) { source, send ->
            val data = StringBuilder()
            while (!source.exhausted()) {
                val line = source.readUtf8LineStrict(MAX_EVENT)
                if (line.startsWith("data:")) {
                    if (data.length + line.length > MAX_EVENT) throw IOException()
                    data.appendLine(line.substring(5))
                } else if (line.isEmpty() && data.isNotEmpty()) {
                    if (!send(JSONObject(data.toString()))) break
                    data.clear()
                }
            }
        }.collect { receive(it) }
    }

    // Keep the cancellation hook installed until the body finishes, not just until headers arrive.
    private fun <T> request(
        path: String, params: Map<String, String>, body: OneShot? = null, streaming: Boolean = false,
        read: (BufferedSource, (T) -> Boolean) -> Unit,
    ): Flow<T> = callbackFlow {
        if (!path.matches(Regex("/[a-z]+(?:/[a-zA-Z0-9_-]+)?"))) throw NativeFailure("Invalid Hermes Clients route.")
        val target = base.newBuilder().encodedPath(API_PATH + path).apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val transport = when {
            streaming -> stream
            path == "/files" || path.startsWith("/files/") -> files
            else -> http
        }
        val call = synchronized(active) {
            val key = credential ?: throw NativeFailure("Disconnected.")
            val request = Request.Builder().url(target).header("Authorization", "Bearer $key")
                .header("Cache-Control", "no-store").apply {
                    if (streaming) header("Accept", "text/event-stream")
                    if (body != null) post(body)
                }.build()
            transport.newCall(request).also { active.add(it) }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (e is CertificateChanged) changed(this@NativeClient)
                channel.close(if (e is TrustOffer || e is CertificateChanged) e else failure(0, body?.started == true))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val payload = it.body ?: throw IOException()
                        if (!it.isSuccessful || (streaming && payload.contentType()?.subtype != "event-stream")) {
                            throw IOException()
                        }
                        read(payload.source()) { value -> !call.isCanceled() && trySendBlocking(value).isSuccess }
                    }
                    channel.close()
                } catch (_: Exception) {
                    channel.close(failure(response.code, body != null))
                }
            }
        })
        awaitClose {
            synchronized(active) { active.remove(call) }
            call.cancel()
        }
    }.buffer(0)

    // retryOnConnectionFailure alone does not prevent a 503 Retry-After: 0 replay.
    private class OneShot(mime: String, private val data: ByteArray) : RequestBody() {
        private val type = mime.takeIf { value -> value.all { it in ' '..'~' } }?.toMediaTypeOrNull()
            ?: "application/octet-stream".toMediaType()
        override fun contentType() = type
        override fun contentLength() = data.size.toLong()
        override fun isOneShot() = true
        @Volatile var started = false
            private set
        override fun writeTo(sink: BufferedSink) {
            started = true
            sink.write(data)
        }
    }

    private companion object {
        const val MAX_FILE = 32 * 1024 * 1024L
        const val MAX_EVENT = 1024 * 1024L

        fun failure(status: Int, write: Boolean): NativeFailure {
            val uncertain = write && (status < 300 || status >= 500 || status == 408 || status == 409)
            val message = if (uncertain) "Delivery is uncertain. Check the conversation before resending." else when (status) {
                401 -> "Check your access token."
                403 -> "This action or origin is not permitted."
                404 -> "Check the server address and that the Hermes Clients plugin is enabled."
                400 -> "Hermes Clients could not accept that request."
                413 -> "The file is too large."
                else -> "Could not reach the Hermes Clients workspace."
            }
            return NativeFailure(message, uncertain, status)
        }
    }
}
