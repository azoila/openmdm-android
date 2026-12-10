package com.openmdm.library.device

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import com.openmdm.library.policy.KioskConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [KioskManager].
 *
 * Covers: canLaunchPackage, configureKioskMode (LOCK_TASK + SOFT_KIOSK),
 * exitKioskMode, enterKioskMode safety, KioskMode enum per API level.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KioskManagerTest {

    private lateinit var context: Context
    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var packageManager: PackageManager
    private lateinit var activityManager: ActivityManager
    private lateinit var adminComponent: ComponentName
    private lateinit var kioskManager: KioskManager

    private val mdmPackage = "com.openmdm.agent"
    private val kioskApp = "com.example.kiosk"
    private val missingApp = "com.example.doesnotexist"

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        devicePolicyManager = mockk(relaxed = true)
        packageManager = mockk(relaxed = true)
        activityManager = mockk(relaxed = true)
        adminComponent = ComponentName(mdmPackage, "TestReceiver")

        every { context.packageName } returns mdmPackage
        every { context.getSystemService(Context.DEVICE_POLICY_SERVICE) } returns devicePolicyManager
        every { context.packageManager } returns packageManager
        every { context.getSystemService(Context.ACTIVITY_SERVICE) } returns activityManager
        every { devicePolicyManager.isDeviceOwnerApp(mdmPackage) } returns true

        kioskManager = KioskManager.create(context, adminComponent)
    }

    // ============================================
    // canLaunchPackage
    // ============================================

    @Test
    fun `canLaunchPackage returns true when app has launch intent`() {
        every { packageManager.getLaunchIntentForPackage(kioskApp) } returns mockk<Intent>()
        assertThat(kioskManager.canLaunchPackage(kioskApp)).isTrue()
    }

    @Test
    fun `canLaunchPackage returns false when app not installed`() {
        every { packageManager.getLaunchIntentForPackage(missingApp) } returns null
        assertThat(kioskManager.canLaunchPackage(missingApp)).isFalse()
    }

    @Test
    fun `canLaunchPackage returns false when app has no launch intent`() {
        every { packageManager.getLaunchIntentForPackage("com.example.service") } returns null
        assertThat(kioskManager.canLaunchPackage("com.example.service")).isFalse()
    }

    // ============================================
    // configureKioskMode — LOCK_TASK (API 28+)
    // ============================================

    @Test
    fun `configureKioskMode sets lock task packages`() {
        val config = KioskConfig(
            enabled = true,
            mainApp = kioskApp,
            allowedPackages = listOf("com.extra.app")
        )

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify {
            devicePolicyManager.setLockTaskPackages(
                adminComponent,
                match { packages ->
                    packages.contains(mdmPackage) &&
                    packages.contains(kioskApp) &&
                    packages.contains("com.extra.app")
                }
            )
        }
    }

    @Test
    fun `configureKioskMode sets lock task features on API 28+`() {
        val config = KioskConfig(
            enabled = true,
            mainApp = kioskApp,
            homeEnabled = true,
            notificationsEnabled = true
        )

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify { devicePolicyManager.setLockTaskFeatures(adminComponent, any()) }
    }

    @Test
    fun `configureKioskMode locks status bar when requested`() {
        val config = KioskConfig(enabled = true, mainApp = kioskApp, statusBarLocked = true)

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify { devicePolicyManager.setStatusBarDisabled(adminComponent, true) }
    }

    @Test
    fun `configureKioskMode disables keyguard when not enabled`() {
        val config = KioskConfig(enabled = true, mainApp = kioskApp, keyguardEnabled = false)

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify { devicePolicyManager.setKeyguardDisabled(adminComponent, true) }
    }

    @Test
    fun `configureKioskMode does NOT launch the app`() {
        every { packageManager.getLaunchIntentForPackage(kioskApp) } returns mockk<Intent>()
        val config = KioskConfig(enabled = true, mainApp = kioskApp)

        kioskManager.configureKioskMode(config)

        verify(exactly = 0) { context.startActivity(any()) }
    }

    @Test
    fun `configureKioskMode fails when not device owner`() {
        every { devicePolicyManager.isDeviceOwnerApp(mdmPackage) } returns false
        val config = KioskConfig(enabled = true, mainApp = kioskApp)

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()?.message).contains("Device Owner")
    }

    @Test
    fun `configureKioskMode works without mainApp`() {
        val config = KioskConfig(enabled = true, mainApp = null)

        val result = kioskManager.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify {
            devicePolicyManager.setLockTaskPackages(
                adminComponent,
                match { it.contains(mdmPackage) && it.size == 1 }
            )
        }
    }

    @Test
    fun `configureKioskMode deduplicates allowed packages`() {
        val config = KioskConfig(
            enabled = true,
            mainApp = kioskApp,
            allowedPackages = listOf(kioskApp, mdmPackage, "com.extra.app")
        )

        kioskManager.configureKioskMode(config)

        verify {
            devicePolicyManager.setLockTaskPackages(
                adminComponent,
                match { packages -> packages.distinct().size == packages.size }
            )
        }
    }

    // ============================================
    // configureKioskMode — SOFT_KIOSK (API 24-27)
    // ============================================

    @Test
    @Config(sdk = [25])
    fun `configureKioskMode on API 25 applies restrictions only`() {
        val restrictionManager = mockk<RestrictionManager>(relaxed = true)
        every { restrictionManager.applyKioskPreset() } returns Result.success(Unit)

        val km = KioskManager.create(context, adminComponent, restrictionManager)
        val config = KioskConfig(enabled = true, mainApp = kioskApp)

        val result = km.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify { restrictionManager.applyKioskPreset() }
        // No persistent DPM state on SOFT_KIOSK
        verify(exactly = 0) { devicePolicyManager.setLockTaskPackages(any(), any()) }
        verify(exactly = 0) { devicePolicyManager.setStatusBarDisabled(any(), any()) }
        verify(exactly = 0) { devicePolicyManager.setKeyguardDisabled(any(), any()) }
    }

    @Test
    @Config(sdk = [28])
    fun `configureKioskMode on API 28 does NOT apply restrictions`() {
        val restrictionManager = mockk<RestrictionManager>(relaxed = true)
        val km = KioskManager.create(context, adminComponent, restrictionManager)
        val config = KioskConfig(enabled = true, mainApp = kioskApp)

        val result = km.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify(exactly = 0) { restrictionManager.applyKioskPreset() }
    }

    @Test
    @Config(sdk = [25])
    fun `configureKioskMode on API 25 fails without RestrictionManager`() {
        val km = KioskManager.create(context, adminComponent)
        val config = KioskConfig(enabled = true, mainApp = kioskApp)

        val result = km.configureKioskMode(config)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()?.message).contains("RestrictionManager is required")
    }

    @Test
    @Config(sdk = [25])
    fun `configureKioskMode on API 25 writes no persistent DPM state even with kiosk flags`() {
        val restrictionManager = mockk<RestrictionManager>(relaxed = true)
        every { restrictionManager.applyKioskPreset() } returns Result.success(Unit)

        val km = KioskManager.create(context, adminComponent, restrictionManager)
        val config = KioskConfig(
            enabled = true,
            mainApp = kioskApp,
            statusBarLocked = true,
            keyguardEnabled = false
        )

        val result = km.configureKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify(exactly = 0) { devicePolicyManager.setLockTaskPackages(any(), any()) }
        verify(exactly = 0) { devicePolicyManager.setStatusBarDisabled(any(), any()) }
        verify(exactly = 0) { devicePolicyManager.setKeyguardDisabled(any(), any()) }
    }

    // ============================================
    // exitKioskMode
    // ============================================

    @Test
    @Config(sdk = [25])
    fun `exitKioskMode on API 25 clears restrictions and DPM state`() {
        val restrictionManager = mockk<RestrictionManager>(relaxed = true)
        every { restrictionManager.clearAllRestrictions() } returns Result.success(Unit)

        val km = KioskManager.create(context, adminComponent, restrictionManager)

        val result = km.exitKioskMode()

        assertThat(result.isSuccess).isTrue()
        verify { restrictionManager.clearAllRestrictions() }
        // Defense-in-depth: clears persistent DPM state even on SOFT_KIOSK
        verify { devicePolicyManager.setLockTaskPackages(adminComponent, emptyArray()) }
        verify { devicePolicyManager.setStatusBarDisabled(adminComponent, false) }
        verify { devicePolicyManager.setKeyguardDisabled(adminComponent, false) }
    }

    @Test
    @Config(sdk = [28])
    fun `exitKioskMode on API 28 resets lock task features`() {
        val restrictionManager = mockk<RestrictionManager>(relaxed = true)
        val km = KioskManager.create(context, adminComponent, restrictionManager)

        val result = km.exitKioskMode()

        assertThat(result.isSuccess).isTrue()
        verify(exactly = 0) { restrictionManager.clearAllRestrictions() }
        verify { devicePolicyManager.setLockTaskFeatures(adminComponent, 0) }
    }

    // ============================================
    // enterKioskMode Safety
    // ============================================

    @Test
    fun `enterKioskMode succeeds when app is launchable`() {
        every { packageManager.getLaunchIntentForPackage(kioskApp) } returns mockk<Intent>(relaxed = true)

        val config = KioskConfig(enabled = true, mainApp = kioskApp)
        val result = kioskManager.enterKioskMode(config)

        assertThat(result.isSuccess).isTrue()
        verify { context.startActivity(any()) }
    }

    @Test
    fun `enterKioskMode fails when app cannot be launched`() {
        every { packageManager.getLaunchIntentForPackage(missingApp) } returns null

        val config = KioskConfig(enabled = true, mainApp = missingApp)
        val result = kioskManager.enterKioskMode(config)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()?.message).contains("Cannot launch")
        verify(exactly = 0) { devicePolicyManager.setLockTaskPackages(any(), any()) }
    }

    @Test
    fun `enterKioskMode fails when mainApp is null`() {
        val config = KioskConfig(enabled = true, mainApp = null)
        val result = kioskManager.enterKioskMode(config)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()?.message).contains("Main app")
    }

    @Test
    fun `enterKioskMode fails when not device owner`() {
        every { devicePolicyManager.isDeviceOwnerApp(mdmPackage) } returns false
        every { packageManager.getLaunchIntentForPackage(kioskApp) } returns mockk<Intent>()

        val config = KioskConfig(enabled = true, mainApp = kioskApp)
        val result = kioskManager.enterKioskMode(config)

        assertThat(result.isFailure).isTrue()
    }

    // ============================================
    // Lock Task Status
    // ============================================

    @Test
    fun `isInLockTaskMode returns true when in lock task`() {
        every { activityManager.lockTaskModeState } returns ActivityManager.LOCK_TASK_MODE_LOCKED
        assertThat(kioskManager.isInLockTaskMode()).isTrue()
    }

    @Test
    fun `isInLockTaskMode returns false when not in lock task`() {
        every { activityManager.lockTaskModeState } returns ActivityManager.LOCK_TASK_MODE_NONE
        assertThat(kioskManager.isInLockTaskMode()).isFalse()
    }

    // ============================================
    // KioskMode Enum
    // ============================================

    @Test
    @Config(sdk = [28])
    fun `kioskMode returns LOCK_TASK on API 28`() {
        assertThat(KioskManager.kioskMode).isEqualTo(KioskManager.KioskMode.LOCK_TASK)
    }

    @Test
    @Config(sdk = [34])
    fun `kioskMode returns LOCK_TASK on API 34`() {
        assertThat(KioskManager.kioskMode).isEqualTo(KioskManager.KioskMode.LOCK_TASK)
    }

    @Test
    @Config(sdk = [25])
    fun `kioskMode returns SOFT_KIOSK on API 25`() {
        assertThat(KioskManager.kioskMode).isEqualTo(KioskManager.KioskMode.SOFT_KIOSK)
    }

    @Test
    @Config(sdk = [24])
    fun `kioskMode returns SOFT_KIOSK on API 24`() {
        assertThat(KioskManager.kioskMode).isEqualTo(KioskManager.KioskMode.SOFT_KIOSK)
    }

    @Test
    @Config(sdk = [27])
    fun `kioskMode returns SOFT_KIOSK on API 27`() {
        assertThat(KioskManager.kioskMode).isEqualTo(KioskManager.KioskMode.SOFT_KIOSK)
    }
}
