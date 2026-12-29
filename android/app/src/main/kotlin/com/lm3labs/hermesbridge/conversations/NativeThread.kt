package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.View
import android.widget.*
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import androidx.lifecycle.Lifecycle
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private fun JSONObject.string(key: String) = opt(key) as? String ?: ""
private fun JSONArray?.objects() = List(this?.length() ?: 0) { this?.optJSONObject(it) }.filterNotNull()
private fun JSONArray?.strings() = List(this?.length() ?: 0) { this?.opt(it) as? String }.filterNotNull()

internal fun nativeThreadReceipt(meta: JSONObject, tail: String?, reading: Boolean, atEnd: Boolean): String? =
    tail?.takeIf { reading && atEnd && meta.optInt("unread") > 0 && it.isNotBlank() &&
        it == meta.string("lastId") && it != meta.string("readId") }

private class ThreadMessage(data: JSONObject) {
    val id = data.getString("id")
    val role = data.getString("role")
    val author = if (role == "user") "You" else "Hermes"
    val text = data.string("text")
    val files = data.optJSONArray("files").objects()
    val time = data.optDouble("time").takeIf { it.isFinite() }?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date((it * 1000).toLong()))
    }
    val acknowledgement = data.string("acknowledgement").takeIf { role == "user" }
    val tools = if (role == "assistant") data.optJSONArray("toolCalls").strings()
        .filter { it.matches(Regex("[a-zA-Z0-9_.:-]+")) } else emptyList()
    val key = listOf(role, time, text, data.optJSONArray("files")?.toString(), tools)
    val plain = (listOf(text) + files.map { file ->
        listOf(file.string("name"), file.string("transcript")).filter(String::isNotEmpty).joinToString(": ")
    }).filter(String::isNotEmpty).joinToString("\n")
}

