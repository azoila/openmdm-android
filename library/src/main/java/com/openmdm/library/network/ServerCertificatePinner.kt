package com.openmdm.library.network

import android.util.Log
import com.openmdm.library.telemetry.MdmTelemetryHolder
import okhttp3.CertificatePinner

/**
 * TLS certificate pinning for the OpenMDM server connection.
 *
 * ## Why this matters
 *
 * Device-pinned-key enrollment is **not secure without TLS pinning**. On first
 * enrollment the device generates a keypair and submits its public key over
 * HTTPS; the server pins that key to the device row. If an attacker can MITM
 * that first connection with their own TLS certificate, they receive the
 * device's public key and pin *themselves* against the attacker's server. After
 * that, the attacker owns the device's identity forever.
 *
 * The HMAC enrollment path survives a first-enroll MITM because the shared
 * secret backstops it. The pinned-key path has no such backstop. **Pinning must
 * ship with pinned-key enrollment**, or the feature is a net security
 * regression.
 *
 * ## Obtaining a pin
 *
 * The pin is the base64 SHA-256 of the server's Subject Public Key Info:
 *
 * ```bash
 * openssl s_client -servername mdm.example.com -connect mdm.example.com:443 </dev/null 2>/dev/null \
 *   | openssl x509 -pubkey -noout \
 *   | openssl pkey -pubin -outform der \
 *   | openssl dgst -sha256 -binary \
 *   | openssl enc -base64
 * ```
 *
 * The result looks like `sha256/AbCdEf...=`.
 *
 * ## What to pin
 *
 * Pin **trust anchors** (the root CAs your chain ends in), never the leaf or an
 * intermediate. Managed CAs such as AWS ACM replace both on every renewal: a
 * production fleet that pinned leaf + intermediate lost its server on
 * 2026-11-11 when ACM renewed from a new intermediate with a new key, and no
 * server-side change could reach devices that refused the connection. Roots
 * live until the late 2030s. For ACM, [AMAZON_TRUST_ANCHOR_PINS] is the set.
 *
 * If you do pin something shorter-lived, always ship a **backup pin** for the
 * certificate you plan to rotate *to*: the client accepts any listed pin, so
 * you can rotate the server and then ship a build that drops the old one.
 *
 * ## Usage
 *
 * ```kotlin
 * val pinner = ServerCertificatePinner.create(
 *     host = "mdm.example.com",
 *     pins = ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS.toList(),
 * )
 * OkHttpClient.Builder()
 *     .apply { pinner?.let { certificatePinner(it) } }
 *     .build()
 * ```
 *
 * The `:agent` app reads these values from its `BuildConfig` (populated by
 * gradle properties) — see `AgentCertificatePinner`. A library embedder
 * supplies them however it likes.
 */
object ServerCertificatePinner {

    /**
     * SPKI pins of the trust anchors AWS ACM certificates chain to: Amazon
     * Root CA 1-4 and Starfield Services Root G2 (which cross-signs Amazon
     * Root CA 1 for older trust stores).
     */
    val AMAZON_TRUST_ANCHOR_PINS: Set<String> = setOf(
        "sha256/++MBgDH5WGvL9Bcn5Be30cRcL0f5O+NyoXuWtQdX1aI=", // Amazon Root CA 1
        "sha256/f0KW/FtqTjs108NpYj42SrGvOB2PpxIVM8nWxjPqJGE=", // Amazon Root CA 2
        "sha256/NqvDJlas/GRcYbcWE8S/IceH9cq77kg0jVhZeAPXq8k=", // Amazon Root CA 3
        "sha256/9+ze1cZgR9KO1kZrVDxA4HQ6voHRCSVNz4RdTCx4U8U=", // Amazon Root CA 4
        "sha256/KwccWaCgrnaw6tsrrSO61FgLacNgG2MMLq8GE6+oP5I=", // Starfield Services Root G2
    )

    /** Split a comma-separated pin list, dropping blanks. */
    fun parsePins(raw: String?): List<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * Build a [CertificatePinner] for [host] that accepts any of [pins], or
     * `null` when the host or the pin list is empty (see the primary/backup
     * overload for when `null` is acceptable).
     */
    fun create(host: String?, pins: List<String>): CertificatePinner? {
        val distinct = pins.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return create(host, distinct.firstOrNull(), distinct.drop(1))
    }

    /**
     * Build a [CertificatePinner], or `null` when pinning is not configured.
     *
     * `null` is a legitimate state for a development build against a local
     * server with a self-signed certificate — the HTTP stack then uses the
     * platform trust store. It is **not** a legitimate state for a release
     * build, and it is logged loudly so that it cannot be missed quietly.
     */
    fun create(
        host: String?,
        primaryPin: String?,
        backupPin: String? = null,
    ): CertificatePinner? = create(host, primaryPin, listOfNotNull(backupPin))

    private fun create(
        host: String?,
        primaryPin: String?,
        backupPins: List<String>,
    ): CertificatePinner? {
        val resolvedHost = host?.takeIf { it.isNotBlank() }
        val resolvedPin = primaryPin?.takeIf { it.isNotBlank() }

        if (resolvedHost == null || resolvedPin == null) {
            Log.w(
                TAG,
                "TLS certificate pinning is DISABLED (host=${resolvedHost ?: "unset"}, " +
                    "pin=${if (resolvedPin == null) "unset" else "set"}). " +
                    "Only safe for local development: an unpinned device performing " +
                    "pinned-key enrollment can have its identity captured by a MITM.",
            )
            MdmTelemetryHolder.event(
                "tls_pinning_disabled",
                mapOf(
                    "reason" to if (resolvedHost == null) "no_host" else "no_primary_pin",
                    "host" to (resolvedHost ?: ""),
                ),
            )
            return null
        }

        val resolvedBackups = backupPins.filter { it.isNotBlank() && it != resolvedPin }.distinct()
        val resolvedBackup = resolvedBackups.firstOrNull()

        val builder = CertificatePinner.Builder().add(resolvedHost, resolvedPin)
        resolvedBackups.forEach { builder.add(resolvedHost, it) }

        Log.i(
            TAG,
            "TLS certificate pinning enabled for $resolvedHost " +
                "(${1 + resolvedBackups.size} pins)",
        )
        MdmTelemetryHolder.event(
            "tls_pinning_enabled",
            mapOf(
                "host" to resolvedHost,
                "has_backup_pin" to (resolvedBackup != null),
                "pin_count" to 1 + resolvedBackups.size,
            ),
        )
        return builder.build()
    }

    private const val TAG = "ServerCertPinner"
}
