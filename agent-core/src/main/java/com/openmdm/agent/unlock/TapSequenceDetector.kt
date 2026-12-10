package com.openmdm.agent.unlock

/**
 * Hidden gesture that opens the unlock screen: [requiredTaps] taps, each
 * within [maxGapMs] of the previous one. Pure so the launcher can unit-test
 * it; the kiosk app has its own copy of the same rule.
 */
class TapSequenceDetector(
    private val requiredTaps: Int = REQUIRED_TAPS,
    private val maxGapMs: Long = MAX_GAP_MS
) {
    private var count = 0
    private var lastTapAt = Long.MIN_VALUE

    /** Returns true on the tap that completes the sequence (and starts over). */
    fun onTap(now: Long): Boolean {
        count = if (lastTapAt != Long.MIN_VALUE && now - lastTapAt <= maxGapMs) count + 1 else 1
        lastTapAt = now
        if (count >= requiredTaps) {
            count = 0
            lastTapAt = Long.MIN_VALUE
            return true
        }
        return false
    }

    companion object {
        const val REQUIRED_TAPS = 7
        const val MAX_GAP_MS = 1_000L
    }
}
