package com.lm3labs.hermesbridge.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Network
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.ConnectionDiagnosticEvent
import com.lm3labs.hermesbridge.data.ConnectionDiagnostics
import com.lm3labs.hermesbridge.data.CallLogRepository
import com.lm3labs.hermesbridge.data.CallLogReadResult
import com.lm3labs.hermesbridge.data.KEY_SYNC_FAILURE
import com.lm3labs.hermesbridge.data.KEY_SYNC_STAGE
import com.lm3labs.hermesbridge.data.LastSyncReceiptStore
import com.lm3labs.hermesbridge.data.NetworkOutcome
import com.lm3labs.hermesbridge.data.NetworkPrivateDns
import com.lm3labs.hermesbridge.data.SyncClient
import com.lm3labs.hermesbridge.data.SyncConfig
import com.lm3labs.hermesbridge.data.SyncConfigStore
import com.lm3labs.hermesbridge.data.SyncFailure
import com.lm3labs.hermesbridge.data.SyncPrerequisites
import com.lm3labs.hermesbridge.data.SyncScheduler
import com.lm3labs.hermesbridge.data.SyncStage
import com.lm3labs.hermesbridge.data.SmsReadResult
import com.lm3labs.hermesbridge.data.SmsRepository
import com.lm3labs.hermesbridge.data.WireGuardController
import com.lm3labs.hermesbridge.data.WireGuardNetworkResolver
import com.lm3labs.hermesbridge.data.WireGuardNetworkResult
import com.lm3labs.hermesbridge.data.normalizeHttpsOrigin
import com.lm3labs.hermesbridge.data.buildReceiverTlsConfig
import com.lm3labs.hermesbridge.data.indicatesReachableReceiver
import com.lm3labs.hermesbridge.data.missingSyncPrerequisiteResource
import com.lm3labs.hermesbridge.data.syncStatusResource
import com.lm3labs.hermesbridge.data.formatLastSyncReceipt
import com.lm3labs.hermesbridge.domain.CallSummaryFormatter
import com.lm3labs.hermesbridge.domain.SmsMessageFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

data class MainUiState(
    val permissionReadGranted: Boolean = false,
    val permissionSmsGranted: Boolean = false,
    val permissionControlGranted: Boolean = false,
    val wireGuardInstalled: Boolean = false,
    val tunnelName: String = "",
    val baseOrigin: String = "",
    val hasStoredConfig: Boolean = false,
    val status: String = "",
    val summaryText: String = "",
    val scheduleStatus: String = "",
    val loadingSummary: Boolean = false,
    val savedConfigRevision: Int = 0,
    val configLoaded: Boolean = false,
    val manualSyncActive: Boolean = false,
    val lastSyncHeading: String = "",
    val lastSyncDetails: String = "",
    val settingsFeedback: String = "",
)

fun defaultPrivateOrigin(): String = ""

fun preserveManualSyncStatus(
    manualSyncActive: Boolean,
    currentStatus: String,
    candidateStatus: String,
): String = if (manualSyncActive) currentStatus else candidateStatus

fun statusAfterMissingManualWork(
    currentStatus: String,
    queuedStatus: String,
    cancellingStatus: String,
): String = if (currentStatus == queuedStatus || currentStatus == cancellingStatus) {
    ""
} else {
    currentStatus
}

