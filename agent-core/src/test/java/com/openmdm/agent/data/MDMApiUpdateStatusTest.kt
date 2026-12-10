package com.openmdm.agent.data

import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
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
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Unit tests for the [MDMApi.reportUpdateStatus] endpoint and [UpdateStatusRequest] DTO.
 *
 * Uses MockWebServer to verify the HTTP request is formed correctly.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MDMApiUpdateStatusTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var mdmApi: MDMApi
    private val gson = Gson()

    @Before
    fun setup() {
        mockWebServer = MockWebServer()
        mockWebServer.start()

        mdmApi = Retrofit.Builder()
            .baseUrl(mockWebServer.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MDMApi::class.java)
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    // ============================================
    // HTTP Request Validation
    // ============================================

    @Test
    fun `reportUpdateStatus sends POST to agent update-status`() = runTest {
        mockWebServer.enqueue(MockResponse().setResponseCode(200))

        mdmApi.reportUpdateStatus(
            "Bearer test-token",
            UpdateStatusRequest("upd-123", "downloading")
        )

        val request = mockWebServer.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/agent/update-status")
    }

    @Test
    fun `reportUpdateStatus includes Authorization header`() = runTest {
        mockWebServer.enqueue(MockResponse().setResponseCode(200))

        mdmApi.reportUpdateStatus(
            "Bearer my-jwt-token",
            UpdateStatusRequest("upd-456", "installing")
        )

        val request = mockWebServer.takeRequest()
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer my-jwt-token")
    }

    @Test
    fun `reportUpdateStatus sends correct JSON body for success status`() = runTest {
        mockWebServer.enqueue(MockResponse().setResponseCode(200))

        mdmApi.reportUpdateStatus(
            "Bearer token",
            UpdateStatusRequest("upd-789", "success", null)
        )

        val request = mockWebServer.takeRequest()
        val body = gson.fromJson(request.body.readUtf8(), Map::class.java)

        assertThat(body["updateId"]).isEqualTo("upd-789")
        assertThat(body["status"]).isEqualTo("success")
        // errorMessage should be absent or null
    }

    @Test
    fun `reportUpdateStatus sends correct JSON body for failed status with error`() = runTest {
        mockWebServer.enqueue(MockResponse().setResponseCode(200))

        mdmApi.reportUpdateStatus(
            "Bearer token",
            UpdateStatusRequest("upd-fail", "failed", "SHA-256 mismatch: expected=abc, actual=def")
        )

        val request = mockWebServer.takeRequest()
        val body = gson.fromJson(request.body.readUtf8(), Map::class.java)

        assertThat(body["updateId"]).isEqualTo("upd-fail")
        assertThat(body["status"]).isEqualTo("failed")
        assertThat(body["errorMessage"]).isEqualTo("SHA-256 mismatch: expected=abc, actual=def")
    }

    @Test
    fun `reportUpdateStatus handles server error response`() = runTest {
        mockWebServer.enqueue(MockResponse().setResponseCode(500))

        val response = mdmApi.reportUpdateStatus(
            "Bearer token",
            UpdateStatusRequest("upd-err", "installing")
        )

        assertThat(response.isSuccessful).isFalse()
        assertThat(response.code()).isEqualTo(500)
    }

    // ============================================
    // UpdateStatusRequest DTO Serialization
    // ============================================

    @Test
    fun `UpdateStatusRequest serializes correctly with Gson`() {
        val request = UpdateStatusRequest("upd-ser", "downloading", null)
        val json = gson.toJson(request)
        val map = gson.fromJson(json, Map::class.java)

        assertThat(map["updateId"]).isEqualTo("upd-ser")
        assertThat(map["status"]).isEqualTo("downloading")
    }

    @Test
    fun `UpdateStatusRequest serializes error message when present`() {
        val request = UpdateStatusRequest("upd-ser2", "failed", "Network timeout")
        val json = gson.toJson(request)
        val map = gson.fromJson(json, Map::class.java)

        assertThat(map["errorMessage"]).isEqualTo("Network timeout")
    }

    @Test
    fun `UpdateStatusRequest deserializes correctly with Gson`() {
        val json = """{"updateId":"upd-deser","status":"success","errorMessage":null}"""
        val request = gson.fromJson(json, UpdateStatusRequest::class.java)

        assertThat(request.updateId).isEqualTo("upd-deser")
        assertThat(request.status).isEqualTo("success")
        assertThat(request.errorMessage).isNull()
    }
}
