package com.lm3labs.hermesbridge.conversations

import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import com.google.android.material.button.MaterialButton
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeActivityTest {
    private val writes = mutableListOf<JSONObject>()
    private var block: CompletableDeferred<Unit>? = null
    private var failure: NativeFailure? = null
    private val host = object : NativeHost, NativeApi {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).apply {
            get().setTheme(R.style.Theme_HermesClients)
        }.setup().get()
        override val api: NativeApi get() = this
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        override val origin = "https://example.com"
        override val account = "test"
        override val device = "device"
        override val hello = JSONObject()
        override val session = "other"
        override suspend fun get(path: String, params: Map<String, String>) = when (path) {
            "/sessions" -> JSONObject("""{"sessions":[{"id":"a","title":"Build","cost":0}]}""")
            "/activity" -> JSONObject("""{"sessions":{"a":{"running":true,"contextTokens":50,"contextLimit":200,
                "processes":[{"id":"p","status":"exited"}],"agents":[{"id":"s","status":"working"}],
                "requests":[{"id":"ap","kind":"approval","text":"Review me","choices":["deny"]},
                {"id":"cl","kind":"clarify","questions":[{"question":"First","choices":["A","B"]},
                {"question":"Second","choices":["C","D"],"multi_select":true}]}]}},
                "commands":[{"name":"/help","description":"Documentation"}]}""")
            else -> error(path)
        }
        override suspend fun post(path: String, body: JSONObject): JSONObject {
            assertEquals("/action", path)
            writes.add(body)
            block?.await()
            failure?.let { throw it }
            return JSONObject().put("text", "Gateway output")
        }
        override fun open(id: String?, message: String?) = Unit
        override fun list() = Unit
        override fun settings() = Unit
        override fun archive() = Unit
        override fun activityCentre() = Unit
        override fun commands() = Unit
        override fun refresh() = Unit
        override fun notify(text: String) = Unit
        override fun draft(text: String, reply: String?) = error("Unexpected draft")
        override fun save(name: String, mime: String, data: ByteArray) = Unit
        override fun pickFiles() = Unit
        override fun microphone(allowed: () -> Unit) = Unit
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean) = error("upload")
        override suspend fun download(id: String) = error("download")
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) = Unit
        override fun close() = Unit
    }
    @After fun close() = host.scope.cancel()

    private fun ViewGroup.labels() = descendants.filterIsInstance<TextView>()
    private fun ViewGroup.tap(label: String) = labels().first { it.text.toString() == label }.performClick()
    private fun centre() = NativeActivityCentre(host).apply {
        host.activity.setContentView(view)
        refresh()
    }

    @Test fun onlyOfferedApprovalAndLiveControlsTargetSelectedThread() {
        val ui = centre().view as ViewGroup
        assertTrue(ui.labels().any { "25% context" in it.text })
        ui.tap("Build")
        assertFalse(ui.labels().any { it.text in listOf("Allow once", "Stop process") })
        ui.tap("Deny")
        ui.tap("Output")
        ui.tap("Stop subagent")
        ui.tap("Stop turn")
        ui.tap("Compress")
        assertTrue(writes.all { it.getString("session") == "a" })
        assertEquals(listOf("approve", "processOutput", "stopAgent", "stop", "compress"), writes.map { it.getString("action") })
        assertEquals("deny", writes.first().getString("decision"))
        assertEquals(listOf("ap", "p", "s"), writes.take(3).map { it.getString("id") })
    }

    @Test fun modelAndReasoningAreScopedActions() {
        val ui = centre().view as ViewGroup
        ui.tap("Build")
        ui.tap("Set model")
        ui.tap("Set reasoning")
        assertTrue(writes.isEmpty())
        ui.labels().filterIsInstance<EditText>().first { it.hint == "Model ID" }.setText(" example-model ")
        ui.tap("Set model")
        ui.descendants.filterIsInstance<android.widget.Spinner>().single().setSelection(2)
        ui.tap("Set reasoning")
        assertEquals(listOf("model", "reasoning"), writes.map { it.getString("action") })
        assertEquals("example-model", writes.first().getString("model"))
        assertEquals("minimal", writes.last().getString("level"))
        assertTrue(writes.all { it.getString("session") == "a" })
    }

    @Test fun clarificationSurvivesRefreshAndRequiresAllAnswers() {
        val panel = centre()
        val ui = panel.view as ViewGroup
        ui.tap("Build")
        ui.tap("A")
        ui.tap("B")
        ui.tap("Submit answers")
        assertTrue(writes.isEmpty())
        panel.refresh()
        ui.tap("C")
        ui.tap("D")
        ui.tap("Submit answers")
        val body = writes.single()
        assertEquals("cl", body.getString("id"))
        assertEquals("clarify", body.getString("action"))
        assertEquals("""["B","C, D"]""", body.getJSONArray("answers").toString())
    }

    @Test fun disposeCancelsInFlightWriteAndLocksOtherControls() {
        val panel = centre()
        val ui = panel.view as ViewGroup
        ui.tap("Build")
        block = CompletableDeferred()
        ui.tap("Deny")
        assertFalse(ui.labels().first { it.text == "Compress" }.isEnabled)
        panel.dispose()
        block!!.complete(Unit)
        assertFalse(ui.labels().any { it.text.toString() == "Gateway output" })
        assertTrue(host.scope.isActive)
    }

    @Test fun commandsShowResultsWithoutSendingArgumentsToHistoryOrReplayingFailures() {
        showNativeCommands(host)
        val ui = ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup
        val field = ui.labels().filterIsInstance<EditText>().first()
        field.setText("/approve")
        ui.tap("Run")
        assertTrue(writes.isEmpty())
        field.setText("/help private")
        ui.tap("Run")
        assertEquals("/help private", writes.single().getString("text"))
        assertTrue(ui.labels().any { it.text.toString() == "Gateway output" })
        ui.tap("History")
        assertTrue(ui.labels().any { it is MaterialButton && it.text == "/help" })
        assertFalse(ui.labels().any { "private" in it.text })
        failure = NativeFailure("no", uncertain = true)
        ui.tap("Schedules")
        ui.tap("List schedules")
        assertEquals(listOf("/help private", "/cron list --all"), writes.map { it.getString("text") })
        assertTrue(ui.labels().any { "Outcome unknown" in it.text })
        val inputs = ui.labels().filterIsInstance<EditText>().toList()
        inputs.first { it.hint == "Schedule, e.g. every 2h" }.setText("every 2h")
        inputs.first { it.hint == "Scheduled prompt" }.setText("check \"this\"")
        ui.tap("Review command")
        assertEquals(2, writes.size)
        assertEquals("""/cron add "every 2h" --prompt "check \"this\""""".trim(),
            ui.labels().filterIsInstance<EditText>().first().text.toString())
    }
}
