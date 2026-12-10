package com.openmdm.agent

import com.openmdm.library.network.ServerCertificatePinner
import dagger.hilt.android.HiltAndroidApp

/**
 * The demo agent: the agent library configured from Gradle properties
 * (see agent/build.gradle.kts).
 */
@HiltAndroidApp
class OpenMDMApplication : OpenMdmAgentApplication() {

    override fun agentConfig() = AgentConfig(
        serverUrl = BuildConfig.MDM_SERVER_URL,
        deviceSecret = BuildConfig.DEVICE_SECRET,
        serverHost = BuildConfig.MDM_SERVER_HOST,
        serverPins = (
            ServerCertificatePinner.parsePins(BuildConfig.MDM_SERVER_PINS) +
                listOf(BuildConfig.MDM_SERVER_PIN, BuildConfig.MDM_SERVER_PIN_BACKUP)
            ).filter { it.isNotBlank() }.distinct(),
        pinOverridePublicKey = BuildConfig.PIN_OVERRIDE_PUBLIC_KEY,
        kioskAppPackages = BuildConfig.KIOSK_APP_PACKAGES.split(',')
            .map { it.trim() }.filter { it.isNotEmpty() },
        deviceCodeInMethod = BuildConfig.DEVICE_CODE_IN_METHOD,
        httpLogging = BuildConfig.DEBUG,
    )
}
