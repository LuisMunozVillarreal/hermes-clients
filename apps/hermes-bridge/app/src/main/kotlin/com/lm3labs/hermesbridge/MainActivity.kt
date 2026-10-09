package com.lm3labs.hermesbridge

import com.lm3labs.hermesbridge.archive.guidance
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lm3labs.hermesbridge.ui.MainUiState
import com.lm3labs.hermesbridge.ui.MainViewModel
import kotlinx.coroutines.launch
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    private lateinit var lastSyncOverview: TextView
    private var activeOperation: String? = null
    private var live = com.lm3labs.hermesbridge.archive.BridgeLiveStatus.shared.state.value
    private var categorySummary = "Calls: no successful sync yet\nSMS: no successful sync yet"
    private var connectionSummary = ""
    private lateinit var connectionStatus: TextView
    private lateinit var receiverAction: Button
    private lateinit var vpnAction: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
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
        lastSyncOverview = findViewById(R.id.tv_last_sync_overview)
        syncProgress = findViewById(R.id.progress_sync)
        connectionStatus = TextView(this).apply { setPadding(16, 16, 16, 16); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val home = findViewById<android.widget.ScrollView>(R.id.page_overview).getChildAt(0) as android.widget.LinearLayout
        home.addView(connectionStatus)
        fun homeAction(label: String, target: Class<*>) = com.google.android.material.button.MaterialButton(this).apply {
            text = label; setOnClickListener { startActivity(Intent(this@MainActivity, target)) }; home.addView(this)
        }
        receiverAction = homeAction("Set up receiver", com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java)
        homeAction("Data permissions · Contacts optional", com.lm3labs.hermesbridge.ui.PermissionsActivity::class.java)
        homeAction("Notification settings", com.lm3labs.hermesbridge.ui.PermissionsActivity::class.java)
        vpnAction = homeAction("Fix VPN setup", com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java).apply { visibility = View.GONE }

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
                                listOf("calls", "sms").joinToString("\n") { category ->
                                    "${category.replaceFirstChar { it.uppercase() }}: " + (times[category]?.let { "last confirmed success ${java.time.Instant.ofEpochMilli(it)}" } ?: "no successful sync yet") +
                                        (problems[category]?.let { "\n${it.guidance()}" } ?: "")
                                }
                            } catch (_: Exception) { "Encrypted local history unavailable. Saved history has not been erased." }
                            val configured = vpn.load() != null
                            summary to if (!configured) "Not configured" else if (!vpn.isEnabled()) "Permission required" else "Saved; permission granted"
                        }
                        categorySummary = snapshot.first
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
        val settingsHost = findViewById<android.widget.ScrollView>(R.id.page_settings).getChildAt(0) as android.widget.LinearLayout
        for((name, target) in listOf("Receiver" to com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java,
            "VPN" to com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java,
            "Permissions" to com.lm3labs.hermesbridge.ui.PermissionsActivity::class.java,
            "Help / About" to com.lm3labs.hermesbridge.ui.HelpActivity::class.java)) {
            settingsHost.addView(com.google.android.material.button.MaterialButton(this).apply {
                text = name; setOnClickListener { startActivity(Intent(this@MainActivity, target)) }
            })
        }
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
        statusText.text = state.status.ifBlank {
            getString(
                permissionStatusResource(
                    hasCallLogPermission = state.permissionReadGranted,
                    hasSmsPermission = state.permissionSmsGranted,
                    hasControlPermission = state.permissionControlGranted,
                    shouldShowCallRationale = false,
                ),
            )
        }
        scheduleStatusText.text = state.scheduleStatus
        val active = state.manualSyncActive || activeOperation != null
        if (activeOperation != null) statusText.text = when {
            activeOperation == "CANCELLING" -> "Cancelling; waiting for the owned connection to stop"
            activeOperation!!.startsWith("sync:") -> "Sync: ${live.stage.lowercase().replace('_', ' ')}"
            else -> activeOperation!!.replace('_', ' ')
        }
        syncProgress.visibility = if (active) View.VISIBLE else View.GONE
        syncButton.isEnabled = !active
        cancelSyncButton.visibility = View.VISIBLE
        cancelSyncButton.isEnabled = active
        lastSyncOverview.text = categorySummary
        receiverAction.text = if (state.hasStoredConfig) "Receiver settings" else "Set up receiver"
        vpnAction.visibility = if ((live.blocker ?: live.reason) in setOf(com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFIG,
            com.lm3labs.hermesbridge.archive.ArchiveError.VPN_PERMISSION, com.lm3labs.hermesbridge.archive.ArchiveError.VPN_CONFLICT,
            com.lm3labs.hermesbridge.archive.ArchiveError.VPN_START, com.lm3labs.hermesbridge.archive.ArchiveError.VPN_STOP)) View.VISIBLE else View.GONE
        connectionStatus.text = "VPN: $connectionSummary; ${live.vpn.lowercase().replace('_', ' ')}\n" +
            "Service: ${live.service.lowercase().replace('_', ' ')}" +
            (live.checkedAt?.let { " at ${java.time.Instant.ofEpochMilli(it)}" } ?: "") +
            ((live.blocker ?: live.reason)?.let { " · ${it.name}: ${it.guidance()}" } ?: "") +
            "\nCalls: ${if(state.permissionReadGranted) "permission granted" else "permission required"}; SMS: ${if(state.permissionSmsGranted) "permission granted" else "permission required"}" +
            "\nReceiver: ${if(state.hasStoredConfig) "saved" else "setup or credential recovery required"}" +
            if(!getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) "\nNotifications denied. Progress may appear only in Android Task Manager. Open Permissions to change this." else ""
    }

    private fun showPage(selectedId: Int) {
        findViewById<View>(R.id.page_overview).visibility =
            if (selectedId == R.id.nav_overview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_synced).visibility =
            if (selectedId == R.id.nav_synced) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_settings).visibility =
            if (selectedId == R.id.nav_settings) View.VISIBLE else View.GONE
        findViewById<View>(R.id.persistent_sync_controls).visibility =
            if (selectedId == R.id.nav_settings) View.GONE else View.VISIBLE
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
