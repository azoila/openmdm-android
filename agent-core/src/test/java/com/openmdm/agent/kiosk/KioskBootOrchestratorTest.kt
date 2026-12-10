package com.openmdm.agent.kiosk

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.EnrollmentState
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.device.KioskManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [KioskBootOrchestrator].
 *
 * This is the most critical test class — it validates every safety path
 * that prevents device bricking during kiosk boot recovery.
 *
 * Each test verifies that the orchestrator correctly:
 * - Returns Skip with appropriate reason for failure cases
 * - Returns Ready with correct config only when ALL safety checks pass
 * - Never directly enters kiosk mode or calls setLockTaskPackages
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KioskBootOrchestratorTest {

    private lateinit var context: Context
    private lateinit var mdmRepository: MDMRepository
    private lateinit var deviceOwnerManager: DeviceOwnerManager
    private lateinit var kioskManager: KioskManager
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var orchestrator: KioskBootOrchestrator

    private val kioskApp = "com.example.kiosk"
    private val stagingVariant = "com.example.kiosk.staging"

    // Valid kiosk policy JSON
    private val kioskPolicyJson = """
        {
            "kioskMode": true,
            "mainApp": "$kioskApp",
            "kioskPackages": ["$kioskApp"],
            "allowedApps": ["$kioskApp", "$stagingVariant"],
            "kioskHome": false,
            "kioskRecents": false,
            "kioskNotifications": false,
            "lockStatusBar": true,
            "immersiveMode": true
        }
    """.trimIndent()

    private val nonKioskPolicyJson = """
        {
            "kioskMode": false
        }
    """.trimIndent()

    private val noMainAppPolicyJson = """
        {
            "kioskMode": true
        }
    """.trimIndent()

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        mdmRepository = mockk(relaxed = true)
        deviceOwnerManager = mockk(relaxed = true)
        kioskManager = mockk(relaxed = true)
        connectivityManager = mockk(relaxed = true)

        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { deviceOwnerManager.getKioskManager() } returns kioskManager
        every { deviceOwnerManager.isDeviceOwner() } returns true

        // Default: network available immediately
        val network = mockk<Network>()
        val capabilities = mockk<NetworkCapabilities>()
        every { connectivityManager.activeNetwork } returns network
        every { connectivityManager.getNetworkCapabilities(network) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true

        orchestrator = KioskBootOrchestrator(context, mdmRepository, deviceOwnerManager)
    }

    // ============================================
    // Enrollment Check Tests
    // ============================================

    @Test
    fun `skip when device not enrolled`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = false)
        )

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("not_enrolled")
    }

    // ============================================
    // Policy Check Tests
    // ============================================

    @Test
    fun `skip when no policy settings found`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns null

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("no_policy")
    }

    @Test
    fun `skip when policy JSON is invalid`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns "not valid json {"

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("policy_parse_error")
    }

    @Test
    fun `skip when kiosk mode disabled in policy`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns nonKioskPolicyJson

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("kiosk_disabled")
    }

    @Test
    fun `skip when no main app configured`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns noMainAppPolicyJson

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("no_main_app")
    }

    // ============================================
    // App Verification Tests
    // ============================================

    @Test
    fun `skip when kiosk app not installed and no variants`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(any()) } returns false

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("app_not_installed")
    }

    @Test
    fun `ready when main app is launchable`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
        val ready = result as KioskBootResult.Ready
        assertThat(ready.appPackage).isEqualTo(kioskApp)
        assertThat(ready.kioskConfig.mainApp).isEqualTo(kioskApp)
    }

    @Test
    fun `skip while a technician has the screen unlocked on site`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        com.openmdm.agent.unlock.LocalUnlockSessionState.set(true)
        try {
            // HOME during the session must not re-lock the screen.
            val result = orchestrator.orchestrateSafeKioskEntry(isBootRestore = false)
            assertThat((result as KioskBootResult.Skip).reason).isEqualTo("local_unlock")
        } finally {
            com.openmdm.agent.unlock.LocalUnlockSessionState.set(false)
        }
        assertThat(orchestrator.orchestrateSafeKioskEntry(isBootRestore = false))
            .isInstanceOf(KioskBootResult.Ready::class.java)
    }

    @Test
    fun `ready with staging variant when main app not installed`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        // Main app not launchable, but staging variant is
        every { kioskManager.canLaunchPackage(kioskApp) } returns false
        every { kioskManager.canLaunchPackage(stagingVariant) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
        val ready = result as KioskBootResult.Ready
        assertThat(ready.appPackage).isEqualTo(stagingVariant)
        assertThat(ready.kioskConfig.mainApp).isEqualTo(stagingVariant)
    }

    @Test
    fun `variant fallback only matches packages starting with mainApp dot`() = runTest {
        // A package like "com.example.kioskXYZ" should NOT match as a variant
        // of "com.example.kiosk" — only "com.example.kiosk.something" should
        val policyWithWrongVariant = """
            {
                "kioskMode": true,
                "mainApp": "$kioskApp",
                "allowedApps": ["com.example.kioskXYZ"]
            }
        """.trimIndent()

        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns policyWithWrongVariant
        every { kioskManager.canLaunchPackage(kioskApp) } returns false
        every { kioskManager.canLaunchPackage("com.example.kioskXYZ") } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        // Should NOT match the wrong variant
        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("app_not_installed")
    }

    // ============================================
    // Device Owner Tests
    // ============================================

    @Test
    fun `skip when not device owner (system not ready)`() = runTest {
        // When not device owner, waitForSystemReady() times out because
        // isDeviceOwner() is the DPM readiness probe. This is correct:
        // if we're not device owner, kiosk operations are impossible.
        every { deviceOwnerManager.isDeviceOwner() } returns false

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("system_not_ready")
    }

    // ============================================
    // Network Wait Tests
    // ============================================

    @Test
    fun `proceeds when network available immediately`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
    }

    @Test
    fun `proceeds with cached policy when no network`() = runTest {
        // No network at all — orchestrator should still proceed after timeout
        every { connectivityManager.activeNetwork } returns null
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        // Should still succeed with cached policy (soft network timeout)
        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
    }

    // ============================================
    // KioskConfig Correctness Tests
    // ============================================

    @Test
    fun `ready result contains correct kiosk config from policy`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry() as KioskBootResult.Ready

        assertThat(result.kioskConfig.enabled).isTrue()
        assertThat(result.kioskConfig.statusBarLocked).isTrue()
        assertThat(result.kioskConfig.immersiveMode).isTrue()
        assertThat(result.kioskConfig.homeEnabled).isFalse()
        assertThat(result.kioskConfig.recentsEnabled).isFalse()
    }

    // ============================================
    // Constants Tests
    // ============================================

    @Test
    fun `network timeout is at least 15 seconds`() {
        assertThat(KioskBootOrchestrator.NETWORK_TIMEOUT_MS).isAtLeast(15_000L)
    }

    @Test
    fun `max retries is positive`() {
        assertThat(KioskBootOrchestrator.MAX_KIOSK_RETRIES).isGreaterThan(0)
    }

    @Test
    fun `watchdog timeout is at least 10 seconds`() {
        assertThat(KioskBootOrchestrator.WATCHDOG_MS).isAtLeast(10_000L)
    }

    // ============================================
    // Stale DPM State Clearing Tests
    // ============================================

    @Test
    fun `clears stale DPM state after system readiness check`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        orchestrator.orchestrateSafeKioskEntry()

        verify { kioskManager.clearPersistentDpmState() }
    }

    @Test
    fun `does not clear stale state when not device owner`() = runTest {
        every { deviceOwnerManager.isDeviceOwner() } returns false

        val result = orchestrator.orchestrateSafeKioskEntry()

        // Not device owner → waitForSystemReady fails → skip before clearing
        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        verify(exactly = 0) { kioskManager.clearPersistentDpmState() }
    }

    @Test
    fun `continues orchestration even if clearing stale state fails`() = runTest {
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true
        every { kioskManager.clearPersistentDpmState() } throws SecurityException("test failure")

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
    }

    // ============================================
    // System Readiness Tests (waitForSystemReady)
    // ============================================

    @Test
    fun `system ready when isDeviceOwner returns true immediately`() = runTest {
        // Default setup: isDeviceOwner() returns true
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
    }

    @Test
    fun `system ready after DPM becomes available on retry`() = runTest {
        // First call: false (waitForSystemReady probe). Second+: true
        every { deviceOwnerManager.isDeviceOwner() } returnsMany listOf(false, true)
        every { mdmRepository.enrollmentState } returns flowOf(
            EnrollmentState(isEnrolled = true)
        )
        coEvery { mdmRepository.getPolicySettingsJson() } returns kioskPolicyJson
        every { kioskManager.canLaunchPackage(kioskApp) } returns true

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Ready::class.java)
    }

    @Test
    fun `system not ready when DPM always throws exception`() = runTest {
        every { deviceOwnerManager.isDeviceOwner() } throws
            IllegalStateException("DPM not initialized")

        val result = orchestrator.orchestrateSafeKioskEntry()

        assertThat(result).isInstanceOf(KioskBootResult.Skip::class.java)
        assertThat((result as KioskBootResult.Skip).reason).isEqualTo("system_not_ready")
    }

    // ============================================
    // waitForLockTaskPermitted Tests
    // ============================================

    @Test
    fun `waitForLockTaskPermitted returns true when permitted immediately`() = runTest {
        every { context.packageName } returns "com.openmdm.agent"
        every { kioskManager.isPackageAllowedInLockTask("com.openmdm.agent") } returns true

        val result = orchestrator.waitForLockTaskPermitted()

        assertThat(result).isTrue()
    }

    @Test
    fun `waitForLockTaskPermitted returns true after delay`() = runTest {
        every { context.packageName } returns "com.openmdm.agent"
        // First call: not permitted. Second: permitted.
        every { kioskManager.isPackageAllowedInLockTask("com.openmdm.agent") } returnsMany
            listOf(false, true)

        val result = orchestrator.waitForLockTaskPermitted()

        assertThat(result).isTrue()
    }

    @Test
    fun `waitForLockTaskPermitted returns false after timeout`() = runTest {
        every { context.packageName } returns "com.openmdm.agent"
        every { kioskManager.isPackageAllowedInLockTask("com.openmdm.agent") } returns false

        val result = orchestrator.waitForLockTaskPermitted()

        assertThat(result).isFalse()
    }
}
