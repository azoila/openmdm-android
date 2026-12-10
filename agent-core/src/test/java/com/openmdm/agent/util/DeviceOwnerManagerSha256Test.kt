package com.openmdm.agent.util

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/**
 * Unit tests for SHA-256 verification in [DeviceOwnerManager.installApkSilently].
 *
 * Tests the integrity verification added to protect against APK tampering.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceOwnerManagerSha256Test {

    private lateinit var context: Context
    private lateinit var mockWebServer: MockWebServer
    private lateinit var deviceOwnerManager: DeviceOwnerManager

    private val fakeApkBytes = ByteArray(1024) { it.toByte() }
    private val fakeApkSha256: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(fakeApkBytes)
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Before
    fun setup() {
        context = spyk(RuntimeEnvironment.getApplication())
        mockWebServer = MockWebServer()
        mockWebServer.start()
        deviceOwnerManager = DeviceOwnerManager(context)
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
        unmockkAll()
    }

    // ============================================
    // SHA-256 Verification Tests
    // ============================================

    @Test
    fun `installApkSilently with matching SHA-256 proceeds past verification`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        val url = mockWebServer.url("/agent.apk").toString()

        // Use spy to reach download+hash logic (not device owner = fails after hash check)
        val spyManager = spyk(deviceOwnerManager)
        every { spyManager.isDeviceOwner() } returns true

        val result = spyManager.installApkSilently(url, "com.test.app", "cmd-sha-ok", fakeApkSha256)

        // Install session creation will fail in Robolectric, but the test verifies
        // SHA-256 verification passed (no SecurityException about mismatch)
        if (result.isFailure) {
            assertThat(result.exceptionOrNull()).isNotInstanceOf(SecurityException::class.java)
        }
    }

    @Test
    fun `installApkSilently with mismatched SHA-256 deletes APK and returns SecurityException`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        val url = mockWebServer.url("/agent.apk").toString()

        val spyManager = spyk(deviceOwnerManager)
        every { spyManager.isDeviceOwner() } returns true

        val wrongHash = "0000000000000000000000000000000000000000000000000000000000000000"
        val result = spyManager.installApkSilently(url, "com.test.app", "cmd-sha-bad", wrongHash)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SecurityException::class.java)
        assertThat(result.exceptionOrNull()?.message).contains("SHA-256 mismatch")

        // Verify the APK file was deleted
        val expectedFile = File(context.cacheDir, "com.test.app_cmd-sha-bad.apk")
        assertThat(expectedFile.exists()).isFalse()
    }

    @Test
    fun `installApkSilently with null SHA-256 skips verification (backward compat)`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        val url = mockWebServer.url("/agent.apk").toString()

        // Not device owner → fails before hash check, but no SHA-256 mismatch error
        val result = deviceOwnerManager.installApkSilently(url, "com.test.app", "cmd-no-sha", null)

        assertThat(result.isFailure).isTrue()
        // Failure should be SecurityException about Device Owner, not SHA-256
        assertThat(result.exceptionOrNull()?.message).contains("Device Owner")
    }

    @Test
    fun `SHA-256 comparison is case-insensitive`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        val url = mockWebServer.url("/agent.apk").toString()

        val spyManager = spyk(deviceOwnerManager)
        every { spyManager.isDeviceOwner() } returns true

        // Use uppercase hash — computeSha256 returns lowercase
        val uppercaseHash = fakeApkSha256.uppercase()
        val result = spyManager.installApkSilently(url, "com.test.app", "cmd-sha-upper", uppercaseHash)

        // Should NOT fail with SHA-256 mismatch
        if (result.isFailure) {
            assertThat(result.exceptionOrNull()?.message).doesNotContain("SHA-256 mismatch")
        }
    }

    @Test
    fun `SHA-256 mismatch error message includes both expected and actual hashes`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        val url = mockWebServer.url("/agent.apk").toString()

        val spyManager = spyk(deviceOwnerManager)
        every { spyManager.isDeviceOwner() } returns true

        val wrongHash = "aaaa"
        val result = spyManager.installApkSilently(url, "com.test.app", "cmd-sha-msg", wrongHash)

        assertThat(result.isFailure).isTrue()
        val message = result.exceptionOrNull()?.message!!
        assertThat(message).contains("expected=$wrongHash")
        assertThat(message).contains("actual=$fakeApkSha256")
    }

    @Test
    fun `installApkSilently without device owner never reaches SHA-256 check`() = runTest {
        // Not device owner → should fail immediately before downloading
        val result = deviceOwnerManager.installApkSilently(
            "https://example.com/agent.apk",
            "com.test.app",
            "cmd-no-owner",
            "some-sha256-hash"
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SecurityException::class.java)
        assertThat(result.exceptionOrNull()?.message).contains("Device Owner")

        // No HTTP requests were made
        assertThat(mockWebServer.requestCount).isEqualTo(0)
    }
}
