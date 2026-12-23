package com.lm3labs.hermesbridge

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Button
import android.widget.EditText
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import com.lm3labs.hermesbridge.voice.VoiceActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceActivityTest {
    @Test fun `starting with unreadable saved credentials reveals settings and the error`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        prefs.edit().clear().putString("origin", "https://example.com").putString("profile", "default")
            .putString("credential", "unreadable-envelope").commit()
        org.robolectric.Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val activityController = Robolectric.buildActivity(VoiceActivity::class.java).setup()
        val activity = activityController.get()
        val protector = object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String): String = error("No save expected")
            override fun decrypt(envelope: String): String = error("Keystore temporarily unavailable")
        }
        VoiceActivity::class.java.getDeclaredField("store").apply { isAccessible = true }
            .set(activity, com.lm3labs.hermesbridge.voice.VoiceConfigStore(context, protector))
        try {
            val panel = activity.findViewById<android.view.View>(R.id.voice_settings_panel)
            val feedback = activity.findViewById<android.widget.TextView>(R.id.voice_settings_feedback)
            assertEquals(android.view.View.GONE, panel.visibility)
            activity.findViewById<Button>(R.id.voice_start).performClick()
            awaitUi { activity.findViewById<Button>(R.id.voice_start).isEnabled }
            assertEquals(activity.getString(R.string.voice_missing_config), feedback.text.toString())
            assertTrue("Start failure is hidden inside collapsed settings", feedback.isShown)
            assertEquals(android.view.View.VISIBLE, panel.visibility)
            assertFalse(activity.findViewById<Button>(R.id.voice_end).isEnabled)
            assertEquals("unreadable-envelope", prefs.getString("credential", null))
        } finally {
            activityController.pause().stop().destroy()
        }
    }

    @Test fun `forget after End cannot be undone by a cancelled save`() = forgetDuringSave("end")

    @Test fun `forget after pause cannot be undone by a cancelled save`() = forgetDuringSave("pause")

    @Test fun `forget in a recreated activity invalidates the previous activity save`() = forgetDuringSave("recreate")

    @Test fun `save after End cannot be overwritten by a cancelled save`() = mutateDuringSave("end", forget = false)

    @Test fun `save after pause cannot be overwritten by a cancelled save`() = mutateDuringSave("pause", forget = false)

    @Test fun `save in a recreated activity supersedes the previous activity save`() = mutateDuringSave("recreate", forget = false)

    private fun forgetDuringSave(cancellation: String) = mutateDuringSave(cancellation, forget = true)

    private fun mutateDuringSave(cancellation: String, forget: Boolean) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        prefs.edit().clear().commit()
        val encrypting = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val protector = object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String): String {
                assertNotEquals(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                encrypting.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return "encrypted-voice-envelope"
            }
            override fun decrypt(envelope: String) = "test-only-gateway-token-not-real-1234"
        }
        var activityController = Robolectric.buildActivity(VoiceActivity::class.java).setup()
        val savingActivity = activityController.get()
        val store = com.lm3labs.hermesbridge.voice.VoiceConfigStore(context, protector)
        VoiceActivity::class.java.getDeclaredField("store").apply { isAccessible = true }.set(savingActivity, store)
        savingActivity.findViewById<EditText>(R.id.voice_origin).setText("https://example.com")
        savingActivity.findViewById<EditText>(R.id.voice_profile).setText("default")
        savingActivity.findViewById<EditText>(R.id.voice_token).setText("test-only-gateway-token-not-real-1234")
        savingActivity.findViewById<Button>(R.id.voice_save).performClick()
        val saveJob = VoiceActivity::class.java.getDeclaredField("operation").apply { isAccessible = true }
            .get(savingActivity) as kotlinx.coroutines.Job
        try {
            assertTrue(encrypting.await(5, java.util.concurrent.TimeUnit.SECONDS))
            when (cancellation) {
                "end" -> savingActivity.findViewById<Button>(R.id.voice_end).performClick()
                "pause" -> activityController.pause().resume()
                "recreate" -> {
                    activityController.pause().stop().destroy()
                    activityController = Robolectric.buildActivity(VoiceActivity::class.java).setup()
                }
            }
            val activity = activityController.get()
            val expectedFeedback: Int
            if (forget) {
                assertTrue(activity.findViewById<Button>(R.id.voice_forget).isEnabled)
                activity.findViewById<Button>(R.id.voice_forget).performClick()
                expectedFeedback = R.string.voice_forgotten
            } else {
                // A separate store must share ordering even after activity recreation.
                val replacementProtector = object : com.lm3labs.hermesbridge.data.TokenProtector {
                    override fun encrypt(token: String): String {
                        assertNotEquals(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                        return "newer-encrypted-envelope"
                    }
                    override fun decrypt(envelope: String) = "test-only-newer-gateway-token-not-real"
                }
                VoiceActivity::class.java.getDeclaredField("store").apply { isAccessible = true }
                    .set(activity, com.lm3labs.hermesbridge.voice.VoiceConfigStore(context, replacementProtector))
                activity.findViewById<EditText>(R.id.voice_origin).setText("https://newer.example.com")
                activity.findViewById<EditText>(R.id.voice_profile).setText("newer")
                activity.findViewById<EditText>(R.id.voice_token).setText("test-only-newer-gateway-token-not-real")
                assertTrue(activity.findViewById<Button>(R.id.voice_save).isEnabled)
                activity.findViewById<Button>(R.id.voice_save).performClick()
                expectedFeedback = R.string.voice_saved
            }
            val feedback = activity.findViewById<android.widget.TextView>(R.id.voice_settings_feedback)
            awaitUi { feedback.text.toString() == activity.getString(expectedFeedback) }
            val expected = if (forget) emptyMap<String, String>() else mapOf(
                "origin" to "https://newer.example.com", "profile" to "newer",
                "credential" to "newer-encrypted-envelope")
            assertEquals(expected, prefs.all)
            release.countDown()
            awaitUi { saveJob.isCompleted }
            assertEquals("The cancelled save overwrote the newer settings operation", expected, prefs.all)
            if (forget) assertNull(com.lm3labs.hermesbridge.voice.VoiceConfigStore(context, protector).load())
            assertEquals(activity.getString(expectedFeedback), feedback.text.toString())
            assertEquals("", activity.findViewById<EditText>(R.id.voice_token).text.toString())
        } finally {
            release.countDown()
            awaitUi { saveJob.isCompleted }
            activityController.pause().stop().destroy()
        }
    }

    @Test fun `accepting Save invalidates older encryption before coroutine dispatch`() = invalidateBeforeDispatch(R.id.voice_save)

    @Test fun `accepting Forget invalidates older encryption before coroutine dispatch`() = invalidateBeforeDispatch(R.id.voice_forget)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun invalidateBeforeDispatch(action: Int) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        prefs.edit().clear().commit()
        val encrypting = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val protector = object : com.lm3labs.hermesbridge.data.TokenProtector {
            override fun encrypt(token: String): String {
                encrypting.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return "older-encrypted-envelope"
            }
            override fun decrypt(envelope: String) = "test-only-older-gateway-token-not-real"
        }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val activityController = Robolectric.buildActivity(VoiceActivity::class.java).setup()
        try {
            val olderSave = executor.submit<Boolean> {
                com.lm3labs.hermesbridge.voice.VoiceConfigStore(context, protector)
                    .save("https://example.com", "older", "test-only-older-gateway-token-not-real")
            }
            assertTrue(encrypting.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val activity = activityController.get()
            activity.findViewById<EditText>(R.id.voice_origin).setText("https://newer.example.com")
            activity.findViewById<EditText>(R.id.voice_profile).setText("newer")
            activity.findViewById<EditText>(R.id.voice_token).setText("test-only-newer-gateway-token-not-real")
            activity.findViewById<Button>(action).performClick()
            // The newer coroutine is still queued. Acceptance alone must invalidate A.
            release.countDown()
            assertFalse("An accepted action did not invalidate the old save", olderSave.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(prefs.all.isEmpty())
        } finally {
            release.countDown()
            activityController.pause().stop().destroy()
            dispatcher.scheduler.runCurrent()
            Dispatchers.resetMain()
            executor.shutdownNow()
        }
    }

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for terminal UI state", condition())
    }

    @Test fun `pause releases voice before stop even when another window only partially covers it`() {
        val activityController = Robolectric.buildActivity(VoiceActivity::class.java).setup()
        val activity = activityController.get()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        var connectionClosed = false
        var mediaClosed = false
        val voice = com.lm3labs.hermesbridge.voice.VoiceController(scope,
            { _, _, _ -> object : com.lm3labs.hermesbridge.voice.VoiceConnection {
                override suspend fun checkStatus(): Unit = kotlinx.coroutines.awaitCancellation()
                override suspend fun connect() = "unused"
                override suspend fun exchange(sdp: String) = com.lm3labs.hermesbridge.voice.VoiceAnswer("unused", "unused")
                override fun send(frame: kotlinx.serialization.json.JsonObject) = true
                override fun close(sessionId: String?) { connectionClosed = true }
            } },
            { _, _ -> object : com.lm3labs.hermesbridge.voice.VoiceMedia {
                override suspend fun offer() = "unused"
                override suspend fun answer(sdp: String) = Unit
                override fun send(frame: kotlinx.serialization.json.JsonObject) = true
                override fun mute(value: Boolean) = Unit
                override fun close() { mediaClosed = true }
            } })
        VoiceActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(activity, voice)
        voice.start(com.lm3labs.hermesbridge.voice.VoiceConfig("https://example.com", "default", "test-only-gateway-token-not-real-1234"))
        activity.findViewById<EditText>(R.id.voice_token).setText("unsaved-sensitive-input")
        assertTrue(voice.state.value.active)
        try {
            activityController.pause()
            assertFalse(voice.state.value.active)
            assertTrue(connectionClosed)
            assertTrue(mediaClosed)
            assertEquals("", activity.findViewById<EditText>(R.id.voice_token).text.toString())
        } finally {
            activityController.stop().destroy()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun `packaged notices retain the entire pinned WebRTC license bundle`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val notices = context.assets.open("voice-notices.txt").bufferedReader().use { it.readText() }
        assertTrue(notices.contains("Copyright (c) 2025 Nous Research"))
        assertTrue(notices.contains("Copyright (c) 2023 WebRTC SDKs"))
        assertTrue(notices.contains("io.github.webrtc-sdk:android:137.7151.04"))
        val thirdParty = notices.substringAfter("=== Complete WebRTC third-party notices ===\n\n", "")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(thirdParty.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals("d1f9382c6878ac024155fd6d44a5977329108bb8b0a01cea40e4a2f1d7de252e", digest)
    }

    @Test fun `voice opens idle without microphone and never saves token in view state`() {
        val controller = Robolectric.buildActivity(VoiceActivity::class.java).setup()
        val activity = controller.get()
        assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        assertTrue(activity.findViewById<Button>(R.id.voice_start).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.voice_mute).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.voice_end).isEnabled)
        assertFalse(activity.findViewById<EditText>(R.id.voice_token).isSaveEnabled)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        controller.pause().stop().destroy()
    }
}
