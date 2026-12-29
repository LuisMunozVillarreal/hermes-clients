package com.lm3labs.hermesbridge.conversations.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.widget.RemoteViews
import com.lm3labs.hermesbridge.R
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val CONNECTION = "bridge.alerts.connection"
private const val REPLIES = "bridge.alerts.completed"
private const val REQUESTS = "bridge.alerts.requests"
internal const val STOP = "hermesclients.alerts.stop"
internal const val REPLY = "hermesclients.alerts.reply"
internal const val REVIEW = "hermesclients.alerts.review"
internal const val SERVICE_ID = 72301
internal const val NOTICE_ID = 72302

internal fun openWorkspace(context: Context, session: String? = null): PendingIntent {
    val action = buildJsonObject {
        put("type", if (session == null) "activity" else "open")
        if (session != null) put("session", session)
    }
    val intent = Intent().setClassName(context, "com.lm3labs.hermesbridge.conversations.WorkspaceActivity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .setAction("hermesclients.alerts.open.${UUID.randomUUID()}")
        .putExtra("clients_action", action.toString())
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
}

internal class AlertNotices(private val context: Context) {
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val icon = Icon.createWithResource(context, R.drawable.bridge_bell)

    init {
        fun channel(id: String, title: Int, importance: Int) =
            NotificationChannel(id, context.getString(title), importance).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        manager.createNotificationChannels(listOf(
            channel(CONNECTION, R.string.alerts_connection, NotificationManager.IMPORTANCE_LOW),
            channel(REPLIES, R.string.alerts_replies, NotificationManager.IMPORTANCE_DEFAULT),
            channel(REQUESTS, R.string.alerts_requests, NotificationManager.IMPORTANCE_HIGH),
        ))
    }

    fun permitted() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CONNECTION)?.importance != NotificationManager.IMPORTANCE_NONE &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED)

    private fun base(channel: String, title: Int, session: String?) = Notification.Builder(context, channel)
        .setSmallIcon(icon).setContentTitle(context.getString(title)).setContentIntent(openWorkspace(context, session))
        .setLocalOnly(true).setVisibility(Notification.VISIBILITY_SECRET).apply {
            if (Build.VERSION.SDK_INT >= 29) setAllowSystemGeneratedContextualActions(false)
        }

    private fun action(token: UUID, operation: String, label: Int): Notification.Action {
        // Only RemoteInput needs mutability. Never trust routing fields from its fill-in extras.
        val target = if (operation == REVIEW) ApprovalReviewActivity::class.java else AlertReceiver::class.java
        val intent = Intent(context, target).setAction(operation).setData(Uri.parse("hermesclients-alert:$token"))
        val pending = when (operation) {
            REVIEW -> PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            REPLY -> PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            else -> PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }
        val title = context.getString(label)
        return Notification.Action.Builder(icon, title, pending).setAllowGeneratedReplies(false).apply {
            if (operation == REPLY) addRemoteInput(RemoteInput.Builder(REPLY).setLabel(title).build())
            if (operation != STOP && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
        }.build()
    }

    fun status(token: UUID, state: Int): Notification = base(CONNECTION, R.string.alerts_connection, null)
        .setCategory(Notification.CATEGORY_SERVICE).setContentText(context.getString(state))
        .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
        .addAction(action(token, STOP, R.string.alerts_stop)).apply {
            if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }.build()

    fun notice(session: String, token: UUID, task: PendingTask?, done: Boolean): Notification {
        val title = when {
            done -> R.string.alerts_done
            task == null -> R.string.alerts_attention
            task.approval -> R.string.alerts_approval
            else -> R.string.alerts_question
        }
        return base(if (done) REPLIES else REQUESTS, title, session)
            .setCategory(if (done) Notification.CATEGORY_MESSAGE else Notification.CATEGORY_REMINDER)
            .setAutoCancel(true).setContentText(context.getString(R.string.alerts_open)).apply {
                if (done) addAction(action(token, REPLY, R.string.alerts_reply))
                if (task?.approval == true && task.text.isNotBlank() && task.decisions.isNotEmpty()) {
                    addAction(action(token, REVIEW, R.string.alerts_review))
                }
            }.build()
    }

    fun result(session: String, success: Boolean): Notification = base(
        REPLIES, if (success) R.string.alerts_sent else R.string.alerts_uncertain, session,
    ).setOnlyAlertOnce(true).setAutoCancel(true).setTimeoutAfter(if (success) 5000L else 0L).build()

    fun post(tag: String?, notice: Notification) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return
        manager.notify(tag, if (tag == null) SERVICE_ID else NOTICE_ID, notice)
    }

    fun remove(tag: String) = manager.cancel(tag, NOTICE_ID)
    fun clear() = manager.activeNotifications.filter { it.id == NOTICE_ID }.forEach { manager.cancel(it.tag, it.id) }
}

class TaskWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, latest ?: views(context, null, R.string.alerts_off))
    }

    companion object {
        private var latest: RemoteViews? = null

        internal fun views(context: Context, tasks: Tasks?, state: Int): RemoteViews {
            fun count(id: Int, n: Int) = context.resources.getQuantityString(id, n, n)
            val summary = if (tasks == null) context.getString(state) else context.getString(R.string.alerts_summary,
                tasks.running, count(R.plurals.alerts_agents, tasks.agents),
                count(R.plurals.alerts_processes, tasks.processes),
                count(R.plurals.alerts_approvals, tasks.pending.count { it.approval }),
                count(R.plurals.alerts_questions, tasks.pending.count { !it.approval }))
            return RemoteViews(context.packageName, R.layout.alerts_widget).apply {
                setTextViewText(R.id.alerts_summary, summary)
                setOnClickPendingIntent(R.id.alerts_widget, openWorkspace(context))
            }
        }

        internal fun update(context: Context, tasks: Tasks?, state: Int) {
            val widget = views(context, tasks, state)
            latest = widget
            AppWidgetManager.getInstance(context)?.updateAppWidget(ComponentName(context, TaskWidget::class.java), widget)
        }
    }
}
