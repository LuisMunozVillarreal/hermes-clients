package com.lm3labs.hermesbridge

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

private const val WG_CONTROL_PERMISSION = "com.wireguard.android.permission.CONTROL_TUNNELS"
private const val STATE_RENDERED_SAVE_REVISION = "rendered_save_revision"
private const val STATE_SELECTED_PAGE = "selected_page"
internal const val STATE_DRAFT_TUNNEL_NAME = "draft_tunnel_name"
internal const val STATE_DRAFT_BASE_ORIGIN = "draft_base_origin"

data class ConfigDraft(val tunnelName: String, val baseOrigin: String)

fun restoredConfigDraft(savedState: Bundle?): ConfigDraft? {
    if (
        savedState == null ||
        !savedState.containsKey(STATE_DRAFT_TUNNEL_NAME) ||
        !savedState.containsKey(STATE_DRAFT_BASE_ORIGIN)
    ) {
        return null
    }
    return ConfigDraft(
        tunnelName = savedState.getString(STATE_DRAFT_TUNNEL_NAME).orEmpty(),
        baseOrigin = savedState.getString(STATE_DRAFT_BASE_ORIGIN).orEmpty(),
    )
}

fun formatInstalledVersion(versionName: String, versionCode: Int): String =
    "Version $versionName ($versionCode)"

fun isPreviewAvailable(
    hasCallLogPermission: Boolean,
    hasSmsPermission: Boolean,
    loading: Boolean,
): Boolean = (hasCallLogPermission || hasSmsPermission) && !loading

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

