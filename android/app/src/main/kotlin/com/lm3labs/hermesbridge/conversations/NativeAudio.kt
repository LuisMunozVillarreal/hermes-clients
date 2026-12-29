package com.lm3labs.hermesbridge.conversations

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.core.view.setPadding
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*

private val peach = Color.rgb(255, 196, 145)
private val rates = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, .5f, .75f)
private fun clock(ms: Int): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

internal fun NativeThreadUi.audioControls(id: String, name: String, download: (View) -> Unit): View {
    val play = ImageButton(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(peach) }
        setColorFilter(Color.rgb(48, 31, 24))
        setImageResource(android.R.drawable.ic_media_play)
        contentDescription = "Play audio"
    }
    val track = SeekBar(context).apply {
        contentDescription = "Seek audio"
        isEnabled = false
        thumbTintList = ColorStateList.valueOf(peach)
        progressTintList = thumbTintList
        setPadding(dp(10), 0, dp(10), 0)
    }
    val duration = label("--:--", 13f)
    val plainTrack = track.progressDrawable
    fun setDuration(ms: Int) {
        if (ms <= 0) return
        track.max = ms
        duration.text = clock(ms)
        track.isEnabled = true
    }
    var appliedRate = 0
    var rate = 0
    var session: Job? = null
    var player: MediaPlayer? = null
    var playing = false
    var dragging = false

    fun failed() {
        session?.cancel()
        if (active()) host.notify("Audio unavailable. Download to open the file.")
    }
    fun applySpeed() {
        val media = player ?: return
        // A non-zero playback speed implicitly starts a paused MediaPlayer.
        if (!playing || rate == appliedRate) return
        try {
            media.playbackParams = media.playbackParams.setSpeed(rates[rate])
            appliedRate = rate
        } catch (_: RuntimeException) {
            rate = appliedRate
            host.notify("Speed unavailable.")
        }
    }
    fun showRate(control: android.widget.Button) {
        control.text = rates[rate].toString().removeSuffix(".0") + "×"
        control.contentDescription = "Playback speed ${control.text}"
    }
    val speed = button("1×") {
        rate = (rate + 1) % rates.size
        applySpeed()
        showRate(it)
    }.apply { setPadding(dp(3)); contentDescription = "Playback speed 1×" }
    val tick = object : Runnable {
        override fun run() {
            val media = player ?: return
            if (!active()) { session?.cancel(); return }
            try {
                if (!dragging) track.progress = media.currentPosition
                if (playing) track.postDelayed(this, 200)
            } catch (_: IllegalStateException) { failed() }
        }
    }
    fun showPlaying(value: Boolean) {
        playing = value
        play.contentDescription = if (value) "Pause audio" else "Play audio"
        play.setImageResource(if (value) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        track.removeCallbacks(tick)
        if (value) tick.run()
    }
    fun toggle() {
        val media = player ?: return
        try {
            if (playing) media.pause() else media.start()
            showPlaying(!playing)
            applySpeed()
            showRate(speed)
        } catch (_: IllegalStateException) { failed() }
    }
    track.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
        override fun onStopTrackingTouch(bar: SeekBar) { dragging = false; seek(bar.progress) }
        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
            bar.contentDescription = "Seek audio, ${clock(value)} of ${duration.text}"
            if (user && !dragging) seek(value)
        }
        private fun seek(value: Int) {
            try { player?.seekTo(value) } catch (_: IllegalStateException) { failed() }
        }
    })
    val observer = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { session?.cancel() }
    }
    play.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            // A history refresh can move the same row within one layout pass.
            context.window.decorView.post { if (!v.isAttachedToWindow) session?.cancel() }
        }
    })
    play.setOnClickListener {
        if (!active()) return@setOnClickListener
        if (session != null) { toggle(); return@setOnClickListener }
        scope.launch(start = CoroutineStart.LAZY) {
            play.isEnabled = false
            play.contentDescription = "Loading audio"
            context.lifecycle.addObserver(observer)
            var media: MediaPlayer? = null
            try {
                val bytes = host.api.download(id)
                ensureActive(); checkActive()
                val ready = CompletableDeferred<Unit>()
                media = MediaPlayer()
                media.setOnPreparedListener { ready.complete(Unit) }
                media.setOnErrorListener { _, _, _ -> if (isActive) failed(); true }
                media.setOnCompletionListener {
                    if (isActive) { showPlaying(false); track.progress = track.max }
                }
                media.setDataSource(ThreadMedia(bytes))
                media.prepareAsync()
                ready.await()
                checkActive()
                player = media
                setDuration(media.duration)
                play.isEnabled = true
                toggle()
                // Release the player immediately on disposal, even during a codec call.
                launch decode@{
                    val wave = decodeWaveform(bytes) ?: return@decode
                    ensureActive(); checkActive()
                    if (!track.isEnabled) setDuration(wave.durationMs)
                    track.progressDrawable = AudioBars(wave.bars, peach, color(R.color.on_surface_variant))
                }
                awaitCancellation()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed() }
            finally {
                context.lifecycle.removeObserver(observer)
                player = null
                media?.release()
                showPlaying(false)
                play.isEnabled = true
                track.isEnabled = false
                track.progress = 0
                track.progressDrawable = plainTrack
                track.contentDescription = "Seek audio"
                appliedRate = 0
                duration.text = "--:--"
                session = null
            }
        }.also { job -> session = job; job.start() }
    }
    val save = ImageButton(context).apply {
        setImageResource(android.R.drawable.stat_sys_download)
        background = null
        setColorFilter(color(R.color.on_surface))
        contentDescription = "Download audio"
        setOnClickListener { if (active()) download(it) }
    }
    return row().apply {
        tooltipText = name
        addView(play, dp(48), dp(48))
        addView(track, LinearLayout.LayoutParams(0, dp(48), 1f))
        addView(duration)
        addView(speed)
        addView(save, dp(48), dp(48))
    }
}