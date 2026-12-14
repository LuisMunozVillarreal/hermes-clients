package com.lm3labs.hermesbridge.ui

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.style.ReplacementSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.inSpans
import androidx.core.text.scale
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.archive.ArchiveError
import com.lm3labs.hermesbridge.archive.ArchiveFailure
import com.lm3labs.hermesbridge.archive.AttemptStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Private acknowledged detail never enters copyable diagnostics. */
class HistoryPanel(
    private val activity: ComponentActivity,
    host: LinearLayout,
    private val store: AttemptStore = AttemptStore(activity.applicationContext),
    private val retry: (String) -> Unit,
) {
    private val scroll = host.parent as? ScrollView
    private val controls = column()
    private val search = TextInputEditText(activity)
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = backToHistory()
    }
    private val backButton = object : MaterialButton(activity) {
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            back.isEnabled = isVisible
        }
    }
    private val rows = column()
    private val localTime = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss.SSS z").withZone(ZoneId.systemDefault())
    private var category: String? = null
    private var outcome: String? = null
    private var query = ""
    private var selected: String? = null
    private var offset = 0
    private var detailOffset = 0
    private val previousOffsets = mutableListOf<Int>()
    private var listScroll = 0
    private var scrollTarget: Int? = null
    private data class Page(val attempts: List<JsonObject>, val next: Int?, val emptyHistory: Boolean = false)
    private data class Display(val page: Page, val attempt: JsonObject?, val details: List<JsonObject>, val moreDetails: Boolean)
    private var job: Job? = null
    private var previous: Display? = null

    init {
        val narrow = activity.resources.configuration.run { screenWidthDp / fontScale < 300 }
        val header = if (narrow) column() else row()
        header.addView(text(activity.getString(R.string.nav_synced), 30, medium = true).apply {
            isAccessibilityHeading = true
        }, if (narrow) fullWidth() else LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(button("Clear local history", ::confirmClear).apply {
            setTextColor(ink(R.color.error))
            setPaddingRelative(dp(8), dp(8), dp(4), dp(8))
        }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        controls.addView(header)
        controls.addView(text("Last 30 days  ·  Encrypted on this device", 14, R.color.on_surface_variant))
        search.apply {
            hint = "Search names or numbers"
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) dismissKeyboard()
                action == EditorInfo.IME_ACTION_SEARCH
            }
            setBackgroundResource(R.drawable.bridge_panel)
            setTextColor(ink(R.color.on_surface))
            setHintTextColor(ink(R.color.on_surface_variant))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.history_search, 0, 0, 0)
            compoundDrawablePadding = dp(12)
            setPaddingRelative(dp(16), dp(12), dp(12), dp(12))
            minHeight = dp(52)
            textSize = 16f
            doAfterTextChanged { query = it.toString(); resetPage() }
        }
        controls.addView(search, fullWidth(18))
        val filters = if (narrow) column() else row()
        controls.addView(filters.apply {
            addView(filter("All categories", listOf("calls", "sms")) { category = it },
                if (narrow) fullWidth() else LayoutParams(0, WRAP_CONTENT, 1f))
            addView(filter("All outcomes", listOf(
                "successful", "up_to_date", "partial", "failed", "cancelled", "interrupted", "retry_waiting",
            )) { outcome = it }, if (narrow) fullWidth() else LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        }, fullWidth(6))
        host.addView(controls)
        activity.onBackPressedDispatcher.addCallback(activity, back)
        host.addView(backButton.apply {
            isVisible = false
            styleButton()
            text = "Back to history"
            setIconResource(R.drawable.ic_vpn_back)
            setOnClickListener { backToHistory() }
        }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        host.addView(rows)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    // Don't cancel an in-flight scan of a large encrypted history on each tick.
                    if (job?.isActive != true) refresh()
                    delay(2_000)
                }
            }
        }
    }

    private fun filter(all: String, values: List<String>, select: (String?) -> Unit) = MaterialButton(activity).apply {
        styleButton()
        iconGravity = MaterialButton.ICON_GRAVITY_END
        setIconResource(R.drawable.history_dropdown)
        iconPadding = dp(4)
        insetTop = dp(4)
        insetBottom = dp(4)
        cornerRadius = dp(14)
        setPaddingRelative(dp(12), dp(8), dp(10), dp(8))
        fun update(value: String?) {
            val tint = ink(if (value == null) R.color.on_surface else R.color.on_primary_container)
            setTextColor(tint)
            iconTint = ColorStateList.valueOf(tint)
            backgroundTintList = ColorStateList.valueOf(ink(if (value == null) R.color.surface_container else R.color.primary_container))
            text = if (value == null) all else buildSpannedString { token(value) }
            contentDescription = value?.let { label(it) }
        }
        update(null)
        setOnClickListener {
            dismissKeyboard()
            val choices = listOf(all) + values.map(::label)
            MaterialAlertDialogBuilder(activity).setTitle(all).setItems(choices.toTypedArray()) { _, position ->
                val value = values.getOrNull(position - 1)
                update(value)
                select(value)
                resetPage()
            }.show()
        }
    }

    private fun dismissKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
    }

    private fun confirmClear() {
        dismissKeyboard()
        MaterialAlertDialogBuilder(activity).setTitle("Clear local history?")
            .setMessage("This removes attempts and their details from this device. The receiver archive and sync identity will not change.")
            .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.clear() }
                        selected = null
                        resetPage()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e is ArchiveFailure && e.reason == ArchiveError.BUSY) {
                            MaterialAlertDialogBuilder(activity).setTitle("History not cleared")
                                .setMessage("Wait for active work to finish or cancel it before clearing history. Nothing was erased.")
                                .setPositiveButton(android.R.string.ok, null).show()
                        } else showError()
                    }
                }
            }.show()
    }

    private fun resetPage() {
        offset = 0
        previousOffsets.clear()
        navigate()
    }

    private fun backToHistory() {
        selected = null
        navigate(listScroll)
    }

    private fun navigate(y: Int = 0) {
        scrollTarget = y
        previous = null
        refresh()
    }

    private fun showError() {
        previous = null
        controls.isVisible = selected == null
        backButton.isVisible = selected != null
        rows.removeAllViews()
        val message = "Encrypted history unavailable. Nothing was erased. Retry when device storage is available."
        rows.addView(text(message, 15, R.color.error), fullWidth(20))
    }

    fun refresh() {
        job?.cancel()
        val categoryNow = category
        val outcomeNow = outcome
        val queryNow = query
        val id = selected
        val start = offset
        val recordStart = detailOffset
        job = activity.lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val attempt = id?.let { store.attempt(it) }
                    if (id == null || attempt == null) {
                        Display(readPage(start, categoryNow, outcomeNow, queryNow), null, emptyList(), false)
                    } else {
                        val details = store.detailPage(id, recordStart)
                        val more = details.size == 100 && store.detailPage(id, recordStart + 100).isNotEmpty()
                        Display(Page(emptyList(), null), attempt, details, more)
                    }
                }
                if (data == previous) return@launch
                rows.removeAllViews()
                controls.isVisible = data.attempt == null
                backButton.isVisible = data.attempt != null
                if (data.attempt == null) {
                    if (id != null) scrollTarget = listScroll // The selected attempt expired.
                    selected = null
                    timeline(data.page)
                } else {
                    detail(data.attempt, data.details, data.moreDetails)
                }
                previous = data
                scrollTarget?.let { y -> scroll?.doOnNextLayout { it.scrollTo(0, y) } }
                scrollTarget = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showError()
            }
        }
    }

    private fun timeline(page: Page) {
        if (page.attempts.isEmpty()) {
            val (title, message) = when {
                page.emptyHistory -> "No history yet" to "Sync attempts and acknowledged changes will appear here."
                offset > 0 -> "No more attempts" to "Go back to see earlier results."
                else -> "No matching attempts" to "Try another name or number, or change the filters."
            }
            rows.addView(ImageView(activity).apply {
                setImageResource(if (page.emptyHistory) R.drawable.ic_history_24 else R.drawable.history_search)
                imageTintList = ColorStateList.valueOf(ink(R.color.primary))
                setBackgroundResource(R.drawable.bridge_panel)
                backgroundTintList = ColorStateList.valueOf(ink(R.color.primary_container))
                setPadding(dp(14))
            }, LayoutParams(dp(58), dp(58)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(54) })
            rows.addView(text(title, 20, medium = true).apply { gravity = Gravity.CENTER }, fullWidth(16))
            rows.addView(text(message, 15, R.color.on_surface_variant).apply {
                gravity = Gravity.CENTER
                setPadding(dp(22), 0, dp(22), 0)
            }, fullWidth(6))
        }
        val time = DateFormat.getTimeFormat(activity)
        val day = DateTimeFormatter.ofPattern("EEEE, d MMM")
        val zone = ZoneId.systemDefault()
        page.attempts.groupBy { it.started().atZone(zone).toLocalDate() }.forEach { (date, attempts) ->
            rows.addView(heading(day.format(date)), fullWidth(18))
            val group = panel()
            attempts.forEach { item ->
                group.divide()
                val summary = buildSpannedString {
                    scale(1.15f) {
                        inSpans(TypefaceSpan("sans-serif-medium")) {
                            append(time.format(Date.from(item.started())))
                            append("    ")
                            val outcome = item.value("outcome")
                            color(outcomeColor(outcome)) { token(outcome) }
                        }
                    }
                    append("\n${label(item.value("trigger"))}   ·   Calls ${item["calls"]}   ·   SMS ${item["sms"]}\n")
                    color(ink(R.color.on_surface_variant)) { append(item.value("destination")) }
                }
                group.addView(button(summary) {
                    listScroll = scroll?.scrollY ?: 0
                    dismissKeyboard()
                    selected = item.value("id")
                    detailOffset = 0
                    navigate()
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                    setTextColor(ink(R.color.on_surface))
                    typeface = Typeface.DEFAULT
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setIconResource(R.drawable.bridge_next)
                    iconGravity = MaterialButton.ICON_GRAVITY_END
                    setPaddingRelative(dp(16), dp(13), dp(12), dp(13))
                }, fullWidth())
            }
            rows.addView(group, fullWidth(8))
        }
        if (previousOffsets.isNotEmpty()) rows.addView(button("Previous attempts") {
            if (previousOffsets.isEmpty()) return@button
            offset = previousOffsets.removeAt(previousOffsets.lastIndex)
            navigate()
        }, fullWidth(8))
        page.next?.let { next ->
            rows.addView(button("More attempts") {
                previousOffsets.add(offset)
                offset = next
                navigate()
            }, fullWidth(8))
        }
    }

    private fun detail(attempt: JsonObject, details: List<JsonObject>, more: Boolean) {
        val outcome = attempt.value("outcome")
        rows.addView(panel().apply {
            setPadding(dp(16))
            addView(text(label(outcome), 24, medium = true).apply {
                setTextColor(outcomeColor(outcome))
                isAccessibilityHeading = true
            })
            addView(text("${label(attempt.value("trigger"))}  ·  ${localTime.format(attempt.started())}", 14, R.color.on_surface_variant), fullWidth(4))
            addView(text(attempt.value("destination")), fullWidth(4))
            addView(text("Acknowledged  ·  Calls ${attempt["calls"]}  ·  SMS ${attempt["sms"]}", 15, medium = true), fullWidth(16))
            addView(text("Remaining count: unknown. See the activity log for skipped or uncertain work.", 14, R.color.on_surface_variant), fullWidth(6))
        }, fullWidth(8))
        val byCategory = details.groupBy { it.getValue("data").jsonObject.value("category") }
        for ((kind, icon) in listOf("calls" to R.drawable.bridge_calls, "sms" to R.drawable.bridge_sms)) {
            rows.addView(heading(label(kind), icon), fullWidth(22))
            val records = byCategory[kind].orEmpty()
            if (records.isEmpty()) {
                rows.addView(text(if (detailOffset > 0 || more) "No records on this page" else "No records", 14, R.color.on_surface_variant), fullWidth(8))
            } else {
                rows.addView(panel().apply {
                    records.forEach { record ->
                        divide()
                        addView(text(recordText(record)).apply { setPadding(dp(16)) })
                    }
                }, fullWidth(10))
            }
        }
        val start = detailOffset
        if (start > 0) rows.addView(button("Previous retained records") { detailOffset = start - 100; navigate() }, fullWidth(8))
        if (more) rows.addView(button("More retained records") { detailOffset = start + 100; navigate() }, fullWidth(8))
        rows.addView(heading("Activity log", R.drawable.bridge_clock), fullWidth(22))
        val events = attempt.getValue("events").jsonArray
        if (events.isEmpty()) rows.addView(text("No activity recorded", 14, R.color.on_surface_variant), fullWidth(8))
        else rows.addView(panel().apply {
            events.forEach { event ->
                divide()
                val entry = event.jsonObject
                addView(text(buildSpannedString {
                    inSpans(TypefaceSpan("sans-serif-medium")) { append(label(entry.value("stage"))) }
                    append("  ·  ${entry.value("count")}\n")
                    color(ink(R.color.on_surface_variant)) { append(localTime.format(Instant.ofEpochMilli(entry.getValue("time").jsonPrimitive.long))) }
                }, 14).apply { setPadding(dp(16), dp(10), dp(16), dp(10)) })
            }
        }, fullWidth(10))
        rows.addView(button("Retry remaining") { retry(attempt.value("id")) }.apply {
            backgroundTintList = ColorStateList.valueOf(ink(R.color.primary))
            setTextColor(ink(R.color.on_primary))
            minHeight = dp(52)
            textSize = 16f
        }, fullWidth(20))
    }

    private fun recordText(record: JsonObject) = buildSpannedString {
        if (record["skipped_reason"] != null) {
            color(ink(R.color.error)) { append("Skipped: ${record.value("source_id")}\n") }
            token(record.value("skipped_reason"))
            append(" at ${Instant.ofEpochMilli(record.getValue("observed_at").jsonPrimitive.long)}")
        } else {
            scale(0.9f) { color(ink(R.color.primary)) { append("Acknowledged: ${record.value("acknowledged_at")}") } }
            val data = record.getValue("data").jsonObject
            val keys = listOf("label", "address", "body", "direction", "duration", "state",
                "read", "delivery_status", "timestamp", "category")
            for (key in keys.union(data.keys)) {
                val field = data[key] ?: continue
                append('\n')
                color(ink(R.color.on_surface_variant)) { token(key); append(": ") }
                val value = field.jsonPrimitive.contentOrNull ?: "Unknown"
                if (key == "label") inSpans(TypefaceSpan("sans-serif-medium")) { append(value) }
                else append(value)
                if (key == "address") data["timestamp"]?.jsonPrimitive?.longOrNull?.let {
                    color(ink(R.color.on_surface_variant)) { append("\n${localTime.format(Instant.ofEpochMilli(it))}") }
                }
            }
        }
    }

    private fun label(code: String) = when (code) {
        "sms" -> "SMS"
        "address" -> "Number"
        "label" -> "Name"
        "body" -> "Message"
        "duration" -> "Duration (s)"
        "timestamp" -> "Time (ms)"
        "retry_waiting" -> "Awaiting retry"
        "SMS_READ_FAILED" -> "SMS read failed"
        else -> code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    // Keep original receipt keys and enum values in the text. Only their labels are
    // styled; a message or contact containing the same words is never rewritten.
    private fun SpannableStringBuilder.token(code: String) = inSpans(HistoryLabel(label(code))) { append(code) }

    private class HistoryLabel(private val title: String) : ReplacementSpan() {
        init {
            if (Build.VERSION.SDK_INT >= 30) contentDescription = title
        }
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            paint.getFontMetricsInt(fm)
            return ceil(paint.measureText(title)).toInt()
        }
        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            canvas.drawText(title, x, y.toFloat(), paint)
        }
    }

    private fun outcomeColor(outcome: String) = ink(when (outcome) {
        "failed", "interrupted", "partial" -> R.color.error
        "cancelled" -> R.color.on_surface_variant
        else -> R.color.primary
    })

    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.started() = Instant.ofEpochMilli(getValue("started").jsonPrimitive.long)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()
    private fun ink(id: Int) = activity.getColor(id)
    private fun fullWidth(top: Int = 0) = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun panel() = column().apply { setBackgroundResource(R.drawable.bridge_panel) }
    private fun LinearLayout.divide() {
        if (childCount > 0) addView(View(activity).apply { setBackgroundColor(ink(R.color.hairline)) },
            LayoutParams(MATCH_PARENT, dp(1)).apply { marginStart = dp(16); marginEnd = dp(16) })
    }

    private fun text(value: CharSequence, size: Int = 15, tint: Int = R.color.on_surface, medium: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(ink(tint))
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun heading(value: String, icon: Int = 0) = text(value, if (icon == 0) 15 else 18, R.color.primary, true).apply {
        isAccessibilityHeading = true
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawablePadding = dp(10)
    }

    private fun MaterialButton.styleButton() {
        setAllCaps(false)
        setSingleLine(false)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        letterSpacing = 0f
        minWidth = 0
        minHeight = dp(48)
        insetTop = 0
        insetBottom = 0
        cornerRadius = dp(16)
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        setTextColor(ink(R.color.primary))
        iconTint = ColorStateList.valueOf(ink(R.color.primary))
        iconSize = dp(20)
        setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
    }

    private fun button(value: CharSequence, click: () -> Unit) = MaterialButton(activity).apply {
        styleButton()
        text = value
        setOnClickListener { click() }
    }

    private suspend fun readPage(start: Int, category: String?, outcome: String?, query: String): Page {
        val matches = mutableListOf<JsonObject>()
        var scan = start
        var next = start
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = store.list(scan)
            for (item in batch) {
                currentCoroutineContext().ensureActive()
                scan++
                val id = item.getValue("id").jsonPrimitive.content
                if (outcome != null && item["outcome"] != JsonPrimitive(outcome)) continue
                if (category != null && item[category]?.jsonPrimitive?.intOrNull?.let { it > 0 } != true &&
                    listOf("complete_categories", "categories").none { item[it]?.jsonArray?.contains(JsonPrimitive(category)) == true } &&
                    !hasCategory(id, category)) continue
                if (query.isNotBlank() && !matches(id, query)) continue
                if (matches.size == 100) return Page(matches, next)
                matches.add(item)
                next = scan
            }
            if (batch.size < 100) return Page(matches, null, emptyHistory = scan == 0)
        }
    }
    private suspend fun hasCategory(id: String, category: String): Boolean {
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = store.detailPage(id, offset)
            if (page.any { it.getValue("data").jsonObject["category"] == JsonPrimitive(category) }) return true
            if (page.size < 100) return false
            offset += 100
        }
    }
    private suspend fun matches(id: String, query: String): Boolean {
        var offset = 0
        while(true) {
            currentCoroutineContext().ensureActive()
            val page = store.detailPage(id, offset)
            if(page.any { item -> listOf("label", "address").any { key -> item["data"]!!.jsonObject[key]?.jsonPrimitive?.contentOrNull?.contains(query, ignoreCase = true) == true } }) return true
            if(page.size < 100) return false
            offset += 100
        }
    }
}
