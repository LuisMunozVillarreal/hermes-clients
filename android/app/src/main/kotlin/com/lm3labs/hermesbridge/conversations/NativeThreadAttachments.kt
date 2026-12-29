package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.util.Base64
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.*
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*
import org.json.JSONObject

private val office = setOf("wordprocessingml.document", "spreadsheetml.sheet", "presentationml.presentation")
    .map { "application/vnd.openxmlformats-officedocument.$it" }
private val pictures = setOf("image/png", "image/gif", "image/jpeg", "image/webp")
private val playable = setOf("video/webm", "video/mp4")
private val documents = setOf("text/plain", "text/csv", "text/markdown", "text/tab-separated-values", "application/json", "text/html")

internal fun NativeThreadUi.attachment(parent: LinearLayout, file: JSONObject) {
    val id = file.opt("id") as? String ?: return
    val name = file.opt("name") as? String ?: "Attachment"
    val type = file.opt("type") as? String ?: "application/octet-stream"
    val mime = type.substringBefore(';').trim().lowercase()
    val audio = mime.startsWith("audio/")
    val size = (file.opt("size") as? Number)?.let { " · $it bytes" }.orEmpty()
    val card = column().apply {
        setBackgroundColor(color(R.color.surface_container)); setPadding(dp(8))
        if (!audio) addView(label(name + size, 14f))
    }
    val download: (View) -> Unit = { control ->
        runAction("Could not download the file.", control) {
            val bytes = host.api.download(id)
            checkActive()
            host.save(name, type, bytes)
        }
    }
    if (audio) {
        card.addView(audioControls(id, name, download))
    } else {
        val actions = row()
        if (type in office || type in pictures || type in playable || type in documents || type == "application/pdf") {
            actions.addView(button("Preview") { preview(name, type, id) })
        }
        actions.addView(button("Download", download))
        card.addView(strip(actions))
    }
    (file.opt("transcript") as? String)?.takeIf { it.isNotBlank() }?.let {
        card.addView(label("Transcript\n$it").apply { setTextIsSelectable(true) })
    }
    parent.addView(card)
}

private fun decode(bytes: ByteArray): android.graphics.Bitmap {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    require(opts.outWidth in 1..32768 && opts.outHeight in 1..32768)
    opts.inJustDecodeBounds = false
    while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 2048) {
        opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
    }
    return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
}

private fun NativeThreadUi.preview(name: String, type: String, id: String) {
    val container = column().apply { setPadding(dp(12)) }
    val body = column()
    val pdf = type == "application/pdf"
    val status = label("Loading preview…", 14f)
    val previous = button("Previous") {}
    val next = button("Next") {}
    if (pdf) container.addView(strip(row().apply { addView(previous); addView(status); addView(next) }))
    else container.addView(status)
    val scroll = ScrollView(context).apply { addView(body) }
    container.addView(scroll)
    var job: Job? = null
    var page = 0
    var release: (() -> Unit)? = null
    val window = dialog(AlertDialog.Builder(context).setTitle(name).setView(container).setNegativeButton("Close", null)) {
        job?.cancel(); release?.invoke()
    }
    fun showText(value: CharSequence, shortened: Boolean) {
        body.addView(label(value).apply { setTextIsSelectable(true) })
        if (shortened) body.addView(label("Preview shortened. Download to read the full file.", 14f))
    }
    fun load(number: Int) {
        previous.isEnabled = false; next.isEnabled = false
        job = scope.launch {
            try {
                val result = if (pdf || type in office) host.api.get("/preview", mapOf("id" to id, "page" to number.toString())) else null
                val bytes = if (result == null) host.api.download(id) else ByteArray(0)
                ensureActive(); checkActive()
                if (!window.isShowing) return@launch
                when {
                    pdf || type in pictures -> {
                        val bitmap = withContext(Dispatchers.Default) {
                            if (pdf) {
                                val uri = requireNotNull(result).getString("image")
                                require(uri.startsWith("data:image/png;base64,iVBORw0KGgo"))
                                decode(Base64.decode(uri.substringAfter(','), Base64.DEFAULT))
                            } else decode(bytes)
                        }
                        if (!window.isShowing || !active()) return@launch
                        val image = ImageView(context).apply {
                            adjustViewBounds = true
                            contentDescription = if (pdf) "$name, page $number" else name
                            setImageBitmap(bitmap)
                        }
                        body.removeAllViews()
                        body.addView(image, -1, -2)
                        scroll.scrollTo(0, 0)
                    }
                    type in office -> showText((requireNotNull(result).get("text") as String).ifBlank { "No text to preview." }, result.optBoolean("truncated"))
                    type in documents -> {
                        val limit = 64 * 1024
                        val text = String(bytes, 0, minOf(bytes.size, limit), Charsets.UTF_8)
                        showText(if (type == "text/html") nativeThreadHtml(text) else text, bytes.size > limit)
                    }
                    else -> release = playVideo(body, bytes)
                }
                page = number
                status.isVisible = pdf
                status.text = "Page $page"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (page == 0) status.text = "Preview unavailable. Download to open the file."
                else if (active()) host.notify("Page $number is unavailable.")
            } finally {
                previous.isEnabled = page > 1
                next.isEnabled = page > 0
            }
        }
    }
    previous.setOnClickListener { load(page - 1) }
    next.setOnClickListener { load(page + 1) }
    load(1)
}

// Supply only the authenticated bytes. Never hand a server URL or bearer to the platform player.
internal class ThreadMedia(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun close() {}
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= bytes.size) return -1
        val start = position.toInt()
        val n = minOf(bytes.size - start, size)
        bytes.copyInto(buffer, offset, start, start + n)
        return n
    }
}

private fun NativeThreadUi.playVideo(body: LinearLayout, bytes: ByteArray): () -> Unit {
    val player = MediaPlayer()
    var released = false
    fun close() { if (!released) { released = true; player.release() } }
    try {
        player.setDataSource(ThreadMedia(bytes))
        body.addView(SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) { if (!released) player.setDisplay(holder) }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) { if (!released) player.setDisplay(null) }
            })
        }, -1, dp(220))
        val seek = SeekBar(context).apply { contentDescription = "Playback position" }
        val controls = row().apply { isVisible = false }
        val play = button("Play") {
            if (released) return@button
            if (player.isPlaying) { player.pause(); it.text = "Play" }
            else { player.start(); it.text = "Pause" }
        }
        controls.addView(play)
        val rates = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, .5f, .75f)
        var index = 0
        controls.addView(button("Speed 1×") {
            if (!released) runCatching {
                val playing = player.isPlaying
                index = (index + 1) % rates.size
                player.playbackParams = player.playbackParams.setSpeed(rates[index])
                if (!playing) player.pause()
                it.text = "Speed ${rates[index]}×"
            }.onFailure { host.notify("Speed unavailable.") }
        })
        body.addView(strip(controls)); body.addView(seek)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) { if (!released) player.seekTo(bar.progress) }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {}
        })
        player.setOnPreparedListener {
            if (!released && active()) {
                controls.isVisible = true
                seek.max = player.duration.coerceAtLeast(0)
                scope.launch {
                    while (!released && active()) {
                        if (!seek.isPressed) seek.progress = player.currentPosition
                        delay(400)
                    }
                }
            }
        }
        player.setOnCompletionListener { play.text = "Play" }
        player.setOnErrorListener { _, _, _ ->
            close(); body.removeAllViews(); body.addView(label("Preview unavailable. Download to open the file.")); true
        }
        player.prepareAsync()
        return ::close
    } catch (e: Exception) { close(); throw e }
}