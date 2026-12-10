package com.openmdm.agent.service

import android.os.SystemClock
import java.util.UUID

/** False without a target: commands that don't name a version always install. */
fun targetAlreadyInstalled(installedVersionCode: Long?, targetVersionCode: Long?): Boolean =
    installedVersionCode != null && targetVersionCode != null && installedVersionCode >= targetVersionCode

/**
 * Tracks installs in progress, one per package, until their real result arrives.
 *
 * A command that arrives during an install of the same APK waits for that install's
 * result instead of being reported as done. The wait is bounded: PackageInstaller's
 * result broadcast can never arrive, and that must not block the package until the
 * agent restarts. Only the time after commit counts, because a slow download fails
 * on its own and always releases the package.
 *
 * Uses elapsed time because the wall clock on these screens jumps after boot.
 */
class PendingInstalls(
    private val resultTimeoutMs: Long = DEFAULT_RESULT_TIMEOUT_MS,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val newInstallId: () -> String = { UUID.randomUUID().toString() }
) {
    sealed interface Claim {
        /**
         * The caller installs. [abandoned] commands never got a result and must be failed.
         * [installId] names this install: it rides on the result broadcast and goes back
         * to [release], so a late result from an abandoned install can't free this one.
         */
        data class Started(val abandoned: List<String>, val installId: String) : Claim

        /** Same APK already installing: the command gets that install's result. */
        data object Joined : Claim

        /** A different APK is installing: the command can't run now. */
        data object Conflict : Claim
    }

    private class Entry(val installId: String, val url: String, val sha256: String?, commandId: String) {
        val commandIds = linkedSetOf(commandId)
        var committedAt: Long? = null
    }

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun claim(packageName: String, commandId: String, url: String, sha256: String?): Claim {
        val entry = entries[packageName]
        if (entry != null && !entry.isExpired()) {
            if (!entry.isSameApk(url, sha256)) return Claim.Conflict
            entry.commandIds += commandId
            return Claim.Joined
        }
        val installId = newInstallId()
        entries[packageName] = Entry(installId, url, sha256, commandId)
        return Claim.Started(entry?.commandIds?.filter { it != commandId }.orEmpty(), installId)
    }

    /** Download finished and the session was committed: now waiting on the broadcast. */
    @Synchronized
    fun markCommitted(packageName: String) {
        entries[packageName]?.committedAt = now()
    }

    /**
     * Frees the package and returns the waiting commands, the one that started it first.
     *
     * [installId] is the result's install, from [Claim.Started]. A result for any
     * other install — one abandoned after the timeout whose broadcast came late —
     * frees nothing and returns no one: its commands were already failed as
     * abandoned, and the current install's commands wait for their own result.
     * Null (a result that carries no id) releases whatever holds the package.
     */
    @Synchronized
    fun release(packageName: String, installId: String? = null): List<String> {
        val entry = entries[packageName] ?: return emptyList()
        if (installId != null && installId != entry.installId) return emptyList()
        entries.remove(packageName)
        return entry.commandIds.toList()
    }

    private fun Entry.isExpired(): Boolean {
        val committed = committedAt ?: return false
        return now() - committed >= resultTimeoutMs
    }

    private fun Entry.isSameApk(otherUrl: String, otherSha256: String?): Boolean =
        if (sha256 != null && otherSha256 != null) {
            sha256.equals(otherSha256, ignoreCase = true)
        } else {
            url == otherUrl
        }

    companion object {
        /** Longer than both `pm install` fallbacks, at 120 s each. */
        const val DEFAULT_RESULT_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
