package com.openmdm.agent.data

import retrofit2.Response
import retrofit2.http.*

/**
 * MDM Server API interface
 */
interface MDMApi {

    /**
     * Phase 2b: fetch a single-use enrollment challenge.
     *
     * The server returns a fresh nonce that the agent must:
     *  1. Include in the canonical enrollment message it signs.
     *  2. Echo back in the `attestationChallenge` field of the
     *     subsequent [enroll] request.
     *
     * Unauthenticated by design: the agent has no credentials yet
     * at this point in the flow. The server returns 503 when the
     * underlying adapter doesn't implement challenge storage — the
     * agent treats that as "server doesn't support pinned-key
     * enrollment, fall back to HMAC".
     */
    @GET("agent/enroll/challenge")
    suspend fun fetchEnrollmentChallenge(): Response<EnrollmentChallengeResponse>

    /**
     * Enroll against the agent wire protocol v2. Like [heartbeat], the
     * server wraps the response in an [AgentEnvelope]: `ok=true` with
     * `data` populated on success, or `ok=false` with an `action` the
     * caller must honor. Unwrapping happens in [EnrollDeviceUseCase].
     */
    @POST("agent/enroll")
    suspend fun enroll(@Body request: EnrollmentRequest): Response<AgentEnvelope<EnrollmentResponse>>

    /**
     * Heartbeat against the agent wire protocol v2. The client sends
     * `X-Openmdm-Protocol: 2` (via `ProtocolHeaderInterceptor`) and the
     * server responds with an [AgentEnvelope] at HTTP 200 on every
     * application-level outcome. HTTP 4xx/5xx is reserved for real
     * transport / infra errors.
     *
     * The envelope's `action` field is the only thing callers should
     * branch on to decide what to do next. `ok=true` means `data` is
     * populated; `ok=false` means the caller must act on `action`
     * (`reauth`, `retry`, or `unenroll`) without touching local state.
     */
    @POST("agent/heartbeat")
    suspend fun heartbeat(
        @Header("Authorization") token: String,
        @Body request: HeartbeatRequest
    ): Response<AgentEnvelope<HeartbeatResponse>>

    @GET("agent/config")
    suspend fun getConfig(
        @Header("Authorization") token: String
    ): Response<AgentEnvelope<DeviceConfigResponse>>

    @GET("agent/commands/pending")
    suspend fun getPendingCommands(
        @Header("Authorization") token: String
    ): Response<PendingCommandsResponse>

    @POST("agent/commands/{commandId}/ack")
    suspend fun acknowledgeCommand(
        @Header("Authorization") token: String,
        @Path("commandId") commandId: String
    ): Response<AgentEnvelope<Any?>>

    @POST("agent/commands/{commandId}/complete")
    suspend fun completeCommand(
        @Header("Authorization") token: String,
        @Path("commandId") commandId: String,
        @Body result: CommandResultRequest
    ): Response<AgentEnvelope<Any?>>

    @POST("agent/commands/{commandId}/fail")
    suspend fun failCommand(
        @Header("Authorization") token: String,
        @Path("commandId") commandId: String,
        @Body error: CommandErrorRequest
    ): Response<AgentEnvelope<Any?>>

    @POST("agent/push-token")
    suspend fun registerPushToken(
        @Header("Authorization") token: String,
        @Body request: PushTokenRequest
    ): Response<AgentEnvelope<Any?>>

    @HTTP(method = "DELETE", path = "agent/push-token", hasBody = true)
    suspend fun unregisterPushToken(
        @Header("Authorization") token: String,
        @Body request: PushTokenRequest
    ): Response<Unit>

    /**
     * A ticket for this device's MQTT signal topic. `ticket` is null when the
     * server's signal channel is off or this device may not listen. Servers
     * without the route answer 404.
     */
    @GET("agent/signals/ticket")
    suspend fun getSignalTicket(
        @Header("Authorization") token: String
    ): Response<AgentEnvelope<SignalTicketResponse>>

