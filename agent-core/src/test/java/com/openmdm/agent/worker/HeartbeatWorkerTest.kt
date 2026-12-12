package com.openmdm.agent.worker

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.*
import com.openmdm.agent.util.DeviceInfoCollector
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Response
import java.io.IOException

/**
 * Unit tests for [HeartbeatWorker].
 *
 * Tests heartbeat sending, token refresh, command processing, and error handling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HeartbeatWorkerTest {

    private lateinit var context: Context
    private lateinit var mdmApi: MDMApi
    private lateinit var mdmRepository: MDMRepository
    private lateinit var deviceInfoCollector: DeviceInfoCollector
    private val localUnlockManager: com.openmdm.agent.unlock.LocalUnlockManager = io.mockk.mockk(relaxed = true)

    private val testDeviceId = "test-device-123"
    private val testToken = "test-jwt-token"
    private val testRefreshToken = "test-refresh-token"
    private val testPolicyVersion = "1.0"

    private val enrolledState = EnrollmentState(
        isEnrolled = true,
        deviceId = testDeviceId,
        enrollmentId = "enroll-456",
        token = testToken,
        refreshToken = testRefreshToken,
        serverUrl = "https://api.test.com",
        policyVersion = testPolicyVersion,
        lastSync = System.currentTimeMillis()
    )

    private val notEnrolledState = EnrollmentState(
        isEnrolled = false
    )

    private val testHeartbeatData = DeviceInfoCollector.HeartbeatData(
        batteryLevel = 75,
        isCharging = true,
        batteryHealth = "good",
        storageUsed = 10_000_000_000L,
        storageTotal = 64_000_000_000L,
        memoryUsed = 2_000_000_000L,
        memoryTotal = 4_000_000_000L,
        networkType = "wifi",
        networkName = "TestNetwork",
        signalStrength = -50,
        ipAddress = "192.168.1.100",
        location = null,
        installedApps = listOf(
            DeviceInfoCollector.InstalledAppInfo("com.test.app", "1.0", 1)
        ),
        runningApps = listOf("com.test.app"),
        isRooted = false,
        isEncrypted = true,
        screenLockEnabled = true,
        agentVersion = "1.0.0"
    )

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        mdmApi = mockk(relaxed = true)
        mdmRepository = mockk(relaxed = true)
        deviceInfoCollector = mockk(relaxed = true)

        coEvery { deviceInfoCollector.collectHeartbeatData() } returns testHeartbeatData
    }

    /** Wrap a [HeartbeatResponse] in a happy-path agent-protocol v2 envelope. */
    private fun okEnvelope(body: HeartbeatResponse): AgentEnvelope<HeartbeatResponse> =
        AgentEnvelope(ok = true, action = "none", data = body, message = null)

    /** Build a failure envelope carrying one of the non-`none` actions. */
    private fun failEnvelope(action: String, message: String? = null): AgentEnvelope<HeartbeatResponse> =
        AgentEnvelope(ok = false, action = action, data = null, message = message)

    @After
    fun tearDown() {
        unmockkAll()
    }

    // ============================================
    // Success Cases
    // ============================================

    @Test
    fun `heartbeat succeeds when enrolled and server returns 200`() = runTest {
        // Setup
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = null,
                policyUpdate = null,
                message = null,
                tokenRenewal = null
            ))
        )

        // Execute
        val worker = createWorker()
        val result = worker.doWork()

        // Verify
        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        coVerify { mdmRepository.updateLastSync() }
    }

    @Test
    fun `heartbeat processes pending commands from response`() = runTest {
        val pendingCommand = CommandResponse(
            id = "cmd-123",
            type = "installApp",
            payload = mapOf("url" to "https://example.com/app.apk"),
            status = "pending",
            createdAt = "2024-01-01T00:00:00Z"
        )

        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = listOf(pendingCommand),
                policyUpdate = null,
                message = null,
                tokenRenewal = null
            ))
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        // Note: Command processing is delegated to MDMService via intent
    }

    @Test
    fun `a policy not applied yet is handed to the service and its version is not recorded`() = runTest {
        val policyUpdate = PolicyResponse(
            id = "policy-1",
            name = "Test Policy",
            version = "2",
            settings = mapOf("kioskMode" to true)
        )
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmRepository.getAppliedPolicyFingerprint() } returns "fingerprint-of-v1"
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = null,
                policyUpdate = policyUpdate,
                message = null,
                tokenRenewal = null
            ))
        )

        val result = createWorker().doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        coVerify(exactly = 0) { mdmRepository.updatePolicyVersion(any()) }
        coVerify(exactly = 0) { mdmRepository.markPolicyApplied(any(), any()) }
        val started = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
        assertThat(started.action).isEqualTo(com.openmdm.agent.service.MDMService.ACTION_APPLY_POLICY)
        val handed = com.google.gson.Gson().fromJson(
            started.getStringExtra(com.openmdm.agent.service.MDMService.EXTRA_POLICY),
            PolicyResponse::class.java
        )
        assertThat(handed.version).isEqualTo("2")
        assertThat(handed.settings["kioskMode"]).isEqualTo(true)
    }

    @Test
    fun `the policy already applied is not handed over again`() = runTest {
        val policyUpdate = PolicyResponse(
            id = "policy-1",
            name = "Test Policy",
            version = "2",
            settings = mapOf("kioskMode" to true, "heartbeatInterval" to 60.0)
        )
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmRepository.getAppliedPolicyFingerprint() } returns
            com.openmdm.agent.policy.PolicyFingerprint.of("2", mapOf("heartbeatInterval" to 60, "kioskMode" to true))
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = null,
                policyUpdate = policyUpdate,
                message = null,
                tokenRenewal = null
            ))
        )

        createWorker().doWork()

        assertThat(org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedService).isNull()
        coVerify(exactly = 0) { mdmRepository.updatePolicyVersion(any()) }
    }

    // ============================================
    // Not Enrolled Cases
    // ============================================

    @Test
    fun `heartbeat returns success when device not enrolled`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns notEnrolledState

        val worker = createWorker()
        val result = worker.doWork()

        // Should succeed silently - no heartbeat needed when not enrolled
        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        coVerify(exactly = 0) { mdmApi.heartbeat(any(), any()) }
    }

    @Test
    fun `heartbeat returns success when token is null`() = runTest {
        val stateWithoutToken = enrolledState.copy(token = null)
        coEvery { mdmRepository.getEnrollmentState() } returns stateWithoutToken

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        coVerify(exactly = 0) { mdmApi.heartbeat(any(), any()) }
    }

    // ============================================
    // Token Expiration and Refresh Tests
    // ============================================

    // ============================================
    // Phase 1 + 2a invariant tests:
    //   The agent NEVER calls `clearEnrollment` in response to transport
    //   errors or wire-protocol failure envelopes. Local state is only
    //   destructible via the authorized server-command path. Everything
    //   the heartbeat worker sees is at most a retry.
    // ============================================

    @Test
    fun `reauth envelope attempts token refresh and retries`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            failEnvelope("reauth", "Invalid or expired token")
        )
        coEvery { mdmApi.refreshToken(any()) } returns Response.success(
            TokenResponse(
                token = "new-token",
                refreshToken = "new-refresh",
                expiresAt = null
            )
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        coVerify { mdmApi.refreshToken(RefreshTokenRequest(testRefreshToken)) }
        coVerify { mdmRepository.updateToken("new-token", "new-refresh") }
        // Critical: local state MUST NOT be touched.
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `reauth envelope with failed refresh still retries and preserves state`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            failEnvelope("reauth", "Token expired")
        )
        coEvery { mdmApi.refreshToken(any()) } returns Response.error(
            401,
            "Invalid refresh token".toResponseBody()
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        // Critical: refresh failure MUST NOT clear enrollment.
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `reauth envelope without refresh token still retries and preserves state`() = runTest {
        val stateWithoutRefreshToken = enrolledState.copy(refreshToken = null)
        coEvery { mdmRepository.getEnrollmentState() } returns stateWithoutRefreshToken
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            failEnvelope("reauth")
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        // Critical: missing refresh token MUST NOT clear enrollment.
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    // ============================================
    // Network Error Cases
    // ============================================

    @Test
    fun `heartbeat retries on IOException`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } throws IOException("Network error")

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun `heartbeat retries on 5xx server error`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.error(
            503,
            "Service Unavailable".toResponseBody()
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun `heartbeat retries on transport-level 4xx instead of failing`() = runTest {
        // Phase 1 + 2a: a raw transport 4xx can only come from a broken
        // LB / misconfigured gateway, not from the wire protocol itself.
        // Treat it as a transient failure and retry; NEVER wipe state.
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.error(
            400,
            "Bad Request".toResponseBody()
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `unenroll envelope retries and preserves local state`() = runTest {
        // Phase 1 invariant: action=unenroll from the server is a HINT,
        // not a command. The only path that can destroy local state is
        // the authorized custom-command path through DeviceCleanupHelper.
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            failEnvelope("unenroll", "Device is unenrolled")
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        // Critical: unenroll envelope MUST NOT clear local state.
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    @Test
    fun `retry envelope retries and preserves state`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            failEnvelope("retry", "Temporarily unavailable")
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
        coVerify(exactly = 0) { mdmRepository.clearEnrollment() }
    }

    // ============================================
    // Request Validation Tests
    // ============================================

    @Test
    fun `heartbeat sends correct request data`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(success = true, pendingCommands = null, policyUpdate = null, message = null, tokenRenewal = null))
        )

        val worker = createWorker()
        worker.doWork()

        coVerify {
            mdmApi.heartbeat(
                "Bearer $testToken",
                match { request ->
                    request.deviceId == testDeviceId &&
                    request.batteryLevel == 75 &&
                    request.isCharging == true &&
                    request.networkType == "wifi" &&
                    request.policyVersion == testPolicyVersion &&
                    request.agentVersion == "1.0.0"
                }
            )
        }
    }

    // ============================================
    // Multiple Commands Tests
    // ============================================

    @Test
    fun `heartbeat processes multiple pending commands`() = runTest {
        val commands = listOf(
            CommandResponse(
                id = "cmd-1",
                type = "installApp",
                payload = mapOf("url" to "https://example.com/app1.apk"),
                status = "pending",
                createdAt = "2024-01-01T00:00:00Z"
            ),
            CommandResponse(
                id = "cmd-2",
                type = "lock",
                payload = null,
                status = "pending",
                createdAt = "2024-01-01T00:00:01Z"
            ),
            CommandResponse(
                id = "cmd-3",
                type = "setWallpaper",
                payload = mapOf("url" to "https://example.com/wallpaper.jpg"),
                status = "pending",
                createdAt = "2024-01-01T00:00:02Z"
            )
        )

        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = commands,
                policyUpdate = null,
                message = null,
                tokenRenewal = null
            ))
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        // Commands are processed via service intents
    }

    // ============================================
    // Edge Cases
    // ============================================

    @Test
    fun `heartbeat handles empty pending commands list`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = emptyList(),
                policyUpdate = null,
                message = null,
                tokenRenewal = null
            ))
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
    }

    @Test
    fun `heartbeat handles null policy version in update`() = runTest {
        val policyUpdate = PolicyResponse(
            id = "policy-1",
            name = "Test Policy",
            version = null,
            settings = mapOf("kiosk" to true)
        )

        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } returns Response.success(
            okEnvelope(HeartbeatResponse(
                success = true,
                pendingCommands = null,
                policyUpdate = policyUpdate,
                message = null,
                tokenRenewal = null
            ))
        )

        val worker = createWorker()
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        // Should not call updatePolicyVersion when version is null
        coVerify(exactly = 0) { mdmRepository.updatePolicyVersion(any()) }
    }

    @Test
    fun `heartbeat handles RuntimeException gracefully`() = runTest {
        coEvery { mdmRepository.getEnrollmentState() } returns enrolledState
        coEvery { mdmApi.heartbeat(any(), any()) } throws RuntimeException("Unexpected error")

        val worker = createWorker()
        val result = worker.doWork()

        // Should retry for unexpected exceptions (up to max attempts)
        assertThat(result).isEqualTo(ListenableWorker.Result.retry())
    }

    // ============================================
    // Helper Methods
    // ============================================

    private fun createWorker(): HeartbeatWorker {
        return TestListenableWorkerBuilder<HeartbeatWorker>(context)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): androidx.work.ListenableWorker {
                    return HeartbeatWorker(
                        appContext,
                        workerParameters,
                        mdmApi,
                        mdmRepository,
                        deviceInfoCollector,
                        localUnlockManager
                    )
                }
            })
            .build()
    }
}
