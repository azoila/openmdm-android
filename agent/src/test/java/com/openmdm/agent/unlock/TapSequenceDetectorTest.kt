package com.openmdm.agent.unlock

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TapSequenceDetectorTest {

    @Test
    fun `fires on the seventh quick tap and starts over`() {
        val d = TapSequenceDetector()
        val results = (0 until 14).map { d.onTap(it * 300L) }
        assertThat(results.indices.filter { results[it] }).isEqualTo(listOf(6, 13))
    }

    @Test
    fun `a pause restarts the count`() {
        val d = TapSequenceDetector()
        repeat(6) { d.onTap(it * 300L) }
        assertThat(d.onTap(6 * 300L + 2_000L)).isFalse()
    }
}
