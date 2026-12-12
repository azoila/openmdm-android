package com.openmdm.agent.policy

import java.security.MessageDigest

/**
 * Identity of a policy as the server sent it: its version plus its settings.
 *
 * The agent applies a policy when this differs from the fingerprint of the
 * last policy it applied successfully. Settings are part of it because a
 * server can change them without bumping the version; key order is not,
 * because JSON objects are unordered and servers reorder them freely. A key
 * whose value is null counts as absent: Gson drops such keys when the worker
 * hands the policy to the service, and both must agree.
 */
object PolicyFingerprint {

    fun of(version: String?, settings: Map<String, Any?>): String {
        val canonical = buildString {
            append(version ?: "")
            append('\n')
            appendCanonical(settings)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Whether a policy with [incoming] fingerprint still has to be applied. */
    fun needsApply(incoming: String, lastApplied: String?): Boolean = incoming != lastApplied

    private fun StringBuilder.appendCanonical(value: Any?) {
        when (value) {
            null -> append("null")
            is Map<*, *> -> {
                append('{')
                value.entries
                    .filter { it.value != null }
                    .sortedBy { it.key.toString() }
                    .forEachIndexed { i, (k, v) ->
                        if (i > 0) append(',')
                        appendString(k.toString())
                        append(':')
                        appendCanonical(v)
                    }
                append('}')
            }
            is Iterable<*> -> {
                append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) append(',')
                    appendCanonical(v)
                }
                append(']')
            }
            is Array<*> -> appendCanonical(value.asList())
            is Number -> appendNumber(value)
            is Boolean -> append(value.toString())
            else -> appendString(value.toString())
        }
    }

    /**
     * Gson reads every JSON number into a Map as a Double, so 60 arrives as
     * 60.0. Integral values print without the fraction so the same policy
     * fingerprints the same whichever way it was parsed.
     */
    private fun StringBuilder.appendNumber(n: Number) {
        val d = n.toDouble()
        if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) < 1e15) {
            append(d.toLong())
        } else {
            append(d.toString())
        }
    }

    private fun StringBuilder.appendString(s: String) {
        append('"')
        s.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                else -> append(c)
            }
        }
        append('"')
    }
}
