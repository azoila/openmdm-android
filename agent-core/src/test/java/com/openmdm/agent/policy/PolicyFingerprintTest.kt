package com.openmdm.agent.policy

import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
import org.junit.Test

class PolicyFingerprintTest {

    private val settings = mapOf(
        "kioskMode" to true,
        "mainApp" to "com.example.kiosk",
        "allowedApps" to listOf("com.example.kiosk", "com.example.kiosk.dev"),
        "heartbeatInterval" to 60,
        "nested" to mapOf("b" to 2, "a" to null),
    )

    @Test
    fun `key order does not change the fingerprint`() {
        val reordered = linkedMapOf<String, Any?>(
            "nested" to linkedMapOf("a" to null, "b" to 2),
            "heartbeatInterval" to 60,
            "allowedApps" to listOf("com.example.kiosk", "com.example.kiosk.dev"),
            "mainApp" to "com.example.kiosk",
            "kioskMode" to true,
        )
        assertThat(PolicyFingerprint.of("3", reordered)).isEqualTo(PolicyFingerprint.of("3", settings))
    }

    @Test
    fun `a policy round-tripped through Gson fingerprints the same`() {
        // The worker hands the policy to the service as JSON: 60 comes back as 60.0.
        val json = Gson().toJson(settings)
        @Suppress("UNCHECKED_CAST")
        val parsed = Gson().fromJson(json, Map::class.java) as Map<String, Any?>
        assertThat(parsed["heartbeatInterval"]).isEqualTo(60.0)
        assertThat(PolicyFingerprint.of("3", parsed)).isEqualTo(PolicyFingerprint.of("3", settings))
    }

    @Test
    fun `a changed setting, list order or version changes the fingerprint`() {
        val base = PolicyFingerprint.of("3", settings)
        assertThat(PolicyFingerprint.of("3", settings + ("kioskMode" to false))).isNotEqualTo(base)
        assertThat(PolicyFingerprint.of("3", settings + ("allowedApps" to listOf("com.example.kiosk.dev", "com.example.kiosk"))))
            .isNotEqualTo(base)
        assertThat(PolicyFingerprint.of("4", settings)).isNotEqualTo(base)
        assertThat(PolicyFingerprint.of(null, settings)).isNotEqualTo(base)
    }

    @Test
    fun `a null value counts as an absent key`() {
        assertThat(PolicyFingerprint.of("1", mapOf("mainApp" to null, "kioskMode" to true)))
            .isEqualTo(PolicyFingerprint.of("1", mapOf("kioskMode" to true)))
    }

    @Test
    fun `needsApply is true until the same fingerprint was applied`() {
        val fp = PolicyFingerprint.of("1", settings)
        assertThat(PolicyFingerprint.needsApply(fp, null)).isTrue()
        assertThat(PolicyFingerprint.needsApply(fp, "other")).isTrue()
        assertThat(PolicyFingerprint.needsApply(fp, fp)).isFalse()
    }
}
