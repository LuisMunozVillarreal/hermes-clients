package com.lm3labs.hermesbridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lm3labs.hermesbridge.archive.StageProgress
import com.lm3labs.hermesbridge.archive.guidance
import com.lm3labs.hermesbridge.conversations.workspaceIntent
import com.lm3labs.hermesbridge.ui.MainUiState
import com.lm3labs.hermesbridge.ui.MainViewModel
import kotlinx.coroutines.launch
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding

fun formatInstalledVersion(versionName: String, versionCode: Int): String =
    "Version $versionName ($versionCode)"

fun permissionStatusResource(
    hasCallLogPermission: Boolean,
    hasSmsPermission: Boolean,
    hasControlPermission: Boolean,
    shouldShowCallRationale: Boolean,
): Int = when {
    !hasCallLogPermission && !hasSmsPermission ->
        if (shouldShowCallRationale) R.string.status_rationale_read else R.string.status_denied
    hasCallLogPermission && hasSmsPermission && hasControlPermission -> R.string.permission_all_granted
    hasCallLogPermission && hasSmsPermission -> R.string.permission_call_sms_direct_only
    hasCallLogPermission && hasControlPermission -> R.string.permission_granted
    hasCallLogPermission -> R.string.permission_direct_only
    hasSmsPermission && hasControlPermission -> R.string.status_sms_wireguard
    hasSmsPermission -> R.string.status_sms_only
    // Unreachable for the 8 valid permission combinations above; retained to satisfy Kotlin's
    // when-expression exhaustiveness requirement.
    else -> R.string.status_denied
}

