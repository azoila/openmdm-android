package com.openmdm.agent.kiosk

/**
 * Decides what the launcher does each time the kiosk app falls back to it.
 *
 * Before 1.17 the launcher retried [maxQuickRetries] times and then stayed on
 * the launcher until the next boot. On two field units (Oct–Nov 2026) the kiosk app died
 * seconds after every launch, so each ignition gave 4 attempts and then hours
 * of a dark screen in a moving car. The counter also never reset, so a kiosk app
 * that ran fine for hours and crashed three times in the same boot was given up
 * on as well.
 *
 * Now a round of quick retries is followed by a recovery relaunch after an
 * exponential backoff ([roundDelayMs]), forever, while the device stays on. A
 * run that lasts [STABLE_RUN_MS] counts as healthy and starts over from zero.
 *
 * Pure: the clock is injected so the policy is unit-testable.
 */
class KioskRelaunchPolicy(
    private val clock: () -> Long,
    private val maxQuickRetries: Int = KioskBootOrchestrator.MAX_KIOSK_RETRIES
) {

    sealed interface Decision {
        /** Relaunch after [delayMs]; [attempt] counts from 1 within the round. */
        data class Retry(val attempt: Int, val delayMs: Long) : Decision

        /**
         * The round is exhausted: report it and relaunch after [delayMs].
         * [round] counts from 1 since the last healthy run.
         */
        data class GiveUp(val round: Int, val delayMs: Long) : Decision
    }

    private var quickAttempts = 0
    private var rounds = 0
    private var lastLaunchAt: Long? = null

    /** Call right after starting the kiosk app. */
    fun onLaunched() {
        lastLaunchAt = clock()
    }

    /** Call when the kiosk app returned to the launcher. */
    fun onReturned(): Decision {
        val last = lastLaunchAt
        if (last != null && clock() - last >= STABLE_RUN_MS) {
            quickAttempts = 0
            rounds = 0
        }

        quickAttempts++
        if (quickAttempts <= maxQuickRetries) {
            return Decision.Retry(quickAttempts, QUICK_RETRY_DELAY_MS)
        }

        quickAttempts = 0
        rounds++
        return Decision.GiveUp(rounds, roundDelayMs(rounds))
    }

    /** Kiosk left on purpose (exitKiosk, app update) or re-entered from scratch. */
    fun reset() {
        quickAttempts = 0
        rounds = 0
        lastLaunchAt = null
    }

    companion object {
        /** Pause between quick retries inside a round. */
        const val QUICK_RETRY_DELAY_MS = 5_000L

        /** A run at least this long means the app works; the next crash starts fresh. */
        const val STABLE_RUN_MS = 2 * 60 * 1000L

        /** Wait before the first recovery relaunch; doubles each round. */
        const val ROUND_BASE_DELAY_MS = 5 * 60 * 1000L

        /**
         * Cap on the wait between rounds. Kept well under the server's 2 h
         * window for `kiosk_app_gave_up`, so a screen that keeps failing stays
         * flagged instead of flickering back to "not playing".
         */
        const val ROUND_MAX_DELAY_MS = 30 * 60 * 1000L

        fun roundDelayMs(round: Int): Long {
            if (round <= 1) return ROUND_BASE_DELAY_MS
            // Shift capped well before overflow; the min() does the real capping.
            val factor = 1L shl (round - 1).coerceAtMost(10)
            return (ROUND_BASE_DELAY_MS * factor).coerceAtMost(ROUND_MAX_DELAY_MS)
        }
    }
}
