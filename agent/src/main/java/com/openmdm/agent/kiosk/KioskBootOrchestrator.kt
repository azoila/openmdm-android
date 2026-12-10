package com.openmdm.agent.kiosk

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.unlock.LocalUnlockSessionState
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.policy.KioskConfig
import com.openmdm.library.policy.PolicyMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates safe kiosk mode entry after boot.
 *
 * Safety layers: clears stale DPM state, waits for system readiness,
 * verifies enrollment/policy/app, and returns a result for the caller to act on.
 * Never calls enterKioskMode directly.
 */
@Singleton
class KioskBootOrchestrator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mdmRepository: MDMRepository,
    private val deviceOwnerManager: DeviceOwnerManager
) {
    companion object {
        private const val TAG = "KioskBootOrchestrator"

        /** Minimum time after boot before checking system readiness */
        private const val MIN_BOOT_TIME_MS = 5_000L

        /** Maximum time to wait for DPM system readiness */
        private const val SYSTEM_READY_TIMEOUT_MS = 60_000L

        /** Interval between system readiness checks */
        private const val SYSTEM_READY_CHECK_INTERVAL_MS = 2_000L

        /** How long to wait for network before proceeding with cached policy */
        const val NETWORK_TIMEOUT_MS = 30_000L

        /** How long watchdog waits before declaring kiosk app failed to start */
        const val WATCHDOG_MS = 15_000L

        /** Maximum times to retry launching a crashing kiosk app */
        const val MAX_KIOSK_RETRIES = 3

        /** Maximum time to wait for isLockTaskPermitted after configuring packages */
        private const val LOCK_TASK_PERMITTED_TIMEOUT_MS = 10_000L

        /** Interval between isLockTaskPermitted checks */
        private const val LOCK_TASK_PERMITTED_CHECK_INTERVAL_MS = 1_000L
    }

    /**
     * Perform all safety checks and return a result indicating whether
     * kiosk mode should be entered and with what configuration.
     *
     * This is a suspend function that may wait for system readiness + network.
     */
    suspend fun orchestrateSafeKioskEntry(isBootRestore: Boolean = true): KioskBootResult {
        // Wait for DPM system readiness FIRST — DPM binder calls during early boot
        // deadlock system_server on API 24-27 because it holds internal locks.
        if (!waitForSystemReady()) {
            return KioskBootResult.Skip("system_not_ready")
        }

        // Clear stale persistent DPM state only at boot — leftover state from previous
        // sessions needs clearing. On install-triggered paths there's no stale state,
        // and the clear→set→check cycle races with isLockTaskPermitted() on API 36.
        if (isBootRestore) {
            clearStaleDpmState()
        }

        // Check enrollment
        val state = mdmRepository.enrollmentState.first()
        if (!state.isEnrolled) {
            Log.d(TAG, "Device not enrolled, skipping kiosk entry")
            return KioskBootResult.Skip("not_enrolled")
        }

        // A technician unlocked the screen on site: HOME presses and app
        // installs during the session must not put it back into kiosk. The
        // session itself re-runs this orchestration when it ends.
        if (LocalUnlockSessionState.isActive) {
            Log.d(TAG, "On-site unlock session active, skipping kiosk entry")
            return KioskBootResult.Skip("local_unlock")
        }

        // Check if kiosk has been suspended by an admin (exitKiosk command).
        // This persists across reboots — the device stays in maintenance mode
        // until an explicit enterKiosk command clears the suspension.
        if (mdmRepository.isKioskSuspended()) {
            Log.d(TAG, "Kiosk suspended by admin (maintenance mode)")
            return KioskBootResult.Skip("kiosk_suspended")
        }

        // On boot restore, check if we have a cached policy BEFORE waiting for network.
        // WiFi on API 24-25 can take 15-30s after boot, and the orchestrator doesn't need
        // network to enter kiosk — the cached policy is sufficient. The MDM service
        // heartbeat will sync with the server once network is available.
        val cachedPolicy = mdmRepository.getPolicySettingsJson()

        if (isBootRestore && cachedPolicy != null) {
            Log.i(TAG, "Boot restore: cached policy available, skipping network wait")
        } else {
            // Wait for network (soft timeout — proceeds with cached policy)
            waitForNetwork()
        }

        // Load policy
        val policyJson = cachedPolicy ?: mdmRepository.getPolicySettingsJson()
        if (policyJson == null) {
            Log.d(TAG, "No policy settings found")
            return KioskBootResult.Skip("no_policy")
        }

        val settings = try {
            PolicyMapper.fromJson(policyJson)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse policy settings", e)
            return KioskBootResult.Skip("policy_parse_error")
        }

        // Check kiosk mode enabled
        if (!settings.kioskMode) {
            Log.d(TAG, "Kiosk mode not enabled in policy")
            return KioskBootResult.Skip("kiosk_disabled")
        }

        val mainApp = settings.mainApp
        if (mainApp == null) {
            Log.d(TAG, "No main app configured in kiosk policy")
            return KioskBootResult.Skip("no_main_app")
        }

        // Find a launchable app (mainApp or variant)
        val appToLaunch = findAppToLaunch(mainApp, settings.allowedApps)
        if (appToLaunch == null) {
            Log.w(TAG, "Kiosk app $mainApp not installed and no variants found")
            return KioskBootResult.Skip("app_not_installed")
        }

        if (!deviceOwnerManager.isDeviceOwner()) {
            Log.w(TAG, "Not device owner, cannot enter kiosk mode")
            return KioskBootResult.Skip("not_device_owner")
        }

        val kioskConfig = KioskConfig.fromPolicySettings(settings).copy(mainApp = appToLaunch)
        Log.i(TAG, "Safe kiosk entry ready: app=$appToLaunch (mainApp=$mainApp)")

        return KioskBootResult.Ready(appToLaunch, kioskConfig)
    }

    /**
     * Wait for DPM to be fully operational (may not be ready on API 24-25 at BOOT_COMPLETED).
     * Uses retry with backoff instead of fixed delay.
     */
    private suspend fun waitForSystemReady(): Boolean {
        // Give Android a moment to stabilize
        val elapsedSinceBoot = SystemClock.elapsedRealtime()
        if (elapsedSinceBoot < MIN_BOOT_TIME_MS) {
            val waitMs = MIN_BOOT_TIME_MS - elapsedSinceBoot
            Log.i(TAG, "Waiting ${waitMs}ms for minimum boot time")
            delay(waitMs)
        }

        var waited = 0L

        while (waited < SYSTEM_READY_TIMEOUT_MS) {
            try {
                // Probe DPM readiness via isDeviceOwnerApp
                if (deviceOwnerManager.isDeviceOwner()) {
                    Log.i(TAG, "System ready: DPM operational after ${waited}ms")
                    return true
                }
            } catch (e: Exception) {
                Log.d(TAG, "DPM not ready (${waited}ms): ${e.message}")
            }

            delay(SYSTEM_READY_CHECK_INTERVAL_MS)
            waited += SYSTEM_READY_CHECK_INTERVAL_MS
        }

        Log.w(TAG, "System readiness timeout after ${SYSTEM_READY_TIMEOUT_MS}ms")
        // Last attempt — proceed if device owner even if slow
        return try {
            deviceOwnerManager.isDeviceOwner()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Clear stale persistent DPM state left by previous runs or old code.
     * Must only be called AFTER waitForSystemReady() — DPM binder calls during
     * early boot deadlock system_server on API 24-27.
     *
     * Each DPM property is cleared independently so one failure doesn't prevent
     * the others from being cleared (e.g. stale setStatusBarDisabled(true) persisting
     * because setLockTaskPackages threw first).
     */
    private fun clearStaleDpmState() {
        if (!deviceOwnerManager.isDeviceOwner()) return

        try {
            deviceOwnerManager.getKioskManager().clearPersistentDpmState()
            Log.i(TAG, "Cleared stale DPM state")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear stale DPM state: ${e.message}")
        }
    }

    /**
     * Wait for isLockTaskPermitted to return true after configuring packages.
     * Policy enforcement can be delayed on some OEMs.
     */
    suspend fun waitForLockTaskPermitted(): Boolean {
        val kioskManager = deviceOwnerManager.getKioskManager()
        var waited = 0L

        while (waited < LOCK_TASK_PERMITTED_TIMEOUT_MS) {
            if (kioskManager.isPackageAllowedInLockTask(context.packageName)) {
                if (waited > 0) {
                    Log.i(TAG, "Lock task permitted after ${waited}ms")
                }
                return true
            }
            delay(LOCK_TASK_PERMITTED_CHECK_INTERVAL_MS)
            waited += LOCK_TASK_PERMITTED_CHECK_INTERVAL_MS
        }

        Log.w(TAG, "Lock task not permitted after ${LOCK_TASK_PERMITTED_TIMEOUT_MS}ms")
        return false
    }

    /**
     * Find the app to launch for kiosk mode.
     * Tries mainApp first, then looks for installed variants in allowedApps.
     */
    private fun findAppToLaunch(mainApp: String, allowedApps: List<String>): String? {
        val kioskManager = deviceOwnerManager.getKioskManager()

        // First check if mainApp can be launched
        if (kioskManager.canLaunchPackage(mainApp)) {
            return mainApp
        }

        // Smart fallback: look for installed variants in allowedApps
        val variant = allowedApps.find { pkg ->
            pkg.startsWith("$mainApp.") && kioskManager.canLaunchPackage(pkg)
        }

        if (variant != null) {
            Log.i(TAG, "Found launchable variant: $variant (mainApp: $mainApp)")
        }

        return variant
    }

    /**
     * Wait for network connectivity with a soft timeout.
     * If network doesn't come up in NETWORK_TIMEOUT_MS, we proceed anyway
     * (cached policy is available locally).
     */
    private suspend fun waitForNetwork() {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val checkIntervalMs = 2_000L
        var waited = 0L

        while (waited < NETWORK_TIMEOUT_MS) {
            val network = connectivityManager.activeNetwork
            if (network != null) {
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) {
                    Log.i(TAG, "Network available after ${waited}ms")
                    return
                }
            }
            delay(checkIntervalMs)
            waited += checkIntervalMs
        }

        Log.w(TAG, "Network timeout after ${NETWORK_TIMEOUT_MS}ms, proceeding with cached policy")
    }
}

sealed class KioskBootResult {
    /** Kiosk mode should be entered with this config */
    data class Ready(val appPackage: String, val kioskConfig: KioskConfig) : KioskBootResult()

    /** Kiosk mode should not be entered (reason provided for logging) */
    data class Skip(val reason: String) : KioskBootResult()
}
