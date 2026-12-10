package com.openmdm.agent.signals

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private val random: Random = Random.Default,
    private val clock: () -> Long = System::currentTimeMillis,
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
        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                _state.value = State.Connecting
                val ended = when (val result = tickets()) {
                    TicketResult.Off -> {
                        log("Signal channel off: no ticket for this device")
                        _state.value = State.Off
                        return
                    }
                    is TicketResult.Unavailable -> {
                        log("Signal ticket unavailable: ${result.reason}")
                        false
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
                        upFor >= stableAfterMs
                    }
                }
                if (ended) backoff = minBackoffMs
                _state.value = State.Waiting
                delay(jittered(backoff))
                backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (_state.value != State.Off) _state.value = State.Stopped
        }
    }

    /** Between half and all of [backoff]. */
    private fun jittered(backoff: Long): Long = backoff / 2 + random.nextLong(backoff / 2 + 1)

    companion object {
        private const val TAG = "OpenMDM.Signals"
    }
}
