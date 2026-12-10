package com.openmdm.agent

/**
 * What a host app tells the agent about its deployment. Install it with
 * [OpenMdmAgent.install] (or [OpenMdmAgentApplication.agentConfig]).
 *
 * @property serverUrl Default MDM server, e.g. `https://mdm.example.com/mdm`.
 *   A server URL delivered by managed provisioning (QR, NFC, zero-touch)
 *   takes precedence.
 * @property deviceSecret Shared secret for the HMAC enrollment fallback. A
 *   secret delivered by provisioning takes precedence. Must not be empty if
 *   the HMAC path can be reached.
 * @property serverHost Host to pin TLS for. Pinning is off when this or
 *   [serverPins] is empty.
 * @property serverPins `sha256/...` SPKI pins. Pin trust anchors (roots),
 *   never a leaf or an intermediate; for AWS ACM see
 *   `ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS`.
 * @property pinOverridePublicKey Base64 X.509 SPKI (ECDSA P-256) that verifies
 *   signed pinning-override orders sent by FCM. Empty disables the override.
 * @property kioskAppPackages The app(s) the device exists to run, first
 *   installed wins (e.g. a production package and its staging variant). The
 *   launcher waits for it, opens it, and unenroll removes it. Empty means a
 *   plain launcher.
 * @property deviceCodeInMethod Send manual enrollments as
 *   `device_code:<code>` instead of `manual`, for servers that look devices
 *   up by pairing code.
 * @property httpLogging Log HTTP bodies to logcat. Development only.
 */
data class AgentConfig(
    val serverUrl: String,
    val deviceSecret: String = "",
    val serverHost: String = "",
    val serverPins: List<String> = emptyList(),
    val pinOverridePublicKey: String = "",
    val kioskAppPackages: List<String> = emptyList(),
    val deviceCodeInMethod: Boolean = false,
    val httpLogging: Boolean = false,
) {
    companion object {
        /**
         * Used until a host installs its own: an emulator-local server, no
         * pinning, no kiosk app.
         */
        val DEVELOPMENT = AgentConfig(
            serverUrl = "http://10.0.2.2:3000/mdm",
            deviceSecret = "change-me-in-production",
        )
    }
}
