package com.openmdm.agent.service

import com.openmdm.agent.kiosk.KioskApps
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.agent.worker.WorkScheduler
import com.openmdm.library.device.KioskManager
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [DeviceCleanupHelper].
 *
 * Pure Kotlin tests — no Robolectric needed since DeviceCleanupHelper
 * has no Android lifecycle dependencies.
 */
class DeviceCleanupHelperTest {

    private lateinit var deviceOwnerManager: DeviceOwnerManager
    private lateinit var mdmRepository: MDMRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var kioskManager: KioskManager
    private lateinit var helper: DeviceCleanupHelper

    @Before
    fun setUp() {
        deviceOwnerManager = mockk(relaxed = true)
        mdmRepository = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        kioskManager = mockk(relaxed = true)

        every { deviceOwnerManager.getKioskManager() } returns kioskManager
        every { deviceOwnerManager.uninstallAppSilently(any()) } returns Result.success(Unit)
        every { deviceOwnerManager.clearDeviceOwner() } returns Result.success(Unit)
        coEvery { mdmRepository.clearEnrollment() } just runs

        helper = DeviceCleanupHelper(
            deviceOwnerManager, mdmRepository, workScheduler,
            KioskApps(listOf("com.example.kiosk", "com.example.kiosk.staging", "com.example.kiosk.dev")),
        )
    }

    // ============================================
    // performUnenrollCleanup
    // ============================================

    @Test
    fun `unenroll - calls uninstallAppSilently for all 3 kiosk app packages`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.staging") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") }
    }

    @Test
    fun `unenroll - calls clearEnrollment`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        coVerify(exactly = 1) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `unenroll - calls cancelAllWork`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        verify(exactly = 1) { workScheduler.cancelAllWork() }
    }

    @Test
    fun `unenroll - does NOT call clearDeviceOwner`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        verify(exactly = 0) { deviceOwnerManager.clearDeviceOwner() }
    }

    @Test
    fun `unenroll - does NOT call clearPersistentDpmState`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        verify(exactly = 0) { kioskManager.clearPersistentDpmState() }
    }

    @Test
    fun `unenroll - continues uninstalls if one package fails`() = runTest {
        every { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") } throws RuntimeException("fail")

        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerUnenrollCommand("test-cmd-unenroll"))

        // Should still attempt remaining packages
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.staging") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") }
        // Should still complete remaining cleanup
        coVerify(exactly = 1) { mdmRepository.clearEnrollment() }
        verify(exactly = 1) { workScheduler.cancelAllWork() }
    }

    // ============================================
    // performFreeDeviceCleanup
    // ============================================

    @Test
    fun `freeDevice - calls clearPersistentDpmState`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        verify(exactly = 1) { kioskManager.clearPersistentDpmState() }
    }

    @Test
    fun `freeDevice - calls uninstallAppSilently for all 3 kiosk app packages`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.staging") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") }
    }

    @Test
    fun `freeDevice - calls clearDeviceOwner after uninstalls`() = runTest {
        val callOrder = mutableListOf<String>()

        every { deviceOwnerManager.uninstallAppSilently(any()) } answers {
            callOrder.add("uninstall:${firstArg<String>()}")
            Result.success(Unit)
        }
        every { deviceOwnerManager.clearDeviceOwner() } answers {
            callOrder.add("clearDeviceOwner")
            Result.success(Unit)
        }

        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        assertThat(callOrder).containsAtLeast(
            "uninstall:com.example.kiosk",
            "uninstall:com.example.kiosk.staging",
            "uninstall:com.example.kiosk.dev",
            "clearDeviceOwner"
        )
        // clearDeviceOwner must come AFTER all uninstalls
        val clearIdx = callOrder.indexOf("clearDeviceOwner")
        val lastUninstallIdx = callOrder.indexOfLast { it.startsWith("uninstall:") }
        assertThat(clearIdx).isGreaterThan(lastUninstallIdx)
    }

    @Test
    fun `freeDevice - calls clearEnrollment`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        coVerify(exactly = 1) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `freeDevice - calls cancelAllWork`() = runTest {
        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        verify(exactly = 1) { workScheduler.cancelAllWork() }
    }

    @Test
    fun `freeDevice - continues cleanup if clearPersistentDpmState throws`() = runTest {
        every { kioskManager.clearPersistentDpmState() } throws RuntimeException("DPM error")

        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        // Should still continue with rest of cleanup
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") }
        verify(exactly = 1) { deviceOwnerManager.clearDeviceOwner() }
        coVerify(exactly = 1) { mdmRepository.clearEnrollment() }
        verify(exactly = 1) { workScheduler.cancelAllWork() }
    }

    @Test
    fun `freeDevice - continues cleanup if clearDeviceOwner fails`() = runTest {
        every { deviceOwnerManager.clearDeviceOwner() } returns Result.failure(SecurityException("not owner"))

        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        // Should still complete remaining cleanup
        coVerify(exactly = 1) { mdmRepository.clearEnrollment() }
        verify(exactly = 1) { workScheduler.cancelAllWork() }
    }

    @Test
    fun `freeDevice - continues uninstalls if one package fails`() = runTest {
        every { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.staging") } throws RuntimeException("fail")

        helper.authorizedCleanup(DeviceCleanupHelper.CleanupReason.ServerFreeDeviceCommand("test-cmd-free"))

        // Should still attempt remaining packages and continue cleanup
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") }
        verify(exactly = 1) { deviceOwnerManager.clearDeviceOwner() }
    }

    // ============================================
    // uninstallKioskApps
    // ============================================

    @Test
    fun `uninstallKioskApps - attempts all 3 packages`() {
        helper.uninstallKioskApps()

        verify(exactly = 3) { deviceOwnerManager.uninstallAppSilently(any()) }
    }

    @Test
    fun `uninstallKioskApps - does not throw when one fails`() {
        every { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") } throws RuntimeException("fail")

        // Should not throw
        helper.uninstallKioskApps()

        // Should still have attempted all 3
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.staging") }
        verify(exactly = 1) { deviceOwnerManager.uninstallAppSilently("com.example.kiosk.dev") }
    }
}
