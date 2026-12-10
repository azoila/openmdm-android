package com.openmdm.agent.network

import com.openmdm.agent.BuildConfig
import com.openmdm.agent.telemetry.AgentTelemetryHolder
import okhttp3.CertificatePinner

/**
 * TLS certificate pinning for the openmdm server connection.
 *
 * ## Why this matters for Phase 2b
 *
 * Phase 2b device-pinned-key enrollment is **not secure without
 * TLS pinning**. On first enrollment the agent generates a
 * keypair and submits its public key over HTTPS — the server
 * pins that public key on the device row. If an attacker can
 * MITM the first-enroll connection with their own TLS certificate,
 * they receive the device's public key and can pin themselves
 * against the attacker's server instead of the real one. After
 * that, the attacker owns the device's identity forever.
 *
 * The Phase 2a HMAC path survives a first-enroll MITM because
 * the HMAC secret is shared and the attacker can't forge it, but
 * the pinned-key path does not have that backstop. **TLS pinning
 * must land in the same release that turns on the pinned-key
 * enrollment flow**, otherwise the feature is a net security
 * regression.
 *
 * ## How to obtain the pin
 *
 * The pin is the base64-encoded SHA-256 hash of the server's
 * Subject Public Key Info (SPKI). Generate it with OpenSSL:
 *
 * ```bash
 * openssl s_client -servername mdm.example.com \
 *     -connect mdm.example.com:443 </dev/null 2>/dev/null \
 *   | openssl x509 -pubkey -noout \
 *   | openssl pkey -pubin -outform der \
 *   | openssl dgst -sha256 -binary \
 *   | openssl enc -base64
 * ```
 *
 * The result looks like `sha256/AbCdEfGhIjKlMnOpQrStUvWxYz...=`.
 *
 * ## How to supply the pin to the build
 *
 * Pass a gradle property at build time:
 *
 * ```bash
 * ./gradlew :agent:assembleRelease \
 *     -PopenmdmServerPin="sha256/AbCdEfGhIjKlMnOp...=" \
 *     -PopenmdmServerHost="mdm.example.com"
 * ```
 *
 * The gradle build pushes both into `BuildConfig.MDM_SERVER_PIN`
 * and `BuildConfig.MDM_SERVER_HOST`. When either is empty, pinning
 * is **disabled** and the agent uses the system trust store — the
 * scaffolding is wired but the feature is off until a real pin is
 * provided. That's the only way a freshly-cloned dev build can
 * hit a local openmdm without certificate errors.
 *
 * ## Rotation
 *
 * Pin trust anchors (roots), never a leaf or an intermediate: then
 * certificate renewals need no APK. For servers behind AWS ACM,
 * [AMAZON_TRUST_ANCHOR_PINS] is a ready-made set. If pinning still locks
 * the fleet out, [PinningOverride] lets a signed FCM order fall back to
 * the system trust store for a bounded time. If you pin anything else:
 *
 * You will eventually rotate the server certificate, and the old
 * pin will become invalid. Two options:
 *
 * 1. **Ship a backup pin alongside the primary**, pointing at the
 *    *next* certificate you plan to rotate to. The agent trusts
 *    either. Rotate the server, then ship the next APK that drops
 *    the old pin. This is the standard operational pattern.
 * 2. **Ship an emergency unpinned build** if you forgot to ship
 *    the backup pin and the cert has already expired. This is the
 *    "we're in trouble, buy us time" path.
 *
 * Backup pins are configured via `openmdmServerPinBackup` in the
 * same way as the primary — set the gradle property, rebuild, ship.
 *
 * ## Wildcard hostnames
 *
 * OkHttp's `CertificatePinner.Builder.add()` accepts a wildcard
 * like `*.mdm.example.com`. The pin still applies only to leaf
 * certificates whose SPKI matches the configured hash, but the
 * wildcard lets you use the same pin for staging + prod
 * subdomains. Supply a bare host like `mdm.example.com` to pin
 * exactly that one hostname.
 */
object ServerCertificatePinner {

