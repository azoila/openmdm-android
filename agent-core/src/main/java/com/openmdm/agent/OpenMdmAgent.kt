package com.openmdm.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.openmdm.agent.core.R

/**
 * Process-wide entry point of the agent library.
 *
 * The host app calls [install] once, before any agent component runs
 * ([OpenMdmAgentApplication] does it in `attachBaseContext`). Until then the
 * agent runs with [AgentConfig.DEVELOPMENT] and logs a warning, so a test or
 * a misconfigured host degrades to a dev build instead of crashing.
 */
object OpenMdmAgent {
    private const val TAG = "OpenMdmAgent"

    const val CHANNEL_SERVICE = "mdm_service"
    const val CHANNEL_COMMANDS = "mdm_commands"

    @Volatile private var installed: AgentConfig? = null
    @Volatile private var warned = false

    /** The host app's package: the agent's own identity for self-update. */
    @Volatile var packageName: String = ""
        private set

    /** The host app's versionName, reported to the server as the agent version. */
    @Volatile var versionName: String = "0.0.0"
        private set

    @Volatile var versionCode: Long = 0
        private set

    val config: AgentConfig
        get() = installed ?: AgentConfig.DEVELOPMENT.also {
            if (!warned) {
                warned = true
                Log.w(TAG, "OpenMdmAgent.install() was not called; using AgentConfig.DEVELOPMENT")
            }
        }

    val isInstalled: Boolean get() = installed != null

    /** Install the deployment config and read the host's identity. Idempotent. */
    fun install(context: Context, config: AgentConfig) {
        val app = context.applicationContext ?: context
        installed = config
        packageName = app.packageName
        runCatching {
            @Suppress("DEPRECATION")
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            versionName = info.versionName ?: versionName
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }.onFailure { e ->
            if (e !is PackageManager.NameNotFoundException) Log.w(TAG, "Package info unavailable", e)
        }
    }

    /** Create the agent's notification channels. Safe to call repeatedly. */
    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notificationManager = context.getSystemService(NotificationManager::class.java) ?: return

        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SERVICE,
                context.getString(R.string.notification_channel_service),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notification_channel_service_desc)
                setShowBadge(false)
            }
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_COMMANDS,
                context.getString(R.string.notification_channel_commands),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notification_channel_commands_desc)
                enableVibration(true)
            }
        )
    }

    /** Test hook: forget the installed config. */
    internal fun reset() {
        installed = null
        warned = false
    }
}
