package com.openmdm.agent.ui.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.lifecycle.ViewModel
import com.openmdm.agent.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.openmdm.agent.data.EnrollmentState
import com.openmdm.agent.data.HeartbeatRequest
import com.openmdm.agent.data.InstalledAppData
import com.openmdm.agent.data.LocationData
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.domain.repository.IEnrollmentRepository
import com.openmdm.agent.domain.usecase.EnrollDeviceUseCase
import com.openmdm.agent.domain.usecase.LaunchAppUseCase
import com.openmdm.agent.domain.usecase.LaunchResult
import com.openmdm.agent.domain.usecase.LoadLauncherAppsUseCase
import com.openmdm.agent.ui.launcher.model.LauncherAppInfo
import com.openmdm.agent.ui.launcher.model.LauncherEvent
import com.openmdm.agent.ui.launcher.model.LauncherScreenState
import com.openmdm.agent.ui.launcher.model.LauncherUiState
import com.openmdm.agent.kiosk.KioskApps
import com.openmdm.agent.ui.launcher.model.KioskAppInstallStatus
import com.openmdm.agent.util.DeviceInfoCollector
import com.openmdm.agent.worker.WorkScheduler
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.policy.LauncherConfig
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

/**
 * ViewModel for the MDM Launcher screen.
 *
 * Manages enrollment, app loading, filtering based on policy, and app launching.
 * Implements an enrollment-first flow with kiosk app installation status tracking:
 * 1. Device enrollment
 * 2. Kiosk app download/installation status
 * 3. Launcher with allowed apps
 *
 * Uses Clean Architecture with Use Cases:
 * - [EnrollDeviceUseCase] for enrollment logic
 * - [LoadLauncherAppsUseCase] for loading and filtering apps
 * - [LaunchAppUseCase] for launching apps with policy checks
 */
