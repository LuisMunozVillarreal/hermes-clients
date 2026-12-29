package com.lm3labs.hermesbridge

import androidx.test.core.app.ApplicationProvider
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.TokenProtector
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class AttemptStoreTest {
    private val protector = object : TokenProtector {
        override fun encrypt(token: String) = java.util.Base64.getEncoder().encodeToString(token.toByteArray())
        override fun decrypt(envelope: String) = String(java.util.Base64.getDecoder().decode(envelope))
    }
    @Test fun `reopening thousands of known fingerprints uses bounded encrypted pages`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var decrypts = 0
        val counting = object : TokenProtector by protector {
            override fun decrypt(envelope: String): String {
                decrypts++
                return protector.decrypt(envelope).also {
                    assertTrue(it.toByteArray().size <= 15 * 1024)
                    assertFalse(it.contains("private body"))
                }
            }
        }
        val records = (1..2496).map { ArchiveRecord.sms("phone:sms:$it", 1, null, null, "private body", 3, false, -1) }
        val journal = AttemptStore(context, counting).journal("attempt")
        records.chunked(64).forEach { journal.observed("archive", it) }
        decrypts = 0
        val progress = mutableListOf<Pair<Int, Int>>()
        val known = AttemptStore(context, counting).journal("attempt", onPreparing = { processed, total ->
            assertEquals(decrypts, processed)
            progress.add(processed to total)
        }).known("archive")
        assertEquals((0..decrypts).map { it to decrypts }, progress)
        assertEquals(records.size, known.size)
        assertEquals(records.map { it.sourceId }.toSet(), known.map { it.getValue("source_id").jsonPrimitive.content }.toSet())
        assertTrue("$decrypts decryptions", decrypts in 1..64)
    }

    @Test fun `small writes coalesce and byte limited pages do not rewrite on every retry`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var reads = 0
        var writes = 0
        val counting = object : TokenProtector {
            override fun encrypt(token: String): String {
                assertTrue(token.toByteArray().size <= 15 * 1024)
                writes++
                return protector.encrypt(token)
            }
            override fun decrypt(envelope: String): String {
                reads++
                return protector.decrypt(envelope)
            }
        }
        val store = AttemptStore(context, counting)
        val archive = "界".repeat(128)
        repeat(100) {
            store.journal("attempt").observed(archive, listOf(ArchiveRecord.call("phone:calls:$it", 1, null, null, "in", 1)))
        }
        reads = 0
        assertEquals(100, store.known(archive).size)
        assertTrue("$reads decryptions", reads <= 5)
        writes = 0
        assertEquals(100, store.known(archive).size)
        assertEquals(0, writes)
    }

    private fun seedLegacyRows(db: android.database.sqlite.SQLiteDatabase) {
        repeat(65) { index ->
            val identity = buildJsonObject {
                put("archive_id", if (index == 64) "other" else "archive")
                put("category", "sms"); put("source_id", "phone:sms:$index"); put("revision", "original")
            }
            db.execSQL("INSERT INTO known VALUES (?, ?)", arrayOf(index.toString(), protector.encrypt(identity.toString())))
        }
    }

    @Test fun `preparation counts existing pages and legacy rows and rolls back cancellation`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AttemptStore(context, protector)
        val record = ArchiveRecord.call("phone:calls:1", 1, null, null, "in", 1)
        store.journal("attempt").observed("archive", listOf(record))
        store.journal("attempt").observed("other", listOf(record))
        val name = "bridge_history_v2.db"
        context.openOrCreateDatabase(name, 0, null).use { db ->
            seedLegacyRows(db)
        }
        val cancel = CancellationException("stop after first batch")
        assertSame(cancel, assertThrows(CancellationException::class.java) {
            store.journal("attempt") { processed, _ -> if (processed == 65) throw cancel }.known("archive")
        })
        context.openOrCreateDatabase(name, 0, null).use { db ->
            assertEquals(65L, android.database.DatabaseUtils.queryNumEntries(db, "known"))
            assertEquals(2L, android.database.DatabaseUtils.queryNumEntries(db, "known_pages"))
        }
        val progress = mutableListOf<Pair<Int, Int>>()
        val known = store.journal("attempt") { processed, total -> progress.add(processed to total) }.known("archive")
        assertEquals(listOf(0, 1, 33, 65, 66).map { it to 66 }, progress)
        assertEquals(65, known.size)
        assertEquals(known, store.known("archive"))
        assertEquals(2, store.known("other").size)
    }

    @Test fun `version four migration rolls back all pages and preserves archive isolation`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "bridge_history_v2.db"
        context.deleteDatabase(name)
        context.openOrCreateDatabase(name, 0, null).use { db ->
            db.version = 4
            db.execSQL("CREATE TABLE known(id TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
            seedLegacyRows(db)
        }
        var writes = 0
        val failing = object : TokenProtector by protector {
            override fun encrypt(token: String): String {
                if (++writes == 2) error("temporarily unavailable")
                return protector.encrypt(token)
            }
        }
        val failure = assertThrows(ArchiveFailure::class.java) { AttemptStore(context, failing).known("archive") }
        assertEquals(ArchiveError.LOCAL_STORAGE, failure.reason)
        context.openOrCreateDatabase(name, 0, null).use { db ->
            assertEquals(65L, android.database.DatabaseUtils.queryNumEntries(db, "known"))
            assertEquals(0L, android.database.DatabaseUtils.queryNumEntries(db, "known_pages"))
        }
        val store = AttemptStore(context, protector)
        val change = ArchiveRecord.sms("phone:sms:0", 1, null, null, "changed", 3, false, -1)
        val progress = mutableListOf<Pair<Int, Int>>()
        store.journal("attempt") { processed, total -> progress.add(processed to total) }
            .observed("archive", listOf(change))
        assertEquals(listOf(0, 32, 64, 65).map { it to 65 }, progress)
        val known = store.known("archive")
        assertEquals(64, known.size)
        assertEquals(JsonPrimitive(change.revision), known.single { it["source_id"] == JsonPrimitive(change.sourceId) }["revision"])
        assertEquals(known, AttemptStore(context, protector).known("archive"))
        assertEquals(JsonPrimitive("phone:sms:64"), store.known("other").single()["source_id"])
        context.openOrCreateDatabase(name, 0, null).use { db ->
            assertEquals(0L, android.database.DatabaseUtils.queryNumEntries(db, "known"))
            db.rawQuery("SELECT archive, envelope FROM known_pages", null).use { cursor ->
                while (cursor.moveToNext()) {
                    assertTrue(cursor.getString(0).matches(Regex("[a-f0-9]{64}")))
                    assertFalse(cursor.getString(1).contains("phone:sms"))
                }
            }
        }
    }

    @Test fun `failed acknowledgement restores the tail page and pending record with no detail or count`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AttemptStore(context, protector)
        store.start("attempt", "manual", "https://example.com")
        val original = ArchiveRecord.sms("phone:sms:1", 1, null, null, "old", 3, false, -1)
        val changed = ArchiveRecord.sms(original.sourceId, 1, null, null, "new", 3, false, -1)
        val journal = store.journal("attempt")
        journal.observed("archive", listOf(original))
        journal.sending("archive", listOf(changed))
        val failing = object : TokenProtector by protector {
            override fun encrypt(token: String): String {
                if (token.startsWith("[")) error("page unavailable")
                return protector.encrypt(token)
            }
        }
        assertThrows(ArchiveFailure::class.java) {
            AttemptStore(context, failing).acknowledge("attempt", "archive", listOf(changed), "2026-01-01T00:00:00Z")
        }
        assertEquals(JsonPrimitive(original.revision), store.known("archive").single()["revision"])
        assertEquals(JsonPrimitive(changed.revision), journal.pending("archive").single()["revision"])
        assertTrue(store.details("attempt").isEmpty())
        assertEquals(JsonPrimitive(0), store.attempt("attempt")!!["sms"])
        journal.recovered("archive", journal.pending("archive"))
        assertTrue(journal.pending("archive").isEmpty())
        val recovered = store.known("archive").single()
        assertEquals(JsonPrimitive(changed.revision), recovered["revision"])
        assertFalse(recovered.containsKey("attempt"))
    }

    @Test fun `clearing history refuses to erase a running attempt needed for acknowledgement`() {
        val store = AttemptStore(ApplicationProvider.getApplicationContext(), protector)
        store.start("active", "manual", "https://example.com")
        try { store.clear() } catch (_: ArchiveFailure) { }
        assertEquals(1, store.list().size)
        store.acknowledge("active", "archive", listOf(ArchiveRecord.sms("phone:sms:1", 1, null, null, "draft", 3, false, -1)), "2026-01-01T00:00:00Z")
        assertEquals(1, store.details("active").size)
    }

    @Test fun `category failure is inspectable without replacing the last confirmed success`() {
        val store = AttemptStore(ApplicationProvider.getApplicationContext(), protector) { 1000L }
        store.start("success", "manual", "https://example.com")
        store.finish("success", "successful", setOf("calls"))
        store.start("failure", "scheduled", "https://example.com")
        store.event("failure", "CALLS_READ_FAILED")
        assertEquals(kotlinx.serialization.json.JsonPrimitive("PROVIDER"),
            (store.list().first()["category_problems"] as? kotlinx.serialization.json.JsonObject)?.get("calls"))
        assertEquals(1000L, store.lastSuccess()["calls"])
        assertEquals(mapOf("calls" to ArchiveError.PROVIDER), store.categoryProblems())
        store.finish("failure", "partial", setOf("sms"))
        assertEquals(mapOf("calls" to ArchiveError.PROVIDER), store.categoryProblems())
        store.finish("failure", "up_to_date", setOf("calls"))
        assertTrue(store.categoryProblems().isEmpty())
    }

    @Test fun `history list is a bounded newest-first page`() {
        val store = AttemptStore(ApplicationProvider.getApplicationContext(), protector) { 1000L }
        repeat(205) { store.start("attempt-$it", "manual", "https://example.com"); store.finish("attempt-$it", "failed") }
        val page = store.list()
        assertEquals(100, page.size)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("attempt-204"), page.first()["id"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("attempt-105"), page.last()["id"])
    }

    @Test fun `history releases its SQLite handle after outer transactions including nested writes`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AttemptStore(context, protector)
        val id = store.beginWork("work", "manual", "https://example.com")
        assertEquals(1, store.list().size)
        val helper = AttemptStore::class.java.getDeclaredField("helper").apply { isAccessible = true }.get(store)
        val database = android.database.sqlite.SQLiteOpenHelper::class.java.getDeclaredField("mDatabase").apply { isAccessible = true }.get(helper) as? android.database.sqlite.SQLiteDatabase
        assertTrue("idle history stores must not retain native database handles", database == null || !database.isOpen)
        store.finish(id, "successful", setOf("sms"))
        assertNotNull(store.lastSuccess()["sms"])
    }
    @Test fun `queued attempt uses the committed destination actually read at worker admission`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AttemptStore(context, protector)
        val queued = store.queueWork("work", "manual", "https://old.example")
        val running = store.beginWork("work", "manual", "https://new.example")
        assertEquals(queued, running)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("https://new.example"), store.list().single()["destination"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("running"), store.list().single()["outcome"])
    }
    @Test fun `retry after a destination change does not mix new records into the old attempt`() {
        val store = AttemptStore(ApplicationProvider.getApplicationContext(), protector)
        val old = store.beginWork("work", "scheduled", "https://old.example")
        store.finish(old, "retry_waiting")
        val next = store.beginWork("work", "scheduled", "https://new.example")
        assertNotEquals(old, next)
        assertEquals(kotlinx.serialization.json.JsonPrimitive("https://old.example"), store.list().last()["destination"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("interrupted"), store.list().last()["outcome"])
    }
    @Test fun `last success is category specific and survives history clear and retention`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("bridge_history_v2.db")
        var now = 1000L
        val store = AttemptStore(context, protector) { now }
        store.start("first", "manual", "https://example.com")
        store.finish("first", "partial", setOf("calls"))
        assertEquals(1000L, store.lastSuccess()["calls"])
        assertNull(store.lastSuccess()["sms"])
        now += 31L * 24 * 60 * 60 * 1000
        store.clear()
        assertEquals(1000L, store.lastSuccess()["calls"])
        store.start("second", "scheduled", "https://example.com")
        store.finish("second", "up_to_date", setOf("sms"))
        assertEquals(now, store.lastSuccess()["sms"])
        assertEquals(1000L, store.lastSuccess()["calls"])
    }
    @Test fun `history retains independent attempts with acknowledged deltas and expires locally`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("bridge_history_v2.db")
        var now = 1000L
        val store = AttemptStore(context, protector) { now }
        store.start("first", "manual", "https://example.com")
        val item = ArchiveRecord.sms("phone:sms:1", 1, "number", null, "private message", 3, false, -1)
        store.acknowledge("first", "archive", listOf(item), "2026-01-01T00:00:00Z")
        store.finish("first", "partial")
        store.start("second", "scheduled", "https://example.org")
        store.finish("second", "up_to_date")
        assertEquals(2, store.list().size)
        assertEquals("private message", store.details("first").single().data["body"].toString().trim('"'))
        assertEquals(1, store.known("archive").size)
        now += 31L * 24 * 60 * 60 * 1000
        assertTrue(store.list().isEmpty())
        assertTrue(store.details("first").isEmpty())
        assertEquals(1, store.known("archive").size)
        store.clear()
        assertEquals(1, store.known("archive").size)
    }
}