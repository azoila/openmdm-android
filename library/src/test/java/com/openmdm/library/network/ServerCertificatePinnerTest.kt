package com.openmdm.library.network

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pinning configuration.
 *
 * This code shipped for months returning `null` unconditionally, because it read
 * BuildConfig fields the gradle build never defined — so TLS pinning was OFF in
 * every build while looking, from the source, entirely present. The tests below
 * pin the contract that made that possible to miss: what "configured" means, and
 * what happens when it isn't.
 */
class ServerCertificatePinnerTest {

    private val pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val backup = "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="

    @Test
    fun `returns a pinner when host and pin are configured`() {
        val pinner = ServerCertificatePinner.create("mdm.example.com", pin)

        assertThat(pinner).isNotNull()
        assertThat(pinner!!.findMatchingPins("mdm.example.com")).isNotEmpty()
    }

    @Test
    fun `accepts a backup pin so a cert rotation is not an outage`() {
        // Shipping only one pin means a certificate expiry is an outage you
        // cannot fix remotely — the devices can no longer reach you to be fixed.
        val pinner = ServerCertificatePinner.create("mdm.example.com", pin, backup)

        assertThat(pinner!!.findMatchingPins("mdm.example.com")).hasSize(2)
    }

    @Test
    fun `is disabled when the host is missing`() {
        assertThat(ServerCertificatePinner.create(null, pin)).isNull()
        assertThat(ServerCertificatePinner.create("", pin)).isNull()
    }

    @Test
    fun `is disabled when the pin is missing`() {
        assertThat(ServerCertificatePinner.create("mdm.example.com", null)).isNull()
        assertThat(ServerCertificatePinner.create("mdm.example.com", "  ")).isNull()
    }

    @Test
    fun `does not pin a host it was not configured for`() {
        val pinner = ServerCertificatePinner.create("mdm.example.com", pin)

        assertThat(pinner!!.findMatchingPins("evil.example.com")).isEmpty()
    }

    @Test
    fun `accepts every pin in a list, ignoring blanks and repeats`() {
        val pinner = ServerCertificatePinner.create("mdm.example.com", listOf(pin, " ", backup, pin))

        assertThat(pinner!!.findMatchingPins("mdm.example.com")).hasSize(2)
    }

    @Test
    fun `an empty pin list disables pinning`() {
        assertThat(ServerCertificatePinner.create("mdm.example.com", emptyList())).isNull()
    }

    @Test
    fun `parsePins splits and trims`() {
        assertThat(ServerCertificatePinner.parsePins(" sha256/a= , ,sha256/b= "))
            .containsExactly("sha256/a=", "sha256/b=").inOrder()
        assertThat(ServerCertificatePinner.parsePins("")).isEmpty()
        assertThat(ServerCertificatePinner.parsePins(null)).isEmpty()
    }

    @Test
    fun `the Amazon preset holds the roots, never what ACM renewals replace`() {
        // A fleet that pinned this leaf and the M01 intermediate lost its
        // server when ACM renewed from a new intermediate (2026-11-11).
        assertThat(ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS).containsAtLeast(
            "sha256/++MBgDH5WGvL9Bcn5Be30cRcL0f5O+NyoXuWtQdX1aI=", // Amazon Root CA 1
            "sha256/f0KW/FtqTjs108NpYj42SrGvOB2PpxIVM8nWxjPqJGE=", // Amazon Root CA 2
        )
        assertThat(ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS).containsNoneOf(
            "sha256/7fRQnPOo2oWUjYSg0m1+MLKJDhAnrs9AV9bjSF3dHRY=",
            "sha256/DxH4tt40L+eduF6szpY6TONlxhZhBd+pJ9wbHlQ2fuw=", // Amazon RSA 2048 M01
        )
    }
}
