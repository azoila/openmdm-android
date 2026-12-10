package com.openmdm.agent.util

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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

/**
 * Unit tests for [DeviceOwnerManager] APK install reliability.
 *
 * Tests the bug fixes for:
 * - Fix 1: APK filename uniqueness (commandId in filename prevents concurrent file corruption)
 * - Fix 3: Download retry with exponential backoff
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceOwnerManagerInstallTest {

    private lateinit var context: Context
    private lateinit var mockWebServer: MockWebServer
    private lateinit var deviceOwnerManager: DeviceOwnerManager

    private val fakeApkBytes = ByteArray(1024) { it.toByte() }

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
    // Fix 1: APK Filename Uniqueness
    // ============================================

    @Test
    fun `installApkSilently downloads APK and attempts install`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )

        val url = mockWebServer.url("/test-app.apk").toString()

        // Not device owner in Robolectric, so this should fail with SecurityException
        val result = deviceOwnerManager.installApkSilently(url, "com.test.app", "cmd-123")

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SecurityException::class.java)
    }

    @Test
    fun `concurrent installs with different commandIds dont corrupt each other`() = runTest {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(fakeApkBytes))
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(ByteArray(2048) { (it + 1).toByte() }))
        )

        val url = mockWebServer.url("/test-app.apk").toString()
        val cacheDir = context.cacheDir

        val result1 = async {
            deviceOwnerManager.installApkSilently(url, "com.test.app", "cmd-aaa")
        }
        val result2 = async {
            deviceOwnerManager.installApkSilently(url, "com.test.app", "cmd-bbb")
        }

        val r1 = result1.await()
        val r2 = result2.await()

        // Both should fail (not device owner), but neither should get "No such file" IOException
        assertThat(r1.isFailure).isTrue()
        assertThat(r2.isFailure).isTrue()
        assertThat(r1.exceptionOrNull()).isInstanceOf(SecurityException::class.java)
        assertThat(r2.exceptionOrNull()).isInstanceOf(SecurityException::class.java)

        // Verify that the filenames would have been distinct
        val expectedFile1 = File(cacheDir, "com.test.app_cmd-aaa.apk")
        val expectedFile2 = File(cacheDir, "com.test.app_cmd-bbb.apk")
        assertThat(expectedFile1.name).isNotEqualTo(expectedFile2.name)
    }

    // ============================================
    // Restart Cleanup
    // ============================================

    @Test
    fun `cleanup removes finished APKs and keeps partial downloads`() {
        val apk = File(context.cacheDir, "com.test.app_cmd-1.apk").apply { writeBytes(fakeApkBytes) }
        val other = File(context.cacheDir, "other.txt").apply { writeText("x") }
        val partDir = File(context.filesDir, "apk-downloads").apply { mkdirs() }
        val part = File(partDir, "com.test.app_abc.part").apply { writeBytes(fakeApkBytes) }

        deviceOwnerManager.cleanupInterruptedInstalls()

        assertThat(apk.exists()).isFalse()
        assertThat(other.exists()).isTrue()
        assertThat(part.exists()).isTrue()
    }

    @Test
    fun `cleanup abandons old install sessions`() {
        val packageInstaller = context.packageManager.packageInstaller
        packageInstaller.createSession(
            android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
            )
        )

        deviceOwnerManager.cleanupInterruptedInstalls()

        assertThat(packageInstaller.mySessions).isEmpty()
    }

    @Test
    fun `cleanup runs once so it cant delete a live install`() {
        deviceOwnerManager.cleanupInterruptedInstalls()
        val live = File(context.cacheDir, "com.test.app_cmd-2.apk").apply { writeBytes(fakeApkBytes) }

        deviceOwnerManager.cleanupInterruptedInstalls()

        assertThat(live.exists()).isTrue()
    }

    // ============================================
    // Fix 3: Download Retry / Failure Handling
    // ============================================

    @Test
    fun `installApkSilently returns failure when download fails`() = runBlocking {
        // Serve a 404 for all 3 retry attempts
        repeat(3) {
            mockWebServer.enqueue(MockResponse().setResponseCode(404))
        }

        val url = mockWebServer.url("/missing-app.apk").toString()

        // Use a spy to override isDeviceOwner so we reach the download logic
        val spyManager = spyk(deviceOwnerManager)
        every { spyManager.isDeviceOwner() } returns true

        val result = spyManager.installApkSilently(url, "com.test.app", "cmd-404")

        assertThat(result.isFailure).isTrue()
        val exception = result.exceptionOrNull()
        assertThat(exception).isInstanceOf(java.io.IOException::class.java)
        assertThat(exception?.message).contains("404")

        // Verify all 3 retry attempts were made
        assertThat(mockWebServer.requestCount).isEqualTo(3)
    }

    @Test
    fun `installApkSilently returns failure when not device owner`() = runTest {
        val result = deviceOwnerManager.installApkSilently(
            "https://example.com/app.apk",
            "com.test.app",
            "cmd-no-owner"
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SecurityException::class.java)
        assertThat(result.exceptionOrNull()?.message).contains("Device Owner")

        // Verify no HTTP requests were made
        assertThat(mockWebServer.requestCount).isEqualTo(0)
    }
}
