package com.openmdm.agent.unlock

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.openmdm.agent.data.EventRequest
import com.openmdm.agent.data.LocalUnlockKeyResponse
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.kiosk.KioskEventBus
import com.openmdm.agent.service.MDMService
import com.openmdm.agent.ui.launcher.LauncherActivity
import com.openmdm.agent.util.DeviceOwnerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide "a technician unlocked this screen" flag, readable without
 * injection (the kiosk orchestrator checks it so HOME presses during the
 * session don't put the screen straight back into kiosk).
 */
object LocalUnlockSessionState {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()
    val isActive: Boolean get() = _active.value

    internal fun set(active: Boolean) {
        _active.value = active
    }
}

/**
 * On-site unlock (agent 1.17+): lets a technician at the car take the screen
 * out of kiosk to investigate it when remote access is gone.
 *
 * The technician opens the unlock screen with a hidden gesture (7 taps in the
 * top-left corner of the kiosk app or the launcher), reads the challenge to
 * someone with the portal, and types back the 8-digit code. The code is
 * checked offline against the per-device key the server hands out in the
 * heartbeat ([onHeartbeatKey]).
 *
 * A session lifts lock task, status bar and keyguard (same as the server's
 * exitKiosk), lets the technician open Settings and turn ADB on, and ends
 * after [SESSION_MS], on "lock now", on a server enterKiosk, or when the
 * agent restarts (reboot). Unlike exitKiosk it is never persisted as
 * maintenance mode. Ending restores ADB to what it was and re-enters kiosk.
 *
 * Every start, end and lockout is queued and reported to the server when it
 * is reachable again ([flushPendingEvents]).
 */
@Singleton
class LocalUnlockManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deviceOwnerManager: DeviceOwnerManager,
    private val kioskEventBus: KioskEventBus,
    private val mdmApi: MDMApi
) {
    data class ActiveSession(val endsAtElapsed: Long, val adbEnabled: Boolean)

    sealed interface SubmitResult {
        data object Unlocked : SubmitResult
        data class Wrong(val attemptsLeft: Int) : SubmitResult
        data class LockedOut(val remainingMs: Long) : SubmitResult
        /** The server never handed this screen its key; no code can work. */
        data object NotProvisioned : SubmitResult
    }

    /** Tests swap in a store over plain prefs (no AndroidKeyStore under Robolectric). */
    @androidx.annotation.VisibleForTesting
    internal var storeFactory: () -> LocalUnlockStore = { LocalUnlockStore.create(context) }
    private val store: LocalUnlockStore by lazy { storeFactory() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clock: () -> Long = SystemClock::elapsedRealtime

    private val limiter: UnlockAttemptLimiter by lazy {
        UnlockAttemptLimiter(clock, store.limiterState()).also {
            if (store.limiterBoot() != bootCount()) {
                it.restoreAfterReboot()
                // Saved against this boot, so an agent restart later in the same boot
                // does not restart the lockout a second time.
                store.saveLimiterState(it.state, bootCount())
            }
        }
    }

    private val _session = MutableStateFlow<ActiveSession?>(null)
    val session: StateFlow<ActiveSession?> = _session.asStateFlow()

    private var challenge: String? = null
    private var timerJob: Job? = null
    private var lockoutExpiryJob: Job? = null

    // --- Provisioning (heartbeat) -----------------------------------------

    /** Sent as X-Openmdm-Unlock-Key-Id on every heartbeat. */
    fun keyIdForHeartbeat(): String = store.keyId()

    fun isProvisioned(): Boolean = store.key() != null

    fun onHeartbeatKey(key: LocalUnlockKeyResponse?) {
        if (key == null) return
        if (store.saveKey(key.keyId, key.key)) {
            Log.i(TAG, "Local unlock key provisioned (${key.keyId})")
        } else {
            Log.w(TAG, "Rejected local unlock key from heartbeat (${key.keyId})")
        }
    }

    // --- Challenge / code --------------------------------------------------

    /** Stays the same until a code is accepted, so a reopened screen keeps a valid code. */
    fun currentChallenge(): String =
        challenge ?: LocalUnlockCode.newChallenge().also { challenge = it }

    fun remainingLockoutMs(): Long {
        expireLockout()
        return limiter.remainingLockoutMs()
    }

    fun submitCode(typed: String): SubmitResult {
        if (_session.value != null) return SubmitResult.Unlocked
        val key = store.key() ?: return SubmitResult.NotProvisioned
        val forChallenge = currentChallenge()

        val outcome = limiter.attempt { LocalUnlockCode.verify(key, forChallenge, typed) }
        store.saveLimiterState(limiter.state, bootCount())

        return when (outcome) {
            UnlockAttemptLimiter.Outcome.Accepted -> {
                challenge = null
                startSession(forChallenge)
                SubmitResult.Unlocked
            }
            is UnlockAttemptLimiter.Outcome.Rejected -> SubmitResult.Wrong(outcome.attemptsLeft)
            is UnlockAttemptLimiter.Outcome.LockedOut -> {
                if (outcome.justTriggered) {
                    armLockoutExpiry()
                    enqueue("local_unlock_locked_out", mapOf("lockouts" to limiter.state.lockouts))
                }
                SubmitResult.LockedOut(outcome.remainingMs)
            }
        }
    }

    // --- Session -------------------------------------------------------------

    private fun startSession(challenge: String) {
        val adbWas = deviceOwnerManager.isAdbEnabled()
        store.saveSession(LocalUnlockStore.Session(System.currentTimeMillis(), adbWas, adbChanged = false))
        // Flag first: the kiosk orchestrator must already skip when HOME is pressed.
        LocalUnlockSessionState.set(true)

        deviceOwnerManager.getKioskManager().exitKioskMode()
            .onFailure { Log.e(TAG, "Local unlock: failed to leave kiosk", it) }
        kioskEventBus.setKioskActive(false)

        val endsAt = clock() + SESSION_MS
        _session.value = ActiveSession(endsAt, adbEnabled = adbWas == true)
        timerJob?.cancel()
        timerJob = scope.launch {
            delay(SESSION_MS)
            end(REASON_TIMEOUT)
        }

        Log.i(TAG, "Local unlock session started (challenge ${LocalUnlockCode.formatChallenge(challenge)})")
        enqueue(
            "local_unlock_started",
            mapOf(
                "challenge" to LocalUnlockCode.formatChallenge(challenge),
                "sessionMinutes" to SESSION_MS / 60_000,
                "adbWasEnabled" to adbWas
            )
        )
        requestSync()
    }

    /**
     * End the session: put ADB back, report, and re-enter kiosk unless
     * [relock] is false (a server enterKiosk does that itself).
     */
    fun end(reason: String, relock: Boolean = true) {
        val active = _session.value ?: return
        timerJob?.cancel()
        timerJob = null

        val saved = store.session()
        restoreAdb(saved)
        store.clearSession()
        _session.value = null
        LocalUnlockSessionState.set(false)

        val durationSec = saved?.let { (System.currentTimeMillis() - it.startedAtWallMs) / 1000 }
        Log.i(TAG, "Local unlock session ended: $reason")
        enqueue(
            "local_unlock_ended",
            mapOf(
                "reason" to reason,
                "durationSec" to durationSec?.takeIf { it >= 0 },
                "adbEnabled" to active.adbEnabled
            )
        )

        if (relock) {
            // LauncherActivity re-runs the kiosk orchestration on a new intent
            // (or on create, if it was destroyed meanwhile).
            context.startActivity(
                Intent(context, LauncherActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        requestSync()
    }

    fun setAdbEnabled(enabled: Boolean): Result<Unit> {
        val active = _session.value
            ?: return Result.failure(IllegalStateException("No local unlock session"))
        return deviceOwnerManager.setAdbGlobalSetting(enabled).onSuccess {
            store.session()?.let { store.saveSession(it.copy(adbChanged = true)) }
            _session.value = active.copy(adbEnabled = enabled)
        }
    }

    /**
     * The agent died with a session open (reboot, crash, update): the session
     * is over. Put ADB back and report it. Also arms the end of a lockout
     * carried over from before the restart. Called from the launcher once the
     * system is ready (DPM calls during early boot deadlock API 24-27).
     */
    fun recoverAfterRestart() {
        armLockoutExpiry()
        if (_session.value != null) return
        val leftover = store.session() ?: return
        restoreAdb(leftover)
        store.clearSession()
        Log.i(TAG, "Local unlock session closed after agent restart")
        enqueue("local_unlock_ended", mapOf("reason" to REASON_RESTART, "adbEnabled" to leftover.adbChanged))
    }

    // --- Lockout expiry --------------------------------------------------------

    /**
     * Persist the end of the current lockout when it runs out. Without this a
     * lockout nobody looked at again stays in storage, and the next reboot
     * (every power cycle, on a device without a battery) restarts it in full.
     */
    private fun armLockoutExpiry() {
        lockoutExpiryJob?.cancel()
        lockoutExpiryJob = null
        if (limiter.state.lockedUntil == 0L) return
        val remaining = limiter.remainingLockoutMs()
        lockoutExpiryJob = scope.launch {
            delay(remaining)
            expireLockout()
        }
    }

    private fun expireLockout() {
        if (limiter.expireIfEnded()) store.saveLimiterState(limiter.state, bootCount())
    }

    private fun restoreAdb(saved: LocalUnlockStore.Session?) {
        if (saved == null || !saved.adbChanged) return
        deviceOwnerManager.setAdbGlobalSetting(saved.adbWasEnabled == true)
            .onFailure { Log.e(TAG, "Failed to restore ADB after local unlock", it) }
    }

    // --- Event outbox --------------------------------------------------------

    private fun enqueue(type: String, payload: Map<String, Any?>) {
        store.enqueueEvent(LocalUnlockStore.PendingEvent(type, payload, isoNow()))
    }

    /** Deliver queued events in order; stops at the first failure. Call after a good heartbeat. */
    suspend fun flushPendingEvents(token: String) {
        val events = store.pendingEvents()
        if (events.isEmpty()) return
        var delivered = 0
        for (event in events) {
            val ok = try {
                mdmApi.reportEvent(
                    "Bearer $token",
                    EventRequest(type = event.type, payload = event.payload, timestamp = event.timestamp)
                ).isSuccessful
            } catch (e: Exception) {
                Log.w(TAG, "Unlock event delivery failed: ${e.message}")
                false
            }
            if (!ok) break
            delivered++
        }
        if (delivered > 0) store.dropDelivered(delivered)
    }

    private fun requestSync() {
        try {
            val intent = Intent(context, MDMService::class.java).setAction(MDMService.ACTION_SYNC_NOW)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not request sync: ${e.message}")
        }
    }

    private fun bootCount(): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
    } catch (e: Exception) {
        -1
    }

    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())

    companion object {
        private const val TAG = "LocalUnlock"
        const val SESSION_MS = 30 * 60_000L

        const val REASON_TIMEOUT = "timeout"
        const val REASON_MANUAL = "manual"
        const val REASON_SERVER_ENTER_KIOSK = "server_enter_kiosk"
        const val REASON_RESTART = "restart"
    }
}
