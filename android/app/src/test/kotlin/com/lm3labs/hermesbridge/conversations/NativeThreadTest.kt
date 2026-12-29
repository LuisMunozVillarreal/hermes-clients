package com.lm3labs.hermesbridge.conversations

import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import android.view.ViewGroup
import android.widget.TextView
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeThreadTest {
    private class Fixture : NativeHost, NativeApi {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override val api: NativeApi get() = this
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val account = "account"
        override val hello = JSONObject()
        override val session = "s"
        override val device = "device"
        override val origin = "https://example.com"
        val drafts = mutableListOf<Pair<String, String?>>()
        val writes = mutableListOf<Pair<String, JSONObject>>()
        var delayed: CompletableDeferred<JSONObject>? = null
        override suspend fun get(path: String, params: Map<String,String>): JSONObject = when(path) {
            "/sessions" -> JSONObject("""{"sessions":[{"id":"s","writable":true}]}""")
            "/history" -> delayed?.await() ?: if (params["before"] == null)
                JSONObject("""{"before":"opaque","messages":[{"id":"2","role":"assistant","text":"**answer**"}]}""")
            else JSONObject("""{"before":null,"messages":[{"id":"1","role":"user","text":"question"},{"id":"2","role":"assistant","text":"old"}]}""")
            else -> error(path)
        }
        override suspend fun post(path: String, body: JSONObject): JSONObject {
            writes.add(path to body)
            return JSONObject()
        }
        override fun draft(text: String, reply: String?) { drafts.add(text to reply) }
        override fun notify(text: String) = fail(text)
        override suspend fun download(id: String) = error(id)
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean) = error(name)
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) = Unit
        override fun close() {}
        var opened: Pair<String?, String?>? = null
        override fun open(id: String?, message: String?) { opened = id to message }
        override fun list() {}
        override fun settings() {}
        override fun archive() {}
        override fun activityCentre() {}
        override fun commands() {}
        override fun refresh() {}
        override fun save(name: String, mime: String, data: ByteArray) {}
        override fun pickFiles() {}
        override fun microphone(allowed: () -> Unit) {}
    }

    private fun NativePanel.labels() = (view as ViewGroup).descendants.filterIsInstance<TextView>().toList()

    private fun NativePanel.action(message: String, action: String) {
        val row = labels().first { it.text.toString() == message }.parent as ViewGroup
        assertTrue(row.performLongClick())
        val list = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().listView
        val index = (0 until list.count).first { list.adapter.getItem(it).toString() == action }
        list.performItemClick(null, index, index.toLong())
    }

    @Test fun verifiedStatusChangesInPlaceAndToolNamesExpand() {
        val host = Fixture()
        val panel = NativeThread(host, null)
        fun load(state: String) {
            host.delayed = CompletableDeferred(JSONObject("""{"messages":[
                {"id":"a","role":"user","text":"question","acknowledgement":"$state"},
                {"id":"b","role":"assistant","text":"answer","acknowledgement":"completed","toolCalls":["lookup","bad name"]}]}"""))
            panel.refresh()
        }
        load("processing")
        val badge = panel.labels().single { it.contentDescription == "Hermes processing" }
        assertEquals("👀", badge.text)
        assertFalse(panel.labels().any { it.text == "✅" })
        for ((state, icon) in mapOf("queued" to "🕓", "completed" to "✅", "failed" to "❌")) {
            load(state)
            assertSame(badge, panel.labels().single { it.contentDescription == "Hermes $state" })
            assertEquals(icon, badge.text)
        }
        load("unknown")
        assertEquals(android.view.View.GONE, badge.visibility)
        panel.labels().single { it.text == "1 tool call" }.performClick()
        assertEquals(android.view.View.VISIBLE, panel.labels().single { it.text == "lookup" }.visibility)
        panel.dispose()
    }

    @Test fun opensOlderTargetAndRepliesToCorrectMessage() {
        val host = Fixture()
        val panel = NativeThread(host, "1")
        panel.refresh()
        val labels = panel.labels()
        assertTrue(labels.any { it.text.toString() == "question" })
        assertTrue(labels.any { it.text.toString() == "answer" })
        assertFalse(labels.any { it.text.toString() == "old" })
        panel.action("question", "Reply")
        assertEquals(listOf("" to "1"), host.drafts)
        panel.dispose()
    }
    @Test fun deltasAreLocalAndNeverReloadHistory() {
        val host = Fixture()
        val panel = NativeThread(host, null)
        panel.refresh()
        val original = panel.labels().first { it.text.toString() == "answer" }
        fun emit(session: String, type: String) = panel.event(JSONObject().put("session", session).put("type", type).put("text", "chunk"))
        emit("elsewhere", "delta")
        repeat(2) { emit("s", "delta") }
        assertTrue(panel.labels().any { it.text.toString() == "chunkchunk" })
        assertTrue(original in panel.labels())
        emit("s", "done")
        assertFalse(panel.labels().any { it.text.contains("chunk") })
        panel.dispose()
    }

    @Test fun staleResponseAfterDisposeCannotPopulatePanel() {
        val host = Fixture()
        val panel = NativeThread(host, null)
        val response = CompletableDeferred<JSONObject>()
        host.delayed = response
        panel.refresh()
        panel.dispose()
        response.complete(JSONObject("""{"messages":[{"role":"user","id":"9","text":"stale"}]}"""))
        assertFalse(panel.labels().any { it.text.toString() == "stale" })
        assertTrue(host.scope.isActive)
    }

    @Test fun bookmarkUsesSessionAndNestedPatch() {
        val host = Fixture()
        val panel = NativeThread(host, null)
        panel.refresh()
        panel.action("answer", "Bookmark")
        val (path, body) = host.writes.single()
        assertEquals("/meta", path)
        assertEquals("s", body.getString("session"))
        val mark = body.getJSONObject("patch").getJSONObject("bookmark")
        assertTrue(mark.getBoolean("on"))
        assertEquals("2", mark.getString("id"))
        panel.dispose()
    }

    @Test fun readReceiptRequiresVisibleEndAndCurrentTail() {
        val meta = JSONObject("""{"readId":"1","lastId":"2","unread":1}""")
        assertNull(nativeThreadReceipt(meta, "2", false, true))
        assertNull(nativeThreadReceipt(meta, "2", true, false))
        assertNull(nativeThreadReceipt(meta, "1", true, true))
        assertEquals("2", nativeThreadReceipt(meta, "2", true, true))
        assertNull(nativeThreadReceipt(meta.put("unread", 0), "2", true, true))
    }

    @Test fun sameServerMessageLinksOpenNatively() {
        val host = Fixture()
        val ui = NativeThreadUi(host)
        val box = ui.column()
        ui.rich(box, "[jump](${host.origin}${WorkspacePolicy.UI_PATH}#session=abc&message=m%3A2)")
        val view = box.getChildAt(0) as TextView
        val text = view.text as android.text.Spanned
        text.getSpans(0, text.length, android.text.style.ClickableSpan::class.java).single().onClick(view)
        assertEquals("abc" to "m:2", host.opened)
        ui.dispose()
    }

    @Test fun onlyCredentialFreeWebLinksAreActive() {
        assertTrue(nativeThreadLink("https://example.com/x?a=2"))
        for (bad in listOf("javascript:alert(1)", "file:///x", "https://u:p@example.com", "https://example.com\\@evil.com")) {
            assertFalse(nativeThreadLink(bad))
        }
    }

    @Test fun markdownKeepsCodeLiteralAndRendersTableTasksAndEmphasis() {
        val ui = NativeThreadUi(Fixture())
        val box = ui.column()
        ui.rich(box, "# Title\n- [x] **ready**\n\nName | Count\n--- | ---\nTest | 5\n```kotlin\nval x = \"**literal**\"\n```")
        val labels = box.descendants.filterIsInstance<TextView>().map { it.text }.toList()
        val paragraph = labels.first { it.contains("☑ ready") } as android.text.Spanned
        assertTrue(paragraph.getSpans(0, paragraph.length, android.text.style.StyleSpan::class.java).size >= 2)
        assertTrue(labels.any { it.toString() == "Count" })
        assertTrue(labels.any { it.contains("**literal**") })
        ui.dispose()
    }

    @Test fun htmlPreviewCannotLaunchLinksOrLoadImages() {
        val preview = nativeThreadHtml("""<h1>Title</h1><script>bad()</script><img src="https://example.com"><a href="file:///x">text</a>""")
        assertTrue(preview.contains("Title"))
        assertTrue(preview.contains("text"))
        assertFalse(preview.contains("bad()"))
        assertTrue(preview.getSpans(0, preview.length, android.text.style.ClickableSpan::class.java).isEmpty())
        assertTrue(preview.getSpans(0, preview.length, android.text.style.ImageSpan::class.java).isEmpty())
    }
}
