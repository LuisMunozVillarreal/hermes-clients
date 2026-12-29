package com.lm3labs.hermesbridge.conversations

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.*

internal class ComposerSpeechGate(private val seconds: Int) {
    private var previous = 0L
    private var onset: Long? = null
    private var lastSound: Long? = null

    fun sample(now: Long, level: Double): Boolean {
        if (now - previous > 300) {
            onset = null
            if (lastSound != null) lastSound = now
        }
        previous = now
        if (level >= 0.025) {
            val start = onset ?: now.also { onset = it }
            if (lastSound != null || now - start >= 120) lastSound = now
        } else onset = null
        return lastSound?.let { now - it >= seconds * 1000L } ?: false
    }
}

internal class NativeComposerVoice(
    context: Context, val quick: Boolean, private val seconds: Int, private val output: File,
) {
    @Suppress("DEPRECATION")
    private val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
    private var pausedAt: Long? = null
    private var pausedDuration = 0L
    val paused get() = pausedAt != null

    fun togglePause() {
        val since = pausedAt
        if (since == null) {
            recorder.pause()
            pausedAt = SystemClock.elapsedRealtime()
        } else {
            recorder.resume()
            pausedDuration += SystemClock.elapsedRealtime() - since
            pausedAt = null
        }
    }

    private var ticker: Job? = null
    val ref = ComposerFile("voice-${System.currentTimeMillis()}.m4a", "audio/mp4", voice = true, local = output.name)

    fun start(scope: CoroutineScope, meter: (Long, Int) -> Unit, stop: (Boolean) -> Unit) {
        recorder.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(44100)
            setAudioEncodingBitRate(96000)
            setOutputFile(output)
            setMaxFileSize(31L * 1024 * 1024)
            setOnErrorListener { _, _, _ -> stop(false) }
            setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) stop(false) }
            prepare()
            start()
        }
        val gate = ComposerSpeechGate(seconds)
        val start = SystemClock.elapsedRealtime()
        ticker = scope.launch {
            while (isActive) {
                delay(50)
                if (paused) continue
                val elapsed = SystemClock.elapsedRealtime() - start - pausedDuration
                val peak = runCatching { recorder.maxAmplitude }.getOrElse { stop(false); return@launch }
                meter(elapsed / 1000, peak)
                if (quick && gate.sample(elapsed, peak / 32768.0)) {
                    stop(true)
                    return@launch
                }
            }
        }
    }

    fun finish(discard: Boolean): ComposerFile? {
        ticker?.cancel()
        val success = runCatching { recorder.stop() }.isSuccess
        runCatching { recorder.release() }
        if (!discard && success && output.length() in 1L..(32L * 1024 * 1024)) return ref
        output.delete()
        return null
    }
}
internal class ComposerSoundBars(context: Context) : android.view.View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(com.lm3labs.hermesbridge.R.color.primary)
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val peaks = FloatArray(24)

    init { contentDescription = "Sound level" }

    fun sample(peak: Int) {
        if (peak < 128) peaks.fill(0f) else {
            peaks.copyInto(peaks, endIndex = peaks.lastIndex, destinationOffset = 1)
            peaks[0] = kotlin.math.sqrt(peak.coerceAtMost(32767) / 32767f)
        }
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val step = width.toFloat() / peaks.size
        val mid = height / 2f
        paint.strokeWidth = step * .6f
        peaks.forEachIndexed { index, level ->
            val x = width - (index + .5f) * step
            val extent = level * mid * .85f
            canvas.drawLine(x, mid - extent, x, mid + extent, paint)
        }
    }
}
