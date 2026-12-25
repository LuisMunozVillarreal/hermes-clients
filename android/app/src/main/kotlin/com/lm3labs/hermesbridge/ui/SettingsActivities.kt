package com.lm3labs.hermesbridge.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.archive.BridgeOperation
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import com.lm3labs.hermesbridge.vpn.applyVpnInsets
import kotlinx.coroutines.launch

open class SettingsPage : ComponentActivity() {
    protected fun page(@StringRes title: Int, @LayoutRes body: Int, back: () -> Unit = { finish() }) {
        setContentView(R.layout.settings_page)
        val toolbar = findViewById<MaterialToolbar>(R.id.settings_toolbar)
        toolbar.setTitle(title)
        toolbar.setNavigationOnClickListener { back() }
        val scroll = findViewById<ScrollView>(R.id.settings_scroll)
        layoutInflater.inflate(body, scroll)
        applyVpnInsets(findViewById(R.id.settings_root), toolbar, scroll)
    }
}

class ReceiverDraft : ViewModel() {
    var editing = false
    var origin = ""
    var token = ""
    var savedRevision = 0
}

class ReceiverActivity : SettingsPage() {
    private val model: MainViewModel by viewModels()
    private val draft: ReceiverDraft by viewModels()
    private lateinit var origin: TextInputEditText
    private lateinit var token: TextInputEditText
    private lateinit var originLayout: TextInputLayout
    private lateinit var tokenLayout: TextInputLayout
    private lateinit var saved: TextView
    private lateinit var intro: TextView
    private lateinit var routeHint: TextView
    private lateinit var feedback: TextView
    private lateinit var save: MaterialButton
    private var checkingSave = false
    private lateinit var edit: MaterialButton
    private lateinit var discard: MaterialButton
    private lateinit var cancel: MaterialButton
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page(R.string.receiver_label, R.layout.settings_receiver) { leave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = leave() })
        saved = findViewById(R.id.settings_receiver_saved)
        intro = findViewById(R.id.settings_receiver_intro)
        routeHint = findViewById(R.id.settings_route_hint)
        feedback = findViewById(R.id.tv_settings_feedback)
        feedback.doAfterTextChanged { feedback.isVisible = !it.isNullOrBlank() }
        val service = findViewById<TextView>(R.id.settings_service)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.collect { live ->
                    service.text = "Service: ${live.service.lowercase().replace('_', ' ')}" +
                        (live.checkedAt?.let { " at ${java.time.Instant.ofEpochMilli(it)}" } ?: "") +
                        (live.reason?.let { " · ${it.name}" } ?: "")
                }
            }
        }
        edit = findViewById(R.id.receiver_edit)
        edit.setOnClickListener {
            draft.editing = true; draft.origin = model.uiState.value.baseOrigin; draft.token = ""
            origin.setText(draft.origin); token.setText(""); render()
        }
        originLayout = findViewById(R.id.settings_origin_layout)
        tokenLayout = findViewById(R.id.settings_token_layout)
        origin = findViewById(R.id.edit_base_origin)
        token = findViewById(R.id.edit_bearer_token)
        origin.setText(draft.origin); token.setText(draft.token)
        origin.doAfterTextChanged { draft.origin = it.toString() }
        token.doAfterTextChanged { draft.token = it.toString() }
        save = findViewById(R.id.btn_save)
        save.setOnClickListener saveClick@{
            if (checkingSave || model.uiState.value.savingReceiver) return@saveClick
            if (!com.lm3labs.hermesbridge.data.normalizeHttpsOrigin(draft.origin).isValid) {
                model.saveConfig("", draft.origin, draft.token)
                feedback.setText(R.string.status_invalid_origin)
                return@saveClick
            }
            val action = { model.saveConfig("", draft.origin, draft.token, cancelActive = true) }
            val destinationChange = model.uiState.value.baseOrigin.isNotBlank() && draft.origin.trim().trimEnd('/') != model.uiState.value.baseOrigin
            checkingSave = true
            renderSave()
            fun finishCheck() {
                checkingSave = false
                renderSave()
            }
            lifecycleScope.launch {
                val active = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.lm3labs.hermesbridge.data.SyncScheduler(applicationContext).hasActiveWork()
                } } catch (_: Exception) {
                    finishCheck()
                    feedback.setText(R.string.status_sync_state_unavailable)
                    return@launch
                }
                if(destinationChange || active) {
                    MaterialAlertDialogBuilder(this@ReceiverActivity).setTitle("Save receiver changes?")
                        .setMessage("Cancel active Hermes Clients work and validate this destination. History keeps its original destination. No phone records are uploaded during Save.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Validate and save") { _, _ -> action() }
                        .setOnDismissListener { finishCheck() }.show()
                } else {
                    model.saveConfig("", draft.origin, draft.token)
                    finishCheck()
                }
            }
        }
        discard = findViewById(R.id.settings_cancel_edit)
        discard.setOnClickListener { leaveEditor(false) }
        findViewById<MaterialButton>(R.id.btn_test).setOnClickListener { model.testConnection() }
        cancel = findViewById(R.id.settings_cancel_operation)
        cancel.setOnClickListener { model.cancelSync() }
        findViewById<MaterialButton>(R.id.settings_vpn_link).setOnClickListener {
            startActivity(Intent(this, EmbeddedVpnSettingsActivity::class.java))
        }
        render()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.uiState.collect { s ->
                    saved.text = when {
                        !s.configLoaded -> getString(R.string.settings_loading_receiver)
                        s.baseOrigin.isBlank() -> getString(R.string.settings_no_receiver)
                        else -> "${s.baseOrigin}\nToken: ${if(s.hasStoredConfig) "Stored and encrypted" else "Unavailable"}"
                    }
                    feedback.text = s.settingsFeedback
                    if(s.savedConfigRevision > draft.savedRevision) {
                        draft.savedRevision = s.savedConfigRevision; draft.editing = false; draft.token = ""; token.setText("")
                    }
                    render()
                } }
                launch { BridgeOperation.shared.state.collect { cancel.isEnabled = it != null } }
            }
        }
    }
    private fun renderSave() {
        val s = model.uiState.value
        val pending = checkingSave || s.savingReceiver
        save.isEnabled = !pending
        save.setText(if (pending) R.string.status_saving_configuration else R.string.settings_save)
    }
    private fun render() {
        val state = model.uiState.value
        val firstSetup = state.configLoaded && state.baseOrigin.isBlank()
        intro.isVisible = firstSetup && !draft.editing
        routeHint.isVisible = firstSetup
        edit.setText(if (firstSetup) R.string.receiver_setup else R.string.settings_receiver_edit)
        tokenLayout.helperText = getString(
            if (state.hasStoredConfig) R.string.settings_token_saved else R.string.settings_token_new,
        )
        originLayout.isVisible = draft.editing
        tokenLayout.isVisible = draft.editing
        save.isVisible = draft.editing
        renderSave()
        discard.isVisible = draft.editing
        edit.isVisible = !draft.editing
    }
    private fun leave() { if(draft.editing) leaveEditor(true) else finish() }
    private fun leaveEditor(exit: Boolean) {
        val dirty = draft.token.isNotEmpty() || draft.origin != model.uiState.value.baseOrigin
        fun discard() { draft.editing = false; draft.token = ""; token.setText(""); render(); if(exit) finish() }
        if(dirty) MaterialAlertDialogBuilder(this).setTitle("Discard changes?")
            .setMessage("The saved receiver will not change.").setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> discard() }.show()
        else discard()
    }
}

class PermissionsActivity : SettingsPage() {
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { recreate() }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page(R.string.permissions_label, R.layout.settings_permissions)
        fun permissionRow(id: Int, @StringRes name: Int, permission: String) {
            val granted = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            val button = findViewById<MaterialButton>(id)
            button.text = getString(if (granted) R.string.settings_granted else R.string.settings_allow, getString(name))
            if (granted) button.setTextColor(getColor(R.color.on_surface_variant))
            button.setOnClickListener { request.launch(permission) }
        }
        permissionRow(R.id.btn_permission, R.string.calls_title, Manifest.permission.READ_CALL_LOG)
        permissionRow(R.id.btn_sms_permission, R.string.sms_title, Manifest.permission.READ_SMS)
        permissionRow(R.id.settings_contacts, R.string.settings_contacts, Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= 33) {
            findViewById<MaterialButton>(R.id.settings_notifications_action).apply {
                isVisible = true
                setOnClickListener { request.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }
}

class HelpActivity : SettingsPage() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page(R.string.help_label, R.layout.settings_help)
        findViewById<TextView>(R.id.settings_version).text =
            getString(R.string.settings_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    }
}
