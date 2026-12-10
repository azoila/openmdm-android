package com.openmdm.agent.kiosk

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [KioskEventBus].
 *
 * Tests event emission and collection for the kiosk event bus that
 * replaces direct enterKioskMode() calls from receivers and services.
 */
class KioskEventBusTest {

    private lateinit var eventBus: KioskEventBus

    @Before
    fun setup() {
        eventBus = KioskEventBus()
    }

    // ============================================
    // AppInstalled Event Tests
    // ============================================

    @Test
    fun `emit AppInstalled event is received by collector`() = runTest {
        eventBus.events.test {
            eventBus.emit(KioskEvent.AppInstalled("com.example.app"))

            val event = awaitItem()
            assertThat(event).isInstanceOf(KioskEvent.AppInstalled::class.java)
            assertThat((event as KioskEvent.AppInstalled).packageName).isEqualTo("com.example.app")
        }
    }

    // ============================================
    // PolicyUpdated Event Tests
    // ============================================

    @Test
    fun `emit PolicyUpdated event is received by collector`() = runTest {
        eventBus.events.test {
            eventBus.emit(KioskEvent.PolicyUpdated(kioskEnabled = true, mainApp = "com.example.kiosk"))

            val event = awaitItem()
            assertThat(event).isInstanceOf(KioskEvent.PolicyUpdated::class.java)
            val policyEvent = event as KioskEvent.PolicyUpdated
            assertThat(policyEvent.kioskEnabled).isTrue()
            assertThat(policyEvent.mainApp).isEqualTo("com.example.kiosk")
        }
    }

    @Test
    fun `emit PolicyUpdated with kiosk disabled`() = runTest {
        eventBus.events.test {
            eventBus.emit(KioskEvent.PolicyUpdated(kioskEnabled = false, mainApp = null))

            val event = awaitItem() as KioskEvent.PolicyUpdated
            assertThat(event.kioskEnabled).isFalse()
            assertThat(event.mainApp).isNull()
        }
    }

    // ============================================
    // Multiple Events Tests
    // ============================================

    @Test
    fun `multiple events are received in order`() = runTest {
        eventBus.events.test {
            eventBus.emit(KioskEvent.AppInstalled("com.app.first"))
            eventBus.emit(KioskEvent.PolicyUpdated(kioskEnabled = true, mainApp = "com.app.second"))

            val first = awaitItem()
            assertThat(first).isInstanceOf(KioskEvent.AppInstalled::class.java)
            assertThat((first as KioskEvent.AppInstalled).packageName).isEqualTo("com.app.first")

            val second = awaitItem()
            assertThat(second).isInstanceOf(KioskEvent.PolicyUpdated::class.java)
            assertThat((second as KioskEvent.PolicyUpdated).mainApp).isEqualTo("com.app.second")
        }
    }

    // ============================================
    // SharedFlow Behavior Tests
    // ============================================

    @Test
    fun `events emitted before collection are not replayed`() = runTest {
        // SharedFlow with replay=0 should not replay old events
        eventBus.emit(KioskEvent.AppInstalled("com.old.event"))

        eventBus.events.test {
            // Should not receive the old event
            expectNoEvents()

            // But should receive new events
            eventBus.emit(KioskEvent.AppInstalled("com.new.event"))
            val event = awaitItem() as KioskEvent.AppInstalled
            assertThat(event.packageName).isEqualTo("com.new.event")
        }
    }
}
