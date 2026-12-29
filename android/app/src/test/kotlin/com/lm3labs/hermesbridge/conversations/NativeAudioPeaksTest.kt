package com.lm3labs.hermesbridge.conversations

import java.nio.ShortBuffer
import org.junit.Assert.*
import org.junit.Test

class NativeAudioPeaksTest {
    @Test fun decodedStereoSamplesKeepPeakTimingAcrossBufferBoundaries() {
        val pcm = AudioPeaks(1000, 2)
        assertNull(pcm.finish())
        val samples = ShortArray(860)
        samples[1] = Short.MIN_VALUE
        samples[420] = 16384
        pcm.add(ShortBuffer.wrap(samples, 0, 300))
        pcm.add(ShortBuffer.wrap(samples, 300, 560))
        val wave = requireNotNull(pcm.finish())
        assertEquals(430, wave.durationMs)
        assertArrayEquals(FloatArray(43).apply { this[0] = 1f; this[21] = .5f }, wave.bars, 0f)
    }
}
