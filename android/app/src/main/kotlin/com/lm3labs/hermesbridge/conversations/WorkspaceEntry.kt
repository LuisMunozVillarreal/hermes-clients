package com.lm3labs.hermesbridge.conversations

import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R
import org.json.JSONObject

internal const val PRIVATE_ACTION = "clients_action"
internal const val MAX_FILES = 8

internal fun Context.hasDocumentGrant(uri: Uri, mode: Int): Boolean {
    val provider = uri.authority?.substringAfterLast('@')?.lowercase() ?: return false
    // Even explicit grants must not turn the archive's providers into chat attachments.
    if (provider in setOf("sms", "mms", "mms-sms", "call_log", "contacts", "com.android.contacts")) return false
    return uri.scheme == "content" && provider.isNotEmpty() &&
        checkUriPermission(uri, Process.myPid(), Process.myUid(), mode) == PackageManager.PERMISSION_GRANTED
}

internal fun Context.workspaceIntent() = Intent(this, WorkspaceActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

private fun Context.workspace() = workspaceIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

// Keep the launcher public and the workspace private. Never forward the caller's intent.
class WorkspaceLauncher : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        installWorkspaceShortcuts(this)
        if (getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true) {
            startActivity(workspaceIntent())
        } else {
            Toast.makeText(this, R.string.workspace_setup_lock, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }
}

// Never relay the received Intent, its flags, private extras, nested Intents or ClipData.
class WorkspaceIntake : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        try {
            val target = workspace()
            when (intent.action) {
                Intent.ACTION_VIEW -> target.putExtra("session", requireNotNull(WorkspacePolicy.session(
                    intent.dataString.orEmpty(), BuildConfig.WORKSPACE_SCHEME)))
                Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> stage(target)
                else -> return
            }
            startActivity(target)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.workspace_share_error, Toast.LENGTH_SHORT).show()
        } finally { finish() }
    }

    private fun stage(target: Intent) {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(65536)
        if (!text.isNullOrBlank()) target.putExtra(Intent.EXTRA_TEXT, text)
        val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        val clip = intent.clipData
        val files = streams.ifEmpty {
            List(minOf(clip?.itemCount ?: 0, MAX_FILES + 1)) { clip!!.getItemAt(it).uri }.filterNotNull()
        }.distinct()
        require(files.size <= MAX_FILES)
        // Explicit temporary grants only. Ambient calls, contacts and SMS permissions are not grants.
        if (files.isNotEmpty() && intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
            files.all { hasDocumentGrant(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }) {
            target.clipData = ClipData.newRawUri(null, files.first()).apply {
                files.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        require(!text.isNullOrBlank() || target.clipData != null)
    }
}

internal fun Context.workspaceAction(type: String, session: String? = null) = workspace()
    .setAction("$packageName.workspace.$type")
    .putExtra(PRIVATE_ACTION, JSONObject().put("type", type).put("session", session).toString())

internal fun installWorkspaceShortcuts(context: Context) {
    val shortcuts = context.getSystemService(ShortcutManager::class.java) ?: return
    // Launchers start these as the publisher. No exported microphone command is needed.
    runCatching {
        if (shortcuts.isRateLimitingActive) return
        val actions = mapOf("new" to R.string.chat_new, "quickVoice" to R.string.workspace_quick,
            "activity" to R.string.workspace_activity)
        if (shortcuts.dynamicShortcuts.map { it.id }.toSet() == actions.keys) return
        shortcuts.addDynamicShortcuts(actions.map { (type, label) ->
            ShortcutInfo.Builder(context, type).setShortLabel(context.getString(label))
                .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(context.workspaceAction(type)).build()
        })
    }
}

class WorkspaceTile : TileService() {
    internal companion object { var connected = false }

    override fun onStartListening() {
        super.onStartListening()
        if (Build.VERSION.SDK_INT >= 29) qsTile?.apply {
            // Do not publish private counts or conversation content on the lock screen.
            subtitle = if (connected) getString(R.string.workspace_connected) else null
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val open = workspaceAction("quickVoice")
        TileServiceCompat.startActivityAndCollapse(this,
            PendingIntentActivityWrapper(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT, false))
    }
}
