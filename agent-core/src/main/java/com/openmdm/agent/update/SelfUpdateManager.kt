package com.openmdm.agent.update

import com.openmdm.agent.OpenMdmAgent
import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.selfUpdateDataStore: DataStore<Preferences> by preferencesDataStore(name = "self_update")

/**
 * Persistent self-update state that survives process death during APK replacement.
 *
 * When the agent updates itself, the process dies mid-install. The in-memory
 * pendingInstalls map is lost, and InstallResultReceiver never fires for the
 * self-update. This manager persists state to DataStore before the install begins,
 * and reads it back after MY_PACKAGE_REPLACED restarts the service.
 */
@Singleton
class SelfUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "OpenMDM.SelfUpdate"
    }

    private object Keys {
        val COMMAND_ID = stringPreferencesKey("command_id")
        val UPDATE_ID = stringPreferencesKey("update_id")
        val FROM_VERSION = stringPreferencesKey("from_version")
        val TO_VERSION = stringPreferencesKey("to_version")
        val STARTED_AT = longPreferencesKey("started_at")
    }

    data class PendingSelfUpdate(
        val commandId: String,
        val updateId: String?,
        val fromVersion: String,
        val toVersion: String,
        val startedAt: Long
    )

    /**
     * Persist self-update state BEFORE starting the install.
     * DataStore atomic write: either all fields persist or none.
     */
    suspend fun persistPreUpdate(
        commandId: String,
        updateId: String?,
        fromVersion: String,
        toVersion: String
    ) {
        Log.i(TAG, "Persisting pre-update state: $fromVersion -> $toVersion (command=$commandId, update=$updateId)")
        context.selfUpdateDataStore.edit { prefs ->
            prefs[Keys.COMMAND_ID] = commandId
            if (updateId != null) {
                prefs[Keys.UPDATE_ID] = updateId
            } else {
                prefs.remove(Keys.UPDATE_ID)
            }
            prefs[Keys.FROM_VERSION] = fromVersion
            prefs[Keys.TO_VERSION] = toVersion
            prefs[Keys.STARTED_AT] = System.currentTimeMillis()
        }
    }

    /**
     * Read pending self-update state, or null if none exists.
     */
    suspend fun getPendingSelfUpdate(): PendingSelfUpdate? {
        val prefs = context.selfUpdateDataStore.data.first()
        val commandId = prefs[Keys.COMMAND_ID] ?: return null
        val toVersion = prefs[Keys.TO_VERSION] ?: return null

        return PendingSelfUpdate(
            commandId = commandId,
            updateId = prefs[Keys.UPDATE_ID],
            fromVersion = prefs[Keys.FROM_VERSION] ?: "unknown",
            toVersion = toVersion,
            startedAt = prefs[Keys.STARTED_AT] ?: 0L
        )
    }

    /**
     * Verify the update succeeded by comparing current version to expected target.
     */
    fun verifyUpdate(pending: PendingSelfUpdate): Boolean {
        val currentVersion = OpenMdmAgent.versionName
        val matches = currentVersion == pending.toVersion
        Log.i(TAG, "Verifying update: current=$currentVersion, expected=${pending.toVersion}, match=$matches")
        return matches
    }

    /**
     * Clear all pending self-update state after verification/reporting.
     */
    suspend fun clearPendingUpdate() {
        Log.i(TAG, "Clearing pending self-update state")
        context.selfUpdateDataStore.edit { it.clear() }
    }
}