internal class NativeThread(private val host: NativeHost, private val target: String?) : NativePanel {
    private val ui = NativeThreadUi(host)
    private val context = host.activity
    private val session = host.session
    private var meta = JSONObject()
    private var messages = emptyList<ThreadMessage>()
    private var before: String? = null
    private val rows = mutableMapOf<String, Row>()
    private var initial = true
    private var unread: String? = null
    private var loading: Job? = null
    private var again = false
    private var pendingFollow = false
    private var receipt: Job? = null
    private var sent: String? = null
    private val list = ui.column()
    private val live = ui.label("").apply { isVisible = false; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val older = ui.button("Load older messages") { load(true) }.apply { isVisible = false }
    private val status = ui.label(if (session == null) "Send a message to start a conversation." else "Loading messages…")
    private val content = ui.column().apply {
        setPadding(ui.dp(8))
        addView(status)
        addView(older)
        addView(list)
        addView(live)
    }
    private val scroll = object : ScrollView(context) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            trackRead()
        }
    }.apply {
        addView(content)
        setOnScrollChangeListener { _, _, _, _, _ -> trackRead() }
    }
    private val bookmarks = ui.button("Bookmarks") { showBookmarks() }.apply { isVisible = false }
    private val selection = ui.row()
    override val view = ui.column().apply {
        setBackgroundColor(ui.color(R.color.surface))
        if (session != null) addView(ui.strip(ui.row().apply {
            addView(ui.button("Find") { find() })
            addView(bookmarks)
            addView(ui.button("Latest") { scroll.scrollTo(0, content.height); trackRead() })
            addView(selection)
        }))
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    override fun refresh() {
        if (session == null || !ui.active()) return
        if (loading?.isActive == true) again = true else load(false)
    }

    private fun load(previous: Boolean) {
        val sid = session ?: return
        if (loading?.isActive == true) return
        loading = ui.runAction("Could not load messages.", older) {
            var olderRequested = previous
            try {
                do {
                    again = false
                    fetch(sid, previous && before != null && olderRequested)
                    olderRequested = false
                } while (again)
            } finally {
                if (initial && ui.active()) status.text = "Could not load messages. Tap to retry."
                status.setOnClickListener { refresh() }
            }
        }
    }

    private suspend fun fetch(sid: String, previous: Boolean) {
        val params = mapOf("session" to sid)
        val current = if (previous) meta else host.api.get("/sessions", params).getJSONArray("sessions")
            .objects().firstOrNull() ?: JSONObject()
        ui.checkActive()
        val anchor = messages.lastOrNull()?.id
        val wanted = target.takeIf { initial }
        val seen = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        if (previous) ids.addAll(messages.map { it.id })
        val pages = mutableListOf<List<ThreadMessage>>()
        var cursor = if (previous) before else null
        do {
            cursor?.let { seen.add(it) }
            val page = host.api.get("/history", if (cursor == null) params else params + ("before" to cursor))
            currentCoroutineContext().ensureActive()
            ui.checkActive()
            pages.add(page.getJSONArray("messages").objects().filter {
                it.string("role") in listOf("user", "assistant") && it.string("id").isNotBlank() && ids.add(it.string("id"))
            }.map(::ThreadMessage))
            cursor = page.string("before").takeIf { it.isNotBlank() && it !in seen }
        } while (cursor != null && !previous && ((wanted != null && wanted !in ids) ||
            (anchor != null && anchor !in ids) || (initial && wanted == null && ids.size < current.optInt("unread"))))
        val fresh = pages.asReversed().flatten()
        val overlap = messages.indexOfFirst { it.id == fresh.firstOrNull()?.id }
        messages = when {
            previous -> fresh + messages
            anchor in ids && overlap >= 0 -> {
                cursor = before
                messages.take(overlap) + fresh
            }
            else -> fresh
        }
        before = cursor
        meta = current
        if (initial && meta.optInt("unread") > 0) {
            val read = messages.indexOfFirst { it.id == meta.string("readId") }
            unread = messages.getOrNull(if (read >= 0 && read < messages.lastIndex) read + 1
                else (messages.size - meta.optInt("unread")).coerceAtLeast(0))?.id
        }
        if (wanted != null && wanted !in ids) host.notify("Message not found.")
        render(previous, wanted?.takeIf { it in ids } ?: unread.takeIf { initial })
        initial = false
    }

    private fun nearEnd() = content.height - scroll.height - scroll.scrollY < ui.dp(48)

    private fun render(previous: Boolean, jump: String?) {
        val follow = !previous && (initial || nearEnd())
        val anchor = messages.asSequence().mapNotNull { rows[it.id]?.node }.firstOrNull { it.bottom + list.top > scroll.scrollY }
        val offset = (anchor?.top ?: 0) + list.top - scroll.scrollY
        val keep = messages.mapTo(mutableSetOf()) { it.id }
        for (id in rows.keys - keep) list.removeView(rows.remove(id)?.node)
        messages.forEachIndexed { index, m ->
            val existing = rows[m.id]
            val row = if (existing?.message?.key == m.key) existing else {
                val selected = existing?.check?.isChecked == true
                existing?.let { list.removeView(it.node) }
                Row(m).also { rows[m.id] = it; it.check.isChecked = selected }
            }
            if (list.getChildAt(index) !== row.node) {
                list.removeView(row.node)
                list.addView(row.node, index)
            }
            row.update(m.acknowledgement, messages.getOrNull(index - 1)?.role == m.role && m.id != unread)
        }
        updateSelection()
        bookmarks.isVisible = marks().isNotEmpty()
        older.isVisible = before != null
        status.isVisible = messages.isEmpty() && !live.isVisible
        status.text = "No messages yet."
        content.doOnNextLayout {
            if (!ui.active()) return@doOnNextLayout
            val hit = rows[jump]?.node
            when {
                hit != null -> scroll.scrollTo(0, hit.top + list.top)
                follow -> scroll.scrollTo(0, content.height)
                anchor?.parent === list -> scroll.scrollTo(0, anchor.top + list.top - offset)
            }
            trackRead()
        }
        content.requestLayout()
    }

    private fun eligible() = nativeThreadReceipt(meta, messages.lastOrNull()?.id,
        scroll.isShown && scroll.hasWindowFocus() && scroll.height > 0 &&
            context.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), !scroll.canScrollVertically(1))

    private fun trackRead() {
        receipt?.cancel()
        val id = eligible() ?: return
        if (sent == id || !ui.active()) return
        receipt = ui.scope.launch {
            delay(750)
            if (eligible() != id || !ui.active()) return@launch
            sent = id
            ui.scope.launch {
                try { patch(JSONObject().put("readId", id)) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (sent == id) sent = null }
            }
        }
    }

    override fun event(data: JSONObject) {
        if (!ui.active() || session == null) return
        val type = data.string("type")
        if (type != "reset" && session != data.string("session")) return
        when (type) {
            "delta" -> {
                val follow = nearEnd()
                status.isVisible = false
                live.isVisible = true
                live.append(data.string("text"))
                if (follow && !pendingFollow) {
                    pendingFollow = true
                    val y = scroll.scrollY
                    content.doOnNextLayout {
                        pendingFollow = false
                        if (ui.active() && scroll.scrollY >= y) scroll.scrollTo(0, content.height)
                    }
                    content.requestLayout()
                }
            }
            "done", "reset", "attention" -> { live.text = ""; live.isVisible = false }
        }
    }

    private fun marks() = meta.optJSONArray("bookmarks").strings()
    private fun reactions(id: String) = meta.optJSONObject("reactions")?.optJSONArray(id).strings()
    private suspend fun patch(value: JSONObject) {
        host.api.post("/meta", JSONObject().put("session", session).put("patch", value))
    }
    private fun mark(id: String, emoji: String?, button: View? = null) {
        val on = if (emoji == null) id !in marks() else emoji !in reactions(id)
        val change = JSONObject().put("id", id).put("on", on)
        if (emoji != null) change.put("emoji", emoji)
        ui.runAction("Could not update message.", button) {
            patch(JSONObject().put(if (emoji == null) "bookmark" else "reaction", change))
            refresh()
        }
    }

    private inner class Row(val message: ThreadMessage) {
        val check = CheckBox(context)
        val node = ui.column()
        private val id = message.id
        private val reacted = ui.label("", 14f)
        private val badge = ui.label("", 14f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        private val author = ui.label(message.author, 14f).apply { setTypeface(null, Typeface.BOLD) }
        private val stamp = ui.label(message.time.orEmpty(), 12f)
        private val header = ui.row().apply {
            addView(author)
            addView(stamp, LinearLayout.LayoutParams(0, -2, 1f))
            addView(badge)
            addView(reacted)
        }
        init {
            node.layoutParams = LinearLayout.LayoutParams(-1, -2)
            if (id == target) node.background = GradientDrawable().apply {
                setStroke(ui.dp(2), ui.color(R.color.primary))
            }
            if (id == unread) node.addView(ui.label("First unread", 14f))
            node.addView(header)
            if (message.tools.isNotEmpty()) {
                val names = ui.label(message.tools.joinToString("\n"), 14f).apply { isVisible = false }
                val count = message.tools.size
                node.addView(ui.button(if (count == 1) "1 tool call" else "$count tool calls") {
                    names.isVisible = !names.isVisible
                })
                node.addView(names)
            }
            ui.rich(node, message.text)
            message.files.forEach { ui.attachment(node, it) }
            check.contentDescription = "Select message from ${message.author}"
            check.setOnCheckedChangeListener { _, _ -> updateSelection() }
            check.isVisible = false
            node.addView(check)
            // Selectable prose consumes touch before the row. Keep links and text selection,
            // but make a tap on ordinary text open the same actions as the row.
            for (i in 0 until node.childCount) {
                val child = node.getChildAt(i) as? TextView ?: continue
                if (child.isTextSelectable && child.movementMethod !is android.text.method.LinkMovementMethod) {
                    child.setOnClickListener { more(message) }
                }
            }
            node.minimumHeight = ui.dp(48)
            node.setOnLongClickListener { more(message); true }
            node.setOnClickListener { more(message) }
            node.setOnContextClickListener { more(message); true }
        }
        fun update(state: String?, grouped: Boolean) {
            val icon = when (state) {
                "queued" -> "🕓"
                "processing" -> "👀"
                "completed" -> "✅"
                "failed" -> "❌"
                else -> null
            }
            if (badge.text.toString() != icon.orEmpty()) {
                badge.text = icon.orEmpty()
                badge.contentDescription = icon?.let { "Hermes $state" }
            }
            badge.isVisible = icon != null
            reacted.text = reactions(id).joinToString(" ")
            reacted.isVisible = reacted.text.isNotEmpty()
            author.isVisible = !grouped
            stamp.isVisible = !grouped
            header.isVisible = !grouped || badge.isVisible || reacted.isVisible
            node.setPadding(0, if (grouped) 0 else ui.dp(6), 0, 0)
        }
    }

    private fun updateSelection() {
        selection.removeAllViews()
        val chosen = messages.filter { rows[it.id]?.check?.isChecked == true }
        rows.values.forEach { it.check.isVisible = chosen.isNotEmpty() }
        if (chosen.isEmpty()) return
        fun text() = chosen.joinToString("\n\n") { "${it.author}: ${it.plain}" }
        selection.addView(ui.label("${chosen.size} selected", 14f))
        selection.addView(ui.button("Copy selected") { ui.copy(text()) })
        selection.addView(ui.button("Export selected") { host.save("messages.txt", "text/plain", text().toByteArray()) })
        selection.addView(ui.button("Clear selection") { chosen.forEach { rows[it.id]?.check?.isChecked = false } })
    }

    private fun choose(title: String, choices: List<Pair<String, () -> Unit>>) {
        if (choices.isEmpty()) return host.notify("No matches.")
        ui.dialog(AlertDialog.Builder(context).setTitle(title).setItems(choices.map { it.first }.toTypedArray()) { _, index ->
            if (ui.active()) choices[index].second()
        }.setNegativeButton("Cancel", null))
    }
    private fun showBookmarks() = choose("Jump to bookmark", marks().mapIndexed { index, id ->
        (rows[id]?.message?.plain?.take(60) ?: "Bookmark ${index + 1}") to { host.open(session, id) }
    })
    private var search: Job? = null
    private fun find() {
        search?.cancel()
        val input = EditText(context).apply { hint = "Find in conversation"; setSingleLine() }
        ui.dialog(AlertDialog.Builder(context).setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Search") { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) search = ui.runAction("Search failed.") {
                    val hits = host.api.get("/sessions", mapOf("query" to query, "session" to requireNotNull(session),
                        "scope" to "message")).getJSONArray("matches").objects()
                    currentCoroutineContext().ensureActive()
                    ui.checkActive()
                    choose("Matches", hits.map { hit -> hit.string("text") to { host.open(session, hit.getString("id")) } })
                }
            })
    }

    private fun more(m: ThreadMessage) {
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        if (meta.optBoolean("writable")) choices.add("Reply" to { host.draft("", m.id) })
        choices.add("Copy" to { ui.copy(m.plain) })
        choices.add((if (m.id in marks()) "Remove bookmark" else "Bookmark") to { mark(m.id, null) })
        choices.add("Select" to { rows[m.id]?.check?.toggle() })
        if (m.role == "user" && meta.optBoolean("writable") && m.text.isNotEmpty()) {
            choices.add("Edit and resend" to { host.draft(m.text) })
        }
        choices.add("Copy link" to {
            val base = host.api.origin.trimEnd('/') + WorkspacePolicy.UI_PATH
            ui.copy("$base#session=${Uri.encode(session)}&message=${Uri.encode(m.id)}")
        })
        choices.add("Branch here" to {
            ui.runAction("Could not branch here.") {
                val result = host.api.post("/action", JSONObject().put("action", "branch").put("session", session).put("id", m.id))
                ui.checkActive()
                host.open(result.getString("session"))
            }
            Unit
        })
        for (emoji in listOf("👍", "❤️", "😂", "🎉", "👎")) {
            choices.add((if (emoji in reactions(m.id)) "Remove $emoji" else "React $emoji") to { mark(m.id, emoji) })
        }
        choose("Message actions", choices)
    }

    override fun dispose() = ui.dispose()
}
