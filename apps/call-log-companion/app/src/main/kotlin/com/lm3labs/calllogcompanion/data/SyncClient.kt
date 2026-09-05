package com.lm3labs.calllogcompanion.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val CONNECT_TIMEOUT_SECONDS = 6L
private const val READ_TIMEOUT_SECONDS = 6L
private const val WRITE_TIMEOUT_SECONDS = 6L
private const val CALL_TIMEOUT_SECONDS = 12L
private const val JSON_MIME = "application/json"

object NormalizeConstants {
    const val HEALTH_PATH = "/v1/health"
    const val PHONE_DATA_PATH = "/v1/phone-data"
}

sealed class NetworkOutcome {
    data object Success : NetworkOutcome()
    data class Retryable(val reason: String, val status: Int? = null) : NetworkOutcome()
    data class Failure(val reason: String, val status: Int? = null) : NetworkOutcome()
}

fun indicatesReachableReceiver(outcome: NetworkOutcome): Boolean =
    outcome is NetworkOutcome.Success ||
        (outcome is NetworkOutcome.Failure && outcome.status != null)

class SyncClient(
    private val configOrigin: String,
    private val token: String,
    socketFactory: SocketFactory,
    client: OkHttpClient = buildDefaultHttpClient(),
    dns: Dns = PrivateOnlyDns(),
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
) {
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
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    }

    suspend fun checkHealth(): NetworkOutcome {
        val request = Request.Builder()
            .url(configOrigin + NormalizeConstants.HEALTH_PATH)
            .get()
            .header("Authorization", "Bearer $token")
            .build()
        return executeRequest(request)
    }

    suspend fun upload(payloadJson: String): NetworkOutcome {
        val mediaType = JSON_MIME.toMediaType()
        val request = Request.Builder()
            .url(configOrigin + NormalizeConstants.PHONE_DATA_PATH)
            .post(payloadJson.toRequestBody(mediaType))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", JSON_MIME)
            .build()
        return executeRequest(request)
    }

    private suspend fun executeRequest(request: Request): NetworkOutcome =
        suspendCancellableCoroutine { continuation ->
            val call = try {
                client.newCall(request)
            } catch (_: Exception) {
                continuation.resume(NetworkOutcome.Failure("unknown"))
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (continuation.isActive) {
                            continuation.resume(NetworkOutcome.Retryable("io_error"))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            val outcome = when (val code = response.code) {
                                in 200..299 -> NetworkOutcome.Success
                                401, 403 -> NetworkOutcome.Failure("forbidden", code)
                                400, 422 -> NetworkOutcome.Failure("validation", code)
                                404 -> NetworkOutcome.Failure("route_not_found", code)
                                413 -> NetworkOutcome.Failure("route_not_found", code)
                                408, 429, in 500..599 -> NetworkOutcome.Retryable(
                                    "server_unavailable",
                                    code,
                                )
                                else -> NetworkOutcome.Failure("unexpected", code)
                            }
                            if (continuation.isActive) continuation.resume(outcome)
                        }
                    }
                },
            )
        }
}
