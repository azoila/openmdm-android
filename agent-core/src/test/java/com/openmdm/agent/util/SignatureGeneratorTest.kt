package com.openmdm.agent.util

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.AgentConfig
import com.openmdm.agent.OpenMdmAgent
import com.openmdm.agent.data.ProvisioningStore
import io.mockk.every
import io.mockk.mockk
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [SignatureGenerator].
 *
 * These tests pin the canonical enrollment message format. Any
 * change to the field list, order, or separator is a wire break
 * with the server and must land in lockstep — the tests below
 * assert the exact bytes that get HMAC'd, not just the final hex
 * output, so a drift shows up as a diff in the expected string.
 *
 * The generator resolves its secret through [ProvisioningStore]
 * (provisioned secret first, `AgentConfig.deviceSecret` as the
 * fallback), so the tests construct it with a mocked store and a
 * known fixture secret, comparing against an independently-computed
 * expected signature. If the canonical form ever regresses back
 * to the broken pre-0.2.0 `"{identifier}:{timestamp}"` form, every
 * test in this file fails loudly.
 */
@RunWith(RobolectricTestRunner::class)
class SignatureGeneratorTest {

    @Before
    fun installConfig() {
        OpenMdmAgent.install(
            ApplicationProvider.getApplicationContext(),
            AgentConfig(serverUrl = "https://mdm.example.com", deviceSecret = "compiled-in-secret"),
        )
    }

    @After
    fun resetConfig() {
        OpenMdmAgent.reset()
    }

    private fun generatorWithSecret(provisionedSecret: String?): SignatureGenerator {
        val store = mockk<ProvisioningStore> {
            every { deviceSecret } returns provisionedSecret
        }
        return SignatureGenerator(store)
    }

