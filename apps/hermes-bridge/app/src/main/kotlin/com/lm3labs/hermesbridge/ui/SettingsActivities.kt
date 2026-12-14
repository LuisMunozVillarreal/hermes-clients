package com.lm3labs.hermesbridge.ui

import android.Manifest
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.view.ContextThemeWrapper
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
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

open class SettingsPage : ComponentActivity() {
    private lateinit var content: LinearLayout
    protected fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    protected fun page(title: String, back: () -> Unit = { finish() }) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.surface))
        }
        val toolbar = MaterialToolbar(this).apply {
            this.title = title
            setTitleTextAppearance(context, R.style.BridgeSettingsToolbarTitle)
            setTitleTextColor(getColor(R.color.on_surface))
            setNavigationIcon(R.drawable.ic_vpn_back)
            setNavigationIconTint(getColor(R.color.on_surface))
            navigationContentDescription = getString(R.string.vpn_back)
            setNavigationOnClickListener { back() }
            minimumHeight = dp(56)
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(28))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(content)
        }
        root.addView(toolbar, MATCH_PARENT, WRAP_CONTENT)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        com.lm3labs.hermesbridge.vpn.applyVpnInsets(root, toolbar, scroll)
    }

    protected fun group(@StringRes title: Int, accent: Boolean = false): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(if (accent) R.color.primary_container else R.color.panel))
                if (!accent) setStroke(dp(1), getColor(R.color.hairline))
            }
        }
        content.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        box.addView(TextView(this).apply {
            setText(title)
            setTextAppearance(R.style.BridgeSettingsSectionTitle)
            setTextColor(getColor(if (accent) R.color.on_primary_container else R.color.on_surface))
            isAccessibilityHeading = true
        })
        return box
    }

    protected fun LinearLayout.label(value: String) = TextView(this@SettingsPage).apply {
        text = value
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
        setTextColor(getColor(R.color.on_surface_variant))
        this@label.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    protected fun LinearLayout.rule() {
        addView(View(context).apply { setBackgroundColor(getColor(R.color.hairline)) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(8) })
    }

    protected fun LinearLayout.button(value: String, primary: Boolean = false, action: () -> Unit): MaterialButton {
        val themed = ContextThemeWrapper(context, if (primary) R.style.BridgeSettingsPrimaryAction else R.style.BridgeSettingsQuietAction)
        return MaterialButton(themed).apply {
            text = value
            if (!primary) gravity = Gravity.START or Gravity.CENTER_VERTICAL
            this@button.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            setOnClickListener { action() }
        }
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
    private lateinit var editor: LinearLayout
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
        val destination = group(R.string.settings_saved_destination, accent = true)
        saved = destination.label("Loading saved receiver…").apply { setTextColor(getColor(R.color.on_primary_container)) }
        editor = group(R.string.settings_edit_destination)
        val connection = group(R.string.settings_connection_check)
        val service = connection.label("Service: not checked").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.collect { live ->
                    service.text = "Service: ${live.service.lowercase().replace('_', ' ')}" +
                        (live.checkedAt?.let { " at ${java.time.Instant.ofEpochMilli(it)}" } ?: "") +
                        (live.reason?.let { " · ${it.name}" } ?: "")
                }
            }
        }
        edit = destination.button("Edit", primary = true) {
            draft.editing = true; draft.origin = model.uiState.value.baseOrigin; draft.token = ""
            origin.setText(draft.origin); token.setText(""); render()
        }.apply { id = R.id.receiver_edit }
        fun field(name: String, secret: Boolean): Pair<TextInputLayout, TextInputEditText> {
            val layout = TextInputLayout(ContextThemeWrapper(this, R.style.BridgeSettingsFieldTheme)).apply {
                hint = name
                if (secret) helperText = getString(R.string.settings_token_hint)
            }
            val input = TextInputEditText(layout.context).apply {
                isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                inputType = android.text.InputType.TYPE_CLASS_TEXT or if(secret) android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            layout.addView(input)
            if(secret) layout.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            editor.addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
            return layout to input
        }
        field("HTTPS origin", false).let { originLayout = it.first; origin = it.second; origin.id = R.id.edit_base_origin }
        field("Token", true).let { tokenLayout = it.first; token = it.second; token.id = R.id.edit_bearer_token }
        origin.setText(draft.origin); token.setText(draft.token)
        origin.doAfterTextChanged { draft.origin = it.toString() }
        token.doAfterTextChanged { draft.token = it.toString() }
        save = editor.button("Save", primary = true) saveClick@{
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
        discard = editor.button("Cancel editing") { leaveEditor(false) }
        feedback = connection.label("").apply {
            id = R.id.tv_settings_feedback
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
            doAfterTextChanged { visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE }
        }
        connection.button("Test saved receiver") { model.testConnection() }.id = R.id.btn_test
        cancel = connection.button("Cancel operation") { model.cancelSync() }
        connection.rule()
        connection.button("VPN settings") { startActivity(Intent(this, EmbeddedVpnSettingsActivity::class.java)) }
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
        editor.visibility = visible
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
        val records = group(R.string.settings_phone_records)
        records.label(getString(R.string.settings_phone_access))
        for ((name, permission) in listOf("Calls" to Manifest.permission.READ_CALL_LOG, "SMS" to Manifest.permission.READ_SMS, "Contacts, optional" to Manifest.permission.READ_CONTACTS)) {
            records.rule()
            val granted = checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
            records.button(name + if (granted) ": granted" else ": allow") { request.launch(permission) }.apply {
                if (permission == Manifest.permission.READ_CALL_LOG) id = R.id.btn_permission
                if (permission == Manifest.permission.READ_SMS) id = R.id.btn_sms_permission
            }
        }
        val notifications = group(R.string.settings_notifications)
        notifications.label(getString(R.string.settings_notification_access))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notifications.rule()
            notifications.button("Allow notifications") { request.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }
}

class HelpActivity : SettingsPage() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state); page("Help / About")
        group(R.string.app_name, accent = true).label("${BuildConfig.VERSION_NAME}, build ${BuildConfig.VERSION_CODE}").apply {
            setTextColor(getColor(R.color.on_primary_container))
        }
        fun topic(@StringRes title: Int, @StringRes first: Int, @StringRes second: Int) {
            val section = group(title)
            section.label(getString(first))
            section.label(getString(second))
        }
        topic(R.string.settings_sync_history, R.string.settings_sync_schedule, R.string.settings_sync_history_detail)
        topic(R.string.settings_receiver_vpn, R.string.settings_receiver_validation, R.string.settings_vpn_ownership)
        topic(R.string.settings_archive, R.string.settings_archive_scope, R.string.settings_archive_restore)
        topic(R.string.settings_privacy, R.string.settings_secrets, R.string.settings_device_limits)
    }
}
