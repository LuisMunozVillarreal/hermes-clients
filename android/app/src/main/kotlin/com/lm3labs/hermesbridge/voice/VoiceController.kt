package com.lm3labs.hermesbridge.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

interface VoiceConnection {
    suspend fun checkStatus()
    suspend fun connect(): String
    suspend fun exchange(sdp: String): VoiceAnswer
    fun send(frame: JsonObject): Boolean
    fun close(sessionId: String? = null)
}
interface VoiceMedia {
    suspend fun offer(): String
    suspend fun answer(sdp: String)
    fun send(frame: JsonObject): Boolean
    fun mute(value: Boolean)
    fun close()
}
data class VoiceState(val active: Boolean = false, val connected: Boolean = false,
    val muted: Boolean = false, val status: String = "Ready to start.", val captions: String = "")

/** All mutations and callbacks run on the UI dispatcher. Each run owns immutable gateway/profile scope. */
class VoiceController(
    private val scope: CoroutineScope,
    private val connectionFactory: (VoiceConfig, (JsonObject) -> Unit, () -> Unit) -> VoiceConnection,
    private val mediaFactory: ((JsonObject) -> Unit, () -> Unit) -> VoiceMedia,
) {
    private val mutable = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = mutable.asStateFlow()
    private var epoch = 0L
    private var startup: Job? = null
    private var deadline: Job? = null
    private var gateway: VoiceConnection? = null
    private var media: VoiceMedia? = null
    private var engine: VoiceEngine? = null
    private var sessionId: String? = null
    private var liveId: String? = null
    private var started = CompletableDeferred<Unit>()

    fun start(config: VoiceConfig) {
        if (state.value.active) return
        val run = ++epoch
        mutable.value = VoiceState(active = true, status = "Checking gateway readiness…")
        started = CompletableDeferred()
        startup = scope.launch {
            try {
                val backend = connectionFactory(config, { frame ->
                    if (epoch == run) {
                        engine?.gateway(frame)
                        val params = frame.obj("params")
                        if (epoch == run && params.text("session_id") == sessionId &&
                            (!params.containsKey("profile") || params.text("profile") == config.profile) &&
                            params.text("type") == "message.complete") armDeadline(run)
                    }
                }, { if (epoch == run) end("Gateway connection lost. Voice ended.") })
                gateway = backend
                val peer = mediaFactory({ frame ->
                    if (epoch == run) {
                        if (frame.text("type") == "session.started") {
                            val id = frame.obj("session").text("id")
                            if (liveId != null && id != liveId) end("Live session identity mismatch.")
                            else started.complete(Unit)
                        } else {
                            engine?.live(frame)
                            if (frame.text("type").endsWith("transcript.delta")) {
                                mutable.value = state.value.copy(captions = engine?.transcript?.context().orEmpty())
                            }
                            if (epoch == run && frame.text("type") == "session.delegation.created") armDeadline(run)
                        }
                    }
                }, { if (epoch == run) end("Audio connection lost. Voice ended.") })
                media = peer
                backend.checkStatus()
                mutable.value = state.value.copy(status = "Opening authenticated Hermes session…")
                sessionId = backend.connect()
                engine = VoiceEngine(sessionId!!, config.profile,
                    { if (!backend.send(it) && epoch == run) end("Gateway send failed. Voice ended.") },
                    { if (!peer.send(it) && epoch == run) end("Voice send failed. Voice ended.") },
                    { if (epoch == run) end(it) })
                mutable.value = state.value.copy(status = "Connecting microphone to OpenAI Live…")
                val answer = backend.exchange(peer.offer())
                liveId = answer.id
                peer.answer(answer.sdp)
                withTimeout(25_000) { started.await() }
                ensureActive()
                if (epoch == run) mutable.value = state.value.copy(connected = true, status = "Listening. You can interrupt by speaking.")
            } catch (e: CancellationException) {
                if (epoch == run) end("Voice connection cancelled or timed out.")
            } catch (e: Exception) {
                if (epoch == run) end(if (e is VoiceFailure) e.message ?: "Voice failed." else "Could not start voice. Check microphone, gateway and network.")
            }
        }
    }
    private fun armDeadline(run: Long) {
        deadline?.cancel(); deadline = null
        if (engine?.busy == true) deadline = scope.launch {
            delay(180_000)
            if (epoch == run) end("Hermes response timed out. Voice ended.")
        }
    }
    fun toggleMute() {
        if (!state.value.connected) return
        val muted = !state.value.muted
        media?.mute(muted)
        mutable.value = state.value.copy(muted = muted)
    }
    fun end(message: String = "Voice ended. Microphone released.") {
        ++epoch
        startup?.cancel(); startup = null; deadline?.cancel(); deadline = null
        engine?.close(); engine = null
        media?.close(); media = null
        gateway?.close(sessionId); gateway = null
        sessionId = null; liveId = null; started.cancel()
        mutable.value = VoiceState(status = message)
    }
}
