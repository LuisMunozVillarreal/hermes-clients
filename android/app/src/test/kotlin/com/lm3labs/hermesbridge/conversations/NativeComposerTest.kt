package com.lm3labs.hermesbridge.conversations

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeComposerTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun box(account: String = "owner") = NativeComposerBox(tmp.root, account)
    private val sent = mutableListOf<JSONObject>()
    private var uploads = 0
    private var answer: (JSONObject) -> JSONObject = { JSONObject().put("status", "accepted").put("session", "created") }
    private val api = object : NativeApi {
        override val origin = "https://example.com"
        override suspend fun post(path: String, body: JSONObject): JSONObject {
            assertEquals("/send", path)
            sent.add(body)
            return answer(body)
        }
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean): JSONObject {
            assertTrue(voice)
            assertArrayEquals(byteArrayOf(1,2), data)
            return JSONObject().put("id", "file-${++uploads}")
        }
        override suspend fun get(path: String, params: Map<String,String>) = JSONObject()
        override suspend fun download(id: String) = byteArrayOf()
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) {}
        override fun close() {}
    }

    @Test fun uncertainAdmissionBlocksOnlyThatConversationAcrossRestart() = runBlocking {
        val store = box()
        for (id in listOf("a", "a", "b")) store.enqueue(id, ComposerDraft(text = id), "queue")
        answer = { if (it.getString("session") == "a") throw IOException() else JSONObject().put("status", "queued").put("session", "b") }
        store.drain(api) { _, _ -> }
        box().drain(api) { _, _ -> }
        assertEquals(listOf("a", "b"), sent.map { it.getString("session") })
        assertEquals(listOf("uncertain", "queued"), box().read().pending.map { it.status })
        assertTrue(box("second").read().pending.isEmpty())
    }

    @Test fun manualVoiceKeepsDraftAndExplicitRetryReusesUpload() = runBlocking {
        val store = box()
        val draft = ComposerDraft("keep", reply = "12", at = 9999999999L)
        store.save("chat", draft)
        val voice = ComposerFile("note.m4a", "audio/mp4", voice = true)
        store.file(voice).writeBytes(byteArrayOf(1,2))
        store.enqueue("chat", ComposerDraft(files = listOf(voice)), "steer", clear = false)
        answer = { JSONObject() }
        store.drain(api) { _, _ -> }
        val item = box().read().pending.single()
        assertEquals("uncertain", item.status)
        assertEquals(draft, box().read().draft("chat"))
        assertFalse(sent.single().has("replyTo"))
        assertEquals("steer", sent.single().getString("mode"))
        assertEquals("file-1", sent.single().getJSONArray("files").getString(0))
        store.resolve(item, true)
        answer = { JSONObject().put("status", "completed").put("session", "chat") }
        store.drain(api) { _, _ -> }
        assertEquals(1, uploads)
        assertNotEquals(sent.first().getString("requestId"), sent.last().getString("requestId"))
        assertFalse(store.file(voice).exists())
    }

    @Test fun expiredScheduleRequiresExplicitSendNow() = runBlocking {
        val store = box()
        store.enqueue(null, ComposerDraft("old", at = 1), "queue")
        store.drain(api) { _, _ -> }
        assertTrue(sent.isEmpty())
        val item = store.read().pending.single()
        assertEquals("expired", item.status)
        store.resolve(item, true)
        store.drain(api) { _, receipt -> assertEquals("created", receipt.getString("session")) }
        assertTrue(sent.single().isNull("session"))
        assertFalse(sent.single().has("at"))
    }

    @Test fun committedSendingMarkerPreventsReplayAfterInterruption() = runBlocking {
        val store = box()
        val draft = ComposerDraft("reply", reply = "42", at = 9999999999L)
        store.save("x", draft)
        store.enqueue("x", draft, "interrupt")
        answer = { throw kotlinx.coroutines.CancellationException() }
        try {
            store.drain(api) { _, _ -> }
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        box().drain(api) { _, _ -> }
        assertEquals("sending", box().read().pending.single().status)
        assertEquals(ComposerDraft(), box().read().draft("x"))
        assertEquals("interrupt", sent.single().getString("mode"))
        assertEquals("42", sent.single().getString("replyTo"))
        assertEquals(9999999999L, sent.single().getLong("at"))
    }

    @Test fun knownOfflineBeforeWriteReplaysSameRequestOnReconnect() = runBlocking {
        val store = box()
        store.enqueue(null, ComposerDraft("hello"), "queue")
        answer = { throw NativeFailure("offline") }
        store.drain(api) { _, _ -> }
        assertEquals("queued", store.read().pending.single().status)
        answer = { JSONObject().put("status", "accepted").put("session", "created") }
        box().drain(api) { _, _ -> error("presentation failed") }
        assertTrue(store.read().pending.isEmpty())
        assertEquals(sent.first().getString("requestId"), sent.last().getString("requestId"))
    }

    @Test fun storedDraftAndOutboxSurviveRetiredPreferences() = runBlocking {
        val store = box()
        val draft = ComposerDraft("keep", reply = "12", at = 9999999999L)
        store.save("chat", draft)
        val item = store.enqueue("other", ComposerDraft("queued"), "queue")
        val metadata = tmp.root.listFiles()!!.single().resolve("state.json")
        metadata.writeText(JSONObject(metadata.readText()).put("retiredPreference", 5).toString())
        assertEquals(draft, box().read().draft("chat"))
        assertEquals(listOf(item), box().read().pending)
        store.busyMode("steer")
        assertFalse(JSONObject(metadata.readText()).has("retiredPreference"))
    }
}
