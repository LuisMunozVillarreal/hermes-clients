package com.lm3labs.hermesbridge.conversations

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun JSONArray.nativeListObjects() = List(length()) { getJSONObject(it) }
private fun JSONObject.string(key: String) = (opt(key) as? String).orEmpty()
private fun JSONObject.items(key: String) = optJSONArray(key)?.nativeListObjects().orEmpty()

// The plugin already groups Discord generations. Count only the displayed tips,
// never individual matches or activity bindings for older sessions.
internal class NativeListActivity(snapshot: JSONObject?, now: Long) {
    private val rows = snapshot?.optJSONObject("sessions")
    val expires = if (rows == null || snapshot?.optBoolean("stale") == true) 0L else now + 45
    fun work(id: String) = rows?.optJSONObject(id)?.takeUnless { it.optBoolean("stale") }
    fun stale(ids: Set<String>) = ids.any { rows?.optJSONObject(it)?.optBoolean("stale") == true }

    fun totals(chats: Map<String, NativeListSession>, fresh: Boolean): String {
        val data = chats.keys.mapNotNull { work(it) }
        fun known(key: String) = fresh && data.none { it.has(key) && it.isNull(key) }
        val main = if (known("running")) data.count {
            it.optBoolean("running") && it.string("status") != "queued"
        }.toString() else "?"
        fun active(key: String, singular: String, plural: String): String {
            if (!known(key)) return "? $plural"
            val count = data.sumOf { row -> row.items(key).count {
                it.string("status").lowercase() in activeStates
            } }
            return "$count " + if (count == 1) singular else plural
        }
        return listOf("${chats.values.sumOf { it.unread }} unread", "$main main",
            active("agents", "subagent", "subagents"), active("processes", "process", "processes"))
            .joinToString(" · ")
    }

    private companion object {
        val activeStates = setOf("running", "working", "starting", "waiting")
    }
}

internal enum class NativeListFilter(val label: String) {
    ALL("All activity"), UNREAD("Unread"), PINNED("Pinned"), BOOKMARKS("Bookmarked"),
    RUNNING("Running"), IDLE("Idle"), COMPLETED("Completed"), FAILED("Failed"),
    WAITING("Waiting"), QUEUED("Queued"), TOOLS("Using tools"), AGENTS("Agents"),
    RUNNING_AGENTS("Running agents"), QUEUED_AGENTS("Queued agents"), PROCESSES("Processes"),
    REQUESTS("Needs input"), APPROVALS("Approvals"), QUESTIONS("Questions")
}

