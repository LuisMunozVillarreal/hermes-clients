package com.lm3labs.hermesbridge.talk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.SyncConfig
import com.lm3labs.hermesbridge.data.TokenProtector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TalkSettingsTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val config = SyncConfig("", "https://receiver.example", "a".repeat(32))
    private val voice = "v".repeat(32)
    private var blocked = false
    private val crypto = object : TokenProtector {
        var plain = ""
        override fun encrypt(token: String): String { plain = token; return "sealed" }
        override fun decrypt(envelope: String): String {
            check(!blocked && envelope == "sealed")
            return plain
        }
    }
    private fun settings() = TalkSettings(app, crypto)

    @Test fun `voice secret is separate, sealed with origin and never follows a receiver change`() {
        val store = settings()
        assertNull(store.load(config))
        for (bad in listOf("", "invalid", config.token)) assertFalse(store.save(config, bad, 3))
        assertFalse(store.save(config.copy(baseOrigin = "https://8.8.8.8"), voice, 3))
        assertTrue(store.save(config, voice, 3))
        assertEquals("sealed", app.getSharedPreferences("talk", 0).getString("credential", null))
        assertEquals(voice, settings().load(config)?.bearer)
        assertFalse(settings().load(config).toString().contains(voice))
        assertNull(store.load(config.copy(token = voice)))
        val other = config.copy(baseOrigin = "https://receiver.example:8443")
        assertNull(store.load(other))
        assertFalse(store.save(other, "", 60))
        assertTrue(store.forget())
        assertNull(settings().load(config))
    }

    @Test fun `blank saves verify decryption without erasing an unavailable credential`() {
        val store = settings()
        assertTrue(store.save(config, voice, 1))
        blocked = true
        assertFalse(store.save(config, "", 3))
        assertNull(store.load(config))
        blocked = false
        assertEquals(1, store.load(config)?.seconds)
        for (bad in listOf(0, 61)) assertFalse(store.save(config, "", bad))
        assertTrue(store.save(config, "", 60))
        assertEquals(60, settings().load(config)?.seconds)
    }

    @Test fun `late save cannot undo a newer forget`() {
        val store = settings()
        val old = store.beginMutation()
        assertTrue(settings().forget())
        assertFalse(store.save(config, voice, 3, old))
        assertNull(store.load(config))
    }
}
