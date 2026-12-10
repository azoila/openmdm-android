package com.openmdm.agent.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.openmdm.agent.service.MDMService

/**
 * Boot Receiver — starts MDM service and brings launcher to foreground.
 *
 * LOCKED_BOOT_COMPLETED: logs only (DPM cleanup deferred to KioskBootOrchestrator).
 * BOOT_COMPLETED: starts MDM service + fires HOME intent.
 * Does NOT touch kiosk/lock task — that's handled by LauncherActivity via KioskBootOrchestrator.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "android.intent.action.LOCKED_BOOT_COMPLETED" -> {
                Log.i(TAG, "LOCKED_BOOT_COMPLETED: early boot, DPM cleanup deferred to KioskBootOrchestrator")
            }

            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                Log.i(TAG, "Device boot completed, starting MDM service")
                startMdmService(context)
                fireHomeIntent(context)
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.i(TAG, "Agent package replaced, starting MDM service")
                startMdmService(context, isPostUpdate = true)
            }
        }
    }

    private fun fireHomeIntent(context: Context) {
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(homeIntent)
            Log.i(TAG, "HOME intent fired to bring launcher to foreground")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fire HOME intent: ${e.message}")
        }
    }

    private fun startMdmService(context: Context, isPostUpdate: Boolean = false) {
        val serviceIntent = Intent(context, MDMService::class.java).apply {
            action = MDMService.ACTION_START
            if (isPostUpdate) {
                putExtra("isPostUpdate", true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }
}
