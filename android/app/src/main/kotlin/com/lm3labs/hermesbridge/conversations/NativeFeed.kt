package com.lm3labs.hermesbridge.conversations

import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Keep the foreground subscription distinct from the optional alert listener. */
internal class NativeFeed(private val host: NativeWorkspace) {
    private var cursor = host.hello.optLong("seq")
    private var stream: Job? = null
    private var heartbeat: Job? = null
    private var pending: Job? = null
    private var flushing: Job? = null
    private var presenceJob: Job? = null
    private var first = true

    fun presence() {
        if (stream == null) return
        sendPresence(host.reading)
    }

    private fun sendPresence(id: String?) {
        presenceJob?.cancel()
        presenceJob = host.scope.launch {
            try { host.api.post("/presence", JSONObject().put("device", host.device).put("session", id)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Presence expires on its own. */ }
        }
    }

    private fun refreshSoon() {
        if (pending?.isActive == true) return
        pending = host.scope.launch { delay(300); host.refresh() }
    }

    fun start() {
        if (stream != null) return
        heartbeat = host.scope.launch {
            while (isActive) {
                delay(20_000)
                presence()
                host.refresh()
            }
        }
        stream = host.scope.launch {
            var retry = 1000L
            while (isActive) {
                try {
                    if (!first) {
                        val check = host.api.get("/hello")
                        if (check.getString("identity") != host.hello.getString("identity") || check.getInt("version") != 1) {
                            host.activity.disconnect()
                            return@launch
                        }
                        host.refresh()
                    }
                    first = false
                    host.online(true)
                    sendPresence(host.reading)
                    if (flushing?.isActive != true) flushing = host.scope.launch {
                        try { drainNativeOutbox(host) }
                        catch (e: CancellationException) { throw e }
                        catch (e: NativeFailure) { e.message?.let(host::notify) }
                        catch (_: Exception) { host.notify(host.activity.getString(R.string.chat_send_failed)) }
                    }
                    host.api.events(cursor, host.device) { event ->
                        retry = 1000L
                        cursor = event.optLong("seq", cursor)
                        host.event(event)
                        if (event.optString("type") != "delta") refreshSoon()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (e is CertificateChanged) {
                        host.activity.certificateChanged(host.api)
                        return@launch
                    }
                    if (e is NativeFailure && e.status in setOf(401, 403)) {
                        host.notify(host.activity.getString(R.string.workspace_expired))
                        host.activity.disconnect()
                        return@launch
                    }
                }
                host.online(false)
                delay(retry)
                retry = minOf(15_000L, retry * 2)
            }
        }
    }

    fun stop() {
        stream?.cancel()
        stream = null
        heartbeat?.cancel()
        pending?.cancel()
        sendPresence(null)
    }
}
