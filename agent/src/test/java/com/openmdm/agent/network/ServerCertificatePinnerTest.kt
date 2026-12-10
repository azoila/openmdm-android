package com.openmdm.agent.network

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The pinning helpers. What a given build pins is the app's business: a
 * production build should add its own test that its pins are trust anchors
 * (see [ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS] for why).
 */
class ServerCertificatePinnerTest {

    @Test
    fun `parsePins splits and trims`() {
        assertThat(ServerCertificatePinner.parsePins(" sha256/a= , ,sha256/b= "))
            .containsExactly("sha256/a=", "sha256/b=").inOrder()
        assertThat(ServerCertificatePinner.parsePins("")).isEmpty()
    }

    @Test
    fun `the Amazon preset holds only the long-lived roots`() {
        assertThat(ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS).containsAtLeast(
            "sha256/++MBgDH5WGvL9Bcn5Be30cRcL0f5O+NyoXuWtQdX1aI=", // Amazon Root CA 1
            "sha256/f0KW/FtqTjs108NpYj42SrGvOB2PpxIVM8nWxjPqJGE=", // Amazon Root CA 2
        )
        // A leaf and an intermediate that ACM renewals replace: never anchors.
        assertThat(ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS).containsNoneOf(
            "sha256/7fRQnPOo2oWUjYSg0m1+MLKJDhAnrs9AV9bjSF3dHRY=",
            "sha256/DxH4tt40L+eduF6szpY6TONlxhZhBd+pJ9wbHlQ2fuw=", // Amazon RSA 2048 M01
        )
    }

    @Test
    fun `pinning is off when the build configures no pins`() {
        assertThat(ServerCertificatePinner.configuredPins()).isEmpty()
    }
}
