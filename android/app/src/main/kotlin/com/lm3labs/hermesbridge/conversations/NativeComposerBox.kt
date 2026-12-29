package com.lm3labs.hermesbridge.conversations

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

@Serializable
internal data class ComposerFile(
    val name: String, val mime: String, val voice: Boolean = false,
    val local: String = UUID.randomUUID().toString(), val remote: String? = null,
)

@Serializable
internal data class ComposerDraft(
    val text: String = "", val files: List<ComposerFile> = emptyList(),
    val reply: String? = null, val at: Long? = null,
) {
    fun expired() = at != null && at <= System.currentTimeMillis() / 1000
}

@Serializable
internal data class ComposerItem(
    val session: String?, val draft: ComposerDraft, val mode: String,
    val id: String = UUID.randomUUID().toString(), val status: String = "queued",
) {
    fun body() = JSONObject().put("requestId", id).put("session", session ?: JSONObject.NULL)
        .put("text", draft.text).put("mode", mode).put("replyTo", draft.reply).put("at", draft.at)
        .put("files", JSONArray(draft.files.map { checkNotNull(it.remote) }))
}

private fun key(session: String?) = session?.let { "chat:$it" } ?: "new"

@Serializable
internal data class ComposerState(
    val drafts: Map<String, ComposerDraft> = emptyMap(),
    val pending: List<ComposerItem> = emptyList(), val silence: Int = 3,
    val busyMode: String = "queue",
) {
    fun draft(session: String?) = drafts[key(session)] ?: ComposerDraft()
    fun attachments() = (drafts.values + pending.map { it.draft }).flatMap { it.files }.map { it.local }.toSet()
}

// Serialize short metadata transactions across editors. Never hold the disk lane over network IO.
internal class NativeComposerBox(root: File, account: String) {
    constructor(host: NativeHost) : this(host.activity.noBackupFilesDir, host.account)
    private val directory = File(root, "composer-" + UUID.nameUUIDFromBytes(account.toByteArray()))
    private val metadata = File(directory, "state.json")
    init { require(account.isNotBlank()) }

    companion object {
        private val disk = Dispatchers.IO.limitedParallelism(1)
        private val draining = Mutex()
        val isDraining get() = draining.isLocked
        val changes = MutableStateFlow(0L)
        val active = MutableStateFlow<String?>(null)
    }

    fun file(ref: ComposerFile): File {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        return File(directory, UUID.fromString(ref.local).toString())
    }

    private fun load(): ComposerState = if (metadata.exists()) Json.decodeFromString(metadata.readText()) else ComposerState()
    suspend fun read() = withContext(disk) { load() }

    private suspend fun update(change: (ComposerState) -> ComposerState) = withContext(disk) {
        val old = load()
        val next = change(old)
        if (next == old) return@withContext
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val temp = File(directory, "state.tmp")
        FileOutputStream(temp).use {
            it.write(Json.encodeToString(next).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), metadata.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        for (name in old.attachments() - next.attachments()) File(directory, UUID.fromString(name).toString()).delete()
        if (old.pending != next.pending) changes.update { it + 1 }
    }

    suspend fun busyMode(mode: String) = update { it.copy(busyMode = mode) }
    suspend fun silence(seconds: Int) = update { it.copy(silence = seconds.coerceIn(1, 30)) }
    suspend fun save(session: String?, draft: ComposerDraft) = update {
        it.copy(drafts = if (draft == ComposerDraft()) it.drafts - key(session) else it.drafts + (key(session) to draft))
    }

    suspend fun enqueue(session: String?, draft: ComposerDraft, mode: String, clear: Boolean = true): ComposerItem {
        require(draft.files.size <= 16 && draft.text.length <= 65536 && (draft.text.isNotBlank() || draft.files.isNotEmpty()))
        require(!draft.text.trimStart().startsWith('/') && (mode == "queue" || draft.files.all { it.voice }))
        val item = ComposerItem(session, draft, mode)
        update { it.copy(pending = it.pending + item, drafts = if (clear) it.drafts - key(session) else it.drafts) }
        return item
    }

    private suspend fun replace(item: ComposerItem, next: ComposerItem?): Boolean {
        var replaced = false
        update { state ->
            state.copy(pending = state.pending.mapNotNull {
                if (it != item) it else { replaced = true; next }
            })
        }
        return replaced
    }

    suspend fun resolve(item: ComposerItem, retry: Boolean) {
        if (active.value == item.id) return
        val draft = if (item.draft.expired()) item.draft.copy(at = null) else item.draft
        replace(item, if (retry) ComposerItem(item.session, draft, item.mode) else null)
    }

    suspend fun drain(api: NativeApi, delivered: (ComposerItem, JSONObject) -> Unit) = draining.withLock {
        val blocked = mutableSetOf<String?>()
        for (original in read().pending) {
            currentCoroutineContext().ensureActive()
            if (!blocked.add(original.session) || original.status !in setOf("queued", "uploading")) continue
            var item = original
            suspend fun mark(status: String, draft: ComposerDraft = item.draft): Boolean {
                val next = item.copy(status = status, draft = draft)
                if (!replace(item, next)) return false
                item = next
                return true
            }
            active.value = item.id
            try {
                if (item.draft.expired()) { mark("expired"); continue }
                if (!mark("uploading")) continue
                for (ref in item.draft.files) {
                    if (ref.remote != null) continue
                    val bytes = withContext(Dispatchers.IO) { file(ref).readBytes() }
                    val remote = api.upload(ref.name, ref.mime, bytes, ref.voice).getString("id")
                    require(remote.isNotBlank() && remote != "null")
                    val files = item.draft.files.map { if (it == ref) it.copy(remote = remote) else it }
                    check(mark("uploading", item.draft.copy(files = files)))
                }
                // A process killed after this commit leaves a review-only item. Uploads alone are safe to resume.
                if (!mark("sending")) continue
                if (item.draft.expired()) { mark("expired"); continue }
                currentCoroutineContext().ensureActive()
                val receipt = api.post("/send", item.body())
                val status = receipt.optString("status")
                if (status !in setOf("accepted", "completed", "queued", "scheduled") ||
                    (status != "scheduled" && (receipt.opt("session") as? String).isNullOrBlank())) {
                    mark("uncertain")
                    continue
                }
                if (!replace(item, null)) continue
                blocked.remove(item.session)
                runCatching { delivered(item, receipt) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val http = failure as? NativeFailure
                val state = when {
                    item.status == "sending" && (http == null || http.uncertain || http.status == 409 || http.status >= 500) -> "uncertain"
                    http?.status == 0 -> "queued"
                    failure is IOException && http == null && failure !is java.io.FileNotFoundException -> "queued"
                    else -> "failed"
                }
                mark(state)
                if (state == "queued") break
            } finally {
                active.value = null
            }
        }
    }
}

internal suspend fun drainNativeOutbox(host: NativeHost) = flushComposer(host) { }

internal suspend fun flushComposer(host: NativeHost, accepted: (ComposerItem) -> Unit) {
    val account = host.account
    try {
        NativeComposerBox(host).drain(host.api) { item, receipt ->
            if (!host.scope.isActive || account != host.account) return@drain
            val id = receipt.opt("session") as? String
            accepted(item)
            val warning = receipt.optString("warning")
            if (warning.isNotBlank()) host.notify(warning)
            else if (receipt.optString("status") == "scheduled") host.notify("Scheduled")
            if (item.session == null && id != null && host.session == null) host.open(id) else host.refresh()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        host.notify("Could not update local storage. Check the outbox before resending.")
    }
}