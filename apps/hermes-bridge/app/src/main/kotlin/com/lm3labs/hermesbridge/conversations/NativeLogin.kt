package com.lm3labs.hermesbridge.conversations

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.lm3labs.hermesbridge.R

internal fun Context.space(value: Int) = (value * resources.displayMetrics.density).toInt()
internal fun Context.textAction(label: Int, click: () -> Unit) =
    MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        strokeWidth = 0
        setText(label)
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = context.space(48)
        setPaddingRelative(context.space(10), 0, context.space(10), 0)
        setOnClickListener { click() }
    }

internal class NativeLogin(
    private val context: Context,
    connect: (String, String) -> Unit,
    cancel: () -> Unit,
    archive: () -> Unit,
) {
    private val address = field(R.string.workspace_address, InputType.TYPE_TEXT_VARIATION_URI)
    private val token = field(R.string.workspace_key, InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val error = TextView(context).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setTextColor(context.getColor(R.color.error))
        visibility = View.GONE
    }
    private val submit = MaterialButton(context).apply {
        setText(R.string.workspace_join)
        isAllCaps = false
        setOnClickListener {
            val url = address.text.toString().trim()
            val key = token.text.toString().trim()
            if (url.isBlank() || key.isBlank()) idle(context.getString(R.string.workspace_incompatible))
            else {
                token.text?.clear()
                connect(url, key)
            }
        }
    }
    private val stop = context.textAction(android.R.string.cancel, cancel).apply { visibility = View.GONE }
    val view = ScrollView(context).apply {
        isFillViewport = true
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            val inset = context.space(24)
            setPadding(inset, inset, inset, inset)
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }, context.space(56), context.space(56))
            addView(TextView(context).apply {
                setText(R.string.app_name)
                setPadding(0, context.space(16), 0, 0)
                setTextColor(context.getColor(R.color.primary))
            })
            addView(TextView(context).apply {
                setText(R.string.workspace_conversations)
                setTextColor(context.getColor(R.color.on_surface))
                textSize = 28f
                isAccessibilityHeading = true
                setPadding(0, 0, 0, context.space(12))
            })
            for (input in listOf(address, token)) addView(TextInputLayout(context).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                setPadding(0, context.space(12), 0, context.space(8))
                addView(input)
            })
            addView(error)
            addView(submit)
            addView(stop)
            addView(context.textAction(R.string.workspace_archive, archive))
        })
        token.imeOptions = EditorInfo.IME_ACTION_DONE
        token.setOnEditorActionListener { _, action, _ -> action == EditorInfo.IME_ACTION_DONE && submit.performClick() }
    }

    private fun field(label: Int, variation: Int) = TextInputEditText(context).apply {
        setHint(label)
        isSingleLine = true
        isSaveEnabled = false
        inputType = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    fun busy() {
        submit.isEnabled = false
        address.isEnabled = false
        token.isEnabled = false
        submit.setText(R.string.workspace_joining)
        stop.visibility = View.VISIBLE
        error.visibility = View.GONE
    }

    fun idle(reason: String = "") {
        submit.isEnabled = true
        address.isEnabled = true
        token.isEnabled = true
        submit.setText(R.string.workspace_join)
        stop.visibility = View.GONE
        error.text = reason
        error.visibility = if (reason.isBlank()) View.GONE else View.VISIBLE
    }
}
