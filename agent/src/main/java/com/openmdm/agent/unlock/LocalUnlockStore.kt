package com.openmdm.agent.unlock

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything the on-site unlock keeps across restarts, in an encrypted
 * SharedPreferences file (Keystore-backed, like [com.openmdm.library.enrollment.EnrollmentBackupStore]):
 *
 *  - the per-device unlock key the server hands out in the heartbeat;
 *  - the wrong-code throttle, so a reboot doesn't reset it;
 *  - whether a session was running and what ADB was before it, so a reboot
 *    mid-session puts ADB back and still reports the session's end;
 *  - unlock events waiting for the network (the feature exists for when the
 *    server is unreachable).
 *
 * When the encrypted store can't initialize the feature is simply off: no
 * key can be stored, so no code is ever accepted.
 */
class LocalUnlockStore(private val prefs: SharedPreferences?) {

    data class PendingEvent(val type: String, val payload: Map<String, Any?>, val timestamp: String)

    data class Session(val startedAtWallMs: Long, val adbWasEnabled: Boolean?, val adbChanged: Boolean)

    val isAvailable: Boolean get() = prefs != null

    // --- Key -------------------------------------------------------------

    fun key(): ByteArray? = prefs?.getString(KEY_SECRET, null)?.let {
        try {
            Base64.decode(it, Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** "none" when no key is stored: the server then sends one. */
    fun keyId(): String = prefs?.getString(KEY_ID, null) ?: NO_KEY

    /**
     * Store the key from the heartbeat. Rejects a payload whose id doesn't
     * match its key, so a garbled response can't lock technicians out.
     */
    fun saveKey(keyId: String, keyBase64: String): Boolean {
        val p = prefs ?: return false
        val key = try {
            Base64.decode(keyBase64, Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            return false
        }
        if (key.size < 16 || LocalUnlockCode.keyId(key) != keyId) return false
        return p.edit().putString(KEY_SECRET, keyBase64).putString(KEY_ID, keyId).commit()
    }

    // --- Throttle ----------------------------------------------------------

    fun limiterState(): UnlockAttemptLimiter.State = UnlockAttemptLimiter.State(
        failures = prefs?.getInt(KEY_FAILURES, 0) ?: 0,
        lockouts = prefs?.getInt(KEY_LOCKOUTS, 0) ?: 0,
        lockedUntil = prefs?.getLong(KEY_LOCKED_UNTIL, 0L) ?: 0L
    )

    /** Boot the throttle state was saved in (Settings.Global.BOOT_COUNT); -1 if unknown. */
    fun limiterBoot(): Int = prefs?.getInt(KEY_LIMITER_BOOT, -1) ?: -1

    fun saveLimiterState(state: UnlockAttemptLimiter.State, bootCount: Int) {
        prefs?.edit()
            ?.putInt(KEY_FAILURES, state.failures)
            ?.putInt(KEY_LOCKOUTS, state.lockouts)
            ?.putLong(KEY_LOCKED_UNTIL, state.lockedUntil)
            ?.putInt(KEY_LIMITER_BOOT, bootCount)
            ?.commit()
    }

    // --- Session -----------------------------------------------------------

    fun session(): Session? {
        val p = prefs ?: return null
        if (!p.getBoolean(KEY_SESSION_ACTIVE, false)) return null
        return Session(
            startedAtWallMs = p.getLong(KEY_SESSION_STARTED, 0L),
            adbWasEnabled = if (p.contains(KEY_ADB_WAS)) p.getBoolean(KEY_ADB_WAS, false) else null,
            adbChanged = p.getBoolean(KEY_ADB_CHANGED, false)
        )
    }

    fun saveSession(session: Session) {
        prefs?.edit()
            ?.putBoolean(KEY_SESSION_ACTIVE, true)
            ?.putLong(KEY_SESSION_STARTED, session.startedAtWallMs)
            ?.apply { session.adbWasEnabled?.let { putBoolean(KEY_ADB_WAS, it) } ?: remove(KEY_ADB_WAS) }
            ?.putBoolean(KEY_ADB_CHANGED, session.adbChanged)
            ?.commit()
    }

    fun clearSession() {
        prefs?.edit()
            ?.remove(KEY_SESSION_ACTIVE)
            ?.remove(KEY_SESSION_STARTED)
            ?.remove(KEY_ADB_WAS)
            ?.remove(KEY_ADB_CHANGED)
            ?.commit()
    }

    // --- Event outbox ------------------------------------------------------

    fun pendingEvents(): List<PendingEvent> {
        val raw = prefs?.getString(KEY_EVENTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val payloadJson = o.optJSONObject("payload") ?: JSONObject()
                PendingEvent(
                    type = o.getString("type"),
                    payload = payloadJson.keys().asSequence().associateWith { k ->
                        payloadJson.opt(k).takeUnless { it == JSONObject.NULL }
                    },
                    timestamp = o.getString("timestamp")
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Dropping unreadable unlock event outbox: ${e.message}")
            emptyList()
        }
    }

    fun enqueueEvent(event: PendingEvent) {
        val events = (pendingEvents() + event).takeLast(MAX_PENDING_EVENTS)
        writeEvents(events)
    }

    /** Remove the first [count] events (the ones just delivered). */
    fun dropDelivered(count: Int) {
        writeEvents(pendingEvents().drop(count))
    }

    private fun writeEvents(events: List<PendingEvent>) {
        val arr = JSONArray()
        events.forEach { e ->
            arr.put(
                JSONObject()
                    .put("type", e.type)
                    .put("payload", JSONObject(e.payload))
                    .put("timestamp", e.timestamp)
            )
        }
        prefs?.edit()?.putString(KEY_EVENTS, arr.toString())?.commit()
    }

    companion object {
        private const val TAG = "LocalUnlockStore"
        private const val FILE_NAME = "local_unlock"
        const val NO_KEY = "none"
        const val MAX_PENDING_EVENTS = 50

        private const val KEY_SECRET = "key"
        private const val KEY_ID = "key_id"
        private const val KEY_FAILURES = "failures"
        private const val KEY_LOCKOUTS = "lockouts"
        private const val KEY_LOCKED_UNTIL = "locked_until"
        private const val KEY_LIMITER_BOOT = "limiter_boot"
        private const val KEY_SESSION_ACTIVE = "session_active"
        private const val KEY_SESSION_STARTED = "session_started"
        private const val KEY_ADB_WAS = "adb_was_enabled"
        private const val KEY_ADB_CHANGED = "adb_changed"
        private const val KEY_EVENTS = "pending_events"

        fun create(context: Context): LocalUnlockStore {
            val prefs = try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    FILE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Local unlock store unavailable — on-site unlock disabled", t)
                AgentTelemetryHolder.nonFatal(t, context = "local_unlock_store_init")
                null
            }
            return LocalUnlockStore(prefs)
        }
    }
}
