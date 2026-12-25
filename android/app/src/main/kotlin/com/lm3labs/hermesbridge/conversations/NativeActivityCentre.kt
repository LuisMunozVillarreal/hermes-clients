package com.lm3labs.hermesbridge.conversations

import android.content.Context
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import androidx.core.view.descendants
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textview.MaterialTextView
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal fun showNativeCommands(host: NativeHost) {
    if (host.scope.isActive) NativeActivityCentre(host).showCommands()
}

internal class NativeActivityCentre(private val host: NativeHost) : NativePanel {
    private val context = host.activity
    private val scope = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
    private val space = (12 * context.resources.displayMetrics.density).toInt()
    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(space, space, space, space)
    }
    override val view = ScrollView(context).apply { addView(root) }
    private val notice = root.label("Loading activity…")
    private val result = root.label("").apply {
        isVisible = false
        setTextIsSelectable(true)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val body = root.stack()
    private var sessions = emptyMap<String, JSONObject>()
    private var snapshot = JSONObject()
    private var commands = emptyList<JSONObject>()
    private var load: Job? = null
    private var online = false
    private var pending = false
    private val controlTag = Any()
    private var screen = 0
    private var render: () -> Unit = ::overview
    private var close: (() -> Unit)? = null

    private fun LinearLayout.stack() = LinearLayout(context).also {
        it.orientation = LinearLayout.VERTICAL
        addView(it, -1, -2)
    }

    private fun LinearLayout.card(block: LinearLayout.() -> Unit) {
        val card = MaterialCardView(context)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space, space, space)
            block()
        }
        card.addView(content)
        addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = space })
    }

    private fun LinearLayout.label(value: String, heading: Boolean = false) = MaterialTextView(context).also {
        it.text = value
        it.textSize = if (heading) 19f else 15f
        it.isAccessibilityHeading = heading
        it.setTextColor(context.getColor(if (heading) R.color.primary else R.color.on_surface))
        it.setPadding(0, if (heading) space else space / 2, 0, space / 2)
        addView(it, -1, -2)
    }

    private fun LinearLayout.button(value: String, control: Boolean = false, click: () -> Unit) =
        MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).also {
            it.text = value
            it.isAllCaps = false
            if (control) {
                it.tag = controlTag
                it.isEnabled = online && !pending
            }
            it.setOnClickListener { if (scope.isActive) click() }
            addView(it, -1, -2)
        }

    private fun LinearLayout.field(title: String, multiline: Boolean = false) = TextInputEditText(context).also {
        it.hint = title
        it.isSingleLine = !multiline
        if (multiline) it.minLines = 3
        it.isSaveEnabled = false
        it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        addView(it, -1, -2)
    }

    private fun LinearLayout.selector(title: String, values: List<String>) = Spinner(context).also {
        it.contentDescription = title
        it.minimumHeight = space * 4
        it.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values)
        addView(it, -1, -2)
    }

    private fun controls() {
        body.descendants.filter { it.tag === controlTag }.forEach { it.isEnabled = online && !pending }
    }

    override fun dispose() = scope.cancel()

    override fun refresh() {
        if (load?.isActive == true) return
        load = scope.launch {
            val titles = async {
                try {
                    host.api.get("/sessions").optJSONArray("sessions").activityRows().associateBy { it.activityString("id") }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { sessions }
            }
            try {
                val data = host.api.get("/activity")
                val rows = data.getJSONObject("sessions")
                sessions = titles.await()
                ensureActive()
                snapshot = rows
                commands = data.optJSONArray("commands").activityRows()
                online = true
                notice.isVisible = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                online = false
                notice.text = "Activity unavailable. Showing last known activity. Tap to retry."
                notice.isVisible = true
                notice.setOnClickListener { refresh() }
            }
            render()
            controls()
        }
    }

    private fun page() {
        screen++
        body.removeAllViews()
        result.isVisible = false
        result.text = ""
        render = {}
        view.scrollTo(0, 0)
    }

    private fun report(text: String) {
        result.text = text
        result.isVisible = true
        view.scrollTo(0, 0)
    }

    private fun act(id: String, action: String, fields: JSONObject = JSONObject(), accepted: () -> Unit = {}) {
        if (!online || pending || id.isBlank()) return
        pending = true
        controls()
        val started = screen
        report("Waiting for Hermes…")
        scope.launch {
            try {
                val reply = host.api.post("/action", fields.put("session", id).put("action", action))
                ensureActive()
                accepted()
                if (started == screen) report(reply.activityString("text").ifEmpty {
                    if (action == "command" || action == "processOutput") "No output returned." else "Request accepted."
                })
                load?.cancel()
                refresh()
                host.refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val message = when {
                    e is NativeFailure && e.uncertain -> "Outcome unknown. Check activity before retrying."
                    e is NativeFailure && e.status == 403 -> "Hermes did not permit this action."
                    else -> "Request failed. Check the thread and connection."
                }
                if (started == screen) report(message) else host.notify(message)
            } finally {
                pending = false
                if (isActive) controls()
            }
        }
    }

    private fun work(id: String) = NativeActivityWork(id, snapshot.optJSONObject(id) ?: JSONObject(), sessions[id])

    private fun overview() {
        body.removeAllViews()
        val items = snapshot.keys().asSequence().map(::work).toList()
        if (items.isEmpty()) {
            body.label("No activity reported.")
            return
        }
        val requests = items.flatMap { it.requests }
        val approvals = requests.count { it.activityString("kind") == "approval" }
        body.label("Running: ${items.count { it.running }} · Requests: ${requests.size} · Approvals: $approvals\n" +
            "Subagents: ${items.sumOf { it.active("agents") }} · Processes: ${items.sumOf { it.active("processes") }}")
        for (group in NativeActivityWork.Group.entries) {
            val rows = items.filter { it.group == group }
            if (rows.isEmpty()) continue
            body.label(group.label, true)
            rows.forEach { row -> body.card {
                button(row.title) { detail(row.id) }
                label(row.summary())
            } }
        }
    }

    private fun detail(id: String) {
        page()
        body.button(if (close == null) "All activity" else "Commands") {
            if (close != null) palette() else {
                page()
                render = ::overview
                overview()
            }
        }
        val title = body.label("", true)
        body.label(id)
        body.button("Open thread") { close?.invoke(); host.open(id) }
        val requests = body.stack()
        val facts = body.stack()
        body.card {
            label("Model and reasoning", true)
            val model = field("Model ID")
            button("Set model", true) {
                val value = model.text.toString().trim()
                if (value.isBlank()) report("Enter a model ID.") else act(id, "model", JSONObject().put("model", value))
            }
            val level = selector("Reasoning level", listOf("Choose level", "none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"))
            button("Set reasoning", true) {
                if (level.selectedItemPosition <= 0) report("Choose a reasoning level.")
                else act(id, "reasoning", JSONObject().put("level", level.selectedItem.toString()))
            }
        }
        var signature = ""
        render = {
            val row = work(id)
            title.text = row.title
            val next = row.data.opt("requests")?.toString() ?: "missing"
            if (signature != next) {
                signature = next
                requests.removeAllViews()
                if (row.data.has("requests") && row.data.isNull("requests")) requests.label("Request details unavailable.")
                row.requests.forEach { item -> requests.card { request(id, item) } }
            }
            facts.removeAllViews()
            facts.card {
                label(row.metrics())
                if (row.running) button("Stop turn", true) { act(id, "stop") }
                button("Compress", true) { act(id, "compress") }
            }
            resources(facts, row, true)
            resources(facts, row, false)
        }
        render()
    }

    private fun resources(container: LinearLayout, row: NativeActivityWork, process: Boolean) {
        val items = row.data.optJSONArray(if (process) "processes" else "agents")
        val kind = if (process) "Processes" else "Subagents"
        container.label("$kind · ${items?.length() ?: "Unknown"}", true)
        for (item in items.activityRows()) container.card {
            val handle = item.activityString("id")
            val status = item.activityString("status").ifBlank { "Unknown" }
            label(item.activityString("title").ifBlank { handle })
            label("$handle · $status")
            if (handle.isBlank()) return@card
            fun send(action: String) = act(row.id, action, JSONObject().put("id", handle))
            if (process) button("Output", true) { send("processOutput") }
            if (status.lowercase() !in setOf("completed", "finished", "failed", "exited", "stopped", "cancelled", "killed", "done")) {
                if (process) button("Stop process", true) { send("stopProcess") }
                else button("Stop subagent", true) { send("stopAgent") }
            }
        }
    }

    private fun LinearLayout.request(session: String, item: JSONObject) {
        val id = item.activityString("id")
        val kind = item.activityString("kind")
        val text = item.activityString("text")
        label(if (kind == "approval") "Approval" else "Question", true)
        if (text.isNotBlank()) label(text)
        when {
            kind == "approval" && id.isNotBlank() && text.isNotBlank() -> {
                val options = item.optJSONArray("choices").activityStrings()
                for ((decision, caption) in listOf("once" to "Allow once", "deny" to "Deny")) {
                    if (decision in options) button(caption, true) {
                        act(session, "approve", JSONObject().put("id", id).put("decision", decision))
                    }
                }
            }
            kind == "clarify" && id.isNotBlank() -> {
                val questions = item.optJSONArray("questions").activityRows().ifEmpty { listOf(item) }
                val read = questions.mapIndexed { i, q -> question(q, i) }
                button("Submit answers", true) {
                    val answers = read.map { it() }
                    when {
                        answers.any { it.isBlank() } -> report("Answer each question before submitting.")
                        answers.any { it.length > 16384 } -> report("Each answer must be at most 16,384 characters.")
                        else -> act(session, "clarify", JSONObject().put("id", id).put("answers", JSONArray(answers)))
                    }
                }
            }
            else -> label("Request details unavailable.")
        }
    }

    private fun LinearLayout.question(item: JSONObject, index: Int): () -> String {
        label(item.activityString("question").ifBlank { "Question ${index + 1}" })
        val multiple = item.optBoolean("multi_select")
        val group = RadioGroup(context)
        addView(group)
        val choices = item.optJSONArray("choices").activityStrings().map { choice ->
            val option = if (multiple) MaterialCheckBox(context) else MaterialRadioButton(context)
            option.id = View.generateViewId()
            option.text = choice
            group.addView(option)
            option
        }
        val other = field(if (choices.isEmpty()) "Your answer" else "Other answer", true)
        if (!multiple) {
            group.setOnCheckedChangeListener { _, id -> if (id != View.NO_ID) other.text?.clear() }
            other.doAfterTextChanged { if (!it.isNullOrEmpty()) group.clearCheck() }
        }
        return { (choices.filter { it.isChecked }.map { it.text.toString() } + other.text.toString().trim())
            .filter { it.isNotBlank() }.joinToString() }
    }

    private val preferences by lazy { context.getSharedPreferences("activity.${host.account}", Context.MODE_PRIVATE) }
    private fun saved(key: String) = runCatching { JSONArray(preferences.getString(key, "[]") ?: "[]") }.getOrDefault(JSONArray())
    private fun save(key: String, values: List<*>) {
        preferences.edit().putString(key, JSONArray(values).toString()).apply()
    }
    private val commandSession = host.session

    fun showCommands() {
        val dialog = MaterialAlertDialogBuilder(context).setView(view).setNegativeButton("Close", null).create()
        close = { dialog.dismiss() }
        dialog.setOnDismissListener { dispose() }
        palette()
        dialog.show()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (isActive) {
                    refresh()
                    delay(15000)
                }
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
        }
    }

    private fun insert(text: String) {
        page()
        body.label("Replace draft?", true)
        body.label("This will replace the current message text.")
        body.label(text)
        body.button("Keep draft") { close?.invoke() }
        body.button("Replace draft") {
            if (commandSession != host.session) report("The conversation changed. Reopen Commands.")
            else { close?.invoke(); host.draft(text) }
        }
    }

    private fun command(value: String) {
        val text = value.trim()
        val name = text.substringBefore(' ')
        if (!Regex("""/[^/\s]+(?: [^\r\n]*)?""").matches(text) || name.lowercase() in listOf("/approve", "/deny")) {
            return report("Enter a slash command. Review approvals in Activity.")
        }
        val session = commandSession ?: return insert(text)
        act(session, "command", JSONObject().put("text", text)) {
            if (commands.any { it.activityString("name") == name }) {
                save("history", (listOf(name) + saved("history").activityStrings()).distinct().take(20))
            }
        }
    }

    private fun palette(initial: String = "") {
        page()
        body.label("Commands", true)
        body.button("Activity") { close?.invoke(); host.activityCentre() }
        body.button("Templates") { templates() }
        commandSession?.let { id ->
            body.button("Thread details") { detail(id) }
            body.button("Schedules") { schedules() }
        }
        val query = body.field("Command or search")
        query.setText(initial)
        body.button(if (commandSession == null) "Insert" else "Run", commandSession != null) {
            command(query.text.toString())
        }
        val tabs = LinearLayout(context)
        body.addView(android.widget.HorizontalScrollView(context).apply { addView(tabs) })
        val list = body.stack()
        var filter = "All"
        fun draw() {
            list.removeAllViews()
            val favorites = saved("favorites").activityStrings()
            val term = query.text.toString().trimStart().lowercase()
            val matches = commands.filter {
                val name = it.activityString("name").lowercase()
                if (term.startsWith('/')) name.startsWith(term.takeWhile { c -> !c.isWhitespace() })
                else term in "$name ${it.activityString("description").lowercase()}"
            }
            val selected = when (filter) {
                "History" -> saved("history").activityStrings()
                "Favorites" -> favorites
                else -> null
            }
            val items = selected?.mapNotNull { name -> matches.find { it.activityString("name") == name } } ?: matches
            if (items.isEmpty()) list.label("No matching commands.")
            for (item in items) list.card {
                val name = item.activityString("name")
                button(name) {
                    query.setText("$name ")
                    query.setSelection(query.length())
                    query.requestFocus()
                    view.scrollTo(0, 0)
                }
                label(listOf("description", "usage").map { item.activityString(it) }.filter { it.isNotBlank() }.joinToString("\n"))
                val favorite = name in favorites
                button(if (favorite) "Unfavorite $name" else "Favorite $name") {
                    save("favorites", if (favorite) favorites - name else favorites + name)
                    draw()
                }
            }
        }
        for (name in listOf("All", "Favorites", "History")) {
            tabs.button(name) {
                filter = name
                query.setText("")
                tabs.descendants.forEach { it.isSelected = (it as MaterialButton).text.toString() == filter }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                isSelected = name == filter
            }
        }
        query.doAfterTextChanged { draw() }
        render = ::draw
        draw()
    }

    private fun templates() {
        page()
        body.label("Prompt templates", true)
        body.button("Commands") { palette() }
        body.label("Saved on this device. Saving an existing name replaces its prompt.")
        val name = body.field("Template name")
        val prompt = body.field("Prompt", true)
        val items = saved("templates").activityRows()
        body.button("Save template") {
            val title = name.text.toString().trim()
            val text = prompt.text.toString()
            if (title.isBlank() || text.isBlank()) return@button report("Enter a template name and prompt.")
            val entry = JSONObject().put("name", title).put("text", text)
            save("templates", listOf(entry) + items.filterNot { it.activityString("name") == title })
            templates()
        }
        for (entry in items) body.card {
            val title = entry.activityString("name")
            val text = entry.activityString("text")
            label(title, true)
            label(text)
            button("Use prompt") { insert(text) }
            button("Edit") {
                name.setText(title)
                prompt.setText(text)
                prompt.requestFocus()
                view.scrollTo(0, 0)
            }
            button("Delete") { save("templates", items - entry); templates() }
        }
    }

    private fun schedules() {
        page()
        body.label("Scheduled tasks", true)
        body.button("Commands") { palette() }
        body.button("List schedules", true) { command("/cron list --all") }
        body.label("Hermes may restrict schedule changes to the owning client.")
        val mode = body.selector("Schedule action", listOf("Add", "Edit", "Pause", "Resume", "Run", "Remove"))
        val job = body.field("Job ID").apply { isVisible = false }
        val schedule = body.field("Schedule, e.g. every 2h")
        val prompt = body.field("Scheduled prompt")
        mode.onItemSelectedListener = NativeActivitySelection { index ->
            job.isVisible = index != 0
            schedule.isVisible = index < 2
            prompt.isVisible = index < 2
        }
        body.button("Review command") {
            val action = mode.selectedItem.toString().lowercase()
            val id = job.text.toString()
            val expression = schedule.text.toString().trim()
            val text = prompt.text.toString().trim()
            val args = mutableListOf("/cron", action)
            if (action != "add") {
                if (!id.matches(Regex("[a-zA-Z0-9_][a-zA-Z0-9_.-]*"))) return@button report("Enter a job ID from the list.")
                args.add(id)
            }
            if (action == "add" && (expression.isEmpty() || text.isEmpty())) return@button report("Enter a schedule and a prompt.")
            if (action == "edit" && expression.isEmpty() && text.isEmpty()) return@button report("Enter a new schedule or prompt.")
            if (action == "add" || action == "edit") {
                fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
                if (action == "edit" && expression.isNotEmpty()) args.add("--schedule")
                if (expression.isNotEmpty()) args.add(quote(expression))
                if (text.isNotEmpty()) args.addAll(listOf("--prompt", quote(text)))
            }
            palette(args.joinToString(" "))
        }
    }
}

private class NativeActivitySelection(private val selected: (Int) -> Unit) : android.widget.AdapterView.OnItemSelectedListener {
    override fun onItemSelected(parent: android.widget.AdapterView<*>, view: View?, position: Int, id: Long) = selected(position)
    override fun onNothingSelected(parent: android.widget.AdapterView<*>) = Unit
}
