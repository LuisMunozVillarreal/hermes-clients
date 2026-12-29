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
import android.view.KeyEvent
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
    private var activity = NativeListActivity(null, 0)
    private var loaded = false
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
    private var chosenTab: String? = null
    private val tab get() = chosenTab ?: if (results == null) "Open" else "All"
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
            if (action == EditorInfo.IME_ACTION_SEARCH) { search(submitted = true); true } else false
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
    private val advanced: MaterialButton = button("Advanced search") {
        controls.isVisible = !controls.isVisible
    }
    private val clearButton = button("Clear") { clear() }.apply {
        contentDescription = "Clear search"
        isVisible = false
    }
    private val searchOptions = line().apply {
        flex(advanced)
        addView(clearButton)
    }
    private val tabs = listOf("All", "Open", "Closed", "Snoozed", "Discord archived").map { title ->
        Chip(context).apply {
            text = title
            isCheckable = true
            isChecked = title == tab
            isCheckedIconVisible = false
            setOnClickListener { chosenTab = title; reset() }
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
        isVisible = false
        addView(scopeButton)
        addView(HorizontalScrollView(context).apply {
            addView(line().apply { tabs.forEach { addView(it) } })
        })
        addView(line().apply { flex(folderButton); flex(filterButton) })
    }
    private val count = label(14f).apply { setTypeface(null, Typeface.BOLD) }
    private val totals = label()
    private val freshness = label().apply { setTextColor(context.getColor(R.color.error)) }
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
            addView(this@NativeList.count)
            addView(totals)
            addView(freshness)
            addView(MaterialButton(context).apply {
                text = "New conversation"
                setOnClickListener { open(null) }
            })
            addView(line().apply {
                flex(field)
                addView(button("Search") { search(submitted = true) })
            })
            addView(searchOptions)
            addView(controls)
            addView(summary)
            addView(retry)
        }, null, false)
        adapter = rows
    }

    private val delayedSearch = Runnable {
        val text = field.text ?: return@Runnable
        if (scope.isActive && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text) < 0) search()
    }

    init {
        field.doAfterTextChanged { resetSearch() }
        field.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN) {
                clear()
                true
            } else false
        }
    }

    override fun dispose() {
        field.removeCallbacks(delayedSearch)
        scope.cancel()
        dialog?.dismiss()
    }

    override fun refresh() {
        if (!scope.isActive) return
        loading?.cancel()
        if (!loaded && results == null) {
            summary.isVisible = true
            summary.text = "Loading conversations…"
        }
        loading = scope.launch {
            try {
                val data = host.api.get("/sessions").getJSONArray("sessions").nativeListObjects()
                ensureActive()
                val snapshot = try {
                    host.api.get("/activity")
                } catch (failure: Exception) {
                    ensureActive()
                    null
                }
                ensureActive()
                activity = NativeListActivity(snapshot, now())
                loaded = true
                sessions = data.map { NativeListSession(it, activity.work(it.getString("id"))) }
                    .sortedWith(compareByDescending<NativeListSession> { it.pinned }.thenByDescending { it.updated })
                    .associateBy { it.id }
                folders = sessions.values.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
                if (folder !in folders) folder = ""
                results = results?.map { entry ->
                    entry.copy(session = sessions[entry.session.id] ?: entry.session.withoutActivity())
                }
                error = if (snapshot?.optJSONObject("sessions") == null) "Activity unavailable." else ""
            } catch (failure: Exception) {
                ensureActive()
                activity = NativeListActivity(null, 0)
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

    private fun updateClear() {
        clearButton.isVisible = !field.text.isNullOrEmpty() || mode != "all" || chosenTab != null ||
            folder.isNotEmpty() || filter != NativeListFilter.ALL
    }

    private fun resetSearch() {
        searching?.cancel()
        scopeButton.text = modes[mode] ?: "In: ${target?.title}"
        updateClear()
        field.removeCallbacks(delayedSearch)
        if (!field.text.isNullOrBlank()) field.postDelayed(delayedSearch, 250)
        if (results != null) {
            results = null
            reset()
        }
    }

    private fun clear() {
        mode = "all"
        target = null
        chosenTab = null
        filter = NativeListFilter.ALL
        folder = ""
        field.setText("")
        reset()
        field.requestFocus()
    }

    private fun search(submitted: Boolean = false) {
        field.removeCallbacks(delayedSearch)
        val text = field.text.toString().trim()
        if (text.isEmpty()) { field.requestFocus(); return }
        val params = mutableMapOf("query" to text, "scope" to mode)
        if (mode == "session") {
            params["scope"] = "message"
            params["session"] = target?.id ?: return
        }
        if (submitted) {
            field.clearFocus()
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
        }
        searching?.cancel()
        query = text
        results = emptyList()
        searchStatus = "Searching…"
        reset()
        searching = scope.launch {
            try {
                val data = host.api.get("/sessions", params)
                ensureActive()
                val found = data.getJSONArray("sessions").nativeListObjects().associate { row ->
                    val id = row.getString("id")
                    id to NativeListSession(row, activity.work(id))
                }
                val hits = data.getJSONArray("matches").nativeListObjects().map { hit ->
                    val id = hit.getString("session")
                    Entry(found[id] ?: sessions[id] ?: NativeListSession(JSONObject().put("id", id), activity.work(id)), hit)
                }
                results = if (params["scope"] == "message") hits else hits + found.values.map { Entry(it) }
                searchStatus = ""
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
        val candidates = results ?: sessions.values.map { Entry(it) }
        val next = (candidates.map { it.session.snooze } + activity.expires).filter { it > time }.minOrNull()
        if (next != null) wake = scope.launch {
            delay((next * 1000 - System.currentTimeMillis()).coerceIn(1L, 2_000_000_000L))
            render()
        }
        tabs.forEach { it.isChecked = it.text.toString() == tab }
        folderButton.text = folder.ifEmpty { "All folders" }
        filterButton.text = filter.label
        updateClear()
        retry.isVisible = error.isNotEmpty()
        val expired = time >= activity.expires
        val stale = expired || activity.stale(sessions.keys)
        val filtered = candidates.map { if (expired) it.copy(session = it.session.withoutActivity()) else it }
            .filter { (folder.isEmpty() || it.session.folder == folder) &&
                (filter == NativeListFilter.ALL || filter in it.session.flags) }
        val entries = filtered.filter { it.session.matches(tab, time) }
        val unknown = filtered.any { it.session.uncertain(tab, time) }
        val chats = entries.map { it.session.id }.toSet().size
        count.text = when {
            results != null && searchStatus.isNotEmpty() -> searchStatus
            !loaded && results == null -> "Chats unavailable"
            chats == 0 && unknown -> "Chat count unknown"
            chats == 1 -> "1 chat"
            else -> "$chats chats"
        }
        totals.isVisible = loaded
        totals.text = activity.totals(sessions, !stale)
        freshness.isVisible = loaded && stale
        freshness.text = "Activity stale"
        summary.text = when {
            error.isNotEmpty() -> error
            unknown -> "Discord archive status unavailable for some chats."
            entries.isNotEmpty() -> ""
            results == null -> "No conversations in this view."
            searchStatus.isNotEmpty() -> ""
            else -> "No results"
        }
        summary.isVisible = summary.text.isNotEmpty()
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
            row.bind(entry.session, entry.hit)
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
            setPadding(dp(6), dp(4), dp(4), dp(4))
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            addView(name)
            addView(details)
        }
        private val badge = button("") {}
        private val request = button("") {}
        init {
            orientation = VERTICAL
            setPadding(dp(16), 0, dp(12), 0)
            addView(heading)
            addView(line().apply { flex(link); addView(badge) })
            addView(request)
            addView(View(context).apply { setBackgroundColor(context.getColor(R.color.hairline)) }, MATCH_PARENT, dp(1))
        }
        fun bind(s: NativeListSession, hit: JSONObject?) {
            name.text = s.title
            name.setTypeface(null, if (s.unread > 0) Typeface.BOLD else Typeface.NORMAL)
            link.isActivated = host.session == s.id
            val needsInput = NativeListFilter.REQUESTS in s.flags
            link.setBackgroundColor(when {
                needsInput -> context.getColor(R.color.primary_container)
                link.isActivated -> context.getColor(R.color.surface_container)
                else -> 0
            })
            link.setOnClickListener { open(s, hit?.getString("id")) }
            link.setOnLongClickListener { options(s); true }
            link.setOnContextClickListener { options(s); true }
            link.setOnKeyListener { _, key, event ->
                val menu = key == KeyEvent.KEYCODE_MENU || (key == KeyEvent.KEYCODE_F10 && event.isShiftPressed)
                if (menu && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) options(s)
                menu
            }
            request.isVisible = needsInput
            request.text = s.requestLabel
            request.contentDescription = "${s.requestLabel} in ${s.title}"
            request.setOnClickListener { navigation?.cancel(); host.requestInput(s.id) }
            badge.isVisible = s.unread > 0
            badge.text = s.unread.toString()
            badge.contentDescription = "${s.unread} unread in ${s.title}. Jump to first unread"
            badge.setOnClickListener { open(s, unread = true) }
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

    private fun edit(s: NativeListSession, title: Boolean) {
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val initial = if (title) s.title else s.folder
        val input: EditText = if (title) TextInputEditText(context) else MaterialAutoCompleteTextView(context).apply {
            setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, folders))
            setOnClickListener { showDropDown() }
        }
        input.isSingleLine = true
        input.setText(initial)
        input.filters = arrayOf(InputFilter.LengthFilter(256))
        body.addView(TextInputLayout(context).apply {
            hint = if (title) "Title" else "Folder name"
            addView(input, MATCH_PARENT, WRAP_CONTENT)
        })
        body.addView(MaterialButton(context).apply {
            text = "Save"
            setOnClickListener {
                val value = input.text.toString().trim()
                if (title && value.isEmpty()) {
                    input.error = "Enter a title."
                    input.requestFocus()
                } else if (initial == value) dialog?.dismiss()
                else save(s, JSONObject().put(if (title) "title" else "folder", value))
            }
        })
        dialog = MaterialAlertDialogBuilder(context).setTitle(if (title) "Rename" else "Move to folder")
            .setView(body).setNegativeButton("Cancel", null).show()
    }

    private fun options(s: NativeListSession) {
        if (saving) { host.notify("Saving changes…"); return }
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        body.addView(button("Rename") { dialog?.dismiss(); edit(s, true) })
        body.addView(button("Move to folder") { dialog?.dismiss(); edit(s, false) })
        fun update(key: String, value: Any) = save(s, JSONObject().put(key, value))
        body.addView(button("Search here") {
            dialog?.dismiss()
            clear()
            target = s
            mode = "session"
            controls.isVisible = true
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
            val link = host.api.origin.trimEnd('/') + WorkspacePolicy.UI_PATH + "#session=" + Uri.encode(s.id)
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
