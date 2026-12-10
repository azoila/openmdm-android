package com.openmdm.agent.kiosk

import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.kiosk.KioskRelaunchPolicy.Companion.QUICK_RETRY_DELAY_MS
import com.openmdm.agent.kiosk.KioskRelaunchPolicy.Companion.ROUND_BASE_DELAY_MS
import com.openmdm.agent.kiosk.KioskRelaunchPolicy.Companion.ROUND_MAX_DELAY_MS
import com.openmdm.agent.kiosk.KioskRelaunchPolicy.Companion.STABLE_RUN_MS
import com.openmdm.agent.kiosk.KioskRelaunchPolicy.Decision
import org.junit.Before
import org.junit.Test

class KioskRelaunchPolicyTest {

    private var now = 0L
    private lateinit var policy: KioskRelaunchPolicy

    @Before
    fun setup() {
        now = 1_000_000L
        policy = KioskRelaunchPolicy(clock = { now }, maxQuickRetries = 3)
    }

    /** Launch, run for [runMs], fall back to the launcher. */
    private fun crashAfter(runMs: Long): Decision {
        policy.onLaunched()
        now += runMs
        return policy.onReturned()
    }

    @Test
    fun `quick retries first, then gives up with a recovery delay`() {
        assertThat(crashAfter(3_000)).isEqualTo(Decision.Retry(1, QUICK_RETRY_DELAY_MS))
        assertThat(crashAfter(3_000)).isEqualTo(Decision.Retry(2, QUICK_RETRY_DELAY_MS))
        assertThat(crashAfter(3_000)).isEqualTo(Decision.Retry(3, QUICK_RETRY_DELAY_MS))
        assertThat(crashAfter(3_000)).isEqualTo(Decision.GiveUp(1, ROUND_BASE_DELAY_MS))
    }

    @Test
    fun `never stops relaunching while the app keeps dying - backoff doubles and caps`() {
        val giveUps = mutableListOf<Decision.GiveUp>()
        repeat(40) {
            val d = crashAfter(3_000)
            if (d is Decision.GiveUp) giveUps += d
        }
        assertThat(giveUps.map { it.round }).isEqualTo((1..10).toList())
        assertThat(giveUps.map { it.delayMs }.take(4)).isEqualTo(
            listOf(5L, 10L, 20L, 30L).map { it * 60_000 }
        )
        assertThat(giveUps.all { it.delayMs <= ROUND_MAX_DELAY_MS }).isTrue()
    }

    @Test
    fun `a stable run starts over - an old crash count does not carry into a new problem`() {
        // Before 1.17: three crashes hours apart in one boot meant giving up.
        repeat(3) { crashAfter(3_000) }
        assertThat(crashAfter(STABLE_RUN_MS)).isEqualTo(Decision.Retry(1, QUICK_RETRY_DELAY_MS))
    }

    @Test
    fun `a stable run also resets the round backoff`() {
        repeat(8) { crashAfter(3_000) } // two rounds given up
        assertThat(crashAfter(STABLE_RUN_MS)).isEqualTo(Decision.Retry(1, QUICK_RETRY_DELAY_MS))
        repeat(2) { crashAfter(3_000) } // retries 2 and 3
        assertThat(crashAfter(3_000)).isEqualTo(Decision.GiveUp(1, ROUND_BASE_DELAY_MS))
    }

    @Test
    fun `reset clears everything`() {
        repeat(5) { crashAfter(3_000) }
        policy.reset()
        assertThat(crashAfter(3_000)).isEqualTo(Decision.Retry(1, QUICK_RETRY_DELAY_MS))
    }

    @Test
    fun `round delay stays capped for very large rounds`() {
        assertThat(KioskRelaunchPolicy.roundDelayMs(1)).isEqualTo(ROUND_BASE_DELAY_MS)
        assertThat(KioskRelaunchPolicy.roundDelayMs(1_000)).isEqualTo(ROUND_MAX_DELAY_MS)
    }
}
