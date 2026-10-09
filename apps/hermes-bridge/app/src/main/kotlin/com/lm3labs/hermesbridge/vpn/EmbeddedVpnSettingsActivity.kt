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
    private var hasSaved = false

    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        refreshStatus()
        if (result.resultCode == RESULT_OK) requestConsent()
    }
    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) lifecycleScope.launch {
            val config = withContext(Dispatchers.IO) {
                try { contentResolver.openInputStream(uri)?.use { store.validateImport(it) } } catch (_: Exception) { null }
            }
            if (config == null) { feedback.setText(R.string.vpn_import_failed); return@launch }
            MaterialAlertDialogBuilder(this@EmbeddedVpnSettingsActivity).setTitle("Save imported VPN?")
                .setMessage("Replace the saved tunnel. Any active Bridge operation will be cancelled first.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Save") { _, _ -> mutate { token ->
                    // validateImport adds our application allowlist. Reparse the original input contract.
                    val plain = com.wireguard.config.Interface.Builder().addAddresses(config.`interface`.addresses)
                        .addDnsServers(config.`interface`.dnsServers).addDnsSearchDomains(config.`interface`.dnsSearchDomains)
                        .setKeyPair(config.`interface`.keyPair).apply {
                            config.`interface`.mtu.ifPresent { setMtu(it) }
                            config.`interface`.listenPort.ifPresent { setListenPort(it) }
                        }.build()
                    val text = com.wireguard.config.Config.Builder().setInterface(plain).addPeers(config.peers).build().toWgQuickString()
                    if (store.importConfig(text.byteInputStream(), token)) R.string.vpn_imported else R.string.vpn_import_failed
                } }.show()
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
            editor.launch(android.content.Intent(this, ManualVpnActivity::class.java).putExtra("edit", hasSaved))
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
        findViewById<MaterialButton>(R.id.vpn_enable_button).text = "Grant VPN permission"
        button(R.id.vpn_forget_button) {
            MaterialAlertDialogBuilder(this).setTitle("Delete saved VPN?")
                .setMessage("Cancel active Bridge work first. Receiver credentials and other apps' VPNs will not change.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Delete") { _, _ -> mutate { token ->
                    if (store.clear(token)) R.string.vpn_forgotten else R.string.vpn_unavailable
                } }.show()
        }
        refreshStatus()
    }

    private fun refreshStatus() = refreshStatus(null)
    private fun refreshStatus(feedbackOverride: Int?) {
        val operation = ++uiOperation
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                bridgeVpnGate.runExclusive {
                    if (store.load() == null) R.string.vpn_unavailable
                    else if (store.isEnabled()) R.string.vpn_ready else R.string.vpn_disabled
                }
            }
            val config = withContext(Dispatchers.IO) { store.load() }
            if (operation == uiOperation) {
                hasSaved = config != null
                feedback.setText(feedbackOverride ?: message)
                findViewById<MaterialButton>(R.id.vpn_create_button).text = if(hasSaved) "Edit" else getString(R.string.vpn_create)
                findViewById<TextView>(R.id.vpn_saved_values).text = if(config == null) "No saved VPN" else
                    "Addresses: ${config.`interface`.addresses.joinToString()}\nPublic key: ${config.`interface`.keyPair.publicKey.toBase64()}\nPrivate key: ••••••••\nPeer: ${config.peers.single().publicKey.toBase64()}\nEndpoint: ${config.peers.single().endpoint.orElse(null)}\nAllowed IPs: ${config.peers.single().allowedIps.joinToString()}\nPreshared key: ${if(config.peers.single().preSharedKey.isPresent) "••••••••" else "Not set"}"
                findViewById<MaterialButton>(R.id.vpn_forget_button).isEnabled = hasSaved
            }
        }
    }

    private fun requestConsent() {
        if (Build.VERSION.SDK_INT < 30) { feedback.setText(R.string.vpn_requires_android10); return }
        val token = store.beginMutation()
        val operation = ++uiOperation
        lifecycleScope.launch {
            val configured = withContext(Dispatchers.IO) { bridgeVpnGate.runExclusive { store.load() != null } }
            if (operation != uiOperation) return@launch
            if (!configured) { feedback.setText(R.string.vpn_unavailable); return@launch }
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
                try {
                    SyncScheduler(applicationContext).mutateConfiguration("save_vpn", true) {
                        bridgeVpnGate.runExclusive {
                            try { EmbeddedTunnelController.get(this@EmbeddedVpnSettingsActivity).stop() }
                            catch (_: Exception) { throw com.lm3labs.hermesbridge.archive.ArchiveFailure(com.lm3labs.hermesbridge.archive.ArchiveError.VPN_STOP) }
                            action(token)
                        }
                    }
                } catch (e: com.lm3labs.hermesbridge.archive.ArchiveFailure) {
                    if (e.reason == com.lm3labs.hermesbridge.archive.ArchiveError.VPN_STOP) R.string.vpn_stop_failed else R.string.vpn_unavailable
                } catch (_: Exception) { R.string.vpn_unavailable }
            }
            if (operation == uiOperation) {
                feedback.setText(message)
                refreshStatus(message)
                if(message == R.string.vpn_imported) requestConsent()
            }
        }
    }
}
