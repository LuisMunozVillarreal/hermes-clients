package com.lm3labs.hermesbridge.conversations.alerts

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.widget.Toast
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.conversations.ChatActivity
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.*

private const val STORE = "bridge_conversation_alerts_v1"
private const val CONSENT = "bridge.alerts.consent"
internal fun Context.alertPrefs() = getSharedPreferences(STORE, Context.MODE_PRIVATE)
private fun Context.message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
private fun Intent.token() = runCatching { UUID.fromString(data?.schemeSpecificPart) }.getOrNull()
private fun Context.unlocked() = getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

/** Called by the visible, trusted workspace on explicit opt-in or opt-out only. */
object ClientsAlerts {
    internal val main = Handler(Looper.getMainLooper())
    internal var service: AlertService? = null
    private val storage = Executors.newSingleThreadExecutor()
    private var pending: JsonObject? = null
    private var completion: ((Boolean) -> Unit)? = null
    internal val readers = AlertReaders()
    internal val observers = mutableSetOf<() -> Unit>()
    internal var epoch = UUID.randomUUID()
        private set

    internal fun enabled(identity: String) = service?.enabledFor(identity) == true

    // Main thread only. A start request is not proof of consent or a running listener.
    internal fun changed(enabled: Boolean) {
        val result = completion
        completion = null
        result?.invoke(enabled)
        observers.forEach { it() }
    }

    fun configure(context: Context, json: String, result: (Boolean) -> Unit = {}) {
        main.post {
            val app = context.applicationContext
            val settings = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()
            val enabled = settings?.get("enabled") == JsonPrimitive(true)
            if (enabled && service?.matches(settings) == true && AlertNotices(app).permitted()) {
                result(true)
                return@post
            }
            val ticket = UUID.randomUUID()
            epoch = ticket
            pending = null
            service?.shutdown()
            if (completion != null) changed(false) // Superseded prompt or pending start.
            app.stopService(Intent(app, AlertService::class.java))
            storage.execute {
                if (!app.alertPrefs().edit().clear().commit()) main.post { app.message(R.string.alerts_error) }
            }
            AlertNotices(app).clear()
            TaskWidget.update(app, null, R.string.alerts_off)
            if (!enabled) {
                result(false)
                return@post
            }
            if (runCatching { AlertConfig(settings) }.isFailure) {
                result(false)
                app.message(R.string.alerts_error)
                return@post
            }
            pending = settings
            completion = result
            if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                val intent = Intent(context, AlertDialogActivity::class.java).setAction(CONSENT)
                    .setData(android.net.Uri.parse("hermesclients-alert:$ticket"))
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }.onFailure { consent(app, ticket, false) }
            } else consent(app, ticket, true)
        }
    }

    internal fun consent(app: Context, ticket: UUID, granted: Boolean) {
        if (ticket != epoch) return
        val settings = pending ?: return
        pending = null
        if (!granted || !AlertNotices(app).permitted()) {
            changed(false)
            return app.message(R.string.alerts_disabled)
        }
        storage.execute {
            val saved = runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                val encrypted = cipher.iv + cipher.doFinal(settings.toString().toByteArray())
                app.alertPrefs().edit().putString("box", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()
            }.getOrDefault(false)
            main.post {
                if (ticket != epoch) return@post
                if (!saved || runCatching {
                        app.startForegroundService(Intent(app, AlertService::class.java).putExtra("epoch", ticket.toString()))
                    }.getOrNull() == null) {
                    app.message(R.string.alerts_error)
                    configure(app, "{}")
                }
            }
        }
    }

    internal fun load(context: Context, callback: (JsonObject?) -> Unit) {
        storage.execute {
            val settings = runCatching {
                val box = Base64.decode(requireNotNull(context.alertPrefs().getString("box", null)), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, box, 0, 12))
                Json.parseToJsonElement(cipher.doFinal(box, 12, box.size - 12).decodeToString()).jsonObject
            }.getOrNull()
            main.post { callback(settings) }
        }
    }

    // Access and first creation are serialized by the private storage executor.
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(STORE, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(STORE, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }
}

class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.token() ?: return
        val service = ClientsAlerts.service ?: return
        when (intent.action) {
            STOP -> if (token == service.stopToken) ClientsAlerts.configure(context, "{}")
            REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY)?.toString()
                if (context.unlocked() && !text.isNullOrBlank() && text.length <= 65536) {
                    service.respond(token, text, null)
                } else service.failed(token)
            }
        }
    }
}

/** The notification holds only an opaque reference. Resolve it after local authentication. */
class ApprovalReviewActivity : ChatActivity() {
    private var dialog: AlertDialog? = null
    override val unlockReason get() = R.string.alerts_review

    override fun onUnlocked() {
        if (intent.action != REVIEW || !unlocked()) return finish()
        val token = intent.token() ?: return finish()
        val task = ClientsAlerts.service?.review(token) ?: return finish()
        fun decide(allow: Boolean) {
            if (active && unlocked()) ClientsAlerts.service?.respond(token, null, allow)
            finish()
        }
        val prompt = AlertDialog.Builder(this).setTitle(R.string.alerts_review).setMessage(task.text)
            .setOnCancelListener { finish() }
            .setNeutralButton(android.R.string.cancel) { _, _ -> finish() }
        if ("once" in task.decisions) prompt.setPositiveButton(R.string.alerts_allow) { _, _ -> decide(true) }
        if ("deny" in task.decisions) prompt.setNegativeButton(R.string.alerts_deny) { _, _ -> decide(false) }
        dialog = prompt.show().apply {
            getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
            getButton(AlertDialog.BUTTON_NEGATIVE)?.filterTouchesWhenObscured = true
        }
    }

    override fun onPause() {
        dialog?.dismiss() // A dialog has its own window, outside the activity content gate.
        dialog = null
        super.onPause()
    }
}

class AlertDialogActivity : Activity() {
    private var dialog: AlertDialog? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val token = intent.token() ?: return finish()
        if (intent.action != CONSENT || token != ClientsAlerts.epoch || Build.VERSION.SDK_INT < 33) return finish()
        if (state?.getBoolean("asking") == true) return
        fun cancel() {
            ClientsAlerts.consent(applicationContext, token, false)
            finish()
        }
        dialog = AlertDialog.Builder(this).setOnCancelListener { cancel() }
            .setTitle(R.string.alerts_connection).setMessage(R.string.alerts_permissions)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                asking = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }.setNegativeButton(android.R.string.cancel) { _, _ -> cancel() }
            .show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
                getButton(AlertDialog.BUTTON_NEGATIVE)?.filterTouchesWhenObscured = true
            }
    }

    private var asking = false
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("asking", asking)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code != 1 || intent.action != CONSENT) return
        intent.token()?.let { ClientsAlerts.consent(applicationContext, it, grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) }
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && intent.action == CONSENT) {
            intent.token()?.let { ClientsAlerts.consent(applicationContext, it, false) }
        }
        dialog?.dismiss()
        super.onDestroy()
    }
}
