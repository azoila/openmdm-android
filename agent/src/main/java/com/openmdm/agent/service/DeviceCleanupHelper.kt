package com.openmdm.agent.service

import android.util.Log
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.kiosk.KioskApps
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.agent.worker.WorkScheduler

/**
 * The single authorized path to destroy local enrollment state.
 *
 * Design invariant:
 *
 *   > The agent MUST never destroy its own enrollment state. Every call to
 *   > [authorizedCleanup] must be traceable to a server-initiated command
 *   > for which the device token was already authenticated by the
 *   > heartbeat/command pipeline.
 *
 * Concretely: [performUnenrollCleanup] and [performFreeDeviceCleanup] are
 * `private`. The only way in is [authorizedCleanup], which requires a
 * [CleanupReason] that encodes (a) the kind of cleanup and (b) the id of
 * the server command that requested it. Every invocation is telemetered
 * with the reason and command id, so a burst of cleanups without matching
 * admin actions on the server side is immediately diagnosable in
 * whatever telemetry backend the app installed.
 *
 * If you find yourself needing a new path into cleanup, add a new
 * [CleanupReason] variant — do not add a bypass.
 */
class DeviceCleanupHelper(
    private val deviceOwnerManager: DeviceOwnerManager,
    private val mdmRepository: MDMRepository,
    private val workScheduler: WorkScheduler,
    private val kioskApps: KioskApps = KioskApps.configured,
) {
    companion object {
        private const val TAG = "OpenMDM.CleanupHelper"
    }

    /**
     * Entry points authorized to destroy local state.
     *
     * Each variant carries the originating server command id so we can
     * reconcile client-side events with the server's `mdm_commands` row.
     * New variants must only be added for paths where a server command was
     * already authenticated upstream.
     */
    sealed class CleanupReason(val kind: String, val commandId: String) {
        /** Server sent a `custom` command with `action=unenroll`. */
        class ServerUnenrollCommand(commandId: String) : CleanupReason("unenroll", commandId)

        /** Server sent a `custom` command with `action=free_device`. */
        class ServerFreeDeviceCommand(commandId: String) : CleanupReason("free_device", commandId)
    }

    /**
     * The single funnel for enrollment-destructive operations.
     *
     * Every call is telemetered with the reason kind, command id, and a
     * stack trace so unsolicited invocations show up as anomalies in the
     * `cleanup_triggered` event stream.
     */
    suspend fun authorizedCleanup(reason: CleanupReason) {
        AgentTelemetryHolder.event(
            "cleanup_triggered",
            mapOf(
                "kind" to reason.kind,
                "command_id" to reason.commandId,
                "caller_stack" to Throwable().stackTraceToString().take(600),
            ),
        )
        when (reason) {
            is CleanupReason.ServerUnenrollCommand -> performUnenrollCleanup()
            is CleanupReason.ServerFreeDeviceCommand -> performFreeDeviceCleanup()
        }
    }

    /**
     * Perform unenrollment cleanup.
     * Device Owner is PRESERVED so the device can re-enroll without factory reset.
     *
     * 1. Uninstall all kiosk app variants (best-effort)
     * 2. Clear enrollment state
     * 3. Cancel all scheduled work
     *
     * Caller (MDMService) is responsible for calling stopSelf() after this returns.
     */
    private suspend fun performUnenrollCleanup() {
        Log.i(TAG, "Starting unenroll cleanup")

        // 1. Uninstall kiosk app variants (best-effort, log failures)
        uninstallKioskApps()

        // 2. Clear enrollment state
        mdmRepository.clearEnrollment()
        Log.i(TAG, "Enrollment cleared")

        // 3. Cancel all scheduled work
        workScheduler.cancelAllWork()
        Log.i(TAG, "All work cancelled")

        Log.i(TAG, "Unenroll cleanup complete (Device Owner preserved)")
    }

    /**
     * Fully liberate the device — everything unenroll does PLUS clears Device Owner.
     * After this, the device returns to normal state and re-provisioning requires
     * factory reset + QR code.
     *
     * 1. Clear kiosk DPM state (lock task packages, status bar, keyguard, restrictions)
     * 2. Uninstall all kiosk app variants (needs Device Owner — must be before step 3)
     * 3. Revoke Device Owner
     * 4. Clear enrollment state
     * 5. Cancel all scheduled work
     *
     * Caller (MDMService) is responsible for calling stopSelf() after this returns.
     */
    private suspend fun performFreeDeviceCleanup() {
        Log.i(TAG, "Starting free_device cleanup (full liberation)")

        // 1. Clear kiosk DPM state
        try {
            deviceOwnerManager.getKioskManager().clearPersistentDpmState()
            Log.i(TAG, "Kiosk DPM state cleared")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear kiosk DPM state: ${e.message}")
        }

        // 2. Uninstall kiosk app variants (needs Device Owner)
        uninstallKioskApps()

        // 3. Revoke Device Owner (MUST be after uninstalls)
        try {
            val result = deviceOwnerManager.clearDeviceOwner()
            if (result.isSuccess) {
                Log.i(TAG, "Device Owner revoked")
            } else {
                Log.w(TAG, "clearDeviceOwner failed: ${result.exceptionOrNull()?.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "clearDeviceOwner exception: ${e.message}")
        }

        // 4. Clear enrollment state
        mdmRepository.clearEnrollment()
        Log.i(TAG, "Enrollment cleared")

        // 5. Cancel all scheduled work
        workScheduler.cancelAllWork()
        Log.i(TAG, "All work cancelled")

        Log.i(TAG, "Free device cleanup complete")
    }

    /** Uninstall all kiosk app variants (best-effort, log failures). */
    fun uninstallKioskApps() {
        for (pkg in kioskApps.packages) {
            try {
                deviceOwnerManager.uninstallAppSilently(pkg)
                Log.i(TAG, "Uninstall initiated for $pkg")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to uninstall $pkg: ${e.message}")
            }
        }
    }
}
