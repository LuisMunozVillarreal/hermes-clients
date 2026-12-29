package com.lm3labs.hermesbridge.data

import com.lm3labs.hermesbridge.archive.ArchiveError
import com.lm3labs.hermesbridge.archive.ArchiveFailure
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

private const val CONNECT_TIMEOUT_SECONDS = 6L
private const val READ_TIMEOUT_SECONDS = 6L
private const val WRITE_TIMEOUT_SECONDS = 6L
private const val CALL_TIMEOUT_SECONDS = 12L
private const val JSON_MIME = "application/json"

sealed class NetworkOutcome {
    data object Success : NetworkOutcome()
    data class Retryable(val reason: String, val status: Int? = null) : NetworkOutcome()
    data class Failure(val reason: String, val status: Int? = null) : NetworkOutcome()
}

fun indicatesReachableReceiver(outcome: NetworkOutcome): Boolean =
    outcome is NetworkOutcome.Success

class SyncClient(
    private val configOrigin: String,
    private val token: String,
    socketFactory: SocketFactory,
    client: OkHttpClient = buildDefaultHttpClient(),
    dns: Dns = PrivateOnlyDns(),
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
) {
    private val diagnostics = ConnectionDiagnostics.shared.currentSession()
    private val client = client.newBuilder().apply {
        if (sslSocketFactory != null && trustManager != null) {
            sslSocketFactory(sslSocketFactory, trustManager)
        }
    }
        .socketFactory(socketFactory)
        .dns(dns)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    companion object {
        private fun buildDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
        // Drop idle sockets before the receiver's default five-second keepalive expires.
        .connectionPool(ConnectionPool(1, 4, TimeUnit.SECONDS))
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    }

    suspend fun archiveRequest(path: String, environment: String, body: String? = null, device: String? = null): JsonObject {
        val request = Request.Builder().url(configOrigin + path)
            .header("Authorization", "Bearer $token").header("X-Bridge-Environment", environment)
            .apply {
                if (device != null) header("X-Bridge-Device", device)
                if (body == null) get() else {
                    // OkHttp can follow a 503 Retry-After: 0 even with connection retries off.
                    val bytes = body.toByteArray()
                    post(object : RequestBody() {
                        override fun isOneShot() = true
                        override fun contentType() = JSON_MIME.toMediaType()
                        override fun contentLength() = bytes.size.toLong()
                        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
                    })
                }
            }.build()
        val operation = when {
            path == "/archive" && body == null -> ReceiverOperation.IDENTITY
            path == "/reconcile" && body != null -> ReceiverOperation.RECONCILE
            path == "/batches" -> ReceiverOperation.UPLOAD
            else -> ReceiverOperation.OTHER
        }
        val safeRead = operation == ReceiverOperation.IDENTITY || operation == ReceiverOperation.RECONCILE
        var http = client
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return execute(http.newCall(request))
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                val failure = error.classify()
                val reconnect = safeRead && http === client &&
                    (failure == TransportFailure.EOF || failure == TransportFailure.SOCKET)
                diagnostics?.networkFailure(operation, failure, reconnect)
                if (!reconnect) throw ArchiveFailure(ArchiveError.NETWORK, failure != TransportFailure.TLS)
                // Keep route, DNS and TLS settings, but never reuse another idle socket for recovery.
                http = client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
            }
        }
    }

    private suspend fun execute(call: Call): JsonObject = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw ArchiveFailure(
                            when (it.code) {
                                401 -> ArchiveError.AUTHENTICATION
                                403 -> ArchiveError.WRONG_ENVIRONMENT
                                404 -> ArchiveError.UNSUPPORTED
                                409 -> ArchiveError.RECONCILE_REQUIRED
                                else -> ArchiveError.NETWORK
                            }, it.code == 408 || it.code == 429 || it.code >= 500)
                        val source = it.body?.source() ?: throw ArchiveFailure(ArchiveError.INVALID_ACK)
                        if (source.request(262145)) throw ArchiveFailure(ArchiveError.INVALID_ACK)
                        Json.parseToJsonElement(source.readUtf8()) as JsonObject
                    }
                }.recoverCatching { error ->
                    if (error is ArchiveFailure || error is IOException || error is kotlinx.coroutines.CancellationException) throw error
                    throw ArchiveFailure(ArchiveError.INVALID_ACK)
                }
                if (continuation.isActive) continuation.resumeWith(result)
            }
        })
    }
}
private fun IOException.classify(): TransportFailure {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(10).toList()
    return when {
        causes.any { it is SSLException || it is CertificateException } -> TransportFailure.TLS
        causes.any { it is UnknownHostException } -> TransportFailure.DNS
        causes.any { it is ConnectException || it is NoRouteToHostException } -> TransportFailure.CONNECT
        causes.any { it is SocketTimeoutException } -> TransportFailure.TIMEOUT
        causes.any { it is InterruptedIOException } -> TransportFailure.INTERRUPTED
        causes.any { it is EOFException } -> TransportFailure.EOF
        causes.any { it is SocketException } -> TransportFailure.SOCKET
        else -> TransportFailure.IO
    }
}