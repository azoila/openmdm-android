package com.openmdm.agent.network

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PinningOverrideTest {

    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_800_000_000_000L // 2027-01-15

    private lateinit var prefs: SharedPreferences
    private lateinit var keys: KeyPair
    private var now = t0

    private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun override(publicKey: String = keys.public.encoded.toByteString().base64()) =
        PinningOverride(prefs, publicKey) { now }

    private fun order(
        action: String = PinningOverride.ACTION_DISABLE,
        issuedAt: Long = t0,
        until: Long = t0 + 7 * day,
        devices: String = "null",
        version: Int = 1,
    ) = """{"v":$version,"action":"$action","issuedAt":$issuedAt,"until":$until,"devices":$devices}"""

    private fun signed(json: String, signer: KeyPair = keys): Pair<String, String> {
        val bytes = json.toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(signer.private)
            update(bytes)
            sign()
        }
        return bytes.toByteString().base64() to sig.toByteString().base64()
    }

    private fun PinningOverride.apply(json: String, deviceId: String? = "dev-1", signer: KeyPair = keys) =
        signed(json, signer).let { (o, s) -> apply(o, s, deviceId) }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prefs = context.getSharedPreferences("pinning_override_test", Context.MODE_PRIVATE)
        keys = newKeyPair()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun `valid disable order relaxes pinning until the window ends`() {
        val override = override()
        assertThat(override.isActive()).isFalse()

        val outcome = override.apply(order())

        assertThat(outcome).isEqualTo(PinningOverride.Outcome.Disabled(t0 + 7 * day))
        assertThat(override.isActive()).isTrue()
        now = t0 + 7 * day
        assertThat(override.isActive()).isFalse()
    }

    @Test
    fun `order signed by another key is rejected`() {
        val override = override()

        val outcome = override.apply(order(), signer = newKeyPair())

        assertThat(outcome).isInstanceOf(PinningOverride.Outcome.Rejected::class.java)
        assertThat(override.isActive()).isFalse()
    }

    @Test
    fun `tampered order is rejected`() {
        val override = override()
        val (_, sig) = signed(order(until = t0 + day))
        val forged = order(until = t0 + 14 * day).toByteArray().toByteString().base64()

        assertThat(override.apply(forged, sig, "dev-1"))
            .isEqualTo(PinningOverride.Outcome.Rejected("bad signature"))
    }

    @Test
    fun `build without public key ignores orders`() {
        val override = override(publicKey = "")

        assertThat(override.apply(order()))
            .isEqualTo(PinningOverride.Outcome.Rejected("override disabled in this build"))
    }

    @Test
    fun `window longer than 14 days is rejected`() {
        assertThat(override().apply(order(until = t0 + 15 * day)))
            .isInstanceOf(PinningOverride.Outcome.Rejected::class.java)
    }

    @Test
    fun `order targeting other devices is ignored`() {
        val override = override()

        assertThat(override.apply(order(devices = """["dev-2"]"""), deviceId = "dev-1"))
            .isEqualTo(PinningOverride.Outcome.Rejected("not for this device"))
        assertThat(override.apply(order(devices = """["dev-1"]"""), deviceId = "dev-1"))
            .isInstanceOf(PinningOverride.Outcome.Disabled::class.java)
    }

    @Test
    fun `older or replayed order cannot undo a newer one`() {
        val override = override()
        val disable = signed(order(issuedAt = t0))
        override.apply(disable.first, disable.second, "dev-1")
        override.apply(order(action = PinningOverride.ACTION_RESTORE, issuedAt = t0 + 1000))
        assertThat(override.isActive()).isFalse()

        val replay = override.apply(disable.first, disable.second, "dev-1")

        assertThat(replay).isEqualTo(PinningOverride.Outcome.Rejected("stale order"))
        assertThat(override.isActive()).isFalse()
    }

    @Test
    fun `restore order brings pinning back early`() {
        val override = override()
        override.apply(order())

        val outcome = override.apply(order(action = PinningOverride.ACTION_RESTORE, issuedAt = t0 + day))

        assertThat(outcome).isEqualTo(PinningOverride.Outcome.Restored)
        assertThat(override.isActive()).isFalse()
    }

    @Test
    fun `clock reset to 2011 keeps the agent pinned`() {
        val override = override()
        override.apply(order())

        now = 1_293_840_000_000L // 2011-01-01, kiosk board boot clock

        assertThat(override.isActive()).isFalse()
    }

    @Test
    fun `unknown version is rejected`() {
        assertThat(override().apply(order(version = 2)))
            .isEqualTo(PinningOverride.Outcome.Rejected("unsupported version 2"))
    }
}
