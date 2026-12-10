package com.openmdm.agent.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.kiosk.KioskEvent
import com.openmdm.agent.kiosk.KioskEventBus
import com.openmdm.library.policy.PolicyMapper
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Receiver for package installation events.
 *
 * When a kiosk-related app is installed, emits a KioskEvent through the event bus
 * so LauncherActivity can safely enter kiosk mode (with boot delay, app verification, etc.).
 *
 * Does NOT directly call enterKioskMode — that would risk bricking if the app can't launch.
 */
@AndroidEntryPoint
class PackageInstalledReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "PackageInstalledReceiver"
    }

    @Inject
    lateinit var mdmRepository: MDMRepository

    @Inject
    lateinit var kioskEventBus: KioskEventBus

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_ADDED) return

        val packageName = intent.data?.schemeSpecificPart ?: return
        val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)

        Log.i(TAG, "Package installed: $packageName (replacing: $isReplacing)")

        val pendingResult = goAsync()

        scope.launch {
            try {
                checkAndNotifyKioskApp(packageName)
            } catch (e: Exception) {
                Log.e(TAG, "Error checking kiosk app", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun checkAndNotifyKioskApp(installedPackage: String) {
        val state = mdmRepository.enrollmentState.first()
        if (!state.isEnrolled) return

        val policyJson = mdmRepository.getPolicySettingsJson() ?: return

        val settings = try {
            PolicyMapper.fromJson(policyJson)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse policy settings", e)
            return
        }

        if (!settings.kioskMode) return

        val mainApp = settings.mainApp ?: return

        val isMainApp = installedPackage == mainApp
        val isAllowedVariant = settings.allowedApps.contains(installedPackage) &&
                               installedPackage.startsWith("$mainApp.")

        if (!isMainApp && !isAllowedVariant) return

        Log.i(TAG, "Kiosk app installed: $installedPackage (mainApp: $mainApp), notifying via event bus")
        kioskEventBus.emit(KioskEvent.AppInstalled(installedPackage))
    }
}
