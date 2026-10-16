package com.lm3labs.hermesbridge.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.lm3labs.hermesbridge.archive.AttemptStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.time.Instant

/** Private acknowledged detail never enters copyable diagnostics. */
class HistoryPanel(private val activity: ComponentActivity, host: LinearLayout, private val store: AttemptStore = AttemptStore(activity.applicationContext), private val retry: (String) -> Unit) {
    private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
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
        fun filter(label: String, choices: List<String>, select: (String) -> Unit) {
            val button = button(label) { }
            button.setOnClickListener {
                MaterialAlertDialogBuilder(activity).setTitle(label).setItems(choices.toTypedArray()) { _, position ->
                    button.text = choices[position]; select(choices[position]); resetPage(); previous = ""; refresh()
                }.show()
            }
            host.addView(button)
        }
        filter("All categories", listOf("All categories", "calls", "sms")) { category = it.takeUnless { it == "All categories" } }
        filter("All outcomes", listOf("All outcomes", "successful", "up_to_date", "partial", "failed", "cancelled", "interrupted", "retry_waiting")) { outcome = it.takeUnless { it == "All outcomes" } }
        host.addView(TextInputEditText(activity).apply {
            hint = "Search names or numbers"; isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            doAfterTextChanged { query = it.toString(); resetPage(); previous = ""; refresh() }
        })
        host.addView(button("Clear local history") {
            MaterialAlertDialogBuilder(activity).setTitle("Clear local history?")
                .setMessage("The receiver archive and sync identity will not change.")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ ->
                    activity.lifecycleScope.launch {
                        try { withContext(Dispatchers.IO) { store.clear() }; selected = null; previous = ""; refresh() }
                        catch (e: com.lm3labs.hermesbridge.archive.ArchiveFailure) {
                            if (e.reason == com.lm3labs.hermesbridge.archive.ArchiveError.BUSY) {
                                rows.removeAllViews(); rows.addView(text("Wait for active work to finish or cancel it before clearing history. Nothing was erased."))
                            } else showError()
                        }
                        catch (_: Exception) { showError() }
                    }
                }.show()
        })
        host.addView(rows)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while(isActive) { refresh(); delay(2_000) }
            }
        }
    }
    private fun button(label: String, click: () -> Unit) = MaterialButton(activity).apply { text = label; setOnClickListener { click() } }
    private fun text(value: String) = TextView(activity).apply {
        text = value; setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setPadding(0, 12, 0, 12)
    }
    private fun showError() { rows.removeAllViews(); rows.addView(text("Encrypted history unavailable. Nothing was erased. Retry when device storage is available.")) }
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
                val signature = data.toString() + selectedNow + offset + detailOffset
                if(signature == previous) return@launch
                previous = signature
                rows.removeAllViews()
                val (page, attempt, details, moreDetails) = data
                val attempts = page.attempts
                if(attempt == null) {
                    rows.addView(text("Attempts and acknowledged changes, retained for 30 days."))
                    if(attempts.isEmpty()) rows.addView(text("No matching retained attempts."))
                    attempts.forEach { item -> rows.addView(button(summary(item)) {
                        selected = item["id"]!!.jsonPrimitive.content; detailOffset = 0; previous = ""; refresh()
                    }) }
                    if(previousOffsets.isNotEmpty()) rows.addView(button("Previous attempts") { offset = previousOffsets.removeAt(previousOffsets.lastIndex); previous = ""; refresh() })
                    page.next?.let { next -> rows.addView(button("More attempts") { previousOffsets.add(offset); offset = next; previous = ""; refresh() }) }
                } else {
                    rows.addView(button("Back to history") { selected = null; previous = ""; refresh() })
                    rows.addView(text(summary(attempt)))
                    rows.addView(text("Remaining count: unknown. Skipped and uncertain work appears in the activity log."))
                    for(kind in listOf("calls", "sms")) {
                        rows.addView(text(if(kind == "calls") "Calls" else "SMS"))
                        details.filter { it["data"]!!.jsonObject["category"]!!.jsonPrimitive.content == kind }.forEach { detail ->
                            if (detail["skipped_reason"] != null) {
                                rows.addView(text("Skipped: ${detail.getValue("source_id").jsonPrimitive.content}\n" +
                                    "${detail.getValue("skipped_reason").jsonPrimitive.content} at ${Instant.ofEpochMilli(detail.getValue("observed_at").jsonPrimitive.long)}"))
                            } else rows.addView(text("Acknowledged: ${detail["acknowledged_at"]!!.jsonPrimitive.content}\n" + detail["data"]!!.jsonObject.entries.joinToString("\n") { "${it.key}: ${it.value.jsonPrimitive.contentOrNull ?: "Unknown"}" }))
                        }
                    }
                    if(detailOffset > 0) rows.addView(button("Previous retained records") { detailOffset -= 100; previous = ""; refresh() })
                    if(moreDetails) rows.addView(button("More retained records") { detailOffset += 100; previous = ""; refresh() })
                    rows.addView(text("Activity log"))
                    attempt["events"]!!.jsonArray.forEach { event -> rows.addView(text(event.jsonObject.let {
                        "${Instant.ofEpochMilli(it["time"]!!.jsonPrimitive.long)} ${it["stage"]!!.jsonPrimitive.content} ${it["count"]!!.jsonPrimitive.int}"
                    })) }
                    rows.addView(button("Retry remaining") { retry(attempt.getValue("id").jsonPrimitive.content) })
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { showError() }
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
