package com.openmdm.agent.kiosk

import android.content.pm.PackageManager
import com.openmdm.agent.OpenMdmAgent

/**
 * The app this device exists to run: the launcher waits for it after
 * enrollment, opens it, shows its version on the local unlock screen, reports
 * it in diagnostics, and unenroll uninstalls it.
 *
 * Configured by the host app in [com.openmdm.agent.AgentConfig.kioskAppPackages].
 * Several entries cover variants of one app (a production package and its
 * staging build); the first one installed is the kiosk app.
 * Empty means none: the launcher goes straight to its app grid.
 *
 * Which app is locked in kiosk mode is still the policy's `mainApp`; this list
 * only names what the agent may wait for, open and remove.
 */
class KioskApps(val packages: List<String>) {

    /** The first configured package that is installed, or null. */
    fun installed(packageManager: PackageManager): String? =
        packages.firstOrNull { pkg ->
            try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }

    fun isInstalled(packageManager: PackageManager): Boolean = installed(packageManager) != null

    companion object {
        /** Parses the comma-separated build property. */
        fun parse(value: String): KioskApps =
            KioskApps(value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct())

        /** What this build was configured with. */
        /** The host's [com.openmdm.agent.AgentConfig.kioskAppPackages]. */
        val configured: KioskApps
            get() = KioskApps(OpenMdmAgent.config.kioskAppPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
    }
}
