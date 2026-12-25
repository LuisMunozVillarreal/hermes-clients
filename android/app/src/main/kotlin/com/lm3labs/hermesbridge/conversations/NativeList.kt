package com.lm3labs.hermesbridge.conversations

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.net.Uri
import android.text.InputFilter
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONObject

internal class NativeList(private val host: NativeHost) : NativePanel {
    private val context = host.activity
    private val scope = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
    private var loading: Job? = null
    private var searching: Job? = null
    private var navigation: Job? = null
    private var wake: Job? = null
    private var dialog: AlertDialog? = null
    private var saving = false
    private var sessions = emptyMap<String, NativeListSession>()
    private var folders = emptyList<String>()
    private var folder = ""
    private var filter = NativeListFilter.ALL
    private var tab = "Open"
    private var limit = 60
    private var error = ""
    private var target: NativeListSession? = null
    private var mode = "all"
    private var results: List<Entry>? = null
    private var searchStatus = ""
    private var query = ""
    private val modes = linkedMapOf("all" to "Titles and messages", "title" to "Titles", "message" to "Messages")
    private data class Entry(val session: NativeListSession, val hit: JSONObject? = null)

    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    private fun now() = System.currentTimeMillis() / 1000
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun line() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun LinearLayout.flex(child: View) = addView(child, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    private fun label(size: Float = 13f) = MaterialTextView(context).apply {
        textSize = size
        setTextColor(context.getColor(R.color.on_surface_variant))
    }
    private fun button(title: String, click: () -> Unit) = MaterialButton(context, null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = title
        minWidth = dp(48)
        setPaddingRelative(dp(12), paddingTop, dp(12), paddingBottom)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { click() }
    }
    private val field = TextInputEditText(context).apply {
        hint = "Search conversations"
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { search(); true } else false
        }
    }
    private val scopeButton = button(modes.getValue(mode)) {
        val options = LinkedHashMap(modes)
        val current = target ?: host.session?.let { sessions[it] }
        if (current != null) options["session"] = "In: ${current.title}"
        choose("Search scope", options.values.toList()) {
            mode = options.keys.elementAt(it)
            target = current
            resetSearch()
        }
    }
    private val searchOptions = line().apply {
        flex(scopeButton)
        addView(button("Clear") { clear() }.apply { contentDescription = "Clear search" })
        isVisible = false
    }
    private val tabs = listOf("Open", "Closed", "Snoozed", "All").map { title ->
        Chip(context).apply {
            text = title
            isCheckable = true
            isChecked = title == tab
            isCheckedIconVisible = false
            setOnClickListener { tab = title; reset() }
        }
    }
    private val folderButton = button("All folders") {
        val choices = listOf("All folders") + folders
        choose("Folder", choices) { folder = if (it == 0) "" else choices[it]; reset() }
    }
    private val filterButton = button(filter.label) {
        choose("Filter conversations", NativeListFilter.entries.map { it.label }) {
            filter = NativeListFilter.entries[it]
            reset()
        }
    }
    private val controls = column().apply {
        addView(HorizontalScrollView(context).apply {
            addView(line().apply { tabs.forEach { addView(it) } })
        })
        addView(line().apply { flex(folderButton); flex(filterButton) })
    }
    private val summary = label().apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, dp(8), 0, dp(4))
    }
    private val retry = button("Retry") { refresh() }.apply { isVisible = false }
    private val rows = Rows()
    override val view = ListView(context).apply {
        setItemsCanFocus(true)
        divider = null
        addHeaderView(column().apply {
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(MaterialButton(context).apply {
                text = "New conversation"
                setOnClickListener { open(null) }
            })
            addView(line().apply {
                flex(field)
                addView(button("Search") { search() })
            })
            addView(searchOptions)
            addView(controls)
            addView(summary)
            addView(retry)
        }, null, false)
        adapter = rows
    }

    init {
        field.doAfterTextChanged { resetSearch() }
    }

    override fun dispose() {
        scope.cancel()
        dialog?.dismiss()
    }

    override fun refresh() {
        if (!scope.isActive) return
        loading?.cancel()
        if (sessions.isEmpty() && results == null) summary.text = "Loading conversations…"
        loading = scope.launch {
            try {
                val data = host.api.get("/sessions").getJSONArray("sessions").nativeListObjects()
                ensureActive()
                val activity = try {
                    host.api.get("/activity").getJSONObject("sessions")
                } catch (failure: Exception) {
                    ensureActive()
                    null
                }
                ensureActive()
                sessions = data.map { NativeListSession(it, activity?.optJSONObject(it.getString("id"))) }
                    .sortedWith(compareByDescending<NativeListSession> { it.pinned }.thenByDescending { it.updated })
                    .associateBy { it.id }
                folders = sessions.values.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
                if (folder !in folders) folder = ""
                error = if (activity == null) "Activity unavailable." else ""
            } catch (failure: Exception) {
                ensureActive()
                error = "Could not refresh conversations."
            }
            render()
        }
    }

    private fun reset() {
        limit = 60
        render()
        view.setSelection(0)
    }

    private fun resetSearch() {
        searching?.cancel()
        scopeButton.text = modes[mode] ?: "In: ${target?.title}"
        searchOptions.isVisible = !field.text.isNullOrEmpty() || mode != "all"
        if (results != null) {
            results = null
            reset()
        }
    }

    private fun clear() {
        mode = "all"
        target = null
        field.setText("")
        resetSearch()
    }

    private fun search() {
        val text = field.text.toString().trim()
        if (text.isEmpty()) { field.requestFocus(); return }
        val params = mutableMapOf("query" to text, "scope" to mode)
        if (mode == "session") {
            params["scope"] = "message"
            params["session"] = target?.id ?: return
        }
        field.clearFocus()
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
        searching?.cancel()
        query = text
        results = emptyList()
        searchStatus = "Searching…"
        reset()
        searching = scope.launch {
            try {
                val data = host.api.get("/sessions", params)
                ensureActive()
                val found = data.getJSONArray("sessions").nativeListObjects().associateBy { it.getString("id") }
                val hits = data.getJSONArray("matches").nativeListObjects().map { hit ->
                    val id = hit.getString("session")
                    Entry(NativeListSession(found[id] ?: JSONObject().put("id", id), null), hit)
                }
                val titles = if (params["scope"] == "message") emptyList() else
                    found.values.map { Entry(NativeListSession(it, null)) }
                results = hits + titles
                searchStatus = when (val count = hits.size + titles.size) {
                    0 -> "No results"
                    1 -> "1 result"
                    else -> "$count results"
                }
            } catch (failure: Exception) {
                ensureActive()
                searchStatus = "Search unavailable. Try again."
            }
            reset()
        }
    }

    private fun open(session: NativeListSession?, message: String? = null, unread: Boolean = false) {
        navigation?.cancel()
        navigation = scope.launch {
            try {
                val anchor = if (unread) session?.firstUnread(host.api) else message
                ensureActive()
                host.open(session?.id, anchor)
            } catch (failure: Exception) {
                ensureActive()
                host.notify("Could not open this conversation.")
            }
        }
    }

    private fun render() {
        val time = now()
        wake?.cancel()
        val next = sessions.values.map { it.snooze }.filter { it > time }.minOrNull()
        if (next != null) wake = scope.launch {
            delay((next * 1000 - System.currentTimeMillis()).coerceIn(1L, 2_000_000_000L))
            render()
        }
        tabs.forEach { it.isChecked = it.text.toString() == tab }
        folderButton.text = folder.ifEmpty { "All folders" }
        filterButton.text = filter.label
        controls.isVisible = results == null
        retry.isVisible = results == null && error.isNotEmpty()
        val entries = results ?: sessions.values.filter { s ->
            (folder.isEmpty() || s.folder == folder) &&
                (filter == NativeListFilter.ALL || filter in s.flags) && when (tab) {
                    "Open" -> !s.closed && s.snooze <= time
                    "Closed" -> s.closed
                    "Snoozed" -> s.snooze > time
                    else -> true
                }
        }.map { Entry(it) }
        summary.text = if (results != null) searchStatus else buildString {
            if (error.isNotEmpty()) appendLine(error)
            when (entries.size) {
                0 -> if (error.isEmpty()) append("No conversations in this view.")
                1 -> append("1 conversation")
                else -> append("${entries.size} conversations")
            }
            val unread = entries.count { it.session.unread > 0 }
            if (unread > 0) append(" · $unread unread")
        }
        rows.entries = entries
        rows.notifyDataSetChanged()
    }

    private inner class Rows : BaseAdapter() {
        var entries = emptyList<Entry>()
        override fun getCount() = minOf(entries.size, limit) + if (entries.size > limit) 1 else 0
        override fun getItem(position: Int) = entries.getOrNull(position)?.takeIf { position < limit }
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (position == limit) 1 else 0
        private fun heading(entry: Entry) = when {
            entry.hit != null -> "Messages"
            results != null -> "Conversations"
            entry.session.pinned -> "Pinned"
            else -> "Recent"
        }
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val entry = getItem(position) ?: return button("Show more") { limit += 60; render() }
            val row = convertView as? Row ?: Row()
            val group = heading(entry)
            row.heading.isVisible = position == 0 || heading(entries[position - 1]) != group
            row.heading.text = group
            row.bind(sessions[entry.session.id] ?: entry.session, entry.hit)
            return row
        }
    }

    private inner class Row : LinearLayout(context) {
        val heading = label().apply {
            isAccessibilityHeading = true
            setTypeface(null, Typeface.BOLD)
            setTextColor(context.getColor(R.color.primary))
            setPadding(0, dp(12), 0, dp(4))
        }
        private val name = label(16f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(context.getColor(R.color.on_surface))
        }
        private val details = label()
        private val link = column().apply {
            setPadding(0, dp(12), dp(4), dp(12))
            minimumHeight = dp(52)
            isFocusable = true
            addView(name)
            addView(details)
        }
        private val badge = button("") {}
        private val more = button("•••") {}
        init {
            orientation = VERTICAL
            setPadding(dp(16), 0, dp(12), 0)
            addView(heading)
            addView(line().apply { flex(link); addView(badge); addView(more) })
            addView(View(context).apply { setBackgroundColor(context.getColor(R.color.hairline)) }, MATCH_PARENT, dp(1))
        }
        fun bind(s: NativeListSession, hit: JSONObject?) {
            name.text = s.title
            name.setTypeface(null, if (s.unread > 0) Typeface.BOLD else Typeface.NORMAL)
            link.isActivated = host.session == s.id
            link.setBackgroundColor(if (link.isActivated) context.getColor(R.color.surface_container) else 0)
            link.setOnClickListener { open(s, hit?.getString("id")) }
            badge.isVisible = hit == null && s.unread > 0
            more.isVisible = hit == null
            if (hit != null) {
                val snippet = SpannableString(hit.optString("text"))
                val at = snippet.indexOf(query, ignoreCase = true)
                if (at >= 0) snippet.setSpan(BackgroundColorSpan(context.getColor(R.color.primary_container)),
                    at, at + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                details.text = snippet
                link.contentDescription = "Open matching message in ${s.title}"
            } else {
                details.text = s.details(now())
                link.contentDescription = null
                badge.text = s.unread.toString()
                badge.contentDescription = "${s.unread} unread in ${s.title}. Jump to first unread"
                badge.setOnClickListener { open(s, unread = true) }
                more.contentDescription = "Options for ${s.title}"
                more.setOnClickListener { options(s) }
            }
            details.isVisible = details.text.isNotEmpty()
        }
    }

    private fun choose(title: String, choices: List<String>, select: (Int) -> Unit) {
        dialog = MaterialAlertDialogBuilder(context).setTitle(title)
            .setItems(choices.toTypedArray()) { _, index -> select(index) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun save(session: NativeListSession, patch: JSONObject) {
        if (saving) return
        if (patch.length() == 0) { dialog?.dismiss(); return }
        saving = true
        val editor = dialog
        scope.launch {
            try {
                host.api.post("/meta", JSONObject().put("session", session.id).put("patch", patch))
                ensureActive()
                editor?.dismiss()
                refresh()
            } catch (failure: Exception) {
                ensureActive()
                host.notify("Could not confirm changes. Check the conversation before trying again.")
            } finally {
                saving = false
            }
        }
    }

    private fun options(s: NativeListSession) {
        if (saving) { host.notify("Saving changes…"); return }
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        fun input(title: String, field: EditText, value: String) {
            field.isSingleLine = true
            field.setText(value)
            field.filters = arrayOf(InputFilter.LengthFilter(256))
            body.addView(TextInputLayout(context).apply {
                hint = title
                addView(field, MATCH_PARENT, WRAP_CONTENT)
                setPadding(0, 0, 0, dp(8))
            })
        }
        val name = TextInputEditText(context)
        val group = MaterialAutoCompleteTextView(context).apply {
            setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, folders))
            setOnClickListener { showDropDown() }
        }
        input("Title", name, s.title)
        input("Folder name", group, s.folder)
        body.addView(MaterialButton(context).apply {
            text = "Save"
            setOnClickListener {
                val title = name.text.toString().trim()
                val folder = group.text.toString().trim()
                if (title.isEmpty()) {
                    name.error = "Enter a title."
                    name.requestFocus()
                    return@setOnClickListener
                }
                val patch = JSONObject()
                if (title != s.title) patch.put("title", title)
                if (folder != s.folder) patch.put("folder", folder)
                save(s, patch)
            }
        })
        fun update(key: String, value: Any) = save(s, JSONObject().put(key, value))
        body.addView(button("Search here") {
            dialog?.dismiss()
            clear()
            target = s
            mode = "session"
            resetSearch()
            view.setSelection(0)
            field.post {
                if (scope.isActive) {
                    field.requestFocus()
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(field, 0)
                }
            }
        })
        body.addView(button(if (s.pinned) "Unpin" else "Pin") { update("pinned", !s.pinned) })
        body.addView(button(if (s.unread > 0) "Mark read" else "Mark unread") { update("unread", s.unread == 0) })
        body.addView(button(if (s.closed) "Reopen" else "Close conversation") { update("closed", !s.closed) })
        if (s.snooze > now()) body.addView(button("Unsnooze") { update("snooze", JSONObject.NULL) })
        else body.addView(button("Snooze") {
            dialog?.dismiss()
            choose("Snooze for", listOf("1 hour", "4 hours", "1 day", "1 week")) {
                update("snooze", now() + listOf(3600, 14400, 86400, 604800)[it])
            }
        })
        body.addView(button("Copy link") {
            val link = host.api.origin.trimEnd('/') + "/api/plugins/hermes-bridge/ui/workspace.html#session=" + Uri.encode(s.id)
            try {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Conversation", link))
                dialog?.dismiss()
                host.notify("Conversation link copied.")
            } catch (failure: RuntimeException) {
                host.notify("Could not copy the link.")
            }
        })
        dialog = MaterialAlertDialogBuilder(context).setTitle("Conversation options")
            .setView(ScrollView(context).apply { addView(body) }).setNegativeButton("Cancel", null).show()
    }
}
