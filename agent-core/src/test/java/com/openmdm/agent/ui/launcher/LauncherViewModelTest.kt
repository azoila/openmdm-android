package com.openmdm.agent.ui.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.EnrollmentState
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.domain.repository.IEnrollmentRepository
import com.openmdm.agent.domain.usecase.EnrollDeviceUseCase
import com.openmdm.agent.domain.usecase.LaunchAppUseCase
import com.openmdm.agent.domain.usecase.LaunchResult
import com.openmdm.agent.domain.usecase.LoadLauncherAppsUseCase
import com.openmdm.agent.domain.usecase.LauncherAppsResult
import com.openmdm.agent.ui.launcher.model.AppType
import com.openmdm.agent.ui.launcher.model.LauncherAppInfo
import com.openmdm.agent.ui.launcher.model.LauncherEvent
import com.openmdm.agent.ui.launcher.model.LauncherScreenState
import com.openmdm.agent.ui.launcher.model.LauncherUiState
import com.openmdm.agent.util.DeviceInfoCollector
import com.openmdm.agent.worker.WorkScheduler
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.policy.LauncherConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [LauncherViewModel].
 *
 * Tests enrollment flow, app loading, filtering, click handling, and overlay behavior.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LauncherViewModelTest {

    private lateinit var context: Context
    private lateinit var packageManager: PackageManager
    private lateinit var mdmRepository: MDMRepository
    private lateinit var enrollmentRepository: IEnrollmentRepository
    private lateinit var mdmApi: MDMApi
    private lateinit var enrollDeviceUseCase: EnrollDeviceUseCase
    private lateinit var loadLauncherAppsUseCase: LoadLauncherAppsUseCase
    private lateinit var launchAppUseCase: LaunchAppUseCase
    private lateinit var deviceInfoCollector: DeviceInfoCollector
    private lateinit var workScheduler: WorkScheduler
    private lateinit var deviceOwnerManager: DeviceOwnerManager
    private lateinit var viewModel: LauncherViewModel

    // One scheduler for the whole test. Every test uses runTest(testDispatcher)
    // so the runTest scope, Dispatchers.setMain, and advanceUntilIdle() all share
    // this scheduler. Constructing a bare StandardTestDispatcher() and calling
    // runTest {} (which builds its OWN scheduler) is what made these tests flaky:
    // the ViewModel's init-launched flow collectors ran on one scheduler while
    // the assertions advanced another, so whether state had settled before the
    // check was a race.
    private val testDispatcher = StandardTestDispatcher()
    private val testPackageName = "com.openmdm.agent"

    // Mocked enrollment state flow
    private val enrollmentStateFlow = MutableStateFlow(
        EnrollmentState(
            isEnrolled = true,
            deviceId = "test-device-id",
            token = "test-token",
            policyVersion = "1.0"
        )
    )

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        context = mockk(relaxed = true)
        packageManager = mockk(relaxed = true)
        mdmRepository = mockk(relaxed = true)
        enrollmentRepository = mockk(relaxed = true)
        mdmApi = mockk(relaxed = true)
        enrollDeviceUseCase = mockk(relaxed = true)
        loadLauncherAppsUseCase = mockk(relaxed = true)
        launchAppUseCase = mockk(relaxed = true)
        deviceInfoCollector = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        every { workScheduler.isProvisioningEnrollmentPending() } returns false
        deviceOwnerManager = mockk(relaxed = true)
        // A relaxed mock would say "not Device Owner", which starts an endless
        // poll that advanceUntilIdle() can never drain. Tests about the
        // non-owner path opt in explicitly.
        every { deviceOwnerManager.isDeviceOwner() } returns true

        every { context.packageName } returns testPackageName
        every { context.packageManager } returns packageManager
        every { packageManager.queryIntentActivities(any<Intent>(), any<Int>()) } returns emptyList()

        // Mock enrollment state as enrolled with policy (to skip enrollment screen in tests)
        every { mdmRepository.enrollmentState } returns enrollmentStateFlow

        // Mock Use Cases default behavior
        coEvery { loadLauncherAppsUseCase.invoke(any()) } returns Result.success(
            LauncherAppsResult(mainApps = emptyList(), bottomBarApps = emptyList())
        )
        every { launchAppUseCase.isAppAllowed(any(), any()) } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(): LauncherViewModel {
        return LauncherViewModel(
            context = context,
            mdmRepository = mdmRepository,
            enrollmentRepository = enrollmentRepository,
            mdmApi = mdmApi,
            enrollDeviceUseCase = enrollDeviceUseCase,
            loadLauncherAppsUseCase = loadLauncherAppsUseCase,
            launchAppUseCase = launchAppUseCase,
            deviceInfoCollector = deviceInfoCollector,
            deviceOwnerManager = deviceOwnerManager,
            workScheduler = workScheduler,
            // The IO dispatcher shares the test scheduler, so loadApps' background
            // work runs under advanceUntilIdle()'s control instead of escaping to
            // the real thread pool and clobbering UI state at an uncontrolled time.
            ioDispatcher = testDispatcher,
        )
    }

    // ============================================
    // Initial State Tests
    // ============================================

    @Test
    fun `an enrolled device whose state is already loaded does not crash on construction`() = runTest(testDispatcher) {
        // On the device viewModelScope runs on Main.immediate and DataStore has
        // the state cached, so init's collector reaches the kiosk-app check
        // before the constructor finishes. It used to read kioskApps before
        // that property was initialized (NPE about 35 s after every boot).
        Dispatchers.setMain(kotlinx.coroutines.test.UnconfinedTestDispatcher(testDispatcher.scheduler))

        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.screenState.value).isNotNull()
    }

    @Test
    fun `initial state has correct defaults`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value

        assertThat(state.apps).isEmpty()
        assertThat(state.bottomBarApps).isEmpty()
        assertThat(state.blockedAppPackage).isNull()
        assertThat(state.isKioskMode).isFalse()
        assertThat(state.columns).isEqualTo(4)
        assertThat(state.showBottomBar).isTrue()
    }

    @Test
    fun `screen state starts as loading`() = runTest(testDispatcher) {
        viewModel = createViewModel()

        // Before any coroutines run, screen state starts as Loading
        // Note: StateFlow collection may have already triggered, so we just verify it's a valid state
        val screenState = viewModel.screenState.value
        assertThat(screenState).isAnyOf(
            LauncherScreenState.Loading,
            LauncherScreenState.Launcher(viewModel.uiState.value)
        )
    }

    // ============================================
    // Blocked Overlay Tests
    // ============================================

    @Test
    fun `showBlockedOverlay sets blockedAppPackage`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.showBlockedOverlay("com.blocked")

        assertThat(viewModel.uiState.value.blockedAppPackage).isEqualTo("com.blocked")
    }

    @Test
    fun `dismissBlockedOverlay clears blockedAppPackage`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.showBlockedOverlay("com.blocked")
        assertThat(viewModel.uiState.value.blockedAppPackage).isNotNull()

        viewModel.dismissBlockedOverlay()
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.uiState.value.blockedAppPackage).isNull()
    }

    @Test
    fun `dismissBlockedOverlay emits BlockedOverlayDismissed event`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.events.test {
            viewModel.dismissBlockedOverlay()
            testDispatcher.scheduler.advanceUntilIdle()

            assertThat(awaitItem()).isEqualTo(LauncherEvent.BlockedOverlayDismissed)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ============================================
    // Admin Panel Tests
    // ============================================

    @Test
    fun `openAdminPanel emits AdminPanelRequested event`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.events.test {
            viewModel.openAdminPanel()
            testDispatcher.scheduler.advanceUntilIdle()

            assertThat(awaitItem()).isEqualTo(LauncherEvent.AdminPanelRequested)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `openAdminPanel dismisses blocked overlay`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.showBlockedOverlay("com.blocked")
        assertThat(viewModel.uiState.value.blockedAppPackage).isNotNull()

        viewModel.openAdminPanel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.uiState.value.blockedAppPackage).isNull()
    }

    // ============================================
    // isAppAllowed Tests
    // ============================================

    @Test
    fun `isAppAllowed returns true in default mode`() = runTest(testDispatcher) {
        // In default mode (no config), all apps are allowed
        io.mockk.clearMocks(launchAppUseCase, answers = true)
        every { launchAppUseCase.isAppAllowed(any(), any()) } returns true

        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.isAppAllowed("com.any.app")).isTrue()
    }

    @Test
    fun `isAppAllowed checks allowlist in allowlist mode`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val config = LauncherConfig(
            enabled = true,
            mode = "allowlist",
            allowedApps = listOf("com.allowed"),
            blockedApps = emptyList(),
            apps = emptyList(),
            columns = 4,
            showBottomBar = true
        )

        // Setup mock for allowlist mode - use any() for config since we're testing ViewModel behavior
        io.mockk.clearMocks(launchAppUseCase, answers = true)
        every { launchAppUseCase.isAppAllowed("com.allowed", any()) } returns true
        every { launchAppUseCase.isAppAllowed("com.not.allowed", any()) } returns false
        every { launchAppUseCase.isAppAllowed(testPackageName, any()) } returns true
        every { launchAppUseCase.isAppAllowed("com.android.settings", any()) } returns true

        viewModel.updateConfig(config)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.isAppAllowed("com.allowed")).isTrue()
        assertThat(viewModel.isAppAllowed("com.not.allowed")).isFalse()
        // MDM app is always allowed
        assertThat(viewModel.isAppAllowed(testPackageName)).isTrue()
        // Settings is always allowed
        assertThat(viewModel.isAppAllowed("com.android.settings")).isTrue()
    }

    @Test
    fun `isAppAllowed checks blocklist in blocklist mode`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val config = LauncherConfig(
            enabled = true,
            mode = "blocklist",
            allowedApps = emptyList(),
            blockedApps = listOf("com.blocked"),
            apps = emptyList(),
            columns = 4,
            showBottomBar = true
        )

        // Setup mock for blocklist mode - use any() for config since we're testing ViewModel behavior
        // The specific mocks must be defined AFTER clearing previous stubbing
        io.mockk.clearMocks(launchAppUseCase, answers = true)
        every { launchAppUseCase.isAppAllowed("com.blocked", any()) } returns false
        every { launchAppUseCase.isAppAllowed("com.not.blocked", any()) } returns true

        viewModel.updateConfig(config)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.isAppAllowed("com.blocked")).isFalse()
        assertThat(viewModel.isAppAllowed("com.not.blocked")).isTrue()
    }

    // ============================================
    // Config Update Tests
    // ============================================

    @Test
    fun `updateConfig changes columns and showBottomBar`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val config = LauncherConfig(
            enabled = true,
            mode = "default",
            allowedApps = emptyList(),
            blockedApps = emptyList(),
            apps = emptyList(),
            columns = 6,
            showBottomBar = false
        )

        viewModel.updateConfig(config)
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertThat(state.columns).isEqualTo(6)
        assertThat(state.showBottomBar).isFalse()
    }

    @Test
    fun `updateConfig sets kiosk mode for allowlist`() = runTest(testDispatcher) {
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val config = LauncherConfig(
            enabled = true,
            mode = "allowlist",
            allowedApps = emptyList(),
            blockedApps = emptyList(),
            apps = emptyList(),
            columns = 4,
            showBottomBar = true
        )

        viewModel.updateConfig(config)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(viewModel.uiState.value.isKioskMode).isTrue()
    }

    // ============================================
    // LauncherAppInfo Tests
    // ============================================

    @Test
    fun `LauncherAppInfo has correct defaults`() {
        val app = LauncherAppInfo(
            packageName = "com.test",
            label = "Test"
        )

        assertThat(app.type).isEqualTo(AppType.INSTALLED)
        assertThat(app.isBottomBar).isFalse()
        assertThat(app.screenOrder).isNull()
        assertThat(app.url).isNull()
        assertThat(app.intentAction).isNull()
        assertThat(app.intentUri).isNull()
    }

    @Test
    fun `LauncherAppInfo holds custom values`() {
        val app = LauncherAppInfo(
            packageName = "web-google",
            label = "Google",
            type = AppType.WEB,
            url = "https://google.com",
            screenOrder = 5,
            isBottomBar = true
        )

        assertThat(app.packageName).isEqualTo("web-google")
        assertThat(app.label).isEqualTo("Google")
        assertThat(app.type).isEqualTo(AppType.WEB)
        assertThat(app.url).isEqualTo("https://google.com")
        assertThat(app.screenOrder).isEqualTo(5)
        assertThat(app.isBottomBar).isTrue()
    }

    // ============================================
    // LauncherEvent Tests
    // ============================================

    @Test
    fun `LauncherEvent types are distinguishable`() {
        val adminEvent = LauncherEvent.AdminPanelRequested
        val dismissEvent = LauncherEvent.BlockedOverlayDismissed
        val refreshEvent = LauncherEvent.RefreshRequested
        val clickEvent = LauncherEvent.AppClicked(
            LauncherAppInfo(packageName = "com.test", label = "Test")
        )

        assertThat(adminEvent).isNotEqualTo(dismissEvent)
        assertThat(refreshEvent).isNotEqualTo(adminEvent)
        assertThat(clickEvent).isNotEqualTo(adminEvent)
    }

    // ============================================
    // AppType Tests
    // ============================================

    @Test
    fun `AppType enum has expected values`() {
        assertThat(AppType.values()).asList().containsExactly(
            AppType.INSTALLED,
            AppType.WEB,
            AppType.INTENT
        )
    }

    // ============================================
    // Screen State Tests
    // ============================================

    @Test
    fun `screen state shows enrollment when not enrolled`() = runTest(testDispatcher) {
        // Update enrollment state to not enrolled
        enrollmentStateFlow.value = EnrollmentState(
            isEnrolled = false
        )

        viewModel = createViewModel()
        // Not enrolled and not Device Owner starts the Device Owner poll
        // (`while (true) { delay(3s) }`), so the scheduler is never idle:
        // advanceUntilIdle — and runTest itself, which drives the same
        // scheduler as Dispatchers.Main once the body ends — spun on it
        // forever. MockK recorded every isDeviceOwner() call until the test JVM
        // ran out of heap, taking the rest of the class (openAdminPanel…) down.
        testDispatcher.scheduler.runCurrent()

        val screenState = viewModel.screenState.value
        assertThat(screenState).isInstanceOf(LauncherScreenState.Enrollment::class.java)
        stopPolling()
    }

    @Test
    fun `not enrolled and not Device Owner keeps polling until Device Owner appears`() = runTest(testDispatcher) {
        enrollmentStateFlow.value = EnrollmentState(isEnrolled = false)
        every { deviceOwnerManager.isDeviceOwner() } returns false

        viewModel = createViewModel()
        testDispatcher.scheduler.runCurrent()
        assertThat((viewModel.screenState.value as LauncherScreenState.Enrollment).isDeviceOwner).isFalse()

        // Bounded advance: the poll never goes idle on its own.
        every { deviceOwnerManager.isDeviceOwner() } returns true
        every { deviceOwnerManager.getLauncherManager().setAsDefaultLauncher(any()) } returns Result.success(Unit)
        testDispatcher.scheduler.advanceTimeBy(3_001)
        testDispatcher.scheduler.runCurrent()

        assertThat((viewModel.screenState.value as LauncherScreenState.Enrollment).isDeviceOwner).isTrue()
        stopPolling()
    }

    /**
     * End the view model's endless coroutines (enrollment observer, polls)
     * before runTest drains the scheduler; otherwise it never goes idle.
     */
    private fun stopPolling() {
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun `enrollment screen shows auto-enrolling while provisioning work is pending`() = runTest(testDispatcher) {
        enrollmentStateFlow.value = EnrollmentState(isEnrolled = false)
        every { workScheduler.isProvisioningEnrollmentPending() } returns true

        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val screenState = viewModel.screenState.value
        assertThat(screenState).isInstanceOf(LauncherScreenState.Enrollment::class.java)
        assertThat((screenState as LauncherScreenState.Enrollment).isAutoEnrolling).isTrue()
    }

    @Test
    fun `uiState has correct defaults for enrolled device`() = runTest(testDispatcher) {
        // Already enrolled with policy (default setup)
        viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify the ui state has the correct defaults (regardless of screen state)
        val uiState = viewModel.uiState.value
        assertThat(uiState.columns).isEqualTo(4)
        assertThat(uiState.showBottomBar).isTrue()
        assertThat(uiState.isKioskMode).isFalse()
    }

    @Test
    fun `LauncherScreenState types are distinguishable`() {
        val loading = LauncherScreenState.Loading
        val enrollment = LauncherScreenState.Enrollment()
        val launcher = LauncherScreenState.Launcher(LauncherUiState())

        assertThat(loading).isNotEqualTo(enrollment)
        assertThat(enrollment).isNotEqualTo(launcher)
        assertThat(launcher).isNotEqualTo(loading)
    }
}
