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
                val elapsed = SystemClock.elapsedRealtime() - start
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
