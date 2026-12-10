package com.openmdm.agent.unlock

import android.app.Application
import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.LocalUnlockKeyResponse
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.kiosk.KioskEventBus
import com.openmdm.agent.ui.launcher.LauncherActivity
import com.openmdm.agent.unlock.LocalUnlockManager.SubmitResult
import com.openmdm.agent.util.DeviceOwnerManager
import com.openmdm.library.device.KioskManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Response
import java.util.Base64
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalUnlockManagerTest {

    private val keyB64 = "uUZV1ThZLB++fHXYIB3fo5pSLhPvYN+kgqvElMzY8ow="
    private val key = Base64.getDecoder().decode(keyB64)

    private lateinit var context: Context
    private lateinit var deviceOwnerManager: DeviceOwnerManager
    private lateinit var kioskManager: KioskManager
    private lateinit var mdmApi: MDMApi
    private lateinit var kioskEventBus: KioskEventBus
    private lateinit var store: LocalUnlockStore
    private lateinit var manager: LocalUnlockManager

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        kioskManager = mockk(relaxed = true)
        every { kioskManager.exitKioskMode() } returns Result.success(Unit)
        deviceOwnerManager = mockk(relaxed = true)
        every { deviceOwnerManager.getKioskManager() } returns kioskManager
        every { deviceOwnerManager.isAdbEnabled() } returns false
        every { deviceOwnerManager.setAdbGlobalSetting(any()) } returns Result.success(Unit)
        mdmApi = mockk()
        kioskEventBus = KioskEventBus().apply { setKioskActive(true) }
        store = LocalUnlockStore(context.getSharedPreferences("local_unlock_test", Context.MODE_PRIVATE))
        manager = newManager()
    }

    @After
    fun tearDown() {
        manager.end("test_cleanup", relock = false)
        context.getSharedPreferences("local_unlock_test", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun newManager() = LocalUnlockManager(context, deviceOwnerManager, kioskEventBus, mdmApi)
        .also { it.storeFactory = { store } }

    private fun provision() {
        manager.onHeartbeatKey(LocalUnlockKeyResponse(LocalUnlockCode.keyId(key), keyB64))
    }

    private fun correctCode() = LocalUnlockCode.code(key, manager.currentChallenge())

    @Test
    fun `stores the key from the heartbeat and reports its id`() {
        assertThat(manager.keyIdForHeartbeat()).isEqualTo("none")
        provision()
        assertThat(manager.keyIdForHeartbeat()).isEqualTo("6e5305ceba14")
        assertThat(manager.isProvisioned()).isTrue()
    }

    @Test
    fun `rejects a key whose id doesn't match`() {
        manager.onHeartbeatKey(LocalUnlockKeyResponse("000000000000", keyB64))
        assertThat(manager.isProvisioned()).isFalse()
    }

    @Test
    fun `no key, no unlock`() {
        assertThat(manager.submitCode("12345678")).isEqualTo(SubmitResult.NotProvisioned)
        verify(exactly = 0) { kioskManager.exitKioskMode() }
    }

    @Test
    fun `the right code leaves kiosk without persisting maintenance mode`() {
        provision()
        assertThat(manager.submitCode(correctCode())).isEqualTo(SubmitResult.Unlocked)

        assertThat(LocalUnlockSessionState.isActive).isTrue()
        assertThat(manager.session.value).isNotNull()
        assertThat(kioskEventBus.isKioskActive.value).isFalse()
        verify { kioskManager.exitKioskMode() }
        assertThat(store.session()).isNotNull()
        assertThat(store.pendingEvents().map { it.type }).containsExactly("local_unlock_started")
    }

    @Test
    fun `a used code doesn't work twice - the challenge changes`() {
        provision()
        val first = manager.currentChallenge()
        manager.submitCode(LocalUnlockCode.code(key, first))
        manager.end(LocalUnlockManager.REASON_MANUAL, relock = false)
        assertThat(manager.currentChallenge()).isNotEqualTo(first)
        assertThat(manager.submitCode(LocalUnlockCode.code(key, first))).isInstanceOf(SubmitResult.Wrong::class.java)
    }

    @Test
    fun `wrong codes count down and lock out, and the lockout is reported`() {
        provision()
        val results = (1..5).map { manager.submitCode("00000000") }
        assertThat(results.take(4)).isEqualTo((4 downTo 1).map { SubmitResult.Wrong(it) })
        assertThat(results.last()).isInstanceOf(SubmitResult.LockedOut::class.java)
        // Even the right code is refused while locked out.
        assertThat(manager.submitCode(correctCode())).isInstanceOf(SubmitResult.LockedOut::class.java)
        assertThat(store.pendingEvents().map { it.type }).containsExactly("local_unlock_locked_out")
    }

    @Test
    fun `the throttle survives an agent restart`() {
        provision()
        repeat(3) { manager.submitCode("00000000") }
        val restarted = newManager()
        assertThat(restarted.submitCode("00000000")).isEqualTo(SubmitResult.Wrong(1))
    }

    @Test
    fun `a lockout that ran out is not restarted by the next reboot`() {
        provision()
        repeat(5) { manager.submitCode("00000000") }
        assertThat(store.limiterState().lockedUntil).isGreaterThan(0L)
        // Nobody opens the unlock screen again; the lockout runs out on its own.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(UnlockAttemptLimiter.BASE_LOCKOUT_MS))
        assertThat(store.limiterState().lockedUntil).isEqualTo(0L)

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, store.limiterBoot() + 1)
        assertThat(newManager().submitCode("00000000")).isEqualTo(SubmitResult.Wrong(4))
    }

    @Test
    fun `a reboot during a lockout still restarts it`() {
        provision()
        repeat(5) { manager.submitCode("00000000") }
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, store.limiterBoot() + 1)
        assertThat(newManager().submitCode(correctCode())).isEqualTo(SubmitResult.LockedOut(UnlockAttemptLimiter.BASE_LOCKOUT_MS))
    }

    @Test
    fun `ending puts ADB back, reports and re-enters kiosk`() {
        provision()
        manager.submitCode(correctCode())
        manager.setAdbEnabled(true)
        verify { deviceOwnerManager.setAdbGlobalSetting(true) }

        manager.end(LocalUnlockManager.REASON_MANUAL)

        verify { deviceOwnerManager.setAdbGlobalSetting(false) }
        assertThat(LocalUnlockSessionState.isActive).isFalse()
        assertThat(store.session()).isNull()
        val ended = store.pendingEvents().last()
        assertThat(ended.type).isEqualTo("local_unlock_ended")
        assertThat(ended.payload["reason"]).isEqualTo("manual")
        assertThat(ended.payload["adbEnabled"]).isEqualTo(true)
        val started = shadowOf(context as Application).nextStartedActivity
        assertThat(started.component?.className).isEqualTo(LauncherActivity::class.java.name)
    }

    @Test
    fun `ADB that was already on stays on`() {
        every { deviceOwnerManager.isAdbEnabled() } returns true
        provision()
        manager.submitCode(correctCode())
        manager.setAdbEnabled(false)
        manager.end(LocalUnlockManager.REASON_MANUAL, relock = false)
        verify { deviceOwnerManager.setAdbGlobalSetting(true) }
    }

    @Test
    fun `untouched ADB is never written`() {
        provision()
        manager.submitCode(correctCode())
        manager.end(LocalUnlockManager.REASON_TIMEOUT, relock = false)
        verify(exactly = 0) { deviceOwnerManager.setAdbGlobalSetting(any()) }
    }

    @Test
    fun `a session left open by a reboot is closed and ADB restored`() {
        provision()
        manager.submitCode(correctCode())
        manager.setAdbEnabled(true)

        // Reboot: new process, the in-memory session is gone.
        LocalUnlockSessionState.set(false)
        val afterReboot = newManager()
        afterReboot.recoverAfterRestart()

        verify { deviceOwnerManager.setAdbGlobalSetting(false) }
        assertThat(store.session()).isNull()
        assertThat(store.pendingEvents().last().payload["reason"]).isEqualTo("restart")
        // Idempotent.
        afterReboot.recoverAfterRestart()
        assertThat(store.pendingEvents().count { it.type == "local_unlock_ended" }).isEqualTo(1)
    }

    @Test
    fun `flushes queued events in order and keeps what failed`() = runTest {
        provision()
        manager.submitCode(correctCode())
        manager.end(LocalUnlockManager.REASON_MANUAL, relock = false)
        assertThat(store.pendingEvents()).hasSize(2)

        coEvery { mdmApi.reportEvent(any(), match { it.type == "local_unlock_started" }) } returns Response.success(Unit)
        coEvery { mdmApi.reportEvent(any(), match { it.type == "local_unlock_ended" }) } throws java.io.IOException("offline")
        manager.flushPendingEvents("tok")
        assertThat(store.pendingEvents().map { it.type }).containsExactly("local_unlock_ended")

        coEvery { mdmApi.reportEvent(any(), any()) } returns Response.success(Unit)
        manager.flushPendingEvents("tok")
        assertThat(store.pendingEvents()).isEmpty()
        coVerify { mdmApi.reportEvent("Bearer tok", any()) }
    }
}
