package com.lm3labs.hermesbridge.talk

import org.junit.Assert.*
import org.junit.Test

class SilenceTest {
    @Test fun `quiet start and isolated tap do not arm auto-send, talking resets countdown`() {
        val silence = Silence()
        assertNull(silence.sample(0, 0))
        assertNull(silence.sample(100, 5000))
        assertNull(silence.sample(200, 0))
        assertNull(silence.sample(6000, 100))
        assertNull(silence.sample(6100, 3000))
        assertNull(silence.sample(6200, 4000))
        assertEquals(3, silence.sample(6300, 10))
        assertEquals(2, silence.sample(7200, 0))
        assertNull(silence.sample(9100, 5000))
        assertEquals(3, silence.sample(9200, 0))
        assertEquals(1, silence.sample(12099, 0))
        assertEquals(0, silence.sample(12100, 0))
    }

    @Test fun `accepts only 1 to 60 seconds`() {
        for (n in listOf(0, 61)) assertThrows(IllegalArgumentException::class.java) { Silence(n) }
        for (n in listOf(1, 60)) {
            val timer = Silence(n)
            timer.sample(0, 6000)
            timer.sample(100, 6000)
            assertEquals(n, timer.sample(200, 0))
            assertEquals(0, timer.sample(100L + n * 1000, 0))
        }
    }
}
