package com.lm3labs.hermesbridge.talk

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.SyncConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface Panel {
    data object Loading : Panel
    data object Setup : Panel
    class Listen(val origin: String, val seconds: Int) : Panel
    class Pending(val note: VoiceNote, val message: Int) : Panel
    data object Sending : Panel
    class Error(val message: Int) : Panel
    data object Close : Panel
}

/** Own delivery across recreation. Only the resumed Activity ever owns a microphone. */
internal class TalkModel(app: Application) : ViewModel() {
    private val receiver = SyncConfigStore(app)
    private val settings = TalkSettings(app)
    private val delivery = VoiceDelivery(app, receiver, settings)
    private val mutable = MutableStateFlow<Panel>(Panel.Loading)
    val panel = mutable.asStateFlow()
    private lateinit var box: VoiceOutbox
    val draft get() = box.draft

    init {
        viewModelScope.launch {
            val initial = withContext(Dispatchers.IO) {
                runCatching {
                    box = VoiceOutbox(app.noBackupFilesDir)
                    if (box.draft.exists()) check(box.draft.delete())
                    val retry = box.pending()
                    if (retry != null) return@runCatching Panel.Pending(retry, R.string.talk_retry_message)
                    val config = receiver.loadForSync() ?: return@runCatching Panel.Setup
                    val access = settings.load(config) ?: return@runCatching Panel.Setup
                    Panel.Listen(config.baseOrigin, access.seconds)
                }.getOrElse { Panel.Error(R.string.talk_storage_failed) }
            }
            if (mutable.value == Panel.Loading) mutable.value = initial
        }
    }

    fun abort(message: Int? = null) {
        if (mutable.value is Panel.Listen && draft.exists() && !draft.delete()) {
            mutable.value = Panel.Error(R.string.talk_storage_failed)
        } else mutable.value = message?.let { Panel.Error(it) } ?: Panel.Close
    }

    fun discard() {
        val pending = mutable.value as? Panel.Pending ?: return
        if (pending.note.file.delete()) mutable.value = Panel.Close
        else mutable.value = Panel.Pending(pending.note, R.string.talk_storage_failed)
    }

    fun recorded(limit: Boolean) {
        val listening = mutable.value as? Panel.Listen ?: return
        val note = try { box.finalizeNote(listening.origin) } catch (_: Exception) {
            abort(R.string.talk_storage_failed)
            return
        }
        if (limit) mutable.value = Panel.Pending(note, R.string.talk_limit) else send(note)
    }

    fun retry() {
        val pending = mutable.value as? Panel.Pending ?: return
        send(pending.note)
    }

    private fun send(note: VoiceNote) {
        mutable.value = Panel.Sending
        viewModelScope.launch {
            mutable.value = withContext(Dispatchers.IO) {
                try {
                    delivery.send(note)
                    Panel.Close
                } catch (_: Exception) {
                    // Teardown can fail after a valid acknowledgement and local deletion.
                    if (note.file.exists()) Panel.Pending(note, R.string.talk_send_failed) else Panel.Close
                }
            }
        }
    }
}
