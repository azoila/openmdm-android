package com.openmdm.agent.ui.launcher

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.kiosk.KioskBootOrchestrator
import com.openmdm.agent.kiosk.KioskBootResult
import com.openmdm.agent.kiosk.KioskEvent
import com.openmdm.agent.kiosk.KioskEventBus
import com.openmdm.agent.kiosk.KioskRelaunchPolicy
import com.openmdm.agent.service.MDMService
import com.openmdm.agent.ui.MainActivity
import com.openmdm.agent.ui.theme.OpenMDMAgentTheme
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.device.KioskManager
import com.openmdm.library.device.applyKioskImmersiveMode
import com.openmdm.library.device.applyKioskUI
import com.openmdm.library.device.exitKioskImmersiveMode
import com.openmdm.library.policy.KioskConfig
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.openmdm.agent.data.EventRequest
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.ui.unlock.LocalUnlockActivity
import com.openmdm.agent.ui.unlock.LocalUnlockHotspot
import com.openmdm.agent.unlock.LocalUnlockManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import javax.inject.Inject

/**
 * MDM Launcher Activity — custom home screen for managed devices.
 *
 * Enrollment-first flow: shows enrollment screen until enrolled.
 * Kiosk mode: enters lock task as shell (API 28+) or soft kiosk (API 24-27),
 * then launches the kiosk app. Survives kiosk app crashes.
 */
@AndroidEntryPoint
class LauncherActivity : ComponentActivity() {

    companion object {
        private const val TAG = "LauncherActivity"
    }

    @Inject
    lateinit var mdmRepository: MDMRepository

    @Inject
    lateinit var deviceOwnerManager: DeviceOwnerManager

    @Inject
    lateinit var kioskBootOrchestrator: KioskBootOrchestrator

    @Inject
    lateinit var kioskEventBus: KioskEventBus

    @Inject
    lateinit var mdmApi: MDMApi

    @Inject
    lateinit var localUnlockManager: LocalUnlockManager

    /** Whether this activity is currently the lock task shell */
    private var isKioskShellActive = false

    /** The kiosk app we launched (null if none) */
    private var kioskAppPackage: String? = null

    /** Quick retries, then recovery relaunches with backoff while the device is on. */
    private val relaunchPolicy = KioskRelaunchPolicy(SystemClock::elapsedRealtime)

    /** Pending relaunch (quick retry or recovery round); one at a time. */
    private var relaunchJob: Job? = null

    /** Job for the current kiosk orchestration (cancelled if a new one starts) */
    private var kioskOrchestrationJob: Job? = null

    /** Watchdog job that checks if the kiosk app started */
    private var watchdogJob: Job? = null

    /** Job observing external kiosk deactivation */
    private var kioskDeactivationJob: Job? = null

    /**
     * True when kiosk has been suspended by an admin (exitKiosk / maintenance mode).
     * Prevents immersive mode re-application so the status bar stays accessible.
     *
     * Initialized from the persisted [MDMRepository.isKioskSuspended] flag in onCreate,
     * updated at runtime by [observeKioskDeactivation], and cleared when kiosk is
     * re-entered in [configureAndEnterKioskShell].
     */
    private var inMaintenanceMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Enable edge-to-edge display
        enableEdgeToEdge()

        // Apply immersive mode immediately to prevent status bar flash during boot.
        // On API 28+, lock task features control the status bar, but on API 24-25
        // setLockTaskFeatures() is unavailable — immersive flags are the only way
        // to hide the status bar visually. Apply early before async orchestration.
        applyKioskImmersiveMode()

        // Restore maintenance mode state from persisted storage.
        // If kiosk was suspended (exitKiosk before reboot), exit immersive immediately.
        lifecycleScope.launch {
            if (mdmRepository.isKioskSuspended()) {
                inMaintenanceMode = true
                exitKioskImmersiveMode()
                Log.i(TAG, "Restored maintenance mode from persisted state")
            }
        }

        // Observe enrollment state and start MDM service when enrolled
        observeEnrollmentAndStartService()

        // Listen for kiosk events from receivers/services
        observeKioskEvents()