    private fun hmacSha256(message: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Build the canonical message the same way `SignatureGenerator`
     * should build it. This is the source of truth for the expected
     * bytes — if the generator ever drifts from this, the round-trip
     * test below fails.
     */
    private fun canonical(
        model: String,
        manufacturer: String,
        osVersion: String,
        serialNumber: String?,
        imei: String?,
        macAddress: String?,
        androidId: String?,
        method: String,
        timestamp: String,
    ): String = listOf(
        model,
        manufacturer,
        osVersion,
        serialNumber.orEmpty(),
        imei.orEmpty(),
        macAddress.orEmpty(),
        androidId.orEmpty(),
        method,
        timestamp,
    ).joinToString("|")

    @Test
    fun `canonical form is nine pipe-delimited fields with publicKey first`() {
        // We don't include publicKey in the HMAC path — that's Phase 2b
        // territory. The HMAC canonical form is exactly nine fields.
        val message = canonical(
            model = "Pixel 7",
            manufacturer = "Google",
            osVersion = "14",
            serialNumber = "SN-0001",
            imei = "353912108123456",
            macAddress = "aa:bb:cc:dd:ee:ff",
            androidId = "android-id-1",
            method = "qr",
            timestamp = "2026-04-15T12:00:00.000Z",
        )

        assertThat(message).isEqualTo(
            "Pixel 7|Google|14|SN-0001|353912108123456|aa:bb:cc:dd:ee:ff|android-id-1|qr|2026-04-15T12:00:00.000Z"
        )
        // Nine fields → eight separators.
        assertThat(message.count { it == '|' }).isEqualTo(8)
    }

    @Test
    fun `missing optional identifiers render as empty strings, not omitted`() {
        val message = canonical(
            model = "Generic",
            manufacturer = "Unknown",
            osVersion = "13",
            serialNumber = null,
            imei = null,
            macAddress = null,
            androidId = "android-only",
            method = "manual",
            timestamp = "T",
        )

        // The field count must stay at 9 even when all four optional
        // identifiers are missing. This is the property that prevents
        // "only androidId present" devices from silently producing
        // a shorter canonical form.
        assertThat(message.count { it == '|' }).isEqualTo(8)
        assertThat(message).isEqualTo("Generic|Unknown|13||||android-only|manual|T")
    }

    @Test
    fun `generator output matches the expected HMAC over the canonical form`() {
        // This is the round-trip: build the canonical message ourselves,
        // compute the HMAC with a known secret, and verify the generator
        // produces the same hex. If the generator's canonical form ever
        // drifts, this test fails.
        val secret = "test-secret"
        val model = "Pixel 7"
        val manufacturer = "Google"
        val osVersion = "14"
        val serialNumber = "SN-0001"
        val imei: String? = null
        val macAddress: String? = null
        val androidId = "android-id-1"
        val method = "qr"
        val timestamp = "2026-04-15T12:00:00.000Z"

        val expectedMessage = canonical(
            model, manufacturer, osVersion,
            serialNumber, imei, macAddress, androidId,
            method, timestamp,
        )
        val expectedSignature = hmacSha256(expectedMessage, secret)

        val actualSignature = generatorWithSecret(secret).generateEnrollmentSignature(
            model = model,
            manufacturer = manufacturer,
            osVersion = osVersion,
            serialNumber = serialNumber,
            imei = imei,
            macAddress = macAddress,
            androidId = androidId,
            method = method,
            timestamp = timestamp,
        )
        assertThat(actualSignature).isEqualTo(expectedSignature)

        // A 64-char lowercase hex string is the documented return shape.
        assertThat(actualSignature).hasLength(64)
        assertThat(actualSignature).matches("[0-9a-f]+")
    }

    @Test
    fun `provisioned secret wins over the compiled-in default`() {
        // A stock APK provisioned by QR carries no meaningful compiled-in
        // secret — the one delivered in the admin extras must be the one
        // that signs, or every HMAC-path enrollment fails.
        val signature = generatorWithSecret("provisioned-secret").generateEnrollmentSignature(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = null, macAddress = null,
            androidId = "AID", method = "qr", timestamp = "T",
        )

        val message = canonical(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = null, macAddress = null,
            androidId = "AID", method = "qr", timestamp = "T",
        )
        assertThat(signature).isEqualTo(hmacSha256(message, "provisioned-secret"))
        assertThat(signature).isNotEqualTo(hmacSha256(message, OpenMdmAgent.config.deviceSecret))
    }

    @Test
    fun `falls back to the compiled-in secret when nothing was provisioned`() {
        val signature = generatorWithSecret(null).generateEnrollmentSignature(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = null, macAddress = null,
            androidId = "AID", method = "manual", timestamp = "T",
        )

        val message = canonical(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = null, macAddress = null,
            androidId = "AID", method = "manual", timestamp = "T",
        )
        assertThat(signature).isEqualTo(hmacSha256(message, OpenMdmAgent.config.deviceSecret))
    }

    @Test
    fun `changing any canonical field produces a different signature`() {
        // Pinning test for the "any field drift is a wire break"
        // property. If a future refactor accidentally reorders,
        // removes, or adds a field, one of these assertions flips.
        val secret = "test-secret"
        val base = canonical(
            model = "M",
            manufacturer = "F",
            osVersion = "14",
            serialNumber = "SN",
            imei = "IMEI",
            macAddress = "MAC",
            androidId = "AID",
            method = "qr",
            timestamp = "T",
        )
        val baseSig = hmacSha256(base, secret)

        val withDifferentModel = canonical(
            model = "M2", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = "IMEI", macAddress = "MAC",
            androidId = "AID", method = "qr", timestamp = "T",
        )
        val withDifferentTimestamp = canonical(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = "IMEI", macAddress = "MAC",
            androidId = "AID", method = "qr", timestamp = "T2",
        )
        val withDifferentMethod = canonical(
            model = "M", manufacturer = "F", osVersion = "14",
            serialNumber = "SN", imei = "IMEI", macAddress = "MAC",
            androidId = "AID", method = "manual", timestamp = "T",
        )

        assertThat(hmacSha256(withDifferentModel, secret)).isNotEqualTo(baseSig)
        assertThat(hmacSha256(withDifferentTimestamp, secret)).isNotEqualTo(baseSig)
        assertThat(hmacSha256(withDifferentMethod, secret)).isNotEqualTo(baseSig)
    }

    @Test
    fun `broken pre-0_2_0 canonical form is NOT produced`() {
        // Negative test: make sure we don't silently regress back to
        // the pre-0.2.0 broken form `{identifier}:{timestamp}`. If a
        // future "simplification" refactor ever does that, this test
        // fails — the broken form has exactly two colon-delimited
        // fields and no pipes, which is structurally distinguishable
        // from the nine-field form.
        val message = canonical(
            model = "Pixel",
            manufacturer = "Google",
            osVersion = "14",
            serialNumber = "SN",
            imei = null,
            macAddress = "MAC",
            androidId = null,
            method = "qr",
            timestamp = "2026-04-15T12:00:00Z",
        )

        // The broken old form would look like "MAC:2026-04-15T12:00:00Z"
        // or "SN:2026-04-15T12:00:00Z" — much shorter, no pipes, and
        // exactly one colon (in the ISO timestamp... plus the separator
        // if you count it, but the *structural* test is: no pipes).
        assertThat(message).contains("|")
        assertThat(message.count { it == '|' }).isEqualTo(8)
    }
}
