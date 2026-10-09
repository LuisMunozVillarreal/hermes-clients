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
    private var limit = 100
    private var detailLimit = 100
    private var job: Job? = null
    private var previous = ""
    init {
        fun filter(label: String, choices: List<String>, select: (String) -> Unit) {
            val button = button(label) { }
            button.setOnClickListener {
                MaterialAlertDialogBuilder(activity).setTitle(label).setItems(choices.toTypedArray()) { _, position ->
                    button.text = choices[position]; select(choices[position]); previous = ""; refresh()
                }.show()
            }
            host.addView(button)
        }
        filter("All categories", listOf("All categories", "calls", "sms")) { category = it.takeUnless { it == "All categories" } }
        filter("All outcomes", listOf("All outcomes", "successful", "up_to_date", "partial", "failed", "cancelled", "interrupted", "retry_waiting")) { outcome = it.takeUnless { it == "All outcomes" } }
        host.addView(TextInputEditText(activity).apply {
            hint = "Search names or numbers"; isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            doAfterTextChanged { query = it.toString(); previous = ""; refresh() }
        })
        host.addView(button("Clear local history") {
            MaterialAlertDialogBuilder(activity).setTitle("Clear local history?")
                .setMessage("The receiver archive and sync identity will not change.")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ ->
                    activity.lifecycleScope.launch {
                        try { withContext(Dispatchers.IO) { store.clear() }; selected = null; previous = ""; refresh() }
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
                    val attempts = store.list().filter { item ->
                        (outcomeNow == null || item["outcome"]?.jsonPrimitive?.content == outcomeNow) &&
                            (categoryNow == null || item[categoryNow]?.jsonPrimitive?.intOrNull?.let { it > 0 } == true ||
                                listOf("complete_categories", "categories").any { key -> item[key]?.jsonArray?.contains(JsonPrimitive(categoryNow)) == true } ||
                                hasCategory(item.getValue("id").jsonPrimitive.content, categoryNow)) &&
                            (queryNow.isBlank() || matches(item["id"]!!.jsonPrimitive.content, queryNow))
                    }
                    val attempt = selectedNow?.let { id -> store.list().firstOrNull { it["id"]!!.jsonPrimitive.content == id } }
                    val details = if(attempt == null) emptyList() else buildList {
                        var offset = 0
                        while(offset < detailLimit) {
                            val page = store.detailPage(selectedNow!!, offset); addAll(page)
                            if(page.size < 100) break
                            offset += 100
                        }
                    }
                    Triple(attempts, attempt, details)
                }
                val signature = data.toString() + selectedNow + limit + detailLimit
                if(signature == previous) return@launch
                previous = signature
                rows.removeAllViews()
                val (attempts, attempt, details) = data
                if(attempt == null) {
                    rows.addView(text("Attempts and acknowledged changes, retained for 30 days."))
                    if(attempts.isEmpty()) rows.addView(text("No matching retained attempts."))
                    attempts.take(limit).forEach { item -> rows.addView(button(summary(item)) {
                        selected = item["id"]!!.jsonPrimitive.content; detailLimit = 100; previous = ""; refresh()
                    }) }
                    if(attempts.size > limit) rows.addView(button("More attempts") { limit += 100; previous = ""; refresh() })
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
                    if(details.size >= detailLimit) rows.addView(button("More retained records") { detailLimit += 100; previous = ""; refresh() })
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