internal class NativeListSession(private val row: JSONObject, work: JSONObject?) {
    val id = row.getString("id")
    val title = row.string("title").ifBlank { id }
    val folder = row.string("folder")
    val pinned = row.optBoolean("pinned")
    val closed = row.optBoolean("closed") || row.optBoolean("archived")
    private val archived = row.opt("discordArchived") as? Boolean
    private val unknown = row.string("threadId").isNotBlank() && archived == null
    fun matches(tab: String, now: Long) = when (tab) {
        "Open" -> !closed && archived != true && !unknown && snooze <= now
        "Closed" -> closed || archived == true
        "Snoozed" -> snooze > now
        "Discord archived" -> archived == true
        else -> true
    }
    fun uncertain(tab: String, now: Long) = unknown && when (tab) {
        "Open" -> !closed && snooze <= now
        "Closed" -> !closed
        "Discord archived" -> true
        else -> false
    }
    fun withoutActivity() = NativeListSession(row, null)
    val updated = row.optDouble("updated", 0.0)
    val snooze = row.optLong("snooze")
    val unread = if (row.opt("unread") == true) 1 else row.optInt("unread")
    val requestLabel = when (work?.items("requests")?.singleOrNull()?.string("kind")) {
        "approval" -> "Review approval"
        "clarify" -> "Answer question"
        else -> "Review requests"
    }
    val flags = buildSet {
        if (unread > 0) add(NativeListFilter.UNREAD)
        if (pinned) add(NativeListFilter.PINNED)
        if ((row.optJSONArray("bookmarks")?.length() ?: 0) > 0) add(NativeListFilter.BOOKMARKS)
        if (work == null) return@buildSet
        when (work.opt("running")) {
            true -> add(NativeListFilter.RUNNING)
            false -> add(NativeListFilter.IDLE)
        }
        when (work.string("outcome")) {
            "completed" -> add(NativeListFilter.COMPLETED)
            "failed" -> add(NativeListFilter.FAILED)
        }
        if (!work.isNull("tool")) add(NativeListFilter.TOOLS)
        if (work.items("processes").isNotEmpty()) add(NativeListFilter.PROCESSES)
        if (work.string("status") == "queued") add(NativeListFilter.QUEUED)
        if (work.string("status") == "waiting") {
            add(NativeListFilter.WAITING)
            if (work.isNull("requests")) add(NativeListFilter.REQUESTS)
        }
        for (agent in work.items("agents")) {
            add(NativeListFilter.AGENTS)
            when (agent.string("status")) {
                "running" -> add(NativeListFilter.RUNNING_AGENTS)
                "queued" -> {
                    add(NativeListFilter.QUEUED_AGENTS)
                    add(NativeListFilter.QUEUED)
                }
            }
        }
        for (request in work.items("requests")) {
            add(NativeListFilter.REQUESTS)
            add(NativeListFilter.WAITING)
            when (request.string("kind")) {
                "approval" -> add(NativeListFilter.APPROVALS)
                "clarify" -> add(NativeListFilter.QUESTIONS)
            }
        }
    }

    fun details(now: Long): String = buildList {
        for (flag in statuses) if (flag in flags) add(flag.label)
        if (closed) add("Closed")
        if (archived == true) add("Discord archived")
        if (unknown) add("Archive status unknown")
        val zone = ZoneId.systemDefault()
        if (snooze > now) add("Until " + wake.format(Instant.ofEpochSecond(snooze).atZone(zone)))
        if (row.opt("writable") == false) add("Read only")
        if (folder.isNotEmpty()) add(folder)
        row.string("source").takeIf { it.isNotEmpty() }?.let { add(it) }
        if (updated > 0 && updated <= 253402300799.0) {
            val stamp = Instant.ofEpochSecond(updated.toLong()).atZone(zone)
            val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
            add((if (stamp.toLocalDate() == today) clock else day).format(stamp))
        }
    }.joinToString(" · ")

    // Track the displayed tail, not messages that arrived after this list snapshot.
    suspend fun firstUnread(api: NativeApi): String? {
        row.string("firstUnreadId").takeIf { it.isNotBlank() }?.let { return it }
        val last = row.string("lastId").ifEmpty { null }
        val read = row.string("readId")
        if (last != null && (unread == 1 || last == read)) return last
        var remaining = unread
        var counting = last == null
        var next: String? = null
        val seen = mutableSetOf<String>()
        val params = mutableMapOf("session" to id)
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = api.get("/history", params.toMap())
            for (message in page.getJSONArray("messages").nativeListObjects().asReversed()) {
                val mid = message.getString("id")
                if (mid == read) return next ?: last
                if (mid == last) counting = true
                if (counting && --remaining == 0) return mid
                next = mid
            }
            val before = page.string("before")
            if (before.isEmpty() || !seen.add(before)) return next ?: last
            params["before"] = before
        }
    }

    private companion object {
        val statuses = listOf(NativeListFilter.REQUESTS, NativeListFilter.RUNNING, NativeListFilter.QUEUED,
            NativeListFilter.TOOLS, NativeListFilter.AGENTS, NativeListFilter.PROCESSES,
            NativeListFilter.COMPLETED, NativeListFilter.FAILED)
        val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
        val day = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
        val wake = DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.ENGLISH)
    }
}
