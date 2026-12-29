package com.lm3labs.hermesbridge.conversations

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.conversations.alerts.ClientsAlerts
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.TokenProtector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject

class WorkspaceActivity : ChatActivity() {
    private lateinit var container: FrameLayout
    private val documents = NativeDocuments(this)
    private val pending = ArrayDeque<Intent>()
    private var home: NativeWorkspace? = null
    internal var loginProtector: TokenProtector = AndroidKeystoreTokenProtector("hermes_conversations_login_v1")
    private val server by lazy { WorkspaceCredentials(getSharedPreferences("hermes_server", MODE_PRIVATE), loginProtector) }
    internal val trust by lazy { ClientsTrust(applicationContext) }
    private var trustDialog: AlertDialog? = null
    private var setup: NativeConnections? = null
    private var connecting: Job? = null
    internal var clientFactory: (String, String) -> NativeApi = { url, token ->
        NativeClient(url, token, trust = trust) { api -> lifecycleScope.launch { certificateChanged(api) } }
    }
    private var blocked = false
    private var asking = false
    private var rationale: AlertDialog? = null
    private var consent: (() -> Unit)? = null
    override val requestingPermission get() = asking
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asking = false
        if (!granted) consent = null else grantAudio()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        container = FrameLayout(this).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            isSaveFromParentEnabled = false
            setBackgroundColor(getColor(R.color.surface))
        }
        setContentView(container)
        onBackPressedDispatcher.addCallback(this) {
            when {
                !active -> moveTaskToBack(true)
                connecting?.isActive == true || setup?.editing == true -> cancelConnect()
                setup != null && home != null -> returnToWorkspace()
                home?.back() != true -> moveTaskToBack(true)
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val pad = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or
                WindowInsetsCompat.Type.displayCutout())
            view.setPadding(pad.left, pad.top, pad.right, pad.bottom)
            WindowInsetsCompat.CONSUMED
        }
        if (state == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) pending.add(intent)
        intent = Intent()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (pending.size < 8) pending.add(intent)
        deliver()
    }

    override fun onUnlocked() {
        if (home == null && setup == null) {
            connections()
            if (!blocked && server.hasCredential) connect(null)
        }
        if (blocked) {
            setup?.idle(getString(R.string.trust_changed))
            blocked = false
        }
        home?.resume()
        documents.resume()
        grantAudio()
        deliver()
    }

    internal fun connections(editing: Boolean = false) {
        if (!active || connecting?.isActive == true) return
        val workspace = home
        container.removeAllViews()
        setup = NativeConnections(
            this, workspace?.api?.origin ?: server.address,
            workspace?.connectionStatus, editing, ::connect, ::cancelConnect,
        ).also { container.addView(it.view) }
    }

    internal fun updateConnectionStatus(status: CharSequence) {
        setup?.connectionStatus?.text = status
    }

    internal fun returnToWorkspace() {
        val workspace = home ?: return
        if (!active) return
        setup = null
        container.removeAllViews()
        container.addView(workspace.view)
        deliver()
    }

    private fun cancelConnect() {
        if (connecting?.isActive == true) {
            connecting?.cancel()
            setup?.idle()
        } else if (setup?.editing == true) connections()
    }

    private fun connect(origin: String, token: String) = connect(WorkspaceCredentials.Login(origin, token))

    private fun connect(input: WorkspaceCredentials.Login?) {
        if (!active || connecting?.isActive == true) return
        val form = setup ?: return
        form.busy()
        connecting = lifecycleScope.launch {
            val restoring = input == null
            val login = input ?: try {
                server.read()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                form.idle(getString(R.string.connections_unavailable))
                return@launch
            }
            if (!active) {
                form.idle()
                return@launch
            }
            val origin = login.origin
            val token = login.token
            val previousAddress = server.address
            var client: NativeApi? = null
            val workspace = try {
                val api = clientFactory(origin, token)
                client = api
                val hello = api.get("/hello")
                ensureActive()
                require(hello.getInt("version") == 1 && !hello.isNull("identity") && hello.getString("identity").isNotBlank())
                if (!restoring && !server.save(api.origin, token) && active) toast(R.string.connections_not_saved)
                NativeWorkspace(this@WorkspaceActivity, api, hello, token, documents)
            } catch (error: Exception) {
                client?.close()
                if (error is CancellationException) throw error
                ensureActive()
                when {
                    error is CertificateChanged || (restoring && error is TrustOffer) -> {
                        if (restoring || client?.origin == previousAddress) server.clear()
                        form.idle(getString(R.string.trust_changed))
                    }
                    error is TrustOffer -> if (active) verify(form, origin, token, error) else form.idle()
                    else -> {
                        if (restoring && error is NativeFailure && error.status in setOf(401, 403)) server.clear()
                        form.idle((error as? NativeFailure)?.message ?: getString(R.string.chat_connect_failed))
                    }
                }
                return@launch
            }
            val previous = home
            if (previous != null) clearSession()
            if (previousAddress?.let { it != workspace.api.origin } == true ||
                (previous != null && previous.account != workspace.account)) {
                stopAlerts()
            }
            home = workspace
            setup = null
            container.removeAllViews()
            container.addView(workspace.view)
            workspace.list()
            if (active) {
                workspace.resume()
                deliver()
            }
        }
    }

    private fun verify(form: NativeConnections, origin: String, token: String, offer: TrustOffer) {
        trustDialog = AlertDialog.Builder(this).setTitle(R.string.trust_title)
            .setMessage(getString(R.string.trust_offer, offer.server, offer.fingerprint))
            .setNegativeButton(android.R.string.cancel) { _, _ -> form.idle() }
            .setOnCancelListener { form.idle() }
            .setOnDismissListener { if (trustDialog === it) trustDialog = null }
            .setPositiveButton(R.string.trust_connect) { dialog, _ ->
                if (active && trustDialog === dialog && setup === form && trust.saved.none { it.server == offer.server }) {
                    trust.accept(offer)
                    form.showTrust()
                    connect(origin, token)
                } else form.idle()
            }.show()
    }

    internal fun certificateChanged(api: NativeApi) {
        if (home?.api !== api) return
        trustDialog?.cancel()
        trustDialog = null
        disconnect()
        if (active) setup?.idle(getString(R.string.trust_changed)) else blocked = true
    }

    internal fun revoke(server: String) {
        if (!active || connecting?.isActive == true) return
        trust.revoke(server)
        stopAlerts()
        disconnect()
    }

    internal fun forgetServer() {
        if (!active) return
        trust.clear()
        stopAlerts()
        disconnect(forgetAddress = true)
    }

    private fun stopAlerts() {
        ClientsAlerts.configure(this, JSONObject().put("enabled", false).toString())
    }

    internal fun disconnect(forgetAddress: Boolean = false) {
        connecting?.cancel()
        server.clear(forgetAddress)
        clearSession()
        setup = null
        container.removeAllViews()
        connections()
    }

    private fun clearSession() {
        pending.clear()
        denyAudio()
        documents.clear()
        home?.close()
        home = null
    }

    internal fun receiver() {
        if (active) startActivity(Intent(this, com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java))
    }

    internal fun vpn() {
        if (active) startActivity(Intent(this, com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java))
    }

    internal fun archive() {
        if (active) startActivity(Intent(this, MainActivity::class.java))
    }

    // Only the private activity consumes shortcut and notification actions.
    private fun deliver() {
        val workspace = home ?: return
        if (!active || setup != null) return
        while (pending.isNotEmpty()) {
            val input = pending.removeFirst()
            input.getStringExtra(PRIVATE_ACTION)?.let { raw ->
                val event = runCatching { JSONObject(raw) }.getOrNull() ?: return@let
                when (event.optString("type")) {
                    "open" -> workspace.open(event.getString("session"))
                    "new" -> workspace.open(null)
                    "activity" -> workspace.activityCentre()
                    "quickVoice" -> { workspace.open(null); workspace.editor?.voice() }
                }
            }
            input.getStringExtra("session")?.let { workspace.open(it) }
            val clip = input.clipData
            val text = input.getStringExtra(Intent.EXTRA_TEXT)
            if (text != null || clip != null) {
                AlertDialog.Builder(this).setMessage(R.string.workspace_stage)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.workspace_continue) { _, _ ->
                        if (active && home === workspace) {
                            if (workspace.editor == null) workspace.open(null)
                            if (text != null) workspace.draft(text)
                            if (clip != null) workspace.editor?.stage(List(clip.itemCount) { clip.getItemAt(it).uri!! })
                        }
                    }.show()
            }
        }
    }

    internal fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    internal fun requestAudio(allowed: () -> Unit) {
        if (!active || consent != null || asking) return
        val owner = home?.editor ?: return
        consent = { if (home?.editor === owner) allowed() }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return grantAudio()
        rationale = AlertDialog.Builder(this).setMessage(R.string.workspace_voice_rationale)
            .setNegativeButton(android.R.string.cancel) { _, _ -> denyAudio() }
            .setOnCancelListener { denyAudio() }
            .setPositiveButton(R.string.workspace_continue) { _, _ ->
                rationale = null
                asking = true
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }.show()
    }

    private fun grantAudio() {
        if (!active || asking || rationale != null) return
        val callback = consent ?: return
        consent = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) callback()
    }

    private fun denyAudio() {
        rationale?.dismiss()
        rationale = null
        consent = null
    }

    override fun onPause() {
        trustDialog?.cancel()
        trustDialog = null
        if (!asking) denyAudio()
        home?.pause(awaitingMicrophone = asking)
        super.onPause()
    }

    override fun onStop() {
        // A permission sheet only pauses the activity. Leaving it cancels the pending recording.
        denyAudio()
        if (asking) home?.editor?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        denyAudio()
        connecting?.cancel()
        home?.close()
        documents.clear()
        super.onDestroy()
    }
}