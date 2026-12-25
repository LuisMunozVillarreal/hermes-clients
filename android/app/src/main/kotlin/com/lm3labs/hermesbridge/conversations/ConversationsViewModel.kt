package com.lm3labs.hermesbridge.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.net.URI
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class ChatActions(
    val sessions: suspend () -> List<ChatSession>,
    val messages: suspend (String) -> List<ChatMessage>,
    val send: suspend (String, String) -> Unit,
    val create: suspend () -> ChatSession,
)

internal enum class ChatTask { CONNECT, LIST, CREATE, READ, SEND }
internal enum class ChatError { ADDRESS, KEY, CONNECT, LIST, CREATE, READ, SEND, SENT_BUT_NOT_LOADED }

internal data class ConversationsState(
    val connected: Boolean = false,
    val sessions: List<ChatSession> = emptyList(),
    val query: String = "",
    val selected: ChatSession? = null,
    val messages: List<ChatMessage> = emptyList(),
    val draft: String = "",
    val task: ChatTask? = null,
    val error: ChatError? = null,
) {
    val visibleSessions get() = if (query.isBlank()) sessions else
        sessions.filter { it.title.contains(query.trim(), ignoreCase = true) }
    val canCompose get() = selected?.writable == true && task != ChatTask.SEND
    val canSend get() = canCompose && task == null && draft.isNotBlank() &&
        error != ChatError.READ && error != ChatError.SENT_BUT_NOT_LOADED
}

internal class ConversationsViewModel(
    private val client: (String, String) -> ChatActions = { url, token ->
        val api = ConversationApi(url, token)
        ChatActions(api::sessions, api::messages, api::send, api::create)
    },
) : ViewModel() {
    // Never use saved state for the form, API credentials, transcripts or drafts.
    var baseUrl = ""
    var key = ""
    private var api: ChatActions? = null
    private val drafts = mutableMapOf<String, String>()
    private val mutableState = MutableStateFlow(ConversationsState())
    val state = mutableState.asStateFlow()
    private var ui: ConversationsState
        get() = mutableState.value
        set(value) { mutableState.value = value }
    private var transcriptRead: Job? = null

    fun connect() {
        if (ui.connected || ui.task != null) return
        val url = baseUrl.trim()
        val uri = runCatching { URI(url) }.getOrNull()
        val token = key.trim()
        if (uri == null || !"https".equals(uri.scheme, ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.rawPath !in setOf("", "/") || uri.query != null || uri.fragment != null
        ) {
            ui = ui.copy(error = ChatError.ADDRESS)
            return
        }
        if (token.isEmpty() || token.any { it !in '!'..'~' }) {
            ui = ui.copy(error = ChatError.KEY)
            return
        }
        request(ChatTask.CONNECT, ChatError.CONNECT, {
            val connection = client(url, token)
            connection to connection.sessions()
        }) { (connection, sessions) ->
            api = connection
            key = ""
            baseUrl = ""
            ui = ConversationsState(connected = true, sessions = sessions)
        }
    }

    fun filter(query: String) { ui = ui.copy(query = query) }

    fun refresh() {
        val connection = api ?: return
        val session = ui.selected
        if (session == null) {
            request(ChatTask.LIST, ChatError.LIST, connection.sessions) { ui = ui.copy(sessions = it) }
        } else {
            load(session)
        }
    }

    fun create() {
        val connection = api ?: return
        if (ui.selected != null) return
        request(ChatTask.CREATE, ChatError.CREATE, connection.create) { session ->
            ui = ui.copy(query = "", sessions = listOf(session) + ui.sessions.filterNot { it.id == session.id })
            open(session)
        }
    }

    fun open(session: ChatSession) {
        if (ui.task != null || ui.selected != null) return
        val current = ui.sessions.firstOrNull { it.id == session.id } ?: return
        val draft = if (current.writable) drafts[current.id].orEmpty() else ""
        ui = ui.copy(selected = current, draft = draft)
        load(current)
    }

    private fun load(session: ChatSession, failure: ChatError = ChatError.READ) {
        val connection = api ?: return
        request(ChatTask.READ, failure, { connection.messages(session.id) }) {
            ui = ui.copy(messages = it)
        }
    }

    fun backToList() {
        val session = ui.selected ?: return
        if (ui.draft.isNotEmpty()) drafts[session.id] = ui.draft else drafts.remove(session.id)
        transcriptRead?.cancel()
        // Back cancels reads, but a pending send still owns the request slot.
        ui = ui.copy(selected = null, messages = emptyList(), draft = "", error = null,
            task = ui.task?.takeIf { it == ChatTask.SEND })
    }

    fun edit(text: String) {
        if (ui.canCompose) ui = ui.copy(draft = text)
    }

    fun send() {
        val connection = api ?: return
        val session = ui.selected ?: return
        if (!ui.canSend) return
        val text = ui.draft
        request(ChatTask.SEND, ChatError.SEND, { connection.send(session.id, text) }) {
            drafts.remove(session.id)
            if (ui.selected == session) {
                ui = ui.copy(draft = "")
                load(session, ChatError.SENT_BUT_NOT_LOADED)
            }
        }
    }

    // All events enter on Main. Reserve the slot before dispatch, even for double taps.
    private fun <T> request(task: ChatTask, error: ChatError, call: suspend () -> T, success: (T) -> Unit) {
        if (ui.task != null) return
        ui = ui.copy(task = task, error = null)
        val job = viewModelScope.launch {
            val result = try {
                call()
            } catch (_: Exception) {
                if (isActive) ui = ui.copy(task = null, error = error)
                return@launch
            }
            if (!isActive) return@launch
            ui = ui.copy(task = null)
            success(result)
        }
        if (task == ChatTask.READ) transcriptRead = job
    }
}
