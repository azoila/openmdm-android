package com.openmdm.agent.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.openmdm.agent.service.MDMService
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Broadcast receiver for APK installation and uninstallation results.
 *
 * This receiver handles callbacks from PackageInstaller for silent
 * app installation/uninstallation when Device Owner mode is active.
 *
 * When PackageInstaller returns STATUS_PENDING_USER_ACTION (Device Owner
 * silent install bypass not working — common on API 26-27 where the bypass
 * check happens at session construction time rather than commit time),
 * falls back to `pm install` shell command before resorting to the system
 * confirmation dialog.
 *
 * Uses goAsync() to extend the BroadcastReceiver's lifetime beyond the
 * default 10-second ANR limit, allowing the pm install process to complete.
 *
 * On success, it notifies MDMService to:
 * 1. Report the result to the MDM server
 * 2. Apply post-install setup (permissions, battery whitelist)
 */
class InstallResultReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OpenMDM.InstallResult"
        const val ACTION_INSTALL_RESULT = "com.openmdm.agent.INSTALL_RESULT"
        const val ACTION_UNINSTALL_RESULT = "com.openmdm.agent.UNINSTALL_RESULT"
        /** Which install a result answers (PendingInstalls.Claim.Started.installId). */
        const val EXTRA_INSTALL_ID = "installId"

        /** Timeout for pm install process (seconds). */
        private const val PM_INSTALL_TIMEOUT_SECS = 120L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.getStringExtra("packageName")
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (intent.action) {
            ACTION_INSTALL_RESULT -> {
                // Use goAsync() for install results because the pm install fallback
                // needs more than the default 10-second BroadcastReceiver ANR limit.
                val pendingResult = goAsync()
                Thread {
                    try {
                        handleInstallResult(context, packageName, status, message, intent)
                    } finally {
                        pendingResult.finish()
                    }
                }.start()
            }
            ACTION_UNINSTALL_RESULT -> handleUninstallResult(context, packageName, status, message, intent)
        }
    }

    private fun handleInstallResult(context: Context, packageName: String?, status: Int, message: String?, originalIntent: Intent) {
        val apkPath = originalIntent.getStringExtra("apkPath")
        val installId = originalIntent.getStringExtra(EXTRA_INSTALL_ID)

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "Package $packageName installed successfully via PackageInstaller")
                cleanupApk(apkPath)
                notifyMDMService(context, MDMService.ACTION_INSTALL_COMPLETE, packageName, true, "Installed successfully", installId)
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Log.w(TAG, "Package $packageName: PackageInstaller requires user action " +
                    "(Device Owner bypass did not activate — likely API 26-27 OEM issue)")
                // Fallback: try `pm install` shell command.
                // On API 26-27, the PackageInstaller Java API checks isDeviceOwnerAppOnCallingUser()
                // at session CONSTRUCTION time, which can fail. The pm install command goes through
                // a slightly different code path that may handle the bypass differently.
                if (apkPath != null && tryPmInstall(context, apkPath, packageName, installId)) {
                    return // pm install succeeded, result reported
                }
                // pm install also failed — last resort: auto-launch the system confirmation dialog
                Log.w(TAG, "All silent install methods failed for $packageName, launching system confirmation dialog")
                cleanupApk(apkPath)
                launchConfirmationIntent(context, originalIntent)
                // Don't notify MDMService yet — the install hasn't completed.
                // The result will come through again after user confirms.
                return
            }
            else -> {
                val statusMessage = getInstallStatusMessage(status, message)
                Log.e(TAG, "Package $packageName installation failed: $statusMessage")
                cleanupApk(apkPath)
                notifyMDMService(context, MDMService.ACTION_INSTALL_COMPLETE, packageName, false, statusMessage, installId)
            }
        }
    }

    /**
     * Try installing via `pm install` shell command as a fallback.
     *
     * On Device Owner, `pm install` from the app's UID goes through the same
     * PackageInstallerService, but through PackageManagerShellCommand which may
     * have a different Device Owner check code path.
     *
     * Tries file-based `pm install` first, then falls back to streaming install
     * (`pm install -S <size>`) which avoids file permission issues entirely by
     * piping the APK through stdin.
     *
     * Uses ProcessBuilder.redirectErrorStream(true) to merge stdout/stderr into
     * a single stream, preventing I/O deadlock when the process writes to both.
     *
     * Returns true if install succeeded (package is now installed), false otherwise.
     */
    private fun tryPmInstall(context: Context, apkPath: String, packageName: String?, installId: String?): Boolean {
        val apkFile = File(apkPath)
        if (!apkFile.exists()) {
            Log.w(TAG, "pm install fallback: APK file not found at $apkPath")
            return false
        }

        // Try file-based pm install first
        if (tryPmInstallFile(context, apkFile, packageName, installId)) return true

        // Fallback: streaming install avoids file permission issues entirely
        if (tryPmInstallStreaming(context, apkFile, packageName, installId)) return true

        return false
    }

    /**
     * File-based `pm install`: passes the APK path directly.
     * Flags: -r (replace), -t (allow test), -g (grant all runtime permissions).
     */
    private fun tryPmInstallFile(context: Context, apkFile: File, packageName: String?, installId: String?): Boolean {
        return try {
            Log.i(TAG, "Attempting pm install (file) for $packageName: ${apkFile.absolutePath}")
            val pb = ProcessBuilder("pm", "install", "-r", "-t", "-g", apkFile.absolutePath)
                .redirectErrorStream(true)
            val process = pb.start()

            // Read merged stdout+stderr (redirectErrorStream prevents deadlock)
            val output = process.inputStream.bufferedReader().readText().trim()
            val completed = process.waitForCompat(PM_INSTALL_TIMEOUT_SECS)

            if (!completed) {
                Log.w(TAG, "pm install (file) timed out after ${PM_INSTALL_TIMEOUT_SECS}s for $packageName")
                process.destroyCompat()
                return false
            }

            val exitCode = process.exitValue()
            if (exitCode == 0 && (output.contains("Success") || output.isEmpty())) {
                Log.i(TAG, "pm install (file) succeeded for $packageName: $output")
                cleanupApk(apkFile.absolutePath)
                if (packageName != null) {
                    notifyMDMService(context, MDMService.ACTION_INSTALL_COMPLETE, packageName, true, "Installed via pm install fallback", installId)
                }
                true
            } else {
                Log.w(TAG, "pm install (file) failed for $packageName: exit=$exitCode, out=$output")
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "pm install (file) exception for $packageName: ${e.message}")
            false
        }
    }

    /**
     * Streaming `pm install -S <size>`: pipes the APK through stdin.
     * Avoids file permission issues entirely — the pm process reads from its
     * own stdin instead of accessing the APK file on disk.
     */
    private fun tryPmInstallStreaming(context: Context, apkFile: File, packageName: String?, installId: String?): Boolean {
        return try {
            val apkSize = apkFile.length()
            Log.i(TAG, "Attempting pm install (streaming, ${apkSize / 1024}KB) for $packageName")
            val pb = ProcessBuilder("pm", "install", "-r", "-t", "-g", "-S", apkSize.toString())
                .redirectErrorStream(true)
            val process = pb.start()

            // Stream the APK to stdin
            apkFile.inputStream().use { input ->
                process.outputStream.use { output ->
                    input.copyTo(output)
                }
            }

            // Read merged output
            val output = process.inputStream.bufferedReader().readText().trim()
            val completed = process.waitForCompat(PM_INSTALL_TIMEOUT_SECS)

            if (!completed) {
                Log.w(TAG, "pm install (streaming) timed out after ${PM_INSTALL_TIMEOUT_SECS}s for $packageName")
                process.destroyCompat()
                return false
            }

            val exitCode = process.exitValue()
            if (exitCode == 0 && (output.contains("Success") || output.isEmpty())) {
                Log.i(TAG, "pm install (streaming) succeeded for $packageName: $output")
                cleanupApk(apkFile.absolutePath)
                if (packageName != null) {
                    notifyMDMService(context, MDMService.ACTION_INSTALL_COMPLETE, packageName, true, "Installed via pm install streaming fallback", installId)
                }
                true
            } else {
                Log.w(TAG, "pm install (streaming) failed for $packageName: exit=$exitCode, out=$output")
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "pm install (streaming) exception for $packageName: ${e.message}")
            false
        }
    }

    private fun handleUninstallResult(context: Context, packageName: String?, status: Int, message: String?, originalIntent: Intent) {
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "Package $packageName uninstalled successfully")
                notifyMDMService(context, MDMService.ACTION_UNINSTALL_COMPLETE, packageName, true, "Uninstalled successfully")
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Log.w(TAG, "Package $packageName uninstall requires user action — auto-launching confirmation")
                launchConfirmationIntent(context, originalIntent)
                return
            }
            else -> {
                val statusMessage = message ?: "Unknown error (status: $status)"
                Log.e(TAG, "Package $packageName uninstall failed with status $status: $message")
                notifyMDMService(context, MDMService.ACTION_UNINSTALL_COMPLETE, packageName, false, statusMessage)
            }
        }
    }

    /**
     * Launch the system's install/uninstall confirmation Intent.
     *
     * When PackageInstaller returns STATUS_PENDING_USER_ACTION, it provides a
     * confirmation Intent in the extras. Launching it shows the system install
     * dialog so the operation can proceed with user confirmation.
     */
    private fun launchConfirmationIntent(context: Context, intent: Intent) {
        try {
            val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(confirmIntent)
                Log.i(TAG, "Launched system install confirmation dialog")
            } else {
                Log.w(TAG, "STATUS_PENDING_USER_ACTION but no confirmation intent in extras")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch confirmation intent: ${e.message}")
        }
    }

    private fun notifyMDMService(
        context: Context,
        action: String,
        packageName: String?,
        success: Boolean,
        message: String,
        installId: String? = null
    ) {
        if (packageName == null) return
        val serviceIntent = Intent(context, MDMService::class.java).apply {
            this.action = action
            putExtra(MDMService.EXTRA_PACKAGE_NAME, packageName)
            putExtra(MDMService.EXTRA_SUCCESS, success)
            putExtra(MDMService.EXTRA_MESSAGE, message)
            installId?.let { putExtra(MDMService.EXTRA_INSTALL_ID, it) }
        }
        context.startService(serviceIntent)
    }

    /**
     * Clean up the APK file after install completes or finally fails.
     */
    private fun cleanupApk(apkPath: String?) {
        if (apkPath != null) {
            try {
                val file = File(apkPath)
                if (file.exists()) {
                    file.delete()
                    Log.d(TAG, "Cleaned up APK: $apkPath")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clean up APK at $apkPath: ${e.message}")
            }
        }
    }

    private fun getInstallStatusMessage(status: Int, message: String?): String {
        return when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Installed successfully"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "Requires user action"
            PackageInstaller.STATUS_FAILURE -> message ?: "Installation failed"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation aborted"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Package conflict"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Package incompatible"
            PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid package"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Insufficient storage"
            else -> message ?: "Unknown error (status: $status)"
        }
    }
}

/**
 * `Process.waitFor(timeout, unit)` is SDK API only from Android 8.0 (API 26);
 * below it, poll [Process.exitValue] until the deadline.
 */
internal fun Process.waitForCompat(timeoutSecs: Long): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        return waitFor(timeoutSecs, TimeUnit.SECONDS)
    }
    val deadline = SystemClock.elapsedRealtime() + timeoutSecs * 1000
    while (true) {
        try {
            exitValue()
            return true
        } catch (_: IllegalThreadStateException) {
            // Still running.
        }
        if (SystemClock.elapsedRealtime() >= deadline) return false
        Thread.sleep(100)
    }
}

/** `Process.destroyForcibly()` is SDK API only from Android 8.0 (API 26). */
internal fun Process.destroyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) destroyForcibly() else destroy()
}
