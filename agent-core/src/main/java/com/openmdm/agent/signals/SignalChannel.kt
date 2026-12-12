package com.openmdm.agent.signals

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.random.Random

/**
 * Keeps the device subscribed to its signal topic and turns every signal
 * into a sync.
 *
 * Each attempt fetches a fresh ticket, so a ticket is never reused past its
 * expiry and a device the server stopped granting stops trying. Between
 * attempts it backs off from [minBackoffMs] to [maxBackoffMs] with jitter: a
 * fleet that loses its broker, or powers on together, must not reconnect in
 * step. The backoff resets only after a session that stayed up for
 * [stableAfterMs], so a broker that accepts and drops at once is not
 * hammered.
 *
 * A network change ([networkChanged]) ends the session or the wait at once
 * and reconnects after [settleMs]: after a cell handover the old socket
 * usually dies silently and would otherwise only be noticed at the next
 * keepalive. Reconnects caused this way are at least [minKickIntervalMs]
 * apart, so a flapping network does not reconnect in a loop.
 *
 * Losing the connection is normal (ignition off, ticket expiry, cell
 * handover). Commands never depend on it: they stay pending on the server
 * and arrive through the heartbeat, push or polling either way.
 */
class SignalChannel(
    private val tickets: suspend () -> TicketResult,
    private val connect: suspend (SignalTicket, onSubscribed: () -> Unit, onSignal: () -> Unit) -> SignalConnection.End,
    private val onSync: () -> Unit,
    private val minBackoffMs: Long = 5_000,
    private val maxBackoffMs: Long = 60_000,
    private val stableAfterMs: Long = 60_000,
    private val settleMs: Long = 1_000,
    private val minKickIntervalMs: Long = 10_000,
    private val random: Random = Random.Default,
    /** Monotonic milliseconds: a wall-clock jump back would stretch the kick floor. */
    private val clock: () -> Long = ::monotonicMillis,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {

    sealed interface TicketResult {
        data class Granted(val ticket: SignalTicket) : TicketResult
        /** The server's channel is off, or this device may not listen. Stop. */
        data object Off : TicketResult
        /** No answer (offline, 5xx, token being renewed). Try again later. */
        data class Unavailable(val reason: String) : TicketResult
    }

    enum class State { Stopped, Connecting, Live, Waiting, Off }

    private val _state = MutableStateFlow(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null

    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /**
     * The device's network changed: reconnect now rather than at the next
     * keepalive or backoff. Ignored while the channel is not running.
     */
    fun networkChanged() {
        if (job?.isActive == true) kicks.trySend(Unit)
    }

    /** Starts the loop on [scope] unless it is already running. */
    @Synchronized
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        _state.value = State.Stopped
    }

    internal suspend fun run() {
        var backoff = minBackoffMs
        var lastKickAt: Long? = null

        /** After a network change: a short settle, and kicks at least [minKickIntervalMs] apart. */
        suspend fun settleAfterKick(what: String) {
            backoff = minBackoffMs
            val now = clock()
            val floor = lastKickAt?.let { it + minKickIntervalMs - now } ?: 0
            lastKickAt = now
            log("Network changed $what; reconnecting")
            _state.value = State.Waiting
            delay(maxOf(jittered(settleMs * 2), floor))
        }

        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                // A change seen before this attempt is already accounted for.
                kicks.tryReceive()
                _state.value = State.Connecting
                val attempt = untilKicked { attempt() }
                if (attempt == null) {
                    settleAfterKick("during the session")
                    continue
                }
                if (attempt == Attempt.Off) {
                    _state.value = State.Off
                    return
                }
                if (attempt == Attempt.Stable) backoff = minBackoffMs
                _state.value = State.Waiting
                if (untilKicked { delay(jittered(backoff)) } == null) {
                    settleAfterKick("while waiting")
                    continue
                }
                backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (_state.value != State.Off) _state.value = State.Stopped
        }
    }

    private enum class Attempt { Off, Short, Stable }

    /** One ticket and, if granted, one session. */
    private suspend fun attempt(): Attempt =
        when (val result = tickets()) {
            TicketResult.Off -> {
                log("Signal channel off: no ticket for this device")
                Attempt.Off
            }
            is TicketResult.Unavailable -> {
                log("Signal ticket unavailable: ${result.reason}")
                Attempt.Short
            }
            is TicketResult.Granted -> {
                val startedAt = clock()
                var subscribedAt: Long? = null
                val end = connect(
                    result.ticket,
                    {
                        subscribedAt = clock()
                        _state.value = State.Live
                        log("Signal channel live")
                        // Catch up on anything signalled while we were away.
                        onSync()
                    },
                    onSync,
                )
                log("Signal session ended after ${clock() - startedAt} ms: $end")
                val upFor = subscribedAt?.let { clock() - it } ?: 0
                if (upFor >= stableAfterMs) Attempt.Stable else Attempt.Short
            }
        }

    /** Runs [block], or returns null as soon as the network changes. */
    private suspend fun <T : Any> untilKicked(block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        select<T?> {
            work.onAwait { it }
            kicks.onReceive { null }
        }.also { coroutineContext.cancelChildren() }
    }

    /** Between half and all of [backoff]. */
    private fun jittered(backoff: Long): Long = backoff / 2 + random.nextLong(backoff / 2 + 1)

    companion object {
        private const val TAG = "OpenMDM.Signals"
    }
}
