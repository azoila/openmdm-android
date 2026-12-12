package com.openmdm.agent.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Android restarts a killed START_STICKY service with a null intent. Before
 * this gate, only ACTION_START started the heartbeat and the signal channel,
 * so after a low-memory kill the signal channel stayed off while WorkManager
 * heartbeats kept the device looking healthy.
 */
class MDMServiceStickyRestartTest {

    @Test
    fun `a sticky restart starts the loops`() {
        assertThat(MDMService.startsImplicitly(action = null, started = false)).isTrue()
    }

    @Test
    fun `the first intent of a new service starts the loops`() {
        assertThat(MDMService.startsImplicitly(MDMService.ACTION_SYNC_NOW, started = false)).isTrue()
        assertThat(MDMService.startsImplicitly(MDMService.ACTION_PROCESS_COMMAND, started = false)).isTrue()
    }

    @Test
    fun `nothing starts twice`() {
        assertThat(MDMService.startsImplicitly(action = null, started = true)).isFalse()
        assertThat(MDMService.startsImplicitly(MDMService.ACTION_SYNC_NOW, started = true)).isFalse()
    }

    @Test
    fun `ACTION_START starts itself and ACTION_STOP never starts`() {
        assertThat(MDMService.startsImplicitly(MDMService.ACTION_START, started = false)).isFalse()
        assertThat(MDMService.startsImplicitly(MDMService.ACTION_STOP, started = false)).isFalse()
    }
}
