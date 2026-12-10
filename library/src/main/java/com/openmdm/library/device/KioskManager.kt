package com.openmdm.library.device

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import com.openmdm.library.policy.KioskConfig
import android.util.Log

/**
 * Kiosk Mode Manager
 *
 * Unified API for kiosk/lock task mode. LOCK_TASK is used on all API levels (N+).
 * Lock task packages, status bar, keyguard, and permission grants are safe on API 24-27.
 * Only addUserRestriction(), setApplicationHidden(), and addPersistentPreferredActivity()
 * cause system_server boot deadlock on API 24-27 — those are guarded elsewhere.
 */
class KioskManager private constructor(
    private val context: Context,
    private val adminComponent: ComponentName,
    private val restrictionManager: RestrictionManager? = null
) {
    private val devicePolicyManager: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private val packageManager: PackageManager = context.packageManager

    private val activityManager: ActivityManager =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    /**
     * Kiosk mode strategy per API level.
     * Callers use this for the one unavoidable Activity-level branch:
     * `startLockTask()` (LOCK_TASK) vs `applyKioskImmersiveMode()` (SOFT_KIOSK).
     */
    enum class KioskMode {
        /** Full lock task mode (API 28+). Safe across reboots. */
        LOCK_TASK,
        /** Soft kiosk via user restrictions + immersive mode (API 24-27). Avoids boot deadlock. */
        SOFT_KIOSK
    }

    companion object {
        fun <T : android.app.admin.DeviceAdminReceiver> create(
            context: Context,
            adminReceiverClass: Class<T>
        ): KioskManager {
            val adminComponent = ComponentName(context, adminReceiverClass)
            return KioskManager(context, adminComponent)
        }

        fun create(context: Context, adminComponent: ComponentName): KioskManager {
            return KioskManager(context, adminComponent)
        }

        /**
         * Create with RestrictionManager for soft kiosk mode (API 24-27).
         * Without it, configureKioskMode will fail on API 24-27.
         */
        fun create(context: Context, adminComponent: ComponentName, restrictionManager: RestrictionManager): KioskManager {
            return KioskManager(context, adminComponent, restrictionManager)
        }

        /** The kiosk mode strategy for the current device. Always LOCK_TASK (N+). */
        val kioskMode: KioskMode
            get() = KioskMode.LOCK_TASK
    }

    // ============================================
    // Status Checks
    // ============================================

    private fun isDeviceOwner(): Boolean = devicePolicyManager.isDeviceOwnerApp(context.packageName)

    fun isInLockTaskMode(): Boolean {
        return activityManager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    fun getLockTaskModeState(): Int {
        return activityManager.lockTaskModeState
    }

    // ============================================
    // Kiosk Mode Entry/Exit
    // ============================================

    fun canLaunchPackage(packageName: String): Boolean {
        return packageManager.getLaunchIntentForPackage(packageName) != null
    }

    /**
     * Configure kiosk mode WITHOUT launching the target app.
     *
     * Sets lock task packages, status bar and keyguard state on every API level,
     * plus lock task features on API 28+.
     *
     * Never applies user restrictions: on API 24-27, user restrictions, hidden
     * apps and persistent preferred activities in device_policies.xml trigger
     * cross-service binder calls in system_server during loadSettingsLocked() at
     * boot, and lock-ordering bugs there deadlock the device at the boot
     * animation. Lock task packages, status bar and keyguard state are safe.
     */
    fun configureKioskMode(config: KioskConfig): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Kiosk mode requires Device Owner" }

        when (kioskMode) {
            KioskMode.LOCK_TASK -> {
                val allowedPackages = buildList {
                    add(context.packageName)
                    config.mainApp?.let { add(it) }
                    addAll(config.allowedPackages)
                }.distinct().toTypedArray()

                devicePolicyManager.setLockTaskPackages(adminComponent, allowedPackages)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        val features = buildLockTaskFeatures(config)
                        devicePolicyManager.setLockTaskFeatures(adminComponent, features)
                    } catch (e: Exception) {
                        Log.w("KioskManager", "setLockTaskFeatures failed (non-fatal): ${e.message}")
                    }
                }

                if (config.statusBarLocked) {
                    setStatusBarDisabled(true)
                }
                if (!config.keyguardEnabled) {
                    setKeyguardDisabled(true)
                }
            }

            KioskMode.SOFT_KIOSK -> {
                // API 24-27: No DPM state. Kiosk relies on immersive mode + launcher shell.
                // Caller must call applyKioskImmersiveMode() on the Activity.
                Log.i("KioskManager", "Soft kiosk configured (immersive mode only, zero DPM state)")
            }
        }
    }

    /**
     * Enter kiosk mode: verify app, configure, and launch.
     *
     * Verifies the app can launch BEFORE writing any DPM state.
     */
    fun enterKioskMode(config: KioskConfig): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Kiosk mode requires Device Owner" }
        require(config.mainApp != null) { "Main app package is required" }
        require(canLaunchPackage(config.mainApp!!)) {
            "Cannot launch ${config.mainApp} — app not installed or has no launch intent"
        }

        configureKioskMode(config).getOrThrow()
        launchInLockTask(config.mainApp!!)
    }

    /**
     * Exit kiosk mode and restore normal operation.
     *
     * Delegates to [clearPersistentDpmState] which clears each property independently,
     * ensuring one failure doesn't leave stale state (e.g. status bar stays disabled
     * because lock task clear threw first).
     */
    fun exitKioskMode(): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Exit kiosk mode requires Device Owner" }
        clearPersistentDpmState()
    }

    private fun buildLockTaskFeatures(config: KioskConfig): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return 0

        var features = 0

        if (config.homeEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        }
        if (config.recentsEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW
        }
        if (config.notificationsEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
        }
        if (config.systemInfoEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
        }
        if (config.globalActionsEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
        }
        if (config.keyguardEnabled) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
        }

        return features
    }

    /**
     * Clear all persistent DPM state independently.
     *
     * Each DPM property is cleared independently so one failure doesn't prevent
     * the others (e.g. stale setStatusBarDisabled(true) persisting because
     * setLockTaskPackages threw first).
     *
     * Also clears user restrictions as a safety net — in case any code path
     * accidentally adds one on API 24-27 where they cause boot deadlock.
     */
    fun clearPersistentDpmState() {
        if (!isDeviceOwner()) return

        when (kioskMode) {
            KioskMode.LOCK_TASK -> {
                // Clear all persistent DPM state that was set by configureKioskMode()
                try {
                    devicePolicyManager.setLockTaskPackages(adminComponent, emptyArray())
                } catch (e: Exception) {
                    Log.w("KioskManager", "clearPersistentDpmState: setLockTaskPackages failed: ${e.message}")
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        devicePolicyManager.setLockTaskFeatures(adminComponent, 0)
                    } catch (e: Exception) {
                        Log.w("KioskManager", "clearPersistentDpmState: setLockTaskFeatures failed: ${e.message}")
                    }
                }

                try {
                    devicePolicyManager.setStatusBarDisabled(adminComponent, false)
                } catch (e: Exception) {
                    Log.w("KioskManager", "clearPersistentDpmState: setStatusBarDisabled failed: ${e.message}")
                }

                try {
                    devicePolicyManager.setKeyguardDisabled(adminComponent, false)
                } catch (e: Exception) {
                    Log.w("KioskManager", "clearPersistentDpmState: setKeyguardDisabled failed: ${e.message}")
                }

                // Safety net: clear any user restrictions that may have been set
                try {
                    restrictionManager?.clearAllRestrictions()
                } catch (e: Exception) {
                    Log.w("KioskManager", "clearPersistentDpmState: clearAllRestrictions failed: ${e.message}")
                }
            }

            KioskMode.SOFT_KIOSK -> {
                // SOFT_KIOSK is currently unreachable (kioskMode always returns LOCK_TASK),
                // but kept for potential future fallback use.
                try {
                    restrictionManager?.clearAllRestrictions()
                } catch (e: Exception) {
                    Log.w("KioskManager", "clearPersistentDpmState: clearAllRestrictions failed: ${e.message}")
                }
            }
        }
    }

    // ============================================
    // Lock Task Queries (read-only)
    // ============================================

    /**
     * Packages allowed in lock task mode. Empty below Android 8.0 (API 26),
     * which has no getter for the list set with setLockTaskPackages.
     */
    fun getLockTaskPackages(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return try {
            devicePolicyManager.getLockTaskPackages(adminComponent)?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    fun isPackageAllowedInLockTask(packageName: String): Boolean {
        return devicePolicyManager.isLockTaskPermitted(packageName)
    }

    // ============================================
    // Lock Task Features (Android 9+)
    // ============================================

    /**
     * Set lock task features
     *
     * @param features Combination of DevicePolicyManager.LOCK_TASK_FEATURE_* flags
     */
    fun setLockTaskFeatures(features: Int): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Lock task features require Device Owner" }
        // Explicit if/throw instead of require(): lint only recognizes this form
        // as an SDK_INT guard for the NewApi check.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw IllegalArgumentException("Lock task features require Android 9+")
        }

        devicePolicyManager.setLockTaskFeatures(adminComponent, features)
    }

    /**
     * Get current lock task features
     */
    fun getLockTaskFeatures(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            devicePolicyManager.getLockTaskFeatures(adminComponent)
        } else {
            0
        }
    }

    // ============================================
    // Internal DPM Helpers
    // ============================================

    private fun setStatusBarDisabled(disabled: Boolean): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Status bar control requires Device Owner" }
        devicePolicyManager.setStatusBarDisabled(adminComponent, disabled)
    }

    private fun setKeyguardDisabled(disabled: Boolean): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "Keyguard control requires Device Owner" }
        devicePolicyManager.setKeyguardDisabled(adminComponent, disabled)
    }

    // ============================================
    // Launch Helpers
    // ============================================

    private fun launchInLockTask(packageName: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalStateException("Could not find launch intent for $packageName")

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
        )

        context.startActivity(launchIntent)
    }

    /**
     * Start lock task mode from an Activity.
     * Guarded: returns failure on API 24-27 (SOFT_KIOSK) — use applyKioskImmersiveMode instead.
     */
    fun startLockTaskFromActivity(activity: Activity): Result<Unit> = runCatching {
        require(kioskMode == KioskMode.LOCK_TASK) {
            "startLockTask() is unsafe on API 24-27 (SOFT_KIOSK). Use applyKioskImmersiveMode() instead."
        }
        require(isPackageAllowedInLockTask(activity.packageName)) {
            "Package ${activity.packageName} is not allowed in lock task mode"
        }
        activity.startLockTask()
    }

    /**
     * Stop lock task mode from an Activity. No-op on SOFT_KIOSK.
     */
    fun stopLockTaskFromActivity(activity: Activity): Result<Unit> = runCatching {
        if (kioskMode == KioskMode.LOCK_TASK) {
            activity.stopLockTask()
        }
    }

    // ============================================
    // Status
    // ============================================

    fun getKioskStatus(): KioskStatus {
        return KioskStatus(
            inLockTaskMode = isInLockTaskMode(),
            lockTaskModeState = getLockTaskModeState(),
            allowedPackages = getLockTaskPackages(),
            features = getLockTaskFeatures()
        )
    }
}

