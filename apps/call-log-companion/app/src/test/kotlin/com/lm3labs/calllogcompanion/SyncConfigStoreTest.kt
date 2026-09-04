package com.lm3labs.calllogcompanion

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.calllogcompanion.data.SyncConfigStore
import com.lm3labs.calllogcompanion.data.TokenProtector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncConfigStoreTest {
    private lateinit var context: Context
    private val protector = object : TokenProtector {
        private var currentToken: String? = null

        override fun encrypt(token: String): String {
            currentToken = token
            return "opaque-envelope"
        }

        override fun decrypt(envelope: String): String {
            require(envelope == "opaque-envelope")
            return requireNotNull(currentToken)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("calllog_sync", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `save encrypts loads and replaces configuration without redisplaying ciphertext`() {
        val store = SyncConfigStore(context, protector)
        val firstToken = UUID.randomUUID().toString()
        val secondToken = UUID.randomUUID().toString()

        assertTrue(store.save("first", "https://gateway", firstToken).saved)
        assertEquals(firstToken, store.loadForSync()!!.token)
        val ciphertext = context.getSharedPreferences("calllog_sync", Context.MODE_PRIVATE)
            .getString("encrypted_token", null)!!
        assertFalse(ciphertext.contains(firstToken))

        assertTrue(store.save("second", "https://gateway", secondToken).saved)
        val replacement = store.loadForSync()!!
        assertEquals("second", replacement.tunnelName)
        assertEquals(secondToken, replacement.token)
    }

    @Test
    fun `unreadable ciphertext is retained until the user replaces it`() {
        val store = SyncConfigStore(context, protector)
        val token = UUID.randomUUID().toString()
        assertTrue(store.save("tunnel", "https://gateway", token).saved)
        val preferences = context.getSharedPreferences("calllog_sync", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("encrypted_token", "corrupt-envelope").commit())

        assertNull(store.loadForSync())
        assertTrue(preferences.contains("encrypted_token"))
    }

    @Test
    fun `blank token save does not accept an unreadable stored envelope`() {
        val store = SyncConfigStore(context, protector)
        val token = UUID.randomUUID().toString()
        assertTrue(store.save("tunnel", "https://gateway", token).saved)
        val preferences = context.getSharedPreferences("calllog_sync", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("encrypted_token", "corrupt-envelope").commit())

        assertFalse(store.save("tunnel", "https://gateway", "").saved)
        assertTrue(preferences.contains("encrypted_token"))
    }

    @Test
    fun `saving settings with a blank token preserves the encrypted token already on device`() {
        val store = SyncConfigStore(context, protector)
        val token = UUID.randomUUID().toString()
        assertTrue(store.save("first", "https://gateway", token).saved)

        assertTrue(store.save("", "https://gateway", "").saved)
        val config = requireNotNull(store.loadForSync())

        assertEquals("", config.tunnelName)
        assertEquals(token, config.token)
    }

    @Test
    fun `direct connection configuration does not require a WireGuard tunnel name`() {
        val store = SyncConfigStore(context, protector)
        val token = UUID.randomUUID().toString()

        assertTrue(store.save("", "https://gateway", token).saved)
        val config = requireNotNull(store.loadForSync())

        assertEquals("", config.tunnelName)
        assertEquals("https://gateway", config.baseOrigin)
        assertEquals(token, config.token)
    }
}
