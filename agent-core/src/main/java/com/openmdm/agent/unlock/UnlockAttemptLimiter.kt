package com.openmdm.agent.unlock

/**
 * Throttles wrong unlock codes: [MAX_FAILURES] in a row lock the screen out
 * for [lockoutMs], doubling each time up to [MAX_LOCKOUT_MS]. A correct code
 * clears everything. At the cap that is ~240 guesses a day against 10^8
 * codes.
 *
 * Pure: the clock is injected (elapsedRealtime on the device). [State] is
 * what the caller persists; after a reboot the elapsed clock restarts, so the
 * caller restores an active lockout as a fresh full lockout (see
 * [restoreAfterReboot]) rather than letting a power cycle clear it. A lockout
 * that has run out must be cleared and persisted with [expireIfEnded], or the
 * next reboot cannot tell it apart from an active one and restarts it.
 */
class UnlockAttemptLimiter(
    private val clock: () -> Long,
    initial: State = State()
) {
    data class State(
        val failures: Int = 0,
        val lockouts: Int = 0,
        /** Elapsed-clock time the lockout ends; 0 when not locked. */
        val lockedUntil: Long = 0L
    )

    sealed interface Outcome {
        data object Accepted : Outcome
        data class Rejected(val attemptsLeft: Int) : Outcome
        /** [justTriggered]: this attempt was the one that started the lockout. */
        data class LockedOut(val remainingMs: Long, val justTriggered: Boolean = false) : Outcome
    }

    var state: State = initial
        private set

    fun remainingLockoutMs(): Long = (state.lockedUntil - clock()).coerceAtLeast(0L)

    /** [correct] is only consulted when not locked out, so a locked screen leaks nothing. */
    fun attempt(correct: () -> Boolean): Outcome {
        val remaining = remainingLockoutMs()
        if (remaining > 0) return Outcome.LockedOut(remaining)

        if (correct()) {
            state = State()
            return Outcome.Accepted
        }

        val failures = state.failures + 1
        if (failures < MAX_FAILURES) {
            state = state.copy(failures = failures, lockedUntil = 0L)
            return Outcome.Rejected(MAX_FAILURES - failures)
        }

        val lockouts = state.lockouts + 1
        val duration = lockoutMs(lockouts)
        state = State(failures = 0, lockouts = lockouts, lockedUntil = clock() + duration)
        return Outcome.LockedOut(duration, justTriggered = true)
    }

    /**
     * Clears a lockout that has run out. Returns true when the state changed
     * and must be persisted.
     */
    fun expireIfEnded(): Boolean {
        if (state.lockedUntil == 0L || clock() < state.lockedUntil) return false
        state = state.copy(lockedUntil = 0L)
        return true
    }

    /** The persisted lockout was set against the previous boot's clock: restart it in full. */
    fun restoreAfterReboot() {
        if (state.lockedUntil > 0L) {
            state = state.copy(lockedUntil = clock() + lockoutMs(state.lockouts))
        }
    }

    companion object {
        const val MAX_FAILURES = 5
        const val BASE_LOCKOUT_MS = 60_000L
        const val MAX_LOCKOUT_MS = 30 * 60_000L

        fun lockoutMs(lockouts: Int): Long {
            if (lockouts <= 1) return BASE_LOCKOUT_MS
            val factor = 1L shl (lockouts - 1).coerceAtMost(10)
            return (BASE_LOCKOUT_MS * factor).coerceAtMost(MAX_LOCKOUT_MS)
        }
    }
}
