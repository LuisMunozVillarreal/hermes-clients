package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.SecretKeyBackend
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidKeystoreTokenProtectorTest {
    @Test fun `blocked vpn key initialization does not block receiver alias`() {
        val generating = CountDownLatch(1)
        val release = CountDownLatch(1)
        val backend = ReplacingKeyBackend {
            generating.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val executor = Executors.newFixedThreadPool(2)
        val vpn = AndroidKeystoreTokenProtector("bridge_vpn_gateway_v1", backend)
        val receiver = AndroidKeystoreTokenProtector("calllog_wireguard_token_v1", backend)
        try {
            val vpnEnvelope = executor.submit<String> { vpn.encrypt("vpn-test-only") }
            assertTrue(generating.await(5, TimeUnit.SECONDS))
            val receiverEnvelope = executor.submit<String> { receiver.encrypt("receiver-test-only") }
                .get(5, TimeUnit.SECONDS)
            assertEquals("receiver-test-only", receiver.decrypt(receiverEnvelope))
            assertFalse(vpnEnvelope.isDone)
            release.countDown()
            assertEquals("vpn-test-only", vpn.decrypt(vpnEnvelope.get(5, TimeUnit.SECONDS)))
            assertEquals(2, backend.generations.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `fresh instances reuse existing key with fresh envelopes`() {
        val backend = ReplacingKeyBackend {}
        val alias = "calllog_wireguard_token_v1"
        val first = AndroidKeystoreTokenProtector(alias, backend).encrypt("receiver-test-only")
        val second = AndroidKeystoreTokenProtector(alias, backend).encrypt("receiver-test-only")
        assertNotEquals(first, second)
        val reader = AndroidKeystoreTokenProtector(alias, backend)
        assertEquals("receiver-test-only", reader.decrypt(first))
        assertEquals("receiver-test-only", reader.decrypt(second))
        assertEquals(1, backend.generations.get())
    }

    // Like Android Keystore, generation installs/replaces the key under an alias.
    // Real JVM AES keys exercise ciphertext authentication, not a token-protector mock.
    private class ReplacingKeyBackend(private val beforeFirstGenerate: () -> Unit) : SecretKeyBackend {
        private val keys = ConcurrentHashMap<String, SecretKey>()
        val generations = AtomicInteger()
        override fun get(alias: String): SecretKey? = keys[alias]
        override fun generate(alias: String): SecretKey {
            if (generations.incrementAndGet() == 1) beforeFirstGenerate()
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it }
        }
    }
}
