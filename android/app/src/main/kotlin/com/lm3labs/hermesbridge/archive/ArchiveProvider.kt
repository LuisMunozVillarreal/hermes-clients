package com.lm3labs.hermesbridge.archive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

data class LatestRecord(val timestamp: Long, val id: Long)
enum class SkipReason { INVALID_TIMESTAMP, INVALID_DURATION, RECORD_TOO_LARGE, MALFORMED_RECORD }
data class SkippedRecord(val sourceId: String, val category: String, val reason: SkipReason)
data class ArchivePage(val records: List<ArchiveRecord>, val skipped: Int, val skippedRecords: List<SkippedRecord> = emptyList())
class ArchiveProvider(private val context: Context, val namespace: String =
    Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) } ?: throw ArchiveFailure(ArchiveError.PROVIDER)) {
    private val order = compareBy<LatestRecord> { it.timestamp }.thenBy { it.id }
    private data class Window(val after: LatestRecord?, val ceiling: LatestRecord?, val count: Int)
    private fun uri(category: String) = if (category == "calls") CallLog.Calls.CONTENT_URI else Telephony.Sms.CONTENT_URI
    private fun Cursor.key() = LatestRecord(getLong(getColumnIndexOrThrow("date")), getLong(getColumnIndexOrThrow("_id")))

    private suspend fun <T> rows(uri: Uri, columns: Array<String>, after: LatestRecord?, ceiling: LatestRecord?,
                                 block: suspend (Cursor) -> T): T {
        val predicates = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (after != null) {
            predicates += "(date > ? OR (date = ? AND _id > ?))"
            args += listOf(after.timestamp.toString(), after.timestamp.toString(), after.id.toString())
        }
        if (ceiling != null) {
            predicates += "(date < ? OR (date = ? AND _id <= ?))"
            args += listOf(ceiling.timestamp.toString(), ceiling.timestamp.toString(), ceiling.id.toString())
        }
        return query(uri, columns, predicates.takeIf { it.isNotEmpty() }?.joinToString(" AND "),
            args.takeIf { it.isNotEmpty() }?.toTypedArray(), "date ASC, _id ASC", block)
    }

    private suspend fun window(category: String, after: LatestRecord?) =
        rows(uri(category), arrayOf("date", "_id"), after, null) { c ->
            Window(after, if (c.moveToLast()) c.key() else null, c.count)
        }

    suspend fun prepare(categories: Set<String>, latest: Map<String, LatestRecord?>, report: (RecordProgress) -> Unit):
        suspend (String, suspend (ArchivePage) -> Unit) -> Unit {
        require(latest.keys.containsAll(categories)) { "Missing receiver position" }
        val windows = categories.associateWith { category ->
            currentCoroutineContext().ensureActive()
            try { window(category, latest.getValue(category)) } catch (failure: ArchiveFailure) {
                if (failure.reason != ArchiveError.PROVIDER) throw failure
                null // Let the engine report this category's failure and continue the others.
            }
        }
        var total = windows.values.sumOf { it?.count ?: 0 }
        var processed = 0
        report(RecordProgress(0, total))
        return { category, consume ->
            val bounds = windows[category] ?: throw ArchiveFailure(ArchiveError.PROVIDER)
            val start = processed
            read(category, bounds) { page ->
                consume(page) // Count the page only after its upload returns.
                processed += page.records.size + page.skipped
                report(RecordProgress(processed, total))
            }
            // Rows can disappear between the initial count and traversal.
            val removed = bounds.count - (processed - start)
            if (removed > 0) {
                total -= removed
                report(RecordProgress(processed, total))
            }
        }
    }

    private suspend fun read(category: String, bounds: Window, consume: suspend (ArchivePage) -> Unit) {
        val ceiling = bounds.ceiling ?: return
        val uri = uri(category)
        val columns = if (category == "calls") arrayOf("_id", "date", "number", "name", "type", "duration")
            else arrayOf("_id", "date", "address", "body", "type", "read", "status")
        var after = bounds.after
        while (after != ceiling) {
            currentCoroutineContext().ensureActive()
            val oldAfter = after
            val page = rows(uri, columns, after, ceiling) { cursor ->
                val records = mutableListOf<ArchiveRecord>()
                val skipped = mutableListOf<SkippedRecord>()
                var bytes = 0
                var visited = 0
                while (visited < 64 && bytes < 1_000_000 && cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val key = cursor.key()
                    val previous = after
                    if ((previous != null && order.compare(key, previous) <= 0) || order.compare(key, ceiling) > 0)
                        throw ArchiveFailure(ArchiveError.PROVIDER)
                    after = key
                    visited++
                    val (timestamp, row) = key
                    try {
                        val address = cursor.text(if (category == "calls") "number" else "address")
                        val label = labelFor(address) ?: if (category == "calls") cursor.text("name")?.let { "$it (cached)" } else null
                        val type = cursor.getInt(cursor.getColumnIndexOrThrow("type"))
                        val record = if (category == "calls") ArchiveRecord.call(
                            "$namespace:calls:$row:$timestamp", timestamp, address, label,
                            when(type) { 1 -> "incoming"; 2 -> "outgoing"; 3 -> "missed"; else -> "other" },
                            cursor.getLong(cursor.getColumnIndexOrThrow("duration")))
                        else ArchiveRecord.sms("$namespace:sms:$row", timestamp, address, label,
                            cursor.text("body") ?: "", type, cursor.getInt(cursor.getColumnIndexOrThrow("read")) != 0,
                            cursor.getInt(cursor.getColumnIndexOrThrow("status")))
                        val size = record.content.toByteArray().size
                        val reason = when {
                            timestamp < 0 -> SkipReason.INVALID_TIMESTAMP
                            size > 1_000_000 -> SkipReason.RECORD_TOO_LARGE
                            category == "calls" && record.data["duration"]!!.jsonPrimitive.long < 0 -> SkipReason.INVALID_DURATION
                            else -> null
                        }
                        if (reason != null) skipped.add(SkippedRecord(record.sourceId, category, reason))
                        else { records.add(record); bytes += size }
                    } catch (_: IllegalArgumentException) { skipped.add(SkippedRecord("$namespace:$category:$row", category, SkipReason.MALFORMED_RECORD)) }
                }
                ArchivePage(records, skipped.size, skipped)
            }
            if (after == oldAfter) break // All remaining rows were deleted during traversal.
            consume(page)
            yield()
        }
    }

    private suspend fun <T> query(uri: Uri, columns: Array<String>, selection: String?, args: Array<String>?, order: String, block: suspend (Cursor) -> T): T {
        val signal = CancellationSignal()
        val job = currentCoroutineContext()[Job]
        val registration = job?.invokeOnCompletion { signal.cancel() }
        try {
            return context.contentResolver.query(uri, columns, selection, args, order, signal)?.use { block(it) }
                ?: throw ArchiveFailure(ArchiveError.PROVIDER, true)
        } catch (e: CancellationException) { throw e }
        catch (e: ArchiveFailure) { throw e }
        catch (_: Exception) { throw ArchiveFailure(ArchiveError.PROVIDER, true) }
        finally { registration?.dispose() }
    }
    private fun Cursor.text(name: String): String? = getColumnIndexOrThrow(name).let { if(isNull(it)) null else getString(it) }
    private fun labelFor(address: String?): String? {
        if (address.isNullOrBlank() || ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            context.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if(it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }
}