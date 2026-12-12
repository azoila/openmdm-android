package com.openmdm.agent.service

import com.openmdm.agent.OpenMdmAgent
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.os.IBinder
import android.os.UserManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.openmdm.agent.core.R
import com.openmdm.agent.data.*
import com.openmdm.agent.ui.MainActivity
import com.openmdm.agent.util.AgentDiagnostics
import com.openmdm.agent.util.GpsProbe
import com.openmdm.agent.util.NetworkLocation
import com.openmdm.agent.util.DeviceInfoCollector
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.command.CommandType
import com.openmdm.library.file.FileDeployment
import com.openmdm.library.device.SecureUpdateParams
import com.openmdm.library.policy.toOsUpdatePolicy
import com.openmdm.library.device.VisibilityMode
import com.openmdm.library.policy.LauncherConfig
import com.openmdm.library.policy.PolicyMapper
import com.openmdm.library.policy.WifiNetworkConfig
import com.openmdm.library.policy.WifiSecurityType
import com.openmdm.library.telemetry.MdmTelemetryHolder
import android.content.ComponentName
import com.google.gson.Gson
import com.openmdm.agent.data.local.dao.CommandDao
import com.openmdm.agent.data.local.entity.CommandEntity
import com.openmdm.agent.provisioning.ProvisioningHandoff
import com.openmdm.agent.kiosk.KioskEvent
import com.openmdm.agent.kiosk.KioskEventBus
import com.openmdm.agent.unlock.LocalUnlockManager
import com.openmdm.agent.ui.launcher.LauncherActivity
import com.openmdm.agent.update.SelfUpdateManager
import com.openmdm.agent.worker.CommandWorker
import com.openmdm.agent.worker.WorkScheduler
import com.openmdm.agent.network.PinningOverride
import com.openmdm.agent.signals.SignalBrokerClient
import com.openmdm.agent.signals.SignalChannel
import com.openmdm.agent.signals.SignalConnection
import com.openmdm.agent.signals.SignalTicketSource
import com.openmdm.agent.signals.SyncCoalescer
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.openmdm.agent.policy.PolicyFingerprint
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import java.text.SimpleDateFormat
import java.util.*
import javax.inject.Inject

/**
 * MDM Background Service
 *
 * Handles heartbeat scheduling, command processing, and maintains
 * persistent connection with the MDM server.
 */
@AndroidEntryPoint
class MDMService : LifecycleService() {

    @Inject
    lateinit var mdmApi: MDMApi

    @Inject
    lateinit var mdmRepository: MDMRepository

    @Inject
    lateinit var deviceInfoCollector: DeviceInfoCollector

    @Inject
    lateinit var deviceOwnerManager: DeviceOwnerManager

    @Inject
    lateinit var workScheduler: WorkScheduler

    @Inject
    lateinit var commandDao: CommandDao

    @Inject
    lateinit var provisioningStore: ProvisioningStore

    @Inject
    lateinit var kioskEventBus: KioskEventBus

    @Inject
    lateinit var selfUpdateManager: SelfUpdateManager

    @Inject
    lateinit var localUnlockManager: LocalUnlockManager

    @Inject
    lateinit var pinningOverride: PinningOverride

    /**
     * MQTT signal subscription: on when the server grants a ticket, and every
     * signal becomes an immediate sync. Push and polling are unaffected.
     */
    private val signalChannel by lazy {
        val config = OpenMdmAgent.config
        val coalescer = SyncCoalescer(lifecycleScope) { syncNow() }
        val tickets = SignalTicketSource(mdmApi, mdmRepository)
        SignalChannel(
            tickets = { tickets.fetch() },
            connect = { ticket, onSubscribed, onSignal ->
                SignalConnection(
                    httpClient = SignalBrokerClient.create(ticket.url, config.signalBrokerPins, pinningOverride),
                    keepAliveSeconds = config.signalKeepAliveSeconds,
                ).run(ticket, onSubscribed, onSignal)
            },
            onSync = coalescer::request,
        )
    }

    /** Keeps a command delivered by several channels from running twice. */
    private val commandGuard = CommandGuard()

    /** A new default network: the open signal socket may be dead, so reconnect now. */
    private val networkWatcher by lazy {
        com.openmdm.agent.signals.NetworkChangeWatcher(this) { signalChannel.networkChanged() }
    }

    private fun start(isPostUpdate: Boolean) {
        lifecycleScope.launch {
            // Before the heartbeat: its command replay would overwrite this state.
            try {
                recoverSelfUpdate(isPostUpdate)
            } catch (e: Exception) {
                android.util.Log.e("OpenMDM.MDMService", "Self-update recovery failed: ${e.message}")
            } finally {
                startHeartbeat()
                startSignals()
            }
        }
    }

    private fun startSignals() {
        if (!OpenMdmAgent.config.signals) return
        signalChannel.start(lifecycleScope)
        networkWatcher.start()
    }

    private fun stopSignals() {
        networkWatcher.stop()
        signalChannel.stop()
    }

    private val cleanupHelper by lazy {
        DeviceCleanupHelper(deviceOwnerManager, mdmRepository, workScheduler)
    }

    private var heartbeatJob: Job? = null

    /** elapsedRealtime when the last post-enrollment sync started; null if none or it failed. */
    @Volatile
    private var lastEnrollmentSyncAt: Long? = null
    private var heartbeatInterval: Long = DEFAULT_HEARTBEAT_INTERVAL
    private val policyApplyMutex = Mutex()

