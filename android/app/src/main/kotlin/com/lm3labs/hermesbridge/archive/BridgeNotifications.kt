package com.lm3labs.hermesbridge.archive

import android.app.*
import android.content.*
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.ui.ReceiverActivity
import com.lm3labs.hermesbridge.ui.PermissionsActivity
import com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity
import kotlinx.coroutines.*

/** Only allowlisted stages, counts and error categories cross the notification boundary. */
class BridgeNotifications(private val context: Context, private val attemptId: String? = null) {
    private var occurrence = java.util.UUID.randomUUID().toString()
    private var cancelIntent: PendingIntent? = null
    private val manager = context.getSystemService(NotificationManager::class.java)
    init {
        manager.createNotificationChannel(NotificationChannel("bridge_progress", "Sync progress", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("bridge_issues", "Sync problems", NotificationManager.IMPORTANCE_DEFAULT))
    }
    private fun builder(channel: String, title: String, text: String, target: Class<*>, history: Boolean = false): Notification.Builder =
        Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title).setContentText(text).setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true).setContentIntent(PendingIntent.getActivity(context, target.name.hashCode(),
                Intent(context, target).setData(android.net.Uri.Builder().scheme("bridge-destination").authority("open").appendPath(target.simpleName).appendPath(if(history) "history" else "home").build()).putExtra("history", history), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    fun progress(workId: String, stage: String, count: Int = 0, progress: RecordProgress? = null,
        preparation: RecordProgress? = null) {
        val safe = stage.takeIf { it in AttemptStore.safeStages } ?: "QUEUED"
        val cancel = PendingIntent.getBroadcast(context, 0, Intent(context, CancelBridgeOperation::class.java)
            .setData(android.net.Uri.Builder().scheme("bridge-operation").authority("cancel").appendPath(workId).appendPath(attemptId ?: occurrence).build())
            .putExtra("operation", "sync:$workId").putExtra("attempt", attemptId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        cancelIntent = cancel
        val shown = StageProgress(safe, progress, preparation, count)
        val text = syncStageLabel(safe) + (shown.label?.let { " · $it" } ?: "")
        post(PROGRESS_ID, builder("bridge_progress", "Hermes Clients sync", text, MainActivity::class.java)
            .setOngoing(true).setProgress(shown.value?.total ?: 0, shown.value?.processed ?: 0, shown.value == null)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build()).build())
    }
    fun issue(reason: ArchiveError, retrying: Boolean) {
        if (retrying && reason in setOf(ArchiveError.NETWORK, ArchiveError.RECONCILE_REQUIRED)) return
        val target = when(reason) {
            ArchiveError.AUTHENTICATION, ArchiveError.WRONG_ENVIRONMENT, ArchiveError.UNSUPPORTED -> ReceiverActivity::class.java
            ArchiveError.PROVIDER -> PermissionsActivity::class.java
            ArchiveError.VPN_CONFIG, ArchiveError.VPN_PERMISSION, ArchiveError.VPN_CONFLICT, ArchiveError.VPN_START, ArchiveError.VPN_STOP -> EmbeddedVpnSettingsActivity::class.java
            else -> MainActivity::class.java
        }
        post(ISSUE_BASE + reason.ordinal, builder("bridge_issues", "Hermes Clients needs attention", when(reason) {
            ArchiveError.AUTHENTICATION -> "Receiver authentication failed. Check the saved token."
            ArchiveError.VPN_CONFLICT -> "The current route failed. Another VPN was left unchanged."
            ArchiveError.VPN_PERMISSION -> "Open VPN settings to grant Android permission."
            ArchiveError.VPN_CONFIG -> "The private route needs a saved VPN configuration."
            ArchiveError.VPN_STOP -> "The owned connection did not finish stopping. No configuration was changed."
            ArchiveError.LOCAL_STORAGE -> "Encrypted local history is unavailable. Open History to inspect the problem."
            ArchiveError.PROVIDER -> "Phone data could not be read completely. Check permissions and History."
            else -> "Sync did not complete: "+reason.name+". Open Hermes Clients to inspect the problem."
        }, target, target == MainActivity::class.java).setAutoCancel(true).build())
    }
    private fun post(id: Int, notification: Notification) {
        try { if(manager.areNotificationsEnabled()) manager.notify(id, notification) } catch (_: SecurityException) { }
    }
    fun finish() {
        manager.cancel(PROGRESS_ID)
        cancelIntent?.cancel(); cancelIntent = null
        occurrence = java.util.UUID.randomUUID().toString()
    }
    fun resolved(reasons: Set<ArchiveError> = ArchiveError.entries.toSet() - ArchiveError.PROVIDER) {
        reasons.forEach { manager.cancel(ISSUE_BASE + it.ordinal) }
    }
    companion object { const val PROGRESS_ID = 4400; private const val ISSUE_BASE = 4500 }
}

class CancelBridgeOperation : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val operation = intent.getStringExtra("operation") ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val id = operation.takeIf { it.startsWith("sync:") }?.removePrefix("sync:")
                    ?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
                if (id != null) com.lm3labs.hermesbridge.data.SyncScheduler(context).cancelManual(id, intent.getStringExtra("attempt"))
                else BridgeOperation.shared.cancelAndAwait(operation)
            }
            catch (_: Exception) { BridgeNotifications(context).issue(ArchiveError.VPN_STOP, false) }
            finally { pending.finish() }
        }
    }
}
