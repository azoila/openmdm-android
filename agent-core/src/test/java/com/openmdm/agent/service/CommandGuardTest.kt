package com.openmdm.agent.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CommandGuardTest {

    @Test
    fun `a command runs once at a time`() {
        val guard = CommandGuard()
        assertThat(guard.startRun("c1")).isTrue()
        assertThat(guard.startRun("c1")).isFalse()
        assertThat(guard.startRun("c2")).isTrue()
        guard.endRun("c1")
        assertThat(guard.startRun("c1")).isTrue()
    }

    @Test
    fun `a delivery is accepted once within the window`() {
        var now = 0L
        val guard = CommandGuard(deliveryTtlMs = 1_000, clock = { now })
        assertThat(guard.claimDelivery("c1")).isTrue()
        now = 500
        assertThat(guard.claimDelivery("c1")).isFalse()
        assertThat(guard.claimDelivery("c2")).isTrue()
    }

    @Test
    fun `a delivery is accepted again after the window`() {
        var now = 0L
        val guard = CommandGuard(deliveryTtlMs = 1_000, clock = { now })
        assertThat(guard.claimDelivery("c1")).isTrue()
        now = 1_000
        assertThat(guard.claimDelivery("c1")).isTrue()
    }
}
