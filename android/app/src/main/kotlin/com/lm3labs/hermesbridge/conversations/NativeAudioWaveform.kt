package com.lm3labs.hermesbridge.conversations

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlinx.coroutines.*

internal data class AudioWaveform(val durationMs: Int, val bars: FloatArray)

// Keep only 10 ms peaks, not a second copy of the audio. Use the decoded frame
// count because a recorder WebM may not contain duration metadata.
internal class AudioPeaks(private val sampleRate: Int, private val channels: Int) {
    private val peaks = IntArray(30 * 60 * 100)
    private var frames = 0L
    init { require(sampleRate > 0 && channels in 1..32) }

    fun add(samples: ShortBuffer) {
        require(samples.remaining() % channels == 0)
        while (samples.hasRemaining()) {
            val bin = (frames * 100 / sampleRate).toInt()
            require(bin < peaks.size)
            repeat(channels) { peaks[bin] = maxOf(peaks[bin], abs(samples.get().toInt())) }
            frames++
        }
    }

    fun finish(): AudioWaveform? {
        val duration = (frames * 1000 / sampleRate).toInt()
        if (duration == 0) return null
        val count = ((frames - 1) * 100 / sampleRate).toInt() + 1
        val bars = FloatArray(minOf(43, count))
        val max = peaks.max().coerceAtLeast(1).toFloat()
        for (i in 0 until count) {
            val index = i * bars.size / count
            bars[index] = maxOf(bars[index], peaks[i] / max)
        }
        return AudioWaveform(duration, bars)
    }
}

internal suspend fun decodeWaveform(bytes: ByteArray): AudioWaveform? {
    if (bytes.size > 16 * 1024 * 1024) return null
    return withContext(Dispatchers.Default) {
        try {
            withTimeoutOrNull(15000) {
                val source = MediaExtractor()
                try {
                    source.setDataSource(ThreadMedia(bytes))
                    val track = (0 until source.trackCount).first {
                        source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    }
                    source.selectTrack(track)
                    val format = source.getTrackFormat(track)
                    val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
                    try {
                        codec.configure(format, null, null, 0)
                        codec.start()
                        decodePeaks(source, codec)
                    } finally { codec.release() }
                } finally { source.release() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null } // Playback may support more formats than the decoder.
    }
}

private suspend fun decodePeaks(source: MediaExtractor, codec: MediaCodec): AudioWaveform? {
    val info = MediaCodec.BufferInfo()
    var ended = false
    var peaks: AudioPeaks? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!ended) {
            val input = codec.dequeueInputBuffer(5000)
            if (input >= 0) {
                val size = source.readSampleData(requireNotNull(codec.getInputBuffer(input)), 0)
                if (size < 0) {
                    codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    codec.queueInputBuffer(input, 0, size, source.sampleTime, 0)
                    source.advance()
                }
            }
        }
        val output = codec.dequeueOutputBuffer(info, 5000)
        if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && peaks != null) return null
        if (output < 0) continue
        try {
            if (info.size > 0) {
                if (peaks == null) {
                    val format = codec.outputFormat
                    if (format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) return null
                    peaks = AudioPeaks(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                }
                val pcm = requireNotNull(codec.getOutputBuffer(output)).order(ByteOrder.nativeOrder())
                peaks.add(pcm.asShortBuffer())
            }
        } finally { codec.releaseOutputBuffer(output, false) }
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return peaks?.finish()
    }
}

internal class AudioBars(private val bars: FloatArray, private val played: Int, private val remaining: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    override fun onLevelChange(level: Int): Boolean { invalidateSelf(); return true }
    override fun draw(canvas: Canvas) {
        val step = bounds.width().toFloat() / bars.size
        paint.strokeWidth = step * .6f
        val y = bounds.exactCenterY()
        bars.forEachIndexed { i, peak ->
            paint.color = if (i * 10000 < level * bars.size) played else remaining
            val x = bounds.left + (i + .5f) * step
            val half = bounds.height() * (.04f + .38f * peak)
            canvas.drawLine(x, y - half, x, y + half, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
