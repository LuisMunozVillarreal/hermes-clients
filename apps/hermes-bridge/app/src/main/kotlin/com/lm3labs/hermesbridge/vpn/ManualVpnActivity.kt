package com.lm3labs.hermesbridge.vpn

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.OnBackPressedCallback
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.EmbeddedTunnelController
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import com.lm3labs.hermesbridge.data.bridgeVpnGate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class ManualVpnActivity : ComponentActivity() {
    protected open fun createScheduler() = com.lm3labs.hermesbridge.data.SyncScheduler(applicationContext)
    protected open fun createStore() = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(applicationContext)
    protected open suspend fun stopOwnedTunnel() { EmbeddedTunnelController.get(this).stop() }
    protected open fun generatePrivateKey(): String = KeyPair().privateKey.toBase64()
    private val store by lazy { createStore() }
    private val retained: VpnDraft by viewModels()
    private lateinit var feedback: TextView
    private lateinit var copy: MaterialButton
    private lateinit var preview: TextView
    private var keyJob: Job? = null
    private var keyOperation = 0L
    private var publicKey: String? = null
    private var saving = false
    private var uiOperation = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_vpn_editor)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            findViewById<android.view.View>(R.id.vpn_editor_root).importantForContentCapture =
                android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        val toolbar = findViewById<MaterialToolbar>(R.id.vpn_editor_toolbar)
        toolbar.setNavigationOnClickListener { leaveEditor() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leaveEditor()
        })
        applyVpnInsets(findViewById(R.id.vpn_editor_root), toolbar, findViewById(R.id.vpn_editor_scroll))
        feedback = findViewById(R.id.vpn_editor_feedback)
        copy = findViewById(R.id.vpn_copy_public_button)
        preview = findViewById(R.id.vpn_public_preview)
        val privateKey = input(VpnField.PRIVATE_KEY)
        privateKey.doAfterTextChanged { derivePublicKey(it.toString()) }
        findViewById<MaterialButton>(R.id.vpn_generate_button).setOnClickListener {
            keyJob?.cancel()
            val operation = ++keyOperation
            keyJob = lifecycleScope.launch {
                val generated = withContext(Dispatchers.Default) {
                    try { generatePrivateKey() } catch (_: Exception) { null }
                }
                if (operation == keyOperation) {
                    if (generated == null) feedback.setText(R.string.vpn_key_failed)
                    else privateKey.setText(generated)
                }
            }
        }
        copy.setOnClickListener {
            publicKey?.let { key ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.vpn_public_key), key))
                feedback.setText(R.string.vpn_public_copied)
            }
        }
        retained.values?.forEach { (field, value) -> input(field).setText(value) }
        VpnField.entries.forEach { field -> input(field).doAfterTextChanged {
            retained.values = VpnField.entries.associateWith { input(it).text.toString() }
        } }
        for (field in listOf(VpnField.PRIVATE_KEY, VpnField.PRESHARED_KEY)) {
            findViewById<TextInputLayout>(field.layoutId).endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        if (retained.values == null && intent.getBooleanExtra("edit", false)) lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { store.load() }
            if (saved != null && retained.values == null) {
                retained.load(saved)
                val values = retained.values!!
                values.forEach { (field, value) -> input(field).setText(value) }
            }
        }
        findViewById<MaterialButton>(R.id.vpn_save_button).setOnClickListener { save() }
    }

    private fun leaveEditor() {
        if (retained.values.orEmpty().any { (field, value) -> value != retained.original[field].orEmpty() }) {
            MaterialAlertDialogBuilder(this).setTitle("Discard changes?")
                .setMessage("The saved VPN will not change.")
                .setNegativeButton("Keep editing", null)
                .setPositiveButton("Discard") { _, _ -> finish() }.show()
        } else finish()
    }

    private fun save(confirmed: Boolean = false, checked: Boolean = false, acceptedToken: Long? = null, acceptedDraft: ManualVpnConfig? = null) {
        if (saving) return
        keyJob?.cancel()
        ++keyOperation
        val token = acceptedToken ?: store.beginMutation()
        val draft = acceptedDraft ?: ManualVpnConfig(VpnField.entries.associateWith { input(it).text.toString() })
        if (!confirmed && !checked) {
            setSaving(true)
            lifecycleScope.launch {
                val active = try { withContext(Dispatchers.IO) {
                    draft.validate().config != null && createScheduler().hasActiveWork()
                } } catch (_: Exception) {
                    setSaving(false); feedback.setText(R.string.vpn_manual_failed); return@launch
                }
                setSaving(false)
                if (active) MaterialAlertDialogBuilder(this@ManualVpnActivity).setTitle("Cancel active work and save?")
                    .setMessage("Wait for Bridge to stop before replacing the saved VPN.")
                    .setNegativeButton("Keep editing", null)
                    .setPositiveButton("Cancel work and save") { _, _ -> save(true, true) }.show()
                else save(false, true, token, draft)
            }
            return
        }
        val operation = ++uiOperation
        setSaving(true)
        feedback.setText(R.string.vpn_working)
        VpnField.entries.forEach { findViewById<TextInputLayout>(it.layoutId).error = null }
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val validation = withContext(Dispatchers.Default) { draft.validate() }
            val config = validation.config
            if (config == null) {
                if (operation == uiOperation) {
                    setSaving(false)
                    validation.errors.forEach { findViewById<TextInputLayout>(it.layoutId).error = getString(it.errorId) }
                    feedback.setText(R.string.vpn_manual_invalid)
                    validation.errors.firstOrNull()?.let { input(it).requestFocus() }
                }
                return@launch
            }
            val saved = withContext(Dispatchers.IO + NonCancellable) {
                try {
                    createScheduler().mutateConfiguration("save_vpn", confirmed) {
                        bridgeVpnGate.runExclusive {
                            if (!store.isCurrentMutation(token)) return@runExclusive false
                            stopOwnedTunnel()
                            config.toWgQuickString().byteInputStream().use { store.importConfig(it, token) }
                        }
                    }
                } catch (_: Exception) { false }
            }
            if (operation == uiOperation) {
                setSaving(false)
                feedback.setText(when {
                    !store.isCurrentMutation(token) -> R.string.vpn_manual_superseded
                    saved -> R.string.vpn_manual_saved
                    else -> R.string.vpn_manual_failed
                })
                if (saved && store.isCurrentMutation(token)) {
                    retained.original = retained.values.orEmpty()
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }
    }

    private fun setSaving(value: Boolean) {
        saving = value
        copy.isEnabled = !value && publicKey != null
        VpnField.entries.forEach { input(it).isEnabled = !value }
        findViewById<MaterialButton>(R.id.vpn_save_button).isEnabled = !value
        findViewById<MaterialButton>(R.id.vpn_generate_button).isEnabled = !value
        // Save cancels pending key work; resume derivation for the retained draft.
        if (!value && publicKey == null) derivePublicKey(input(VpnField.PRIVATE_KEY).text.toString())
    }

    private fun input(field: VpnField): TextInputEditText = findViewById(field.inputId)

    private fun derivePublicKey(value: String) {
        keyJob?.cancel()
        val operation = ++keyOperation
        publicKey = null
        copy.isEnabled = false
        preview.setText(R.string.vpn_public_key_empty)
        keyJob = lifecycleScope.launch {
            val derived = withContext(Dispatchers.Default) {
                try { KeyPair(Key.fromBase64(value.trim())).publicKey.toBase64() } catch (_: Exception) { null }
            }
            if (operation == keyOperation && derived != null) {
                publicKey = derived
                preview.text = derived
                copy.isEnabled = true
            }
        }
    }
}
