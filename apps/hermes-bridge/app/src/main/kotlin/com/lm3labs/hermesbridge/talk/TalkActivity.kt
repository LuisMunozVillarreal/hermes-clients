package com.lm3labs.hermesbridge.talk

import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TalkActivity : ComponentActivity() {
    private val model: TalkModel by viewModels {
        viewModelFactory { initializer { TalkModel(application) } }
    }
    private var recorder: MediaRecorder? = null
    private var meter: Job? = null
    private lateinit var wave: Waveform
    private lateinit var elapsed: TextView
    private lateinit var status: TextView
    private lateinit var send: Button
    private lateinit var cancel: Button

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_talk)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.talk_root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        wave = findViewById(R.id.talk_waveform)
        elapsed = findViewById(R.id.talk_elapsed)
        status = findViewById(R.id.talk_status)
        send = findViewById(R.id.talk_send)
        cancel = findViewById(R.id.talk_cancel)
        send.setOnClickListener {
            if (recorder != null) complete() else model.retry()
        }
        cancel.setOnClickListener {
            when (model.panel.value) {
                is Panel.Pending -> model.discard()
                Panel.Sending -> Unit
                else -> close()
            }
        }
        onBackPressedDispatcher.addCallback { close() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { model.panel.collect(::render) }
        }
    }

    private fun render(panel: Panel) {
        if (isFinishing) return
        val listening = panel is Panel.Listen
        findViewById<View>(R.id.talk_dot).isVisible = listening
        wave.isVisible = listening || panel == Panel.Loading
        send.isEnabled = listening || panel is Panel.Pending
        send.isVisible = panel !is Panel.Error && panel != Panel.Sending
        cancel.isEnabled = panel != Panel.Sending
        cancel.isVisible = panel != Panel.Sending
        when (panel) {
            Panel.Loading -> Unit
            Panel.Setup -> setup()
            is Panel.Listen -> if (hasMicrophone()) start(panel.seconds) else setup()
            is Panel.Pending -> {
                status.setText(panel.message)
                cancel.setText(R.string.talk_discard)
                send.setText(if (panel.message == R.string.talk_limit) R.string.talk_send else R.string.talk_retry)
            }
            is Panel.Error -> {
                status.setText(panel.message)
                cancel.setText(R.string.talk_close)
            }
            Panel.Sending -> status.setText(R.string.talk_sending)
            Panel.Close -> finish()
        }
    }

    private fun setup() {
        startActivity(Intent(this, TalkSettingsActivity::class.java))
        finish()
    }

    @Suppress("DEPRECATION")
    private fun start(seconds: Int) {
        if (recorder != null) return
        try {
            val mic = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            recorder = mic
            mic.setAudioSource(MediaRecorder.AudioSource.MIC)
            mic.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioChannels(1)
            mic.setAudioSamplingRate(44100)
            mic.setAudioEncodingBitRate(64000)
            mic.setOutputFile(model.draft.absolutePath)
            mic.setMaxFileSize(MAX_NOTE_BYTES - 65536)
            mic.setOnInfoListener { source, what, _ ->
                if (source === recorder && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)) complete(limit = true)
            }
            mic.setOnErrorListener { source, _, _ -> if (source === recorder) failed() }
            mic.prepare()
            mic.start()
            wave.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val started = SystemClock.elapsedRealtime()
            val silence = Silence(seconds)
            status.text = ""
            elapsed.text = getString(R.string.talk_elapsed, 0, 0)
            meter = lifecycleScope.launch {
                while (recorder === mic) {
                    delay(100)
                    val now = SystemClock.elapsedRealtime()
                    val duration = (now - started) / 1000
                    elapsed.text = getString(R.string.talk_elapsed, duration / 60, duration % 60)
                    val peak = try { mic.maxAmplitude } catch (_: RuntimeException) { failed(); break }
                    wave.append(peak)
                    val left = silence.sample(now, peak)
                    if (left == 0) { complete(); break }
                    val message = left?.let { getString(R.string.talk_countdown, it) }.orEmpty()
                    if (status.text != message) status.text = message
                }
            }
        } catch (_: Exception) { failed() }
    }

    private fun release(): Boolean {
        meter?.cancel()
        meter = null
        val mic = recorder ?: return false
        recorder = null
        return try {
            mic.stop()
            true
        } catch (_: RuntimeException) {
            false // Android rejects a recording stopped before its first audio frame.
        } finally { mic.release() }
    }

    private fun complete(limit: Boolean = false) {
        send.isEnabled = false
        if (release()) model.recorded(limit) else failed()
    }

    private fun failed() {
        release()
        model.abort(R.string.talk_capture_failed)
    }

    private fun close() {
        release()
        model.abort()
        finish()
    }

    override fun onPause() {
        if (recorder != null || model.panel.value == Panel.Loading) close()
        super.onPause()
    }
}
