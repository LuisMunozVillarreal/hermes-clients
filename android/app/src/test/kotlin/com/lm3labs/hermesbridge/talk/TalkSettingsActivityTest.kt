package com.lm3labs.hermesbridge.talk

import android.Manifest
import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.SyncConfigStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.Base64
import java.util.concurrent.TimeUnit

@Implements(value = AndroidKeystoreTokenProtector::class, isInAndroidSdk = false)
class TestKeyStore {
    @Implementation fun encrypt(token: String) = Base64.getEncoder().encodeToString(token.toByteArray())
    @Implementation fun decrypt(envelope: String) = String(Base64.getDecoder().decode(envelope))
}

internal fun awaitUi(ready: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (!ready() && System.nanoTime() < end) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(10)
    }
    assertTrue(ready())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TestKeyStore::class])
class TalkSettingsActivityTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun `request microphone explicitly, mask bearer and save only valid silence values`() {
        val receiver = SyncConfigStore(app)
        assertTrue(receiver.save("", "https://receiver.example", "a".repeat(32)).saved)
        val controller = Robolectric.buildActivity(TalkSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val mic = activity.findViewById<Button>(R.id.talk_permission)
            assertNull(shadowOf(activity).lastRequestedPermission)
            mic.performClick()
            assertEquals(Manifest.permission.RECORD_AUDIO, shadowOf(activity).lastRequestedPermission.requestedPermissions.single())
            val save = activity.findViewById<Button>(R.id.talk_save)
            val token = activity.findViewById<EditText>(R.id.talk_bearer)
            val seconds = activity.findViewById<EditText>(R.id.talk_seconds)
            awaitUi { save.isEnabled }
            assertEquals("3", seconds.text.toString())
            assertFalse(token.isSaveEnabled)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, token.importantForAutofill)
            assertNotNull(token.transformationMethod)
            token.setText("v".repeat(32))
            seconds.setText("61")
            save.performClick()
            assertNull(TalkSettings(app).load(receiver.loadForSync()!!))
            seconds.setText("5")
            save.performClick()
            awaitUi { save.isEnabled && token.text.isEmpty() }
            assertEquals(5, TalkSettings(app).load(receiver.loadForSync()!!)?.seconds)
            controller.recreate()
            awaitUi { controller.get().findViewById<Button>(R.id.talk_save).isEnabled }
            assertEquals("5", controller.get().findViewById<EditText>(R.id.talk_seconds).text.toString())
            assertEquals("", controller.get().findViewById<EditText>(R.id.talk_bearer).text.toString())
        } finally { controller.pause().stop().destroy() }
    }
}
