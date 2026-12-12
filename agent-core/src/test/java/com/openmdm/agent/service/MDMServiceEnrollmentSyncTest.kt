package com.openmdm.agent.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Boot fires the post-enrollment sync from the boot receiver and from the
 * launcher's onCreate and onNewIntent within a second or two. One sync must
 * cover them; a failed one must not block the next trigger.
 */
class MDMServiceEnrollmentSyncTest {

    private val window = MDMService.ENROLLMENT_SYNC_DEBOUNCE_MS

    @Test
    fun `first trigger runs`() {
        assertThat(MDMService.shouldRunEnrollmentSync(now = 5_000L, lastStartedAt = null)).isTrue()
    }

    @Test
    fun `triggers inside the window collapse into the first`() {
        assertThat(MDMService.shouldRunEnrollmentSync(now = 5_700L, lastStartedAt = 5_000L)).isFalse()
        assertThat(MDMService.shouldRunEnrollmentSync(now = 5_000L + window - 1, lastStartedAt = 5_000L)).isFalse()
    }

    @Test
    fun `a trigger after the window runs again`() {
        assertThat(MDMService.shouldRunEnrollmentSync(now = 5_000L + window, lastStartedAt = 5_000L)).isTrue()
    }
}