        // Listen for external kiosk deactivation (exitKiosk command)
        observeKioskDeactivation()

        // Attempt safe kiosk restore (handles boot and agent-update scenarios)
        attemptSafeKioskRestore()

        setContent {
            OpenMDMAgentTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    LauncherScreen(
                        onAdminPanelRequested = ::openAdminPanel,
                        onScanQrCode = ::openQrScanner
                    )
                    // Hidden on-site unlock gesture: 7 taps in the top-left corner.
                    LocalUnlockHotspot(
                        onTriggered = { LocalUnlockActivity.start(this@LauncherActivity) },
                        modifier = Modifier.align(Alignment.TopStart)
                    )
                }
            }
        }
    }

    /** Observe enrollment state and start MDM service when enrolled. */
    private fun observeEnrollmentAndStartService() {
        lifecycleScope.launch {
            mdmRepository.enrollmentState
                .map { it.isEnrolled }
                .distinctUntilChanged()
                .collect { isEnrolled ->
                    if (isEnrolled) {
                        Log.d(TAG, "Device enrollment detected, starting MDM service...")
                        startMDMService()
                        // Trigger immediate direct sync for fast command processing
                        // (bypasses WorkManager scheduling delay)
                        startMDMServiceSync()
                    }
                }
        }
    }

    /**
     * Observe external kiosk deactivation (e.g., exitKiosk remote command).
     *
     * When MDMService processes exitKiosk, it clears DPM state and sets
     * kioskEventBus.isKioskActive = false. But the LauncherActivity's internal
     * state (isKioskShellActive, kioskAppPackage) is NOT reset, which causes
     * attemptSafeKioskRestore() to bail out on subsequent enterKiosk commands.
     *
     * This observer resets internal state so the next enterKiosk can proceed.
     */
    private fun observeKioskDeactivation() {
        kioskDeactivationJob = lifecycleScope.launch {
            kioskEventBus.isKioskActive.collect { active ->
                if (!active && isKioskShellActive) {
                    Log.i(TAG, "Kiosk deactivated externally, entering maintenance mode")
                    resetKioskShellState()
                    inMaintenanceMode = true
                    // Exit immersive mode so the status bar is accessible
                    exitKioskImmersiveMode()
                }
            }
        }
    }

    /**
     * Reset all kiosk shell state. Called when kiosk is deactivated externally
     * (exitKiosk command) or when the kiosk app update flow completes.
     */
    private fun resetKioskShellState() {
        isKioskShellActive = false
        kioskAppPackage = null
        relaunchPolicy.reset()
        relaunchJob?.cancel()
        kioskOrchestrationJob?.cancel()
        watchdogJob?.cancel()
    }

    /** Listen for kiosk events and re-run orchestration. */
    private fun observeKioskEvents() {
        lifecycleScope.launch {
            kioskEventBus.events.collect { event ->
                when (event) {
                    is KioskEvent.AppInstalled -> {
                        Log.i(TAG, "Kiosk event: app installed ${event.packageName}")
                        attemptSafeKioskRestore(isBootRestore = false)
                    }
                    is KioskEvent.PolicyUpdated -> {
                        Log.i(TAG, "Kiosk event: policy updated (kiosk=${event.kioskEnabled}, app=${event.mainApp})")
                        if (event.kioskEnabled && event.mainApp != null) {
                            attemptSafeKioskRestore(isBootRestore = false)
                        }
                    }
                    is KioskEvent.KioskAppUpdatePending -> {
                        Log.i(TAG, "Kiosk event: update pending for ${event.packageName}")
                        handleKioskAppUpdatePending(event.packageName)
                    }
                }
            }
        }
    }

    /**
     * Handle kiosk app update: exit lock task, clear kiosk shell state,
     * signal MDMService that it's safe to proceed with the install.
     */
    private fun handleKioskAppUpdatePending(packageName: String) {
        try {
            // Send informational broadcast to kiosk app (it can save state)
            deviceOwnerManager.sendKioskCommand(
                "com.openmdm.PREPARE_FOR_UPDATE",
                packageName
            )

            // Exit lock task if we're the shell
            if (isKioskShellActive) {
                stopLockTask()
                Log.i(TAG, "Exited lock task for kiosk app update: $packageName")
            }

            // Clear kiosk shell state
            resetKioskShellState()
            kioskEventBus.setKioskActive(false)

            // Signal MDMService that it's safe to proceed with install
            kioskEventBus.signalUpdateReady(packageName)
            Log.i(TAG, "Signaled update-ready for $packageName")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare for kiosk app update", e)
            // Signal anyway so MDMService doesn't hang waiting
            kioskEventBus.signalUpdateReady(packageName)
        }
    }

    override fun onResume() {
        super.onResume()

        // If we're the kiosk shell and the kiosk app returned us to foreground,
        // it means the kiosk app exited/crashed. Retry with backoff.
        if (isKioskShellActive && kioskAppPackage != null) {
            // Guard: don't retry if kiosk was deactivated externally (exitKiosk command).
            // This handles the race where onResume fires before the StateFlow observer
            // resets isKioskShellActive — e.g., when clearPersistentDpmState() exits
            // lock task and the activity resumes before the isKioskActive emission arrives.
            if (!kioskEventBus.isKioskActive.value) {
                Log.i(TAG, "Kiosk deactivated externally (onResume guard), entering maintenance mode")
                resetKioskShellState()
                inMaintenanceMode = true
                exitKioskImmersiveMode()
                return
            }

            // A relaunch is already scheduled: resuming again (screen on, focus
            // change) is not another crash.
            if (relaunchJob?.isActive == true) return

            val appPackage = kioskAppPackage!!
            when (val decision = relaunchPolicy.onReturned()) {
                is KioskRelaunchPolicy.Decision.Retry -> {
                    Log.w(TAG, "Kiosk app returned to launcher, retry ${decision.attempt}/${KioskBootOrchestrator.MAX_KIOSK_RETRIES}")
                    scheduleRelaunch(appPackage, decision.delayMs)
                }
                is KioskRelaunchPolicy.Decision.GiveUp -> {
                    Log.e(
                        TAG,
                        "Kiosk app crashed ${KioskBootOrchestrator.MAX_KIOSK_RETRIES + 1} times in a row " +
                            "(round ${decision.round}); relaunching in ${decision.delayMs / 1000}s"
                    )
                    reportKioskGaveUp(appPackage, decision.round, decision.delayMs)
                    scheduleRelaunch(appPackage, decision.delayMs)
                }
            }
        }
    }

    /** Relaunch the kiosk app after [delayMs], unless kiosk was left in the meantime. */
    private fun scheduleRelaunch(appPackage: String, delayMs: Long) {
        relaunchJob?.cancel()
        relaunchJob = lifecycleScope.launch {
            delay(delayMs)
            if (isKioskShellActive && kioskAppPackage == appPackage && kioskEventBus.isKioskActive.value) {
                launchKioskApp(appPackage)
            }
        }
    }

    /**
     * Tell the server the kiosk app keeps dying and the screen is dark until the
     * next recovery relaunch; nothing else reports this (the death usually
     * bypasses the kiosk app's own crash handler).
     */
    private fun reportKioskGaveUp(packageName: String, round: Int, nextRetryMs: Long) {
        lifecycleScope.launch {
            try {
                val state = mdmRepository.getEnrollmentState()
                if (!state.isEnrolled || state.token == null) return@launch
                mdmApi.reportEvent(
                    "Bearer ${state.token}",
                    EventRequest(
                        type = "kiosk_app_gave_up",
                        payload = mapOf(
                            "packageName" to packageName,
                            "retries" to KioskBootOrchestrator.MAX_KIOSK_RETRIES,
                            "round" to round,
                            "nextRetryMs" to nextRetryMs
                        ),
                        timestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                            .format(java.util.Date())
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to report kiosk give-up: ${e.message}")
            }
        }
    }

    /** Run safe kiosk orchestration. Cancels any previous in-flight attempt. */
    private fun attemptSafeKioskRestore(isBootRestore: Boolean = true) {
        if (isKioskShellActive && kioskAppPackage != null) {
            Log.d(TAG, "Already in kiosk shell mode, skipping re-orchestration")
            return
        }

        kioskOrchestrationJob?.cancel()
        kioskOrchestrationJob = lifecycleScope.launch {
            val result = kioskBootOrchestrator.orchestrateSafeKioskEntry(isBootRestore)

            // An on-site unlock session left open by a reboot/crash is over:
            // put ADB back and report it. Here because the system is ready
            // (DPM calls during early boot deadlock API 24-27).
            if (!(result is KioskBootResult.Skip && result.reason == "system_not_ready")) {
                localUnlockManager.recoverAfterRestart()
            }

            when (result) {
                is KioskBootResult.Ready -> {
                    Log.i(TAG, "Kiosk orchestration ready: ${result.appPackage}")
                    configureAndEnterKioskShell(result.kioskConfig, result.appPackage)
                }
                is KioskBootResult.Skip -> {
                    Log.d(TAG, "Kiosk orchestration skipped: ${result.reason}")
                }
            }
        }
    }

    /**
     * Configure and enter kiosk shell, then launch the kiosk app.
     * LOCK_TASK: enters lock task as shell. SOFT_KIOSK: applies immersive mode.
     */
    private suspend fun configureAndEnterKioskShell(config: KioskConfig, appPackage: String) {
        try {
            inMaintenanceMode = false
            val kioskManager = deviceOwnerManager.getKioskManager()

            val configResult = kioskManager.configureKioskMode(config)
            if (configResult.isFailure) {
                Log.e(TAG, "Failed to configure kiosk mode: ${configResult.exceptionOrNull()?.message}")
                return
            }

            // Force landscape before entering lock task. On some devices, lock task
            // locks the display rotation to the shell Activity's orientation, preventing
            // the kiosk app from switching to landscape via requestedOrientation.
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

            when (KioskManager.kioskMode) {
                KioskManager.KioskMode.LOCK_TASK -> {
                    if (!kioskBootOrchestrator.waitForLockTaskPermitted()) {
                        Log.e(TAG, "Lock task not permitted after configuring packages, aborting kiosk entry")
                        return
                    }
                    startLockTask()
                    // On API 28+, setLockTaskFeatures() controls the status bar.
                    // On API 24-25, setLockTaskFeatures() is unavailable (requires API 28),
                    // so lock task shows the status bar by default. Apply immersive mode
                    // to hide it visually. Safe to call on all API levels.
                    applyKioskUI(config)
                    Log.i(TAG, "Entered lock task as kiosk shell")
                }
                KioskManager.KioskMode.SOFT_KIOSK -> {
                    applyKioskImmersiveMode()
                    Log.i(TAG, "Entered soft kiosk mode")
                }
            }

            isKioskShellActive = true
            kioskEventBus.setKioskActive(true)
            relaunchPolicy.reset()
            relaunchJob?.cancel()

            // Launch the kiosk app first — permissions and battery whitelist can run after.
            // grantCommonPermissions() is fast but whitelistFromBatteryOptimization() runs
            // `cmd deviceidle whitelist` via blocking process.waitFor(), which can delay launch.
            launchKioskApp(appPackage)

            // Grant permissions after launch so the kiosk app never shows permission dialogs.
            // setPermissionGrantState() and battery whitelist are safe on all API levels (no deadlock).
            if (deviceOwnerManager.isDeviceOwner()) {
                deviceOwnerManager.grantCommonPermissions(appPackage)
                deviceOwnerManager.whitelistFromBatteryOptimization(appPackage)

                // Push enrollment/config data to the kiosk app via RestrictionsManager.
                // This is the highest-priority IPC channel — the app reads it via
                // RestrictionsManager.getApplicationRestrictions() without needing
                // to query ContentProvider or bind a service. Non-fatal on failure.
                try {
                    val state = mdmRepository.getEnrollmentState()
                    val restrictions = deviceOwnerManager.buildKioskRestrictions(
                        lockTaskEnabled = KioskManager.kioskMode == KioskManager.KioskMode.LOCK_TASK,
                        serverUrl = state.serverUrl,
                        deviceId = state.deviceId
                    )
                    deviceOwnerManager.pushApplicationRestrictions(appPackage, restrictions)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to push restrictions to kiosk app (non-fatal): ${e.message}")
                }
            }

            // Start watchdog to verify the app started
            startKioskWatchdog(appPackage)

            // Trigger an immediate heartbeat so the server sees isKioskActive=true
            // without waiting for the next scheduled heartbeat (up to 60s).
            triggerImmediateSync()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter kiosk shell mode", e)
        }
    }

    /** Trigger an immediate MDM sync so the server gets fresh state (e.g., kiosk active). */
    private fun triggerImmediateSync() {
        val intent = Intent(this, MDMService::class.java).apply {
            action = MDMService.ACTION_SYNC_NOW
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /**
     * Launch the kiosk target app.
     */
    private fun launchKioskApp(packageName: String) {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                kioskAppPackage = packageName
                startActivity(launchIntent)
                relaunchPolicy.onLaunched()
                Log.i(TAG, "Kiosk app launched: $packageName")
            } else {
                Log.e(TAG, "No launch intent for kiosk app: $packageName")
                kioskAppPackage = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch kiosk app: $packageName", e)
            kioskAppPackage = null
        }
    }

    /** Watchdog: check if kiosk app started within timeout. */
    private fun startKioskWatchdog(appPackage: String) {
        watchdogJob?.cancel()
        watchdogJob = lifecycleScope.launch {
            delay(KioskBootOrchestrator.WATCHDOG_MS)
            // If the activity is resumed (visible) after the watchdog timeout,
            // the kiosk app didn't take over. onResume handles retries.
            if (isKioskShellActive && kioskAppPackage == appPackage) {
                Log.d(TAG, "Watchdog: kiosk app $appPackage may have taken over (checking on next onResume)")
            }
        }
    }

    /**
     * Re-apply immersive mode when the window regains focus.
     * Android resets immersive flags after focus changes (e.g., system dialogs,
     * notifications). On API 24-25 this is the only mechanism hiding the status bar.
     *
     * Gated on !inMaintenanceMode: during boot and kiosk operation, immersive mode
     * hides the status bar. In maintenance mode (after exitKiosk), the status bar
     * must stay accessible. The initial applyKioskImmersiveMode() in onCreate()
     * covers the boot phase; this only re-applies on subsequent focus changes.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !inMaintenanceMode) {
            applyKioskImmersiveMode()
        }
    }

    /** Block back button — intentional for MDM launcher. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Do nothing - prevent users from exiting the launcher
    }

    /**
     * Handle hardware key events for app shortcuts.
     */
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        // Future: Could add hardware key shortcuts here
        // For now, use default behavior
        return super.onKeyUp(keyCode, event)
    }

    /**
     * Open the MDM admin panel (MainActivity).
     */
    private fun openAdminPanel() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    /**
     * Open QR code scanner for enrollment.
     * TODO: Implement QR code scanning
     */
    private fun openQrScanner() {
        Toast.makeText(this, "QR Code scanning coming soon", Toast.LENGTH_SHORT).show()
    }

    /**
     * Start the MDM service for heartbeat and policy updates.
     */
    private fun startMDMService() {
        val intent = Intent(this, MDMService::class.java).apply {
            action = MDMService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /** Direct heartbeat sync after enrollment (bypasses WorkManager delay). */
    private fun startMDMServiceSync() {
        val intent = Intent(this, MDMService::class.java).apply {
            action = MDMService.ACTION_SYNC_AFTER_ENROLLMENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /**
     * Handle being brought to the foreground (Home press or enterKiosk command).
     *
     * When MDMService processes enterKiosk, it launches this activity to ensure
     * it's in the foreground for startLockTask(). The event bus event may already
     * be consumed, so we also attempt kiosk restore directly here.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Re-attempt kiosk restore — needed when the activity was in the background
        // and the event bus event was already consumed or the previous attempt failed
        // because startLockTask() requires a foreground activity.
        if (!isKioskShellActive) {
            attemptSafeKioskRestore(isBootRestore = false)
        }
    }
}