    @POST("agent/events")
    suspend fun reportEvent(
        @Header("Authorization") token: String,
        @Body request: EventRequest
    ): Response<Unit>

    @POST("agent/refresh-token")
    suspend fun refreshToken(
        @Body request: RefreshTokenRequest
    ): Response<TokenResponse>

    @POST("agent/update-status")
    suspend fun reportUpdateStatus(
        @Header("Authorization") token: String,
        @Body request: UpdateStatusRequest
    ): Response<Unit>
}

// Request/Response DTOs

data class EnrollmentRequest(
    val model: String,
    val manufacturer: String,
    val osVersion: String,
    val sdkVersion: Int,
    val serialNumber: String?,
    val imei: String?,
    val macAddress: String?,
    val androidId: String?,
    val agentVersion: String,
    val agentPackage: String,
    val method: String,
    val timestamp: String,
    /**
     * Phase 2a HMAC path: hex-encoded HMAC-SHA256 of the nine-field
     * canonical form (see `SignatureGenerator`).
     *
     * Phase 2b device-pinned-key path: base64-encoded DER ECDSA-P256
     * signature over the eleven-field canonical form (see
     * `CanonicalEnrollmentMessage`). The server distinguishes the
     * two paths by whether [publicKey] is present.
     */
    val signature: String,

    /**
     * Phase 2b: base64-encoded SPKI EC P-256 public key generated
     * in the device's Keystore. Null on the legacy HMAC path; the
     * server pins this key on the device row on first enroll and
     * rejects any future enrollment that tries a different key.
     */
    val publicKey: String? = null,

    /**
     * Phase 2b: echoed challenge from [MDMApi.fetchEnrollmentChallenge].
     * Required whenever [publicKey] is present. Null on the HMAC
     * path.
     */
    val attestationChallenge: String? = null,

    val policyId: String? = null,
    val groupId: String? = null
)

/**
 * Phase 2b: response from `GET /agent/enroll/challenge`. The
 * `challenge` string goes into the canonical signed message and
 * the [EnrollmentRequest.attestationChallenge] field.
 */
data class EnrollmentChallengeResponse(
    val challenge: String,
    val expiresAt: String,
    val ttlSeconds: Int
)

data class EnrollmentResponse(
    val deviceId: String,
    val enrollmentId: String,
    val policyId: String?,
    val policy: PolicyResponse?,
    val serverUrl: String,
    val pushConfig: PushConfigResponse,
    val token: String,
    val refreshToken: String?,
    val tokenExpiresAt: String?
)

data class PolicyResponse(
    val id: String,
    val name: String,
    val version: String?,
    val settings: Map<String, Any?>
)

data class PushConfigResponse(
    val provider: String,
    val fcmSenderId: String?,
    val mqttUrl: String?,
    val mqttTopic: String?,
    val pollingInterval: Int?
)

data class HeartbeatRequest(
    val deviceId: String,
    val timestamp: String,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val batteryHealth: String?,
    val storageUsed: Long,
    val storageTotal: Long,
    val memoryUsed: Long,
    val memoryTotal: Long,
    val networkType: String?,
    val networkName: String?,
    val signalStrength: Int?,
    val ipAddress: String?,
    val location: LocationData?,
    val installedApps: List<InstalledAppData>,
    val runningApps: List<String>?,
    val isRooted: Boolean?,
    val isEncrypted: Boolean?,
    val screenLockEnabled: Boolean?,
    val agentVersion: String,
    val policyVersion: String?,
    val isKioskActive: Boolean? = null,
    /** 1.17+: a technician unlocked the screen on site (LocalUnlockManager). */
    val localUnlockActive: Boolean? = null,
    /** 1.17+: id of the local-unlock key this agent holds ("none" if none). */
    val localUnlockKeyId: String? = null
)

data class LocationData(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?
)

