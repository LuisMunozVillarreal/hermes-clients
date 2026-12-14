package com.lm3labs.hermesbridge.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.archive.AttemptStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.time.Instant
import kotlin.math.roundToInt

/** Private acknowledged detail never enters copyable diagnostics. */
class HistoryPanel(private val activity: ComponentActivity, host: LinearLayout, private val store: AttemptStore = AttemptStore(activity.applicationContext), private val retry: (String) -> Unit) {
    private val rows = column()
    private val filters = column()
    private val scroll get() = rows.parent?.parent as? ScrollView
    private var browseScroll = 0
    private var scrollAfterRender: Int? = null
    private var category: String? = null
    private var outcome: String? = null
    private var query = ""
    private var selected: String? = null
    private var offset = 0
    private var detailOffset = 0
    private val previousOffsets = mutableListOf<Int>()
    private fun resetPage() { offset = 0; previousOffsets.clear() }
    private data class Page(val attempts: List<JsonObject>, val next: Int?)
    private data class Display(val page: Page, val attempt: JsonObject?, val details: List<JsonObject>, val moreDetails: Boolean)
    private var job: Job? = null
    private var previous = ""
    init {
        val config = activity.resources.configuration
        val stacked = config.screenWidthDp < 360 || config.fontScale > 1.2f
        val header = LinearLayout(activity).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        host.addView(header)
        header.addView(heading("Sync history", large = true), if (stacked) params() else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        host.addView(filters)
        filters.addView(text("Attempts and acknowledged changes, retained for 30 days."), params(4))

        val tools = panel(filters, top = 16, padding = 12)
        tools.addView(TextInputEditText(activity).apply {
            hint = "Search names or numbers"
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            textSize = 16f
            setTextColor(color(R.color.on_surface))
            setHintTextColor(color(R.color.on_surface_variant))
            background = shape(R.color.surface, 12, outlined = true)
            minimumHeight = dp(48)
            setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
            doAfterTextChanged { query = it.toString(); resetPage(); previous = ""; refresh() }
        }, params())
        val choicesRow = LinearLayout(activity).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        tools.addView(choicesRow, params(4))
        fun filter(label: String, choices: List<String>, select: (String) -> Unit) {
            val control = button(label) { }
            control.setOnClickListener {
                MaterialAlertDialogBuilder(activity).setTitle(label).setItems(choices.toTypedArray()) { _, position ->
                    control.text = choices[position]
                    control.backgroundTintList = tint(if (position == 0) R.color.surface else R.color.primary_container)
                    select(choices[position]); resetPage(); previous = ""; refresh()
                }.show()
            }
            val layout = if (stacked) params(4) else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (choicesRow.childCount > 0) marginStart = dp(8)
            }
            choicesRow.addView(control, layout)
        }
        filter("All categories", listOf("All categories", "calls", "sms")) { category = it.takeUnless { it == "All categories" } }
        filter("All outcomes", listOf("All outcomes", "successful", "up_to_date", "partial", "failed", "cancelled", "interrupted", "retry_waiting")) { outcome = it.takeUnless { it == "All outcomes" } }
        host.addView(rows, params())
        header.addView(button("Clear local history", ButtonKind.QUIET) {
            MaterialAlertDialogBuilder(activity).setTitle("Clear local history?")
                .setMessage("The receiver archive and sync identity will not change.")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ ->
                    activity.lifecycleScope.launch {
                        try { withContext(Dispatchers.IO) { store.clear() }; selected = null; previous = ""; refresh() }
                        catch (e: com.lm3labs.hermesbridge.archive.ArchiveFailure) {
                            if (e.reason == com.lm3labs.hermesbridge.archive.ArchiveError.BUSY) {
                                rows.removeAllViews(); notice("Wait for active work to finish or cancel it before clearing history. Nothing was erased.")
                            } else showError()
                        }
                        catch (_: Exception) { showError() }
                    }
                }.show()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while(isActive) { refresh(); delay(2_000) }
            }
        }
    }
    private fun dp(value: Int) = (activity.resources.displayMetrics.density * value).roundToInt()
    private fun color(id: Int) = activity.getColor(id)
    private fun tint(id: Int) = ColorStateList.valueOf(color(id))
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun params(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun shape(fill: Int, radius: Int, outlined: Boolean = false) = GradientDrawable().apply {
        setColor(color(fill)); cornerRadius = dp(radius).toFloat()
        if (outlined) setStroke(dp(1), color(R.color.hairline))
    }
    private fun panel(parent: LinearLayout, top: Int = 8, padding: Int = 16): LinearLayout = column().apply {
        background = shape(R.color.panel, 18, outlined = true)
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
        parent.addView(this, params(top))
    }
    private fun divider(parent: LinearLayout) {
        parent.addView(View(activity).apply {
            setBackgroundColor(color(R.color.hairline))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
    }
    private enum class ButtonKind { FILTER, ROW, QUIET, ACTION }
    private fun button(label: CharSequence, kind: ButtonKind = ButtonKind.FILTER, click: () -> Unit) = MaterialButton(activity).apply {
        text = label
        isAllCaps = false
        letterSpacing = 0f
        setSingleLine(false)
        stateListAnimator = null
        elevation = 0f
        minimumWidth = 0
        minWidth = 0
        minHeight = dp(48)
        cornerRadius = dp(if (kind == ButtonKind.ROW) 8 else 14)
        insetTop = 0; insetBottom = 0
        setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
        val fill = when (kind) {
            ButtonKind.FILTER, ButtonKind.QUIET -> R.color.surface
            ButtonKind.ROW -> R.color.panel
            ButtonKind.ACTION -> R.color.primary
        }
        val ink = when (kind) {
            ButtonKind.ACTION -> R.color.on_primary
            ButtonKind.ROW -> R.color.on_surface
            else -> R.color.primary
        }
        backgroundTintList = tint(fill)
        setTextColor(color(ink))
        rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color(ink), 35))
        if (kind == ButtonKind.FILTER) {
            strokeColor = tint(R.color.hairline); strokeWidth = dp(1)
        }
        if (kind == ButtonKind.ROW) {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        setOnClickListener { click() }
    }
    private fun text(value: CharSequence) = TextView(activity).apply {
        text = value; textSize = 14f
        setTextColor(color(R.color.on_surface_variant))
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    private fun heading(label: String, large: Boolean = false) = text(label).apply {
        textSize = if (large) 30f else 20f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color(R.color.on_surface))
        isAccessibilityHeading = true
    }
    private fun notice(message: String) { panel(rows).addView(text(message)) }
    private fun showError() { rows.removeAllViews(); notice("Encrypted history unavailable. Nothing was erased. Retry when device storage is available.") }
    fun refresh() {
        job?.cancel()
        val categoryNow = category; val outcomeNow = outcome; val queryNow = query; val selectedNow = selected
        job = activity.lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val attempt = selectedNow?.let { store.attempt(it) }
                    val page = if (attempt != null) Page(emptyList(), null) else readPage(offset, categoryNow, outcomeNow, queryNow)
                    val details = if(attempt == null) emptyList() else store.detailPage(selectedNow!!, detailOffset)
                    val more = attempt != null && details.size == 100 && store.detailPage(selectedNow!!, detailOffset + 100).isNotEmpty()
                    Display(page, attempt, details, more)
                }
                val signature = listOf(data, selectedNow, offset, detailOffset, categoryNow, outcomeNow, queryNow.isNotBlank()).toString()
                if(signature == previous) return@launch
                previous = signature
                rows.removeAllViews()
                val (page, attempt, details, moreDetails) = data
                filters.visibility = if (attempt == null) View.VISIBLE else View.GONE
                if (attempt == null) renderAttempts(page) else renderDetail(attempt, details, moreDetails)
                scrollAfterRender?.let { y -> scroll?.doOnLayout { it.scrollTo(0, y) } }
                scrollAfterRender = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { showError() }
        }
    }
    private fun renderAttempts(page: Page) {
        rows.addView(heading("Attempts"), params(20))
        if (page.attempts.isEmpty()) {
            notice(if (query.isBlank() && category == null && outcome == null && offset == 0) {
                "No sync attempts in the last 30 days."
            } else {
                "No matches. Try another name, number or filter."
            })
        } else {
            val list = panel(rows, padding = 6)
            page.attempts.forEachIndexed { index, item ->
                if (index != 0) divider(list)
                list.addView(button(styledSummary(item), ButtonKind.ROW) {
                    browseScroll = scroll?.scrollY ?: 0
                    scrollAfterRender = 0
                    selected = item["id"]!!.jsonPrimitive.content; detailOffset = 0; previous = ""; refresh()
                }, params())
            }
        }
        if (previousOffsets.isNotEmpty()) rows.addView(button("Previous attempts") {
            scrollAfterRender = 0
            offset = previousOffsets.removeAt(previousOffsets.lastIndex); previous = ""; refresh()
        }, params(8))
        page.next?.let { next -> rows.addView(button("More attempts") {
            scrollAfterRender = 0
            previousOffsets.add(offset); offset = next; previous = ""; refresh()
        }, params(8)) }
    }

    private fun renderDetail(attempt: JsonObject, details: List<JsonObject>, moreDetails: Boolean) {
        rows.addView(button("Back to history", ButtonKind.QUIET) {
            scrollAfterRender = browseScroll
            selected = null; previous = ""; refresh()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        rows.addView(heading("Attempt details"), params(8))
        val overview = panel(rows)
        overview.addView(text(styledSummary(attempt)))
        overview.addView(text("Remaining count: unknown. Skipped and uncertain work appears in the activity log."), params(12))

        for (kind in listOf("calls", "sms")) {
            val records = details.filter { it["data"]!!.jsonObject["category"]!!.jsonPrimitive.content == kind }
            rows.addView(heading(if (kind == "calls") "Calls" else "SMS"), params(20))
            val group = panel(rows)
            if (records.isEmpty()) group.addView(text("No records on this page."))
            records.forEachIndexed { index, detail ->
                if (index != 0) divider(group)
                val value = if (detail["skipped_reason"] != null) {
                    "Skipped: ${detail.getValue("source_id").jsonPrimitive.content}\n" +
                        "${detail.getValue("skipped_reason").jsonPrimitive.content} at ${Instant.ofEpochMilli(detail.getValue("observed_at").jsonPrimitive.long)}"
                } else {
                    "Acknowledged: ${detail["acknowledged_at"]!!.jsonPrimitive.content}\n" +
                        detail["data"]!!.jsonObject.entries.joinToString("\n") { "${it.key}: ${it.value.jsonPrimitive.contentOrNull ?: "Unknown"}" }
                }
                val labelEnd = value.indexOf(':')
                val record = SpannableString(value).apply {
                    setSpan(StyleSpan(Typeface.BOLD), 0, labelEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                group.addView(text(record).apply {
                    setTextColor(color(R.color.on_surface))
                    setPadding(0, if (index == 0) 0 else dp(12), 0, if (index == records.lastIndex) 0 else dp(12))
                })
            }
        }
        if (detailOffset > 0) rows.addView(button("Previous retained records") {
            scrollAfterRender = 0
            detailOffset -= 100; previous = ""; refresh()
        }, params(8))
        if (moreDetails) rows.addView(button("More retained records") {
            scrollAfterRender = 0
            detailOffset += 100; previous = ""; refresh()
        }, params(8))

        rows.addView(heading("Activity log"), params(20))
        val log = panel(rows)
        val events = attempt["events"]!!.jsonArray
        if (events.isEmpty()) log.addView(text("No activity recorded."))
        events.forEachIndexed { index, event ->
            if (index != 0) divider(log)
            val entry = event.jsonObject
            val timestamp = Instant.ofEpochMilli(entry["time"]!!.jsonPrimitive.long)
            log.addView(text("$timestamp ${entry["stage"]!!.jsonPrimitive.content} ${entry["count"]!!.jsonPrimitive.int}").apply {
                setPadding(0, dp(6), 0, dp(6))
            })
        }
        rows.addView(button("Retry remaining", ButtonKind.ACTION) { retry(attempt.getValue("id").jsonPrimitive.content) }, params(16))
    }

    private fun styledSummary(item: JsonObject): CharSequence {
        val value = summary(item)
        val firstBreak = value.indexOf('\n')
        val lastBreak = value.lastIndexOf('\n')
        return SpannableString(value).apply {
            val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            setSpan(ForegroundColorSpan(color(R.color.on_surface_variant)), 0, firstBreak, flags)
            setSpan(RelativeSizeSpan(0.9f), 0, firstBreak, flags)
            setSpan(StyleSpan(Typeface.BOLD), firstBreak + 1, lastBreak, flags)
            setSpan(ForegroundColorSpan(color(R.color.on_surface)), firstBreak + 1, lastBreak, flags)
            setSpan(RelativeSizeSpan(1.15f), firstBreak + 1, lastBreak, flags)
            setSpan(ForegroundColorSpan(color(R.color.primary)), lastBreak + 1, length, flags)
        }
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
            if (batch.size < 100) return Page(matches, null)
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
    private fun summary(item: JsonObject): String =
        "${Instant.ofEpochMilli(item["started"]!!.jsonPrimitive.long)} • ${item["trigger"]!!.jsonPrimitive.content}\n" +
            "${item["destination"]!!.jsonPrimitive.content}\n${item["outcome"]!!.jsonPrimitive.content} • Calls ${item["calls"]} • SMS ${item["sms"]}"
}
