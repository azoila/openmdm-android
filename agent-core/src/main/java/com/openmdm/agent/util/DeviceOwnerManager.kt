package com.openmdm.agent.util

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import com.openmdm.agent.receiver.MDMDeviceAdminReceiver
import com.openmdm.library.device.CertificateManager
import com.openmdm.library.device.DeviceManager
import com.openmdm.library.device.HardwareManager
import com.openmdm.library.device.KioskManager
import com.openmdm.library.device.LauncherManager
import com.openmdm.library.device.ManagedConfigurationManager
import com.openmdm.library.device.NetworkManager
import com.openmdm.library.device.RestrictionManager
import com.openmdm.library.device.ScreenManager
import com.openmdm.library.device.SecureUpdateParams
import com.openmdm.library.device.SystemUpdateManager
import com.openmdm.library.device.UpdateResult
import com.openmdm.library.file.FileDeploymentManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device Owner Manager
 *
 * Provides Device Owner/Device Admin functionality for MDM operations.
 * Handles silent app installation, permission granting, device control, etc.
 *
 * The install path (resumable download, per-install ids, `pm install`
 * fallbacks, AppOps/verifier workarounds for API 24-27) stays here: it is
 * what a production kiosk fleet runs on. Capabilities with no
 * agent-specific behaviour (secure self-update, password policy, managed
 * configurations, OS updates, certificates) go straight to the library's
 * [DeviceManager], so an app that embeds the library gets them too.
 */
