package com.openmdm.agent.receiver

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.util.Log

/**
 * Clears ALL persistent DPM state before shutdown/reboot.
 *
 * This catches `adb reboot`, power-button reboot, and any other reboot path
 * that bypasses [com.openmdm.agent.util.DeviceOwnerManager.rebootDevice].
 *
 * Clears:
 * - Lock task packages, features (API 28+ / LOCK_TASK path)
 * - Status bar disabled, keyguard disabled
 * - **User restrictions** (API 24-27 / SOFT_KIOSK path) — CRITICAL: DISALLOW_CREATE_WINDOWS
 *   prevents system_server from creating boot windows, hanging the device at the logo screen.
 *   DISALLOW_DEBUGGING_FEATURES blocks ADB, making recovery impossible.
 *
 * KioskBootOrchestrator re-configures kiosk mode on the next boot, so clearing
 * here is safe.
 */
class ShutdownReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ShutdownReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_SHUTDOWN) return

        Log.i(TAG, "Shutdown detected, clearing persistent DPM state (API ${Build.VERSION.SDK_INT})")

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        val admin = ComponentName(context, MDMDeviceAdminReceiver::class.java)

        // --- Lock task state (API 24+ / LOCK_TASK path) ---
        // setLockTaskPackages, setStatusBarDisabled, and setKeyguardDisabled are safe on
        // API 24-27: they only write lock-task entries to device_policies.xml, which
        // system_server loads without cross-service binder calls. The boot deadlock on
        // API 24-27 is caused by addUserRestriction, setApplicationHidden, and
        // addPersistentPreferredActivity — NOT by lock-task APIs.
        // setLockTaskFeatures requires API 28+ (introduced in P).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                dpm.setLockTaskPackages(admin, emptyArray())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear lock task packages: ${e.message}")
            }

            // setLockTaskFeatures was introduced in API 28 (P)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    dpm.setLockTaskFeatures(admin, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clear lock task features: ${e.message}")
                }
            }

            try {
                dpm.setStatusBarDisabled(admin, false)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to re-enable status bar: ${e.message}")
            }

            try {
                dpm.setKeyguardDisabled(admin, false)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to re-enable keyguard: ${e.message}")
            }
        }

        // --- User restrictions (all API levels, but critical for API 24-27) ---
        // On API 24-27 (SOFT_KIOSK), kiosk mode uses user restrictions instead of
        // lock task. These persist across reboot and should be cleared.
        clearUserRestrictions(context, dpm, admin)

        Log.i(TAG, "Persistent DPM state cleared before shutdown")
    }

    private fun clearUserRestrictions(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        try {
            val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager
            val restrictions = userManager.userRestrictions
            val activeRestrictions = restrictions.keySet().filter { restrictions.getBoolean(it) }

            if (activeRestrictions.isEmpty()) return

            Log.i(TAG, "Clearing ${activeRestrictions.size} user restrictions")
            activeRestrictions.forEach { restriction ->
                try {
                    dpm.clearUserRestriction(admin, restriction)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clear restriction $restriction: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear user restrictions: ${e.message}")
        }
    }
}
