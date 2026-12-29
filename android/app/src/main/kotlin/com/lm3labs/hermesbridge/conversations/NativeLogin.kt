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
import androidx.core.widget.doAfterTextChanged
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

internal class NativeConnections(
    private val activity: WorkspaceActivity,
    private val savedAddress: String?,
    status: CharSequence?,
    val editing: Boolean,
    connect: (String, String) -> Unit,
    cancel: () -> Unit,
) {
    private val context: Context = activity
    val connectionStatus = TextView(activity).apply {
        text = status ?: activity.getString(R.string.connections_offline)
        setTextColor(activity.getColor(R.color.primary))
    }
    private val address = field(R.string.workspace_address, InputType.TYPE_TEXT_VARIATION_URI).apply { setText(savedAddress) }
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
    private val forget = context.textAction(R.string.connections_forget, activity::forgetServer)
    private val trusted = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun showTrust() {
        trusted.removeAllViews()
        for (pin in activity.trust.saved) {
            trusted.addView(TextView(context).apply {
                text = context.getString(R.string.trust_saved, pin.server, pin.fingerprint)
            })
            trusted.addView(context.textAction(R.string.trust_revoke) { activity.revoke(pin.server) })
        }
        if (!editing && (savedAddress != null || trusted.childCount > 0)) {
            trusted.addView(TextView(context).apply { setText(R.string.connections_forget_details) })
            trusted.addView(forget)
        }
    }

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
                setText(R.string.connections_title)
                setTextColor(context.getColor(R.color.on_surface))
                textSize = 28f
                isAccessibilityHeading = true
                setPadding(0, 0, 0, context.space(12))
            })
            addView(TextView(context).apply {
                setText(R.string.connections_server)
                isAccessibilityHeading = true
                textSize = 20f
            })
            addView(connectionStatus)
            if (status == null || editing) {
                addView(TextView(context).apply { setText(R.string.connections_remember) })
                for (input in listOf(address, token)) addView(TextInputLayout(context).apply {
                    boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                    setPadding(0, context.space(12), 0, context.space(8))
                    addView(input)
                })
                addView(error)
                addView(submit)
                addView(stop)
                if (editing) stop.visibility = View.VISIBLE
            } else {
                addView(TextView(context).apply { text = savedAddress })
                addView(context.textAction(R.string.connections_edit) { activity.connections(editing = true) })
                addView(context.textAction(R.string.workspace_disconnect) { if (activity.active) activity.disconnect() })
                addView(context.textAction(R.string.workspace_back, activity::returnToWorkspace))
            }
            showTrust()
            addView(trusted)
            addView(TextView(context).apply {
                setPadding(0, context.space(20), 0, 0)
                setText(R.string.connections_archive_details)
            })
            addView(context.textAction(R.string.workspace_archive, activity::archive))
            addView(LinearLayout(context).apply {
                addView(context.textAction(R.string.receiver_label, activity::receiver))
                addView(context.textAction(R.string.vpn_label, activity::vpn))
            })
        })
        address.doAfterTextChanged { token.text?.clear() }
        token.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        token.setOnEditorActionListener { _, action, _ -> action == EditorInfo.IME_ACTION_DONE && submit.performClick() }
    }

    private fun field(label: Int, variation: Int) = TextInputEditText(context).apply {
        setHint(label)
        isSingleLine = true
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    fun retry(origin: String, key: String) {
        if (address.text.toString().trim() == origin) token.setText(key)
    }

    fun busy() {
        forget.isEnabled = false
        submit.isEnabled = false
        address.isEnabled = false
        token.isEnabled = false
        submit.setText(R.string.workspace_joining)
        stop.visibility = View.VISIBLE
        error.text = ""
        error.visibility = View.GONE
    }

    fun idle(reason: String = "") {
        forget.isEnabled = true
        submit.isEnabled = true
        address.isEnabled = true
        token.isEnabled = true
        submit.setText(R.string.workspace_join)
        stop.visibility = if (editing) View.VISIBLE else View.GONE
        error.text = reason
        error.visibility = if (reason.isBlank()) View.GONE else View.VISIBLE
    }
}