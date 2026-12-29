package com.lm3labs.hermesbridge.conversations

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import com.google.android.material.button.MaterialButton
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeListTest {
    private class Fixture : NativeHost, NativeApi {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).apply {
            get().setTheme(R.style.Theme_HermesClients)
        }.setup().get()
        override val api = this
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val account = "demo"
        override val hello = JSONObject()
        override val session: String? = null
        override val device = "device"
        override val origin = "https://example.com"
        val opens = mutableListOf<Pair<String?, String?>>()
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        var sessions = JSONArray()
        var work = JSONObject()
        var fetch: suspend (String, Map<String, String>) -> JSONObject = { path, _ ->
            if (path == "/activity") JSONObject().put("sessions", work)
            else JSONObject().put("sessions", sessions).put("matches", JSONArray())
        }
        override suspend fun get(path: String, params: Map<String, String>): JSONObject {
            calls += path to params
            return fetch(path, params)
        }
        override fun open(id: String?, message: String?) { opens += id to message }
        override fun list() = Unit
        override fun archive() = Unit
        override fun commands() = Unit
        override fun settings() = Unit
        override fun activityCentre() = Unit
        override fun refresh() = Unit
        override fun notify(text: String) = Unit
        override fun draft(text: String, reply: String?) = Unit
        override fun save(name: String, mime: String, data: ByteArray) = Unit
        override fun pickFiles() = Unit
        override fun microphone(allowed: () -> Unit) = Unit
        override fun close() = Unit
        val posts = mutableListOf<Pair<String, JSONObject>>()
        override suspend fun post(path: String, body: JSONObject): JSONObject {
            posts += path to body
            return JSONObject()
        }
        override suspend fun download(id: String): ByteArray = error(id)
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean): JSONObject = error(name)
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) = Unit

        val requests = mutableListOf<String>()
        override fun requestInput(id: String) { requests.add(id) }
        val panel = NativeList(this)
        private val list get() = panel.view
        fun views() = sequence {
            // Recycle rows like ListView instead of inflating every Material control on each scan.
            val recycled = mutableMapOf<Int, View>()
            for (i in 0 until list.adapter.count) {
                val type = list.adapter.getItemViewType(i)
                val v = list.adapter.getView(i, recycled[type], list)
                if (type >= 0) recycled[type] = v
                yield(v)
                if (v is ViewGroup) yieldAll(v.descendants)
            }
        }
        fun text(label: String) = views().filterIsInstance<TextView>().first { it.text.toString() == label }
        fun action(label: String) = views().first { it.contentDescription == label }.performClick()
    }

    @Test fun filtersDistinguishUnknownFromIdleAndIncludeAgentAndRequestStates() {
        val row = JSONObject("""{"id":"abc","pinned":true,"unread":1,"bookmarks":["id"]}""")
        val work = JSONObject("""{"running":true,"outcome":"failed","requests":[{"kind":"approval"},{"kind":"clarify"}],
            "agents":[{"status":"queued"},{"status":"running"}],"processes":[{}],"tool":"search"}""")
        val flags = NativeListSession(row, work).flags
        assertEquals(NativeListFilter.entries.toSet() - setOf(NativeListFilter.ALL, NativeListFilter.IDLE,
            NativeListFilter.COMPLETED), flags)
        assertFalse(NativeListFilter.IDLE in NativeListSession(row, null).flags)
        val idle = NativeListSession(row, JSONObject("""{"running":false,"outcome":"completed"}"""))
        assertTrue(NativeListFilter.IDLE in idle.flags && NativeListFilter.COMPLETED in idle.flags)
    }

    @Test fun archiveCoverageAppliesToMessageHitsAndCountsDistinctChats() = with(Fixture()) {
        sessions = JSONArray("""[{"id":"current","threadId":"1","discordArchived":false},
            {"id":"unknown","threadId":"2"},{"id":"manual","closed":true},
            {"id":"both","threadId":"3","discordArchived":true,"snooze":3000000000}]""")
        panel.refresh()
        fun visible(title: String) = views().filterIsInstance<TextView>().any { it.text.toString() == title }
        text("Open").performClick()
        assertFalse(visible("unknown"))
        text("current")
        fetch = { _, _ -> JSONObject().put("sessions", sessions).put("matches",
            JSONArray("""[{"session":"both","id":"m","text":"found needle"}]""")) }
        views().filterIsInstance<EditText>().single().setText("needle")
        text("Search").performClick()
        text("Closed").performClick()
        text("manual")
        text("found needle")
        text("2 chats")
        text("Snoozed").performClick()
        text("found needle")
        text("Discord archived").performClick()
        text("1 chat")
        text("Discord archive status unavailable for some chats.")
        assertFalse(visible("manual"))
        text("All").performClick()
        text("unknown")
        text("4 chats")
        panel.dispose()
    }

    @Test fun workspaceTotalsIncludeHiddenChatsButNeverQueuedOrStaleWork() = with(Fixture()) {
        sessions = JSONArray("""[{"id":"s","unread":3},{"id":"hidden","closed":true,"unread":4}]""")
        work = JSONObject("""{"s":{"running":true,"status":"queued","agents":[{"status":"queued"}]},
            "hidden":{"running":true,"agents":[{"status":"waiting"}],"processes":[{"status":"working"}]}}""")
        panel.refresh()
        text("1 chat")
        text("7 unread · 1 main · 1 subagent · 1 process")
        work.getJSONObject("hidden").put("agents", JSONObject.NULL)
        panel.refresh()
        text("7 unread · 1 main · ? subagents · 1 process")
        work.getJSONObject("hidden").put("stale", true)
        panel.refresh()
        text("7 unread · ? main · ? subagents · ? processes")
        text("Activity stale")
        panel.dispose()
    }

    @Test fun firstUnreadUsesServerAnchorEvenForManualUnread() = with(Fixture()) {
        sessions.put(JSONObject("""{"id":"s","unread":1,"lastId":"tail","firstUnreadId":"actual"}"""))
        panel.refresh()
        action("1 unread in s. Jump to first unread")
        assertEquals("s" to "actual", opens.single())
        panel.dispose()
    }

    @Test fun requestActionsAreSeparateFromUnreadAndHiddenWhenStale() = with(Fixture()) {
        sessions = JSONArray("""[{"id":"s","unread":1},{"id":"waiting"}]""")
        work = JSONObject("""{"s":{"requests":[{"kind":"clarify"}]},"waiting":{"status":"waiting","requests":null}}""")
        panel.refresh()
        text("Review requests")
        action("Answer question in s")
        assertEquals(listOf("s"), requests)
        assertTrue(opens.isEmpty())
        work.getJSONObject("s").put("requests", JSONArray("""[{"kind":"approval"}]"""))
        panel.refresh()
        text("Review approval")
        work.getJSONObject("s").put("stale", true)
        panel.refresh()
        assertFalse(views().any { it.contentDescription == "Review approval in s" })
        panel.dispose()
    }

    @Test fun typingSearchesAfterDebounceAndAdvancedControlsRemainAvailable() = with(Fixture()) {
        activity.setContentView(panel.view)
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        looper.idle()
        val input = views().filterIsInstance<EditText>().single()
        input.setText("one")
        input.setText("two")
        assertTrue(calls.isEmpty())
        looper.idleFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("two", calls.single().second["query"])
        text("Advanced search").performClick()
        assertTrue(text("All folders").isShown)
        text("Clear").performClick()
        assertTrue(input.text.isEmpty())
        panel.dispose()
    }

    @Test fun explicitRefreshShowsPinnedFirstAndPagesAllRows() = with(Fixture()) {
        assertTrue(calls.isEmpty())
        assertTrue(text("New conversation") is MaterialButton)
        text("New conversation").performClick()
        assertEquals(null to null, opens.single())
        repeat(62) { sessions.put(JSONObject().put("id", "item$it").put("updated", it).put("pinned", it == 0)) }
        sessions.put(JSONObject("""{"id":"hidden","closed":true}"""))
        work.put("item0", JSONObject("""{"running":true,"requests":[{"kind":"approval"}]}"""))
        panel.refresh()
        assertEquals(setOf("/sessions", "/activity"), calls.map { it.first }.toSet())
        fun titles() = views().filterIsInstance<TextView>().map { it.text.toString() }.filter { it.startsWith("item") }.toList()
        assertEquals(60, titles().size)
        assertEquals(listOf("item0", "item61"), titles().take(2))
        assertTrue(views().filterIsInstance<TextView>().any { "Needs input" in it.text && "Running" in it.text })
        text("Show more").performClick()
        assertEquals(62, titles().size)
        text("Closed").performClick()
        assertTrue(titles().isEmpty())
        text("hidden")
        panel.dispose()
    }

    @Test fun unreadCrossesOpaquePagesAndIgnoresNewArrivals() = with(Fixture()) {
        sessions.put(JSONObject("""{"id":"s","lastId":"z","readId":"r","unread":2}"""))
        panel.refresh()
        fetch = { path, params ->
            assertEquals("/history", path)
            assertEquals("s", params["session"])
            if (params["before"] == null) JSONObject("""{"messages":[{"id":"z"},{"id":"new"}],"before":"opaque+="}""")
            else {
                assertEquals("opaque+=", params["before"])
                JSONObject("""{"messages":[{"id":"r"},{"id":"first"}],"before":null}""")
            }
        }
        action("2 unread in s. Jump to first unread")
        assertEquals("s" to "first", opens.single())
        panel.dispose()
    }

    @Test fun explicitSearchOpensExactHitAndCancelsStaleQueries() = with(Fixture()) {
        val field = views().filterIsInstance<EditText>().single()
        field.setText("  word ")
        assertTrue(calls.isEmpty())
        fetch = { path, params ->
            assertEquals("/sessions", path)
            assertEquals(mapOf("scope" to "all", "query" to "word"), params)
            JSONObject("""{"sessions":[{"id":"s"}],"matches":[{"session":"s","id":"m","text":"Word here"}]}""")
        }
        text("Search").performClick()
        text("Word here")
        action("Open matching message in s")
        assertEquals("s" to "m", opens.single())
        var cancelled = 0
        fetch = { _, _ -> try { awaitCancellation() } finally { cancelled++ } }
        text("Search").performClick()
        field.setText("next")
        assertEquals(1, cancelled)
        text("Search").performClick()
        panel.dispose()
        assertEquals(2, cancelled)
        assertTrue(scope.isActive)
    }

    @Test fun optionsPostOnlyChangedFieldsThenReloadSessions() = with(Fixture()) {
        sessions.put(JSONObject("""{"id":"s","title":"Title before","folder":"Old"}"""))
        panel.refresh()
        assertFalse(views().filterIsInstance<TextView>().any { it.text == "•••" })
        val link = text("Title before").parent as View
        assertTrue(link.performLongClick())
        val menu = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup
        menu.descendants.filterIsInstance<TextView>().first { it.text == "Move to folder" }.performClick()
        val window = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!
        val controls = (window.decorView as ViewGroup).descendants
        val folder = controls.filterIsInstance<EditText>().single()
        assertEquals("Old", folder.text.toString())
        folder.setText("  New  ")
        controls.filterIsInstance<TextView>().first { it.text.toString() == "Save" }.performClick()
        val (path, body) = posts.single()
        assertEquals("/meta", path)
        assertEquals("s", body.getString("session"))
        assertEquals("""{"folder":"New"}""", body.getJSONObject("patch").toString())
        assertEquals(2, calls.count { it.first == "/sessions" })
        panel.dispose()
    }
}
