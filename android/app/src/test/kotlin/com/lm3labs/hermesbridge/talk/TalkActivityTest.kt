package com.lm3labs.hermesbridge.talk

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.MediaRecorder
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.SyncConfigStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaRecorder
import java.io.File
import java.time.Duration

@Implements(MediaRecorder::class)
class TestRecorder : ShadowMediaRecorder() {
    @Implementation override fun start() {
        super.start()
        starts++
        check(audioSource == MediaRecorder.AudioSource.MIC && audioEncoder == MediaRecorder.AudioEncoder.AAC)
        check(outputFormat == MediaRecorder.OutputFormat.MPEG_4 && maxFileSize in 1..8388608L)
        File(outputPath).writeBytes(byteArrayOf(0, 1, 2, 3))
    }
    @Implementation override fun release() { releases++; super.release() }
    @Implementation fun getMaxAmplitude() = peak
    companion object {
        var starts = 0
        var releases = 0
        var peak = 0
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TestKeyStore::class, TestRecorder::class])
class TalkActivityTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val box = VoiceOutbox(app.noBackupFilesDir)
    private val origin = "https://receiver.example"

    @Before fun reset() {
        TestRecorder.starts = 0
        TestRecorder.releases = 0
        TestRecorder.peak = 0
    }

    @Suppress("DEPRECATION")
    @Test fun `separate translucent launcher leaves Bridge launcher intact and settings private`() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        val launchers = app.packageManager.queryIntentActivities(intent, 0).map { it.activityInfo }
        assertEquals(setOf(MainActivity::class.java.name, TalkActivity::class.java.name), launchers.map { it.name }.toSet())
        assertEquals(MainActivity::class.java.name, app.packageManager.getLaunchIntentForPackage(app.packageName)?.component?.className)
        val talk = launchers.single { it.name == TalkActivity::class.java.name }
        assertEquals("Talk to Hermes", talk.loadLabel(app.packageManager))
        assertNotEquals(app.applicationInfo.taskAffinity, talk.taskAffinity)
        assertFalse(app.packageManager.getActivityInfo(ComponentName(app, TalkSettingsActivity::class.java), 0).exported)
        val theme = app.resources.newTheme().apply { applyStyle(talk.theme, true) }
        val attrs = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
        try { assertTrue(attrs.getBoolean(0, false)) } finally { attrs.recycle() }
        if (BuildConfig.FLAVOR == "emulator") assertTrue(BuildConfig.VERSION_CODE > 0)
        else assertEquals(25, BuildConfig.VERSION_CODE)
        assertEquals("3.2", BuildConfig.VERSION_NAME.removeSuffix("-testing").removeSuffix("-emulator"))
    }

    private fun configure() {
        val store = SyncConfigStore(app)
        assertTrue(store.save("", origin, "a".repeat(32)).saved)
        assertTrue(TalkSettings(app).save(store.loadForSync()!!, "v".repeat(32), 3))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test fun `no credentials or missing microphone routes to settings without recording`() {
        for (missingMic in listOf(false, true)) {
            if (missingMic) {
                configure()
                shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            } else shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            val c = Robolectric.buildActivity(TalkActivity::class.java).setup()
            try {
                awaitUi { c.get().isFinishing }
                assertEquals(TalkSettingsActivity::class.java.name, shadowOf(c.get()).nextStartedActivity.component!!.className)
                assertEquals(0, TestRecorder.starts)
            } finally { c.pause().stop().destroy() }
        }
    }

    @Test fun `starts on resume, updates elapsed time and countdown, releases on pause without stop`() {
        configure()
        val c = Robolectric.buildActivity(TalkActivity::class.java).setup()
        val activity = c.get()
        val status = activity.findViewById<TextView>(R.id.talk_status)
        fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        awaitUi { TestRecorder.starts == 1 }
        val wave = activity.findViewById<View>(R.id.talk_waveform)
        assertTrue(wave.isShown)
        assertEquals(android.view.HapticFeedbackConstants.VIRTUAL_KEY, shadowOf(wave).lastHapticFeedbackPerformed())
        advance(4200)
        assertEquals("0:04", activity.findViewById<TextView>(R.id.talk_elapsed).text.toString())
        assertFalse(status.text.contains("Sending in"))
        TestRecorder.peak = 5000
        advance(300)
        TestRecorder.peak = 0
        advance(1100)
        assertEquals("Sending in 2 s. Keep talking to continue.", status.text.toString())
        TestRecorder.peak = 5000
        advance(100)
        assertFalse(status.text.contains("Sending in"))
        c.pause()
        assertEquals(1, TestRecorder.releases)
        assertFalse(box.draft.exists())
        advance(4000)
        assertNull(box.pending())
        c.stop().destroy()
    }

    @Test fun `cancel discards immediately and never sends`() {
        configure()
        val c = Robolectric.buildActivity(TalkActivity::class.java).setup()
        try {
            awaitUi { TestRecorder.starts == 1 }
            c.get().findViewById<Button>(R.id.talk_cancel).performClick()
            assertEquals(1, TestRecorder.releases)
            assertTrue(c.get().isFinishing)
            assertFalse(box.draft.exists())
            assertNull(box.pending())
        } finally { c.pause().stop().destroy() }
    }

    @Test fun `send now and silence finalize once and failed delivery survives relaunch for retry or discard`() {
        configure()
        shadowOf(app.getSystemService(android.net.ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        for (auto in listOf(false, true)) {
            reset()
            var c = Robolectric.buildActivity(TalkActivity::class.java).setup()
            awaitUi { TestRecorder.starts == 1 }
            val send = c.get().findViewById<Button>(R.id.talk_send)
            assertEquals("Send now", send.text.toString())
            if (auto) {
                TestRecorder.peak = 5000
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
                TestRecorder.peak = 0
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3300))
            } else {
                send.performClick()
                assertFalse(send.isEnabled)
                send.performClick()
            }
            val model = androidx.lifecycle.ViewModelProvider(c.get())[TalkModel::class.java]
            assertEquals(box.draft, model.draft)
            val status = c.get().findViewById<TextView>(R.id.talk_status)
            assertEquals("auto=$auto ${model.panel.value} ${status.text}", 1, TestRecorder.releases)
            val note = checkNotNull(box.pending()) { "auto=$auto ${model.panel.value} ${status.text} ${box.draft.parentFile?.list()?.toList()}" }
            awaitUi { send.text == "Retry" && send.isEnabled }
            c.pause().stop().destroy()
            c = Robolectric.buildActivity(TalkActivity::class.java).setup()
            try {
                val retry = c.get().findViewById<Button>(R.id.talk_send)
                awaitUi { retry.text == "Retry" && retry.isEnabled }
                assertEquals(1, TestRecorder.starts)
                retry.performClick()
                awaitUi { retry.isEnabled }
                assertEquals(note, box.pending())
                c.get().findViewById<Button>(R.id.talk_cancel).performClick()
                assertNull(box.pending())
            } finally { c.pause().stop().destroy() }
        }
    }
}