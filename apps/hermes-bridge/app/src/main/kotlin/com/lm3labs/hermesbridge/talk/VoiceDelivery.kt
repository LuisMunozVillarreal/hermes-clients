package com.lm3labs.hermesbridge.talk

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.archive.ArchiveSession
import com.lm3labs.hermesbridge.archive.BridgeOperation
import com.lm3labs.hermesbridge.data.NetworkPrivateDns
import com.lm3labs.hermesbridge.data.SyncConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class VoiceDelivery(
    private val context: Context,
    private val receiver: SyncConfigStore,
    private val settings: TalkSettings,
) {
    suspend fun send(note: VoiceNote) = BridgeOperation.shared.run("talk:${note.id}") {
        val config = checkNotNull(receiver.loadForSync())
        check(note.forOrigin(config.baseOrigin) && note.file.length() in 1..MAX_NOTE_BYTES)
        val access = checkNotNull(settings.load(config))
        ArchiveSession(context).useRoute(config) { network, tls ->
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .socketFactory(network.socketFactory)
                .dns(NetworkPrivateDns(network))
                .sslSocketFactory(tls.socketFactory, tls.trustManager)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(6, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(190, TimeUnit.SECONDS).callTimeout(240, TimeUnit.SECONDS).build()
            val request = Request.Builder()
                .url("${config.baseOrigin}/v1/voice-notes/${note.id}")
                .header("Authorization", "Bearer ${access.bearer}")
                .header("X-Bridge-Environment", BuildConfig.BRIDGE_ENVIRONMENT)
                .post(note.file.asRequestBody("audio/mp4".toMediaType()))
                .build()
            post(client.newCall(request), note.id)
            check(note.file.delete())
        }
    }

    // Keep the route until the blocking call has unwound, even on owner cancellation.
    private suspend fun post(call: Call, id: UUID) = coroutineScope {
        val upload = async(Dispatchers.IO) {
            call.execute().use { response ->
                check(response.code == 200)
                val source = checkNotNull(response.body).source()
                check(!source.request(4097))
                verifyReceipt(source.readUtf8(), id)
            }
        }
        try { upload.await() } finally { call.cancel() }
    }

    private fun verifyReceipt(json: String, id: UUID) {
        JsonReader(json.reader()).use { reader ->
            reader.beginObject()
            val fields = mutableMapOf<String, String>()
            while (reader.hasNext()) {
                val key = reader.nextName()
                check(reader.peek() == JsonToken.STRING && key !in fields)
                fields[key] = reader.nextString()
            }
            reader.endObject()
            check(reader.peek() == JsonToken.END_DOCUMENT)
            check(fields.size == 2 && fields["id"] == id.toString())
            val thread = fields.getValue("thread_id")
            check(thread.matches(Regex("[1-9][0-9]{16,19}")) && thread.toULongOrNull() != null)
        }
    }
}
