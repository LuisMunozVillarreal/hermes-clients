package com.lm3labs.hermesbridge.archive

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.TokenProtector
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Payloads are AES-GCM protected; SQL indexes hold only random IDs, hashes and pruning times. */
class AttemptStore(context: Context, private val protector: TokenProtector = AndroidKeystoreTokenProtector(),
                   private val now: () -> Long = System::currentTimeMillis) {
    private val helper = object : SQLiteOpenHelper(context, "bridge_history_v2.db", null, 4) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE attempts(id TEXT PRIMARY KEY, created INTEGER NOT NULL, envelope TEXT NOT NULL)")
            db.execSQL("CREATE TABLE details(id INTEGER PRIMARY KEY, attempt TEXT NOT NULL, envelope TEXT NOT NULL)")
            db.execSQL("CREATE TABLE known(id TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pending(id TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
            db.execSQL("CREATE TABLE work_runs(work TEXT PRIMARY KEY, attempt TEXT NOT NULL)")
            db.execSQL("CREATE TABLE category_status(category TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion !in 1..3 || newVersion != 4) throw ArchiveFailure(ArchiveError.LOCAL_STORAGE)
            if (oldVersion == 1) db.execSQL("CREATE TABLE work_runs(work TEXT PRIMARY KEY, attempt TEXT NOT NULL)")
            if (oldVersion < 3) db.execSQL("CREATE TABLE category_status(category TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
            db.execSQL("CREATE TABLE pending(id TEXT PRIMARY KEY, envelope TEXT NOT NULL)")
        }
    }
    private fun encode(value: JsonObject) = protector.encrypt(value.toString())
    private fun decode(value: String) = Json.parseToJsonElement(protector.decrypt(value)).jsonObject
    private fun <T> transaction(block: (SQLiteDatabase) -> T): T = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try { val result = block(db); db.setTransactionSuccessful(); result }
        catch (e: ArchiveFailure) { throw e }
        catch (e: Exception) { throw ArchiveFailure(ArchiveError.LOCAL_STORAGE) }
        finally {
            db.endTransaction()
            // Nested store operations share the outer transaction. Close only after it ends;
            // idle activities, schedulers and short-lived workers must not retain native handles.
            if (!db.inTransaction()) helper.close()
        }
    }
    private fun read(db: SQLiteDatabase, id: String): JsonObject? = db.rawQuery("SELECT envelope FROM attempts WHERE id=?", arrayOf(id)).use {
        if(it.moveToFirst()) decode(it.getString(0)) else null
    }
    private fun update(db: SQLiteDatabase, id: String, value: JsonObject) {
        db.update("attempts", ContentValues().apply { put("envelope", encode(value)) }, "id=?", arrayOf(id))
    }
    fun beginWork(workId: String, trigger: String, destination: String, parentAttempt: String? = null): String = transaction { db ->
        val previousId = db.rawQuery("SELECT attempt FROM work_runs WHERE work=?", arrayOf(workId)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val previous = previousId?.let { read(db, it) }
        if (previous != null && (previous["outcome"] == JsonPrimitive("queued") ||
                (previous["outcome"] == JsonPrimitive("retry_waiting") && previous["destination"] == JsonPrimitive(destination)))) {
            update(db, previousId, JsonObject(previous - "finished" + mapOf("outcome" to JsonPrimitive("running"), "destination" to JsonPrimitive(destination))))
            return@transaction previousId
        }
        if (previous != null && previous["outcome"]?.jsonPrimitive?.content in setOf("running", "retry_waiting")) finish(previousId, "interrupted")
        val id = java.util.UUID.randomUUID().toString()
        start(id, trigger, destination, parentAttempt)
        db.insertWithOnConflict("work_runs", null, ContentValues().apply { put("work",workId); put("attempt",id) }, SQLiteDatabase.CONFLICT_REPLACE)
        id
    }
    fun queueWork(workId: String, trigger: String, destination: String, parentAttempt: String? = null): String = transaction {
        beginWork(workId, trigger, destination, parentAttempt).also { id ->
            event(id, "QUEUED")
            finish(id, "queued")
        }
    }
    /** Keep compare-and-stop atomic with beginWork, including recurring WorkManager UUIDs. */
    fun stopIfCurrent(workId: String, expectedAttempt: String, stopAdmission: () -> Unit): Boolean = transaction { db ->
        val id = db.rawQuery("SELECT attempt FROM work_runs WHERE work=?", arrayOf(workId)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (id != expectedAttempt || read(db, id)?.get("outcome")?.jsonPrimitive?.content !in
            setOf("running", "retry_waiting", "queued")) return@transaction false
        stopAdmission()
        true
    }
    fun cancelWork(workId: String) = transaction { db ->
        val id = db.rawQuery("SELECT attempt FROM work_runs WHERE work=?", arrayOf(workId)).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return@transaction
        val previous = read(db, id) ?: return@transaction
        if (previous["outcome"]?.jsonPrimitive?.content in setOf("running", "retry_waiting", "interrupted", "queued")) {
            event(id, "CANCELLING")
            finish(id, "cancelled")
        }
    }
    fun reject(trigger: String, destination: String, parentAttempt: String? = null) = transaction {
        val id = java.util.UUID.randomUUID().toString()
        start(id, trigger, destination, parentAttempt)
        event(id, "FAILED")
        finish(id, "failed")
        id
    }
    fun start(id: String, trigger: String, destination: String, parentAttempt: String? = null) = transaction { db ->
        if (read(db, id) == null) db.insertOrThrow("attempts", null, ContentValues().apply {
            put("id", id); put("created", now()); put("envelope", encode(buildJsonObject {
                put("id", id); put("started", now()); put("trigger", trigger); put("destination", destination)
                if (parentAttempt != null) put("parent_attempt", parentAttempt)
                put("outcome", "running"); put("calls", 0); put("sms", 0); put("events", JsonArray(emptyList()))
            }))
        })
    }
    fun event(id: String, stage: String, count: Int = 0) = transaction { db ->
        require(stage in safeStages)
        val old = read(db, id) ?: return@transaction
        val events = old["events"]!!.jsonArray.takeLast(199) + buildJsonObject { put("stage", stage); put("time", now()); put("count", count) }
        val category = when(stage) { "CALLS_READ_FAILED" -> "calls"; "SMS_READ_FAILED" -> "sms"; else -> null }
        val changes = mutableMapOf<String, JsonElement>("events" to JsonArray(events))
        if (category != null) {
            changes["category_problems"] = JsonObject(old["category_problems"]?.jsonObject.orEmpty() + (category to JsonPrimitive("PROVIDER")))
            val status = db.rawQuery("SELECT envelope FROM category_status WHERE category=?", arrayOf(category)).use {
                if (it.moveToFirst()) decode(it.getString(0)) else buildJsonObject { }
            }
            db.insertWithOnConflict("category_status", null, ContentValues().apply {
                put("category", category); put("envelope", encode(JsonObject(status + ("problem" to JsonPrimitive("PROVIDER")))))
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
        update(db, id, JsonObject(old + changes))
    }
    fun acknowledge(id: String, archive: String, records: List<ArchiveRecord>, acknowledgedAt: String) = transaction { db ->
        val old = read(db, id) ?: throw ArchiveFailure(ArchiveError.LOCAL_STORAGE)
        records.forEach { record ->
            db.insertOrThrow("details", null, ContentValues().apply {
                put("attempt", id); put("envelope", encode(buildJsonObject {
                    put("source_id", record.sourceId); put("data", record.data); put("acknowledged_at", acknowledgedAt)
                }))
            })
            remember(db, archive, fingerprint(record))
            db.delete("pending", "id=?", arrayOf(key("$archive:${record.sourceId}:${record.revision}")))
        }
        update(db, id, buildJsonObject {
            old.forEach { (k,v) -> put(k,v) }
            for(category in listOf("calls", "sms")) put(category, old[category]!!.jsonPrimitive.int + records.count { it.data["category"]!!.jsonPrimitive.content == category })
        })
    }
    fun skipped(id: String, record: SkippedRecord) = transaction { db ->
        require(record.category in setOf("calls", "sms"))
        if (read(db, id) == null) throw ArchiveFailure(ArchiveError.LOCAL_STORAGE)
        db.insertOrThrow("details", null, ContentValues().apply {
            put("attempt", id); put("envelope", encode(buildJsonObject {
                put("source_id", record.sourceId); put("skipped_reason", record.reason.name); put("observed_at", now())
                put("data", buildJsonObject { put("category", record.category) })
            }))
        })
    }
    fun finish(id: String, outcome: String, completeCategories: Set<String> = emptySet()) = transaction { db ->
        val old = read(db,id) ?: return@transaction
        require(completeCategories.all { it in setOf("calls", "sms") })
        update(db,id,JsonObject(old + mapOf("outcome" to JsonPrimitive(outcome), "finished" to JsonPrimitive(now()),
            "complete_categories" to JsonArray(completeCategories.map { JsonPrimitive(it) }))))
        completeCategories.forEach { category ->
            db.insertWithOnConflict("category_status", null, ContentValues().apply {
                put("category", category); put("envelope", encode(buildJsonObject {
                    put("time", now()); put("destination", old.getValue("destination"))
                }))
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }
    fun lastSuccess(): Map<String, Long> = transaction { db ->
        db.rawQuery("SELECT category, envelope FROM category_status", null).use { c -> buildMap {
            while(c.moveToNext()) decode(c.getString(1))["time"]?.jsonPrimitive?.long?.let { put(c.getString(0), it) }
        } }
    }
    fun categoryProblems(): Map<String, ArchiveError> = transaction { db ->
        db.rawQuery("SELECT category, envelope FROM category_status", null).use { c -> buildMap {
            while(c.moveToNext()) decode(c.getString(1))["problem"]?.jsonPrimitive?.content?.let {
                put(c.getString(0), ArchiveError.valueOf(it))
            }
        } }
    }
    private fun prune(db: SQLiteDatabase) {
        val cutoff = now() - 30L * 24 * 60 * 60 * 1000
        db.execSQL("DELETE FROM details WHERE attempt IN (SELECT id FROM attempts WHERE created < ?)", arrayOf(cutoff))
        db.delete("attempts", "created < ?", arrayOf(cutoff.toString()))
    }
    fun list(offset: Int = 0): List<JsonObject> = transaction { db ->
        require(offset >= 0)
        prune(db)
        db.rawQuery("SELECT envelope FROM attempts ORDER BY created DESC, rowid DESC LIMIT 100 OFFSET ?", arrayOf(offset.toString())).use { c -> buildList { while(c.moveToNext()) add(decode(c.getString(0))) } }
    }
    fun attempt(id: String): JsonObject? = transaction { db -> prune(db); read(db, id) }
    fun detailPage(id: String, offset: Int = 0): List<JsonObject> = transaction { db ->
        prune(db)
        db.rawQuery("SELECT envelope FROM details WHERE attempt=? ORDER BY id LIMIT 100 OFFSET ?", arrayOf(id, offset.toString())).use { c ->
            buildList { while(c.moveToNext()) add(decode(c.getString(0))) }
        }
    }
    fun details(id: String): List<ArchiveRecord> = transaction { db ->
        prune(db)
        db.rawQuery("SELECT envelope FROM details WHERE attempt=? ORDER BY id", arrayOf(id)).use { c -> buildList {
            while(c.moveToNext()) { val d=decode(c.getString(0)); if (d["acknowledged_at"] != null) add(ArchiveRecord(d["source_id"]!!.jsonPrimitive.content,d["data"]!!.jsonObject)) }
        } }
    }
    private fun key(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun fingerprint(record: ArchiveRecord) = JsonObject(record.identity() + ("category" to record.data.getValue("category")))
    private fun remember(db: SQLiteDatabase, archive: String, identity: JsonObject) {
        db.insertWithOnConflict("known", null, ContentValues().apply {
            put("id", key("$archive:${identity.getValue("source_id").jsonPrimitive.content}"))
            put("envelope", encode(JsonObject(identity + ("archive_id" to JsonPrimitive(archive)))))
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun journal(attempt: String): ArchiveJournal = object : ArchiveJournal {
        override fun known(archive: String) = this@AttemptStore.known(archive)
        override fun pending(archive: String): List<JsonObject> = transaction { db ->
            db.rawQuery("SELECT envelope FROM pending", null).use { c -> buildList {
                while(c.moveToNext()) { val item = decode(c.getString(0)); if(item["archive_id"] == JsonPrimitive(archive)) add(item) }
            } }
        }
        override fun sending(archive: String, records: List<ArchiveRecord>) { transaction { db ->
            records.forEach { record -> db.insertWithOnConflict("pending", null, ContentValues().apply {
                put("id", key("$archive:${record.sourceId}:${record.revision}"))
                put("envelope", encode(JsonObject(fingerprint(record) + mapOf("archive_id" to JsonPrimitive(archive), "attempt" to JsonPrimitive(attempt)))))
            }, SQLiteDatabase.CONFLICT_IGNORE) }
        } }
        override fun observed(archive: String, records: List<ArchiveRecord>) { transaction { db ->
            records.forEach { remember(db, archive, fingerprint(it)) }
        } }
        override fun recovered(archive: String, identities: List<JsonObject>) { transaction { db ->
            identities.forEach { identity ->
                remember(db, archive, JsonObject(identity - "attempt"))
                db.delete("pending", "id=?", arrayOf(key("$archive:${identity.getValue("source_id").jsonPrimitive.content}:${identity.getValue("revision").jsonPrimitive.content}")))
            }
            identities.groupBy { it.getValue("attempt") }.forEach { (original, recovered) ->
                val old = read(db, attempt) ?: throw ArchiveFailure(ArchiveError.LOCAL_STORAGE)
                val event = buildJsonObject { put("stage", "RECOVERED"); put("time", now()); put("count", recovered.size); put("related_attempt", original) }
                update(db, attempt, JsonObject(old + ("events" to JsonArray(old.getValue("events").jsonArray.takeLast(199) + event))))
            }
        } }
    }
    fun known(archive: String): List<JsonObject> = transaction { db ->
        db.rawQuery("SELECT envelope FROM known",null).use { c -> buildList {
            while(c.moveToNext()) { val item=decode(c.getString(0)); if(item["archive_id"]!!.jsonPrimitive.content == archive) add(item) }
        } }
    }
    fun clear() = transaction { db ->
        db.rawQuery("SELECT envelope FROM attempts", null).use { c ->
            while (c.moveToNext()) if (decode(c.getString(0))["outcome"]?.jsonPrimitive?.content in setOf("running", "queued", "retry_waiting"))
                throw ArchiveFailure(ArchiveError.BUSY)
        }
        db.delete("details",null,null); db.delete("attempts",null,null)
    }
    companion object {
        private val lock = Any()
        val safeStages = setOf("QUEUED", "READING", "RECONCILING", "UPLOADING", "ACKNOWLEDGED", "SKIPPED", "READ_FAILED", "CALLS_READ_FAILED", "SMS_READ_FAILED", "RETRY_WAITING", "CANCELLING", "STOPPING", "FAILED", "FINISHED", "RECOVERED", "AMBIGUOUS", "ARCHIVE_GAP", "UNCERTAIN", "INTERRUPTED") + SkipReason.entries.map { "SKIP_${it.name}" }
    }
}
