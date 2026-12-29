package com.lm3labs.hermesbridge

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.TokenProtector
import com.lm3labs.hermesbridge.voice.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceConfigStoreTest {
    @Test fun `load keeps origin profile and token from one committed snapshot`() {
        withInterleavedSave { reader, writer ->
            val loaded = reader.load()!!
            assertEquals("https://a.example.com", loaded.origin)
            assertEquals("profileA", loaded.profile)
            assertEquals("test-only-gateway-token-not-a-real-secret-A", loaded.token)
            val latest = writer.load()!!
            assertEquals("https://b.example.com", latest.origin)
            assertEquals("profileB", latest.profile)
            assertEquals("test-only-gateway-token-not-a-real-secret-B", latest.token)
        }
    }

    @Test fun `metadata keeps origin and profile from one committed snapshot`() {
        withInterleavedSave { reader, writer ->
            assertEquals("https://a.example.com" to "profileA", reader.metadata())
            assertEquals("https://b.example.com" to "profileB", writer.metadata())
        }
    }

    @Test fun `blank save retains the exact envelope it decrypted and validated`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        prefs.edit().clear().commit()
        val token = "test-only-gateway-token-not-a-real-secret"
        var replaceAfterDecrypt = false
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = "verified-envelope"
            override fun decrypt(envelope: String): String {
                check(envelope == "verified-envelope")
                if (replaceAfterDecrypt) {
                    replaceAfterDecrypt = false
                    // Simulate backing-record corruption after successful verification.
                    // A second read must not substitute an unverified envelope.
                    assertTrue(prefs.edit().putString("credential", "unverified-envelope").commit())
                }
                return token
            }
        }
        val store = VoiceConfigStore(context, protector)
        assertTrue(store.save("https://example.com", "default", token))
        replaceAfterDecrypt = true
        assertTrue(store.save("https://example.com", "worker", ""))
        assertEquals("verified-envelope", prefs.getString("credential", null))
        assertEquals("worker", store.load()!!.profile)
        assertEquals(token, store.load()!!.token)
    }

    private fun withInterleavedSave(check: (VoiceConfigStore, VoiceConfigStore) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        prefs.edit().clear().commit()
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = "encrypted:$token"
            override fun decrypt(envelope: String) = envelope.removePrefix("encrypted:")
        }
        val writer = VoiceConfigStore(context, protector)
        assertTrue(writer.save("https://a.example.com", "profileA", "test-only-gateway-token-not-a-real-secret-A"))
        val executor = Executors.newSingleThreadExecutor()
        var interleaved = false
        fun afterRead() {
            if (interleaved) return
            interleaved = true
            // Commit B on another store/thread after the first read captures A,
            // before the reader can fetch any further fields. No sleeps or races.
            assertTrue(executor.submit<Boolean> {
                writer.save("https://b.example.com", "profileB", "test-only-gateway-token-not-a-real-secret-B")
            }.get(5, TimeUnit.SECONDS))
        }
        val intercepted = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? =
                prefs.getString(key, defValue).also { afterRead() }
            override fun getAll(): MutableMap<String, *> = prefs.all.also { afterRead() }
        }
        val readerContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                assertEquals("bridge_voice", name)
                return intercepted
            }
        }
        try {
            check(VoiceConfigStore(readerContext, protector), writer)
            assertTrue("The concurrent commit must actually run", interleaved)
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `voice credential is independent and blank save decrypt verifies it without exposing it`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("bridge_voice", 0).edit().clear().commit()
        context.getSharedPreferences("calllog_sync", 0).edit().putString("encrypted_token", "receiver-only").commit()
        var failDecrypt = false
        val token = "test-only-gateway-token-not-a-real-secret"
        val protector = object : TokenProtector {
            override fun encrypt(token: String) = "encrypted-voice-envelope"
            override fun decrypt(envelope: String): String {
                check(!failDecrypt); assertEquals("encrypted-voice-envelope", envelope); return token
            }
        }
        val store = VoiceConfigStore(context, protector)
        assertNull(store.load())
        assertFalse(store.save("https://example.com", "default", ""))
        assertTrue(store.save("https://example.com", "default", token))
        assertEquals("default", store.load()!!.profile)
        assertFalse(store.load().toString().contains(token))
        assertTrue(store.save("https://example.com", "worker", ""))
        // Never move a retained credential to a different authority.
        assertFalse(store.save("https://other.example.com", "worker", ""))
        failDecrypt = true
        assertFalse(store.save("https://example.com", "worker", ""))
        assertNull(store.load())
        failDecrypt = false
        assertNotNull(store.load())
        assertTrue(store.clear())
        assertNull(store.load())
        assertEquals("receiver-only", context.getSharedPreferences("calllog_sync", 0).getString("encrypted_token", null))
    }
}
