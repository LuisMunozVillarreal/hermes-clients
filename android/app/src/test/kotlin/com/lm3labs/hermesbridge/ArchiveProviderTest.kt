package com.lm3labs.hermesbridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver

@org.robolectric.annotation.Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ArchiveProviderTest {
    @Test fun `malformed row between valid records has an inspectable safe skip reason`() = runBlocking {
        ShadowContentResolver.registerProviderInternal("sms", object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection!!
                return MatrixCursor(columns).apply {
                    val ids = if (order?.contains("DESC") == true) listOf(3L) else (1L..3L).filter { it > (args?.firstOrNull()?.toLong() ?: 0) }
                    ids.forEach { id -> addRow(columns.map { column -> when(column) {
                        "_id" -> id; "date" -> if(id == 2L) -1L else 1L; "address" -> null
                        "body" -> "private-message-$id"; "type" -> 3; "read" -> 0; "status" -> -1; else -> null
                    } }.toTypedArray()) }
                }
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
        val events = mutableListOf<String>()
        val remote = object : ArchiveRemote {
            override suspend fun identity() = "archive"
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>) = records.map {
                kotlinx.serialization.json.buildJsonObject {
                    put("source_id", kotlinx.serialization.json.JsonPrimitive(it.sourceId))
                    put("revision", kotlinx.serialization.json.JsonPrimitive(it.revision))
                    put("ambiguous", kotlinx.serialization.json.JsonPrimitive(false))
                }
            }
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>): kotlinx.serialization.json.JsonObject = error("unchanged records must not upload")
        }
        val seen = mutableListOf<String>()
        val provider = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
        val result = ArchiveEngine(remote, { category, consume -> provider.read(category) { page ->
            seen += page.records.map { it.sourceId }; consume(page)
        } }, { stage, _ -> events += stage }, { _, _ -> }).sync("attempt", setOf("sms"))
        assertEquals(listOf("phone:sms:1", "phone:sms:3"), seen)
        assertEquals(1, result.skipped)
        assertTrue(result.completeCategories.isEmpty())
        assertTrue(events.toString(), events.contains("SKIP_INVALID_TIMESTAMP"))
        assertFalse(events.toString().contains("private-message"))
    }

    @Test fun `one total spans calls and SMS and unconfirmed pages never advance it`() = runBlocking {
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection!!
                val ids = if (uri.authority == "sms") listOf(45L) else listOf(10L, 82L)
                return MatrixCursor(columns).apply {
                    for (id in if (order == "_id DESC") ids.reversed() else ids) {
                        addRow(columns.map { when (it) {
                            "_id" -> id; "date", "duration", "type", "read", "status" -> 1L; else -> null
                        } }.toTypedArray())
                    }
                }
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        ShadowContentResolver.registerProviderInternal("sms", provider)
        ShadowContentResolver.registerProviderInternal("call_log", provider)
        val progress = mutableListOf<RecordProgress>()
        val reader = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
            .prepare(setOf("calls", "sms")) { progress.add(it) }
        reader("calls") { assertEquals(2, it.records.size) }
        try {
            reader("sms") { throw ArchiveFailure(ArchiveError.NETWORK) }
            fail("Upload failed")
        } catch (failure: ArchiveFailure) { assertEquals(ArchiveError.NETWORK, failure.reason) }
        assertEquals(listOf(RecordProgress(0, 3), RecordProgress(2, 3)), progress)
    }

    @Test fun `all SMS pages include old recipientless drafts beyond five hundred`() = runBlocking {
        ShadowContentResolver.registerProviderInternal("sms", object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection!!
                val cursor = MatrixCursor(columns)
                val rows = if (order?.contains("DESC") == true) (602L downTo 2L).toList() else (2L..602L).filter { it > (args?.firstOrNull()?.toLong() ?: 0) }.take(64)
                rows.forEach { id -> cursor.addRow(columns.map { column -> when(column) {
                    "_id" -> id; "date" -> 1L; "address" -> null; "body" -> "draft-$id"; "type" -> 3; "read" -> 0; "status" -> -1; else -> null
                } }.toTypedArray()) }
                return cursor
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
        var total = 0
        val progress = mutableListOf<RecordProgress>()
        val reader = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone").prepare(setOf("sms")) { progress.add(it) }
        assertEquals(RecordProgress(0, 601), progress.single())
        reader("sms") { page ->
            assertEquals(total, progress.last().processed)
            assertTrue(page.records.size <= 64)
            assertEquals(0, page.skipped)
            total += page.records.size
        }
        assertEquals(601, total)
        assertEquals(RecordProgress(601, 601), progress.last())
        assertEquals(RecordProgress(64, 601), progress[1])
    }
}
