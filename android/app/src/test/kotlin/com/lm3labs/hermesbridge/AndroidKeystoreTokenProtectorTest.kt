package com.lm3labs.hermesbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.SecretKeyBackend
import com.lm3labs.hermesbridge.data.TokenProtector
import com.lm3labs.hermesbridge.voice.VoiceConfigStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidKeystoreTokenProtectorTest {
    @Test fun `overlapping first saves keep newer credential decryptable after cancelled older save`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("bridge_voice", 0)
        assertTrue(prefs.edit().clear().commit())
        val generating = CountDownLatch(1)
        val releaseGeneration = CountDownLatch(1)
        val encrypted = CountDownLatch(1)
        val releaseOlderSave = CountDownLatch(1)
        val newerThread = AtomicReference<Thread>()
        val backend = ReplacingKeyBackend {
            generating.countDown()
            check(releaseGeneration.await(10, TimeUnit.SECONDS))
        }
        val alias = "bridge_voice_gateway_v1"
        val olderCrypto = AndroidKeystoreTokenProtector(alias, backend)
        val olderStore = VoiceConfigStore(context, object : TokenProtector by olderCrypto {
            override fun encrypt(token: String): String = olderCrypto.encrypt(token).also {
                // Cipher work has finished, but cancelled synchronous IO has not returned.
                encrypted.countDown()
                check(releaseOlderSave.await(10, TimeUnit.SECONDS))
            }
        })
        val newerStore = VoiceConfigStore(context, AndroidKeystoreTokenProtector(alias, backend))
        val olderSaved = AtomicBoolean(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executor = Executors.newSingleThreadExecutor()
        val olderMutation = olderStore.beginMutation()
        val olderJob = scope.launch {
            olderSaved.set(olderStore.save("https://older.example.com", "older",
                "test-only-older-gateway-token-not-real", olderMutation))
        }
        try {
            assertTrue(generating.await(5, TimeUnit.SECONDS))
            olderJob.cancel()
            assertTrue(olderJob.isCancelled)
            // Acceptance must remain possible while key creation is blocked.
            val newerMutation = newerStore.beginMutation()
            val newerSave = executor.submit<Boolean> {
                newerThread.set(Thread.currentThread())
                newerStore.save("https://newer.example.com", "newer",
                    "test-only-newer-gateway-token-not-real", newerMutation)
            }
            // Without serialization B installs its own key and commits before A resumes.
            // With serialization B blocks on A's key monitor. Observe either state,
            // rather than using a sleep to guess whether B has attempted initialization.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var waitingForOlder = false
            while (!newerSave.isDone && !waitingForOlder && System.nanoTime() < deadline) {
                val thread = newerThread.get()
                waitingForOlder = thread?.state == Thread.State.BLOCKED &&
                    thread.stackTrace.any {
                        it.className == AndroidKeystoreTokenProtector::class.java.name &&
                            it.methodName == "getOrCreateSecretKey"
                    }
                Thread.yield()
            }
            assertTrue("New save neither finished nor reached the shared key lock",
                newerSave.isDone || waitingForOlder)
            releaseGeneration.countDown()
            assertTrue(encrypted.await(5, TimeUnit.SECONDS))
            assertTrue("Newer save must finish while older encryption has not returned",
                newerSave.get(5, TimeUnit.SECONDS))
            val committed = prefs.all
            releaseOlderSave.countDown()
            runBlocking { withTimeout(5_000) { olderJob.join() } }
            assertFalse("Cancelled save must not commit", olderSaved.get())
            assertEquals(committed, prefs.all)
            // Fresh instance, real AES-GCM decryption, and the backend's current alias key.
            val loaded = VoiceConfigStore(context, AndroidKeystoreTokenProtector(alias, backend)).load()
            assertNotNull("Older key generation replaced the key for the successful credential", loaded)
            assertEquals("https://newer.example.com", loaded!!.origin)
            assertEquals("newer", loaded.profile)
            assertEquals("test-only-newer-gateway-token-not-real", loaded.token)
            assertEquals("An alias must be generated only once", 1, backend.generations.get())
        } finally {
            releaseGeneration.countDown()
            releaseOlderSave.countDown()
            runBlocking { withTimeout(5_000) { olderJob.join() } }
            scope.cancel()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `blocked voice key initialization does not block receiver alias`() {
        val generating = CountDownLatch(1)
        val release = CountDownLatch(1)
        val backend = ReplacingKeyBackend {
            generating.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val executor = Executors.newFixedThreadPool(2)
        val voice = AndroidKeystoreTokenProtector("bridge_voice_gateway_v1", backend)
        val receiver = AndroidKeystoreTokenProtector("calllog_wireguard_token_v1", backend)
        try {
            val voiceEnvelope = executor.submit<String> { voice.encrypt("voice-test-only") }
            assertTrue(generating.await(5, TimeUnit.SECONDS))
            val receiverEnvelope = executor.submit<String> { receiver.encrypt("receiver-test-only") }
                .get(5, TimeUnit.SECONDS)
            assertEquals("receiver-test-only", receiver.decrypt(receiverEnvelope))
            assertFalse(voiceEnvelope.isDone)
            release.countDown()
            assertEquals("voice-test-only", voice.decrypt(voiceEnvelope.get(5, TimeUnit.SECONDS)))
            assertEquals(2, backend.generations.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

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