data class KioskStatus(
    val inLockTaskMode: Boolean,
    val lockTaskModeState: Int,
    val allowedPackages: List<String>,
    val features: Int
)

// ============================================
// Activity Extension Functions for Immersive Mode
// ============================================

/**
 * Apply immersive mode for kiosk. Hides system UI; bars reappear temporarily on swipe.
 */
fun Activity.applyKioskImmersiveMode(
    hideNavigationBar: Boolean = true,
    stickyImmersive: Boolean = true
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        @Suppress("DEPRECATION")
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.let { controller ->
            if (hideNavigationBar) {
                controller.hide(WindowInsets.Type.navigationBars())
            }
            controller.hide(WindowInsets.Type.statusBars())

            if (stickyImmersive) {
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = buildLegacySystemUiFlags(
            hideNavigationBar,
            stickyImmersive
        )
    }

    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
}

fun Activity.exitKioskImmersiveMode() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        @Suppress("DEPRECATION")
        window.setDecorFitsSystemWindows(true)
        window.insetsController?.let { controller ->
            controller.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
}

@Suppress("DEPRECATION")
private fun buildLegacySystemUiFlags(hideNavigationBar: Boolean, stickyImmersive: Boolean): Int {
    var flags = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN

    if (hideNavigationBar) {
        flags = flags or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    if (stickyImmersive) {
        flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    } else {
        flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE
    }

    return flags
}

fun Activity.applyKioskUI(config: KioskConfig) {
    if (config.immersiveMode || config.statusBarLocked) {
        applyKioskImmersiveMode(
            hideNavigationBar = config.immersiveMode,
            stickyImmersive = true
        )
    }
}
