package com.lm3labs.hermesbridge.conversations

import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.launch

class ConversationsActivity : ChatActivity() {
    private val model by viewModels<ConversationsViewModel>()
    private lateinit var toolbar: MaterialToolbar
    private lateinit var draft: EditText
    private lateinit var filter: EditText
    private lateinit var refresh: Button
    private val sessions = Rows<ChatSession>(R.layout.chat_session) { view, session ->
        val title = session.displayTitle()
        (view as TextView).text = if (session.writable) title else getString(R.string.chat_read_only_title, title)
    }
    private val messages = Rows<ChatMessage>(R.layout.chat_message, selectable = false) { view, message ->
        view.findViewById<TextView>(R.id.chat_role).text = when (message.role) {
            "user" -> getString(R.string.chat_you)
            "assistant" -> getString(R.string.chat_assistant)
            else -> message.role
        }
        view.findViewById<TextView>(R.id.chat_body).text = message.text
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_conversations)
        val root = findViewById<View>(R.id.chat_root)
        root.isSaveFromParentEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or
                WindowInsetsCompat.Type.displayCutout()
            val padding = insets.getInsets(types)
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        toolbar = findViewById(R.id.chat_toolbar)
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        val back = onBackPressedDispatcher.addCallback(this, enabled = false) {
            hideKeyboard()
            model.backToList()
        }
        refresh = findViewById(R.id.chat_refresh)
        refresh.setOnClickListener { model.refresh() }
        val url = findViewById<EditText>(R.id.chat_url)
        val key = findViewById<EditText>(R.id.chat_key)
        url.setText(model.baseUrl)
        key.setText(model.key)
        url.doAfterTextChanged { model.baseUrl = it.toString() }
        key.doAfterTextChanged { model.key = it.toString() }
        val connect = findViewById<Button>(R.id.chat_connect)
        connect.setOnClickListener {
            hideKeyboard()
            model.connect()
        }
        key.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else connect.performClick()
        }
        filter = findViewById(R.id.chat_filter)
        filter.doAfterTextChanged { model.filter(it.toString()) }
        findViewById<Button>(R.id.chat_new).setOnClickListener {
            hideKeyboard()
            model.create()
        }
        findViewById<ListView>(R.id.chat_sessions).apply {
            adapter = sessions
            setOnItemClickListener { _, _, position, _ ->
                hideKeyboard()
                model.open(sessions.getItem(position))
            }
        }
        findViewById<ListView>(R.id.chat_messages).adapter = messages
        draft = findViewById(R.id.chat_draft)
        draft.doAfterTextChanged { model.edit(it.toString()) }
        findViewById<Button>(R.id.chat_send).setOnClickListener { model.send() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    back.isEnabled = state.selected != null
                    if (state.connected && key.text.isNotEmpty()) {
                        key.text.clear()
                        url.text.clear()
                    }
                    connect.isEnabled = state.task == null
                    url.isEnabled = connect.isEnabled
                    key.isEnabled = connect.isEnabled
                    render(state)
                }
            }
        }
    }

    private fun render(state: ConversationsState) {
        val current = state.selected
        val idle = state.task == null
        toolbar.title = current?.displayTitle() ?: getString(R.string.chat_title)
        findViewById<View>(R.id.chat_setup).isVisible = !state.connected
        findViewById<View>(R.id.chat_browser).isVisible = state.connected && current == null
        findViewById<View>(R.id.chat_thread).isVisible = current != null
        refresh.isVisible = state.connected
        refresh.isEnabled = idle
        val retry = state.error == ChatError.LIST || state.error == ChatError.READ ||
            state.error == ChatError.SENT_BUT_NOT_LOADED
        refresh.setText(if (retry) R.string.chat_retry else R.string.chat_refresh)
        findViewById<Button>(R.id.chat_new).isEnabled = idle
        findViewById<ListView>(R.id.chat_sessions).isEnabled = idle
        if (filter.text.toString() != state.query) filter.setText(state.query)
        if (current == null) sessions.submit(state.visibleSessions)
        messages.submit(state.messages)
        findViewById<View>(R.id.chat_read_only).isVisible = current?.writable == false
        findViewById<View>(R.id.chat_composer).isVisible = current?.writable == true
        draft.isEnabled = state.canCompose
        if (draft.text.toString() != state.draft) {
            draft.setText(state.draft)
            draft.setSelection(draft.length())
        }
        findViewById<Button>(R.id.chat_send).isEnabled = state.canSend
        val status = findViewById<TextView>(R.id.chat_status)
        val feedback = feedback(state)
        status.isVisible = feedback != null
        status.setTextColor(getColor(if (state.error == null) R.color.on_surface_variant else R.color.error))
        status.text = feedback?.let { getString(it) }.orEmpty()
    }

    private fun feedback(state: ConversationsState): Int? = when (state.error) {
        ChatError.ADDRESS -> R.string.chat_invalid_url
        ChatError.KEY -> R.string.chat_invalid_key
        ChatError.CONNECT -> R.string.chat_connect_failed
        ChatError.LIST -> R.string.chat_list_failed
        ChatError.CREATE -> R.string.chat_create_failed
        ChatError.READ -> R.string.chat_read_failed
        ChatError.SEND -> R.string.chat_send_failed
        ChatError.SENT_BUT_NOT_LOADED -> R.string.chat_sent_not_loaded
        null -> when (state.task) {
            ChatTask.CONNECT -> R.string.chat_connecting
            ChatTask.LIST -> R.string.chat_loading
            ChatTask.CREATE -> R.string.chat_creating
            ChatTask.READ -> R.string.chat_reading
            ChatTask.SEND -> R.string.chat_sending
            null -> when {
                !state.connected -> null
                state.selected != null -> if (state.messages.isEmpty()) R.string.chat_no_messages else null
                state.sessions.isEmpty() -> R.string.chat_no_sessions
                sessions.count == 0 -> R.string.chat_no_matches
                else -> null
            }
        }
    }

    private fun ChatSession.displayTitle() = title.ifBlank { getString(R.string.chat_untitled) }

    private fun hideKeyboard() {
        currentFocus?.clearFocus()
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
    }

    private inner class Rows<T>(
        private val layout: Int,
        private val selectable: Boolean = true,
        private val bind: (View, T) -> Unit,
    ) : BaseAdapter() {
        private var rows = emptyList<T>()
        fun submit(items: List<T>) {
            if (rows == items) return
            rows = items
            notifyDataSetChanged()
        }
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = selectable
        override fun isEnabled(position: Int) = selectable
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(layout, parent, false)
            bind(row, getItem(position))
            return row
        }
    }
}
