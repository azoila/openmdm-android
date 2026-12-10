package com.openmdm.agent.signals

import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.data.AgentEnvelope
import com.openmdm.agent.data.SignalTicketResponse
import com.openmdm.agent.network.PinningOverride
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import org.junit.Test
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class SignalChannelTest {

    private val ticket = SignalTicket("wss://broker.test/mqtt", "tk", listOf("p/devices/d/signals"), "2026-12-10T16:00:00Z")

    /** Always the low end of the jitter, so delays are exactly half the backoff. */
    private object LowJitter : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextLong(until: Long) = 0L
    }

    private fun TestScope.channel(
        tickets: suspend () -> SignalChannel.TicketResult,
        connect: suspend (SignalTicket, () -> Unit, () -> Unit) -> SignalConnection.End =
            { _, _, _ -> SignalConnection.End.Dropped("gone") },
        onSync: () -> Unit = {},
    ) = SignalChannel(
        tickets = tickets,
        connect = connect,
        onSync = onSync,
        random = LowJitter,
        clock = { currentTime },
        log = {},
    )

    @Test
    fun `a null ticket stops the loop`() = runTest {
        var asked = 0
        val channel = channel(tickets = { asked++; SignalChannel.TicketResult.Off })

        channel.start(backgroundScope)
        runCurrent()

        assertThat(asked).isEqualTo(1)
        assertThat(channel.state.value).isEqualTo(SignalChannel.State.Off)
    }

    @Test
    fun `backs off from 5 s to 60 s while no ticket can be had`() = runTest {
        val askedAt = mutableListOf<Long>()
        val channel = channel(tickets = {
            askedAt += currentTime
            SignalChannel.TicketResult.Unavailable("offline")
        })

        channel.start(backgroundScope)
        advanceTimeBy(200_000)
        channel.stop()

        // Low jitter: half of 5, 10, 20, 40, 60, 60, ... seconds.
        val gaps = askedAt.zipWithNext { a, b -> b - a }
        assertThat(gaps.take(6)).containsExactly(2_500L, 5_000L, 10_000L, 20_000L, 30_000L, 30_000L).inOrder()
    }

    @Test
    fun `fetches a fresh ticket for every attempt and syncs on subscribe and on each signal`() = runTest {
        var tickets = 0
        var syncs = 0
        val channel = channel(
            tickets = { tickets++; SignalChannel.TicketResult.Granted(ticket) },
            connect = { _, onSubscribed, onSignal ->
                onSubscribed()
                onSignal()
                onSignal()
                SignalConnection.End.Dropped("ignition off")
            },
            onSync = { syncs++ },
        )

        channel.start(backgroundScope)
        runCurrent()
        assertThat(syncs).isEqualTo(3)
        advanceTimeBy(2_501)
        channel.stop()

        assertThat(tickets).isEqualTo(2)
    }

    @Test
    fun `resets the backoff only after a session that stayed up`() = runTest {
        val attemptsAt = mutableListOf<Long>()
        var sessions = 0
        val channel = channel(
            tickets = { SignalChannel.TicketResult.Granted(ticket) },
            connect = { _, onSubscribed, _ ->
                attemptsAt += currentTime
                sessions++
                onSubscribed()
                // Sessions 1-3 drop at once; session 4 lasts two minutes.
                if (sessions == 4) delay(120_000)
                SignalConnection.End.Dropped("drop")
            },
        )

        channel.start(backgroundScope)
        advanceTimeBy(2_500 + 5_000 + 10_000 + 120_000 + 2_501)
        channel.stop()

        val gaps = attemptsAt.zipWithNext { a, b -> b - a }
        // Short sessions grow the backoff; the long one brings it back to 5 s.
        assertThat(gaps).containsExactly(2_500L, 5_000L, 10_000L, 120_000L + 2_500L).inOrder()
    }

    @Test
    fun `stop cancels a live session`() = runTest {
        var cancelled = false
        val channel = channel(
            tickets = { SignalChannel.TicketResult.Granted(ticket) },
            connect = { _, onSubscribed, _ ->
                onSubscribed()
                try {
                    delay(Long.MAX_VALUE)
                } finally {
                    cancelled = true
                }
                SignalConnection.End.Dropped("unreachable")
            },
        )

        channel.start(backgroundScope)
        runCurrent()
        assertThat(channel.state.value).isEqualTo(SignalChannel.State.Live)
        channel.stop()
        runCurrent()

        assertThat(cancelled).isTrue()
        assertThat(channel.state.value).isEqualTo(SignalChannel.State.Stopped)
    }

    @Test
    fun `start is idempotent while running`() = runTest {
        var tickets = 0
        val channel = channel(tickets = { tickets++; delay(1_000); SignalChannel.TicketResult.Off })

        channel.start(backgroundScope)
        channel.start(backgroundScope)
        advanceTimeBy(1_001)

        assertThat(tickets).isEqualTo(1)
    }

    /** A session that stays up until cancelled; records when each began. */
    private fun liveForever(attemptsAt: MutableList<Long>, now: () -> Long, cancelled: MutableList<Long>? = null):
        suspend (SignalTicket, () -> Unit, () -> Unit) -> SignalConnection.End = { _, onSubscribed, _ ->
        attemptsAt += now()
        onSubscribed()
        try {
            delay(Long.MAX_VALUE)
        } finally {
            cancelled?.add(now())
        }
        SignalConnection.End.Dropped("unreachable")
    }

    @Test
    fun `a network change ends the live session and reconnects after a short settle`() = runTest {
        val attemptsAt = mutableListOf<Long>()
        val cancelledAt = mutableListOf<Long>()
        val channel = channel(
            tickets = { SignalChannel.TicketResult.Granted(ticket) },
            connect = liveForever(attemptsAt, { currentTime }, cancelledAt),
        )

        channel.start(backgroundScope)
        advanceTimeBy(30_000)
        channel.networkChanged()
        runCurrent()
        assertThat(cancelledAt).containsExactly(30_000L)
        assertThat(channel.state.value).isEqualTo(SignalChannel.State.Waiting)
        advanceTimeBy(1_001) // low jitter: half of 2 x settle
        channel.stop()

        assertThat(attemptsAt).containsExactly(0L, 31_000L).inOrder()
    }

    @Test
    fun `a network change cuts a backoff wait short`() = runTest {
        val askedAt = mutableListOf<Long>()
        val channel = channel(tickets = {
            askedAt += currentTime
            SignalChannel.TicketResult.Unavailable("offline")
        })

        channel.start(backgroundScope)
        advanceTimeBy(8_500) // 1 s into the third wait, which would end at 17.5 s
        channel.networkChanged()
        advanceTimeBy(1_001)
        channel.stop()

        // Low jitter waits 2.5 s, 5 s, 10 s; the change at 8.5 s retries at 9.5 s, not 17.5 s.
        assertThat(askedAt).containsExactly(0L, 2_500L, 7_500L, 9_500L).inOrder()
    }

    @Test
    fun `network changes in quick succession reconnect at most every 10 s`() = runTest {
        val attemptsAt = mutableListOf<Long>()
        val channel = channel(
            tickets = { SignalChannel.TicketResult.Granted(ticket) },
            connect = liveForever(attemptsAt, { currentTime }),
        )

        channel.start(backgroundScope)
        runCurrent()
        repeat(4) {
            channel.networkChanged()
            advanceTimeBy(1_500)
        }
        advanceTimeBy(20_000)
        channel.stop()

        // Kick at 0 s: reconnect after the 1 s settle. Kick at 1.5 s: not before
        // 10 s after the first. Kicks at 3 s and 4.5 s fall in that wait and fold
        // into the attempt at 10 s.
        assertThat(attemptsAt).containsExactly(0L, 1_000L, 10_000L).inOrder()
    }

    @Test
    fun `a network change before start, or after stop, does nothing`() = runTest {
        val attemptsAt = mutableListOf<Long>()
        val channel = channel(
            tickets = { SignalChannel.TicketResult.Granted(ticket) },
            connect = liveForever(attemptsAt, { currentTime }),
        )

        channel.networkChanged()
        channel.start(backgroundScope)
        advanceTimeBy(5_000)
        channel.stop()
        channel.networkChanged()
        advanceTimeBy(5_000)

        assertThat(attemptsAt).containsExactly(0L)
    }
}

