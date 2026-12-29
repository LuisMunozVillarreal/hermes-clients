package com.lm3labs.hermesbridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver

@org.robolectric.annotation.Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ArchiveProviderTest {
    private val db = SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?)
    private val queries = mutableListOf<List<Long>>()

    @After fun close() = db.close()

    private fun install(authority: String, rows: List<LatestRecord>) {
        db.execSQL("CREATE TABLE $authority (_id INTEGER PRIMARY KEY, date INTEGER, number TEXT, name TEXT, " +
            "duration INTEGER DEFAULT 1, address TEXT, body TEXT, type INTEGER DEFAULT 3, read INTEGER DEFAULT 0, status INTEGER DEFAULT -1)")
        for (row in rows) db.execSQL("INSERT INTO $authority (_id, date, body) VALUES (?, ?, ?)",
            arrayOf(row.id, row.timestamp, "private-message-${row.id}"))
        ShadowContentResolver.registerProviderInternal(authority, object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val cursor = db.query(authority, projection, selection, args, null, null, order)
                val id = cursor.getColumnIndexOrThrow("_id")
                queries.add(buildList { while (cursor.moveToNext()) add(cursor.getLong(id)) })
                cursor.moveToPosition(-1)
                return cursor
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
    }

    @Test fun `malformed row has an inspectable safe skip reason`() = runBlocking {
        install("sms", listOf(LatestRecord(1, 1), LatestRecord(-1, 2), LatestRecord(1, 3)))
        val events = mutableListOf<String>()
        val remote = object : ArchiveRemote {
            override suspend fun identity() = "archive"
            override suspend fun reconcile(archiveId: String, records: List<ArchiveRecord>) = error("unexpected reconciliation")
            override suspend fun upload(archiveId: String, batchId: String, records: List<ArchiveRecord>, expected: Map<String, String?>) = buildJsonObject {
                put("archive_id", archiveId)
                put("batch_id", batchId)
                put("acknowledged_at", "2026-01-01T00:00:00Z")
                putJsonArray("accepted") {
                    for (record in records) add(buildJsonObject {
                        put("source_id", record.sourceId)
                        put("revision", record.revision)
                        put("ambiguous", false)
                    })
                }
            }
        }
        val seen = mutableListOf<String>()
        val provider = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
        val reader = provider.prepare(setOf("sms"), mapOf("sms" to null)) {}
        val skipped = mutableListOf<SkippedRecord>()
        val result = ArchiveEngine(remote, reader, { stage, _ -> events += stage }, { records, _ ->
            seen += records.map { it.sourceId }
        }, skippedRecord = { skipped += it }).sync("attempt", setOf("sms"))
        assertEquals(SkipReason.INVALID_TIMESTAMP, skipped.single().reason)
        assertEquals(listOf("phone:sms:1", "phone:sms:3"), seen)
        assertEquals(1, result.skipped)
        assertTrue(result.completeCategories.isEmpty())
        assertTrue(events.toString(), events.contains("SKIP_INVALID_TIMESTAMP"))
        assertFalse(events.toString().contains("private-message"))
    }

    @Test fun `one total spans calls and SMS and unconfirmed pages never advance it`() = runBlocking {
        install("call_log", listOf(LatestRecord(1, 9), LatestRecord(1, 10), LatestRecord(1, 82)))
        install("sms", listOf(LatestRecord(1, 45)))
        val progress = mutableListOf<RecordProgress>()
        val reader = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
            .prepare(setOf("calls", "sms"), mapOf("calls" to LatestRecord(1, 9), "sms" to null)) { progress.add(it) }
        reader("calls") { assertEquals(2, it.records.size) }
        try {
            reader("sms") { throw ArchiveFailure(ArchiveError.NETWORK) }
            fail("Upload failed")
        } catch (failure: ArchiveFailure) { assertEquals(ArchiveError.NETWORK, failure.reason) }
        assertEquals(listOf(RecordProgress(0, 3), RecordProgress(2, 3)), progress)
    }

    @Test fun `both queries exclude older rows and resume ties numerically before newer low IDs`() = runBlocking {
        install("sms", listOf(LatestRecord(9, 99), LatestRecord(10, 2), LatestRecord(10, 10),
            LatestRecord(10, 9), LatestRecord(11, 1), LatestRecord(10, 3)))
        val provider = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
        assertEquals("phone", provider.namespace)
        val progress = mutableListOf<RecordProgress>()
        val reader = provider.prepare(setOf("sms"), mapOf("sms" to LatestRecord(10, 3))) { progress.add(it) }
        val seen = mutableListOf<String>()
        reader("sms") { page -> seen += page.records.map { it.sourceId } }
        assertEquals(listOf("phone:sms:9", "phone:sms:10", "phone:sms:1"), seen)
        assertEquals(listOf(RecordProgress(0, 3), RecordProgress(3, 3)), progress)
        assertEquals(listOf(9L, 10L, 1L), queries.first())
        assertEquals(listOf(9L, 10L, 1L), queries[1])
    }

    @Test fun `retry after a confirmed page continues the tie before a newer lower ID`() = runBlocking {
        install("sms", (2L..67L).map { LatestRecord(10, it) } + LatestRecord(11, 1))
        val provider = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
        val first = provider.prepare(setOf("sms"), mapOf("sms" to null)) {}
        val seen = mutableListOf<String>()
        try {
            first("sms") { page ->
                if (seen.isNotEmpty()) throw ArchiveFailure(ArchiveError.NETWORK)
                seen += page.records.map { it.sourceId }
            }
            fail("Expected second page to fail")
        } catch (failure: ArchiveFailure) { assertEquals(ArchiveError.NETWORK, failure.reason) }
        assertEquals("phone:sms:65", seen.last())
        val retry = provider.prepare(setOf("sms"), mapOf("sms" to LatestRecord(10, 65))) {}
        retry("sms") { page -> seen += page.records.map { it.sourceId } }
        assertEquals((2L..67L).map { "phone:sms:$it" } + "phone:sms:1", seen)
    }

    @Test fun `repeat at latest row counts zero without fetching a page`() = runBlocking {
        install("sms", listOf(LatestRecord(9, 99), LatestRecord(10, 2)))
        val provider = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone")
        val reader = provider.prepare(setOf("sms"), mapOf("sms" to LatestRecord(10, 2))) {
            assertEquals(RecordProgress(0, 0), it)
        }
        reader("sms") { fail("Nothing remains") }
        assertTrue(queries.single().isEmpty())
    }

    @Test fun `empty receiver includes recipientless drafts beyond five hundred`() = runBlocking {
        install("sms", (2L..602L).map { LatestRecord(1, it) })
        var total = 0
        val progress = mutableListOf<RecordProgress>()
        val reader = ArchiveProvider(ApplicationProvider.getApplicationContext(), "phone").prepare(setOf("sms"), mapOf("sms" to null)) { progress.add(it) }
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