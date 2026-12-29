package com.lm3labs.hermesbridge.talk

internal const val DEFAULT_SILENCE_SECONDS = 3
internal val silenceRange = 1..60

/** Samples are peaks from consecutive 100 ms windows, timed by elapsedRealtime. */
internal class Silence(private val seconds: Int = DEFAULT_SILENCE_SECONDS) {
    init { require(seconds in silenceRange) }
    private var previousLoud = false
    private var lastSpeech: Long? = null

    /** Null while listening, positive for the visible countdown, zero to send. */
    fun sample(nowMs: Long, peak: Int): Int? {
        // Require two windows to arm (ignore an isolated click), but reset immediately.
        if (peak >= 1200) {
            if (previousLoud || lastSpeech != null) lastSpeech = nowMs
            previousLoud = true
            return null
        }
        previousLoud = false
        val elapsed = nowMs - (lastSpeech ?: return null)
        return (seconds - elapsed / 1000).coerceAtLeast(0).toInt()
    }
}