class SignalTicketSourceTest {

    private val ticket = SignalTicket("wss://broker.test/mqtt", "tk", listOf("p/devices/d/signals"), "2026-12-10T16:00:00Z")

    private fun ok(ticket: SignalTicket?) = AgentEnvelope(true, "none", SignalTicketResponse(ticket), null)

    @Test
    fun `a granted ticket is used`() {
        assertThat(SignalTicketSource.interpret(200, ok(ticket))).isEqualTo(SignalChannel.TicketResult.Granted(ticket))
    }

    @Test
    fun `a null ticket, an unenroll, or a server without the route stop the channel`() {
        assertThat(SignalTicketSource.interpret(200, ok(null))).isEqualTo(SignalChannel.TicketResult.Off)
        assertThat(SignalTicketSource.interpret(200, AgentEnvelope(false, "unenroll", null, "gone")))
            .isEqualTo(SignalChannel.TicketResult.Off)
        assertThat(SignalTicketSource.interpret(404, null)).isEqualTo(SignalChannel.TicketResult.Off)
    }

    @Test
    fun `reauth, retry and server errors are tried again later`() {
        assertThat(SignalTicketSource.interpret(200, AgentEnvelope(false, "reauth", null, null)))
            .isInstanceOf(SignalChannel.TicketResult.Unavailable::class.java)
        assertThat(SignalTicketSource.interpret(200, AgentEnvelope(false, "retry", null, null)))
            .isInstanceOf(SignalChannel.TicketResult.Unavailable::class.java)
        assertThat(SignalTicketSource.interpret(503, null))
            .isInstanceOf(SignalChannel.TicketResult.Unavailable::class.java)
    }

