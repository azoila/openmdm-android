package com.openmdm.agent.network

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okio.ByteString.Companion.decodeBase64
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Remote kill switch for TLS pinning.
 *
 * Pinning is checked inside the agent, so when it locks the fleet out
 * (2026-11-11, a production fleet: ACM renewed the server certificate from a
 * new intermediate and every agent that pinned the old one lost the server) nothing on the server can fix it.
 * FCM still reaches the device, because the push comes from Google, not
 * from our host. So the server sends a signed order by FCM:
 *
 * ```
 * data = { type: "pinning_override", order: base64(json), sig: base64(DER ECDSA) }
 * json = { v: 1, action: "disable_pinning" | "restore_pinning",
 *          issuedAt: epochMs, until: epochMs, devices: [mdmDeviceId] | null }
 * ```
 *
 * `disable_pinning` makes the agent use the system trust store (NOT
 * trust-all: the server still needs a publicly trusted certificate)
 * until `until`, at most [MAX_WINDOW_MS] after `issuedAt`. Pinning comes
 * back by itself when the window ends, or earlier with `restore_pinning`.
 *
 * The order is signed with an ECDSA P-256 key. Only the public half ships
 * in the APK (`BuildConfig.PIN_OVERRIDE_PUBLIC_KEY`). `issuedAt` must
 * increase, so an old order can't be replayed after a newer one.
 *
 * Clock: boards without an RTC battery boot at 2011-01-01 until network time sync. The
 * override counts as active only while `now` is inside
 * [issuedAt - CLOCK_SLACK_MS, until), so a wrong clock keeps the agent
 * pinned rather than unpinned.
 */
class PinningOverride(
    private val prefs: SharedPreferences?,
    publicKeyBase64: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        const val PUSH_TYPE = "pinning_override"
        const val ACTION_DISABLE = "disable_pinning"
        const val ACTION_RESTORE = "restore_pinning"
        const val MAX_WINDOW_MS = 14L * 24 * 60 * 60 * 1000 // 14 dias
        const val CLOCK_SLACK_MS = 24L * 60 * 60 * 1000 // 1 dia

        private const val KEY_LAST_ISSUED_AT = "last_issued_at"
        private const val KEY_UNTIL = "until"
    }

    data class Order(
        @SerializedName("v") val version: Int = 0,
        @SerializedName("action") val action: String? = null,
        @SerializedName("issuedAt") val issuedAt: Long = 0,
        @SerializedName("until") val until: Long = 0,
        @SerializedName("devices") val devices: List<String>? = null,
    )

    sealed class Outcome {
        data class Disabled(val until: Long) : Outcome()
        object Restored : Outcome()
        data class Rejected(val reason: String) : Outcome()
    }

    private val publicKey = publicKeyBase64.trim().takeIf { it.isNotEmpty() }?.let { encoded ->
        try {
            val der = encoded.decodeBase64()?.toByteArray() ?: return@let null
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        } catch (e: Exception) {
            null
        }
    }

    /** True while a verified `disable_pinning` window covers the device clock. */
    fun isActive(): Boolean {
        val store = prefs ?: return false
        val until = store.getLong(KEY_UNTIL, 0L)
        if (until <= 0L) return false
        val issuedAt = store.getLong(KEY_LAST_ISSUED_AT, 0L)
        val now = clock()
        return now >= issuedAt - CLOCK_SLACK_MS && now < until
    }

    /** End of the current window, or null when pinning is in force. */
    fun activeUntil(): Long? = if (isActive()) prefs?.getLong(KEY_UNTIL, 0L) else null

    /**
     * Verifies [orderBase64] against [signatureBase64] and applies it.
     * [deviceId] is this device's MDM id, used when the order targets
     * specific devices.
     */
    fun apply(orderBase64: String?, signatureBase64: String?, deviceId: String?): Outcome {
        val store = prefs ?: return Outcome.Rejected("no storage")
        val key = publicKey ?: return Outcome.Rejected("override disabled in this build")
        val orderBytes = orderBase64?.decodeBase64()?.toByteArray()
            ?: return Outcome.Rejected("order is not base64")
        val signature = signatureBase64?.decodeBase64()?.toByteArray()
            ?: return Outcome.Rejected("signature is not base64")

        val valid = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(orderBytes)
                verify(signature)
            }
        } catch (e: Exception) {
            false
        }
        if (!valid) return Outcome.Rejected("bad signature")

        val order = try {
            Gson().fromJson(String(orderBytes, Charsets.UTF_8), Order::class.java)
        } catch (e: Exception) {
            null
        } ?: return Outcome.Rejected("order is not json")

        if (order.version != 1) return Outcome.Rejected("unsupported version ${order.version}")
        val targets = order.devices.orEmpty()
        if (targets.isNotEmpty() && (deviceId == null || deviceId !in targets)) {
            return Outcome.Rejected("not for this device")
        }
        if (order.issuedAt <= store.getLong(KEY_LAST_ISSUED_AT, 0L)) {
            return Outcome.Rejected("stale order")
        }

        return when (order.action) {
            ACTION_DISABLE -> {
                if (order.until <= order.issuedAt || order.until - order.issuedAt > MAX_WINDOW_MS) {
                    Outcome.Rejected("window must be 0 < until - issuedAt <= 14 days")
                } else {
                    store.edit()
                        .putLong(KEY_LAST_ISSUED_AT, order.issuedAt)
                        .putLong(KEY_UNTIL, order.until)
                        .commit()
                    Outcome.Disabled(order.until)
                }
            }
            ACTION_RESTORE -> {
                store.edit()
                    .putLong(KEY_LAST_ISSUED_AT, order.issuedAt)
                    .putLong(KEY_UNTIL, 0L)
                    .commit()
                Outcome.Restored
            }
            else -> Outcome.Rejected("unknown action ${order.action}")
        }
    }
}
