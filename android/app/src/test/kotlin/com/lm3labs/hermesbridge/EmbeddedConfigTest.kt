package com.lm3labs.hermesbridge

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.*
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedConfigTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val protector = object : TokenProtector {
        override fun encrypt(token: String) = "cipher:" + java.util.Base64.getEncoder().encodeToString(token.toByteArray())
        override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope.removePrefix("cipher:")))
    }
    // Synthetic non-deployment keys, used only to exercise the official parser.
    private val config = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.2/32
        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = 10.0.0.0/24
        Endpoint = 192.0.2.1:51820
    """.trimIndent()

    @Test fun `import encrypts canonical config and restricts routing to Hermes Clients`() {
        val store = EmbeddedConfigStore(app, protector)
        assertTrue(store.importConfig(ByteArrayInputStream(config.toByteArray()), store.beginMutation()))
        val loaded = store.load()!!
        assertEquals(setOf(app.packageName), loaded.`interface`.includedApplications)
        val saved = app.getSharedPreferences("embedded_wireguard", 0).all.toString()
        assertFalse(saved.contains("PrivateKey"))
        assertFalse(saved.contains("192.0.2.1"))
    }

    @Test fun `forget invalidates accepted older import and decrypt failure preserves ciphertext`() {
        val store = EmbeddedConfigStore(app, protector)
        val older = store.beginMutation()
        assertTrue(store.clear(store.beginMutation()))
        assertFalse(store.importConfig(ByteArrayInputStream(config.toByteArray()), older))
        assertNull(store.load())
        assertTrue(store.importConfig(ByteArrayInputStream(config.toByteArray()), store.beginMutation()))
        val prefs = app.getSharedPreferences("embedded_wireguard", 0)
        val before = prefs.all
        val unavailable = EmbeddedConfigStore(app, object : TokenProtector {
            override fun encrypt(token: String): String = error("unavailable")
            override fun decrypt(envelope: String): String = error("unavailable")
        })
        assertNull(unavailable.load())
        assertEquals(before, prefs.all)
    }

    @Test fun `oversized malformed and application override imports preserve old config`() {
        val store = EmbeddedConfigStore(app, protector)
        assertTrue(store.importConfig(ByteArrayInputStream(config.toByteArray()), store.beginMutation()))
        val before = app.getSharedPreferences("embedded_wireguard", 0).all
        for (bad in listOf("x".repeat(65537), "[Interface]\nPrivateKey=bad", config.replace("Address =", "ExcludedApplications = com.example.other\nAddress ="))) {
            assertFalse(store.importConfig(ByteArrayInputStream(bad.toByteArray()), store.beginMutation()))
            assertEquals(before, app.getSharedPreferences("embedded_wireguard", 0).all)
        }
    }
}
