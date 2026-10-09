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

/** Keyset traversal has a fixed upper ID boundary. Every attempt rescans old rows. */
data class ArchivePage(val records: List<ArchiveRecord>, val skipped: Int)
class ArchiveProvider(private val context: Context, private val namespace: String =
    Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) } ?: throw ArchiveFailure(ArchiveError.PROVIDER)) {
    suspend fun read(category: String, consume: suspend (ArchivePage) -> Unit) {
        val uri = if (category == "calls") CallLog.Calls.CONTENT_URI else Telephony.Sms.CONTENT_URI
        val columns = if (category == "calls") arrayOf("_id", "date", "number", "name", "type", "duration")
            else arrayOf("_id", "date", "address", "body", "type", "read", "status")
        val ceiling = query(uri, arrayOf("_id"), null, null, "_id DESC") { c -> if(c.moveToFirst()) c.getLong(0) else 0 }
        var after = 0L
        while (after < ceiling) {
            currentCoroutineContext().ensureActive()
            val oldAfter = after
            val page = query(uri, columns, "_id > ? AND _id <= ?", arrayOf(after.toString(), ceiling.toString()), "_id ASC") { cursor ->
                val records = mutableListOf<ArchiveRecord>()
                var skipped = 0
                var bytes = 0
                var visited = 0
                while (visited < 64 && bytes < 1_000_000 && cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val row = cursor.getLong(cursor.getColumnIndexOrThrow("_id"))
                    if (row <= after || row > ceiling) throw ArchiveFailure(ArchiveError.PROVIDER)
                    after = row
                    visited++
                    try {
                        val timestamp = cursor.getLong(cursor.getColumnIndexOrThrow("date"))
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
                        if (timestamp < 0 || size > 1_000_000 || (category == "calls" && record.data["duration"]!!.jsonPrimitive.long < 0)) skipped++
                        else { records.add(record); bytes += size }
                    } catch (_: IllegalArgumentException) { skipped++ }
                }
                ArchivePage(records, skipped)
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
