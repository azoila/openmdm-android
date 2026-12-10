package com.openmdm.agent.receiver

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.openmdm.agent.R

/**
 * Device Admin Receiver for MDM policies
 *
 * Handles device administrator events and enables device management features
 * such as password policies, wipe, and lock.
 *
 * onProfileProvisioningComplete() is called when Device Owner is first set up
 * (via `dpm set-device-owner`, NFC provisioning, or zero-touch enrollment).
 * This is the ideal time to grant the REQUEST_INSTALL_PACKAGES AppOps permission
 * because the system grants elevated privileges during provisioning.
 */
class MDMDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        private const val TAG = "OpenMDM.AdminReceiver"

        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context, MDMDeviceAdminReceiver::class.java)
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Toast.makeText(
            context,
            "Device admin enabled",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Called when Device Owner provisioning completes (first-time setup).
     * This is the best opportunity to configure install permissions because
     * the provisioning process runs with elevated system privileges.
     */
    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        Log.i(TAG, "Device Owner provisioning complete — configuring silent install permissions")
        configureSilentInstallPermissions(context)
    }

    /**
     * Configure all permissions needed for silent APK installation.
     *
     * Called during Device Owner provisioning to ensure the MDM agent can install
     * apps without user interaction. Tries multiple approaches:
     * 1. Set INSTALL_NON_MARKET_APPS via DPM (legacy global toggle)
     * 2. Grant REQUEST_INSTALL_PACKAGES AppOps via shell (may work during provisioning)
     * 3. Disable package verifier (removes Play Protect interference)
     */
    private fun configureSilentInstallPermissions(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminComponent = getComponentName(context)

        // Set legacy unknown sources toggle
        try {
            @Suppress("DEPRECATION")
            dpm.setSecureSetting(
                adminComponent,
                android.provider.Settings.Secure.INSTALL_NON_MARKET_APPS,
                "1"
            )
            Log.i(TAG, "Set INSTALL_NON_MARKET_APPS=1")
        } catch (e: Exception) {
            Log.w(TAG, "setSecureSetting(INSTALL_NON_MARKET_APPS) failed: ${e.message}")
        }

        // Grant REQUEST_INSTALL_PACKAGES AppOps — during provisioning, the process
        // may have elevated privileges that allow appops set to succeed.
        try {
            val pb = ProcessBuilder("appops", "set", context.packageName, "REQUEST_INSTALL_PACKAGES", "allow")
                .redirectErrorStream(true)
            val process = pb.start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            Log.i(TAG, "appops set REQUEST_INSTALL_PACKAGES: exit=$exitCode, out=$output")
        } catch (e: Exception) {
            Log.w(TAG, "appops set failed: ${e.message}")
        }

        // Disable package verifier
        try {
            dpm.setGlobalSetting(
                adminComponent,
                "package_verifier_enable",
                "0"
            )
            Log.i(TAG, "Disabled package verifier")
        } catch (e: Exception) {
            Log.w(TAG, "disablePackageVerification failed: ${e.message}")
        }

        // Log final state
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val canInstall = context.packageManager.canRequestPackageInstalls()
            Log.i(TAG, "Post-provisioning: canRequestPackageInstalls=$canInstall")
        }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Toast.makeText(
            context,
            "Device admin disabled",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return context.getString(R.string.device_admin_description)
    }

    override fun onPasswordChanged(context: Context, intent: Intent, userHandle: android.os.UserHandle) {
        super.onPasswordChanged(context, intent, userHandle)
        // Report password change event
    }

    override fun onPasswordFailed(context: Context, intent: Intent, userHandle: android.os.UserHandle) {
        super.onPasswordFailed(context, intent, userHandle)
        // Report failed password attempt
    }

    override fun onPasswordSucceeded(context: Context, intent: Intent, userHandle: android.os.UserHandle) {
        super.onPasswordSucceeded(context, intent, userHandle)
        // Report successful unlock
    }
}
