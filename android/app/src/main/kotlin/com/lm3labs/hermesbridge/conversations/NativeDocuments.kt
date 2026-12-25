package com.lm3labs.hermesbridge.conversations

import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Activity results can arrive before the returning owner has unlocked the app. */
internal class NativeDocuments(private val host: WorkspaceActivity) {
    private var recipient: NativeEditor? = null
    private var selected: List<Uri>? = null
    private var export: ByteArray? = null
    private var destination: Uri? = null
    private val pick = host.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        selected = it
        resume()
    }
    private val create = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        destination = it.data?.data?.takeIf { _ -> it.resultCode == android.app.Activity.RESULT_OK }
        if (destination == null) export = null
        resume()
    }

    fun pick(editor: NativeEditor) {
        if (!host.active) return
        recipient = editor
        try { pick.launch(arrayOf("*/*")) } catch (_: Exception) {
            recipient = null
            host.toast(R.string.workspace_file_error)
        }
    }

    fun save(name: String, mime: String, data: ByteArray) {
        if (!host.active) return
        if (export != null) return host.toast(R.string.workspace_busy)
        export = data
        val safeName = name.filterNot { it.isISOControl() || it in "/\\" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
            .trim('.', ' ').take(180).ifBlank { "attachment" }
        try {
            create.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime.ifBlank { "application/octet-stream" }).putExtra(Intent.EXTRA_TITLE, safeName))
        } catch (_: Exception) {
            export = null
            host.toast(R.string.workspace_save_error)
        }
    }

    fun resume() {
        if (!host.active) return
        selected?.let { uris ->
            val target = recipient
            selected = null
            recipient = null
            if (uris.isNotEmpty() && target != null) {
                if (uris.size <= 16 && uris.all { host.hasDocumentGrant(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) })
                    target.stage(uris)
                else host.toast(R.string.workspace_file_error)
            }
        }
        val uri = destination ?: return
        destination = null
        val bytes = export ?: return
        export = null
        if (!host.hasDocumentGrant(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) return host.toast(R.string.workspace_save_error)
        host.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { requireNotNull(host.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) } }.isSuccess
            }
            host.toast(if (ok) R.string.workspace_saved else R.string.workspace_save_error)
        }
    }

    fun clear() {
        recipient = null
        selected = null
        export = null
        destination = null
    }
}
