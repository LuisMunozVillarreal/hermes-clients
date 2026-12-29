package com.lm3labs.hermesbridge.conversations.alerts

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.conversations.ClientsTrust
import com.lm3labs.hermesbridge.conversations.CertificateChanged
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** No boot receiver or periodic job. Only an explicit opt-in starts this visible listener. */
class AlertService : Service() {
    internal val stopToken: UUID = UUID.randomUUID()
    private val workers = Executors.newFixedThreadPool(2)
    private val notices by lazy { AlertNotices(this) }
    private val main = ClientsAlerts.main
    private var settings: JsonObject? = null
    private var connection: AlertApi? = null
    private var currentState = R.string.alerts_connecting
    private class Target(val session: String, val task: PendingTask?, val reply: Boolean, val tag: String)
    private val targets = linkedMapOf<UUID, Target>() // Main thread only. Not supplied by RemoteInput.

    override fun onBind(intent: Intent?): IBinder? = null
    internal fun matches(candidate: JsonObject?) = settings != null && settings == candidate
    internal fun enabledFor(identity: String) = identity.isNotBlank() &&
        settings?.get("enabled") == JsonPrimitive(true) && settings?.get("identity") == JsonPrimitive(identity) &&
        notices.permitted()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val epoch = ClientsAlerts.epoch
        if (intent != null && intent.getStringExtra("epoch") != epoch.toString()) {
            if (ClientsAlerts.service !== this) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (ClientsAlerts.service === this) return START_STICKY
        if (!notices.permitted() || runCatching {
                startForeground(SERVICE_ID, notices.status(stopToken, currentState))
            }.isFailure) {
            ClientsAlerts.changed(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ClientsAlerts.service = this
        notices.clear()
        TaskWidget.update(this, null, currentState)
        ClientsAlerts.load(applicationContext) { value ->
            if (ClientsAlerts.service !== this || epoch != ClientsAlerts.epoch) return@load
            val api = runCatching { AlertApi(AlertConfig(requireNotNull(value)), ClientsTrust(this)) }.getOrNull()
            if (api == null || !notices.permitted()) {
                unavailable()
            } else {
                settings = value
                connection = api
                ClientsAlerts.changed(true)
                workers.execute { monitor(api) }
                main.postDelayed(checkPermission, 30000)
            }
        }
        return START_STICKY
    }

    private val checkPermission = object : Runnable {
        override fun run() {
            if (!notices.permitted()) ClientsAlerts.configure(applicationContext, "{}")
            else main.postDelayed(this, 30000)
        }
    }

    private fun unavailable() {
        Toast.makeText(this, R.string.alerts_error, Toast.LENGTH_LONG).show()
        shutdown()
        stopSelf()
    }

    private fun publish(block: () -> Unit) {
        main.post { if (ClientsAlerts.service === this) block() }
    }

    private fun status(state: Int, tasks: Tasks? = null) {
        if (state != currentState) {
            currentState = state
            notices.post(null, notices.status(stopToken, state))
        }
        TaskWidget.update(this, tasks, state)
        if (tasks != null) {
            targets.entries.removeAll { (_, target) ->
                val expired = target.task != null && target.task !in tasks.pending
                if (expired) notices.remove(target.tag)
                expired
            }
        }
    }

    private fun monitor(api: AlertApi) {
        val reviews = ReviewQueue()
        var cursor = alertPrefs().getLong("after", -1)
        var waitMs = 1000L
        while (!workers.isShutdown) {
            val started = SystemClock.elapsedRealtime()
            try {
                val head = api.hello()
                if (cursor < 0) {
                    cursor = head // No historic alerts on first opt-in. Preserve this baseline after process loss.
                    publish { alertPrefs().edit().putLong("after", head).apply() }
                }
                val snapshot = api.tasks()
                api.listen(cursor, { publish { status(R.string.alerts_online, snapshot) } }) { event ->
                    if (event.type in setOf("done", "attention", "request", "refresh", "reset") ||
                        (event.type == "ping" && reviews.waiting)) {
                        val tasks = api.tasks()
                        val session = event.session
                        val attention = session != null && event.type in setOf("attention", "request") &&
                            !api.snoozed(session, System.currentTimeMillis() / 1000)
                        reviews.receive(event)
                        val ready = reviews.ready(api, tasks)
                        publish {
                            status(R.string.alerts_online, tasks)
                            if (attention) {
                                val input = event.type == "request"
                                val pending = tasks.pending.filter { input && it.session == session }
                                if (pending.isEmpty()) show(session, null, false, input)
                                else pending.forEach { show(session, it, false) }
                            }
                            ready.forEach { show(it, null, true) }
                            alertPrefs().edit().putLong("after", event.seq).apply()
                        }
                    }
                    cursor = event.seq
                }
            } catch (_: CertificateChanged) {
                publish { status(R.string.trust_changed) }
                return
            } catch (_: AlertRejected) {
                publish { unavailable() }
                return
            } catch (_: Exception) {
                // Treat network and malformed data as disconnected, never surface exception contents.
            }
            if (workers.isShutdown) return
            publish { status(R.string.alerts_retry) }
            if (SystemClock.elapsedRealtime() - started > 60000) waitMs = 1000L
            try { Thread.sleep(waitMs) } catch (_: InterruptedException) { return }
            waitMs = (waitMs * 2).coerceAtMost(60000L)
        }
    }

    internal fun show(session: String, task: PendingTask?, done: Boolean, input: Boolean = task != null) {
        val account = (settings?.get("identity") as? JsonPrimitive)?.content
        if (ClientsAlerts.readers.active(account, session)) return
        if (task != null && targets.values.any { it.task == task }) return
        val token = UUID.randomUUID()
        val tag = token.toString()
        if (done) targets.entries.removeAll { (_, old) ->
            if (old.reply && old.session == session) { notices.remove(old.tag); true } else false
        }
        if (targets.size >= 32) targets.remove(targets.keys.first())?.let { notices.remove(it.tag) }
        targets[token] = Target(session, task, done, tag)
        notices.post(tag, notices.notice(session, token, task, done, input))
    }

    internal fun review(token: UUID) = targets[token]?.task?.takeIf { it.approval }

    internal fun failed(token: UUID) {
        val target = targets.remove(token) ?: return
        notices.post(target.tag, notices.result(target.session, false))
    }

    internal fun respond(token: UUID, text: String?, allow: Boolean?) {
        val api = connection ?: return
        val target = targets.remove(token) ?: return // Claim before dispatch, including across repeated taps.
        workers.execute {
            val success = runCatching {
                api.hello()
                if (target.reply) api.reply(target.session, requireNotNull(text), token)
                else api.decide(requireNotNull(target.task), requireNotNull(allow))
            }.onFailure { if (it is CertificateChanged) publish { status(R.string.trust_changed) } }.isSuccess
            publish { notices.post(target.tag, notices.result(target.session, success)) }
        }
    }

    internal fun shutdown() {
        if (ClientsAlerts.service !== this) return
        ClientsAlerts.service = null
        ClientsAlerts.changed(false)
        main.removeCallbacks(checkPermission)
        connection?.cancel()
        workers.shutdownNow()
        settings = null
        targets.clear()
        notices.clear()
        TaskWidget.update(this, null, R.string.alerts_off)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
