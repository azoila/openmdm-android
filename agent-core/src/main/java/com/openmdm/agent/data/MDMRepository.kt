package com.openmdm.agent.data

import com.openmdm.agent.OpenMdmAgent
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import com.openmdm.library.enrollment.EnrollmentBackupStore
import dagger.hilt.android.qualifiers.ApplicationContext
import com.openmdm.agent.domain.repository.IEnrollmentRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "mdm_settings")

/**
 * MDM enrollment and state data
 */
data class EnrollmentState(
    val isEnrolled: Boolean = false,
    val deviceId: String? = null,
    val enrollmentId: String? = null,
    val token: String? = null,
    val refreshToken: String? = null,
    val serverUrl: String = OpenMdmAgent.config.serverUrl,
    val policyVersion: String? = null,
    val lastSync: Long? = null
)

/**
 * Repository for MDM state and preferences.
 *
 * Implements [IEnrollmentRepository] for clean architecture compatibility.
 *
 * Uses two stores in write-through mode:
 *  - **Primary**: Jetpack DataStore (`mdm_settings`), fast and consumed by flows.
 *  - **Backup**: [EnrollmentBackupStore] via EncryptedSharedPreferences, kept in
 *    sync so a DataStore-file corruption does not lose enrollment and trigger
 *    the auto-unenroll pattern on low-cost kiosk hardware.
 *
 * All writes go through both stores; [getEnrollmentState] prefers the primary
 * but falls back to the backup when DataStore returns an empty row. See
 * [EnrollmentBackupStore] for the motivation and threat model.
 */
