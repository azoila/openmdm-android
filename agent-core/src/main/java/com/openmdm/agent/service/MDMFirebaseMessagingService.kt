package com.openmdm.agent.service

import android.content.Intent
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.data.PushTokenRequest
import com.openmdm.agent.network.PinningOverride
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import com.openmdm.agent.worker.WorkScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Firebase Cloud Messaging service for receiving push commands
 */
@AndroidEntryPoint
class MDMFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "OpenMDM.FCMService"
    }

    @Inject
    lateinit var mdmApi: MDMApi

    @Inject
    lateinit var mdmRepository: MDMRepository

    @Inject
    lateinit var workScheduler: WorkScheduler

    @Inject
    lateinit var pinningOverride: PinningOverride

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)

        Log.i(TAG, "New FCM token received, scheduling registration via WorkManager")

        // Schedule push token registration with retry support via WorkManager
        workScheduler.schedulePushTokenRegistration(token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        // Handle data message
        remoteMessage.data.let { data ->
            val type = data["type"] ?: return@let
            val payload = data["payload"]
            val timestamp = data["timestamp"]

            when (type) {
                "sync" -> {
                    // Trigger immediate sync
                    startMDMService(MDMService.ACTION_SYNC_NOW)
                }
                "command" -> {
                    // Process command
                    payload?.let {
                        startMDMService(MDMService.ACTION_PROCESS_COMMAND, it)
                    }
                }
                PinningOverride.PUSH_TYPE -> {
                    // Signed order to relax/restore TLS pinning. Comes by FCM
                    // because a pinning lockout cuts the server path.
                    handlePinningOverride(data["order"], data["sig"])
                }
                "wipe" -> {
                    // Route through command processing (DeviceOwnerManager.wipeDevice is called there)
                    startMDMService(MDMService.ACTION_PROCESS_COMMAND,
                        """{"type":"wipe","payload":{}}""")
                }
                "lock" -> {
                    // Route through command processing (DeviceOwnerManager.lockDevice is called there)
                    startMDMService(MDMService.ACTION_PROCESS_COMMAND,
                        """{"type":"lock","payload":{}}""")
                }
                else -> {
                    // Unknown message type - trigger sync to get commands
                    startMDMService(MDMService.ACTION_SYNC_NOW)
                }
            }
        }

        // Handle notification message (if any)
        remoteMessage.notification?.let { notification ->
            // Show notification to user
        }
    }

    private fun handlePinningOverride(order: String?, signature: String?) {
        serviceScope.launch {
            val deviceId = try {
                mdmRepository.getEnrollmentState().deviceId
            } catch (e: Exception) {
                null
            }
            val outcome = pinningOverride.apply(order, signature, deviceId)
            Log.w(TAG, "Pinning override: $outcome")
            AgentTelemetryHolder.event(
                "tls_pinning_override",
                mapOf("outcome" to outcome.toString()),
            )
            if (outcome !is PinningOverride.Outcome.Rejected) {
                // Reconnect now with the new trust mode: heartbeat delivers
                // queued commands (e.g. the agent update that restores pins).
                startMDMService(MDMService.ACTION_SYNC_NOW)
            }
        }
    }

    private fun startMDMService(action: String, command: String? = null) {
        val intent = Intent(this, MDMService::class.java).apply {
            this.action = action
            command?.let { putExtra(MDMService.EXTRA_COMMAND, it) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