private const val STATE_SELECTED_PAGE = "selected_page"

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private lateinit var statusText: TextView
    private lateinit var scheduleStatusText: TextView
    private lateinit var syncButton: Button
    private lateinit var cancelSyncButton: Button
    private lateinit var syncProgress: ProgressBar
    private var activeOperation: String? = null
    private var live = com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.value
    private var confirmations: Map<String, String>? = emptyMap()
    private var connectionSummary = ""
    private lateinit var connectionStatus: TextView
    private lateinit var vpnAction: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val topAppBar = findViewById<View>(R.id.top_app_bar)
        val initialToolbarTopPadding = topAppBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(topAppBar) { view, insets ->
            view.updatePadding(
                top = initialToolbarTopPadding +
                    insets.getInsets(WindowInsetsCompat.Type.statusBars()).top,
            )
            insets
        }
        ViewCompat.requestApplyInsets(topAppBar)
        statusText = findViewById(R.id.tv_status)
        scheduleStatusText = findViewById(R.id.tv_schedule_status)
        syncProgress = findViewById(R.id.progress_sync)
        connectionStatus = findViewById(R.id.service_status)
        vpnAction = findViewById(R.id.btn_vpn_fix)
        fun link(target: Class<*>, vararg buttons: Int) {
            buttons.forEach { id ->
                findViewById<Button>(id).setOnClickListener { startActivity(Intent(this, target)) }
            }
        }
        link(com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java, R.id.btn_receiver_setup, R.id.open_receiver)
        link(com.lm3labs.hermesbridge.ui.PermissionsActivity::class.java, R.id.btn_choose_data,
            R.id.home_permissions, R.id.home_notifications, R.id.open_permissions)
        link(com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java, R.id.btn_vpn_fix, R.id.open_vpn)
        link(com.lm3labs.hermesbridge.ui.HelpActivity::class.java, R.id.open_help)
        findViewById<Button>(R.id.open_workspace).setOnClickListener { startActivity(workspaceIntent()) }
        link(com.lm3labs.hermesbridge.voice.VoiceActivity::class.java, R.id.btn_live_voice)

        val bottomNavigation = findViewById<BottomNavigationView>(R.id.bottom_navigation)
        bottomNavigation.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }
        val selectedPage = savedInstanceState?.getInt(STATE_SELECTED_PAGE, R.id.nav_overview)
            ?: R.id.nav_overview
        bottomNavigation.selectedItemId = selectedPage
        showPage(selectedPage)
        findViewById<Button>(R.id.btn_view_synced).setOnClickListener {
            bottomNavigation.selectedItemId = R.id.nav_synced
        }
        findViewById<Button>(R.id.btn_about).setOnClickListener {
            showAbout()
        }

        findViewById<Button>(R.id.btn_copy_diagnostics).setOnClickListener {
            val text = viewModel.connectionDiagnostics.text.value
            if (text.isNotEmpty()) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText(getString(R.string.diagnostics_title), text),
                )
            }
        }
        findViewById<Button>(R.id.btn_clear_diagnostics).setOnClickListener {
            viewModel.connectionDiagnostics.clear()
        }

        syncButton = findViewById(R.id.btn_sync)
        syncButton.setOnClickListener {
            viewModel.syncNow()
        }
        cancelSyncButton = findViewById(R.id.btn_cancel_sync)
        cancelSyncButton.setOnClickListener {
            viewModel.cancelSync()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.connectionDiagnostics.text.collect { text ->
                        findViewById<TextView>(R.id.tv_connection_diagnostics).text =
                            text.ifEmpty { getString(R.string.diagnostics_empty) }
                        findViewById<Button>(R.id.btn_copy_diagnostics).isEnabled = text.isNotEmpty()
                        findViewById<Button>(R.id.btn_clear_diagnostics).isEnabled = text.isNotEmpty()
                    }
                }
                launch {
                    com.lm3labs.hermesbridge.archive.BridgeOperation.shared.state.collect {
                        activeOperation = it
                        render(viewModel.uiState.value)
                    }
                }
                launch {
                    com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.collect {
                        live = it; render(viewModel.uiState.value)
                    }
                }
                launch {
                    val history = com.lm3labs.hermesbridge.archive.AttemptStore(this@MainActivity)
                    val vpn = com.lm3labs.hermesbridge.data.EmbeddedConfigStore(this@MainActivity)
                    while (true) {
                        val snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val summary = try {
                                val times = history.lastSuccess()
                                val problems = history.categoryProblems()
                                listOf("calls", "sms").associateWith { category ->
                                    (times[category]?.let(::localTime) ?: getString(R.string.idle_copy)) +
                                        (problems[category]?.let { "\n${it.guidance()}" } ?: "")
                                }
                            } catch (_: Exception) { null }
                            val configured = vpn.load() != null
                            summary to if (!configured) "Not configured" else if (!vpn.isEnabled()) "Permission required" else "Saved; permission granted"
                        }
                        confirmations = snapshot.first
                        connectionSummary = snapshot.second
                        render(viewModel.uiState.value)
                        kotlinx.coroutines.delay(1_000)
                    }
                }
                viewModel.uiState.collect { state ->
                    render(state)
                }
            }
        }

        val historyHost = findViewById<android.widget.ScrollView>(R.id.page_synced).getChildAt(0) as android.widget.LinearLayout
        com.lm3labs.hermesbridge.ui.HistoryPanel(this, historyHost) { parent -> viewModel.syncNow(parent) }
        if(intent.getBooleanExtra("history", false)) bottomNavigation.selectedItemId = R.id.nav_synced
        viewModel.refreshStaticState()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStaticState()
        com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.invalidate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if(intent.getBooleanExtra("history", false)) findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId = R.id.nav_synced
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(
            STATE_SELECTED_PAGE,
            findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId,
        )
        super.onSaveInstanceState(outState)
    }

    private fun render(state: MainUiState) {
        val hasData = state.permissionReadGranted || state.permissionSmsGranted
        val issue = live.blocker ?: live.reason
        val active = state.manualSyncActive || activeOperation != null
        val needsReceiver = !state.hasStoredConfig
        findViewById<TextView>(R.id.sync_heading).setText(when {
            activeOperation == "CANCELLING" -> R.string.stopping_heading
            activeOperation?.startsWith("sync:") == false -> R.string.connection_heading
            active -> R.string.running_heading
            needsReceiver -> R.string.setup_heading
            !hasData -> R.string.access_heading
            issue != null -> R.string.blocked_heading
            else -> R.string.overview_title
        })
        statusText.text = state.status.ifBlank {
            when {
                active -> getString(R.string.waiting_copy)
                needsReceiver -> getString(R.string.setup_copy)
                !hasData -> getString(R.string.access_copy)
                issue != null -> issue.guidance()
                else -> getString(R.string.overview_subtitle)
            }
        }
        scheduleStatusText.text = state.scheduleStatus
        if (activeOperation != null) statusText.text = when {
            activeOperation == "CANCELLING" -> "Cancelling; waiting for the owned connection to stop"
            activeOperation!!.startsWith("sync:") -> com.lm3labs.hermesbridge.archive.syncStageLabel(live.stage)
            else -> activeOperation!!.replace('_', ' ')
        }
        val shown = when {
            activeOperation?.startsWith("sync:") == true -> StageProgress(live.stage, live.progress, live.preparation)
            activeOperation == null && state.retryWorkId != null && state.retryWorkId == live.workId ->
                StageProgress("RETRY_WAITING", live.progress)
            else -> null
        }
        shown?.label?.let { statusText.append("\n$it") }
        val progress = shown?.value
        val indeterminate = progress == null
        if (syncProgress.isIndeterminate != indeterminate) {
            // Switch Material indicator modes only while hidden.
            syncProgress.visibility = View.INVISIBLE
            syncProgress.isIndeterminate = indeterminate
        }
        if (progress != null) {
            syncProgress.max = progress.total.coerceAtLeast(1)
            syncProgress.progress = progress.processed
        }
        syncProgress.visibility = if (active) View.VISIBLE else View.GONE
        syncButton.isEnabled = !active
        findViewById<View>(R.id.btn_receiver_setup).isVisible = !active && needsReceiver
        findViewById<View>(R.id.btn_choose_data).isVisible = !active && !needsReceiver && !hasData
        syncButton.isVisible = !active && !needsReceiver && hasData
        cancelSyncButton.isEnabled = active
        showCancel(findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId)
        val summary = confirmations
        findViewById<TextView>(R.id.history_error).apply {
            isVisible = summary == null
            text = "Encrypted local history unavailable. Saved history has not been erased."
        }
        fun showCategory(id: Int, category: String, granted: Boolean) {
            val access = if (granted) "Allowed" else "Access off"
            val last = summary?.get(category)
            findViewById<TextView>(id).text = if (last == null) access else "$access · $last"
        }
        showCategory(R.id.last_calls, "calls", state.permissionReadGranted)
        showCategory(R.id.last_sms, "sms", state.permissionSmsGranted)
        vpnAction.visibility = if ((live.blocker ?: live.reason) in setOf(com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFIG,
            com.lm3labs.hermesbridge.archive.ArchiveError.VPN_PERMISSION, com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFLICT,
            com.lm3labs.hermesbridge.archive.ArchiveError.VPN_START, com.lm3labs.hermesbridge.archive.ArchiveError.VPN_STOP)) View.VISIBLE else View.GONE
        connectionStatus.text = (if (state.hasStoredConfig) "Receiver saved" else "Receiver setup or recovery required") +
            "\nService: ${live.service.lowercase().replace('_', ' ')}" +
            (live.checkedAt?.let { " at ${localTime(it)}" } ?: "") +
            (issue?.let { "\n${it.guidance()}" } ?: "")
        findViewById<TextView>(R.id.vpn_status).text =
            "VPN: $connectionSummary · ${live.vpn.lowercase().replace('_', ' ')}"
        findViewById<TextView>(R.id.notification_warning).apply {
            isVisible = !getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
            text = "Notifications are off. Progress may appear only in Android Task Manager."
        }
    }

    private fun localTime(millis: Long): String = android.text.format.DateUtils.formatDateTime(
        this, millis, android.text.format.DateUtils.FORMAT_SHOW_DATE or
            android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_SHOW_YEAR,
    )

    private fun showCancel(page: Int) {
        findViewById<View>(R.id.persistent_sync_controls).isVisible =
            page != R.id.nav_settings && ::cancelSyncButton.isInitialized && cancelSyncButton.isEnabled
    }

    private fun showPage(selectedId: Int) {
        findViewById<View>(R.id.page_overview).visibility =
            if (selectedId == R.id.nav_overview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_synced).visibility =
            if (selectedId == R.id.nav_synced) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_settings).visibility =
            if (selectedId == R.id.nav_settings) View.VISIBLE else View.GONE
        showCancel(selectedId)
    }

    private fun showAbout() {
        val installedVersion = formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_name)
            .setMessage(getString(R.string.about_message, installedVersion))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

}