@Singleton
class DeviceOwnerManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val devicePolicyManager: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private val packageManager: PackageManager = context.packageManager

    // filesDir, not cacheDir: Android may clear the cache while a download is partway.
    private val apkDownloader = ResumableApkDownloader(File(context.filesDir, "apk-downloads"))

    private val powerManager: PowerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val adminComponent: ComponentName =
        MDMDeviceAdminReceiver.getComponentName(context)

    private val delegate: DeviceManager by lazy {
        DeviceManager.create(
            context = context,
            adminComponent = adminComponent,
            installResultAction = INSTALL_RESULT_ACTION,
            uninstallResultAction = UNINSTALL_RESULT_ACTION,
        )
    }

    /**
     * Check if this app is a Device Owner
     */
    fun isDeviceOwner(): Boolean {
        return devicePolicyManager.isDeviceOwnerApp(context.packageName)
    }

    /**
     * Check if this app is a Device Admin
     */
    fun isDeviceAdmin(): Boolean {
        return devicePolicyManager.isAdminActive(adminComponent)
    }

    /**
     * Check if this app is either Device Owner or Profile Owner
     */
    fun isProfileOwner(): Boolean {
        return devicePolicyManager.isProfileOwnerApp(context.packageName)
    }

    /**
     * Revoke Device Owner privilege.
     *
     * Must clear all DPM state (lock task packages, user restrictions,
     * kiosk mode) BEFORE calling clearDeviceOwnerApp(), because after the call
     * the agent loses DPM permissions and cannot undo those settings.
     */
    fun clearDeviceOwner(): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("Not device owner"))
            }

            // 1. Clear lock task packages (prevents bricking in lock task mode)
            try {
                devicePolicyManager.setLockTaskPackages(adminComponent, emptyArray())
            } catch (e: Exception) {
                android.util.Log.w("OpenMDM", "clearLockTaskPackages failed: ${e.message}")
            }

            // 2. Clear user restrictions
            try {
                val bundle = devicePolicyManager.getUserRestrictions(adminComponent)
                for (key in bundle.keySet()) {
                    devicePolicyManager.clearUserRestriction(adminComponent, key)
                }
            } catch (e: Exception) {
                android.util.Log.w("OpenMDM", "clearUserRestrictions failed: ${e.message}")
            }

            // 3. Clear Device Owner
            devicePolicyManager.clearDeviceOwnerApp(context.packageName)
            android.util.Log.i("OpenMDM", "Device Owner cleared successfully")

            Result.success(Unit)
        } catch (e: Exception) {
            android.util.Log.e("OpenMDM", "clearDeviceOwner failed: ${e.message}")
            Result.failure(e)
        }
    }

    // ============================================
    // Device Control Commands
    // ============================================

    /**
     * Lock the device immediately
     */
    fun lockDevice(): Result<Unit> {
        return try {
            if (isDeviceAdmin()) {
                devicePolicyManager.lockNow()
                Result.success(Unit)
            } else {
                Result.failure(SecurityException("Device admin not enabled"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reboot the device (requires Device Owner).
     * Always clears all persistent DPM state first to prevent boot deadlock.
     */
    suspend fun rebootDevice(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (!isDeviceOwner()) {
                return@withContext Result.failure(SecurityException("Device owner not enabled"))
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return@withContext Result.failure(UnsupportedOperationException("Reboot requires Android N or higher"))
            }

            android.util.Log.i("OpenMDM", "Clearing kiosk DPM state before reboot")
            getKioskManager().clearPersistentDpmState()
            Thread.sleep(500)

            devicePolicyManager.reboot(adminComponent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Wipe device data (factory reset)
     */
    fun wipeDevice(preserveData: Boolean = false): Result<Unit> {
        return try {
            if (isDeviceAdmin()) {
                // preserveData keeps external storage; a full wipe clears it too.
                val flags = if (preserveData) {
                    0
                } else {
                    DevicePolicyManager.WIPE_EXTERNAL_STORAGE
                }
                devicePolicyManager.wipeData(flags)
                Result.success(Unit)
            } else {
                Result.failure(SecurityException("Device admin not enabled"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // App Installation Commands
    // ============================================

    /**
     * Ensure the MDM agent can install packages silently.
     *
     * On API 24-25, a global "Unknown sources" toggle controls install permission.
     * On API 26+, a per-app AppOps permission (OP_REQUEST_INSTALL_PACKAGES) is required.
     * The Device Owner bypass in PackageInstallerSession SHOULD skip this check, but
     * on API 26-27 the check happens at session construction time using
     * isDeviceOwnerAppOnCallingUser() which fails on some OEM ROMs.
     *
     * This method tries multiple approaches to ensure silent install works:
     * 1. Set INSTALL_NON_MARKET_APPS via DPM (all API levels, belt-and-suspenders)
     * 2. Grant OP_REQUEST_INSTALL_PACKAGES via appops shell command (API 26+)
     * 3. Disable Google Play Protect package verification (API 26+)
     */
    fun enableUnknownSources() {
        try {
            if (!isDeviceOwner()) return

            // Set the legacy global "Unknown sources" toggle on ALL API levels.
            // On API 24-25 this is the primary mechanism. On API 26+ it's deprecated
            // but some OEM system code paths may still check it as a fallback.
            try {
                @Suppress("DEPRECATION")
                devicePolicyManager.setSecureSetting(
                    adminComponent,
                    android.provider.Settings.Secure.INSTALL_NON_MARKET_APPS,
                    "1"
                )
            } catch (e: Exception) {
                android.util.Log.w("OpenMDM", "setSecureSetting(INSTALL_NON_MARKET_APPS) failed: ${e.message}")
            }

            // API 26+: The per-app install permission (OP_REQUEST_INSTALL_PACKAGES)
            // is managed by AppOps. Device Owner can't directly call AppOpsManager.setMode()
            // (requires system-level MANAGE_APP_OPS_MODES permission), but we can try
            // granting it via shell command and disabling package verification.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                grantInstallPackagesAppOps()
                disablePackageVerification()

                val canInstall = context.packageManager.canRequestPackageInstalls()
                android.util.Log.i("OpenMDM", "enableUnknownSources: canRequestPackageInstalls=$canInstall, " +
                    "API=${Build.VERSION.SDK_INT}, isDeviceOwner=${isDeviceOwner()}")
            }
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM", "enableUnknownSources failed: ${e.message}")
        }
    }

    /**
     * Try granting ourselves the REQUEST_INSTALL_PACKAGES AppOps permission via shell.
     *
     * This may fail on some devices because `appops set` requires shell UID or
     * MANAGE_APP_OPS_MODES permission. However, some OEM ROMs grant Device Owner
     * apps elevated privileges for shell commands, so it's worth attempting.
     */
    private fun grantInstallPackagesAppOps() {
        try {
            val pb = ProcessBuilder("appops", "set", context.packageName, "REQUEST_INSTALL_PACKAGES", "allow")
                .redirectErrorStream(true)
            val process = pb.start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                android.util.Log.i("OpenMDM", "Granted REQUEST_INSTALL_PACKAGES via appops set")
            } else {
                android.util.Log.d("OpenMDM", "appops set REQUEST_INSTALL_PACKAGES: exit=$exitCode, out=$output " +
                    "(expected on most devices — Device Owner UID lacks MANAGE_APP_OPS_MODES)")
            }
        } catch (e: Exception) {
            android.util.Log.d("OpenMDM", "appops set exception: ${e.message}")
        }

        // Also try via cmd appops (different binary path on some devices)
        try {
            val pb = ProcessBuilder("cmd", "appops", "set", context.packageName, "REQUEST_INSTALL_PACKAGES", "allow")
                .redirectErrorStream(true)
            val process = pb.start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                android.util.Log.i("OpenMDM", "Granted REQUEST_INSTALL_PACKAGES via cmd appops")
            } else {
                android.util.Log.d("OpenMDM", "cmd appops set: exit=$exitCode, out=$output")
            }
        } catch (e: Exception) {
            android.util.Log.d("OpenMDM", "cmd appops set exception: ${e.message}")
        }
    }

    /**
     * Disable Google Play Protect package verification.
     *
     * Play Protect CAN'T cause the "Install from this source?" dialog (that's AppOps),
     * but it adds a separate verification delay and can show its own warnings.
     * Disabling it removes one interference point for silent installs.
     *
     * Uses DPM.setGlobalSetting() which is explicitly allowed for PACKAGE_VERIFIER_ENABLE
     * even on API 28+ (it's in the DPM allowed settings list).
     */
    private fun disablePackageVerification() {
        try {
            devicePolicyManager.setGlobalSetting(
                adminComponent,
                "package_verifier_enable",
                "0"
            )
            android.util.Log.i("OpenMDM", "Disabled package verifier via Settings.Global")
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM", "disablePackageVerification failed: ${e.message}")
        }

        // Also disable ADB install verification
        try {
            devicePolicyManager.setGlobalSetting(
                adminComponent,
                "verifier_verify_adb_installs",
                "0"
            )
        } catch (_: Exception) {}
    }

    /**
     * Install APK silently (requires Device Owner)
     *
     * @param expectedSha256 If provided, the downloaded APK's SHA-256 hash is verified
     *   before installation. A mismatch causes the file to be deleted and a SecurityException
     *   to be returned. Pass null to skip verification (backward compatible).
     */
    suspend fun installApkSilently(
        apkUrl: String,
        packageName: String,
        commandId: String,
        expectedSha256: String? = null,
        /** From PendingInstalls.Claim.Started; returned with the result broadcast. */
        installId: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (!isDeviceOwner()) {
                android.util.Log.e("OpenMDM", "Silent install failed: Not Device Owner")
                return@withContext Result.failure(SecurityException("Silent install requires Device Owner"))
            }

            // Ensure install permissions are set before installing
            enableUnknownSources()

            android.util.Log.i("OpenMDM", "Installing $packageName from $apkUrl")

            // Download APK
            val apkFile = downloadApk(apkUrl, packageName, commandId, expectedSha256)

            // Verify SHA-256 if expected hash is provided
            if (expectedSha256 != null) {
                val actualSha256 = computeSha256(apkFile)
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    android.util.Log.e("OpenMDM", "SHA-256 mismatch for $packageName: " +
                        "expected=$expectedSha256, actual=$actualSha256")
                    apkFile.delete()
                    return@withContext Result.failure(
                        SecurityException("SHA-256 mismatch: expected=$expectedSha256, actual=$actualSha256")
                    )
                }
                android.util.Log.i("OpenMDM", "SHA-256 verified for $packageName: $actualSha256")
            }

            // Make APK world-readable so the `pm install` fallback (which runs as
            // the shell user) can read it from the app's private cache directory.
            apkFile.setReadable(true, false)

            // Install using PackageInstaller
            // NOTE: APK is NOT deleted here — InstallResultReceiver needs it for pm install
            // fallback if PackageInstaller returns STATUS_PENDING_USER_ACTION.
            // The receiver deletes the APK after install completes or finally fails.
            val result = installWithPackageInstaller(apkFile, packageName, installId)

            if (result.isSuccess) {
                android.util.Log.i("OpenMDM", "Install session committed for $packageName")
            } else {
                // Session creation failed, clean up APK now
                apkFile.delete()
            }

            result
        } catch (e: Exception) {
            android.util.Log.e("OpenMDM", "Install failed for $packageName: ${e.message}")
            Result.failure(e)
        }
    }

    private var interruptedInstallsCleaned = false

    /**
     * Removes what an install cut off by a restart left behind: the finished APK and
     * its PackageInstaller session, each up to the APK size on small storage. Partial
     * downloads stay, they are what the replay resumes from.
     *
     * Once per process, before any command runs: later calls could hit a live install.
     */
    @Synchronized
    fun cleanupInterruptedInstalls() {
        if (interruptedInstallsCleaned) return
        interruptedInstallsCleaned = true

        context.cacheDir.listFiles { file -> file.name.endsWith(".apk") }?.forEach { it.delete() }
        try {
            val packageInstaller = packageManager.packageInstaller
            packageInstaller.mySessions.forEach { packageInstaller.abandonSession(it.sessionId) }
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM", "Could not abandon old install sessions: ${e.message}")
        }
    }

    /**
     * Compute SHA-256 hash of a file.
     */
    private fun computeSha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun downloadApk(
        url: String,
        packageName: String,
        commandId: String,
        expectedSha256: String?
    ): File = withContext(Dispatchers.IO) {
        val apkFile = File(context.cacheDir, "${packageName}_${commandId}.apk")
        apkDownloader.download(url, packageName, expectedSha256, apkFile)
        apkFile
    }

    private fun installWithPackageInstaller(apkFile: File, packageName: String, installId: String?): Result<Unit> {
        return try {
            val packageInstaller = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)

            // Set install reason: POLICY tells the system this is an MDM-managed install
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                params.setInstallReason(PackageManager.INSTALL_REASON_POLICY)
            }

            // API 31+: Explicitly request no user action (belt-and-suspenders with Device Owner bypass)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }

            params.setAppPackageName(packageName)

            android.util.Log.d("OpenMDM", "Creating install session: pkg=$packageName, API=${Build.VERSION.SDK_INT}, " +
                "isDeviceOwner=${isDeviceOwner()}" +
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ", canRequestPackageInstalls=${context.packageManager.canRequestPackageInstalls()}" else "")

            val sessionId = packageInstaller.createSession(params)
            val session = packageInstaller.openSession(sessionId)

            // Write APK to session
            FileInputStream(apkFile).use { input ->
                session.openWrite("package", 0, apkFile.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }

            // Create pending intent for result — pass APK path so the receiver can
            // retry with `pm install` if PackageInstaller returns STATUS_PENDING_USER_ACTION.
            val intent = Intent(context, InstallResultReceiver::class.java)
            intent.action = INSTALL_RESULT_ACTION
            intent.putExtra("packageName", packageName)
            intent.putExtra("apkPath", apkFile.absolutePath)
            installId?.let { intent.putExtra(InstallResultReceiver.EXTRA_INSTALL_ID, it) }

            // FLAG_MUTABLE is required on API 31+ (PendingIntents are immutable by default).
            // On API < 31, use FLAG_UPDATE_CURRENT alone (all PendingIntents are mutable).
            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
            } else {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = android.app.PendingIntent.getBroadcast(
                context,
                sessionId,
                intent,
                pendingIntentFlags
            )

            // Commit session
            session.commit(pendingIntent.intentSender)
            session.close()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Uninstall app silently (requires Device Owner)
     */
    fun uninstallAppSilently(packageName: String): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("Silent uninstall requires Device Owner"))
            }

            val packageInstaller = packageManager.packageInstaller

            val intent = Intent(context, InstallResultReceiver::class.java)
            intent.action = UNINSTALL_RESULT_ACTION
            intent.putExtra("packageName", packageName)

            val pendingIntent = android.app.PendingIntent.getBroadcast(
                context,
                packageName.hashCode(),
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
            )

            packageInstaller.uninstall(packageName, pendingIntent.intentSender)

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // Permission Management
    // ============================================

    /**
     * Grant runtime permission to an app (requires Device Owner)
     */
    fun grantPermission(packageName: String, permission: String): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("Permission grant requires Device Owner"))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val result = devicePolicyManager.setPermissionGrantState(
                    adminComponent,
                    packageName,
                    permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )

                if (result) {
                    Result.success(Unit)
                } else {
                    Result.failure(Exception("Failed to grant permission"))
                }
            } else {
                Result.failure(UnsupportedOperationException("Permission management requires Android M or higher"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Grant multiple permissions to an app
     */
    fun grantPermissions(packageName: String, permissions: List<String>): Result<Map<String, Boolean>> {
        val results = mutableMapOf<String, Boolean>()

        for (permission in permissions) {
            val result = grantPermission(packageName, permission)
            results[permission] = result.isSuccess
        }

        return Result.success(results)
    }

    /**
     * Common permissions to auto-grant for MDM-managed apps
     */
    fun grantCommonPermissions(packageName: String): Result<Unit> {
        val commonPermissions = listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_PHONE_STATE",
            "android.permission.READ_PHONE_NUMBERS",
            "android.permission.CALL_PHONE",
            "android.permission.READ_CONTACTS",
            "android.permission.WRITE_CONTACTS"
        )

        return try {
            for (permission in commonPermissions) {
                grantPermission(packageName, permission)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // Battery/Power Management
    // ============================================

    /**
     * Add app to battery optimization whitelist
     */
    fun whitelistFromBatteryOptimization(packageName: String): Result<Unit> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (isDeviceOwner()) {
                    // Use device owner API
                    devicePolicyManager.setPackagesSuspended(
                        adminComponent,
                        arrayOf(packageName),
                        false
                    )
                }

                // Also use power whitelist if possible
                if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                    // For device owner, we can use shell command
                    if (isDeviceOwner()) {
                        val process = Runtime.getRuntime().exec(
                            arrayOf("cmd", "deviceidle", "whitelist", "+$packageName")
                        )
                        process.waitFor()
                    }
                }

                Result.success(Unit)
            } else {
                Result.failure(UnsupportedOperationException("Battery whitelist requires Android M or higher"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Check if app is whitelisted from battery optimization
     */
    fun isWhitelistedFromBatteryOptimization(packageName: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            powerManager.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
    }

    // ============================================
    // Application Restrictions (RestrictionsManager IPC)
    // ============================================

    /**
     * Push application restrictions to a managed app via DPM.
     *
     * The target app reads these via `RestrictionsManager.getApplicationRestrictions()`
     * and receives `ACTION_APPLICATION_RESTRICTIONS_CHANGED` broadcasts on updates.
     * This is the Android-canonical way for a Device Owner to push config to managed apps.
     */
    fun pushApplicationRestrictions(targetPackage: String, restrictions: android.os.Bundle): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("Application restrictions require Device Owner"))
            }
            devicePolicyManager.setApplicationRestrictions(adminComponent, targetPackage, restrictions)
            android.util.Log.d("OpenMDM", "Pushed application restrictions to $targetPackage " +
                "(keys: ${restrictions.keySet().joinToString()})")
            Result.success(Unit)
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM", "Failed to push restrictions to $targetPackage: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Build a restrictions Bundle for the kiosk app with enrollment and config data.
     */
    fun buildKioskRestrictions(
        lockTaskEnabled: Boolean,
        serverUrl: String?,
        deviceId: String?,
        kioskConfigJson: String? = null
    ): android.os.Bundle {
        return android.os.Bundle().apply {
            putBoolean("lock_task_enabled", lockTaskEnabled)
            serverUrl?.let { putString("server_url", it) }
            deviceId?.let { putString("device_id", it) }
            kioskConfigJson?.let { putString("kiosk_config", it) }
            putLong("updated_at", System.currentTimeMillis())
        }
    }

    // ============================================
    // Cross-App IPC (Signature-Protected Broadcasts)
    // ============================================

    companion object {
        const val INSTALL_RESULT_ACTION = "com.openmdm.agent.INSTALL_RESULT"
        const val UNINSTALL_RESULT_ACTION = "com.openmdm.agent.UNINSTALL_RESULT"
        private const val KIOSK_PERMISSION = "com.openmdm.permission.KIOSK_CONTROL"
    }

    /**
     * Send a signature-protected broadcast command to the kiosk app.
     *
     * @param action The broadcast action (e.g., "com.openmdm.ENTER_LOCK_TASK")
     * @param targetPackage The kiosk app package name
     * @param extras Optional extras to include in the broadcast
     */
    fun sendKioskCommand(action: String, targetPackage: String, extras: android.os.Bundle? = null) {
        try {
            val intent = Intent(action).apply {
                setPackage(targetPackage)
                extras?.let { putExtras(it) }
            }
            context.sendBroadcast(intent, KIOSK_PERMISSION)
            android.util.Log.d("OpenMDM", "Sent kiosk command: $action -> $targetPackage")
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM", "Failed to send kiosk command $action: ${e.message}")
        }
    }

    // ============================================
    // Kiosk Mode / Lock Task
    // ============================================

    /**
     * Raw DPM call to set lock task packages. Only use for clearing stale packages (empty list).
     * For kiosk configuration, use [getKioskManager] → [KioskManager.configureKioskMode].
     */
    fun setLockTaskPackages(packages: List<String>): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("Lock task requires Device Owner"))
            }

            devicePolicyManager.setLockTaskPackages(
                adminComponent,
                packages.toTypedArray()
            )

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // System Settings
    // ============================================

    /**
     * Set screen brightness
     */
    fun setScreenBrightness(level: Int): Result<Unit> {
        return try {
            if (level < 0 || level > 255) {
                return Result.failure(IllegalArgumentException("Brightness must be between 0 and 255"))
            }

            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                level
            )

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Set system volume
     */
    fun setVolume(streamType: Int, volume: Int): Result<Unit> {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            audioManager.setStreamVolume(streamType, volume, 0)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Settings.Global.ADB_ENABLED; null when it can't be read. */
    fun isAdbEnabled(): Boolean? = try {
        android.provider.Settings.Global.getInt(
            context.contentResolver,
            android.provider.Settings.Global.ADB_ENABLED
        ) == 1
    } catch (e: Exception) {
        null
    }

    /**
     * Turn USB debugging on/off through the global setting (device owner,
     * API 21+). Used by the on-site unlock. Unlike [setAdbEnabled] this works
     * on API 25, where the policy restrictions are skipped altogether.
     */
    fun setAdbGlobalSetting(enabled: Boolean): Result<Unit> = runCatching {
        require(isDeviceOwner()) { "ADB control requires Device Owner" }
        devicePolicyManager.setGlobalSetting(
            adminComponent,
            android.provider.Settings.Global.ADB_ENABLED,
            if (enabled) "1" else "0"
        )
    }

    /**
     * Enable/disable ADB (requires Device Owner)
     */
    fun setAdbEnabled(enabled: Boolean): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("ADB control requires Device Owner"))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                // Enabling must CLEAR the restriction: addUserRestriction(admin, null)
                // is not a clear, and left ADB disabled.
                if (enabled) {
                    devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
                } else {
                    devicePolicyManager.addUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
                }
                Result.success(Unit)
            } else {
                Result.failure(UnsupportedOperationException("ADB control requires Android L or higher"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // User Restrictions
    // ============================================

    /**
     * Set user restriction
     */
    fun setUserRestriction(restriction: String, enabled: Boolean): Result<Unit> {
        return try {
            if (!isDeviceOwner()) {
                return Result.failure(SecurityException("User restrictions require Device Owner"))
            }

            if (enabled) {
                devicePolicyManager.addUserRestriction(adminComponent, restriction)
            } else {
                devicePolicyManager.clearUserRestriction(adminComponent, restriction)
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Disable camera
     */
    fun setCameraDisabled(disabled: Boolean): Result<Unit> {
        return try {
            if (!isDeviceAdmin()) {
                return Result.failure(SecurityException("Camera control requires Device Admin"))
            }

            devicePolicyManager.setCameraDisabled(adminComponent, disabled)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Set password quality requirements
     */
    fun setPasswordQuality(quality: Int): Result<Unit> {
        return try {
            if (!isDeviceAdmin()) {
                return Result.failure(SecurityException("Password policy requires Device Admin"))
            }

            devicePolicyManager.setPasswordQuality(adminComponent, quality)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Set minimum password length
     */
    fun setPasswordMinimumLength(length: Int): Result<Unit> {
        return try {
            if (!isDeviceAdmin()) {
                return Result.failure(SecurityException("Password policy requires Device Admin"))
            }

            devicePolicyManager.setPasswordMinimumLength(adminComponent, length)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ============================================
    // Manager Accessors (Library Integration)
    // ============================================

    private var _hardwareManager: HardwareManager? = null
    private var _screenManager: ScreenManager? = null
    private var _kioskManager: KioskManager? = null
    private var _restrictionManager: RestrictionManager? = null
    private var _networkManager: NetworkManager? = null
    private var _fileDeploymentManager: FileDeploymentManager? = null
    private var _launcherManager: LauncherManager? = null

    /**
     * Get HardwareManager for WiFi, Bluetooth, GPS, USB control
     */
    fun getHardwareManager(): HardwareManager {
        return _hardwareManager ?: HardwareManager.create(context, adminComponent).also {
            _hardwareManager = it
        }
    }

    /**
     * Get ScreenManager for screenshot, timeout, brightness control
     */
    fun getScreenManager(): ScreenManager {
        return _screenManager ?: ScreenManager.create(context, adminComponent).also {
            _screenManager = it
        }
    }

    /**
     * Get KioskManager for kiosk mode controls.
     */
    fun getKioskManager(): KioskManager {
        return _kioskManager ?: KioskManager.create(context, adminComponent, getRestrictionManager()).also {
            _kioskManager = it
        }
    }

    /**
     * Get RestrictionManager for user restrictions
     */
    fun getRestrictionManager(): RestrictionManager {
        return _restrictionManager ?: RestrictionManager.create(context, adminComponent).also {
            _restrictionManager = it
        }
    }

    /**
     * Get NetworkManager for WiFi network configuration
     */
    fun getNetworkManager(): NetworkManager {
        return _networkManager ?: NetworkManager.create(context, adminComponent).also {
            _networkManager = it
        }
    }

    /**
     * Get FileDeploymentManager for file downloads and deployment
     */
    fun getFileDeploymentManager(): FileDeploymentManager {
        return _fileDeploymentManager ?: FileDeploymentManager.create(context).also {
            _fileDeploymentManager = it
        }
    }

    /**
     * Get LauncherManager for app visibility and launcher controls
     */
    fun getLauncherManager(): LauncherManager {
        return _launcherManager ?: LauncherManager.create(context, adminComponent).also {
            _launcherManager = it
        }
    }

    fun getManagedConfigurationManager(): ManagedConfigurationManager =
        delegate.getManagedConfigurationManager()

    fun getSystemUpdateManager(): SystemUpdateManager = delegate.getSystemUpdateManager()

    fun getCertificateManager(): CertificateManager = delegate.getCertificateManager()

    // ============================================
    // Library-backed operations
    // ============================================

    /**
     * Secure agent self-update (`updateAgent` command): hash verification,
     * downgrade protection and state persistence across the restart.
     */
    suspend fun installApkSecurely(params: SecureUpdateParams): UpdateResult =
        delegate.installApkSecurely(params, InstallResultReceiver::class.java)

    /** Restore state saved before a secure self-update. */
    fun restoreAgentState(): Boolean = runCatching { delegate.restoreAppState() }.isSuccess

    /** Apply the full password policy from a PolicySettings. Returns per-rule failures. */
    fun applyPasswordPolicy(settings: com.openmdm.library.policy.PolicySettings): Map<String, Throwable> =
        delegate.applyPasswordPolicy(
            quality = settings.passwordQuality,
            minimumLength = settings.passwordMinLength,
            minimumLetters = settings.passwordMinLetters,
            minimumNumeric = settings.passwordMinNumeric,
            minimumSymbols = settings.passwordMinSymbols,
            minimumUpperCase = settings.passwordMinUpperCase,
            minimumLowerCase = settings.passwordMinLowerCase,
            expirationDays = settings.passwordExpirationDays,
            historyLength = settings.passwordHistoryLength,
            maximumFailedAttempts = settings.maxFailedPasswordAttempts,
        )

    /**
     * Clean up manager resources
     */
    fun destroy() {
        _hardwareManager?.destroy()
        _hardwareManager = null
        _screenManager = null
        _kioskManager = null
        _restrictionManager = null
        _networkManager = null
        _fileDeploymentManager = null
        _launcherManager = null
    }
}
