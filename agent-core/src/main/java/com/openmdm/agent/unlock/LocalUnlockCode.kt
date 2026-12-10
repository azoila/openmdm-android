package com.openmdm.agent.unlock

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Challenge/code math for the on-site unlock. Mirrors the server's
 * `apps/server/src/lib/local-unlock.ts`; both test suites check the same
 * fixed vector, so a change on one side breaks the other.
 *
 * The screen shows a random challenge, the portal answers with
 * HMAC-SHA256(deviceKey, "unlock:" + challenge) truncated to 8 digits
 * (RFC 4226 dynamic truncation). Challenge/response rather than TOTP: these
 * screens boot with the clock in 2011.
 */
object LocalUnlockCode {

    /** No 0/1/I/O: they get confused when read aloud over the phone. */
    const val CHALLENGE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    const val CHALLENGE_LENGTH = 8
    const val CODE_DIGITS = 8

    private const val CODE_LABEL = "unlock:"

    fun newChallenge(random: SecureRandom = SecureRandom()): String =
        buildString {
            repeat(CHALLENGE_LENGTH) {
                append(CHALLENGE_ALPHABET[random.nextInt(CHALLENGE_ALPHABET.length)])
            }
        }

    /** "ABCD2345" → "ABCD-2345", the way the screen shows it. */
    fun formatChallenge(challenge: String): String =
        challenge.substring(0, 4) + "-" + challenge.substring(4)

    fun code(key: ByteArray, challenge: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val h = mac.doFinal((CODE_LABEL + challenge).toByteArray(Charsets.UTF_8))
        val offset = h[h.size - 1].toInt() and 0x0f
        val bin = ((h[offset].toInt() and 0x7f) shl 24) or
            ((h[offset + 1].toInt() and 0xff) shl 16) or
            ((h[offset + 2].toInt() and 0xff) shl 8) or
            (h[offset + 3].toInt() and 0xff)
        var mod = 1
        repeat(CODE_DIGITS) { mod *= 10 }
        return (bin % mod).toString().padStart(CODE_DIGITS, '0')
    }

    /** Constant-time comparison; ignores spaces the technician may type. */
    fun verify(key: ByteArray, challenge: String, typed: String): Boolean {
        val digits = typed.filter { it.isDigit() }
        if (digits.length != CODE_DIGITS) return false
        return MessageDigest.isEqual(
            code(key, challenge).toByteArray(Charsets.US_ASCII),
            digits.toByteArray(Charsets.US_ASCII)
        )
    }

    /** Same id the server derives: first 12 hex chars of SHA-256(key). */
    fun keyId(key: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(key)
            .joinToString("") { "%02x".format(it) }
            .substring(0, 12)
}
