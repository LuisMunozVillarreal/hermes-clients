package com.lm3labs.hermesbridge.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/** Native audio-only WebRTC. No browser, embedded API key, recording file or background service. */
@Suppress("DEPRECATION") // API 28 audio routing fallback; restore the prior route on teardown.
class NativeVoicePeer(
    private val context: Context,
    private val onEvent: (JsonObject) -> Unit,
    private val onFailure: () -> Unit,
) : VoiceMedia {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var device: JavaAudioDeviceModule? = null
    private var focus: AudioFocusRequest? = null
    private var oldMode: Int? = null
    private var oldSpeaker = false
    @Volatile private var closed = false
    private val gathered = CompletableDeferred<Unit>()
    private fun post(action: () -> Unit) { main.post { if (!closed) action() } }
    private fun lost() = post(onFailure)

    override suspend fun offer(): String {
        check(!closed && peer == null)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw VoiceFailure("Microphone permission is required. Allow it in Android app settings.")
        }
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                if (change < 0) lost()
            }, main).build()
        if (audio.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw VoiceFailure("Audio is in use by another app. Try again after the call ends.")
        }
        focus = focusRequest; oldMode = audio.mode; oldSpeaker = audio.isSpeakerphoneOn
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        // Use speaker for the foreground hands-free slice; headset/Bluetooth routing needs device acceptance.
        audio.isSpeakerphoneOn = true
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
            .setEnableInternalTracer(false).setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
            .createInitializationOptions())
        device = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) = lost()
                override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode, errorMessage: String) = lost()
                override fun onWebRtcAudioRecordError(errorMessage: String) = lost()
            }).createAudioDeviceModule()
        val built = PeerConnectionFactory.builder().setAudioDeviceModule(device).createPeerConnectionFactory()
        factory = built
        val config = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val connection = built.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.DISCONNECTED) lost()
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }
            override fun onIceCandidate(candidate: IceCandidate) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(dataChannel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            // JavaAudioDeviceModule plays the remote audio track automatically.
        }) ?: throw VoiceFailure("Could not create an audio connection.")
        peer = connection
        source = built.createAudioSource(MediaConstraints())
        track = built.createAudioTrack("bridge-microphone", source).also { connection.addTrack(it, listOf("bridge-audio")) }
        channel = connection.createDataChannel("oai-events", DataChannel.Init()).also { data ->
            data.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() { if (data.state() == DataChannel.State.CLOSED) lost() }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary || buffer.data.remaining() > 262144) { lost(); return }
                    val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                    val event = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
                    if (event == null) lost() else post { onEvent(event) }
                }
            })
        }
        val offer = withTimeout(15_000) { suspendCancellableCoroutine<SessionDescription> { cont ->
            connection.createOffer(object : SdpObserverAdapter() {
                override fun onCreateSuccess(description: SessionDescription) { if (cont.isActive) cont.resume(description) }
                override fun onCreateFailure(error: String) { if (cont.isActive) cont.resumeWithException(VoiceFailure("Could not create audio offer.")) }
            }, MediaConstraints())
        } }
        setDescription(connection, offer, local = true)
        withTimeoutOrNull(10_000) { gathered.await() }
        return connection.localDescription?.description ?: throw VoiceFailure("Missing audio offer.")
    }
    override suspend fun answer(sdp: String) {
        val connection = peer ?: throw VoiceFailure("Audio connection closed.")
        setDescription(connection, SessionDescription(SessionDescription.Type.ANSWER, sdp), local = false)
    }
    private suspend fun setDescription(connection: PeerConnection, description: SessionDescription, local: Boolean) {
        withTimeout(15_000) { suspendCancellableCoroutine<Unit> { cont ->
            val observer = object : SdpObserverAdapter() {
                override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
                override fun onSetFailure(error: String) { if (cont.isActive) cont.resumeWithException(VoiceFailure("Audio negotiation failed.")) }
            }
            if (local) connection.setLocalDescription(observer, description) else connection.setRemoteDescription(observer, description)
        } }
    }
    override fun send(frame: JsonObject): Boolean {
        val data = channel ?: return false
        if (closed || data.state() != DataChannel.State.OPEN || data.bufferedAmount() > 262144) return false
        return data.send(DataChannel.Buffer(ByteBuffer.wrap(frame.toString().toByteArray(Charsets.UTF_8)), false))
    }
    override fun mute(value: Boolean) {
        if (closed) return
        track?.setEnabled(!value)
        if (!send(buildJsonObject { put("type", if (value) "session.input_audio.mute" else "session.input_audio.unmute") })) lost()
    }
    override fun close() {
        if (closed) return
        // Release microphone immediately, without waiting for a provider acknowledgement.
        track?.setEnabled(false)
        send(buildJsonObject { put("type", "session.close") })
        closed = true; gathered.cancel(); main.removeCallbacksAndMessages(null)
        channel?.unregisterObserver(); channel?.close(); channel?.dispose(); channel = null
        peer?.close(); peer?.dispose(); peer = null
        track?.dispose(); track = null; source?.dispose(); source = null
        factory?.dispose(); factory = null; device?.release(); device = null
        oldMode?.let { audio.mode = it; audio.isSpeakerphoneOn = oldSpeaker }; oldMode = null
        focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null
    }
    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) = Unit
        override fun onSetFailure(error: String) = Unit
    }
}