data class InstalledAppData(
    val packageName: String,
    val version: String,
    val versionCode: Long?
)

/**
 * Unified agent wire-protocol envelope.
 *
 * Matches `@openmdm/core`'s `AgentResponse<T>`:
 *
 * ```json
 * { "ok": true,  "action": "none",     "data": { ... } }
 * { "ok": false, "action": "reauth",   "message": "..." }
 * { "ok": false, "action": "unenroll", "message": "..." }
 * { "ok": false, "action": "retry",    "message": "..." }
 * ```
 *
 * The agent reads `ok` to decide whether `data` is usable and `action`
 * to decide how to react on failure. There is exactly one handler per
 * action on the client side; adding a new server response path is a
 * matter of picking an existing action.
 */
data class SignalTicketResponse(
    val ticket: com.openmdm.agent.signals.SignalTicket?,
)

data class AgentEnvelope<T>(
    val ok: Boolean,
    val action: String, // "none" | "retry" | "reauth" | "unenroll"
    val data: T?,
    val message: String?,
)

data class HeartbeatResponse(
    val success: Boolean,
    val pendingCommands: List<CommandResponse>?,
    val policyUpdate: PolicyResponse?,
    val message: String?,
    val tokenRenewal: TokenRenewalResponse?,
    /**
     * Server-side desired state for sticky settings (maintenance_mode,
     * target versions, etc.). Refreshed on every heartbeat by the
     * server's heartbeat-guard middleware. The agent reconciles local
     * state to match when desiredStateVersion advances past the last
     * version it applied.
     *
     * Map<String, Any?> rather than a strict shape because the set of
     * keys grows over time on the server (new sticky settings) and we
     * don't want to roll a new agent for every shape change.
     *
     * Defaults to null so pre-existing test fixtures that construct
     * HeartbeatResponse positionally (and pre-existing servers that
     * don't yet emit this field) keep working unchanged.
     */
    val desiredState: Map<String, Any?>? = null,
    /**
     * Monotonic counter that bumps every time the server mutates
     * desired_state via setDesiredState. Agent stores the last-applied
     * version in DataStore and only reconciles when the server's
     * version is greater.
     */
    val desiredStateVersion: Long? = null,
    /**
     * 1.17+: this device's on-site unlock key. The server sends it only when
     * the X-Openmdm-Unlock-Key-Id header the agent sent doesn't match.
     */
    val localUnlockKey: LocalUnlockKeyResponse? = null,
)

data class LocalUnlockKeyResponse(
    val keyId: String,
    /** Base64 key; never logged. */
    val key: String
)

data class TokenRenewalResponse(
    val token: String,
    val expiresAt: String?
)

data class CommandResponse(
    val id: String,
    val type: String,
    val payload: Map<String, Any?>?,
    val status: String,
    val createdAt: String
)

data class DeviceConfigResponse(
    val policy: PolicyResponse?,
    val applications: List<ApplicationResponse>?,
    val pendingCommands: List<CommandResponse>?
)

data class ApplicationResponse(
    val name: String,
    val packageName: String,
    val version: String,
    val url: String,
    val hash: String?,
    val showIcon: Boolean?,
    val runAfterInstall: Boolean?,
    val runAtBoot: Boolean?
)

data class PendingCommandsResponse(
    val commands: List<CommandResponse>
)

data class CommandResultRequest(
    val success: Boolean,
    val message: String?,
    val data: Any?
)

data class CommandErrorRequest(
    val error: String
)

data class PushTokenRequest(
    val provider: String,
    val token: String? = null
)

data class EventRequest(
    val type: String,
    val payload: Map<String, Any?>?,
    val timestamp: String
)

data class RefreshTokenRequest(
    val refreshToken: String
)

data class TokenResponse(
    val token: String,
    val refreshToken: String?,
    val expiresAt: String?
)

data class UpdateStatusRequest(
    val updateId: String,
    val status: String,
    val errorMessage: String? = null
)
