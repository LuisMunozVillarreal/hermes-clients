package com.lm3labs.calllogcompanion

import android.content.Context
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.calllogcompanion.data.WireGuardSessionStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WireGuardSessionStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("wireguard_session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `records and matches only the activated tunnel and network handle`() {
        val store = WireGuardSessionStore(context)
        val first = network(100)
        val second = network(101)

        assertFalse(store.matches("tunnel", first))
        assertTrue(store.record("tunnel", first))
        assertTrue(store.matches("tunnel", first))
        assertFalse(store.matches("other", first))
        assertFalse(store.matches("tunnel", second))
        assertTrue(store.clear())
        assertFalse(store.matches("tunnel", first))
    }

    @Test
    fun `adopts a delayed VPN only for a recent matching activation request`() {
        val store = WireGuardSessionStore(context)
        val delayedNetwork = network(102)

        assertTrue(store.markActivationPending("tunnel", nowMillis = 1_000L))
        assertFalse(store.adoptPendingActivation("other", delayedNetwork, nowMillis = 2_000L))
        assertTrue(store.adoptPendingActivation("tunnel", delayedNetwork, nowMillis = 2_000L))
        assertTrue(store.matches("tunnel", delayedNetwork))
        assertFalse(store.adoptPendingActivation("tunnel", network(103), nowMillis = 3_000L))
    }

    @Test
    fun `does not adopt an expired activation request`() {
        val store = WireGuardSessionStore(context)

        assertTrue(store.markActivationPending("tunnel", nowMillis = 1_000L))
        assertFalse(
            store.adoptPendingActivation(
                "tunnel",
                network(104),
                nowMillis = 121_001L,
            ),
        )
    }

    private fun network(netId: Int): Network {
        val constructor = Network::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
        constructor.isAccessible = true
        return constructor.newInstance(netId)
    }
}