fun shouldOpenAppSettings(
    hasControlPermission: Boolean,
    hasCallLogPermission: Boolean,
    hasSmsPermission: Boolean,
): Boolean = !hasControlPermission || (!hasCallLogPermission && !hasSmsPermission)

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private lateinit var editTunnelName: EditText
    private lateinit var editBaseOrigin: EditText
    private lateinit var editBearerToken: EditText
    private lateinit var statusText: TextView
    private lateinit var scheduleStatusText: TextView
    private lateinit var summaryText: TextView
    private lateinit var refreshButton: Button
    private lateinit var callLogPermissionButton: Button
    private lateinit var smsPermissionButton: Button
    private lateinit var wireGuardPermissionButton: Button
    private lateinit var syncButton: Button
    private lateinit var cancelSyncButton: Button
    private lateinit var syncProgress: ProgressBar
    private lateinit var helpText: TextView
    private lateinit var lastSyncHeading: TextView
    private lateinit var lastSyncDetails: TextView
    private lateinit var lastSyncOverview: TextView
    private lateinit var settingsFeedbackText: TextView
    private var renderedSaveRevision: Int = 0
    private var configHydrated = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        viewModel.onPermissionStateChanged(result)
        val hasCallLogPermission = viewModel.hasReadPermission()
        val hasSmsPermission = viewModel.hasSmsPermission()
        if (hasCallLogPermission || hasSmsPermission) {
            viewModel.refreshSummary()
        }
        val statusResource = permissionStatusResource(
            hasCallLogPermission = hasCallLogPermission,
            hasSmsPermission = hasSmsPermission,
            hasControlPermission = viewModel.hasControlPermission(),
            shouldShowCallRationale = shouldShowRequestPermissionRationale(
                Manifest.permission.READ_CALL_LOG,
            ),
        )
        viewModel.showPermissionStatus(getString(statusResource))
    }

    private val smsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onSmsPermissionChanged(granted)
        if (granted) {
            viewModel.refreshStaticState()
            viewModel.refreshSummary()
        } else {
            val rationale = shouldShowRequestPermissionRationale(Manifest.permission.READ_SMS)
            viewModel.showPermissionStatus(
                getString(if (rationale) R.string.status_rationale_sms else R.string.status_sms_denied),
            )
        }
    }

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
        val restoredDraft = restoredConfigDraft(savedInstanceState)
        configHydrated = restoredDraft != null
        renderedSaveRevision = savedInstanceState?.getInt(STATE_RENDERED_SAVE_REVISION) ?: 0

        editTunnelName = findViewById(R.id.edit_tunnel_name)
        editBaseOrigin = findViewById(R.id.edit_base_origin)
        editBearerToken = findViewById(R.id.edit_bearer_token)
        restoredDraft?.let { draft ->
            editTunnelName.setText(draft.tunnelName)
            editBaseOrigin.setText(draft.baseOrigin)
        }
        val preserveUserInput = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) configHydrated = true
        }
        editTunnelName.onFocusChangeListener = preserveUserInput
        editBaseOrigin.onFocusChangeListener = preserveUserInput
        editBearerToken.onFocusChangeListener = preserveUserInput
        statusText = findViewById(R.id.tv_status)
        scheduleStatusText = findViewById(R.id.tv_schedule_status)
        summaryText = findViewById(R.id.tv_summary)
        lastSyncHeading = findViewById(R.id.tv_last_sync_heading)
        lastSyncDetails = findViewById(R.id.tv_last_sync_details)
        lastSyncOverview = findViewById(R.id.tv_last_sync_overview)
        settingsFeedbackText = findViewById(R.id.tv_settings_feedback)
        syncProgress = findViewById(R.id.progress_sync)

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

        callLogPermissionButton = findViewById(R.id.btn_permission)
        callLogPermissionButton.setOnClickListener {
            permissionLauncher.launch(arrayOf(Manifest.permission.READ_CALL_LOG))
        }

        smsPermissionButton = findViewById(R.id.btn_sms_permission)
        smsPermissionButton.setOnClickListener {
            smsPermissionLauncher.launch(Manifest.permission.READ_SMS)
        }

        wireGuardPermissionButton = findViewById(R.id.btn_wireguard_permission)
        wireGuardPermissionButton.setOnClickListener {
            permissionLauncher.launch(arrayOf(WG_CONTROL_PERMISSION))
        }

        findViewById<Button>(R.id.btn_save).setOnClickListener {
            configHydrated = true
            viewModel.saveConfig(
                editTunnelName.text.toString(),
                editBaseOrigin.text.toString(),
                editBearerToken.text.toString(),
            )
        }

        refreshButton = findViewById(R.id.btn_refresh)
        refreshButton.setOnClickListener {
            val showing = summaryText.visibility == View.VISIBLE
            summaryText.visibility = if (showing) View.GONE else View.VISIBLE
            refreshButton.setText(if (showing) R.string.btn_show_summary else R.string.btn_hide_summary)
            if (!showing) viewModel.refreshSummary()
        }

        helpText = findViewById(R.id.tv_help)
        findViewById<Button>(R.id.btn_help).setOnClickListener {
            helpText.visibility = if (helpText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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

        findViewById<Button>(R.id.btn_test).setOnClickListener {
            viewModel.testConnection()
        }

        syncButton = findViewById(R.id.btn_sync)
        syncButton.setOnClickListener {
            viewModel.syncNow()
        }
        cancelSyncButton = findViewById(R.id.btn_cancel_sync)
        cancelSyncButton.setOnClickListener {
            viewModel.cancelSync()
        }

        findViewById<TextView>(R.id.tv_summary).setOnLongClickListener {
            if (
                shouldOpenAppSettings(
                    hasControlPermission = viewModel.hasControlPermission(),
                    hasCallLogPermission = viewModel.hasReadPermission(),
                    hasSmsPermission = viewModel.hasSmsPermission(),
                )
            ) {
                openAppSettings()
                true
            } else {
                false
            }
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
                viewModel.uiState.collect { state ->
                    render(state)
                }
            }
        }

        viewModel.refreshStaticState()
        summaryText.text = getString(R.string.summary_hint)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStaticState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_RENDERED_SAVE_REVISION, renderedSaveRevision)
        outState.putInt(
            STATE_SELECTED_PAGE,
            findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId,
        )
        outState.putString(STATE_DRAFT_TUNNEL_NAME, editTunnelName.text.toString())
        outState.putString(STATE_DRAFT_BASE_ORIGIN, editBaseOrigin.text.toString())
        super.onSaveInstanceState(outState)
    }

    private fun render(state: MainUiState) {
        if (state.configLoaded && !configHydrated) {
            editTunnelName.setText(state.tunnelName)
            editBaseOrigin.setText(state.baseOrigin)
            configHydrated = true
        }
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
        syncProgress.visibility = if (state.manualSyncActive) View.VISIBLE else View.GONE
        syncButton.isEnabled = !state.manualSyncActive
        cancelSyncButton.visibility = View.VISIBLE
        cancelSyncButton.isEnabled = state.manualSyncActive
        editBearerToken.setHint(
            if (state.hasStoredConfig) R.string.token_saved_hint else R.string.hint_bearer_token,
        )
        callLogPermissionButton.isEnabled = !state.permissionReadGranted
        callLogPermissionButton.setText(
            if (state.permissionReadGranted) R.string.call_log_permission_granted else R.string.btn_permission,
        )
        smsPermissionButton.isEnabled = !state.permissionSmsGranted
        smsPermissionButton.setText(
            if (state.permissionSmsGranted) R.string.sms_permission_granted else R.string.btn_sms_permission,
        )
        wireGuardPermissionButton.isEnabled = !state.permissionControlGranted
        wireGuardPermissionButton.setText(
            if (state.permissionControlGranted) R.string.wireguard_permission_granted
            else R.string.btn_wireguard_permission,
        )
        summaryText.text = state.summaryText.ifBlank { getString(R.string.summary_hint) }
        lastSyncHeading.text = state.lastSyncHeading.ifBlank { getString(R.string.no_successful_sync) }
        lastSyncOverview.text = state.lastSyncHeading.ifBlank { getString(R.string.no_successful_sync) }
        lastSyncDetails.text = state.lastSyncDetails.ifBlank {
            getString(R.string.no_successful_sync_details)
        }
        settingsFeedbackText.text = state.settingsFeedback.ifBlank {
            getString(R.string.settings_feedback_initial)
        }
        refreshButton.isEnabled = isPreviewAvailable(
            hasCallLogPermission = state.permissionReadGranted,
            hasSmsPermission = state.permissionSmsGranted,
            loading = state.loadingSummary,
        )
        if (state.savedConfigRevision > renderedSaveRevision) {
            renderedSaveRevision = state.savedConfigRevision
            editBearerToken.text.clear()
        }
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

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                "package:$packageName".toUri(),
            ),
        )
    }
}
