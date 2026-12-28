package com.lm3labs.hermesbridge.conversations

import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.activityString(key: String) = (opt(key) as? String).orEmpty()
internal fun JSONArray?.activityRows() = List(this?.length() ?: 0) { this?.optJSONObject(it) }.filterNotNull()
internal fun JSONArray?.activityStrings() = List(this?.length() ?: 0) { this?.opt(it) as? String }.filterNotNull()

private fun display(value: Any?): String = when (value) {
    is Number -> NumberFormat.getNumberInstance(Locale.ENGLISH).format(value)
    is String -> value.ifBlank { "Unknown" }
    else -> "Unknown"
}

internal class NativeActivityWork(val id: String, val data: JSONObject, session: JSONObject?) {
    val title = session?.activityString("title").orEmpty().ifBlank { id }
    private val cost = data.opt("cost") ?: session?.opt("cost")
    val requests = data.optJSONArray("requests").activityRows()
    val running = data.opt("running") == true
    private val outcome = data.activityString("outcome")
    private val status = when {
        running -> "Running"
        outcome.isNotBlank() -> outcome
        data.opt("running") == false -> "Idle"
        else -> "Activity unknown"
    }
    fun active(key: String) = data.optJSONArray(key).activityRows().count {
        it.activityString("status").lowercase() in setOf("running", "working", "starting", "waiting")
    }
    enum class Group(val label: String) {
        ATTENTION("Needs attention"), RUNNING("Running"), COMPLETED("Recently completed"), OTHER("Other threads")
    }
    val group = when {
        requests.isNotEmpty() || outcome == "failed" -> Group.ATTENTION
        running || active("agents") + active("processes") > 0 -> Group.RUNNING
        outcome == "completed" -> Group.COMPLETED
        else -> Group.OTHER
    }

    fun summary() = buildList {
        if (requests.isNotEmpty()) add("Requests: ${requests.size}")
        add(status)
        data.activityString("tool").takeIf { it.isNotBlank() }?.let { add(it) }
        val used = data.opt("contextTokens") as? Number
        val limit = data.opt("contextLimit") as? Number
        if (used != null && limit != null && limit.toDouble() > 0) {
            add("${(100.0 * used.toDouble() / limit.toDouble()).roundToInt()}% context")
        }
        data.activityString("model").takeIf { it.isNotBlank() }?.let { add(it) }
        if (active("agents") > 0) add("Subagents: ${active("agents")}")
        if (active("processes") > 0) add("Processes: ${active("processes")}")
    }.joinToString(" · ")

    fun metrics(): String {
        val start = (data.opt("started") as? Number)?.let { (it.toDouble() * 1000).toLong() }
        val seconds = if (running && start != null) (System.currentTimeMillis() - start).coerceAtLeast(0) / 1000 else null
        return linkedMapOf(
            "Status" to data.activityString("status").ifBlank { status },
            "Tool" to data.opt("tool"), "Model" to data.opt("model"), "Last outcome" to outcome,
            "Recent tools" to data.optJSONArray("recentTools").activityStrings().joinToString(),
            "Elapsed" to seconds?.let { "${it / 60}m ${it % 60}s" },
            "Started" to start?.let { DateFormat.getDateTimeInstance().format(Date(it)) },
            "Context" to "${display(data.opt("contextTokens"))} / ${display(data.opt("contextLimit"))}",
            "Tokens" to data.opt("tokens"), "Compressions" to data.opt("compressions"), "Cost" to cost,
        ).entries.joinToString("\n") { (name, value) -> "$name: ${display(value)}" }
    }
}
