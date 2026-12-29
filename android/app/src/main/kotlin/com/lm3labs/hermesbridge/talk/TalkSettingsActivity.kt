package com.lm3labs.hermesbridge.talk

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings

import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.archive.BridgeOperation
import com.lm3labs.hermesbridge.data.SyncConfigStore
import com.lm3labs.hermesbridge.ui.ReceiverActivity
import com.lm3labs.hermesbridge.ui.SettingsPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Context.hasMicrophone() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

// Keep drafts across rotation but never in a Bundle or a saved view hierarchy.
internal class TalkDraft : ViewModel() {
    var origin: String? = null
    var token = ""
    var seconds: String? = null
}

class TalkSettingsActivity : SettingsPage() {
    private val draft: TalkDraft by viewModels()
    private val receiver by lazy { SyncConfigStore(this) }
    private val settings by lazy { TalkSettings(this) }
    private lateinit var destination: TextView
    private lateinit var feedback: TextView
    private lateinit var permission: Button
    private lateinit var setup: Button
    private lateinit var save: Button
    private lateinit var forget: Button
    private lateinit var token: TextInputEditText
    private lateinit var seconds: TextInputEditText
    private lateinit var tokenLayout: TextInputLayout
    private var busy = false
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        permission.isVisible = !allowed
        if (!allowed) feedback.setText(R.string.talk_denied)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page(R.string.talk_title, R.layout.settings_talk)
        permission = findViewById(R.id.talk_permission)
        permission.setOnClickListener {
            request.launch(Manifest.permission.RECORD_AUDIO)
        }
        findViewById<Button>(R.id.talk_manage).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        destination = findViewById(R.id.talk_destination)
        setup = findViewById(R.id.talk_setup_receiver)
        setup.setOnClickListener {
            startActivity(Intent(this, ReceiverActivity::class.java))
        }
        tokenLayout = findViewById(R.id.talk_token_layout)
        token = findViewById(R.id.talk_bearer)
        token.doAfterTextChanged { draft.token = it.toString() }
        seconds = findViewById(R.id.talk_seconds)
        seconds.doAfterTextChanged { draft.seconds = it.toString() }
        save = findViewById(R.id.talk_save)
        save.setOnClickListener { update(false) }
        forget = findViewById(R.id.talk_forget)
        forget.setOnClickListener { update(true) }
        feedback = findViewById(R.id.talk_feedback)
    }

    override fun onResume() {
        super.onResume()
        permission.isVisible = !hasMicrophone()
        if (!busy) lifecycleScope.launch { refresh() }
    }

    private fun enable(enabled: Boolean) {
        busy = !enabled
        save.isEnabled = enabled && draft.origin != null
        token.isEnabled = save.isEnabled
        seconds.isEnabled = save.isEnabled
        forget.isEnabled = enabled
    }

    private suspend fun refresh() {
        enable(false)
        val (origin, delay) = withContext(Dispatchers.IO) {
            val config = receiver.loadForSync()
            config?.baseOrigin to config?.let { settings.load(it)?.seconds }
        }
        if (draft.origin != origin) {
            draft.token = ""
            draft.seconds = null
            draft.origin = origin
        }
        destination.text = if (origin == null) getString(R.string.talk_missing_receiver)
            else getString(R.string.talk_receiver, origin)
        setup.isVisible = origin == null
        tokenLayout.helperText = getString(if (delay == null) R.string.talk_token_hint else R.string.talk_keep_token)
        token.setText(draft.token)
        seconds.setText(draft.seconds ?: (delay ?: DEFAULT_SILENCE_SECONDS).toString())
        enable(true)
    }

    private fun update(remove: Boolean) {
        val delay = seconds.text.toString().toIntOrNull()
        if (!remove && (delay == null || delay !in silenceRange)) {
            feedback.setText(R.string.talk_range)
            return
        }
        val origin = draft.origin
        val input = draft.token
        val revision = settings.beginMutation()
        enable(false)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    BridgeOperation.shared.run("talk_settings") {
                        if (remove) settings.forget(revision) else {
                            val config = checkNotNull(receiver.loadForSync())
                            config.baseOrigin == origin && settings.save(config, input, checkNotNull(delay), revision)
                        }
                    }
                }.getOrDefault(false)
            }
            if (ok) {
                draft.token = ""
                draft.seconds = null
            }
            feedback.setText(when {
                !ok -> R.string.talk_save_failed
                remove -> R.string.talk_forgotten
                else -> R.string.talk_saved
            })
            refresh()
        }
    }
}
