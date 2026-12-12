package com.openmdm.agent.util

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class NetworkLocationTest {

    private val off = mapOf("networkEnabled" to false, "networkProviderPackage" to "com.example.nlp")
    private val on = mapOf("networkEnabled" to true, "networkProviderPackage" to "com.example.nlp")
    private val gotFix = mapOf("got" to true, "accuracy" to 900f)
    private val noFix = mapOf("got" to false)

    @Test
    fun `report only when the provider is off`() {
        assertThat(NetworkLocation.verdict(off, off, attempted = false, fix = null))
            .isEqualTo("Network location off (report only)")
    }

    @Test
    fun `already on with a fix`() {
        assertThat(NetworkLocation.verdict(on, on, attempted = false, fix = gotFix))
            .isEqualTo("Network location already on and working")
    }

    @Test
    fun `already on without a fix points at the provider`() {
        assertThat(NetworkLocation.verdict(on, on, attempted = false, fix = noFix))
            .isEqualTo("Network location already on, but no fix: provider or consent")
    }

    @Test
    fun `turned on and working`() {
        assertThat(NetworkLocation.verdict(off, on, attempted = true, fix = gotFix))
            .isEqualTo("Network location turned on and working")
    }

    @Test
    fun `turned on but no fix`() {
        assertThat(NetworkLocation.verdict(off, on, attempted = true, fix = noFix))
            .isEqualTo("Network location turned on, but no fix: provider or consent")
    }

    @Test
    fun `every write refused`() {
        assertThat(NetworkLocation.verdict(off, off, attempted = true, fix = null))
            .isEqualTo("Off: Android refused every write available to the agent")
    }

    @Test
    fun `no provider installed`() {
        val bare = mapOf("networkEnabled" to false)
        assertThat(NetworkLocation.verdict(bare, bare, attempted = true, fix = null))
            .isEqualTo("Off: no network location provider installed")
    }
}
