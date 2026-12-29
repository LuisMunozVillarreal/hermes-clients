package com.lm3labs.hermesbridge.conversations

import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

internal interface NativeApi {
    val origin: String
    suspend fun get(path: String, params: Map<String, String> = emptyMap()): JSONObject
    suspend fun post(path: String, body: JSONObject): JSONObject
    suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean): JSONObject
    suspend fun download(id: String): ByteArray
    suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit)
    fun close()
}
internal class NativeFailure(message: String, val uncertain: Boolean = false, val status: Int = 0) : java.io.IOException(message)

internal interface NativeHost {
    val activity: ComponentActivity
    val api: NativeApi
    val scope: CoroutineScope // main, cancelled on disconnect
    val account: String // stable hashed origin + identity
    val hello: JSONObject
    val session: String? // null for new
    val device: String
    fun open(id: String?, message: String? = null)
    fun list()
    fun settings()
    fun archive()
    fun activityCentre()
    fun requestInput(id: String) = activityCentre()
    fun commands()
    fun refresh()
    fun notify(text: String)
    fun draft(text: String, reply: String? = null)
    fun save(name: String, mime: String, data: ByteArray)
    fun pickFiles()
    fun microphone(allowed: () -> Unit)
}
internal interface NativePanel {
    val view: View
    fun refresh()
    fun dispose() {}
    fun event(data: JSONObject) {}
}
internal interface NativeEditor : NativePanel {
    fun draft(text: String, reply: String?)
    fun stage(uris: List<Uri>)
    fun voice()
    fun pause()
    fun resume()
}
