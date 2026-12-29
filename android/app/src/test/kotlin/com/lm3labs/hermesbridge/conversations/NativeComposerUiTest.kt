package com.lm3labs.hermesbridge.conversations

import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog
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
class NativeComposerUiTest {
    private class Fixture : NativeHost, NativeApi {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override val api: NativeApi get() = this
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        override var account = "account"
        var running = false
        val notices = mutableListOf<String>()
        override val hello = JSONObject()
        override var session = "s"
        override val device = "device"
        override val origin = "https://example.com"
        val drafts = mutableListOf<Pair<String, String?>>()
        val writes = mutableListOf<Pair<String, JSONObject>>()
        override suspend fun get(path: String, params: Map<String,String>): JSONObject = when(path) {
            "/sessions" -> JSONObject("""{"sessions":[{"id":"s","writable":true}]}""")
            "/activity" -> JSONObject("""{"sessions":{"s":{"running":$running,"model":"alpha","reasoningEffort":"xhigh","reasoningEffortWire":"high"}}}""")
            else -> error(path)
        }
        override suspend fun post(path: String, body: JSONObject): JSONObject {
            writes.add(path to body)
            return JSONObject().put("status", "accepted").put("session", session)
        }
        override fun draft(text: String, reply: String?) { drafts.add(text to reply) }
        override fun notify(text: String) { notices.add(text) }
        override suspend fun download(id: String) = error(id)
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean): JSONObject {
            assertTrue(voice)
            assertArrayEquals(byteArrayOf(1, 2), data)
            return JSONObject().put("id", "voice-id")
        }
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) = Unit
        override fun close() {}
        override fun open(id: String?, message: String?) {}
        override fun list() {}
        override fun settings() {}
        override fun archive() {}
        override fun activityCentre() {}
        override fun commands() {}
        override fun refresh() {}
        override fun save(name: String, mime: String, data: ByteArray) {}
        override fun pickFiles() {}
        override fun microphone(allowed: () -> Unit) = allowed()
    }

    private val host = Fixture()
    private val editor = NativeComposer(host)
    private val views get() = editor.view.descendants
    private val input get() = views.filterIsInstance<EditText>().single()
    private fun control(name: String) = views.first { it.contentDescription == name }
    private fun waitFor(predicate: () -> Boolean) {
        repeat(1000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        }
        fail("Timed out waiting for composer")
    }

    @org.junit.Before fun start() {
        host.activity.setContentView(editor.view)
        waitFor { input.isEnabled }
    }

    @org.junit.After fun stop() {
        editor.dispose()
        host.scope.cancel()
        waitFor { !NativeComposerBox.isDraining }
    }

    private fun activeNote() = NativeComposer::class.java.getDeclaredField("recording").apply { isAccessible = true }
            .get(editor) as NativeComposerVoice

    private fun send(text: String) {
        val before = host.writes.size
        input.setText(text)
        views.filterIsInstance<Button>().first { it.text == "Send" }.performClick()
        waitFor { host.writes.size > before && !NativeComposerBox.isDraining }
    }

    @Test fun selectorNextToAttachRemembersModeAcrossIdleSendAndChatChange() {
        val attach = control("Attach files")
        val row = attach.parent as ViewGroup
        val selector = row.getChildAt(row.indexOfChild(attach) + 1)
        assertTrue(selector is ImageButton)
        assertEquals("Delivery mode: Queue", selector.contentDescription)
        val icon = (selector as ImageButton).drawable
        selector.performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1)
        assertEquals("Delivery mode: Steer", selector.contentDescription)
        assertNotSame(icon, selector.drawable)
        send("idle")
        assertEquals("queue", host.writes.single().second.getString("mode"))
        assertTrue(host.notices.isEmpty())
        host.running = true
        editor.refresh()
        send("busy")
        assertEquals("steer", host.writes.last().second.getString("mode"))
        send("/interrupt change plans")
        assertEquals("interrupt", host.writes.last().second.getString("mode"))
        assertEquals("change plans", host.writes.last().second.getString("text"))
        editor.dispose()
        host.session = "other"
        val next = NativeComposer(host)
        waitFor { next.view.descendants.filterIsInstance<EditText>().single().isEnabled }
        assertTrue(next.view.descendants.any { it.contentDescription == "Delivery mode: Steer" })
        next.dispose()
        host.account = "different"
        val other = NativeComposer(host)
        waitFor { other.view.descendants.filterIsInstance<EditText>().single().isEnabled }
        assertTrue(other.view.descendants.any { it.contentDescription == "Delivery mode: Queue" })
        other.dispose()
    }
    @Test fun compactModelSettingsChangeWithoutConsumingDraft() {
        input.setText("keep")
        editor.refresh()
        val model = control("Change model") as Button
        assertEquals("alpha", model.text)
        model.performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        (dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<EditText>().single().setText("beta")
        dialog.getButton(-1).performClick()
        waitFor { host.writes.isNotEmpty() }
        val level = control("Change reasoning") as Button
        assertEquals("high", level.text)
        level.performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(2)
        assertEquals(listOf("model", "reasoning"), host.writes.map { it.second.getString("action") })
        assertEquals("beta", host.writes.first().second.getString("model"))
        assertEquals("low", host.writes.last().second.getString("level"))
        assertEquals("keep", input.text.toString())
    }

    @Test fun microphonePausesResumesCancelsAndSendsOnceWithDraftIntact() {
        host.running = true
        editor.refresh()
        control("Delivery mode: Queue").performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1)
        input.setText("keep this")
        val mic = control("Record voice note")
        fun micPosition(): Int {
            val width = (360 * host.activity.resources.displayMetrics.density).toInt()
            editor.view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            editor.view.layout(0, 0, width, editor.view.measuredHeight)
            return mic.left
        }
        val before = micPosition()
        mic.performClick()
        assertEquals(before, micPosition())
        assertEquals("Send voice note", mic.contentDescription)
        assertSame(mic.parent, control("Sound level").parent)
        control("Pause voice note").performClick()
        control("Resume voice note").performClick()
        control("Cancel voice note").performClick()
        assertTrue(host.writes.isEmpty())
        assertEquals("keep this", input.text.toString())
        mic.performClick()
        // Robolectric's recorder does not encode bytes. Populate its private output for the upload check.
        val note = activeNote()
        val output = NativeComposerBox(host).file(note.ref)
        output.writeBytes(byteArrayOf(1, 2))
        mic.performClick()
        waitFor { host.writes.isNotEmpty() && !NativeComposerBox.isDraining }
        val body = host.writes.single().second
        assertEquals("steer", body.getString("mode"))
        assertEquals("", body.getString("text"))
        assertEquals("voice-id", body.getJSONArray("files").getString(0))
        assertEquals("keep this", input.text.toString())
        assertTrue(host.notices.isEmpty())
    }
    @Test fun quickVoiceHasVisibleSendNowAndCancelAndSavesInterruptedRecording() {
        input.setText("keep")
        editor.voice()
        assertTrue(views.filterIsInstance<Button>().any { it.text == "Send now" && it.isShown })
        val cancel = views.filterIsInstance<Button>().first { it.text == "Cancel" && it.isShown }
        cancel.performClick()
        assertTrue(host.writes.isEmpty())
        editor.voice()
        val note = activeNote()
        NativeComposerBox(host).file(note.ref).writeBytes(byteArrayOf(1, 2))
        editor.pause()
        assertEquals("keep", input.text.toString())
        assertTrue(views.any { it.contentDescription == "Remove ${note.ref.name}" })
        assertTrue(host.writes.isEmpty())
    }
}