private fun MainUiState.withStatusUnlessManual(candidateStatus: String): MainUiState =
    copy(status = preserveManualSyncStatus(manualSyncActive, status, candidateStatus))

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val store = SyncConfigStore(appContext)
    private val wireGuardController = WireGuardController(appContext)
    private val scheduler = SyncScheduler(appContext)
    private val repository = CallLogRepository(appContext)
    private val smsRepository = SmsRepository(appContext)
    private val wireGuardNetworkResolver = WireGuardNetworkResolver(appContext)
    private val receiverTls = buildReceiverTlsConfig(appContext)
    private val lastSyncReceiptStore = LastSyncReceiptStore(appContext)
    private val saveRevision = AtomicInteger(0)
    private val operationRevision = AtomicInteger(0)
    private val saveMutex = Mutex()
    private val manualSyncMutex = Mutex()
    private val manualSyncGate = ManualSyncGate()
    private val manualSyncRestoration = ManualSyncRestorationBarrier()
    @Volatile
    private var manualSyncWorkId: java.util.UUID? = null
    private var manualSyncObserver: Job? = null
    private var connectionTestJob: Job? = null

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState

    init {
        observeLastSyncReceipt()
        refreshStaticState()
        restoreManualSync()
    }

    fun onPermissionStateChanged(result: Map<String, Boolean>) {
        val updatedRead = result[Manifest.permission.READ_CALL_LOG] ?: permissionReadGranted()
        val updatedControl = result[WG_CONTROL_PERMISSION] ?: permissionControlGranted()
        val updatedSms = result[Manifest.permission.READ_SMS] ?: permissionSmsGranted()
        update {
            it.copy(
                permissionReadGranted = updatedRead,
                permissionSmsGranted = updatedSms,
                permissionControlGranted = updatedControl,
            )
        }
        refreshSchedule()
    }

    fun onSmsPermissionChanged(granted: Boolean) {
        update { it.copy(permissionSmsGranted = granted) }
        refreshSchedule()
    }

    fun showPermissionStatus(message: String) {
        update { it.withStatusUnlessManual(message) }
    }

    fun saveConfig(tunnelName: String, baseOrigin: String, token: String) {
        operationRevision.incrementAndGet()
        connectionTestJob?.cancel()
        connectionDiagnostics.cancelActive()
        val revision = saveRevision.incrementAndGet()
        update {
            it.copy(settingsFeedback = appContext.getString(R.string.status_saving_configuration))
        }
        val normalizedOrigin = normalizeHttpsOrigin(baseOrigin)
        if (!normalizedOrigin.isValid || normalizedOrigin.normalized == null) {
            update { it.copy(settingsFeedback = appContext.getString(R.string.status_invalid_origin)) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = saveMutex.withLock {
                if (revision != saveRevision.get()) return@withLock null
                store.save(tunnelName, normalizedOrigin.normalized, token)
            } ?: return@launch
            if (revision != saveRevision.get()) return@launch
            if (!result.saved) {
                update { it.copy(settingsFeedback = appContext.getString(R.string.status_saving_failed)) }
                return@launch
            }
            refreshStaticStateOnIo(
                settingsFeedbackOverride = appContext.getString(R.string.status_save_ok),
                incrementSaveRevision = true,
                expectedSaveRevision = revision,
            )
        }
    }

    fun refreshSummary() {
        if (!permissionReadGranted() && !permissionSmsGranted()) {
            update { it.withStatusUnlessManual(appContext.getString(R.string.status_denied)) }
            return
        }
        update {
            it.withStatusUnlessManual(appContext.getString(R.string.loading))
                .copy(loadingSummary = true)
        }
        viewModelScope.launch(Dispatchers.IO) {
            var readFailure: String? = null
            val callPreview = if (permissionReadGranted()) {
                when (val result = repository.readCallSummary()) {
                    is CallLogReadResult.Success -> CallSummaryFormatter.formatList(result.summaries)
                    CallLogReadResult.Unavailable -> {
                        val message = appContext.getString(R.string.preview_call_log_unavailable)
                        if (readFailure == null) readFailure = message
                        message
                    }
                }
            } else {
                null
            }
            val smsPreview = if (permissionSmsGranted()) {
                when (val result = smsRepository.readRecentMessages()) {
                    is SmsReadResult.Success -> SmsMessageFormatter.formatMessages(result.messages)
                    SmsReadResult.Unavailable -> {
                        val message = appContext.getString(R.string.preview_sms_unavailable)
                        if (readFailure == null) readFailure = message
                        message
                    }
                }
            } else {
                null
            }
            val combined = listOfNotNull(callPreview, smsPreview).joinToString("\n\n").ifBlank {
                // Only reachable if both permissions were revoked between the guard above and
                // these reads; report the accurate no-permission state rather than a call-log
                // error.
                appContext.getString(R.string.status_denied)
            }
            update {
                it.copy(
                    summaryText = combined,
                    loadingSummary = false,
                    status = preserveManualSyncStatus(it.manualSyncActive, it.status, readFailure ?: ""),
                )
            }
        }
    }

    val connectionDiagnostics = ConnectionDiagnostics()

    fun testConnection() {
        val diagnostics = connectionDiagnostics.start()
        var requestSent = false
        val operation = operationRevision.incrementAndGet()
        connectionTestJob?.cancel()
        update { it.copy(settingsFeedback = appContext.getString(R.string.status_testing_connection)) }
        connectionTestJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val cfg = currentConfigOrFail { message ->
                    diagnostics.record(ConnectionDiagnosticEvent.CONFIG_UNAVAILABLE)
                    update { state -> state.copy(settingsFeedback = message) }
                } ?: return@launch
                val resolution = wireGuardNetworkResolver.resolve(
                    tunnelName = cfg.tunnelName,
                    directNetworkAccepted = { network ->
                        val result = createClient(cfg, network).checkHealth()
                        diagnostics.recordReceiverOutcome(result)
                        indicatesReachableReceiver(result)
                    },
                    stillCurrent = { operation == operationRevision.get() },
                    onDiagnostic = { event, waitMs ->
                        if (operation == operationRevision.get()) {
                            if (event == ConnectionDiagnosticEvent.REQUEST_SENT) requestSent = true
                            diagnostics.record(event, waitMs)
                        }
                    },
                    onStage = { stage ->
                        update {
                            if (operation != operationRevision.get()) it else it.copy(
                                settingsFeedback = appContext.getString(
                                    syncStatusResource(androidx.work.WorkInfo.State.RUNNING, stage, null),
                                ),
                            )
                        }
                    },
                )
                if (operation != operationRevision.get()) return@launch
                val vpnNetwork = when (resolution) {
                    is WireGuardNetworkResult.Ready -> resolution.network
                    WireGuardNetworkResult.MissingPackage -> {
                        update { it.copy(settingsFeedback = appContext.getString(R.string.status_test_wireguard_missing)) }
                        return@launch
                    }
                    WireGuardNetworkResult.PermissionMissing -> {
                        update { it.copy(settingsFeedback = appContext.getString(R.string.status_test_wireguard_permission)) }
                        return@launch
                    }
                    WireGuardNetworkResult.TunnelNameMissing -> {
                        update { it.copy(settingsFeedback = appContext.getString(R.string.status_sync_tunnel_missing)) }
                        return@launch
                    }
                    WireGuardNetworkResult.ActiveVpnNotVerified -> {
                        update { it.copy(settingsFeedback = appContext.getString(R.string.status_test_vpn_unverified)) }
                        return@launch
                    }
                    WireGuardNetworkResult.TimedOut -> {
                        update { it.copy(settingsFeedback = if (requestSent) {
                            ConnectionDiagnosticEvent.VPN_TIMEOUT.message + "."
                        } else appContext.getString(R.string.status_test_vpn_missing)) }
                        return@launch
                    }
                    WireGuardNetworkResult.ActivationFailed,
                    WireGuardNetworkResult.PersistenceFailed,
                    -> {
                        update { it.copy(settingsFeedback = appContext.getString(R.string.status_test_wireguard_unknown)) }
                        return@launch
                    }
                }

                if (operation != operationRevision.get()) return@launch

                update {
                    if (operation != operationRevision.get()) it else it.copy(
                        settingsFeedback = appContext.getString(R.string.status_sync_checking_receiver),
                    )
                }
                val configResult = probeServer(cfg, vpnNetwork, diagnostics)
                if (operation != operationRevision.get()) return@launch
                when (configResult) {
                    is NetworkOutcome.Success -> update { state ->
                        state.copy(settingsFeedback = appContext.getString(R.string.status_test_ok))
                    }
                    is NetworkOutcome.Failure -> {
                        val error = when (configResult.reason) {
                            "validation" -> R.string.status_test_validation
                            "forbidden" -> R.string.status_test_forbidden
                            else -> R.string.status_test_retryable
                        }
                        update { state ->
                            state.copy(settingsFeedback = appContext.getString(error))
                        }
                    }
                    is NetworkOutcome.Retryable -> update { state ->
                        state.copy(settingsFeedback = appContext.getString(R.string.status_test_retryable))
                    }
                }
            } finally {
                diagnostics.finish(cancelled = !kotlinx.coroutines.currentCoroutineContext().isActive)
            }
        }
    }

    override fun onCleared() {
        connectionDiagnostics.cancelActive()
    }

    fun syncNow() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!manualSyncRestoration.awaitRestored()) {
                update {
                    it.withStatusUnlessManual(appContext.getString(R.string.status_sync_state_unavailable))
                }
                return@launch
            }
            manualSyncMutex.withLock {
                if (!manualSyncGate.tryStart()) {
                    update { it.withStatusUnlessManual(appContext.getString(R.string.status_sync_running)) }
                    return@withLock
                }
                update {
                    it.copy(
                        status = appContext.getString(R.string.status_sync_queued),
                        manualSyncActive = true,
                    )
                }
                val prereq = currentPrerequisites()
                if (!prereq.isSatisfied()) {
                    manualSyncGate.finish()
                    update {
                        it.copy(
                            status = appContext.getString(missingSyncPrerequisiteResource(prereq)),
                            manualSyncActive = false,
                        )
                    }
                    return@withLock
                }
                val workId = runCatching { scheduler.scheduleManual() }.getOrElse {
                    manualSyncGate.finish()
                    update {
                        it.copy(
                            status = appContext.getString(R.string.status_sync_failed),
                            manualSyncActive = false,
                        )
                    }
                    return@withLock
                }
                manualSyncWorkId = workId
                if (manualSyncGate.isCancelling()) scheduler.cancelManual(workId)
                observeManualSync(workId)
            }
        }
    }

    fun cancelSync() {
        if (!manualSyncGate.requestCancel()) return
        update {
            it.copy(
                status = appContext.getString(R.string.status_sync_cancel_requested),
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            manualSyncMutex.withLock {
                if (manualSyncGate.isCancelling()) {
                    manualSyncWorkId?.let(scheduler::cancelManual)
                }
            }
        }
    }

    private fun observeManualSync(workId: java.util.UUID) {
        manualSyncObserver?.cancel()
        manualSyncObserver = viewModelScope.launch {
            scheduler.observeWork(workId)
                .filterNotNull()
                .takeWhile { info ->
                    val stage = SyncStage.fromWireValue(info.progress.getString(KEY_SYNC_STAGE))
                    val failure = SyncFailure.fromWireValue(info.outputData.getString(KEY_SYNC_FAILURE))
                    val message = syncStatusResource(info.state, stage, failure)
                    if (info.state.isFinished) {
                        if (manualSyncWorkId == workId) manualSyncWorkId = null
                    }
                    update {
                        it.copy(
                            status = appContext.getString(message),
                            manualSyncActive = !info.state.isFinished,
                        )
                    }
                    if (info.state.isFinished) manualSyncGate.finish()
                    !info.state.isFinished
                }
                .collect()
        }
    }

    private fun restoreManualSync() {
        viewModelScope.launch(Dispatchers.IO) {
            var admissionAllowed = false
            try {
                manualSyncMutex.withLock {
                    val workId = scheduler.currentManualWorkId()
                    if (workId == null) {
                        update {
                            it.copy(
                                status = statusAfterMissingManualWork(
                                    it.status,
                                    appContext.getString(R.string.status_sync_queued),
                                    appContext.getString(R.string.status_sync_cancel_requested),
                                ),
                                manualSyncActive = false,
                            )
                        }
                        manualSyncGate.finish()
                        return@withLock
                    }
                    val info = scheduler.workInfo(workId)
                    if (info == null) {
                        update {
                            it.copy(
                                status = statusAfterMissingManualWork(
                                    it.status,
                                    appContext.getString(R.string.status_sync_queued),
                                    appContext.getString(R.string.status_sync_cancel_requested),
                                ),
                                manualSyncActive = false,
                            )
                        }
                        manualSyncGate.finish()
                        return@withLock
                    }
                    if (info.state.isFinished) {
                        val stage = SyncStage.fromWireValue(info.progress.getString(KEY_SYNC_STAGE))
                        val failure = SyncFailure.fromWireValue(info.outputData.getString(KEY_SYNC_FAILURE))
                        update {
                            it.copy(
                                status = appContext.getString(syncStatusResource(info.state, stage, failure)),
                                manualSyncActive = false,
                            )
                        }
                        manualSyncGate.finish()
                        return@withLock
                    }

                    manualSyncGate.tryStart()
                    manualSyncWorkId = workId
                    val stage = SyncStage.fromWireValue(info.progress.getString(KEY_SYNC_STAGE))
                    update {
                        it.copy(
                            status = appContext.getString(syncStatusResource(info.state, stage, null)),
                            manualSyncActive = true,
                        )
                    }
                    if (manualSyncGate.isCancelling()) scheduler.cancelManual(workId)
                    observeManualSync(workId)
                }
                admissionAllowed = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                manualSyncWorkId = null
                manualSyncGate.finish()
                update {
                    it.copy(
                        status = appContext.getString(R.string.status_sync_state_unavailable),
                        manualSyncActive = false,
                    )
                }
            } finally {
                manualSyncRestoration.complete(admissionAllowed)
            }
        }
    }

    private fun observeLastSyncReceipt() {
        viewModelScope.launch(Dispatchers.IO) {
            lastSyncReceiptStore.observe().collect { receipt ->
                val display = receipt?.let(::formatLastSyncReceipt)
                update {
                    it.copy(
                        lastSyncHeading = display?.heading ?: "",
                        lastSyncDetails = display?.details ?: "",
                    )
                }
            }
        }
    }

    fun refreshStaticState() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshStaticStateOnIo()
        }
    }

    private suspend fun refreshStaticStateOnIo(
        settingsFeedbackOverride: String? = null,
        incrementSaveRevision: Boolean = false,
        expectedSaveRevision: Int? = null,
    ) {
        val meta = store.loadMeta()
        val fullConfigAvailable = store.loadForSync() != null
        val scheduleStatus = scheduleMutex.withLock {
            val prereq = currentPrerequisites()
            when (scheduler.reconcile(prereq.isSatisfied())) {
                "scheduled" -> appContext.getString(R.string.status_sync_scheduled)
                else -> appContext.getString(R.string.status_sync_not_scheduled)
            }
        }
        update {
            if (expectedSaveRevision != null && expectedSaveRevision != saveRevision.get()) {
                return@update it
            }
            it.copy(
                tunnelName = meta?.tunnelName ?: "",
                baseOrigin = meta?.baseOrigin ?: defaultPrivateOrigin(),
                hasStoredConfig = fullConfigAvailable,
                configLoaded = true,
                permissionReadGranted = permissionReadGranted(),
                permissionSmsGranted = permissionSmsGranted(),
                permissionControlGranted = permissionControlGranted(),
                wireGuardInstalled = wireGuardController.isWireGuardInstalled(),
                scheduleStatus = scheduleStatus,
                settingsFeedback = settingsFeedbackOverride ?: it.settingsFeedback,
                savedConfigRevision = if (incrementSaveRevision) {
                    it.savedConfigRevision + 1
                } else {
                    it.savedConfigRevision
                },
            )
        }
    }

    fun refreshSchedule() {
        viewModelScope.launch(Dispatchers.IO) {
            scheduleMutex.withLock {
                val prereq = currentPrerequisites()
                when (scheduler.reconcile(prereq.isSatisfied())) {
                    "scheduled" -> update { it.copy(scheduleStatus = appContext.getString(R.string.status_sync_scheduled)) }
                    else -> update { it.copy(scheduleStatus = appContext.getString(R.string.status_sync_not_scheduled)) }
                }
            }
        }
    }

    private fun permissionReadGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CALL_LOG,
        ) == PackageManager.PERMISSION_GRANTED

    private fun permissionSmsGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    private fun permissionControlGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            WG_CONTROL_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED

    private fun currentPrerequisites(): SyncPrerequisites =
        SyncPrerequisites(
            hasCallLogPermission = permissionReadGranted(),
            hasSmsPermission = permissionSmsGranted(),
            hasValidConfig = store.loadForSync() != null,
        )

    fun hasReadPermission(): Boolean = permissionReadGranted()
    fun hasSmsPermission(): Boolean = permissionSmsGranted()
    fun hasControlPermission(): Boolean = permissionControlGranted()

    private fun currentConfigOrFail(
        onFailure: (String) -> Unit = { _ -> },
    ): SyncConfig? {
        val config = store.loadForSync()
        if (config == null) {
            onFailure(appContext.getString(R.string.status_config_missing))
            return null
        }
        return config
    }

    private fun createClient(config: SyncConfig, network: Network) =
        SyncClient(
            configOrigin = config.baseOrigin,
            token = config.token,
            socketFactory = network.socketFactory,
            dns = NetworkPrivateDns(network),
            sslSocketFactory = receiverTls.socketFactory,
            trustManager = receiverTls.trustManager,
        )

    private suspend fun probeServer(
        config: SyncConfig,
        vpnNetwork: Network,
        diagnostics: ConnectionDiagnostics.Session,
    ): NetworkOutcome {
        val client = createClient(config, vpnNetwork)
        val maxAttempts = 2
        repeat(maxAttempts) { index ->
            diagnostics.record(ConnectionDiagnosticEvent.RECEIVER_CHECK)
            val result = client.checkHealth()
            diagnostics.recordReceiverOutcome(result)
            when (result) {
                is NetworkOutcome.Success -> return result
                is NetworkOutcome.Failure -> {
                    return result
                }
                is NetworkOutcome.Retryable -> {
                    if (index + 1 >= maxAttempts) {
                        return result
                    }
                    delay((500L shl index))
                }
            }
        }
        return NetworkOutcome.Retryable("retry_exhausted")
    }

    private fun update(reducer: (MainUiState) -> MainUiState) {
        _uiState.update(reducer)
    }

    private companion object {
        val scheduleMutex = Mutex()
    }
}

private const val WG_CONTROL_PERMISSION = "com.wireguard.android.permission.CONTROL_TUNNELS"
