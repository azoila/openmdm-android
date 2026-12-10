package com.openmdm.agent.kiosk

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Event bus for kiosk mode state changes.
 *
 * Instead of receivers and services directly calling enterKioskMode() (which can brick
 * the device if the app fails to launch), they emit events through this bus.
 * LauncherActivity collects these events and goes through the safe kiosk entry flow.
 *
 * Also tracks whether kiosk mode is currently active via [isKioskActive], which is
 * reported to the server in heartbeats.
 */
@Singleton
class KioskEventBus @Inject constructor() {

    private val _events = MutableSharedFlow<KioskEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<KioskEvent> = _events.asSharedFlow()

    private val _isKioskActive = MutableStateFlow(false)
    val isKioskActive: StateFlow<Boolean> = _isKioskActive.asStateFlow()

    /**
     * Signal from LauncherActivity that lock task has been exited and the kiosk app
     * is ready for update. MDMService waits on this before proceeding with install.
     * Value is the package name that was prepared.
     */
    private val _updateReadySignal = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val updateReadySignal: SharedFlow<String> = _updateReadySignal.asSharedFlow()

    fun emit(event: KioskEvent) {
        _events.tryEmit(event)
    }

    fun setKioskActive(active: Boolean) {
        _isKioskActive.value = active
    }

    /**
     * Initialize kiosk state from system ActivityManager.
     * Call on service start to recover correct state after process restart.
     */
    fun initializeFromSystem(context: Context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val isActuallyInKiosk = am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        _isKioskActive.value = isActuallyInKiosk
    }

    /** Signal that the kiosk app is ready to be updated (lock task exited). */
    fun signalUpdateReady(packageName: String) {
        _updateReadySignal.tryEmit(packageName)
    }

    /**
     * Wait for the update-ready signal for the given package, with timeout.
     * @return true if signal received, false if timed out
     */
    suspend fun awaitUpdateReady(packageName: String, timeoutMs: Long): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            _updateReadySignal.first { it == packageName }
            true
        } ?: false
    }
}

sealed class KioskEvent {
    /** A kiosk-related app was installed — LauncherActivity should attempt kiosk entry */
    data class AppInstalled(val packageName: String) : KioskEvent()

    /** Policy was updated with kiosk settings — LauncherActivity should attempt kiosk entry */
    data class PolicyUpdated(val kioskEnabled: Boolean, val mainApp: String?) : KioskEvent()

    /** Kiosk app is about to be updated — LauncherActivity should exit lock task and prepare */
    data class KioskAppUpdatePending(val packageName: String) : KioskEvent()
}
