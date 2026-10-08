package com.lm3labs.hermesbridge.vpn

import android.Manifest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EmbeddedVpnSettingsActivity : ComponentActivity() {
    private val store by lazy { EmbeddedConfigStore(applicationContext) }
    private lateinit var feedback: TextView
    private var consentMutation: Long? = null
    private var uiOperation = 0L

    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshStatus()
    }
    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) mutate { token ->
            EmbeddedTunnelController.get(this).stop()
            val saved = try { contentResolver.openInputStream(uri)?.use { store.importConfig(it, token) } == true }
                catch (_: Exception) { false }
            if (saved) R.string.vpn_imported else R.string.vpn_import_failed
        }
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        feedback.setText(if (EmbeddedVpnLifecycle.notificationsEnabled(this)) R.string.vpn_disabled else R.string.vpn_need_notifications)
    }
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val token = consentMutation
        consentMutation = null
        if (result.resultCode == RESULT_OK && token != null) finishConsent(token)
        else feedback.setText(R.string.vpn_denied)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_vpn_settings)
        val toolbar = findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.vpn_toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        applyVpnInsets(findViewById(R.id.vpn_root), toolbar, findViewById(R.id.vpn_scroll))
        findViewById<MaterialButton>(R.id.vpn_create_button).setOnClickListener {
            consentMutation = null
            ++uiOperation
            editor.launch(android.content.Intent(this, ManualVpnActivity::class.java))
        }
        feedback = findViewById(R.id.vpn_feedback)
        fun button(id: Int, action: () -> Unit) {
            findViewById<MaterialButton>(id).setOnClickListener { action() }
        }
        button(R.id.vpn_notices_button) {
            val body = TextView(this).apply {
                text = assets.open("wireguard-notices.txt").bufferedReader().use { it.readText() }
                val horizontal = (24 * resources.displayMetrics.density).toInt()
                val vertical = (16 * resources.displayMetrics.density).toInt()
                setPadding(horizontal, vertical, horizontal, vertical)
            }
            MaterialAlertDialogBuilder(this).setTitle(R.string.vpn_notices)
                .setView(ScrollView(this).apply { addView(body) })
                .setPositiveButton(android.R.string.ok, null).show()
        }
        button(R.id.vpn_import_button) { importFile.launch("*/*") }
        button(R.id.vpn_notifications_button) {
            if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            else feedback.setText(R.string.vpn_need_notifications)
        }
        button(R.id.vpn_enable_button) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.vpn_consent_title).setMessage(R.string.vpn_consent_body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.vpn_continue) { _, _ -> requestConsent() }.show()
        }
        button(R.id.vpn_disable_button) { mutate { token ->
            val saved = store.setEnabled(false, token)
            EmbeddedTunnelController.get(this).stop()
            if (saved) R.string.vpn_disabled else R.string.vpn_unavailable
        } }
        button(R.id.vpn_forget_button) { mutate { token ->
            val saved = store.clear(token)
            EmbeddedTunnelController.get(this).stop()
            if (saved) R.string.vpn_forgotten else R.string.vpn_unavailable
        } }
        refreshStatus()
    }

    private fun refreshStatus() {
        val operation = ++uiOperation
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                bridgeVpnGate.runExclusive {
                    if (store.load() == null) R.string.vpn_unavailable
                    else if (store.isEnabled()) R.string.vpn_ready else R.string.vpn_disabled
                }
            }
            if (operation == uiOperation) feedback.setText(message)
        }
    }

    private fun requestConsent() {
        if (Build.VERSION.SDK_INT < 30) { feedback.setText(R.string.vpn_requires_android10); return }
        val token = store.beginMutation()
        val operation = ++uiOperation
        lifecycleScope.launch {
            val configured = withContext(Dispatchers.IO) { store.load() != null }
            if (operation != uiOperation) return@launch
            if (!configured) { feedback.setText(R.string.vpn_unavailable); return@launch }
            if (!EmbeddedVpnLifecycle.notificationsEnabled(this@EmbeddedVpnSettingsActivity)) {
                feedback.setText(R.string.vpn_need_notifications); return@launch
            }
            // This is the sole prepare() call. It is not a read-only permission query.
            // Only run after the user's explicit confirmation and a fresh all-network check.
            if (!EmbeddedVpnLifecycle.noVpnVisible(this@EmbeddedVpnSettingsActivity)) {
                feedback.setText(R.string.vpn_conflict); return@launch
            }
            try {
                val intent = VpnService.prepare(this@EmbeddedVpnSettingsActivity)
                if (intent == null) finishConsent(token)
                else { consentMutation = token; consent.launch(intent) }
            } catch (_: Exception) { feedback.setText(R.string.vpn_denied) }
        }
    }

    private fun finishConsent(token: Long) {
        val operation = ++uiOperation
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val message = withContext(Dispatchers.IO + NonCancellable) {
                bridgeVpnGate.runExclusive {
                    if (!EmbeddedVpnLifecycle.noVpnVisible(this@EmbeddedVpnSettingsActivity)) R.string.vpn_conflict
                    else if (store.setEnabled(true, token)) R.string.vpn_ready else R.string.vpn_unavailable
                }
            }
            if (operation == uiOperation) feedback.setText(message)
        }
    }

    private fun mutate(action: suspend (Long) -> Int) {
        val token = store.beginMutation() // Acceptance order, before IO dispatch or cancellation.
        val operation = ++uiOperation
        consentMutation = null
        feedback.setText(R.string.vpn_working)
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val message = withContext(Dispatchers.IO + NonCancellable) {
                bridgeVpnGate.runExclusive { action(token) }
            }
            if (operation == uiOperation) feedback.setText(message)
        }
    }
}
