package com.lm3labs.hermesbridge.voice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*

class VoiceActivity : ComponentActivity() {
    private lateinit var controller: VoiceController
    private lateinit var store: VoiceConfigStore
    private lateinit var origin: EditText
    private lateinit var profile: EditText
    private lateinit var token: EditText
    private lateinit var feedback: TextView
    private var operation: Job? = null
    private var operationEpoch = 0
    private var pendingPermission = false
    private var busy = false
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requested = pendingPermission; pendingPermission = false
        if (granted && requested && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startSaved()
        else if (!granted) findViewById<TextView>(R.id.voice_status).setText(R.string.voice_mic_denied)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice)
        val root = findViewById<View>(R.id.voice_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(top = bars.top, bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
        store = VoiceConfigStore(this)
        origin = findViewById(R.id.voice_origin); profile = findViewById(R.id.voice_profile)
        token = findViewById(R.id.voice_token); feedback = findViewById(R.id.voice_settings_feedback)
        val meta = store.metadata()
        origin.setText(meta.first); profile.setText(meta.second)
        controller = VoiceController(lifecycleScope,
            { config, frame, failure -> VoiceGateway(config, lifecycleScope, frame, failure) },
            { event, failure -> NativeVoicePeer(applicationContext, event, failure) })
        findViewById<View>(R.id.voice_back).setOnClickListener { controller.end(); finish() }
        findViewById<View>(R.id.voice_start).setOnClickListener {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startSaved()
            else {
                // Explicit consent before opening the system microphone permission dialog.
                MaterialAlertDialogBuilder(this).setTitle(R.string.voice_title).setMessage(R.string.voice_disclosure)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.voice_start) { _, _ ->
                        pendingPermission = true; microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                    }.show()
            }
        }
        findViewById<View>(R.id.voice_mute).setOnClickListener { controller.toggleMute() }
        findViewById<View>(R.id.voice_end).setOnClickListener { cancelOperation(); controller.end() }
        findViewById<View>(R.id.voice_settings_toggle).setOnClickListener {
            val panel = findViewById<View>(R.id.voice_settings_panel)
            panel.isVisible = !panel.isVisible
        }
        findViewById<View>(R.id.voice_save).setOnClickListener {
            val enteredOrigin = origin.text.toString().trim()
            val enteredProfile = profile.text.toString().trim()
            val enteredToken = token.text.toString().trim(); token.text.clear()
            settingsMutation(R.string.voice_saving) { mutation ->
                val saved = withContext(Dispatchers.IO) { store.save(enteredOrigin, enteredProfile, enteredToken, mutation) }
                feedback.setText(if (saved) R.string.voice_saved else R.string.voice_save_failed)
            }
        }
        findViewById<View>(R.id.voice_test).setOnClickListener {
            settingsOperation(R.string.voice_checking) {
                val config = withContext(Dispatchers.IO) { store.load() }
                if (config == null) feedback.setText(R.string.voice_missing_config) else {
                    val gateway = VoiceGateway(config, lifecycleScope, {}, {})
                    try { gateway.checkStatus(); feedback.setText(R.string.voice_available) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { feedback.text = if (e is VoiceFailure) e.message else getString(R.string.voice_check_failed) }
                    finally { gateway.close() }
                }
            }
        }
        findViewById<View>(R.id.voice_forget).setOnClickListener {
            token.text.clear()
            settingsMutation(R.string.voice_saving) { mutation ->
                val removed = withContext(Dispatchers.IO) { store.clear(mutation) }
                if (removed) { origin.text.clear(); profile.setText(R.string.voice_default_profile) }
                feedback.setText(if (removed) R.string.voice_forgotten else R.string.voice_forget_failed)
            }
        }
        findViewById<View>(R.id.voice_notices).setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle(R.string.voice_notices)
                .setMessage(assets.open("voice-notices.txt").bufferedReader().use { it.readText() })
                .setPositiveButton(android.R.string.ok, null).show()
        }
        if (meta.first.isNotBlank()) findViewById<View>(R.id.voice_settings_panel).visibility = View.GONE
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { controller.state.collect { render(it) } }
        }
        render(controller.state.value)
    }
    private fun startSaved() {
        if (busy || controller.state.value.active) return
        settingsOperation(R.string.voice_checking) {
            val config = withContext(Dispatchers.IO) { store.load() }
            if (config == null) {
                findViewById<View>(R.id.voice_settings_panel).isVisible = true
                feedback.setText(R.string.voice_missing_config)
            } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                feedback.text = ""
                controller.start(config)
                findViewById<View>(R.id.voice_settings_panel).visibility = View.GONE
            }
        }
    }
    private fun settingsMutation(label: Int, action: suspend (Long) -> Unit) {
        if (controller.state.value.active || busy) return
        // Coroutine dispatch order must not decide which accepted action wins.
        val mutation = store.beginMutation()
        settingsOperation(label) { action(mutation) }
    }
    private fun settingsOperation(label: Int, action: suspend () -> Unit) {
        if (controller.state.value.active || busy) return
        val current = ++operationEpoch
        busy = true; feedback.setText(label); render(controller.state.value)
        operation = lifecycleScope.launch {
            try { action() }
            finally { if (operationEpoch == current) { busy = false; render(controller.state.value) } }
        }
    }
    private fun cancelOperation() { ++operationEpoch; operation?.cancel(); operation = null; busy = false }
    private fun render(state: VoiceState) {
        findViewById<TextView>(R.id.voice_status).text = state.status
        findViewById<TextView>(R.id.voice_captions).text = state.captions
        findViewById<Button>(R.id.voice_start).isEnabled = !state.active && !busy
        findViewById<Button>(R.id.voice_end).isEnabled = state.active || busy
        findViewById<Button>(R.id.voice_mute).apply {
            isEnabled = state.connected
            setText(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
        }
        for (id in listOf(R.id.voice_save, R.id.voice_test, R.id.voice_forget, R.id.voice_origin, R.id.voice_profile, R.id.voice_token)) {
            findViewById<View>(id).isEnabled = !state.active && !busy
        }
    }
    override fun onPause() {
        // A paused activity can remain visible beneath a translucent window. Release
        // audio here rather than waiting for onStop, including during startup.
        cancelOperation()
        controller.end("Voice ended because this screen is no longer active.")
        token.text.clear()
        super.onPause()
    }
    override fun onStop() {
        pendingPermission = false
        super.onStop()
    }
    override fun onDestroy() { controller.end(); super.onDestroy() }
}