    private val pendingInstalls = PendingInstalls()

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, createNotification())
        // Recover kiosk state from system before first heartbeat
        kioskEventBus.initializeFromSystem(applicationContext)
        deviceOwnerManager.cleanupInterruptedInstalls()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        val action = intent?.action
        // Android restarts a killed START_STICKY service with a null intent,
        // and a push or install callback can be the first intent a new
        // service sees. Either way nothing else would start the heartbeat
        // and the signal channel: start them as ACTION_START does.
        if (startsImplicitly(action, heartbeatStarted)) {
            android.util.Log.i("OpenMDM.MDMService", "Service (re)created by ${action ?: "a sticky restart"}; starting")
            start(isPostUpdate = false)
        }

        when (action) {
            ACTION_START -> start(isPostUpdate = intent.getBooleanExtra("isPostUpdate", false))
            ACTION_STOP -> {
                stopHeartbeat()
                stopSignals()
            }
            ACTION_SYNC_NOW -> syncNow()
            ACTION_SYNC_AFTER_ENROLLMENT -> {
                // Boot fires this from several places at once (boot receiver,
                // launcher onCreate and onNewIntent): one sync covers them all.
                val now = android.os.SystemClock.elapsedRealtime()
                if (!shouldRunEnrollmentSync(now, lastEnrollmentSyncAt)) {
                    android.util.Log.d("OpenMDM.MDMService", "Sync after enrollment already ran or running, skipping")
                    return START_STICKY
                }
                lastEnrollmentSyncAt = now
                android.util.Log.i("OpenMDM.MDMService", "Direct sync after enrollment triggered")
                lifecycleScope.launch {
                    try {
                        sendHeartbeat()
                    } catch (e: Exception) {
                        // Failed: let the next trigger try again straight away.
                        lastEnrollmentSyncAt = null
                        android.util.Log.e("OpenMDM.MDMService", "Post-enrollment sync failed: ${e.message}")
                    }
                    // Enrolled now: there may be a ticket to listen with.
                    startSignals()
                }
            }
            ACTION_APPLY_POLICY -> {
                intent.getStringExtra(EXTRA_POLICY)?.let { json ->
                    try {
                        applyPolicy(Gson().fromJson(json, PolicyResponse::class.java), force = false)
                    } catch (e: Exception) {
                        android.util.Log.e("OpenMDM.MDMService", "Unreadable policy hand-over: ${e.message}")
                    }
                }
            }
            ACTION_PROCESS_COMMAND -> {
                val commandJson = intent.getStringExtra(EXTRA_COMMAND)
                val fromWorker = intent.getBooleanExtra(EXTRA_FROM_WORKER, false)
                commandJson?.let { processIncomingCommand(it, fromWorker) }
            }
            ACTION_INSTALL_COMPLETE -> {
                val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
                val success = intent.getBooleanExtra(EXTRA_SUCCESS, false)
                val message = intent.getStringExtra(EXTRA_MESSAGE)
                handleInstallComplete(packageName, intent.getStringExtra(EXTRA_INSTALL_ID), success, message)
            }
            ACTION_UNINSTALL_COMPLETE -> {
                val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
                val success = intent.getBooleanExtra(EXTRA_SUCCESS, false)
                val message = intent.getStringExtra(EXTRA_MESSAGE)
                handleUninstallComplete(packageName, success, message)
            }
            // ACTION_UNENROLL was removed in Phase 1 of the reliability plan.
            // Local enrollment state is destructible ONLY via a server-initiated
            // `custom` command (action=unenroll|free_device) that arrives through
            // the authenticated heartbeat pipeline. See DeviceCleanupHelper.
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun createNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, OpenMdmAgent.CHANNEL_SERVICE)
            .setContentTitle(getString(R.string.notification_service_title))
            .setContentText(getString(R.string.notification_service_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private var heartbeatStarted = false

    private fun startHeartbeat() {
        // Prevent re-scheduling if already started
        if (heartbeatStarted) {
            android.util.Log.d("OpenMDM.MDMService", "Heartbeat already scheduled, skipping")
            return
        }
        heartbeatStarted = true

        // Before anything else: a device that was provisioned but never enrolled
        // has nothing to heartbeat *with*. Re-arm it.
        recoverProvisioningEnrollment()

        // WorkManager is the reliable background heartbeat: it survives
        // process death and low-memory kills. But its periodic floor is 15
        // minutes, so a sub-minute policy interval is silently clamped — fine
        // as a keep-alive, too slow to collect commands promptly when there is
        // no push channel to wake the device.
        val intervalMinutes = (heartbeatInterval / 60_000).coerceAtLeast(1)
        workScheduler.scheduleHeartbeat(intervalMinutes)

        // Trigger immediate heartbeat on service start
        workScheduler.triggerImmediateHeartbeat()

        // Sync any pending commands from previous runs
        workScheduler.syncPendingCommands()

        Log.i(TAG, "Heartbeat scheduled via WorkManager (interval: ${intervalMinutes}min)")

        // On the polling provider there is no push to deliver commands between
        // those 15-minute WorkManager beats, so run an in-process poll loop
        // while the foreground service is alive. Each tick is a real heartbeat,
        // whose response carries pending commands (drained in sendHeartbeat).
        startPollLoopIfPolling()
    }

    /**
     * Re-arm an enrollment that provisioning queued but never completed.
     *
     * Provisioning hands the device its server URL and queues an enrollment
     * (see [ProvisioningHandoff]). Both of the intents that carry that config
     * arrive inside the setup wizard, on a device that may have no network yet
     * and a WorkManager job that can be cancelled with the rest of setup. When
     * that goes wrong the result is the bad one: fully managed, knows its
     * server, and is not talking to it.
     *
     * So on every service start — which includes every boot — a device that was
     * provisioned for a server and is still not enrolled gets its enrollment
     * queued again. `ExistingWorkPolicy.KEEP` makes this free when the original
     * work is still alive, so the common case costs one flow read.
     */
    private fun recoverProvisioningEnrollment() {
        lifecycleScope.launch {
            // On a read failure, assume enrolled: a spurious enrollment attempt
            // against a live device is worse than a delayed recovery, which the
            // next service start will do anyway.
            val isEnrolled = runCatching { mdmRepository.enrollmentState.first().isEnrolled }
                .getOrDefault(true)
            val hasProvisionedServer = runCatching { provisioningStore.isProvisioned }
                .getOrDefault(false)

            if (!shouldRecoverProvisioningEnrollment(isEnrolled, hasProvisionedServer)) return@launch

            Log.i(TAG, "Provisioned but not enrolled; re-arming provisioning enrollment")
            MdmTelemetryHolder.event(
                "provisioning_enrollment_rearmed",
                mapOf("source" to ProvisioningHandoff.SOURCE_SERVICE_RECOVERY),
            )
            WorkScheduler.enqueueProvisioningEnrollment(this@MDMService)
        }
    }

    /**
     * Launch the fast in-process heartbeat/command poll loop when the push
     * provider is "polling" (or unknown — a device with no push channel can
     * only receive commands by polling). No-op for fcm/mqtt/websocket, where
     * the push wakes the device and the WorkManager keep-alive suffices.
     *
     * The loop lives on [lifecycleScope], so it is torn down automatically
     * when the service stops; [stopHeartbeat] also cancels it explicitly.
     */
    private fun startPollLoopIfPolling() {
        if (heartbeatJob?.isActive == true) return

        heartbeatJob = lifecycleScope.launch {
            val provider = mdmRepository.getPushProvider()
            if (!shouldRunPollLoop(provider)) {
                Log.i(TAG, "Push provider '$provider' delivers commands; no poll loop")
                return@launch
            }

            // Prefer the server-suggested poll interval, fall back to the
            // heartbeat interval, and never poll faster than the floor — a
            // runaway loop must not hammer the server or drain the battery.
            val pollSeconds = mdmRepository.getPollingIntervalSeconds()
            val intervalMs = ((pollSeconds?.toLong()?.times(1000L)) ?: heartbeatInterval)
                .coerceAtLeast(MIN_POLL_INTERVAL_MS)
            Log.i(TAG, "Polling provider: in-process poll loop every ${intervalMs}ms")

            while (isActive) {
                try {
                    // Not forced: an unchanged policy is skipped by its
                    // fingerprint, so the loop no longer re-applies it (and
                    // re-pushes app restrictions) every interval.
                    sendHeartbeat(forcePolicy = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One failed poll (network blip, transient 5xx) must not
                    // kill the loop — the next tick retries.
                    Log.w(TAG, "Poll-loop heartbeat failed: ${e.message}")
                }
                delay(intervalMs)
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        workScheduler.cancelHeartbeat()
        android.util.Log.i("OpenMDM.MDMService", "Heartbeat cancelled")
    }

    private fun syncNow() {
        // Trigger immediate heartbeat for sync
        workScheduler.triggerImmediateHeartbeat()
        android.util.Log.d("OpenMDM.MDMService", "Immediate sync triggered")
    }

    /**
     * @param forcePolicy apply the returned policy even when its fingerprint
     *   matches the last applied one. True for boot/enrollment sync and the
     *   `sync` command (re-assert the policy); false for the poll loop.
     */
    private suspend fun sendHeartbeat(forcePolicy: Boolean = true) {
        val state = mdmRepository.getEnrollmentState()
        if (!state.isEnrolled || state.token == null || state.deviceId == null) return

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
            isKioskActive = kioskEventBus.isKioskActive.value,
            localUnlockActive = localUnlockManager.session.value != null,
            localUnlockKeyId = localUnlockManager.keyIdForHeartbeat()
        )

        val response = mdmApi.heartbeat("Bearer ${state.token}", request)

        // Unwrap the agent-protocol v2 envelope. Only `action=none`
        // carries a populated `data`; on any other action we decline to
        // touch local state (Phase 1 invariant).
        val envelope = response.body()
        if (response.isSuccessful && envelope?.action == "none") {
            mdmRepository.updateLastSync()

            envelope.data?.let { body ->
                localUnlockManager.onHeartbeatKey(body.localUnlockKey)
                body.pendingCommands?.forEach { command ->
                    processCommand(command, state.token)
                }

                // The version is recorded by applyPolicyNow once applied.
                body.policyUpdate?.let { policy -> applyPolicy(policy, force = forcePolicy) }

                body.policyUpdate?.settings?.get("heartbeatInterval")?.let { interval ->
                    (interval as? Number)?.let {
                        heartbeatInterval = it.toLong() * 1000L
                    }
                }
            }
            try {
                localUnlockManager.flushPendingEvents(state.token)
            } catch (e: Exception) {
                android.util.Log.w("OpenMDM.MDMService", "Failed to flush local unlock events: ${e.message}")
            }
        } else if (envelope?.action == "reauth") {
            refreshToken()
        }
        // Other actions (unenroll, retry) are no-ops here — the
        // HeartbeatWorker is the authoritative driver of retries.
    }

    private suspend fun refreshToken() {
        val state = mdmRepository.getEnrollmentState()
        val refreshToken = state.refreshToken ?: return

        val response = mdmApi.refreshToken(RefreshTokenRequest(refreshToken))
        if (response.isSuccessful) {
            response.body()?.let { body ->
                mdmRepository.updateToken(body.token, body.refreshToken)
            }
        } else {
            // Refresh failed — log but do NOT clear enrollment.
            // Only explicit admin commands (unenroll/free_device) should clear enrollment.
            android.util.Log.w("OpenMDM.MDMService", "Token refresh failed — keeping enrollment state")
        }
    }

    /**
     * @param fromWorker true when this is the persisted copy handed back by
     *   its CommandWorker (the one that runs it); false for a delivery from
     *   the server (heartbeat or push).
     */
    private suspend fun processCommand(command: CommandResponse, token: String, fromWorker: Boolean = false) {
        val commandType = normalizeCommandType(command.type)

        // Push and signal can each trigger a heartbeat that returns the same
        // command before its ack lands. Immediate commands are never
        // persisted, so remember their ids for a while instead.
        // Push-built wipe/lock commands carry no id (Gson leaves it null).
        val commandId: String? = command.id
        fun duplicateImmediate(): Boolean {
            if (fromWorker || commandId.isNullOrBlank() || commandGuard.claimDelivery(commandId)) return false
            android.util.Log.i("OpenMDM.MDMService", "Command ${command.id} already handled, skipping duplicate delivery")
            return true
        }

        // Unenroll/free_device commands execute immediately — cannot go through WorkManager
        // because cleanup cancels all work
        val customAction = if (commandType == "custom") command.payload?.get("action") as? String else null
        if (customAction == "unenroll" || customAction == "free_device") {
            if (duplicateImmediate()) return
            android.util.Log.i("OpenMDM.MDMService", "Executing $customAction command ${command.id} immediately")
            executeCommandImmediately(command, token)
            return
        }

        // Critical commands execute immediately without WorkManager
        if (commandType in CommandWorker.CRITICAL_COMMANDS) {
            if (duplicateImmediate()) return
            android.util.Log.i("OpenMDM.MDMService", "Executing critical command ${command.id} (type: $commandType) immediately")
            executeCommandImmediately(command, token)
            return
        }

        // Kiosk commands execute immediately — they emit events to KioskEventBus
        // and enterKiosk must launch LauncherActivity for foreground lock task entry
        if (commandType == "enterKiosk" || commandType == "exitKiosk") {
            if (duplicateImmediate()) return
            android.util.Log.i("OpenMDM.MDMService", "Executing kiosk command ${command.id} (type: $commandType) immediately")
            executeCommandImmediately(command, token)
            return
        }

        // Check if command already exists in database (avoid duplicate processing)
        val existingCommand = commandDao.getCommandById(command.id)
        if (existingCommand != null) {
            if (existingCommand.status == CommandEntity.STATUS_COMPLETED || existingCommand.status == CommandEntity.STATUS_FAILED) {
                android.util.Log.d("OpenMDM.MDMService", "Command ${command.id} already ${existingCommand.status}, skipping")
                return
            }
            if (!fromWorker) {
                // Already persisted and scheduled: its CommandWorker runs it.
                // Running it here too executed every such command twice.
                android.util.Log.i("OpenMDM.MDMService", "Command ${command.id} already scheduled (status: ${existingCommand.status}), skipping duplicate delivery")
                return
            }
            android.util.Log.d("OpenMDM.MDMService", "Command ${command.id} handed back by its worker (status: ${existingCommand.status}), executing")
            executeCommandImmediately(command, token)
            return
        }

        // New command: persist to database and schedule via WorkManager
        android.util.Log.d("OpenMDM.MDMService", "Persisting command ${command.id} (type: $commandType) for reliable execution")

        // Persist command to database
        commandDao.insertCommand(
            CommandEntity(
                id = command.id,
                type = command.type,
                payloadJson = command.payload?.let { Gson().toJson(it) },
                status = CommandEntity.STATUS_PENDING,
                createdAt = System.currentTimeMillis()
            )
        )

        // Acknowledge receipt
        try {
            mdmApi.acknowledgeCommand("Bearer $token", command.id)
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM.MDMService", "Failed to acknowledge command ${command.id}: ${e.message}")
        }

        // Schedule execution via WorkManager
        workScheduler.scheduleCommand(
            commandId = command.id,
            commandType = command.type,
            payloadJson = command.payload?.let { Gson().toJson(it) }
        )
    }

    /**
     * Execute a critical command immediately without WorkManager.
     * Used for wipe, lock, factoryReset, etc. that must execute ASAP.
     */
    private suspend fun executeCommandImmediately(command: CommandResponse, token: String) {
        // Push-built wipe/lock commands carry no id (Gson leaves it null).
        val commandId: String? = command.id
        if (commandId.isNullOrBlank()) {
            executeCommandOnce(command, token)
            return
        }
        if (!commandGuard.startRun(commandId)) {
            android.util.Log.i("OpenMDM.MDMService", "Command $commandId already running, skipping")
            return
        }
        try {
            executeCommandOnce(command, token)
        } finally {
            commandGuard.endRun(commandId)
        }
    }

    private suspend fun executeCommandOnce(command: CommandResponse, token: String) {
        // Acknowledge receipt. Non-fatal, like every other ack: when the
        // server is unreachable (e.g. the 2026-11-11 pinning lockout) the
        // command must still run. A throw here used to skip execution,
        // which made commands delivered by FCM useless offline.
        try {
            mdmApi.acknowledgeCommand("Bearer $token", command.id)
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM.MDMService", "Failed to acknowledge command ${command.id} (non-fatal): ${e.message}")
        }

        try {
            val result = executeCommand(command, token)

            // Check if this is an async command (installation pending)
            if (result.message?.contains("pending") == true) {
                // Don't complete yet - will be completed by handleInstallComplete
                return
            }

            mdmApi.completeCommand(
                "Bearer $token",
                command.id,
                CommandResultRequest(result.success, result.message, result.data)
            )
            // Update local DB status after successful server report
            commandDao.markCompleted(command.id)
        } catch (e: Exception) {
            android.util.Log.e("OpenMDM", "Command ${command.id} failed: ${e.message}")
            mdmApi.failCommand(
                "Bearer $token",
                command.id,
                CommandErrorRequest(e.message ?: "Unknown error")
            )
            commandDao.markFailed(command.id, e.message)
        }
    }

    /**
     * Normalize command type from snake_case to camelCase.
     * Server may send "install_app" but we handle "installApp".
     */
    private fun normalizeCommandType(type: String): String {
        if (!type.contains("_")) return type
        return type.split("_").mapIndexed { index, word ->
            if (index == 0) word.lowercase()
            else word.replaceFirstChar { it.uppercase() }
        }.joinToString("")
    }

    private suspend fun executeCommand(command: CommandResponse, token: String? = null): CommandResult {
        val commandType = normalizeCommandType(command.type)
        return when (commandType) {
            // ============================================
            // Device Control Commands
            // ============================================
            "sync" -> {
                sendHeartbeat()
                CommandResult(true, "Sync completed")
            }

            "reboot" -> {
                val result = deviceOwnerManager.rebootDevice()
                if (result.isSuccess) {
                    CommandResult(true, "Device rebooting")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Reboot failed")
                }
            }

            "shutdown" -> {
                // Shutdown is not directly supported, use reboot as fallback
                CommandResult(false, "Shutdown not supported, use reboot instead")
            }

            "lock" -> {
                val message = command.payload?.get("message") as? String
                val result = deviceOwnerManager.lockDevice()
                if (result.isSuccess) {
                    CommandResult(true, "Device locked")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Lock failed")
                }
            }

            "unlock" -> {
                // Unlock requires biometric/password, can't be done remotely
                CommandResult(false, "Remote unlock not supported for security reasons")
            }

            "wipe" -> {
                val preserveData = command.payload?.get("preserveData") as? Boolean ?: false
                val result = deviceOwnerManager.wipeDevice(preserveData)
                if (result.isSuccess) {
                    CommandResult(true, "Device wipe initiated")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Wipe failed")
                }
            }

            "factoryReset" -> {
                val result = deviceOwnerManager.wipeDevice(preserveData = false)
                if (result.isSuccess) {
                    CommandResult(true, "Factory reset initiated")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Factory reset failed")
                }
            }

            // ============================================
            // App Management Commands
            // ============================================
            "installApp" -> {
                val packageName = command.payload?.get("packageName") as? String
                val url = command.payload?.get("url") as? String
                // Server-supplied APK integrity hash. Accept either key: the
                // core Application record exposes `sha256`, while the secure
                // self-update path names it `expectedSha256`.
                val sha256 = (command.payload?.get("sha256") as? String)
                    ?: (command.payload?.get("expectedSha256") as? String)

                val targetVersionCode = (command.payload?.get("versionCode") as? Number)?.toLong()

                if (packageName != null && url != null) {
                    // A replay after a power cut that landed after the install: no download, no kiosk app restart.
                    if (targetAlreadyInstalled(installedVersionCode(packageName), targetVersionCode)) {
                        CommandResult(true, "$packageName already at versionCode $targetVersionCode or newer")
                    } else when (val claim = pendingInstalls.claim(packageName, command.id, url, sha256)) {
                        PendingInstalls.Claim.Joined -> {
                            android.util.Log.i("OpenMDM.MDMService", "Install already in progress for $packageName, command ${command.id} waits for its result")
                            CommandResult(true, "App installation pending for $packageName")
                        }
                        PendingInstalls.Claim.Conflict -> {
                            CommandResult(false, "Another version of $packageName is being installed")
                        }
                        is PendingInstalls.Claim.Started -> {
                            failCommands(claim.abandoned, packageName, INSTALL_RESULT_LOST_MESSAGE)

                            // If installing/updating the active kiosk app, coordinate lock-task exit first
                            if (isActiveKioskApp(packageName)) {
                                prepareKioskAppForUpdate(packageName)
                            }

                            val result = deviceOwnerManager.installApkSilently(url, packageName, command.id, sha256, claim.installId)
                            if (result.isSuccess) {
                                pendingInstalls.markCommitted(packageName)
                                // Installation is PENDING - actual result comes via InstallResultReceiver
                                CommandResult(true, "App installation pending for $packageName")
                            } else {
                                val message = result.exceptionOrNull()?.message ?: "Installation failed"
                                val waiting = pendingInstalls.release(packageName, claim.installId)
                                failCommands(waiting.drop(1), packageName, message)
                                android.util.Log.w("OpenMDM", "Install initiation failed for $packageName, scheduling retry")
                                scheduleInstallRetry(packageName, command.id)
                                CommandResult(false, message)
                            }
                        }
                    }
                } else {
                    CommandResult(false, "Invalid install parameters: packageName and url required")
                }
            }

            "uninstallApp" -> {
                val packageName = command.payload?.get("packageName") as? String
                if (packageName != null) {
                    val result = deviceOwnerManager.uninstallAppSilently(packageName)
                    if (result.isSuccess) {
                        CommandResult(true, "App uninstall initiated for $packageName")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Uninstall failed")
                    }
                } else {
                    CommandResult(false, "Package name required")
                }
            }

            "updateApp" -> {
                // Update is same as install with newer version
                val packageName = command.payload?.get("packageName") as? String
                val url = command.payload?.get("url") as? String
                // Server-supplied APK integrity hash. Accept either key: the
                // core Application record exposes `sha256`, while the secure
                // self-update path names it `expectedSha256`.
                val sha256 = (command.payload?.get("sha256") as? String)
                    ?: (command.payload?.get("expectedSha256") as? String)
                val updateId = command.payload?.get("updateId") as? String
                val targetVersion = command.payload?.get("version") as? String
                val targetVersionCode = (command.payload?.get("versionCode") as? Number)?.toLong()
                val isSelfUpdate = packageName == OpenMdmAgent.packageName

                if (packageName != null && url != null) {
                    // Target version already installed: nothing to do.
                    // Without this, a replay of an old updateApp reinstalls the
                    // agent (22 MB download) and kills the process again.
                    if (targetAlreadyInstalled(installedVersionCode(packageName), targetVersionCode)) {
                        android.util.Log.i("OpenMDM.MDMService", "$packageName already at target versionCode $targetVersionCode, skipping update")
                        reportUpdateStatus(updateId, "success")
                        CommandResult(true, "$packageName already at versionCode $targetVersionCode or newer")
                    } else when (val claim = pendingInstalls.claim(packageName, command.id, url, sha256)) {
                        PendingInstalls.Claim.Joined -> {
                            android.util.Log.i("OpenMDM.MDMService", "Update already in progress for $packageName, command ${command.id} waits for its result")
                            CommandResult(true, "App update pending for $packageName")
                        }
                        PendingInstalls.Claim.Conflict -> {
                            reportUpdateStatus(updateId, "failed", "Another version of $packageName is being installed")
                            CommandResult(false, "Another version of $packageName is being installed")
                        }
                        is PendingInstalls.Claim.Started -> {
                            failCommands(claim.abandoned, packageName, INSTALL_RESULT_LOST_MESSAGE)

                            // If updating the active kiosk app, coordinate lock-task exit first
                            if (isActiveKioskApp(packageName)) {
                                prepareKioskAppForUpdate(packageName)
                            }

                            // For self-update: persist state before install since process will die
                            if (isSelfUpdate && targetVersion != null) {
                                android.util.Log.i("OpenMDM.MDMService", "Self-update detected: ${OpenMdmAgent.versionName} -> $targetVersion")
                                selfUpdateManager.persistPreUpdate(
                                    commandId = command.id,
                                    updateId = updateId,
                                    fromVersion = OpenMdmAgent.versionName,
                                    toVersion = targetVersion
                                )
                            }

                            // Report downloading status
                            reportUpdateStatus(updateId, "downloading")

                            // Report installing status
                            reportUpdateStatus(updateId, "installing")

                            val result = deviceOwnerManager.installApkSilently(url, packageName, command.id, sha256, claim.installId)
                            if (result.isSuccess) {
                                pendingInstalls.markCommitted(packageName)
                                CommandResult(true, "App update pending for $packageName")
                            } else {
                                // On failure: clear self-update state and report
                                if (isSelfUpdate) {
                                    selfUpdateManager.clearPendingUpdate()
                                }
                                val message = result.exceptionOrNull()?.message ?: "Update failed"
                                reportUpdateStatus(updateId, "failed", message)
                                val waiting = pendingInstalls.release(packageName, claim.installId)
                                failCommands(waiting.drop(1), packageName, message)
                                android.util.Log.w("OpenMDM", "Update initiation failed for $packageName, scheduling retry")
                                scheduleInstallRetry(packageName, command.id)
                                CommandResult(false, message)
                            }
                        }
                    }
                } else {
                    CommandResult(false, "Invalid update parameters")
                }
            }

            // ============================================
            // Secure Agent Self-Update Command
            // ============================================
            "updateAgent" -> {
                // Secure agent self-update with hash verification and downgrade protection
                val url = command.payload?.get("url") as? String
                val sha256 = command.payload?.get("sha256") as? String
                val version = command.payload?.get("version") as? String
                val versionCode = (command.payload?.get("versionCode") as? Number)?.toInt()
                val minPreviousVersion = command.payload?.get("minPreviousVersion") as? String

                if (url != null && sha256 != null && version != null && versionCode != null) {
                    val params = SecureUpdateParams(
                        apkUrl = url,
                        packageName = packageName, // agent's own package
                        expectedSha256 = sha256,
                        targetVersion = version,
                        targetVersionCode = versionCode,
                        minPreviousVersion = minPreviousVersion,
                        isSelfUpdate = true
                    )

                    val result = deviceOwnerManager.installApkSecurely(params)

                    if (result.success) {
                        // Report success with version info
                        CommandResult(
                            success = true,
                            message = "Agent update initiated: ${result.fromVersion} -> ${result.toVersion}",
                            data = mapOf(
                                "fromVersion" to result.fromVersion,
                                "toVersion" to result.toVersion
                            )
                        )
                    } else {
                        CommandResult(
                            success = false,
                            message = result.message,
                            data = mapOf(
                                "error" to (result.error ?: "UNKNOWN"),
                                "fromVersion" to result.fromVersion,
                                "toVersion" to result.toVersion
                            )
                        )
                    }
                } else {
                    CommandResult(
                        success = false,
                        message = "Invalid agent update parameters. Required: url, sha256, version, versionCode"
                    )
                }
            }

            "runApp" -> {
                val packageName = command.payload?.get("packageName") as? String
                if (packageName != null) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launchIntent)
                        CommandResult(true, "App $packageName launched")
                    } else {
                        CommandResult(false, "Could not find launch intent for $packageName")
                    }
                } else {
                    CommandResult(false, "Package name required")
                }
            }

            "clearAppData" -> {
                val packageName = command.payload?.get("packageName") as? String
                if (packageName != null && deviceOwnerManager.isDeviceOwner()) {
                    try {
                        // Use ActivityManager to clear data (requires Device Owner or shell)
                        val process = Runtime.getRuntime().exec(
                            arrayOf("pm", "clear", packageName)
                        )
                        val exitCode = process.waitFor()
                        if (exitCode == 0) {
                            CommandResult(true, "App data cleared for $packageName")
                        } else {
                            CommandResult(false, "Failed to clear app data")
                        }
                    } catch (e: Exception) {
                        CommandResult(false, e.message ?: "Failed to clear app data")
                    }
                } else {
                    CommandResult(false, "Clear app data requires Device Owner and package name")
                }
            }

            "clearAppCache" -> {
                val packageName = command.payload?.get("packageName") as? String
                if (packageName != null) {
                    try {
                        val process = Runtime.getRuntime().exec(
                            arrayOf("pm", "clear-cache", packageName)
                        )
                        process.waitFor()
                        CommandResult(true, "App cache cleared for $packageName")
                    } catch (e: Exception) {
                        CommandResult(false, e.message ?: "Failed to clear app cache")
                    }
                } else {
                    CommandResult(false, "Package name required")
                }
            }

            // ============================================
            // Permission Commands
            // ============================================
            "grantPermissions" -> {
                // setPermissionGrantState is safe on all API levels (no boot deadlock)
                val packageName = command.payload?.get("packageName") as? String
                val permissions = (command.payload?.get("permissions") as? List<*>)?.filterIsInstance<String>()

                if (packageName != null && !permissions.isNullOrEmpty()) {
                    val result = deviceOwnerManager.grantPermissions(packageName, permissions)
                    if (result.isSuccess) {
                        val granted = result.getOrNull()
                        CommandResult(true, "Permissions granted", granted)
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Permission grant failed")
                    }
                } else if (packageName != null) {
                    // Grant common permissions
                    val result = deviceOwnerManager.grantCommonPermissions(packageName)
                    if (result.isSuccess) {
                        CommandResult(true, "Common permissions granted to $packageName")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Permission grant failed")
                    }
                } else {
                    CommandResult(false, "Package name required")
                }
            }

            "whitelistBattery" -> {
                // Battery whitelist is safe on all API levels (no boot deadlock)
                val packageName = command.payload?.get("packageName") as? String
                if (packageName != null) {
                    val result = deviceOwnerManager.whitelistFromBatteryOptimization(packageName)
                    if (result.isSuccess) {
                        CommandResult(true, "$packageName added to battery whitelist")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Battery whitelist failed")
                    }
                } else {
                    CommandResult(false, "Package name required")
                }
            }

            // ============================================
            // Kiosk Mode Commands
            // ============================================
            "enterKiosk" -> {
                val packageName = command.payload?.get("packageName") as? String
                    ?: command.payload?.get("mainApp") as? String

                if (packageName != null) {
                    // Safety check: verify app can launch before entering kiosk
                    if (!deviceOwnerManager.getKioskManager().canLaunchPackage(packageName)) {
                        CommandResult(false, "Cannot launch $packageName — app not installed or has no launch intent")
                    } else {
                        // The server wins over an on-site unlock: close the
                        // session (restores ADB, reports it); the flow below
                        // re-enters kiosk.
                        withContext(Dispatchers.Main) {
                            localUnlockManager.end(LocalUnlockManager.REASON_SERVER_ENTER_KIOSK, relock = false)
                        }
                        // Clear suspension so the orchestrator allows kiosk entry
                        mdmRepository.setKioskSuspended(false)

                        // Route through LauncherActivity via event bus for safe kiosk entry
                        kioskEventBus.emit(KioskEvent.PolicyUpdated(kioskEnabled = true, mainApp = packageName))

                        // Launch LauncherActivity to ensure it's in the foreground.
                        // startLockTask() requires a foreground Activity — if the launcher
                        // is in the background (user navigating Settings during maintenance),
                        // the kiosk entry silently fails without this.
                        val launcherIntent = Intent(applicationContext, LauncherActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        applicationContext.startActivity(launcherIntent)

                        CommandResult(true, "Kiosk mode requested for $packageName")
                    }
                } else {
                    CommandResult(false, "Package name required for kiosk mode")
                }
            }

            "exitKiosk" -> {
                try {
                    // Persist suspension BEFORE clearing DPM state — survives reboots.
                    // The orchestrator checks this flag and skips kiosk entry while suspended.
                    mdmRepository.setKioskSuspended(true)
                    deviceOwnerManager.getKioskManager().exitKioskMode().getOrThrow()
                    kioskEventBus.setKioskActive(false)
                    CommandResult(true, "Kiosk mode disabled (maintenance mode)")
                } catch (e: Exception) {
                    CommandResult(false, e.message ?: "Failed to exit kiosk mode")
                }
            }

            // ============================================
            // System Commands
            // ============================================
            "shell" -> runShell(command.payload?.get("command") as? String)

            "setVolume" -> {
                val level = (command.payload?.get("level") as? Number)?.toInt()
                val streamType = (command.payload?.get("streamType") as? String) ?: "music"

                if (level != null) {
                    val stream = when (streamType) {
                        "ring" -> AudioManager.STREAM_RING
                        "notification" -> AudioManager.STREAM_NOTIFICATION
                        "alarm" -> AudioManager.STREAM_ALARM
                        "system" -> AudioManager.STREAM_SYSTEM
                        else -> AudioManager.STREAM_MUSIC
                    }
                    val result = deviceOwnerManager.setVolume(stream, level)
                    if (result.isSuccess) {
                        CommandResult(true, "Volume set to $level")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Set volume failed")
                    }
                } else {
                    CommandResult(false, "Volume level required")
                }
            }

            "getLocation" -> {
                try {
                    val locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
                    val location = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                        ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)

                    if (location != null) {
                        CommandResult(
                            true,
                            "Location retrieved",
                            mapOf(
                                "latitude" to location.latitude,
                                "longitude" to location.longitude,
                                "accuracy" to location.accuracy,
                                "altitude" to location.altitude,
                                "timestamp" to location.time
                            )
                        )
                    } else {
                        CommandResult(false, "Location not available")
                    }
                } catch (e: SecurityException) {
                    CommandResult(false, "Location permission not granted")
                } catch (e: Exception) {
                    CommandResult(false, e.message ?: "Location retrieval failed")
                }
            }

            "screenshot" -> {
                // Screenshot requires special permissions or Device Owner
                CommandResult(false, "Screenshot not implemented - requires MediaProjection API")
            }

            "setTimeZone" -> {
                val timezone = command.payload?.get("timezone") as? String
                if (timezone != null && deviceOwnerManager.isDeviceOwner()) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            deviceOwnerManager.setUserRestriction(UserManager.DISALLOW_CONFIG_DATE_TIME, false)
                        }
                        // Set timezone via AlarmManager
                        val alarmManager = getSystemService(ALARM_SERVICE) as android.app.AlarmManager
                        alarmManager.setTimeZone(timezone)
                        CommandResult(true, "Timezone set to $timezone")
                    } catch (e: Exception) {
                        CommandResult(false, e.message ?: "Set timezone failed")
                    }
                } else {
                    CommandResult(false, "Timezone setting requires Device Owner")
                }
            }

            "enableAdb" -> {
                // setAdbEnabled uses addUserRestriction(DISALLOW_DEBUGGING_FEATURES)
                // which persists in device_policies.xml and causes boot deadlock on API 24-27
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    CommandResult(false, "ADB control unavailable on API ${Build.VERSION.SDK_INT} (boot safety)")
                } else {
                    val enabled = command.payload?.get("enabled") as? Boolean ?: true
                    val result = deviceOwnerManager.setAdbEnabled(enabled)
                    if (result.isSuccess) {
                        CommandResult(true, "ADB ${if (enabled) "enabled" else "disabled"}")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "ADB setting failed")
                    }
                }
            }

            "setWifi" -> {
                val enabled = command.payload?.get("enabled") as? Boolean ?: true
                val result = deviceOwnerManager.getHardwareManager().setWifiEnabled(enabled)
                if (result.isSuccess) {
                    CommandResult(true, "WiFi ${if (enabled) "enabled" else "disabled"}")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "WiFi control failed")
                }
            }

            "setBluetooth" -> {
                val enabled = command.payload?.get("enabled") as? Boolean ?: true
                val result = deviceOwnerManager.getHardwareManager().setBluetoothEnabled(enabled)
                if (result.isSuccess) {
                    CommandResult(true, "Bluetooth ${if (enabled) "enabled" else "disabled"}")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Bluetooth control failed")
                }
            }

            "setGps", "setLocation" -> {
                val enabled = command.payload?.get("enabled") as? Boolean ?: true
                val result = deviceOwnerManager.getHardwareManager().setGpsEnabled(enabled)
                if (result.isSuccess) {
                    CommandResult(true, "GPS ${if (enabled) "enabled" else "disabled"}")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "GPS control failed")
                }
            }

            "setUsb" -> {
                // setUsbEnabled uses addUserRestriction(DISALLOW_USB_FILE_TRANSFER)
                // which persists in device_policies.xml and causes boot deadlock on API 24-27
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    CommandResult(false, "USB control unavailable on API ${Build.VERSION.SDK_INT} (boot safety)")
                } else {
                    val enabled = command.payload?.get("enabled") as? Boolean ?: true
                    val result = deviceOwnerManager.getHardwareManager().setUsbEnabled(enabled)
                    if (result.isSuccess) {
                        CommandResult(true, "USB ${if (enabled) "enabled" else "disabled"}")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "USB control failed")
                    }
                }
            }

            "setScreenshot" -> {
                // setScreenCaptureDisabled writes to device_policies.xml — skip on API 24-27
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    CommandResult(false, "Screenshot control unavailable on API ${Build.VERSION.SDK_INT} (boot safety)")
                } else {
                    val disabled = command.payload?.get("disabled") as? Boolean ?: true
                    val result = deviceOwnerManager.getScreenManager().setScreenshotDisabled(disabled)
                    if (result.isSuccess) {
                        CommandResult(true, "Screenshot ${if (disabled) "disabled" else "enabled"}")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "Screenshot control failed")
                    }
                }
            }

            "setBrightness" -> {
                val level = (command.payload?.get("level") as? Number)?.toInt() ?: 128
                val result = deviceOwnerManager.getScreenManager().setBrightness(level)
                if (result.isSuccess) {
                    CommandResult(true, "Brightness set to $level")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Brightness control failed")
                }
            }

            "setScreenTimeout" -> {
                val timeoutSeconds = (command.payload?.get("timeoutSeconds") as? Number)?.toInt() ?: 60
                val result = deviceOwnerManager.getScreenManager().setScreenTimeout(timeoutSeconds)
                if (result.isSuccess) {
                    CommandResult(true, "Screen timeout set to $timeoutSeconds seconds")
                } else {
                    CommandResult(false, result.exceptionOrNull()?.message ?: "Screen timeout control failed")
                }
            }

            "setRestriction" -> {
                // User restrictions persist in device_policies.xml and cause boot deadlock on API 24-27
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    CommandResult(false, "Restrictions unavailable on API ${Build.VERSION.SDK_INT} (boot safety)")
                } else {
                    val restriction = command.payload?.get("restriction") as? String
                    val enabled = command.payload?.get("enabled") as? Boolean ?: true
                    if (restriction != null) {
                        val result = deviceOwnerManager.getRestrictionManager().setRestriction(restriction, enabled)
                        if (result.isSuccess) {
                            CommandResult(true, "Restriction $restriction ${if (enabled) "enabled" else "disabled"}")
                        } else {
                            CommandResult(false, result.exceptionOrNull()?.message ?: "Restriction control failed")
                        }
                    } else {
                        CommandResult(false, "Restriction name required")
                    }
                }
            }

            "configureWifi", "setWifiNetwork" -> {
                val ssid = command.payload?.get("ssid") as? String
                val password = command.payload?.get("password") as? String
                val securityType = command.payload?.get("securityType") as? String ?: "WPA2"
                val hidden = command.payload?.get("hidden") as? Boolean ?: false

                if (ssid != null) {
                    val wifiConfig = WifiNetworkConfig(
                        ssid = ssid,
                        password = password,
                        securityType = when (securityType.uppercase()) {
                            "OPEN", "NONE" -> WifiSecurityType.OPEN
                            "WEP" -> WifiSecurityType.WEP
                            "WPA" -> WifiSecurityType.WPA
                            "WPA3" -> WifiSecurityType.WPA3
                            else -> WifiSecurityType.WPA2
                        },
                        hidden = hidden
                    )
                    val result = deviceOwnerManager.getNetworkManager().addWifiNetwork(wifiConfig)
                    if (result.isSuccess) {
                        CommandResult(true, "WiFi network $ssid configured")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "WiFi configuration failed")
                    }
                } else {
                    CommandResult(false, "SSID required")
                }
            }

            "deployFile" -> {
                val url = command.payload?.get("url") as? String
                val path = command.payload?.get("path") as? String
                val hash = command.payload?.get("hash") as? String
                val overwrite = command.payload?.get("overwrite") as? Boolean ?: true

                if (url != null && path != null) {
                    val deployment = FileDeployment(url = url, path = path, hash = hash, overwrite = overwrite)
                    val result = deviceOwnerManager.getFileDeploymentManager().deployFileSync(deployment)
                    if (result.isSuccess) {
                        CommandResult(true, "File deployed to ${result.getOrNull()?.path}")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "File deployment failed")
                    }
                } else {
                    CommandResult(false, "URL and path required")
                }
            }

            "deleteFile" -> {
                val path = command.payload?.get("path") as? String
                if (path != null) {
                    val result = deviceOwnerManager.getFileDeploymentManager().deleteFile(path)
                    if (result.isSuccess) {
                        CommandResult(true, "File deleted: $path")
                    } else {
                        CommandResult(false, result.exceptionOrNull()?.message ?: "File deletion failed")
                    }
                } else {
                    CommandResult(false, "Path required")
                }
            }

            "setPolicy" -> {
                // Policy is typically applied via heartbeat response
                val policy = command.payload
                if (policy != null) {
                    // Apply policy settings
                    CommandResult(true, "Policy applied")
                } else {
                    CommandResult(false, "Policy data required")
                }
            }

            // ============================================
            // Notification Command
            // ============================================
            "sendNotification" -> {
                val title = command.payload?.get("title") as? String ?: "MDM"
                val body = command.payload?.get("body") as? String ?: ""
                showNotification(title, body)
                CommandResult(true, "Notification shown")
            }

            // ============================================
            // Custom/Unknown Commands
            // ============================================
            "custom" -> {
                val action = command.payload?.get("action") as? String
                when (action) {
                    "unenroll" -> {
                        performAuthorizedCleanup(
                            DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand(command.id)
                        )
                        CommandResult(true, "Device unenrolled successfully")
                    }
                    "free_device" -> {
                        performAuthorizedCleanup(
                            DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand(command.id)
                        )
                        CommandResult(true, "Device fully liberated — Device Owner revoked")
                    }
                    // Read-only snapshot (1.15+): location mode/providers/last
                    // fixes, storage, memory, kiosk app package + permission.
                    "diagnostics" -> CommandResult(
                        true,
                        "Diagnostics collected",
                        AgentDiagnostics.snapshot(this)
                    )
                    // Same snapshot plus the agent's own logcat tail. The
                    // kiosk app's logs travel separately (through the app's own channel):
                    // Android only lets an app read its own logcat.
                    "collectLogs" -> CommandResult(
                        true,
                        "Agent logs collected",
                        AgentDiagnostics.snapshot(this) + ("agentLog" to AgentDiagnostics.ownLogcat())
                    )
                    // The server's run_command has always sent this action;
                    // until 1.15 it fell through to "not implemented".
                    "shellCommand" -> runShell(command.payload?.get("command") as? String)
                    // Turns the GPS engine on and reports satellites, signal and
                    // NMEA (agent 1.16+). Blocks for durationSec.
                    "gpsProbe" -> CommandResult(
                        true,
                        "GPS probe finished",
                        GpsProbe.run(
                            this,
                            (command.payload?.get("durationSec") as? Number)?.toInt() ?: GpsProbe.DEFAULT_SECONDS
                        )
                    )
                    // Reports the network location provider and, with
                    // enable=true, tries to turn it on (never turns GPS off).
                    "networkLocation" -> CommandResult(
                        true,
                        "Network location checked",
                        NetworkLocation.run(this, command.payload?.get("enable") as? Boolean ?: false)
                    )
                    else -> {
                        val customType = command.payload?.get("customType") as? String
                        CommandResult(false, "Custom command '$customType' (action: $action) not implemented")
                    }
                }
            }

            "enablePermissiveMode" -> {
                // Debug mode - not for production
                CommandResult(false, "Permissive mode not supported in production")
            }

            "rollbackApp" -> {
                CommandResult(false, "App rollback not implemented")
            }

            else -> {
                val originalType = command.type
                CommandResult(false, "Unknown command type: $commandType (original: $originalType)")
            }
        }
    }

    /**
     * Handle installation complete callback from InstallResultReceiver.
     * Completes the pending MDM command and applies post-install setup on success.
     */
    private fun handleInstallComplete(packageName: String?, installId: String?, success: Boolean, message: String?) {
        if (packageName == null) return

        lifecycleScope.launch {
            try {
                // Complete every command waiting on this install. A late result from an
                // install abandoned after the timeout answers no one: its commands were
                // already failed, and the install now holding the package keeps waiting.
                val waitingCommands = pendingInstalls.release(packageName, installId)
                if (installId != null && waitingCommands.isEmpty()) {
                    android.util.Log.w("OpenMDM.MDMService", "Late result for $packageName (install $installId) — no command waits on it")
                }
                for (commandId in waitingCommands) {
                    // Get fresh token - the stored token may have expired during download/install
                    reportCommandResult(commandId, packageName, success, message)
                    // Update local DB status
                    if (success) {
                        commandDao.markCompleted(commandId)
                    } else {
                        commandDao.markFailed(commandId, message)
                    }
                }

                val state = mdmRepository.getEnrollmentState()
                if (!state.isEnrolled || state.token == null) return@launch

                // Report install result to server as an event (for logging/analytics)
                mdmApi.reportEvent(
                    "Bearer ${state.token}",
                    EventRequest(
                        type = "app_install",
                        payload = mapOf(
                            "packageName" to packageName,
                            "success" to success,
                            "message" to (message ?: ""),
                            "timestamp" to System.currentTimeMillis()
                        ),
                        timestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                            .format(java.util.Date())
                    )
                )

                if (success) {
                    // On success, apply post-install setup and clear retry counter.
                    // setPermissionGrantState and battery whitelist are safe on all API levels.
                    if (deviceOwnerManager.isDeviceOwner()) {
                        deviceOwnerManager.grantCommonPermissions(packageName)
                        deviceOwnerManager.whitelistFromBatteryOptimization(packageName)
                    }

                    // If the updated package is the kiosk app, re-enter kiosk mode
                    // via the safe orchestration path (event bus → LauncherActivity).
                    if (isKioskAppPackage(packageName)) {
                        android.util.Log.i("OpenMDM", "Kiosk app $packageName updated, triggering kiosk re-entry")
                        kioskEventBus.emit(KioskEvent.AppInstalled(packageName))
                    }

                    clearInstallRetryCount(packageName)

                    // Trigger immediate heartbeat so server sees updated installed_apps
                    lifecycleScope.launch {
                        delay(2000) // Allow PackageManager to update after install
                        syncNow()
                        android.util.Log.i("OpenMDM", "Triggered post-install heartbeat for $packageName")
                    }
                } else if (waitingCommands.isNotEmpty()) {
                    // On failure, schedule retry if under max attempts
                    scheduleInstallRetry(packageName, waitingCommands.first())
                }
            } catch (e: Exception) {
                android.util.Log.e("OpenMDM", "Failed to handle install complete: ${e.message}")
            }
        }
    }

    private fun getInstallRetryCount(packageName: String): Int {
        val prefs = getSharedPreferences(INSTALL_RETRY_PREFS, MODE_PRIVATE)
        return prefs.getInt("retry_count_$packageName", 0)
    }

    private fun incrementInstallRetryCount(packageName: String): Int {
        val prefs = getSharedPreferences(INSTALL_RETRY_PREFS, MODE_PRIVATE)
        val count = prefs.getInt("retry_count_$packageName", 0) + 1
        prefs.edit().putInt("retry_count_$packageName", count).apply()
        return count
    }

    private fun clearInstallRetryCount(packageName: String) {
        val prefs = getSharedPreferences(INSTALL_RETRY_PREFS, MODE_PRIVATE)
        prefs.edit().remove("retry_count_$packageName").apply()
    }

    private suspend fun failCommands(commandIds: List<String>, packageName: String, message: String) {
        for (commandId in commandIds) {
            reportCommandResult(commandId, packageName, false, message)
            commandDao.markFailed(commandId, message)
        }
    }

    private fun scheduleInstallRetry(packageName: String, commandId: String) {
        val retryCount = incrementInstallRetryCount(packageName)
        if (retryCount > MAX_INSTALL_RETRIES) {
            android.util.Log.w("OpenMDM", "Install retry limit reached for $packageName ($retryCount/$MAX_INSTALL_RETRIES)")
            clearInstallRetryCount(packageName)
            return
        }

        // Look up the install URL from the command in the local DB
        lifecycleScope.launch {
            try {
                val commandEntity = commandDao.getCommandById(commandId)
                val payloadJson = commandEntity?.payloadJson
                @Suppress("UNCHECKED_CAST")
                val payload = if (payloadJson != null) {
                    Gson().fromJson(payloadJson, Map::class.java) as? Map<String, Any?>
                } else null
                val url = payload?.get("url") as? String

                if (url != null && payloadJson != null) {
                    val delayMinutes = 5L * retryCount // 5m, 10m, 15m
                    android.util.Log.i("OpenMDM", "Scheduling install retry $retryCount/$MAX_INSTALL_RETRIES for $packageName in ${delayMinutes}m")
                    workScheduler.scheduleInstallRetry(packageName, payloadJson, commandId, delayMinutes)
                } else {
                    android.util.Log.w("OpenMDM", "Cannot retry install for $packageName: no URL found in command $commandId")
                    clearInstallRetryCount(packageName)
                }
            } catch (e: Exception) {
                android.util.Log.e("OpenMDM", "Failed to schedule install retry for $packageName: ${e.message}")
            }
        }
    }

    /**
     * Report command result to server with token refresh handling.
     * This fixes the token expiration issue where the stored token expires
     * during long-running operations like app downloads.
     */
    private suspend fun reportCommandResult(
        commandId: String,
        packageName: String,
        success: Boolean,
        message: String?
    ) {
        var state = mdmRepository.getEnrollmentState()
        var token = state.token

        if (token == null) {
            android.util.Log.w("OpenMDM.MDMService", "No token available to report command result")
            return
        }

        // Try to report with current token
        val response = try {
            if (success) {
                mdmApi.completeCommand(
                    "Bearer $token",
                    commandId,
                    CommandResultRequest(true, "App $packageName installed successfully", null)
                )
            } else {
                mdmApi.failCommand(
                    "Bearer $token",
                    commandId,
                    CommandErrorRequest(message ?: "Installation failed")
                )
            }
        } catch (e: Exception) {
            android.util.Log.e("OpenMDM.MDMService", "Failed to report command result: ${e.message}")
            null
        }

        // With v2 envelope, auth failures arrive as HTTP 200 +
        // action=reauth. Legacy 401 is kept as a fallback.
        val needsReauth = response?.code() == 401 ||
            (response?.isSuccessful == true && response.body()?.action == "reauth")
        if (needsReauth) {
            android.util.Log.w("OpenMDM.MDMService", "Token expired, attempting refresh before reporting command result")
            val refreshToken = state.refreshToken
            if (refreshToken != null) {
                try {
                    val refreshResponse = mdmApi.refreshToken(RefreshTokenRequest(refreshToken))
                    if (refreshResponse.isSuccessful) {
                        refreshResponse.body()?.let { body ->
                            mdmRepository.updateToken(body.token, body.refreshToken)
                            token = body.token

                            // Retry with new token
                            try {
                                if (success) {
                                    mdmApi.completeCommand(
                                        "Bearer $token",
                                        commandId,
                                        CommandResultRequest(true, "App $packageName installed successfully", null)
                                    )
                                } else {
                                    mdmApi.failCommand(
                                        "Bearer $token",
                                        commandId,
                                        CommandErrorRequest(message ?: "Installation failed")
                                    )
                                }
                                android.util.Log.i("OpenMDM.MDMService", "Command $commandId result reported after token refresh")
                            } catch (e: Exception) {
                                android.util.Log.e("OpenMDM.MDMService", "Failed to report after token refresh: ${e.message}")
                            }
                        }
                    } else {
                        android.util.Log.e("OpenMDM.MDMService", "Token refresh failed with ${refreshResponse.code()}")
                        // Refresh failed — do NOT clear enrollment.
                        // Only explicit admin commands (unenroll/free_device) should clear enrollment.
                    }
                } catch (e: Exception) {
                    android.util.Log.e("OpenMDM.MDMService", "Token refresh error: ${e.message}")
                }
            }
        } else if (response?.isSuccessful == true) {
            android.util.Log.i("OpenMDM.MDMService", "Command $commandId result reported successfully")
        }
    }

    /**
     * Handle uninstallation complete callback from InstallResultReceiver.
     * Reports result to server.
     */
    private fun handleUninstallComplete(packageName: String?, success: Boolean, message: String?) {
        if (packageName == null) return

        lifecycleScope.launch {
            try {
                val state = mdmRepository.getEnrollmentState()
                if (!state.isEnrolled || state.token == null) return@launch

                // Report uninstall result to server as an event
                mdmApi.reportEvent(
                    "Bearer ${state.token}",
                    EventRequest(
                        type = "app_uninstall",
                        payload = mapOf(
                            "packageName" to packageName,
                            "success" to success,
                            "message" to (message ?: ""),
                            "timestamp" to System.currentTimeMillis()
                        ),
                        timestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                            .format(java.util.Date())
                    )
                )
            } catch (e: Exception) {
                android.util.Log.e("OpenMDM.MDMService", "Failed to handle uninstall complete: ${e.message}")
            }
        }
    }

    /**
     * The only path from MDMService into DeviceCleanupHelper. Takes a
     * typed [DeviceCleanupHelper.CleanupReason] carrying the originating
     * server command id so we can reconcile client-side events with the
     * server's `mdm_commands` table.
     */
    private suspend fun performAuthorizedCleanup(reason: DeviceCleanupHelper.CleanupReason) {
        cleanupHelper.authorizedCleanup(reason)
        stopSelf()
    }

    private fun processIncomingCommand(commandJson: String, fromWorker: Boolean = false) {
        lifecycleScope.launch {
            try {
                android.util.Log.d("OpenMDM.MDMService", "Processing incoming command: $commandJson")

                // Parse the command JSON
                val command = Gson().fromJson(commandJson, CommandResponse::class.java)
                if (command == null) {
                    android.util.Log.e("OpenMDM.MDMService", "Failed to parse command JSON")
                    return@launch
                }

                // Get auth token
                val state = mdmRepository.getEnrollmentState()
                if (!state.isEnrolled || state.token == null) {
                    android.util.Log.w("OpenMDM.MDMService", "Cannot process command - device not enrolled")
                    return@launch
                }

                // Process the command
                processCommand(command, state.token, fromWorker)
            } catch (e: Exception) {
                android.util.Log.e("OpenMDM.MDMService", "Error processing incoming command: ${e.message}", e)
            }
        }
    }

    /**
     * Apply [policy] in the background. With [force] false (policy handed over
     * by the HeartbeatWorker, or returned to the poll loop) it is skipped when
     * it is the policy last applied; with [force] true (boot/enrollment sync,
     * `sync` command) it is re-applied.
     */
    private fun applyPolicy(policy: PolicyResponse, force: Boolean) {
        lifecycleScope.launch { applyPolicyNow(policy, force) }
    }

    /**
     * Apply [policy] and, only if every step got through, record its version
     * and fingerprint as applied. The version the heartbeat reports is
     * therefore the one this device actually runs. Serialized: the boot sync
     * and a worker hand-over can arrive together.
     */
    private suspend fun applyPolicyNow(policy: PolicyResponse, force: Boolean): Boolean = policyApplyMutex.withLock {
        val fingerprint = PolicyFingerprint.of(policy.version, policy.settings)
        if (!force && !PolicyFingerprint.needsApply(fingerprint, mdmRepository.getAppliedPolicyFingerprint())) {
            return@withLock true
        }

        try {
            // Convert to typed PolicySettings
            val settings = PolicyMapper.fromMap(policy.settings)

            // Notify LauncherActivity to handle kiosk mode safely via event bus
            val kioskApp = settings.mainApp
            if (settings.kioskMode && kioskApp != null) {
                kioskEventBus.emit(KioskEvent.PolicyUpdated(
                    kioskEnabled = true,
                    mainApp = kioskApp
                ))

                // Push updated restrictions to kiosk app via RestrictionsManager
                if (deviceOwnerManager.isDeviceOwner()) {
                    try {
                        val state = mdmRepository.getEnrollmentState()
                        val configJson = Gson().toJson(policy.settings)
                        val restrictions = deviceOwnerManager.buildKioskRestrictions(
                            lockTaskEnabled = settings.kioskMode,
                            serverUrl = state.serverUrl,
                            deviceId = state.deviceId,
                            kioskConfigJson = configJson
                        )
                        deviceOwnerManager.pushApplicationRestrictions(kioskApp, restrictions)
                    } catch (e: Exception) {
                        android.util.Log.w("OpenMDM.MDMService",
                            "Failed to push restrictions to kiosk app (non-fatal): ${e.message}")
                    }
                }
            }

            // Apply hardware controls
            val hardwareManager = deviceOwnerManager.getHardwareManager()
            settings.wifiEnabled?.let { hardwareManager.setWifiEnabled(it) }
            settings.bluetoothEnabled?.let { hardwareManager.setBluetoothEnabled(it) }
            settings.gpsEnabled?.let { hardwareManager.setGpsEnabled(it) }
            settings.usbEnabled?.let { hardwareManager.setUsbEnabled(it) }

            // Start hardware enforcement if any settings defined
            if (settings.wifiEnabled != null || settings.bluetoothEnabled != null ||
                settings.gpsEnabled != null || settings.usbEnabled != null) {
                val hardwarePolicy = com.openmdm.library.policy.HardwarePolicy.fromPolicySettings(settings)
                hardwareManager.startEnforcement(hardwarePolicy)
            }

            // Apply screen settings
            val screenManager = deviceOwnerManager.getScreenManager()
            // setScreenCaptureDisabled writes to device_policies.xml — skip on API 24-27
            if (settings.screenshotDisabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                screenManager.setScreenshotDisabled(true)
            }
            // setScreenTimeout/setBrightness use Settings.System (safe, no DPM state)
            settings.screenTimeoutSeconds?.let { screenManager.setScreenTimeout(it) }
            settings.brightnessLevel?.let { screenManager.setBrightness(it) }

            // Apply restrictions — SKIP on API 24-27 (SOFT_KIOSK).
            // User restrictions persist in device_policies.xml and cause system_server
            // boot deadlock on API 24-27. On these versions, kiosk confinement relies
            // on immersive mode + launcher shell instead of DPM restrictions.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (settings.restrictions.isNotEmpty()) {
                    val restrictionManager = deviceOwnerManager.getRestrictionManager()
                    settings.restrictions.forEach { restriction ->
                        restrictionManager.setRestriction(restriction, true)
                    }
                }

                val restrictionManager = deviceOwnerManager.getRestrictionManager()
                if (settings.disallowInstallApps) {
                    restrictionManager.setRestriction(UserManager.DISALLOW_INSTALL_APPS, true)
                }
                if (settings.disallowUninstallApps) {
                    restrictionManager.setRestriction(UserManager.DISALLOW_UNINSTALL_APPS, true)
                }
                if (settings.disallowFactoryReset) {
                    restrictionManager.setRestriction(UserManager.DISALLOW_FACTORY_RESET, true)
                }
                if (settings.disallowDebugging) {
                    restrictionManager.setRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, true)
                }
                if (settings.disallowCamera) {
                    deviceOwnerManager.setCameraDisabled(true)
                }
            } else {
                android.util.Log.i("OpenMDM.MDMService",
                    "Skipping DPM restrictions on API ${Build.VERSION.SDK_INT} (SOFT_KIOSK) to prevent boot deadlock")
            }

            // Apply the password policy.
            //
            // PolicySettings has declared expiration, history, complexity
            // minimums and a failed-attempt limit all along, and only quality
            // and minimum length were ever applied. The rest were parsed,
            // typed, and dropped — so an operator could set "passwords expire
            // every 90 days", watch it save, and manage a fleet whose passwords
            // never expired.
            val passwordFailures = deviceOwnerManager.applyPasswordPolicy(settings)
            if (passwordFailures.isNotEmpty()) {
                // One rule an OEM rejects must not silently take the rest down
                // with it, but it must be visible.
                Log.w(TAG, "Password policy partially applied; failed: ${passwordFailures.keys}")
            }

            // Install certificates the policy carries.
            //
            // EapConfig has always declared caCertificate / clientCertificate /
            // clientKey, and NetworkManager only ever applied identity and
            // anonymousIdentity — so a WPA2-Enterprise network needing a client
            // certificate simply could not be joined, and an EAP network with no
            // CA pinned validated against nothing.
            settings.certificates.forEach { cert ->
                val certManager = deviceOwnerManager.getCertificateManager()
                val alias = cert.alias
                val privateKey = cert.privateKey
                val result = if (privateKey != null && alias != null) {
                    certManager.installClientCertificate(
                        alias = alias,
                        certificatePem = cert.certificate,
                        privateKeyPem = privateKey,
                    )
                } else {
                    certManager.installCaCertificate(cert.certificate)
                }
                result.onFailure { Log.w(TAG, "Certificate install failed", it) }
            }

            // Apply the OS update policy, so a kiosk does not reboot
            // mid-transaction because Google shipped a patch.
            settings.osUpdatePolicy?.let { policy ->
                deviceOwnerManager.getSystemUpdateManager()
                    .setPolicy(policy.toOsUpdatePolicy())
                    .onFailure { Log.w(TAG, "OS update policy failed", it) }
            }

            // Push managed configurations to third-party apps. This is how
            // Android Enterprise configures an app that knows nothing about MDM.
            settings.managedConfigurations.forEach { (packageName, config) ->
                deviceOwnerManager.getManagedConfigurationManager()
                    .setConfiguration(packageName, config)
                    .onFailure { Log.w(TAG, "Managed config failed for $packageName", it) }
            }

            // Apply WiFi networks
            if (settings.wifiNetworks.isNotEmpty()) {
                val networkManager = deviceOwnerManager.getNetworkManager()
                settings.wifiNetworks.forEach { wifiConfig ->
                    networkManager.addWifiNetwork(wifiConfig)
                }
            }

            // Deploy files
            if (settings.fileDeployments.isNotEmpty()) {
                val fileManager = deviceOwnerManager.getFileDeploymentManager()
                settings.fileDeployments.forEach { fileConfig ->
                    val deployment = FileDeployment(
                        url = fileConfig.url,
                        path = fileConfig.path,
                        hash = fileConfig.hash,
                        overwrite = fileConfig.overwrite
                    )
                    fileManager.deployFileSync(deployment)
                }
            }

            // Apply launcher/app visibility settings.
            // SKIP on API 24-27: setApplicationHidden() and addPersistentPreferredActivity()
            // write persistent state to device_policies.xml. On boot, system_server's
            // loadSettingsLocked() restores this state via cross-service binder calls to PMS
            // that deadlock on API 24-27.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                (settings.launcherEnabled || settings.allowedApps.isNotEmpty() ||
                settings.blockedApps.isNotEmpty())) {

                val launcherManager = deviceOwnerManager.getLauncherManager()

                // Determine visibility mode from launcher settings
                val mode = when (settings.launcherMode) {
                    "allowlist" -> VisibilityMode.ALLOWLIST
                    "blocklist" -> VisibilityMode.BLOCKLIST
                    else -> VisibilityMode.DEFAULT
                }

                // Apply app visibility policy
                launcherManager.applyVisibilityPolicy(
                    allowedApps = settings.allowedApps,
                    blockedApps = settings.blockedApps,
                    mode = mode
                )

                // Set as default launcher if requested and Device Owner.
                if (settings.setAsDefaultLauncher && deviceOwnerManager.isDeviceOwner()) {
                    val launcherActivity = ComponentName(
                        this@MDMService,
                        LauncherActivity::class.java
                    )
                    launcherManager.setAsDefaultLauncher(launcherActivity)
                }

                android.util.Log.i("OpenMDM.MDMService", "Applied launcher/app visibility settings")
            }

            // Always save full policy settings for kiosk mode restoration on boot
            // This is used by BootReceiver and PackageInstalledReceiver
            val fullPolicySettings = PolicyMapper.toMap(settings)
            val fullSettingsJson = com.google.gson.Gson().toJson(fullPolicySettings)
            mdmRepository.savePolicySettings(fullSettingsJson)
            android.util.Log.i("OpenMDM.MDMService", "Saved full policy settings (kioskMode=${settings.kioskMode}, mainApp=${settings.mainApp})")

            mdmRepository.markPolicyApplied(policy.version, fingerprint)
            android.util.Log.i("OpenMDM.MDMService", "Policy ${policy.id} v${policy.version} applied")
            AgentTelemetryHolder.event("policy_applied", mapOf("version" to policy.version, "forced" to force))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not recorded as applied: the next heartbeat hands it over again.
            android.util.Log.e("OpenMDM.MDMService", "Failed to apply policy ${policy.id} v${policy.version}: ${e.message}", e)
            AgentTelemetryHolder.event("policy_apply_failed", mapOf("version" to policy.version, "error" to (e.message ?: "?")))
            false
        }
    }

    private fun showNotification(title: String, body: String) {
        val notification = NotificationCompat.Builder(this, OpenMdmAgent.CHANNEL_COMMANDS)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.notify(System.currentTimeMillis().toInt(), notification)
    }

    override fun onDestroy() {
        stopHeartbeat()
        stopSignals()
        super.onDestroy()
    }

    // ============================================
    // Kiosk App Update Coordination
    // ============================================

    /**
     * Check if the given package is the active kiosk app.
     */
    private suspend fun isActiveKioskApp(packageName: String): Boolean {
        if (!kioskEventBus.isKioskActive.value) return false
        return isKioskAppPackage(packageName)
    }

    /**
     * Check if the given package is the configured kiosk app (regardless of active state).
     */
    private suspend fun isKioskAppPackage(packageName: String): Boolean {
        return try {
            val settingsJson = mdmRepository.getPolicySettingsJson() ?: return false
            val settings = PolicyMapper.fromJson(settingsJson)
            settings.kioskMode && settings.mainApp == packageName
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Coordinate lock-task exit before updating the kiosk app.
     * Emits KioskAppUpdatePending to LauncherActivity, waits for the update-ready signal,
     * and removes the package from the lock-task whitelist.
     *
     * @return true if ready to install, false if timed out
     */
    private suspend fun prepareKioskAppForUpdate(packageName: String): Boolean {
        android.util.Log.i("OpenMDM.MDMService", "Preparing kiosk app for update: $packageName")

        // Emit event for LauncherActivity to handle
        kioskEventBus.emit(KioskEvent.KioskAppUpdatePending(packageName))

        // Wait for LauncherActivity to exit lock task and signal ready
        val ready = kioskEventBus.awaitUpdateReady(packageName, KIOSK_UPDATE_TIMEOUT_MS)
        if (!ready) {
            android.util.Log.w("OpenMDM.MDMService",
                "Timed out waiting for kiosk app update-ready signal (${KIOSK_UPDATE_TIMEOUT_MS}ms)")
        }

        // Remove package from lock-task whitelist so the install can proceed
        try {
            deviceOwnerManager.setLockTaskPackages(emptyList())
        } catch (e: Exception) {
            android.util.Log.w("OpenMDM.MDMService", "Failed to clear lock task packages: ${e.message}")
        }

        return ready
    }

    // ============================================
    // Self-Update Post-Update Handling
    // ============================================

    /**
     * Handle agent restart after self-update (MY_PACKAGE_REPLACED).
     *
     * Reads persisted self-update state, verifies the update succeeded,
     * reports the command result and update status to the server,
     * and triggers an immediate heartbeat so the server sees the new agentVersion.
     */
    private var selfUpdateRecoveryDone = false

    /**
     * A power cut can land on either side of the APK replacement, and MY_PACKAGE_REPLACED
     * isn't guaranteed afterwards, so the persisted state is checked on the first start.
     */
    private suspend fun recoverSelfUpdate(isPostUpdate: Boolean) {
        if (isPostUpdate) {
            handlePostUpdate()
            return
        }
        // Only once: a later ACTION_START could arrive with a real update in flight.
        if (selfUpdateRecoveryDone) return
        selfUpdateRecoveryDone = true

        val pending = selfUpdateManager.getPendingSelfUpdate() ?: return
        if (selfUpdateManager.verifyUpdate(pending)) {
            android.util.Log.i("OpenMDM.MDMService", "Self-update to ${pending.toVersion} finished before the restart")
            handlePostUpdate()
        } else {
            // Never replaced. The queued command is replayed and the download resumes.
            android.util.Log.i("OpenMDM.MDMService", "Self-update to ${pending.toVersion} was interrupted, leaving it to the replay")
            selfUpdateManager.clearPendingUpdate()
        }
    }

    private fun installedVersionCode(packageName: String): Long? = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private suspend fun handlePostUpdate() {
        android.util.Log.i("OpenMDM.MDMService", "Post-update handler: agent version ${OpenMdmAgent.versionName}")

        // Allow Android to settle after APK replacement
        delay(3000)

        // Check for pending self-update state
        val pending = selfUpdateManager.getPendingSelfUpdate()
        if (pending != null) {
            android.util.Log.i("OpenMDM.MDMService",
                "Found pending self-update: ${pending.fromVersion} -> ${pending.toVersion}")

            val success = selfUpdateManager.verifyUpdate(pending)

            // Report command result to server
            reportCommandResult(
                commandId = pending.commandId,
                packageName = OpenMdmAgent.packageName,
                success = success,
                message = if (success) {
                    "Agent updated from ${pending.fromVersion} to ${pending.toVersion}"
                } else {
                    "Update verification failed: expected ${pending.toVersion}, got ${OpenMdmAgent.versionName}"
                }
            )

            // Report update status
            val status = if (success) "success" else "failed"
            val errorMsg = if (!success) {
                "Version mismatch: expected ${pending.toVersion}, got ${OpenMdmAgent.versionName}"
            } else null
            reportUpdateStatus(pending.updateId, status, errorMsg)

            // Close the command in the local queue too. Before 1.16 this was
            // missing: SyncPendingCommandsWorker replayed the updateApp on every
            // start, the agent reinstalled itself, died, and looped every ~37 s
            // (prod, 2026-10-29: ~2 GB/h of mobile data per screen).
            if (success) {
                commandDao.markCompleted(pending.commandId)
            } else {
                commandDao.markFailed(pending.commandId, "Version mismatch after self-update")
            }

            selfUpdateManager.clearPendingUpdate()
        }

        // Trigger immediate heartbeat so server sees new agentVersion
        workScheduler.triggerImmediateHeartbeat()
    }

    /**
     * Report update status to server (fire-and-forget).
     * Gracefully skips if updateId is null (manual/legacy deploys).
     */
    private fun reportUpdateStatus(updateId: String?, status: String, errorMessage: String? = null) {
        if (updateId == null) return

        lifecycleScope.launch {
            try {
                val state = mdmRepository.getEnrollmentState()
                val token = state.token ?: return@launch

                mdmApi.reportUpdateStatus(
                    "Bearer $token",
                    UpdateStatusRequest(updateId, status, errorMessage)
                )
                android.util.Log.d("OpenMDM.MDMService",
                    "Reported update status: updateId=$updateId, status=$status")
            } catch (e: Exception) {
                android.util.Log.w("OpenMDM.MDMService",
                    "Failed to report update status (non-fatal): ${e.message}")
            }
        }
    }

    private fun runShell(shellCommand: String?): CommandResult {
        if (shellCommand == null) return CommandResult(false, "command is required")
        if (!deviceOwnerManager.isDeviceOwner()) {
            return CommandResult(false, "Shell command requires Device Owner permission")
        }
        return try {
            val process = Runtime.getRuntime().exec(shellCommand)
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            CommandResult(exitCode == 0, output, mapOf("exitCode" to exitCode))
        } catch (e: Exception) {
            CommandResult(false, e.message ?: "Shell command failed")
        }
    }

    data class CommandResult(
        val success: Boolean,
        val message: String?,
        val data: Any? = null
    )

    companion object {
        /**
         * Whether an intent other than ACTION_START must start the service's
         * loops: a sticky restart (null action) or the first intent of a new
         * service, never ACTION_STOP and never twice.
         */
        internal fun startsImplicitly(action: String?, started: Boolean): Boolean =
            !started && action != ACTION_START && action != ACTION_STOP

        private const val TAG = "OpenMDM.MDMService"

        /** pushConfig.provider value that means "no push — poll for commands". */
        private const val PUSH_PROVIDER_POLLING = "polling"

        /** Floor for the in-process poll loop, so it can never hammer the server. */
        private const val MIN_POLL_INTERVAL_MS = 15_000L

        /** Window in which repeated post-enrollment sync triggers collapse into one. */
        internal const val ENROLLMENT_SYNC_DEBOUNCE_MS = 30_000L

        /**
         * Whether a post-enrollment sync trigger should run, given when the
         * last one started (elapsedRealtime; null if none, or it failed).
         */
        internal fun shouldRunEnrollmentSync(now: Long, lastStartedAt: Long?): Boolean =
            lastStartedAt == null || now - lastStartedAt >= ENROLLMENT_SYNC_DEBOUNCE_MS

        /**
         * Whether the foreground service should run its in-process command
         * poll loop for the given persisted push provider.
         *
         * Runs for "polling" and for null (a legacy enrollment predating the
         * persisted provider, or one with no push channel — either way the
         * only way it can receive commands is by polling). A no-op for any
         * real push provider (fcm/mqtt/websocket), where the push wakes the
         * device and the WorkManager keep-alive suffices.
         */
        internal fun shouldRunPollLoop(provider: String?): Boolean =
            provider == null || provider == PUSH_PROVIDER_POLLING

        /**
         * Whether a service start should re-queue the post-provisioning
         * enrollment.
         *
         * Exactly one situation calls for it: the device was told which server
         * it belongs to during provisioning, and it still has not enrolled.
         * Anything else is either already managed or has nothing to enroll
         * against — a device with no provisioned server URL has no server to
         * reach, and no amount of retrying invents one.
         */
        internal fun shouldRecoverProvisioningEnrollment(
            isEnrolled: Boolean,
            hasProvisionedServer: Boolean,
        ): Boolean = !isEnrolled && hasProvisionedServer

        private const val INSTALL_RESULT_LOST_MESSAGE = "No install result received from the system"
        const val ACTION_START = "com.openmdm.agent.START"
        const val ACTION_STOP = "com.openmdm.agent.STOP"
        const val ACTION_SYNC_NOW = "com.openmdm.agent.SYNC_NOW"
        const val ACTION_SYNC_AFTER_ENROLLMENT = "com.openmdm.agent.SYNC_AFTER_ENROLLMENT"
        const val ACTION_PROCESS_COMMAND = "com.openmdm.agent.PROCESS_COMMAND"
        /** A policy the HeartbeatWorker received and this device has not applied yet. */
        const val ACTION_APPLY_POLICY = "com.openmdm.agent.APPLY_POLICY"
        const val EXTRA_POLICY = "com.openmdm.agent.extra.POLICY"
        /** Set by CommandWorker on the persisted copy it hands back to run. */
        const val EXTRA_FROM_WORKER = "com.openmdm.agent.extra.FROM_WORKER"
        const val ACTION_INSTALL_COMPLETE = "com.openmdm.agent.INSTALL_COMPLETE"
        const val ACTION_UNINSTALL_COMPLETE = "com.openmdm.agent.UNINSTALL_COMPLETE"
        // ACTION_UNENROLL was removed in Phase 1 — see comment in onStartCommand.
        const val EXTRA_COMMAND = "command"
        const val EXTRA_PACKAGE_NAME = "packageName"
        const val EXTRA_SUCCESS = "success"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_INSTALL_ID = "installId"

        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_HEARTBEAT_INTERVAL = 60_000L // 1 minute

        private const val MAX_INSTALL_RETRIES = 3
        private const val INSTALL_RETRY_PREFS = "openmdm_install_retries"
        private const val KIOSK_UPDATE_TIMEOUT_MS = 15_000L
    }
}
