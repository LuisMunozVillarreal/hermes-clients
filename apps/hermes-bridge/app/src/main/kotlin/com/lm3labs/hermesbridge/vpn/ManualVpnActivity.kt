package com.lm3labs.hermesbridge.vpn

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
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
    protected open fun createStore() = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(applicationContext)
    protected open suspend fun stopOwnedTunnel() { EmbeddedTunnelController.get(this).stop() }
    protected open fun generatePrivateKey(): String = KeyPair().privateKey.toBase64()
    private val store by lazy { createStore() }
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
        toolbar.setNavigationOnClickListener { finish() }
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
        findViewById<MaterialButton>(R.id.vpn_save_button).setOnClickListener { save() }
    }

    private fun save() {
        if (saving) return
        keyJob?.cancel()
        ++keyOperation
        // Allocate synchronously at acceptance, before validation or IO dispatch.
        val token = store.beginMutation()
        val operation = ++uiOperation
        val draft = ManualVpnConfig(VpnField.entries.associateWith { input(it).text.toString() })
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
                bridgeVpnGate.runExclusive {
                    if (!store.isCurrentMutation(token)) return@runExclusive false
                    try {
                        stopOwnedTunnel()
                        config.toWgQuickString().byteInputStream().use { store.importConfig(it, token) }
                    } catch (_: Exception) { false }
                }
            }
            if (operation == uiOperation) {
                setSaving(false)
                feedback.setText(when {
                    !store.isCurrentMutation(token) -> R.string.vpn_manual_superseded
                    saved -> R.string.vpn_manual_saved
                    else -> R.string.vpn_manual_failed
                })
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
