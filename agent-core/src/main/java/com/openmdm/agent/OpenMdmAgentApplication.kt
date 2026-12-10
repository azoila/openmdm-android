package com.openmdm.agent

import android.app.Application
import android.content.Context
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import javax.inject.Inject

/**
 * Base class for a host app that is the device's agent. Subclass it, annotate
 * the subclass with `@HiltAndroidApp`, return the deployment's
 * [AgentConfig], and name the subclass in the manifest's `<application>`.
 *
 * ```kotlin
 * @HiltAndroidApp
 * class MyAgentApp : OpenMdmAgentApplication() {
 *     override fun agentConfig() = AgentConfig(serverUrl = "https://mdm.example.com/mdm")
 * }
 * ```
 */
abstract class OpenMdmAgentApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    /** This deployment's configuration. Called once, from [attachBaseContext]. */
    abstract fun agentConfig(): AgentConfig

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Before Hilt injection and before any receiver, service or provider
        // can read the config.
        OpenMdmAgent.install(this, agentConfig())
    }

    override fun onCreate() {
        super.onCreate()
        // Telemetry goes to logcat unless the app installs its own backend
        // (Crashlytics, Sentry…) with AgentTelemetryHolder.install().
        AgentTelemetryHolder.event("app_boot")
        OpenMdmAgent.createNotificationChannels(this)
        // No DPM calls here — on API 24-27, DPM binder calls during early boot
        // deadlock system_server. KioskBootOrchestrator handles stale state
        // clearing safely after waitForSystemReady().
    }
}
