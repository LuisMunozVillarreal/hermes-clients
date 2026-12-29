package com.lm3labs.hermesbridge.conversations

import android.app.AlertDialog
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.conversations.alerts.ClientsAlerts
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject

/** One unlocked profile. Views, requests and credentials never cross a disconnect. */
internal class NativeWorkspace(
    override val activity: WorkspaceActivity,
    override val api: NativeApi,
    override val hello: JSONObject,
    private val token: String,
    private val documents: NativeDocuments,
) : NativeHost {
    override val scope = MainScope()
    override val account = "${api.origin}:${hello.getString("identity")}".encodeUtf8().sha256().hex()
    override val device = UUID.randomUUID().toString()
    override var session: String? = null
        private set
    private enum class Screen { HOME, THREAD, ACTIVITY }
    private var screen = Screen.HOME
    private var previous = Screen.HOME
    private var panel: NativePanel? = null
    var editor: NativeEditor? = null
        private set
    private var pageInfo: Job? = null
    private var alerts: CheckBox? = null
    private val updateAlerts: () -> Unit = { alerts?.isChecked = ClientsAlerts.enabled(account) }
    private val feed = NativeFeed(this)
    val view = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val title = TextView(activity).apply {
        textSize = 19f
        isAccessibilityHeading = true
        setTextColor(context.getColor(R.color.on_surface))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val status = TextView(activity).apply {
        setTextColor(context.getColor(R.color.primary))
        setText(R.string.workspace_connected)
        textSize = 13f
    }
    val connectionStatus get() = status.text
    private fun icon(label: Int, image: Int, action: () -> Unit) = activity.textAction(label, action).apply {
        contentDescription = text
        text = ""
        setIconResource(image)
        iconPadding = 0
        iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
        tooltipText = contentDescription
    }
    private val tasks = icon(R.string.workspace_tasks, R.drawable.ic_chat_pulse, ::activityCentre)
    private val chats by lazy { NativeList(this) }
    private val panes = LinearLayout(activity)
    private val detail = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val sidebar = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var wide = activity.resources.configuration.screenWidthDp >= 760

    init {
        view.addView(panes, MATCH_PARENT, MATCH_PARENT)
        panes.addView(sidebar)
        panes.addView(detail, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        view.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val expanded = right - left >= activity.space(760)
            if (wide != expanded) {
                wide = expanded
                layoutPanes()
                if (wide) chats.refresh()
            }
        }
    }

    private fun layoutPanes() {
        val showList = screen == Screen.HOME || (wide && screen == Screen.THREAD)
        sidebar.visibility = if (showList) View.VISIBLE else View.GONE
        sidebar.layoutParams = LinearLayout.LayoutParams(
            if (screen == Screen.HOME) MATCH_PARENT else activity.space(340), MATCH_PARENT)
        detail.visibility = if (screen == Screen.HOME) View.GONE else View.VISIBLE
    }

    private fun bar() = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(context.space(12), context.space(4), context.space(6), context.space(4))
        minimumHeight = context.space(56)
    }

    private fun header(): LinearLayout = bar().apply {
        if (screen == Screen.HOME) {
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }, context.space(30), context.space(30))
        } else {
            addView(context.textAction(R.string.workspace_back) { back() }.apply {
                contentDescription = text
                text = "‹"
                textSize = 26f
            }, context.space(44), WRAP_CONTENT)
        }
        title.setPaddingRelative(context.space(8), 0, 0, 0)
        addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (screen == Screen.HOME) addView(context.textAction(R.string.connections_title) { activity.connections() })
        if (screen == Screen.THREAD) addView(tasks, context.space(48), WRAP_CONTENT)
        addView(context.textAction(R.string.workspace_more) {}.apply {
            contentDescription = text
            text = "⋮"
            textSize = 22f
            setOnClickListener { anchor ->
                PopupMenu(context, anchor).apply {
                    menu.add(R.string.workspace_commands).setOnMenuItemClickListener { commands(); true }
                    menu.add(R.string.chat_refresh).setOnMenuItemClickListener { refresh(); true }
                    menu.add(R.string.nav_settings).setOnMenuItemClickListener { settings(); true }
                }.show()
            }
        }, context.space(44), WRAP_CONTENT)
    }

    private fun display(next: Screen, target: String? = null, nextId: String? = session) {
        if (!scope.isActive) return
        pageInfo?.cancel()
        editor?.dispose()
        editor = null
        panel?.dispose()
        session = nextId
        (title.parent as? LinearLayout)?.removeView(title)
        (tasks.parent as? LinearLayout)?.removeView(tasks)
        (status.parent as? LinearLayout)?.removeView(status)
        sidebar.removeAllViews()
        detail.removeAllViews()
        screen = next
        title.setText(when (next) {
            Screen.HOME -> R.string.workspace_conversations
            Screen.ACTIVITY -> R.string.workspace_tasks
            Screen.THREAD -> if (session == null) R.string.chat_new else R.string.workspace_conversations
        })
        if (next != Screen.ACTIVITY) {
            if (next == Screen.HOME) sidebar.addView(header(), MATCH_PARENT, WRAP_CONTENT)
            sidebar.addView(chats.view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            sidebar.addView(bar().apply {
                addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(context.textAction(R.string.workspace_archive, ::archive))
                if (next == Screen.HOME) addView(tasks, context.space(48), WRAP_CONTENT)
                addView(icon(R.string.nav_settings, R.drawable.ic_settings_24, ::settings), context.space(48), WRAP_CONTENT)
            }, MATCH_PARENT, WRAP_CONTENT)
        }
        panel = when (next) {
            Screen.HOME -> null
            Screen.THREAD -> NativeThread(this, target)
            Screen.ACTIVITY -> NativeActivityCentre(this)
        }
        panel?.let {
            detail.addView(header(), MATCH_PARENT, WRAP_CONTENT)
            detail.addView(it.view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        if (next == Screen.THREAD) {
            editor = NativeComposer(this).also { detail.addView(it.view, MATCH_PARENT, WRAP_CONTENT) }
        }
        layoutPanes()
        refresh()
        feed.presence()
    }

    override fun open(id: String?, message: String?) {
        display(Screen.THREAD, message, id)
    }
    override fun list() {
        display(Screen.HOME, nextId = null)
    }
    override fun activityCentre() {
        if (screen == Screen.ACTIVITY) return
        previous = screen
        display(Screen.ACTIVITY)
    }
    override fun requestInput(id: String) {
        activityCentre()
        (panel as? NativeActivityCentre)?.detail(id)
    }
    fun back(): Boolean {
        when (screen) {
            Screen.ACTIVITY -> display(previous)
            Screen.THREAD -> list()
            Screen.HOME -> return false
        }
        return true
    }
    val reading get() = session.takeIf { screen == Screen.THREAD && activity.active }
    override fun refresh() {
        if (!activity.active || !scope.isActive) return
        if (sidebar.visibility == View.VISIBLE) chats.refresh()
        panel?.refresh()
        editor?.refresh()
        if (pageInfo?.isActive == true || screen == Screen.ACTIVITY) return
        pageInfo = scope.launch {
            try {
                reading?.let { id ->
                    api.get("/sessions", mapOf("session" to id)).optJSONArray("sessions")?.optJSONObject(0)
                        ?.optString("title")?.takeIf { it.isNotBlank() }?.let { title.text = it }
                }
                val sessions = api.get("/activity").optJSONObject("sessions") ?: return@launch
                val count = sessions.keys().asSequence().sumOf { sessions.optJSONObject(it)?.optJSONArray("requests")?.length() ?: 0 }
                tasks.contentDescription = if (count == 0) activity.getString(R.string.workspace_tasks)
                    else activity.getString(R.string.workspace_tasks_count, count)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { tasks.contentDescription = activity.getString(R.string.workspace_tasks) }
        }
    }
    fun event(data: JSONObject) {
        panel?.event(data)
        editor?.event(data)
    }
    fun online(value: Boolean) {
        WorkspaceTile.connected = value
        status.setText(if (value) R.string.workspace_connected else R.string.workspace_retrying)
        activity.updateConnectionStatus(status.text)
    }
    override fun settings() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = context.space(20)
            setPadding(padding, padding, padding, 0)
            addView(TextView(context).apply { text = api.origin })
            val toggle = CheckBox(context).apply {
                setText(R.string.workspace_alerts)
                setOnClickListener {
                    val config = JSONObject().put("enabled", isChecked).put("identity", account)
                        .put("url", api.origin).put("token", if (isChecked) token else "").put("device", device)
                    isChecked = ClientsAlerts.enabled(account)
                    ClientsAlerts.configure(activity, config.toString())
                }
            }
            alerts = toggle
            updateAlerts()
            addView(toggle)
            addView(TextView(context).apply { setText(R.string.workspace_alert_details) })
        }
        AlertDialog.Builder(activity).setTitle(R.string.nav_settings).setView(box)
            .setNeutralButton(R.string.connections_title) { _, _ -> activity.connections() }
            .setPositiveButton(android.R.string.ok, null).setOnDismissListener { alerts = null }.show()
    }
    override fun commands() = showNativeCommands(this)
    override fun archive() = activity.archive()
    override fun draft(text: String, reply: String?) { editor?.draft(text, reply) }
    override fun save(name: String, mime: String, data: ByteArray) = documents.save(name, mime, data)
    override fun pickFiles() { editor?.let(documents::pick) }
    override fun microphone(allowed: () -> Unit) = activity.requestAudio(allowed)
    override fun notify(text: String) {
        if (scope.isActive && activity.active) Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }
    fun resume() {
        ClientsAlerts.readers.register(device, account) { reading }
        ClientsAlerts.observers.add(updateAlerts)
        updateAlerts()
        editor?.resume()
        feed.start()
    }
    fun pause(awaitingMicrophone: Boolean) {
        ClientsAlerts.readers.remove(device)
        ClientsAlerts.observers.remove(updateAlerts)
        feed.stop()
        if (!awaitingMicrophone) editor?.pause()
    }
    fun close() {
        ClientsAlerts.readers.remove(device)
        ClientsAlerts.observers.remove(updateAlerts)
        editor?.dispose()
        panel?.dispose()
        chats.dispose()
        scope.cancel()
        api.close()
        WorkspaceTile.connected = false
    }
}