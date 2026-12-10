package com.openmdm.agent.domain.usecase

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.google.gson.Gson
import com.openmdm.agent.BuildConfig
import com.openmdm.agent.data.EnrollmentRequest
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.domain.repository.IEnrollmentRepository
import com.openmdm.agent.security.CanonicalEnrollmentMessage
import com.openmdm.agent.security.DeviceIdentity
import com.openmdm.agent.security.DeviceIdentityException
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import com.openmdm.agent.util.DeviceInfoCollector
import com.openmdm.agent.util.SignatureGenerator
import com.openmdm.agent.worker.WorkScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

/**
 * Use case for enrolling a device with the MDM server.
 *
 * ## Two enrollment paths
 *
 * This agent supports both the Phase 2a HMAC path (legacy) and
 * the Phase 2b device-pinned-key path (preferred), matching the
 * server-side `@openmdm/core@^0.9.0` support.
 *
 * **Pinned-key path (preferred):** the agent generates an ECDSA
 * P-256 keypair inside the Android Keystore, fetches a challenge
 * from `GET /agent/enroll/challenge`, signs the canonical eleven-
 * field message (including the public key and the challenge)
 * with its Keystore private key, and submits the public key,
 * challenge, and signature to `/agent/enroll`. The server pins the
 * public key on first enroll and verifies continuity on every
 * subsequent re-enrollment.
 *
 * **HMAC path (fallback):** the agent signs the nine-field
 * canonical form with `BuildConfig.DEVICE_SECRET` and submits the
 * resulting hex HMAC. No public key, no challenge.
 *
 * ## When the fallback fires
 *
 * Only two specific recoverable failures fall back to HMAC:
 *
 *  1. **Keystore unavailable** — `DeviceIdentity.ensureKeyPair()`
 *     throws. Rare, happens on devices without a working Keystore
 *     (corrupted ROMs on some low-cost boards).
 *  2. **Server doesn't support challenges** — `GET /agent/enroll/
 *     challenge` returns non-2xx. Happens against openmdm versions
 *     before 0.9.0 or when the server's database adapter is not
 *     wired with the enrollment challenge table.
 *
 * Any other failure in the pinned-key path (network error mid-
 * fetch, server-side signature rejection, etc.) propagates rather
 * than silently downgrading.
 *
 * ## Post-enrollment steps
 *
 * On successful enrollment the use case also:
 *  - Saves the pairing code as the enrollment ID (the kiosk app reads it
 *    through MDMContentProvider to activate itself).
 *  - Persists policy settings for the launcher filter.
 *  - Re-registers the FCM push token via [WorkScheduler] (the old
 *    token record was cascade-deleted with the previous MDM device
 *    on re-enrollment).
 */
class EnrollDeviceUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mdmApi: MDMApi,
    private val enrollmentRepository: IEnrollmentRepository,
    private val mdmRepository: MDMRepository,
    private val deviceInfoCollector: DeviceInfoCollector,
    private val signatureGenerator: SignatureGenerator,
    private val workScheduler: WorkScheduler,
    private val deviceIdentity: DeviceIdentity,
) {
    companion object {
        private const val TAG = "OpenMDM.EnrollDevice"
    }
    private val gson = Gson()

    /**
     * Enroll the device with the given device code.
     * Server URL is taken from BuildConfig.MDM_SERVER_URL.
     *
     * @param deviceCode The enrollment code provided by the administrator
     * @return Result indicating success or failure with error message
     */
    suspend operator fun invoke(deviceCode: String): Result<Unit> {
        return try {
            val deviceInfo = deviceInfoCollector.collectDeviceInfo()
            val timestamp = generateTimestamp()
            val method = "device_code:$deviceCode"

            // Attempt the pinned-key path first. Falls back to HMAC
            // on the two specific recoverable failures documented in
            // the class header.
            val request = buildEnrollmentRequest(
                deviceInfo = deviceInfo,
                deviceCode = deviceCode,
                timestamp = timestamp,
                method = method,
            )

            val response = mdmApi.enroll(request)
            if (!response.isSuccessful) {
                val errorBody = response.errorBody()?.string()
                return Result.failure(EnrollmentException("Enrollment failed: ${response.code()} - $errorBody"))
            }

            // Agent wire protocol v2: unwrap the AgentEnvelope. Success
            // is `ok=true` + `action=none` + non-null `data`. Any other
            // action (`reauth`/`retry`/`unenroll`) at enroll-time is a
            // protocol error — the server should never ask a
            // pre-enrollment client to reauth, and unenroll on a brand
            // new enrollment would loop forever.
            val envelope = response.body()
                ?: return Result.failure(EnrollmentException("Empty response from server"))

            if (!envelope.ok) {
                return Result.failure(
                    EnrollmentException("Enrollment rejected: ${envelope.action} - ${envelope.message ?: "no message"}")
                )
            }

            val body = envelope.data
                ?: return Result.failure(EnrollmentException("Enrollment envelope ok=true but data is null"))

            enrollmentRepository.saveEnrollment(
                deviceId = body.deviceId,
                // Use the device code entered by user (pairing code) as enrollment ID
                // The kiosk app reads it to activate itself
                enrollmentId = deviceCode,
                token = body.token,
                refreshToken = body.refreshToken,
                serverUrl = BuildConfig.MDM_SERVER_URL,
                policyVersion = body.policy?.version
            )

            // Save policy settings for launcher filtering
            body.policy?.settings?.let { settings ->
                val settingsJson = gson.toJson(settings)
                mdmRepository.savePolicySettings(settingsJson)
            }

            // Re-register FCM push token with the new device ID.
            // After re-enrollment the old push token record was cascade-deleted
            // with the previous MDM device, so the server has no token for this device.
            registerFcmToken()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Build the enrollment request, attempting the pinned-key path
     * first and falling back to HMAC only on specific recoverable
     * failures.
     */
    private suspend fun buildEnrollmentRequest(
        deviceInfo: DeviceInfoCollector.DeviceInfo,
        deviceCode: String,
        timestamp: String,
        method: String,
    ): EnrollmentRequest {
        val pinnedKeyRequest = tryBuildPinnedKeyRequest(
            deviceInfo, deviceCode, timestamp, method,
        )
        if (pinnedKeyRequest != null) return pinnedKeyRequest

        // HMAC fallback.
        val hmacSignature = signatureGenerator.generateEnrollmentSignature(
            model = deviceInfo.model,
            manufacturer = deviceInfo.manufacturer,
            osVersion = deviceInfo.osVersion,
            serialNumber = deviceInfo.serialNumber,
            imei = deviceInfo.imei,
            macAddress = deviceInfo.macAddress,
            androidId = deviceInfo.androidId,
            method = method,
            timestamp = timestamp,
        )

        return EnrollmentRequest(
            model = deviceInfo.model,
            manufacturer = deviceInfo.manufacturer,
            osVersion = deviceInfo.osVersion,
            sdkVersion = deviceInfo.sdkVersion,
            serialNumber = deviceInfo.serialNumber,
            imei = deviceInfo.imei,
            macAddress = deviceInfo.macAddress,
            androidId = deviceInfo.androidId,
            agentVersion = BuildConfig.VERSION_NAME,
            agentPackage = context.packageName,
            method = method,
            timestamp = timestamp,
            signature = hmacSignature,
        )
    }

    /**
     * Attempt the pinned-key path. Returns a fully-signed
     * [EnrollmentRequest] on success, `null` on the two specific
     * recoverable failures (Keystore unavailable, server returns
     * non-2xx on the challenge endpoint) that should fall back to
     * HMAC. Any other exception propagates.
     */
    private suspend fun tryBuildPinnedKeyRequest(
        deviceInfo: DeviceInfoCollector.DeviceInfo,
        deviceCode: String,
        timestamp: String,
        method: String,
    ): EnrollmentRequest? {
        // Step 1: ensure we have a Keystore keypair. If this fails,
        // we cannot do pinned-key enrollment on this device at all.
        val keyInfo = try {
            deviceIdentity.ensureKeyPair()
        } catch (e: DeviceIdentityException) {
            AgentTelemetryHolder.event(
                "enrollment_pinned_key_unavailable",
                mapOf("reason" to "keystore_unavailable", "error" to (e.message ?: "")),
            )
            return null
        }

        // Step 2: fetch a challenge. Non-2xx means the server
        // doesn't support the pinned-key path — fall back to HMAC.
        val challengeResponse = try {
            mdmApi.fetchEnrollmentChallenge()
        } catch (e: Exception) {
            AgentTelemetryHolder.event(
                "enrollment_pinned_key_unavailable",
                mapOf("reason" to "challenge_network_error", "error" to (e.message ?: "")),
            )
            return null
        }
        if (!challengeResponse.isSuccessful) {
            AgentTelemetryHolder.event(
                "enrollment_pinned_key_unavailable",
                mapOf(
                    "reason" to "challenge_http_${challengeResponse.code()}",
                ),
            )
            return null
        }
        val challenge = challengeResponse.body()?.challenge
            ?: run {
                AgentTelemetryHolder.event(
                    "enrollment_pinned_key_unavailable",
                    mapOf("reason" to "challenge_body_empty"),
                )
                return null
            }

        // Step 3: build the canonical message and sign it with
        // the Keystore private key. Signing failures here are
        // unexpected (the keypair was just validated by
        // ensureKeyPair), so they propagate rather than fall
        // back to HMAC silently.
        val canonical = CanonicalEnrollmentMessage.build(
            publicKey = keyInfo.publicKeySpkiBase64,
            model = deviceInfo.model,
            manufacturer = deviceInfo.manufacturer,
            osVersion = deviceInfo.osVersion,
            serialNumber = deviceInfo.serialNumber,
            imei = deviceInfo.imei,
            macAddress = deviceInfo.macAddress,
            androidId = deviceInfo.androidId,
            method = method,
            timestamp = timestamp,
            challenge = challenge,
        )
        val signature = deviceIdentity.sign(canonical)

        AgentTelemetryHolder.event(
            "enrollment_pinned_key_selected",
            mapOf(
                "security_level" to keyInfo.securityLevel,
                "is_hardware_backed" to keyInfo.isHardwareBacked,
            ),
        )

        return EnrollmentRequest(
            model = deviceInfo.model,
            manufacturer = deviceInfo.manufacturer,
            osVersion = deviceInfo.osVersion,
            sdkVersion = deviceInfo.sdkVersion,
            serialNumber = deviceInfo.serialNumber,
            imei = deviceInfo.imei,
            macAddress = deviceInfo.macAddress,
            androidId = deviceInfo.androidId,
            agentVersion = BuildConfig.VERSION_NAME,
            agentPackage = context.packageName,
            method = method,
            timestamp = timestamp,
            signature = signature,
            publicKey = keyInfo.publicKeySpkiBase64,
            attestationChallenge = challenge,
        )
    }

    /**
     * Get the current FCM token and schedule registration with the MDM server.
     * Fire-and-forget — enrollment should not fail if token registration fails.
     */
    private fun registerFcmToken() {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                Log.i(TAG, "FCM token obtained after enrollment, scheduling registration")
                workScheduler.schedulePushTokenRegistration(token)
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed to get FCM token after enrollment", e)
            }
    }

    private fun generateTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}

/**
 * Exception thrown when enrollment fails.
 */
class EnrollmentException(message: String) : Exception(message)