@Singleton
class MDMRepository @Inject constructor(
    @ApplicationContext private val context: Context
) : IEnrollmentRepository {

    private val backupStore: EnrollmentBackupStore by lazy { EnrollmentBackupStore(context) }

    private object Keys {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val ENROLLMENT_ID = stringPreferencesKey("enrollment_id")
        val TOKEN = stringPreferencesKey("token")
        val REFRESH_TOKEN = stringPreferencesKey("refresh_token")
        val SERVER_URL = stringPreferencesKey("server_url")
        val POLICY_VERSION = stringPreferencesKey("policy_version")
        val POLICY_SETTINGS = stringPreferencesKey("policy_settings")
        /** [com.openmdm.agent.policy.PolicyFingerprint] of the last policy applied successfully. */
        val APPLIED_POLICY_FINGERPRINT = stringPreferencesKey("applied_policy_fingerprint")
        val LAST_SYNC = stringPreferencesKey("last_sync")
        val PUSH_TOKEN = stringPreferencesKey("push_token")

        /**
         * Push delivery provider from the enrollment response's pushConfig
         * ("fcm", "mqtt", "websocket", or "polling"). Drives whether the
         * foreground service runs an in-process poll loop — see
         * [com.openmdm.agent.service.MDMService].
         */
        val PUSH_PROVIDER = stringPreferencesKey("push_provider")

        /** Server-suggested poll interval (seconds) for the polling provider. */
        val POLLING_INTERVAL_SECONDS = intPreferencesKey("polling_interval_seconds")

        /**
         * Kiosk suspension (maintenance mode): true when an admin has
         * explicitly suspended kiosk via the exitKiosk command. While
         * suspended, the KioskBootOrchestrator skips kiosk entry even if the
         * policy says kioskMode=true. Cleared when enterKiosk is sent or the
         * device is unenrolled.
         */
        val KIOSK_SUSPENDED = booleanPreferencesKey("kiosk_suspended")

        /** Consecutive heartbeat auth errors (401/404). Reset to 0 on successful heartbeat. */
        val CONSECUTIVE_AUTH_ERRORS = intPreferencesKey("consecutive_auth_errors")

        /** Timestamp (millis) of last auth error. For technician debugging. */
        val LAST_AUTH_ERROR_AT = longPreferencesKey("last_auth_error_at")

        /**
         * Last desired_state version the agent has applied. Server mutations
         * to mdm_devices.desired_state increment desired_state_version
         * monotonically. Agent reconciles only when server version > local
         * applied version, avoiding redundant local writes on every
         * heartbeat. Defaults to 0 (matches the server's default for
         * pristine devices).
         */
        val LAST_APPLIED_DESIRED_STATE_VERSION =
            longPreferencesKey("last_applied_desired_state_version")
    }

    override val enrollmentState: Flow<EnrollmentState> = context.dataStore.data.map { preferences ->
        EnrollmentState(
            isEnrolled = preferences[Keys.DEVICE_ID] != null,
            deviceId = preferences[Keys.DEVICE_ID],
            enrollmentId = preferences[Keys.ENROLLMENT_ID],
            token = preferences[Keys.TOKEN],
            refreshToken = preferences[Keys.REFRESH_TOKEN],
            serverUrl = preferences[Keys.SERVER_URL] ?: OpenMdmAgent.config.serverUrl,
            policyVersion = preferences[Keys.POLICY_VERSION],
            lastSync = preferences[Keys.LAST_SYNC]?.toLongOrNull()
        )
    }

    override suspend fun getEnrollmentState(): EnrollmentState {
        val primary = try {
            enrollmentState.first()
        } catch (t: Throwable) {
            // DataStore read failures are a candidate root cause for the
            // "device re-enrolls after reboot" pattern — surface them as
            // non-fatals with the exception attached.
            AgentTelemetryHolder.nonFatal(t, context = "datastore_read_failed")
            EnrollmentState()
        }

        // Happy path: primary is populated, we're done.
        if (primary.isEnrolled && primary.deviceId != null && primary.token != null) {
            AgentTelemetryHolder.event(
                "enrollment_state_loaded",
                mapOf(
                    "source" to "primary",
                    "device_id" to primary.deviceId,
                    "has_refresh_token" to (primary.refreshToken != null),
                    "has_policy_version" to (primary.policyVersion != null),
                ),
            )
            return primary
        }

        // Fallback: primary is empty. Before concluding "unenrolled" (and
        // triggering the pairing UI), consult the encrypted backup. If the
        // backup has a snapshot, this is the exact failure mode the backup
        // store was designed to catch — a single-file loss on the primary
        // store.
        val snapshot = backupStore.load()
        if (snapshot != null) {
            AgentTelemetryHolder.event(
                "enrollment_state_restored_from_backup",
                mapOf(
                    "device_id" to snapshot.deviceId,
                    "snapshot_age_ms" to (System.currentTimeMillis() - snapshot.savedAt),
                    "has_refresh_token" to (snapshot.refreshToken != null),
                ),
            )
            // Rehydrate the primary store so the flow-based consumers see
            // a normal state on their next read — the backup is a ratchet,
            // not a sticky alternate path.
            try {
                context.dataStore.edit { preferences ->
                    preferences[Keys.DEVICE_ID] = snapshot.deviceId
                    preferences[Keys.ENROLLMENT_ID] = snapshot.enrollmentId
                    preferences[Keys.TOKEN] = snapshot.token
                    snapshot.refreshToken?.let { preferences[Keys.REFRESH_TOKEN] = it }
                    preferences[Keys.SERVER_URL] = snapshot.serverUrl ?: OpenMdmAgent.config.serverUrl
                    snapshot.policyVersion?.let { preferences[Keys.POLICY_VERSION] = it }
                }
            } catch (t: Throwable) {
                AgentTelemetryHolder.nonFatal(t, context = "datastore_rehydrate_failed")
            }
            return EnrollmentState(
                isEnrolled = true,
                deviceId = snapshot.deviceId,
                enrollmentId = snapshot.enrollmentId,
                token = snapshot.token,
                refreshToken = snapshot.refreshToken,
                serverUrl = snapshot.serverUrl ?: OpenMdmAgent.config.serverUrl,
                policyVersion = snapshot.policyVersion,
                lastSync = null,
            )
        }

        // Zombie risk: no primary, no backup. If this fires at boot, the
        // agent really has no idea who it is and is about to show the
        // pairing UI (or re-enroll).
        AgentTelemetryHolder.event(
            "enrollment_state_missing",
            mapOf(
                "has_device_id" to (primary.deviceId != null),
                "has_token" to (primary.token != null),
            ),
        )
        return primary
    }

    override suspend fun saveEnrollment(
        deviceId: String,
        enrollmentId: String,
        token: String,
        refreshToken: String?,
        serverUrl: String,
        policyVersion: String?
    ) {
        context.dataStore.edit { preferences ->
            preferences[Keys.DEVICE_ID] = deviceId
            preferences[Keys.ENROLLMENT_ID] = enrollmentId
            preferences[Keys.TOKEN] = token
            refreshToken?.let { preferences[Keys.REFRESH_TOKEN] = it }
            preferences[Keys.SERVER_URL] = serverUrl
            policyVersion?.let { preferences[Keys.POLICY_VERSION] = it }
            preferences[Keys.LAST_SYNC] = System.currentTimeMillis().toString()
        }
        // Write-through to the encrypted backup so recovery after a
        // primary-store corruption is possible without re-enrollment.
        backupStore.save(deviceId, enrollmentId, token, refreshToken, serverUrl, policyVersion)
        AgentTelemetryHolder.event(
            "enrollment_state_persisted",
            mapOf(
                "device_id" to deviceId,
                "enrollment_id" to enrollmentId,
                "has_refresh_token" to (refreshToken != null),
            ),
        )
    }

    override suspend fun updateToken(token: String, refreshToken: String?) {
        context.dataStore.edit { preferences ->
            preferences[Keys.TOKEN] = token
            refreshToken?.let { preferences[Keys.REFRESH_TOKEN] = it }
        }
        backupStore.updateToken(token, refreshToken)
    }

    override suspend fun updateLastSync() {
        context.dataStore.edit { preferences ->
            preferences[Keys.LAST_SYNC] = System.currentTimeMillis().toString()
        }
    }

    override suspend fun updatePolicyVersion(version: String) {
        context.dataStore.edit { preferences ->
            preferences[Keys.POLICY_VERSION] = version
        }
    }

    override suspend fun clearEnrollment() {
        // DESTRUCTIVE: records every call with a stack trace so we can always
        // answer "who wiped enrollment". After the reliability work landed,
        // this should only fire from a server-signed unenroll command — any
        // other caller is a bug.
        AgentTelemetryHolder.event(
            "enrollment_state_cleared",
            mapOf("caller_stack" to Throwable().stackTraceToString().take(600)),
        )
        context.dataStore.edit { preferences ->
            preferences.remove(Keys.DEVICE_ID)
            preferences.remove(Keys.ENROLLMENT_ID)
            preferences.remove(Keys.TOKEN)
            preferences.remove(Keys.REFRESH_TOKEN)
            preferences.remove(Keys.POLICY_VERSION)
            preferences.remove(Keys.POLICY_SETTINGS)
            preferences.remove(Keys.APPLIED_POLICY_FINGERPRINT)
            preferences.remove(Keys.LAST_SYNC)
            // Clear the kiosk-suspended flag too. Any future
            // enrollment starts from a known state rather than
            // inheriting the last device's suspension.
            preferences.remove(Keys.KIOSK_SUSPENDED)
        }
        // Clear the backup too — otherwise the next getEnrollmentState call
        // would rehydrate from it and effectively undo the unenroll.
        backupStore.clear()
    }

    // ============================================
    // Kiosk Suspension (maintenance mode)
    // ============================================

    /**
     * Suspend or resume kiosk mode.
     *
     * When suspended, the [com.openmdm.agent.kiosk.KioskBootOrchestrator]
     * skips kiosk entry even if the policy has kioskMode=true. This
     * persists across reboots until an explicit enterKiosk command
     * clears it.
     */
    suspend fun setKioskSuspended(suspended: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[Keys.KIOSK_SUSPENDED] = suspended
        }
        // Clear the backup too — otherwise the next getEnrollmentState call
        // would rehydrate from it and effectively undo the unenroll.
        backupStore.clear()
    }

    /**
     * Whether kiosk mode has been suspended by an admin (exitKiosk command).
     */
    suspend fun isKioskSuspended(): Boolean {
        return context.dataStore.data.first()[Keys.KIOSK_SUSPENDED] ?: false
    }

    // ============================================
    // Desired-state reconciliation
    // ============================================

    /**
     * Read the last desired_state version this agent has applied locally.
     * Defaults to 0 — matches the server's default for fresh devices and
     * means "no version applied yet" so the next non-zero server version
     * will trigger reconcile.
     */
    suspend fun getLastAppliedDesiredStateVersion(): Long {
        return context.dataStore.data.first()[Keys.LAST_APPLIED_DESIRED_STATE_VERSION] ?: 0L
    }

    /**
     * Stamp the version we just reconciled to. Stored in DataStore so we
     * survive process restarts without re-applying the same state on the
     * next heartbeat.
     */
    suspend fun setLastAppliedDesiredStateVersion(version: Long) {
        context.dataStore.edit { preferences ->
            preferences[Keys.LAST_APPLIED_DESIRED_STATE_VERSION] = version
        }
    }

    /**
     * Reconcile local sticky-setting state against the server-supplied
     * desired_state from the heartbeat envelope. Idempotent: re-applying
     * the same desiredState is a no-op when the version matches.
     *
     * Today this handles `maintenanceMode` only — flips KIOSK_SUSPENDED
     * to match. Add new keys here as the server's desired_state grows.
     *
     * Returns true when a reconcile actually ran (version advanced),
     * false when the local cache was already up-to-date.
     */
    suspend fun reconcileDesiredState(
        serverState: Map<String, Any?>,
        serverVersion: Long,
    ): Boolean {
        val lastApplied = getLastAppliedDesiredStateVersion()
        if (serverVersion <= lastApplied) {
            return false
        }

        // maintenanceMode → KIOSK_SUSPENDED
        // Boolean: true means "kiosk should be off". Anything other than
        // a boolean (null/missing/wrong type) is treated as "not enforced"
        // and we leave KIOSK_SUSPENDED alone — the synthetic-command
        // bridge from the server will handle one-shot exit_kiosk requests.
        val rawMaintenance = serverState["maintenanceMode"]
        if (rawMaintenance is Boolean) {
            val current = isKioskSuspended()
            if (current != rawMaintenance) {
                setKioskSuspended(rawMaintenance)
                android.util.Log.i(
                    "OpenMDM.Reconcile",
                    "maintenanceMode reconciled: $current → $rawMaintenance " +
                        "(server v$serverVersion, local was v$lastApplied)",
                )
            }
        }

        // Stamp version AFTER applying so a crash mid-reconcile re-runs
        // on next heartbeat.
        setLastAppliedDesiredStateVersion(serverVersion)
        return true
    }

    /**
     * Save policy settings as JSON string.
     */
    suspend fun savePolicySettings(settingsJson: String) {
        context.dataStore.edit { preferences ->
            preferences[Keys.POLICY_SETTINGS] = settingsJson
        }
    }

    /**
     * Record a policy as applied: the version the heartbeat reports from now
     * on and the fingerprint that decides whether the next one must be applied.
     * One edit, so the two never disagree after a power cut.
     */
    suspend fun markPolicyApplied(version: String?, fingerprint: String) {
        context.dataStore.edit { preferences ->
            version?.let { preferences[Keys.POLICY_VERSION] = it }
            preferences[Keys.APPLIED_POLICY_FINGERPRINT] = fingerprint
        }
    }

    /** Fingerprint of the last policy applied successfully, or null if none yet. */
    suspend fun getAppliedPolicyFingerprint(): String? {
        return context.dataStore.data.first()[Keys.APPLIED_POLICY_FINGERPRINT]
    }

    /**
     * Get saved policy settings JSON.
     */
    suspend fun getPolicySettingsJson(): String? {
        return context.dataStore.data.first()[Keys.POLICY_SETTINGS]
    }

    /**
     * Save FCM push token to avoid re-registration.
     */
    suspend fun savePushToken(token: String) {
        context.dataStore.edit { preferences ->
            preferences[Keys.PUSH_TOKEN] = token
        }
    }

    /**
     * Get saved push token.
     */
    suspend fun getPushToken(): String? {
        return context.dataStore.data.first()[Keys.PUSH_TOKEN]
    }

    /**
     * Persist the push delivery config from the enrollment response.
     *
     * Stored outside [EnrollmentState] (and the encrypted backup) on
     * purpose: it is server-derived configuration the next enrollment
     * refreshes, not identity that must survive a data-store loss.
     */
    suspend fun savePushConfig(provider: String, pollingIntervalSeconds: Int?) {
        context.dataStore.edit { preferences ->
            preferences[Keys.PUSH_PROVIDER] = provider
            if (pollingIntervalSeconds != null) {
                preferences[Keys.POLLING_INTERVAL_SECONDS] = pollingIntervalSeconds
            } else {
                preferences.remove(Keys.POLLING_INTERVAL_SECONDS)
            }
        }
    }

    /**
     * The push provider persisted at enrollment, or null if never set
     * (older enrollments predating this field). A null provider is treated
     * as polling by callers — the safe default, since a device with no
     * known push channel can only receive commands by polling.
     */
    suspend fun getPushProvider(): String? {
        return context.dataStore.data.first()[Keys.PUSH_PROVIDER]
    }

    /** Server-suggested poll interval in seconds, or null if unset. */
    suspend fun getPollingIntervalSeconds(): Int? {
        return context.dataStore.data.first()[Keys.POLLING_INTERVAL_SECONDS]
    }

    // ============================================
    // Auth Error Tracking (observability)
    // ============================================

    /**
     * Increment consecutive auth error counter.
     * Called on 401/404 heartbeat responses for technician debugging.
     */
    suspend fun incrementConsecutiveAuthErrors() {
        context.dataStore.edit { preferences ->
            val current = preferences[Keys.CONSECUTIVE_AUTH_ERRORS] ?: 0
            preferences[Keys.CONSECUTIVE_AUTH_ERRORS] = current + 1
            preferences[Keys.LAST_AUTH_ERROR_AT] = System.currentTimeMillis()
        }
    }

    /**
     * Reset consecutive auth error counter on successful heartbeat.
     */
    suspend fun resetConsecutiveAuthErrors() {
        context.dataStore.edit { preferences ->
            preferences[Keys.CONSECUTIVE_AUTH_ERRORS] = 0
        }
    }

    /**
     * Get consecutive auth error count (for UI warning display).
     */
    suspend fun getConsecutiveAuthErrors(): Int {
        return context.dataStore.data.first()[Keys.CONSECUTIVE_AUTH_ERRORS] ?: 0
    }
}