    @Test
    fun `a ticket the agent cannot use stops the channel`() {
        listOf(
            ticket.copy(url = "https://broker.test/mqtt"),
            ticket.copy(url = "mqtt://broker.test"),
            ticket.copy(token = ""),
            ticket.copy(topics = emptyList()),
        ).forEach { bad ->
            assertThat(SignalTicketSource.interpret(200, ok(bad))).isEqualTo(SignalChannel.TicketResult.Off)
        }
    }
}

class SignalBrokerClientTest {

    private val pins = mapOf("broker.test" to listOf("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))

    private fun override(active: Boolean) = mockk<PinningOverride> { every { isActive() } returns active }

    @Test
    fun `pins only the broker host it has pins for`() {
        val pinned = SignalBrokerClient.create("wss://broker.test/mqtt", pins, override(false))
        val other = SignalBrokerClient.create("wss://elsewhere.test/mqtt", pins, override(false))

        assertThat(pinned.certificatePinner.pins.map { it.pattern }).containsExactly("broker.test")
        assertThat(other.certificatePinner.pins).isEmpty()
    }

    @Test
    fun `an active pinning override drops the broker pins too`() {
        val client = SignalBrokerClient.create("wss://broker.test/mqtt", pins, override(true))

        assertThat(client.certificatePinner.pins).isEmpty()
    }

    @Test
    fun `never times out a quiet socket on reads`() {
        assertThat(SignalBrokerClient.create("wss://broker.test/mqtt", emptyMap(), null).readTimeoutMillis).isEqualTo(0)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoalescerTest {

    @Test
    fun `runs at once, then folds a burst into one trailing run`() = runTest {
        var runs = 0
        val coalescer = SyncCoalescer(backgroundScope, windowMs = 2_000, clock = { currentTime }) { runs++ }

        coalescer.request()
        assertThat(runs).isEqualTo(1)
        repeat(5) { coalescer.request() }
        assertThat(runs).isEqualTo(1)
        advanceTimeBy(2_001)
        assertThat(runs).isEqualTo(2)

        advanceTimeBy(5_000)
        coalescer.request()
        assertThat(runs).isEqualTo(3)
    }
}

class DefaultNetworkTrackerTest {

    @Test
    fun `the first network is the starting point, a different one is a change`() {
        var changes = 0
        val tracker = DefaultNetworkTracker { changes++ }

        tracker.available("100")
        tracker.addresses("100", setOf("10.0.0.5/24"))
        tracker.available("100")
        assertThat(changes).isEqualTo(0)

        tracker.available("101")
        assertThat(changes).isEqualTo(1)
    }

    @Test
    fun `new addresses on the same network are a change, the first report is not`() {
        var changes = 0
        val tracker = DefaultNetworkTracker { changes++ }

        tracker.available("100")
        tracker.addresses("100", setOf("10.0.0.5/24"))
        tracker.addresses("100", setOf("10.0.0.5/24"))
        tracker.addresses("99", setOf("192.168.1.2/24")) // not the default network
        assertThat(changes).isEqualTo(0)

        tracker.addresses("100", setOf("10.0.0.9/24"))
        assertThat(changes).isEqualTo(1)
    }

    @Test
    fun `after a reset the next network is a starting point again`() {
        var changes = 0
        val tracker = DefaultNetworkTracker { changes++ }

        tracker.available("100")
        tracker.reset()
        tracker.available("101")

        assertThat(changes).isEqualTo(0)
    }
}
