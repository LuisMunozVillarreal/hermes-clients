package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.DateFormat
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.lm3labs.hermesbridge.R
import java.io.FileOutputStream
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import org.json.JSONObject

internal class NativeComposer(private val host: NativeHost) : NativeEditor {
    private val context = host.activity
    private val session = host.session
    private val account = host.account
    private val box = NativeComposerBox(host)
    private val ui = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
    private val ready = CompletableDeferred<Unit>()
    private var value = ComposerDraft()
    private var locked = false
    private var pending = false
    private var paused = false
    private var foregroundEpoch = 0L
    private var silence = 3
    private var running = false
    private var mode = "queue"
    private var recording: NativeComposerVoice? = null
    private var permission = 0
    private var refreshJob: Job? = null
    private var dialog: Dialog? = null
    private var items = emptyList<ComposerItem>()
    private val current get() = ui.isActive && host.account == account && host.session == session
    private val editable get() = current && ready.isCompleted && !locked && !pending
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun label() = TextView(context).apply { setTextColor(context.getColor(R.color.on_surface_variant)) }
    private fun button(title: String, click: () -> Unit) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        text = title
        isAllCaps = false
        minWidth = dp(48)
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        setTextColor(context.getColor(R.color.primary))
        setOnClickListener { if (current) click() }
    }
    private fun strip(line: LinearLayout) = HorizontalScrollView(context).apply { addView(line) }
    private val status = label()
    private val chips = row()
    private val input = EditText(context).apply {
        hint = "Message"
        maxLines = 4
        isSaveEnabled = false
        setTextColor(context.getColor(R.color.on_surface))
        setHintTextColor(context.getColor(R.color.on_surface_variant))
    }
    private val attach = button("+") { host.pickFiles() }.apply { contentDescription = "Attach files" }
    private val clock = button("Schedule") { schedule() }
    private val busy = icon { modes() }
    private fun icon(click: () -> Unit) = ImageButton(context, null, android.R.attr.borderlessButtonStyle).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setPadding(dp(12), dp(12), dp(12), dp(12))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { if (current && isEnabled) click() }
    }

    private fun ImageButton.symbol(description: String, path: String) {
        if (contentDescription == description) return
        contentDescription = description
        val shape = android.graphics.drawable.shapes.PathShape(androidx.core.graphics.PathParser.createPathFromPathData(path), 24f, 24f)
        setImageDrawable(android.graphics.drawable.ShapeDrawable(shape).apply {
            intrinsicWidth = dp(24)
            intrinsicHeight = dp(24)
            paint.color = context.getColor(R.color.primary)
        })
    }
    private val quick = button("Quick voice") { voice() }
    private val seconds = button("Silence: 3 s") { chooseSilence() }
    private val outbox = button("Outbox") { review() }.apply { isVisible = false }
    private val mic = icon {
        if (recording == null) begin(false) else finish(sendNow = true)
    }
    private val send = button("Send") { submit() }
    private val elapsed = label()
    private val level = ComposerSoundBars(context)
    private val pauseVoice = icon {
        val note = recording ?: return@icon
        try {
            note.togglePause()
            level.sample(0)
            controls()
        } catch (_: RuntimeException) {
            finish()
            host.notify("Microphone interrupted. Check your draft.")
        }
    }
    private val cancelVoice = icon { finish(discard = true) }.apply {
        symbol("Cancel voice note", "M5 3L12 10L19 3L21 5L14 12L21 19L19 21L12 14L5 21L3 19L10 12L3 5Z")
    }
    private val cancelQuick = button("Cancel") { finish(discard = true) }
    private val sendNow = button("Send now") { finish(sendNow = true) }
    private val model = button("—") { chooseModel() }.apply { contentDescription = "Change model" }
    private val reasoning = button("—") { chooseReasoning() }.apply { contentDescription = "Change reasoning" }
    override val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(context.getColor(R.color.panel))
        setPadding(dp(6), 0, dp(6), 0)
        addView(status)
        addView(strip(chips))
        addView(strip(row().apply {
            addView(model); addView(reasoning); addView(outbox); addView(quick); addView(seconds); addView(clock)
        }))
        addView(row().apply {
            addView(attach)
            addView(busy)
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(elapsed)
            addView(level, LinearLayout.LayoutParams(0, dp(36), 1f))
            addView(pauseVoice); addView(cancelVoice)
            addView(sendNow); addView(cancelQuick); addView(send); addView(mic)
        })
    }

    init {
        controls()
        input.doAfterTextChanged {
            if (editable && value.text != it.toString()) change(value.copy(text = it.toString()), render = false)
        }
        ui.coroutineContext[Job]?.invokeOnCompletion {
            android.os.Handler(context.mainLooper).post { finish(discard = true) }
        }
        ui.launch {
            try {
                val state = box.read()
                silence = state.silence
                mode = state.busyMode
                value = state.draft(session)
                render()
                ready.complete(Unit)
                controls()
                combine(NativeComposerBox.changes, NativeComposerBox.active) { _, active -> active }.collect { active ->
                    items = box.read().pending
                    val review = items.any { it.status != "queued" && it.id != active }
                    outbox.isVisible = items.isNotEmpty()
                    outbox.text = "Outbox (${items.size})" + if (review) " · Review" else ""
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { storageError() }
        }
    }

    private fun controls() {
        val free = editable && recording == null
        input.isEnabled = free
        listOf(attach, clock, busy, quick, seconds).forEach { it.isEnabled = free }
        mic.isEnabled = editable && recording?.quick != true
        send.isEnabled = free && (value.text.isNotBlank() || value.files.isNotEmpty())
        send.alpha = if (send.isEnabled) 1f else 0.45f
        busy.symbol("Delivery mode: ${mode.replaceFirstChar { it.uppercase() }}", when (mode) {
            "steer" -> "M3 20V11Q3 6 8 6H14V2L22 8L14 14V10H9Q7 10 7 12V20Z"
            "interrupt" -> "M13 2L4 14H11L10 22L20 9H13Z"
            else -> "M3 5H21V8H3Z M3 11H17V14H3Z M3 17H13V20H3Z"
        })
        seconds.text = "Silence: $silence s"
        status.isVisible = locked
        status.text = if (locked) "This chat is read-only." else ""
        model.isEnabled = free && session != null
        reasoning.isEnabled = model.isEnabled
        val note = recording
        listOf(input, attach, busy, send).forEach { it.isVisible = note == null }
        listOf(elapsed, level, pauseVoice).forEach { it.isVisible = note != null }
        sendNow.isVisible = note?.quick == true
        cancelQuick.isVisible = sendNow.isVisible
        cancelVoice.isVisible = note?.quick == false
        mic.isVisible = !sendNow.isVisible
        mic.symbol(if (note == null) "Record voice note" else "Send voice note",
            "M9 5A3 3 0 0 1 15 5V11A3 3 0 0 1 9 11Z M5 10H7V11A5 5 0 0 0 17 11V10H19V11A7 7 0 0 1 13 18V22H11V18A7 7 0 0 1 5 11Z")
        if (note?.paused == true) pauseVoice.symbol("Resume voice note", "M6 3L21 12L6 21Z")
        else pauseVoice.symbol("Pause voice note", "M5 4H10V20H5Z M14 4H19V20H14Z")
    }

    private fun render() {
        if (value.text != input.text.toString()) {
            input.setText(value.text)
            input.setSelection(input.length())
        }
        chips.removeAllViews()
        fun chip(name: String, remove: () -> Unit) {
            chips.addView(button("$name ×") { if (editable && recording == null) remove() }.apply {
                contentDescription = "Remove $name"
            })
        }
        value.reply?.let { chip("Reply to $it") { change(value.copy(reply = null)) } }
        value.at?.let { chip(java.text.DateFormat.getDateTimeInstance().format(Date(it * 1000))) { change(value.copy(at = null)) } }
        for (ref in value.files) chip(ref.name) { change(value.copy(files = value.files - ref)) }
        controls()
    }

    private fun storageError() {
        if (current) host.notify("Local storage failed. Check the outbox before resending.")
    }

    private fun persist(block: suspend () -> Unit) {
        // Accepted edits survive panel replacement. Never publish an old panel's result to a new one.
        host.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { block() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { storageError() }
        }
    }

    private fun change(next: ComposerDraft, render: Boolean = true) {
        value = next
        persist { box.save(session, next) }
        if (render) render() else controls()
    }

    override fun draft(text: String, reply: String?) {
        ui.launch {
            ready.await()
            if (!editable || recording != null) return@launch
            change(value.copy(text = if (reply != null && text.isEmpty()) value.text else text, reply = reply ?: value.reply))
            input.requestFocus()
        }
    }

    override fun refresh() {
        val id = session ?: return
        if (!current || refreshJob?.isActive == true) return
        refreshJob = ui.launch {
            supervisorScope {
                launch sessions@{
                    val rows = runCatching { host.api.get("/sessions", mapOf("session" to id)).getJSONArray("sessions") }.getOrNull() ?: return@sessions
                    if (!current) return@sessions
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        if (row.optString("id") == id) {
                            locked = row.optBoolean("closed") || !row.optBoolean("writable", true)
                            if (locked) finish()
                            controls()
                            break
                        }
                    }
                }
                launch {
                    val activity = runCatching { host.api.get("/activity").getJSONObject("sessions") }.getOrNull() ?: return@launch
                    if (current) {
                        val details = activity.optJSONObject(id)
                        running = details?.optBoolean("running") == true
                        fun field(key: String) = (details?.opt(key) as? String)?.takeIf { it.isNotBlank() } ?: "—"
                        model.text = field("model")
                        reasoning.text = field("reasoningEffortWire").takeUnless { it == "—" } ?: field("reasoningEffort")
                        controls()
                    }
                }
            }
        }
    }

    private fun show(next: Dialog) {
        dialog?.dismiss()
        dialog = next
        next.show()
    }

    private fun chooseModel() {
        val field = EditText(context).apply {
            hint = "Model ID"
            setSingleLine()
            setText(model.text.takeUnless { it == "—" })
            selectAll()
        }
        show(AlertDialog.Builder(context).setTitle("Model").setView(field)
            .setPositiveButton("Apply") { _, _ ->
                val id = field.text.toString().trim()
                if (id.isNotBlank()) setting("model", "model", id)
            }.setNegativeButton("Cancel", null).create())
    }

    private fun chooseReasoning() {
        val levels = arrayOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
        show(AlertDialog.Builder(context).setTitle("Reasoning").setItems(levels) { _, i ->
            setting("reasoning", "level", levels[i])
        }.create())
    }

    private fun setting(action: String, key: String, selected: String) {
        if (!editable || session == null) return
        pending = true
        controls()
        ui.launch {
            try {
                host.api.post("/action", JSONObject().put("session", session).put("action", action).put(key, selected))
                if (current) {
                    refreshJob?.cancel()
                    host.refresh()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (current) host.notify("Could not confirm $action. Check before retrying.") }
            finally {
                pending = false
                if (current) controls()
            }
        }
    }

    private fun modes() {
        val modes = arrayOf("Queue", "Steer", "Interrupt")
        show(AlertDialog.Builder(context).setItems(modes) { _, i ->
            val selected = modes[i].lowercase()
            mode = selected
            persist { box.busyMode(selected) }
            controls()
        }.create())
    }

    private fun chooseSilence() {
        val picker = NumberPicker(context).apply { minValue = 1; maxValue = 30; value = silence }
        show(AlertDialog.Builder(context).setTitle("Seconds of silence before auto-send").setView(picker)
            .setPositiveButton("Apply") { _, _ ->
                picker.clearFocus()
                silence = picker.value
                persist { box.silence(picker.value) }
                controls()
            }.setNegativeButton("Cancel", null).create())
    }

    private fun schedule() {
        val date = Calendar.getInstance().apply { value.at?.let { timeInMillis = it * 1000 } ?: add(Calendar.HOUR_OF_DAY, 1) }
        show(DatePickerDialog(context, { _, year, month, day ->
            show(TimePickerDialog(context, { _, hour, minute ->
                date.set(year, month, day, hour, minute, 0)
                if (editable) change(value.copy(at = date.timeInMillis / 1000))
            }, date[Calendar.HOUR_OF_DAY], date[Calendar.MINUTE], DateFormat.is24HourFormat(context)))
        }, date[Calendar.YEAR], date[Calendar.MONTH], date[Calendar.DAY_OF_MONTH]))
    }

    private fun review() {
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        for (item in items) {
            val active = NativeComposerBox.active.value == item.id
            val uncertain = !active && item.status in setOf("sending", "uncertain")
            val state = if (uncertain) "Delivery uncertain. Check chat first." else item.status
            val preview = item.draft.text.take(100).ifBlank { item.draft.files.firstOrNull()?.name.orEmpty() }
            list.addView(label().apply { text = "${item.session ?: "New chat"}: $state · $preview" })
            fun resolve(retry: Boolean) {
                dialog?.dismiss()
                persist { box.resolve(item, retry); drainNativeOutbox(host) }
            }
            if (!active) list.addView(row().apply {
                addView(button(if (item.draft.expired()) "Send now" else "Retry") {
                    if (!uncertain) resolve(true) else show(AlertDialog.Builder(context)
                        .setMessage("This message may already have been sent. Check the conversation first.")
                        .setPositiveButton("Send again anyway") { _, _ -> resolve(true) }
                        .setNegativeButton("Cancel", null).create())
                })
                addView(button("Discard") { resolve(false) })
            })
        }
        show(AlertDialog.Builder(context).setTitle("Outbox").setView(ScrollView(context).apply { addView(list) })
            .setNegativeButton("Close", null).create())
    }

    private fun submit() {
        if (!editable || recording != null) return
        val raw = value.text.trim()
        val directive = raw.takeWhile { !it.isWhitespace() }.lowercase()
            .takeIf { it in setOf("/queue", "/steer", "/interrupt") }
        val draft = if (directive == null) value else value.copy(text = raw.drop(directive.length).trimStart())
        val text = draft.text.trim()
        val selected = if (running) directive?.drop(1) ?: mode else "queue"
        when {
            text.isEmpty() && draft.files.isEmpty() -> return
            draft.text.length > 65536 -> host.notify("Split the message into shorter parts.")
            draft.expired() -> host.notify("Select a future time.")
            text.startsWith('/') && session == null -> host.notify("Open a conversation before running a command.")
            text.startsWith('/') && (draft.files.isNotEmpty() || draft.reply != null || draft.at != null) ->
                host.notify("Remove attachments, replies and scheduling before running a command.")
            text.startsWith('/') -> command(text)
            selected != "queue" && draft.files.any { !it.voice } -> host.notify("Choose Queue for file attachments.")
            else -> enqueue(draft, clear = true, quickVoice = false, selected = selected)
        }
    }

    private fun command(text: String) {
        pending = true
        controls()
        ui.launch {
            try {
                val payload = JSONObject().put("session", session).put("action", "command").put("text", text)
                val response = host.api.post("/action", payload)
                if (!current) return@launch
                change(ComposerDraft())
                show(AlertDialog.Builder(context).setMessage(response.optString("text").ifBlank { "Command received." })
                    .setPositiveButton("OK", null).create())
                host.refresh()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current) host.notify(if (e is NativeFailure && !e.uncertain) "Command failed. Check your connection."
                    else "Command delivery uncertain. Check before repeating.")
            } finally {
                pending = false
                if (current) controls()
            }
        }
    }

    private fun enqueue(draft: ComposerDraft, clear: Boolean, quickVoice: Boolean, selected: String = if (running) mode else "queue") {
        val epoch = foregroundEpoch
        pending = true
        controls()
        persist {
            val item = try {
                box.enqueue(session, draft, selected, clear)
            } finally {
                pending = false
                if (current) controls()
            }
            if (current && clear) {
                value = ComposerDraft()
                render()
            }
            flushComposer(host) { accepted ->
                if (quickVoice && epoch == foregroundEpoch && accepted.id == item.id && current && !paused && recording == null) {
                    context.moveTaskToBack(true)
                }
            }
        }
    }

    override fun stage(uris: List<Uri>) {
        ui.launch {
            ready.await()
            if (!editable || recording != null || uris.isEmpty()) return@launch
            if (uris.size > 16 - value.files.size) {
                host.notify("Attach at most 16 files per message.")
                return@launch
            }
            pending = true
            controls()
            val added = mutableListOf<ComposerFile>()
            try {
                withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    for (uri in uris) {
                        require(uri.scheme == "content")
                        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }?.substringAfterLast('/')?.substringAfterLast('\\')?.take(255).orEmpty().ifBlank { "attachment" }
                        val mime = resolver.getType(uri) ?: "application/octet-stream"
                        val limit = (if (mime.startsWith("image/")) 25 else 32) * 1024 * 1024
                        val ref = ComposerFile(name, mime)
                        added.add(ref)
                        requireNotNull(resolver.openInputStream(uri)).use { source ->
                            FileOutputStream(box.file(ref)).use { output ->
                                var total = 0
                                val buffer = ByteArray(65536)
                                while (true) {
                                    ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= limit)
                                    output.write(buffer, 0, count)
                                }
                                require(total > 0)
                                output.fd.sync()
                            }
                        }
                    }
                }
                if (!current || locked) return@launch
                change(value.copy(files = value.files + added))
                added.clear()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (current) host.notify("Could not attach files. Check access and size (25 MiB per image, 32 MiB per file).")
            } finally {
                pending = false
                if (current) controls()
                if (added.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
                    added.forEach { runCatching { box.file(it).delete() } }
                }
            }
        }
    }

    override fun voice() = begin(true)

    private fun begin(auto: Boolean) {
        val request = ++permission
        ui.launch {
            ready.await()
            if (request != permission || paused || !editable || recording != null) return@launch
            if (value.files.size >= 16) {
                host.notify("Remove an attachment before recording.")
                return@launch
            }
            host.microphone {
                if (request != permission || paused || !editable || recording != null) return@microphone
                try {
                    val output = box.file(ComposerFile("voice", "audio/mp4"))
                    val note = NativeComposerVoice(context, auto, silence, output)
                    recording = note
                    elapsed.text = "0:00"
                    level.sample(0)
                    note.start(ui, { time, peak ->
                        elapsed.text = "%d:%02d".format(time / 60, time % 60)
                        level.sample(peak)
                    }) { sendNow ->
                        if (recording === note) finish(sendNow = sendNow && current && !paused && !locked)
                    }
                    controls()
                    if (auto) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } catch (_: Exception) {
                    finish(discard = true)
                    host.notify("Could not record. Check microphone access.")
                }
            }
        }
    }

    private fun finish(sendNow: Boolean = false, discard: Boolean = false) {
        val note = recording ?: return
        recording = null
        val ref = note.finish(discard)
        controls()
        when {
            discard -> return
            ref == null -> host.notify("Could not save the recording.")
            sendNow && editable -> enqueue(ComposerDraft(files = listOf(ref)), clear = false, quickVoice = note.quick)
            else -> change(value.copy(files = value.files + ref))
        }
    }

    override fun pause() {
        paused = true
        foregroundEpoch++
        permission++
        finish()
    }

    override fun resume() { paused = false }

    override fun dispose() {
        permission++
        dialog?.dismiss()
        finish(discard = true)
        ui.cancel()
    }
}