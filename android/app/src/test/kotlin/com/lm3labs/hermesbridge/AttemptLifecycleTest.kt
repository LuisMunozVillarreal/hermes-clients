package com.lm3labs.hermesbridge

import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.TokenProtector
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class AttemptLifecycleTest {
    private fun store(): AttemptStore {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("bridge_history_v2.db")
        return AttemptStore(context, object : TokenProtector {
            override fun encrypt(token: String) = java.util.Base64.getEncoder().encodeToString(token.toByteArray())
            override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope))
        })
    }
    @Test fun `periodic work gets new attempt after completion while retry resumes original`() {
        val s = store()
        val first = s.beginWork("periodic", "scheduled", "destination")
        s.finish(first, "retry_waiting")
        assertEquals(first, s.beginWork("periodic", "scheduled", "destination"))
        s.finish(first, "successful")
        val second = s.beginWork("periodic", "scheduled", "destination")
        assertNotEquals(first, second)
        assertEquals(2, s.list().size)
        assertEquals("successful", s.list().last()["outcome"]!!.jsonPrimitive.content)
    }
    @Test fun `abandoned running attempt is interrupted rather than rewritten as cancelled`() {
        val s = store()
        val first = s.beginWork("periodic", "scheduled", "destination")
        val second = s.beginWork("periodic", "scheduled", "destination")
        assertNotEquals(first, second)
        assertEquals("interrupted", s.list().last()["outcome"]!!.jsonPrimitive.content)
    }
}
