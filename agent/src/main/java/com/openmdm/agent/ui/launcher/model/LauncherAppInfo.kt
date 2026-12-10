package com.openmdm.agent.ui.launcher.model

import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap

/**
 * Represents an app to be displayed in the launcher.
 */
data class LauncherAppInfo(
    /** Package name of the app */
    val packageName: String,

    /** Display label of the app */
    val label: String,

    /** App icon as a Compose ImageBitmap */
    val icon: ImageBitmap? = null,

    /** Original Android drawable icon */
    val iconDrawable: Drawable? = null,

    /** Sort order on the screen */
    val screenOrder: Int? = null,

    /** Whether to show in the bottom bar */
    val isBottomBar: Boolean = false,

    /** Type of app entry */
    val type: AppType = AppType.INSTALLED,

    /** URL for web links */
    val url: String? = null,

    /** Intent action for custom intents */
    val intentAction: String? = null,

    /** Intent URI for custom intents */
    val intentUri: String? = null,

    /** Whether this is a system app */
    val isSystemApp: Boolean = false
)

/**
 * Type of launcher app entry.
 */
enum class AppType {
    /** Installed Android app */
    INSTALLED,

    /** Web link (opens in browser) */
    WEB,

    /** Custom intent (e.g., tel:, mailto:) */
    INTENT
}

/**
 * State of the launcher screen.
 */
data class LauncherUiState(
    /** Apps to display in the main grid */
    val apps: List<LauncherAppInfo> = emptyList(),

    /** Apps to display in the bottom bar */
    val bottomBarApps: List<LauncherAppInfo> = emptyList(),

    /** Package name of currently blocked app (for overlay) */
    val blockedAppPackage: String? = null,

    /** Whether launcher is in kiosk mode */
    val isKioskMode: Boolean = false,

    /** Whether the launcher is loading */
    val isLoading: Boolean = true,

    /** Number of columns in the grid */
    val columns: Int = 4,

    /** Whether to show the bottom bar */
    val showBottomBar: Boolean = true,

    /** Error message if any */
    val errorMessage: String? = null
)

/**
 * Events that can be triggered from the launcher.
 */
sealed class LauncherEvent {
    /** App was clicked */
    data class AppClicked(val app: LauncherAppInfo) : LauncherEvent()

    /** Blocked app overlay dismissed */
    data object BlockedOverlayDismissed : LauncherEvent()

    /** Admin panel requested */
    data object AdminPanelRequested : LauncherEvent()

    /** Refresh apps requested */
    data object RefreshRequested : LauncherEvent()
}

/**
 * Top-level screen state for the launcher.
 * Determines which screen to show: Loading, Enrollment, KioskAppStatus, or Launcher.
 */
sealed class LauncherScreenState {
    /** Initial loading state while checking enrollment status */
    data object Loading : LauncherScreenState()

    /** Enrollment screen - device needs to be enrolled before showing launcher */
    data class Enrollment(
        val errorMessage: String? = null,
        val isEnrolling: Boolean = false,
        /**
         * A managed-provisioning enrollment is queued or running in the
         * background — the screen shows progress instead of asking for a
         * device code that would race it.
         */
        val isAutoEnrolling: Boolean = false,
        val isDeviceOwner: Boolean = true
    ) : LauncherScreenState()

    /** Kiosk app status screen - shows the kiosk app installation progress */
    data class KioskAppStatus(
        val status: KioskAppInstallStatus = KioskAppInstallStatus.Waiting,
        val kioskApp: LauncherAppInfo? = null
    ) : LauncherScreenState()

    /** Main launcher screen - device is enrolled and the kiosk app is installed */
    data class Launcher(val uiState: LauncherUiState) : LauncherScreenState()
}

/**
 * Status of the kiosk app installation.
 */
sealed class KioskAppInstallStatus {
    /** Waiting for install command from server */
    data object Waiting : KioskAppInstallStatus()

    /** Downloading APK */
    data class Downloading(
        val progress: Int = 0,
        val totalBytes: Long = 0,
        val downloadedBytes: Long = 0
    ) : KioskAppInstallStatus()

    /** Installing APK */
    data class Installing(
        val progress: Int = 0
    ) : KioskAppInstallStatus()

    /** Installation completed successfully */
    data object Installed : KioskAppInstallStatus()

    /** Installation failed */
    data class Error(
        val message: String,
        val isDownloadError: Boolean = false
    ) : KioskAppInstallStatus()
}
