package com.openmdm.agent.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.openmdm.agent.data.*
import com.openmdm.agent.policy.PolicyFingerprint
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import com.openmdm.agent.unlock.LocalUnlockManager
import com.openmdm.agent.util.DeviceInfoCollector
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*

/**
 * WorkManager worker for periodic heartbeat sending.
 *
 * Features:
 * - Runs periodically (default 1 minute)
 * - Survives process death and device reboot
 * - Automatic exponential backoff retry on failure
 * - Network constraint ensures heartbeat only when connected
 */
@HiltWorker
class HeartbeatWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val mdmApi: MDMApi,
    private val mdmRepository: MDMRepository,
    private val deviceInfoCollector: DeviceInfoCollector,
    private val localUnlockManager: LocalUnlockManager
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "OpenMDM.HeartbeatWorker"
        const val WORK_NAME = "heartbeat_work"
    }

    override suspend fun doWork(): Result {
        Log.d(TAG, "Starting heartbeat work (attempt ${runAttemptCount + 1})")

        return try {
            sendHeartbeat()
        } catch (e: IOException) {
            Log.w(TAG, "Heartbeat failed due to network error: ${e.message}")
            // Retry with exponential backoff
            Result.retry()
        } catch (e: Exception) {
            Log.e(TAG, "Heartbeat failed with unexpected error: ${e.message}")
            // For non-network errors, still retry but log the error
            if (runAttemptCount < 5) {
                Result.retry()
            } else {
                Log.e(TAG, "Heartbeat failed after max retries")
                Result.failure()
            }
        }
    }

    private suspend fun sendHeartbeat(): Result {
        val state = mdmRepository.getEnrollmentState()
        if (!state.isEnrolled || state.token == null || state.deviceId == null) {
            Log.d(TAG, "Device not enrolled, skipping heartbeat")
            return Result.success() // Not enrolled - no heartbeat needed
        }

        val deviceInfo = deviceInfoCollector.collectHeartbeatData()
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())

        val request = HeartbeatRequest(
            deviceId = state.deviceId,
            timestamp = timestamp,
            batteryLevel = deviceInfo.batteryLevel,
            isCharging = deviceInfo.isCharging,
            batteryHealth = deviceInfo.batteryHealth,
            storageUsed = deviceInfo.storageUsed,
            storageTotal = deviceInfo.storageTotal,
            memoryUsed = deviceInfo.memoryUsed,
            memoryTotal = deviceInfo.memoryTotal,
            networkType = deviceInfo.networkType,
            networkName = deviceInfo.networkName,
            signalStrength = deviceInfo.signalStrength,
            ipAddress = deviceInfo.ipAddress,
            location = deviceInfo.location?.let {
                LocationData(it.latitude, it.longitude, it.accuracy)
            },
            installedApps = deviceInfo.installedApps.map {
                InstalledAppData(it.packageName, it.version, it.versionCode)
            },
            runningApps = deviceInfo.runningApps,
            isRooted = deviceInfo.isRooted,
            isEncrypted = deviceInfo.isEncrypted,
            screenLockEnabled = deviceInfo.screenLockEnabled,
            agentVersion = deviceInfo.agentVersion,
            policyVersion = state.policyVersion,
            localUnlockActive = localUnlockManager.session.value != null,
            localUnlockKeyId = localUnlockManager.keyIdForHeartbeat()
        )

        AgentTelemetryHolder.event(
            "heartbeat_sent",
            mapOf("device_id" to state.deviceId, "attempt" to (runAttemptCount + 1)),
        )
        val response = mdmApi.heartbeat("Bearer ${state.token}", request)

        // Transport-level failures: HTTP 5xx, network glitches, 4xx from
        // something other than the wire protocol (a misconfigured LB, etc.).
        // Application-level outcomes flow through the envelope below.
        if (!response.isSuccessful) {
            return if (response.code() in 500..599) {
                Log.w(TAG, "Server error ${response.code()}, will retry")
                AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "http_5xx", "code" to response.code()))
                Result.retry()
            } else {
                Log.e(TAG, "Heartbeat transport error ${response.code()}")
                AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "http_other", "code" to response.code()))
                // Transport errors are NEVER a reason to wipe state.
                Result.retry()
            }
        }

        val envelope = response.body()
        if (envelope == null) {
            Log.w(TAG, "Heartbeat: empty envelope body")
            AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "empty_body"))
            return Result.retry()
        }

        // Agent wire-protocol v2: one handler per `action`.
        return when (envelope.action) {
            "none" -> {
                // Happy path. `ok` is guaranteed true when action=none.
                Log.i(TAG, "Heartbeat successful")
                AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "ok"))
                mdmRepository.updateLastSync()
                mdmRepository.resetConsecutiveAuthErrors()

                envelope.data?.let { body ->
                    body.tokenRenewal?.let { renewal ->
                        mdmRepository.updateToken(renewal.token, renewal.expiresAt)
                        Log.i(TAG, "Token renewed via heartbeat")
                    }
                    localUnlockManager.onHeartbeatKey(body.localUnlockKey)
                    body.pendingCommands?.forEach { command ->
                        processCommandViaService(command, state.token)
                    }
                    // Never record the version here: it is what the server
                    // reads as "applied". Hand a changed policy to the service,
                    // which records it only after applying it.
                    body.policyUpdate?.let { policy -> applyPolicyViaServiceIfChanged(policy) }

                    // Reconcile sticky settings (maintenance_mode, etc.)
                    // from server desired_state. The server's heartbeat-
                    // guard middleware populates these fields. Failing to
                    // reconcile must never break the heartbeat — wrap.
                    val desired = body.desiredState
                    val desiredVersion = body.desiredStateVersion
                    if (desired != null && desiredVersion != null) {
                        try {
                            val applied = mdmRepository.reconcileDesiredState(desired, desiredVersion)
                            if (applied) {
                                AgentTelemetryHolder.event(
                                    "desired_state_applied",
                                    mapOf("version" to desiredVersion),
                                )
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to reconcile desired_state: ${e.message}", e)
                            AgentTelemetryHolder.event(
                                "desired_state_apply_failed",
                                mapOf("version" to desiredVersion, "error" to (e.message ?: "?")),
                            )
                        }
                    }
                }

                // On-site unlock events queued while the server was unreachable.
                try {
                    localUnlockManager.flushPendingEvents(state.token)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to flush local unlock events: ${e.message}")
                }

                Result.success()
            }

            "reauth" -> {
                // Server says our token is no good. Refresh and retry.
                // Do NOT touch local enrollment state.
                Log.w(TAG, "Heartbeat reauth: ${envelope.message}")
                AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "reauth"))
                mdmRepository.incrementConsecutiveAuthErrors()
                AgentTelemetryHolder.event("token_refresh_attempt")
                if (refreshToken()) {
                    AgentTelemetryHolder.event("token_refresh_result", mapOf("result" to "ok"))
                } else {
                    AgentTelemetryHolder.event("token_refresh_result", mapOf("result" to "fail"))
                }
                Result.retry()
            }

            "unenroll" -> {
                // Server says we are gone / blocked. Phase 1 invariant:
                // the agent NEVER wipes its own state on this signal — we
                // just retry. Phase 2b will add hardware-identity rebind
                // here; until then, the only thing that can destroy local
                // state is an explicit server-signed unenroll command
                // delivered via the custom command path.
                Log.w(TAG, "Heartbeat action=unenroll: ${envelope.message} — will retry, NOT wiping state")
                AgentTelemetryHolder.event(
                    "heartbeat_result",
                    mapOf("result" to "unenroll_hint", "message" to envelope.message),
                )
                Result.retry()
            }

            "retry" -> {
                Log.w(TAG, "Heartbeat action=retry: ${envelope.message}")
                AgentTelemetryHolder.event("heartbeat_result", mapOf("result" to "retry_hint"))
                Result.retry()
            }

            else -> {
                // Unknown action — be conservative and retry rather than
                // fail permanently. Surface it so we notice in Crashlytics.
                Log.w(TAG, "Heartbeat unknown action=${envelope.action}")
                AgentTelemetryHolder.event(
                    "heartbeat_result",
                    mapOf("result" to "unknown_action", "action" to envelope.action),
                )
                Result.retry()
            }
        }
    }

    private suspend fun refreshToken(): Boolean {
        val state = mdmRepository.getEnrollmentState()
        val refreshToken = state.refreshToken ?: return false

        return try {
            val response = mdmApi.refreshToken(RefreshTokenRequest(refreshToken))
            if (response.isSuccessful) {
                response.body()?.let { body ->
                    mdmRepository.updateToken(body.token, body.refreshToken)
                }
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Token refresh error: ${e.message}")
            false
        }
    }

    private suspend fun applyPolicyViaServiceIfChanged(policy: PolicyResponse) {
        val fingerprint = PolicyFingerprint.of(policy.version, policy.settings)
        if (!PolicyFingerprint.needsApply(fingerprint, mdmRepository.getAppliedPolicyFingerprint())) return
        Log.i(TAG, "Policy ${policy.id} v${policy.version} not applied yet, handing it to the service")
        AgentTelemetryHolder.event("policy_apply_requested", mapOf("version" to policy.version))
        val intent = android.content.Intent(applicationContext, com.openmdm.agent.service.MDMService::class.java).apply {
            action = com.openmdm.agent.service.MDMService.ACTION_APPLY_POLICY
            putExtra(com.openmdm.agent.service.MDMService.EXTRA_POLICY, com.google.gson.Gson().toJson(policy))
        }
        applicationContext.startService(intent)
    }

    private suspend fun processCommandViaService(command: CommandResponse, token: String) {
        // For commands received during heartbeat, delegate to MDMService
        // which handles command execution with proper context
        val intent = android.content.Intent(applicationContext, com.openmdm.agent.service.MDMService::class.java).apply {
            action = com.openmdm.agent.service.MDMService.ACTION_PROCESS_COMMAND
            putExtra(com.openmdm.agent.service.MDMService.EXTRA_COMMAND, com.google.gson.Gson().toJson(command))
        }
        applicationContext.startService(intent)
    }
}
