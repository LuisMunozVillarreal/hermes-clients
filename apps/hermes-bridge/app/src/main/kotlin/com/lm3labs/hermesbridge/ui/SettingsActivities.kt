package com.lm3labs.hermesbridge.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.launch

open class SettingsPage : ComponentActivity() {
    protected lateinit var content: LinearLayout
    protected fun page(title: String, back: () -> Unit = { finish() }) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            this.title = title; setNavigationIcon(R.drawable.ic_vpn_back)
            navigationContentDescription = "Back"; setNavigationOnClickListener { back() }
        }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 16, 32, 24) }
        val scroll = ScrollView(this).apply { addView(content) }
        root.addView(toolbar); root.addView(scroll)
        setContentView(root)
        com.lm3labs.hermesbridge.vpn.applyVpnInsets(root, toolbar, scroll)
    }
    protected fun label(value: String) = TextView(this).apply {
        text = value; setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
        setPadding(0,16,0,16); content.addView(this)
    }
    protected fun button(value: String, action: () -> Unit) = MaterialButton(this).apply {
        text = value; content.addView(this); setOnClickListener { action() }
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
    private lateinit var feedback: TextView
    private lateinit var save: MaterialButton
    private lateinit var edit: MaterialButton
    private lateinit var discard: MaterialButton
    private lateinit var cancel: MaterialButton
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page("Receiver") { leave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = leave() })
        saved = label("Loading saved receiver…")
        val service = label("Service: not checked").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.collect { live ->
                    service.text = "Service: ${live.service.lowercase().replace('_', ' ')}" +
                        (live.checkedAt?.let { " at ${java.time.Instant.ofEpochMilli(it)}" } ?: "") +
                        (live.reason?.let { " · ${it.name}" } ?: "")
                }
            }
        }
        edit = button("Edit") {
            draft.editing = true; draft.origin = model.uiState.value.baseOrigin; draft.token = ""
            origin.setText(draft.origin); token.setText(""); render()
        }.apply { id = R.id.receiver_edit }
        fun field(name: String, secret: Boolean): Pair<TextInputLayout, TextInputEditText> {
            val layout = TextInputLayout(this).apply { hint = name }
            val input = TextInputEditText(this).apply {
                isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                inputType = android.text.InputType.TYPE_CLASS_TEXT or if(secret) android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            layout.addView(input)
            if(secret) layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            content.addView(layout)
            return layout to input
        }
        field("HTTPS origin", false).let { originLayout = it.first; origin = it.second; origin.id = R.id.edit_base_origin }
        field("Token, blank keeps saved token", true).let { tokenLayout = it.first; token = it.second; token.id = R.id.edit_bearer_token }
        origin.setText(draft.origin); token.setText(draft.token)
        origin.doAfterTextChanged { draft.origin = it.toString() }
        token.doAfterTextChanged { draft.token = it.toString() }
        save = button("Save") saveClick@{
            if (!com.lm3labs.hermesbridge.data.normalizeHttpsOrigin(draft.origin).isValid) {
                model.saveConfig("", draft.origin, draft.token)
                feedback.setText(R.string.status_invalid_origin)
                return@saveClick
            }
            val action = { model.saveConfig("", draft.origin, draft.token, cancelActive = true) }
            val destinationChange = model.uiState.value.baseOrigin.isNotBlank() && draft.origin.trim().trimEnd('/') != model.uiState.value.baseOrigin
            lifecycleScope.launch {
                val active = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.lm3labs.hermesbridge.data.SyncScheduler(applicationContext).hasActiveWork()
                } } catch (_: Exception) { feedback.setText(R.string.status_sync_state_unavailable); return@launch }
                if(destinationChange || active) {
                    MaterialAlertDialogBuilder(this@ReceiverActivity).setTitle("Save receiver changes?")
                        .setMessage("Cancel active Bridge work and validate this destination. History keeps its original destination. No phone records are uploaded during Save.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Validate and save") { _, _ -> action() }.show()
                } else model.saveConfig("", draft.origin, draft.token)
            }
        }
        save.id = R.id.btn_save
        discard = button("Cancel editing") { leaveEditor(false) }
        button("Test saved receiver") { model.testConnection() }.id = R.id.btn_test
        cancel = button("Cancel operation") { model.cancelSync() }
        button("VPN settings") { startActivity(Intent(this, EmbeddedVpnSettingsActivity::class.java)) }
        feedback = label("").apply { id = R.id.tv_settings_feedback; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        render()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.uiState.collect { s ->
                    saved.text = if(s.baseOrigin.isBlank()) "No saved receiver" else "${s.baseOrigin}\nToken: ${if(s.hasStoredConfig) "Stored and encrypted" else "Unavailable"}"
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
    private fun render() {
        val visible = if(draft.editing) View.VISIBLE else View.GONE
        originLayout.visibility = visible; tokenLayout.visibility = visible; save.visibility = visible; discard.visibility = visible
        edit.visibility = if(draft.editing) View.GONE else View.VISIBLE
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
        super.onCreate(state); page("Permissions")
        label("Calls and SMS work independently. Contacts are optional and only enrich matching records. Call and SMS access may require installer allowlisting on this device.")
        for((name, permission) in listOf("Calls" to Manifest.permission.READ_CALL_LOG, "SMS" to Manifest.permission.READ_SMS, "Contacts, optional" to Manifest.permission.READ_CONTACTS)) {
            button(name + if(checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) ": granted" else ": allow") { request.launch(permission) }.apply { if(permission == Manifest.permission.READ_CALL_LOG) id = R.id.btn_permission; if(permission == Manifest.permission.READ_SMS) id = R.id.btn_sms_permission }
        }
        label("Notifications show background problems and Cancel. If denied, Android may show foreground work only in Task Manager. Bridge does not repeatedly prompt.")
        if(android.os.Build.VERSION.SDK_INT >= 33) button("Allow notifications") { request.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
}

class HelpActivity : SettingsPage() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state); page("Help / About")
        label("Hermes Bridge ${BuildConfig.VERSION_NAME}, build ${BuildConfig.VERSION_CODE}")
        label("Sync attempts run approximately hourly on Wi-Fi or cellular, subject to Android scheduling and quotas. Sync now starts an explicit attempt. History retains encrypted acknowledged changes for 30 days; clearing it never deletes the server archive.")
        label("Configure the VPN first if receiver validation needs a private route. Receiver Save validates the candidate without uploading. Test always uses the saved receiver. Calls and SMS include available history, including drafts and unknown callers. No MMS, RCS or voice is collected.")
        label("Bridge authenticates the current route first and never intentionally replaces another app's visible VPN. Android cannot atomically guard against another VPN starting between inspection and consent or establishment. A separate testing app still shares Android's VPN slot.")
        label("Changed provider IDs and uncertain draft transitions are preserved separately. Universal duplicate-free restore is not guaranteed. Server backups are needed for records deleted from the phone after their local history expires.")
        label("Tokens, VPN keys and local history use Android Keystore. Draft secrets survive rotation only in memory and are discarded on process loss. Android permission restrictions and device-specific background behaviour require device verification.")
    }
}
