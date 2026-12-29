package com.lm3labs.hermesbridge.conversations

import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import android.os.Looper
import android.view.ViewGroup
import android.widget.SeekBar
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaPlayer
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
class NativeAudioTest {
    private class Fixture : NativeHost, NativeApi {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override val api: NativeApi get() = this
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        override val account = "account"
        override val hello = JSONObject()
        override val session = "s"
        override val device = "device"
        override val origin = "https://example.com"
        override suspend fun get(path: String, params: Map<String,String>) = when(path) {
            "/sessions" -> JSONObject("""{"sessions":[{"id":"s","writable":true}]}""")
            "/history" -> JSONObject("""{"messages":[{"id":"2","role":"assistant","files":[{"id":"clip","type":"audio/ogg"}]}]}""")
            else -> error(path)
        }
        override suspend fun post(path: String, body: JSONObject) = JSONObject()
        override fun draft(text: String, reply: String?) {}
        override fun notify(text: String) = fail(text)
        val downloads = mutableListOf<String>()
        var saved: String? = null
        override suspend fun download(id: String): ByteArray {
            downloads.add(id)
            return byteArrayOf(1, 2)
        }
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean) = error(name)
        override suspend fun events(after: Long, device: String, receive: suspend (JSONObject) -> Unit) = Unit
        override fun close() {}
        override fun open(id: String?, message: String?) {}
        override fun list() {}
        override fun settings() {}
        override fun archive() {}
        override fun activityCentre() {}
        override fun commands() {}
        override fun refresh() {}
        override fun save(name: String, mime: String, data: ByteArray) { saved = name }
        override fun pickFiles() {}
        override fun microphone(allowed: () -> Unit) {}
    }

    @Test fun audioControlsAreInlineAndOnlyDownloadOnDemand() {
        val host = Fixture()
        val ui = NativeThreadUi(host)
        val parent = ui.column()
        ui.attachment(parent, JSONObject("""{"id":"clip","type":"audio/mp4","name":"note.m4a","transcript":"hello"}"""))
        val views = parent.descendants.toList()
        val labels = views.filterIsInstance<TextView>()
        assertTrue(views.any { it.contentDescription == "Play audio" })
        assertFalse(views.filterIsInstance<SeekBar>().single().isEnabled)
        assertTrue(labels.any { it.text == "--:--" })
        assertTrue(labels.any { it.text.contains("hello") })
        val speed = labels.single { it.text == "1×" }
        speed.performClick()
        assertEquals("1.25×", speed.text.toString())
        assertTrue(host.downloads.isEmpty())
        views.single { it.contentDescription == "Download audio" }.performClick()
        assertEquals(listOf("clip"), host.downloads)
        assertEquals("note.m4a", host.saved)
        ui.dispose()
    }
    @Test fun statusAndRefreshKeepPlaybackUntilThreadDisposal() {
        val host = Fixture()
        val thread = NativeThread(host, null)
        host.activity.setContentView(thread.view)
        lateinit var player: ShadowMediaPlayer
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(65000, 0) }
        ShadowMediaPlayer.setCreateListener { _, shadow -> player = shadow }
        thread.refresh()
        val views = (thread.view as ViewGroup).descendants
        val play = views.single { it.contentDescription == "Play audio" }
        play.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Pause audio", play.contentDescription)
        assertTrue(views.filterIsInstance<TextView>().any { it.text == "1:05" })
        thread.event(JSONObject("""{"session":"s","type":"delta","text":"chunk"}"""))
        thread.refresh()
        assertTrue(player.isReallyPlaying)
        assertSame(play, views.single { it.contentDescription == "Pause audio" })
        play.performClick()
        assertFalse(player.isReallyPlaying)
        val seek = views.filterIsInstance<SeekBar>().single()
        assertEquals(65000, seek.max)
        assertTrue(seek.isEnabled)
        seek.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(player.pendingSeek > 0 || player.currentPositionRaw > 0)
        play.performClick()
        assertEquals(listOf("clip"), host.downloads)
        thread.dispose()
        assertEquals(ShadowMediaPlayer.State.END, player.state)
    }
}