@HiltViewModel
class LauncherViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mdmRepository: MDMRepository,
    private val enrollmentRepository: IEnrollmentRepository,
    private val mdmApi: MDMApi,
    private val enrollDeviceUseCase: EnrollDeviceUseCase,
    private val loadLauncherAppsUseCase: LoadLauncherAppsUseCase,
    private val launchAppUseCase: LaunchAppUseCase,
    private val deviceInfoCollector: DeviceInfoCollector,
    private val deviceOwnerManager: DeviceOwnerManager,
    private val workScheduler: WorkScheduler,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    /** Screen state for enrollment-first flow */
    private val _screenState = MutableStateFlow<LauncherScreenState>(LauncherScreenState.Loading)
    val screenState: StateFlow<LauncherScreenState> = _screenState.asStateFlow()

    /** Internal UI state for launcher content (backwards compatibility) */
    private val _uiState = MutableStateFlow(LauncherUiState())
    val uiState: StateFlow<LauncherUiState> = _uiState.asStateFlow()

    /** Current kiosk app installation status */
    private val _kioskAppInstallStatus = MutableStateFlow<KioskAppInstallStatus>(KioskAppInstallStatus.Waiting)

    private val _events = MutableSharedFlow<LauncherEvent>()
    val events = _events.asSharedFlow()

    private var launcherConfig: LauncherConfig? = null
    private val gson = Gson()
    private var kioskAppCheckJob: kotlinx.coroutines.Job? = null
    private var deviceOwnerCheckJob: kotlinx.coroutines.Job? = null

    companion object {
        private const val TAG = "LauncherViewModel"

        // Check interval for the kiosk app installation
        private const val KIOSK_APP_CHECK_INTERVAL_MS = 3000L

        // Check interval for device owner status
        private const val DEVICE_OWNER_CHECK_INTERVAL_MS = 3000L
    }

    // Before init: observeEnrollmentState() can reach the kiosk-app check while
    // the constructor is still running (Main.immediate, cached DataStore state),
    // and properties declared after init are still null at that point.
    private val kioskApps = KioskApps.configured

    init {
        observeEnrollmentState()
    }

    private fun isKioskAppInstalled(): Boolean = kioskApps.isInstalled(context.packageManager)

    private fun getInstalledKioskAppPackage(): String? = kioskApps.installed(context.packageManager)

    /**
     * Get LauncherAppInfo for the kiosk app if installed.
     */
    private fun getKioskAppInfo(): LauncherAppInfo? {
        val packageName = getInstalledKioskAppPackage() ?: return null
        val pm = context.packageManager

        return try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(appInfo).toString()
            val icon = pm.getApplicationIcon(packageName)

            LauncherAppInfo(
                packageName = packageName,
                label = label,
                iconDrawable = icon
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get kiosk app info", e)
            null
        }
    }

    /**
     * Start periodic checking for the kiosk app installation.
     */
    private fun startKioskAppInstallationCheck() {
        kioskAppCheckJob?.cancel()
        kioskAppCheckJob = viewModelScope.launch {
            while (true) {
                if (isKioskAppInstalled()) {
                    Log.d(TAG, "Kiosk app detected as installed")
                    _kioskAppInstallStatus.value = KioskAppInstallStatus.Installed
                    _screenState.value = LauncherScreenState.KioskAppStatus(
                        status = KioskAppInstallStatus.Installed,
                        kioskApp = getKioskAppInfo()
                    )
                    // Wait a moment then transition to launcher
                    delay(2000)
                    loadApps()
                    break
                }
                delay(KIOSK_APP_CHECK_INTERVAL_MS)
            }
        }
    }

    /**
     * Load policy settings from storage and convert to LauncherConfig.
     */
    private suspend fun loadPolicySettings(): LauncherConfig? {
        return try {
            val settingsJson = mdmRepository.getPolicySettingsJson() ?: return null

            // Parse JSON to Map
            val type = object : TypeToken<Map<String, Any?>>() {}.type
            val settings: Map<String, Any?> = gson.fromJson(settingsJson, type)

            // Extract launcher-relevant settings
            val allowedApps = (settings["allowedApps"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            val blockedApps = (settings["blockedApps"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            val launcherMode = settings["launcherMode"] as? String ?: "default"
            val launcherEnabled = settings["launcherEnabled"] as? Boolean ?: true
            val launcherColumns = (settings["launcherColumns"] as? Number)?.toInt() ?: 4
            val showBottomBar = settings["launcherShowBottomBar"] as? Boolean ?: true

            Log.d(TAG, "Loaded policy settings: mode=$launcherMode, allowedApps=$allowedApps")

            LauncherConfig(
                enabled = launcherEnabled,
                mode = launcherMode,
                apps = emptyList(),
                setAsDefault = false,
                showBlockedOverlay = true,
                columns = launcherColumns,
                showBottomBar = showBottomBar,
                allowedApps = allowedApps,
                blockedApps = blockedApps
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load policy settings", e)
            null
        }
    }

    /**
     * Set OpenMDM as the default launcher immediately when Device Owner is confirmed.
     * This locks the HOME button to OpenMDM before enrollment, mirroring HMDM's
     * setDefaultLauncherEarly() behavior.
     */
    private fun setAsDefaultLauncherEarly() {
        if (deviceOwnerManager.isDeviceOwner()) {
            val launcherActivity = ComponentName(context, LauncherActivity::class.java)
            val result = deviceOwnerManager.getLauncherManager().setAsDefaultLauncher(launcherActivity)
            if (result.isSuccess) {
                Log.i(TAG, "Set OpenMDM as default launcher early (Device Owner confirmed)")
            } else {
                Log.w(TAG, "Failed to set default launcher early: ${result.exceptionOrNull()?.message}")
            }
        }
    }

    /**
     * Periodically check if Device Owner has been activated.
     * Automatically updates the enrollment screen when it becomes active.
     */
    private fun startDeviceOwnerCheck() {
        deviceOwnerCheckJob?.cancel()
        deviceOwnerCheckJob = viewModelScope.launch {
            while (true) {
                delay(DEVICE_OWNER_CHECK_INTERVAL_MS)
                if (deviceOwnerManager.isDeviceOwner()) {
                    Log.d(TAG, "Device Owner detected, updating enrollment screen")
                    setAsDefaultLauncherEarly()
                    _screenState.update {
                        (it as? LauncherScreenState.Enrollment)?.copy(
                            isDeviceOwner = true,
                            errorMessage = null
                        ) ?: it
                    }
                    break
                }
            }
        }
    }

    /**
     * Observe enrollment state and update screen state accordingly.
     */
    private fun observeEnrollmentState() {
        viewModelScope.launch {
            mdmRepository.enrollmentState.collect { state ->
                when {
                    !state.isEnrolled -> {
                        // Not enrolled - show enrollment screen. If a
                        // managed-provisioning enrollment is already queued,
                        // surface progress instead of a redundant
                        // device-code prompt.
                        kioskAppCheckJob?.cancel()
                        val isOwner = deviceOwnerManager.isDeviceOwner()
                        val autoEnrolling = withContext(ioDispatcher) {
                            workScheduler.isProvisioningEnrollmentPending()
                        }
                        _screenState.value = LauncherScreenState.Enrollment(
                            isAutoEnrolling = autoEnrolling,
                            isDeviceOwner = isOwner
                        )
                        if (!isOwner) {
                            startDeviceOwnerCheck()
                        } else {
                            deviceOwnerCheckJob?.cancel()
                            setAsDefaultLauncherEarly()
                        }
                    }
                    state.policyVersion == null -> {
                        // Enrolled but no policy yet - fetch it
                        _screenState.value = LauncherScreenState.Loading
                        fetchInitialPolicy(state)
                    }
                    else -> {
                        // Enrolled with policy - check if the kiosk app is installed
                        checkKioskAppAndShowAppropriateScreen()
                    }
                }
            }
        }
    }

    /**
     * Check if the kiosk app is installed and show appropriate screen.
     */
    private fun checkKioskAppAndShowAppropriateScreen() {
        if (kioskApps.packages.isEmpty() || isKioskAppInstalled()) {
            // No kiosk app configured, or it is installed - go directly to launcher
            loadApps()
        } else {
            // Kiosk app not installed - show waiting screen and start checking
            _kioskAppInstallStatus.value = KioskAppInstallStatus.Waiting
            _screenState.value = LauncherScreenState.KioskAppStatus(
                status = KioskAppInstallStatus.Waiting,
                kioskApp = null
            )
            startKioskAppInstallationCheck()
        }
    }

    /**
     * Enroll the device with the given device code.
     */
    fun enroll(deviceCode: String) {
        viewModelScope.launch {
            // Block enrollment if not device owner
            if (!deviceOwnerManager.isDeviceOwner()) {
                _screenState.update {
                    (it as? LauncherScreenState.Enrollment)?.copy(
                        isDeviceOwner = false,
                        errorMessage = "Device Owner é necessário para o cadastro"
                    ) ?: it
                }
                return@launch
            }

            // Update state to show enrolling
            _screenState.update {
                (it as? LauncherScreenState.Enrollment)?.copy(
                    isEnrolling = true,
                    errorMessage = null
                ) ?: it
            }

            try {
                val result = withContext(ioDispatcher) {
                    enrollDeviceUseCase(deviceCode)
                }

                result.fold(
                    onSuccess = { /* State will update via Flow observation */ },
                    onFailure = { error ->
                        _screenState.update {
                            (it as? LauncherScreenState.Enrollment)?.copy(
                                isEnrolling = false,
                                errorMessage = error.message ?: "Falha no cadastro"
                            ) ?: it
                        }
                    }
                )
            } catch (e: Exception) {
                _screenState.update {
                    (it as? LauncherScreenState.Enrollment)?.copy(
                        isEnrolling = false,
                        errorMessage = e.message ?: "Falha no cadastro"
                    ) ?: it
                }
            }
        }
    }

    private suspend fun fetchInitialPolicy(state: EnrollmentState) {
        try {
            val heartbeatData = deviceInfoCollector.collectHeartbeatData()
            val timestamp = generateTimestamp()

            val request = HeartbeatRequest(
                deviceId = state.deviceId ?: return,
                timestamp = timestamp,
                batteryLevel = heartbeatData.batteryLevel,
                isCharging = heartbeatData.isCharging,
                batteryHealth = heartbeatData.batteryHealth,
                storageUsed = heartbeatData.storageUsed,
                storageTotal = heartbeatData.storageTotal,
                memoryUsed = heartbeatData.memoryUsed,
                memoryTotal = heartbeatData.memoryTotal,
                networkType = heartbeatData.networkType,
                networkName = heartbeatData.networkName,
                signalStrength = heartbeatData.signalStrength,
                ipAddress = heartbeatData.ipAddress,
                location = heartbeatData.location?.let { LocationData(it.latitude, it.longitude, it.accuracy) },
                installedApps = heartbeatData.installedApps.map { InstalledAppData(it.packageName, it.version, it.versionCode) },
                runningApps = heartbeatData.runningApps,
                isRooted = heartbeatData.isRooted,
                isEncrypted = heartbeatData.isEncrypted,
                screenLockEnabled = heartbeatData.screenLockEnabled,
                agentVersion = heartbeatData.agentVersion,
                policyVersion = state.policyVersion
            )

            val response = mdmApi.heartbeat("Bearer ${state.token}", request)
            // Unwrap the agent-protocol v2 envelope. Anything other than
            // a happy-path response falls through to the "default" policy
            // so the launcher can still render.
            val data = if (response.isSuccessful && response.body()?.action == "none")
                response.body()?.data
            else null
            if (data != null) {
                data.policyUpdate?.let { policy ->
                    enrollmentRepository.updatePolicyVersion(policy.version ?: "1")
                    // Also save policy settings for launcher filtering
                    val settingsJson = gson.toJson(policy.settings)
                    mdmRepository.savePolicySettings(settingsJson)
                    Log.d(TAG, "Saved policy settings from heartbeat: ${policy.settings}")
                }
                // If no policy update but successful, still allow launcher
                if (data.policyUpdate == null) {
                    enrollmentRepository.updatePolicyVersion("default")
                }
            } else {
                // Allow launcher to show even if heartbeat fails
                enrollmentRepository.updatePolicyVersion("default")
            }
        } catch (e: Exception) {
            // Allow launcher to show even if heartbeat fails
            enrollmentRepository.updatePolicyVersion("default")
        }
    }

    private fun generateTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    /**
     * Load and filter apps based on policy.
     */
    fun loadApps() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            try {
                // Load policy settings if not already loaded
                if (launcherConfig == null) {
                    launcherConfig = withContext(ioDispatcher) {
                        loadPolicySettings()
                    }
                    Log.d(TAG, "Loaded launcher config from storage: $launcherConfig")

                    // If still null, trigger heartbeat to fetch fresh policy
                    if (launcherConfig == null) {
                        Log.d(TAG, "No saved policy settings, fetching from server...")
                        val state = mdmRepository.getEnrollmentState()
                        if (state.isEnrolled) {
                            withContext(ioDispatcher) {
                                fetchInitialPolicy(state)
                            }
                            // Try loading again after heartbeat
                            launcherConfig = withContext(ioDispatcher) {
                                loadPolicySettings()
                            }
                            Log.d(TAG, "Loaded launcher config after heartbeat: $launcherConfig")
                        }
                    }
                }

                val result = withContext(ioDispatcher) {
                    loadLauncherAppsUseCase(launcherConfig)
                }

                result.fold(
                    onSuccess = { appsResult ->
                        val newState = _uiState.value.copy(
                            apps = appsResult.mainApps,
                            bottomBarApps = appsResult.bottomBarApps,
                            isLoading = false,
                            columns = launcherConfig?.columns ?: 4,
                            showBottomBar = launcherConfig?.showBottomBar ?: true
                        )
                        _uiState.value = newState

                        // Update screen state to show launcher
                        _screenState.value = LauncherScreenState.Launcher(newState)
                    },
                    onFailure = { error ->
                        val newState = _uiState.value.copy(
                            isLoading = false,
                            errorMessage = error.message ?: "Falha ao carregar aplicativos"
                        )
                        _uiState.value = newState

                        // Still show launcher even with error
                        _screenState.value = LauncherScreenState.Launcher(newState)
                    }
                )
            } catch (e: Exception) {
                val newState = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = e.message ?: "Falha ao carregar aplicativos"
                )
                _uiState.value = newState

                // Still show launcher even with error
                _screenState.value = LauncherScreenState.Launcher(newState)
            }
        }
    }

    /**
     * Update the launcher configuration from policy.
     */
    fun updateConfig(config: LauncherConfig) {
        launcherConfig = config
        val newState = _uiState.value.copy(
            isKioskMode = config.mode == "allowlist",
            columns = config.columns,
            showBottomBar = config.showBottomBar
        )
        _uiState.value = newState

        // Sync screen state if in launcher mode
        val currentScreenState = _screenState.value
        if (currentScreenState is LauncherScreenState.Launcher) {
            _screenState.value = LauncherScreenState.Launcher(newState)
        }

        loadApps()
    }

    /**
     * Handle app click - launch the app or show blocked overlay.
     */
    fun onAppClick(app: LauncherAppInfo) {
        viewModelScope.launch {
            when (val result = launchAppUseCase(app, launcherConfig)) {
                is LaunchResult.Success -> {
                    // App launched successfully
                }
                is LaunchResult.Blocked -> {
                    showBlockedOverlay(result.packageName)
                }
                is LaunchResult.Failed -> {
                    _uiState.update { it.copy(errorMessage = result.errorMessage) }
                }
            }
        }
    }

    /**
     * Launch the kiosk app.
     */
    fun launchKioskApp() {
        val packageName = getInstalledKioskAppPackage()
        if (packageName != null) {
            try {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    Log.d(TAG, "Launched kiosk app: $packageName")
                } else {
                    Log.e(TAG, "No launch intent for $packageName")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch kiosk app", e)
            }
        } else {
            Log.e(TAG, "Kiosk app not installed")
        }
    }

    /**
     * Retry the kiosk app installation by triggering a heartbeat to get pending commands.
     */
    fun retryKioskAppInstall() {
        viewModelScope.launch {
            _kioskAppInstallStatus.value = KioskAppInstallStatus.Waiting
            _screenState.value = LauncherScreenState.KioskAppStatus(
                status = KioskAppInstallStatus.Waiting,
                kioskApp = null
            )

            // Trigger heartbeat to get any pending install commands
            val state = mdmRepository.getEnrollmentState()
            if (state.isEnrolled && state.token != null) {
                withContext(Dispatchers.IO) {
                    fetchInitialPolicy(state)
                }
            }

            // Restart the kiosk app check
            startKioskAppInstallationCheck()
        }
    }

    /**
     * Update the kiosk app download progress.
     * Called by MDMService when receiving download progress updates.
     */
    fun updateKioskAppDownloadProgress(progress: Int, downloadedBytes: Long, totalBytes: Long) {
        val status = KioskAppInstallStatus.Downloading(progress, totalBytes, downloadedBytes)
        _kioskAppInstallStatus.value = status
        _screenState.value = LauncherScreenState.KioskAppStatus(
            status = status,
            kioskApp = null
        )
    }

    /**
     * Update the kiosk app installation progress.
     * Called by MDMService when installation starts/progresses.
     */
    fun updateKioskAppInstallProgress(progress: Int) {
        val status = KioskAppInstallStatus.Installing(progress)
        _kioskAppInstallStatus.value = status
        _screenState.value = LauncherScreenState.KioskAppStatus(
            status = status,
            kioskApp = null
        )
    }

    /**
     * Notify that the kiosk app installation completed.
     * Called by MDMService when installation finishes.
     */
    fun notifyKioskAppInstalled() {
        _kioskAppInstallStatus.value = KioskAppInstallStatus.Installed
        _screenState.value = LauncherScreenState.KioskAppStatus(
            status = KioskAppInstallStatus.Installed,
            kioskApp = getKioskAppInfo()
        )

        // Transition to launcher after a short delay
        viewModelScope.launch {
            delay(2000)
            loadApps()
        }
    }

    /**
     * Notify that the kiosk app installation failed.
     * Called by MDMService when installation fails.
     */
    fun notifyKioskAppInstallFailed(message: String, isDownloadError: Boolean = false) {
        val status = KioskAppInstallStatus.Error(message, isDownloadError)
        _kioskAppInstallStatus.value = status
        _screenState.value = LauncherScreenState.KioskAppStatus(
            status = status,
            kioskApp = null
        )
    }

    /**
     * Show blocked app overlay.
     */
    fun showBlockedOverlay(packageName: String) {
        val newState = _uiState.value.copy(blockedAppPackage = packageName)
        _uiState.value = newState

        // Sync screen state
        val currentScreenState = _screenState.value
        if (currentScreenState is LauncherScreenState.Launcher) {
            _screenState.value = LauncherScreenState.Launcher(newState)
        }
    }

    /**
     * Dismiss blocked app overlay.
     */
    fun dismissBlockedOverlay() {
        val newState = _uiState.value.copy(blockedAppPackage = null)
        _uiState.value = newState

        // Sync screen state
        val currentScreenState = _screenState.value
        if (currentScreenState is LauncherScreenState.Launcher) {
            _screenState.value = LauncherScreenState.Launcher(newState)
        }

        viewModelScope.launch {
            _events.emit(LauncherEvent.BlockedOverlayDismissed)
        }
    }

    /**
     * Open the admin panel (MainActivity).
     */
    fun openAdminPanel() {
        viewModelScope.launch {
            _events.emit(LauncherEvent.AdminPanelRequested)
        }
        dismissBlockedOverlay()
    }

    /**
     * Check if an app is allowed to launch.
     * Delegates to [LaunchAppUseCase] for policy checking.
     */
    fun isAppAllowed(packageName: String): Boolean {
        return launchAppUseCase.isAppAllowed(packageName, launcherConfig)
    }

    override fun onCleared() {
        super.onCleared()
        kioskAppCheckJob?.cancel()
        deviceOwnerCheckJob?.cancel()
    }
}
