package com.openmdm.agent.unlock

import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.unlock.UnlockAttemptLimiter.Companion.BASE_LOCKOUT_MS
import com.openmdm.agent.unlock.UnlockAttemptLimiter.Companion.MAX_LOCKOUT_MS
import com.openmdm.agent.unlock.UnlockAttemptLimiter.Outcome
import org.junit.Test

class UnlockAttemptLimiterTest {

    private var now = 1_000L
    private val wrong = { false }
    private val right = { true }

    @Test
    fun `counts down the attempts, then locks out`() {
        val limiter = UnlockAttemptLimiter({ now })
        assertThat((1..4).map { limiter.attempt(wrong) }).isEqualTo(
            listOf(Outcome.Rejected(4), Outcome.Rejected(3), Outcome.Rejected(2), Outcome.Rejected(1))
        )
        assertThat(limiter.attempt(wrong)).isEqualTo(Outcome.LockedOut(BASE_LOCKOUT_MS, justTriggered = true))
    }

    @Test
    fun `a locked screen never checks the code`() {
        val limiter = UnlockAttemptLimiter({ now })
        repeat(5) { limiter.attempt(wrong) }
        var checked = false
        val outcome = limiter.attempt { checked = true; true }
        assertThat(outcome).isInstanceOf(Outcome.LockedOut::class.java)
        assertThat((outcome as Outcome.LockedOut).justTriggered).isFalse()
        assertThat(checked).isFalse()
    }

    @Test
    fun `lockouts double and cap`() {
        val limiter = UnlockAttemptLimiter({ now })
        val durations = mutableListOf<Long>()
        repeat(8) {
            repeat(4) { limiter.attempt(wrong) }
            durations += (limiter.attempt(wrong) as Outcome.LockedOut).remainingMs
            now += MAX_LOCKOUT_MS
        }
        assertThat(durations.take(4)).isEqualTo(listOf(1L, 2L, 4L, 8L).map { it * BASE_LOCKOUT_MS })
        assertThat(durations.last()).isEqualTo(MAX_LOCKOUT_MS)
    }

    @Test
    fun `a correct code clears failures and lockouts`() {
        val limiter = UnlockAttemptLimiter({ now })
        repeat(5) { limiter.attempt(wrong) }
        now += BASE_LOCKOUT_MS
        assertThat(limiter.attempt(right)).isEqualTo(Outcome.Accepted)
        assertThat(limiter.state).isEqualTo(UnlockAttemptLimiter.State())
    }

    @Test
    fun `a reboot restarts an active lockout instead of clearing it`() {
        val before = UnlockAttemptLimiter({ now })
        repeat(5) { before.attempt(wrong) }
        // New boot: the elapsed clock starts near zero again.
        now = 10L
        val after = UnlockAttemptLimiter({ now }, before.state).apply { restoreAfterReboot() }
        assertThat(after.remainingLockoutMs()).isEqualTo(BASE_LOCKOUT_MS)
    }

    @Test
    fun `a lockout that ran out before a reboot stays over`() {
        val before = UnlockAttemptLimiter({ now })
        repeat(5) { before.attempt(wrong) }
        assertThat(before.expireIfEnded()).isFalse()
        now += BASE_LOCKOUT_MS
        assertThat(before.expireIfEnded()).isTrue()
        assertThat(before.expireIfEnded()).isFalse()
        now = 10L
        val after = UnlockAttemptLimiter({ now }, before.state).apply { restoreAfterReboot() }
        assertThat(after.remainingLockoutMs()).isEqualTo(0L)
        // The lockout count is kept: the next burst escalates.
        repeat(5) { after.attempt(wrong) }
        assertThat(after.remainingLockoutMs()).isEqualTo(2 * BASE_LOCKOUT_MS)
    }

    @Test
    fun `restoring without a lockout changes nothing`() {
        val limiter = UnlockAttemptLimiter({ now }, UnlockAttemptLimiter.State(failures = 2))
        limiter.restoreAfterReboot()
        assertThat(limiter.state).isEqualTo(UnlockAttemptLimiter.State(failures = 2))
    }
}
