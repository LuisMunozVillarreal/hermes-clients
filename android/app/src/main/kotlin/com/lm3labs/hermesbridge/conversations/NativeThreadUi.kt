package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.view.setPadding
import com.lm3labs.hermesbridge.R
import kotlinx.coroutines.*

internal class NativeThreadUi(val host: NativeHost) {
    val context = host.activity
    val scope = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
    private val session = host.session
    private val dialogs = mutableSetOf<AlertDialog>()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun color(id: Int) = context.getColor(id)
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    fun strip(row: LinearLayout) = HorizontalScrollView(context).apply { addView(row) }
    fun label(value: CharSequence, size: Float = 16f) = TextView(context).apply {
        textSize = size
        text = value
        setTextColor(color(R.color.on_surface))
        setLinkTextColor(color(R.color.primary))
        setLineSpacing(0f, 1.12f)
        setPadding(dp(4))
    }
    fun button(title: String, click: (Button) -> Unit) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        text = title
        isAllCaps = false
        textSize = 14f
        minWidth = dp(48)
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        setTextColor(color(R.color.primary))
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { if (active()) click(this) }
    }
    fun active() = scope.isActive && session == host.session
    fun checkActive() { if (!active()) throw CancellationException() }
    fun runAction(error: String, control: View? = null, block: suspend () -> Unit): Job {
        control?.isEnabled = false
        return scope.launch {
            try {
                checkActive()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active()) host.notify(if (e is NativeFailure && e.uncertain) "Result uncertain. Refresh before retrying." else error)
            } finally {
                control?.isEnabled = true
            }
        }
    }
    fun copy(text: String) {
        runAction("Could not copy text.") {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Message", text))
        }
    }
    fun dialog(builder: AlertDialog.Builder, cleanup: () -> Unit = {}): AlertDialog {
        checkActive()
        val dialog = builder.create()
        dialogs.add(dialog)
        dialog.setOnDismissListener { dialogs.remove(dialog); cleanup() }
        dialog.show()
        return dialog
    }
    fun dispose() {
        scope.cancel()
        dialogs.toList().forEach { it.dismiss() }
    }
}