    /**
     * SPKI pins of the Amazon trust anchors that ACM certificates chain
     * to: Amazon Root CA 1-4 and Starfield Services Root G2 (which
     * cross-signs Amazon Root CA 1 for older trust stores). Roots last
     * until 2037-2040, so ACM renewals never change them.
     *
     * Why roots: a production fleet that pinned the leaf plus the
     * "Amazon RSA 2048 M01" intermediate lost its server on 2026-11-11,
     * when ACM renewed from a new intermediate (S20) with a new key.
     * Use as `-PopenmdmServerPins=` with the roots your chain ends in.
     */
    val AMAZON_TRUST_ANCHOR_PINS: Set<String> = setOf(
        "sha256/++MBgDH5WGvL9Bcn5Be30cRcL0f5O+NyoXuWtQdX1aI=", // Amazon Root CA 1
        "sha256/f0KW/FtqTjs108NpYj42SrGvOB2PpxIVM8nWxjPqJGE=", // Amazon Root CA 2
        "sha256/NqvDJlas/GRcYbcWE8S/IceH9cq77kg0jVhZeAPXq8k=", // Amazon Root CA 3
        "sha256/9+ze1cZgR9KO1kZrVDxA4HQ6voHRCSVNz4RdTCx4U8U=", // Amazon Root CA 4
        "sha256/KwccWaCgrnaw6tsrrSO61FgLacNgG2MMLq8GE6+oP5I=", // Starfield Services Root G2
    )

    /** Splits the comma-separated `MDM_SERVER_PINS` build field. */
    fun parsePins(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Pins configured for this build (empty on dev builds). */
    fun configuredPins(): List<String> = parsePins(buildConfigString("MDM_SERVER_PINS"))

    /** Host the pins apply to (empty on dev builds). */
    fun configuredHost(): String = buildConfigString("MDM_SERVER_HOST")

    /**
     * Build an [okhttp3.CertificatePinner] from `BuildConfig` if
     * the host and at least one pin are configured, or return
     * `null` if pinning is disabled for this build. Returning null
     * is a legitimate state for dev builds against local servers
     * with self-signed certs — the rest of the HTTP stack uses
     * the platform trust store.
     */
    fun fromBuildConfig(): CertificatePinner? {
        val host = configuredHost().takeIf { it.isNotBlank() }
            ?: run {
                // Not an error — just not configured for this build.
                // Dev builds against local dev servers skip pinning.
                return null
            }
        val pins = configuredPins()
        if (pins.isEmpty()) {
            AgentTelemetryHolder.event(
                "tls_pinning_disabled",
                mapOf(
                    "reason" to "no_pins",
                    "host" to host,
                ),
            )
            return null
        }

        val builder = CertificatePinner.Builder()
        pins.forEach { builder.add(host, it) }

        AgentTelemetryHolder.event(
            "tls_pinning_enabled",
            mapOf(
                "host" to host,
                "pin_count" to pins.size,
            ),
        )
        return builder.build()
    }

    /**
     * Read a string field off `BuildConfig` reflectively so this
     * file compiles even if the `build.gradle.kts` has not yet
     * been updated to generate the `MDM_SERVER_PIN` /
     * `MDM_SERVER_HOST` / `MDM_SERVER_PIN_BACKUP` build-time
     * fields. Missing fields → empty string → no pin → scaffolding
     * sits idle.
     *
     * Once the gradle changes land, this can be simplified to
     * direct `BuildConfig.MDM_SERVER_PIN` accesses. Reflection is
     * cheap here — it runs once at app boot when the OkHttpClient
     * is constructed.
     */
    private fun buildConfigString(fieldName: String): String {
        return try {
            val clazz = BuildConfig::class.java
            val field = clazz.getDeclaredField(fieldName)
            field.isAccessible = true
            field.get(null) as? String ?: ""
        } catch (t: NoSuchFieldException) {
            ""
        } catch (t: Throwable) {
            AgentTelemetryHolder.nonFatal(
                t,
                context = "tls_pinning_buildconfig_read",
                extras = mapOf("field" to fieldName),
            )
            ""
        }
    }
}
