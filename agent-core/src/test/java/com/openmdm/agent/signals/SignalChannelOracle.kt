package com.openmdm.agent.signals

import br.com.zoila.oracles.Calibration
import br.com.zoila.oracles.Constructed
import br.com.zoila.oracles.Histories
import br.com.zoila.oracles.Law
import br.com.zoila.oracles.Observation
import br.com.zoila.oracles.Trace
import br.com.zoila.oracles.at
import br.com.zoila.oracles.judge
import br.com.zoila.oracles.listShrinks
import br.com.zoila.oracles.oracleProperty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.random.Random

/**
 * Oracle for [SignalChannel], the loop that keeps a device subscribed to its
 * signal topic. The incident behind it: a pilot device stopped asking for
 * tickets for two hours while it was online, and nothing noticed.
 *
 * Each attempt is scripted by the history: what the ticket request answers,
 * how long a granted session lasts, how many signals arrive, and whether the
 * network changes during the session or during the wait after it. The loop
 * runs in virtual time with its real jitter.
 *
 * How the oracle knows: the model walks the recorded attempts with its own
 * backoff ladder and kick floor and derives the window each next attempt
 * must start in. It never asks the channel for its state.
 */
class SignalChannelOracle {

    private companion object {
        const val MIN_BACKOFF = 5_000L
        const val MAX_BACKOFF = 60_000L
        const val STABLE_AFTER = 60_000L
        const val SETTLE = 1_000L
        const val MIN_KICK = 10_000L

        /** The longest a running loop may sit idle before it tries again. */
        val SILENCE_BOUND = maxOf(MAX_BACKOFF, 2 * SETTLE, MIN_KICK)

        /** A wait is at least half of [MIN_BACKOFF], so a kick this early always cuts it. */
        const val WAIT_KICK_MAX = MIN_BACKOFF / 2 - 100

        val TICKET = SignalTicket("wss://broker.test/mqtt", "tk", listOf("p/devices/d/signals"), "2026-12-10T16:00:00Z")
    }

    /** What one attempt's ticket request answers, and what follows it. */
    private sealed interface Attempt {
        /** The network changes this long after the attempt ends, during the wait. */
        val waitKickMs: Long?

        data class Unavailable(override val waitKickMs: Long? = null) : Attempt
        data object Off : Attempt {
            override val waitKickMs: Long? = null
        }
        data class Granted(
            val sessionMs: Long,
            val subscribes: Boolean = true,
            val signals: Int = 0,
            /** The network changes this long into the session (before it ends). */
            val kickAfterMs: Long? = null,
            override val waitKickMs: Long? = null,
        ) : Attempt {
            val stable get() = subscribes && kickAfterMs == null && sessionMs >= STABLE_AFTER
        }
    }

    /**
     * [endByScope]: the loop ends because its scope does (the service is
     * destroyed), not through [SignalChannel.stop].
     */
    private data class Plan(val attempts: List<Attempt>, val endByScope: Boolean = false) {
        /** Long enough for every scripted attempt to run, plus a few unscripted ones. */
        val horizon: Long
            get() = attempts.sumOf { (it as? Attempt.Granted)?.sessionMs ?: 0L } + (attempts.size + 5) * (MAX_BACKOFF + MIN_KICK)
    }

    /** What the driver records, in virtual milliseconds. */
    private sealed interface Ev {
        val t: Long

        data class Start(override val t: Long, val index: Int) : Ev
        data class Subscribed(override val t: Long) : Ev
        data class SessionEnd(override val t: Long, val kicked: Boolean) : Ev
        data class Kick(override val t: Long) : Ev
        data class Sync(override val t: Long) : Ev
        data class Stopped(override val t: Long, val state: SignalChannel.State) : Ev
        /** The state the channel reported at [where]. */
        data class Seen(override val t: Long, val where: String, val state: SignalChannel.State) : Ev
        /** After stop() or the scope's end, and a long wait after it. */
        data class Ended(override val t: Long, val state: SignalChannel.State) : Ev
    }

    private fun draw(r: Random): Plan = Plan(
        endByScope = r.nextInt(4) == 0,
        attempts = List(r.nextInt(1, 11)) {
            val waitKick = if (r.nextInt(5) == 0) r.nextLong(1, WAIT_KICK_MAX) else null
            when (r.nextInt(12)) {
                in 0..3 -> Attempt.Unavailable(waitKick)
                11 -> Attempt.Off
                else -> {
                    val session = listOf(1_000L, 30_000L, STABLE_AFTER - 1, STABLE_AFTER, 120_000L, 300_000L)[r.nextInt(6)]
                    val kick = if (r.nextInt(4) == 0) r.nextLong(1, session) else null
                    Attempt.Granted(
                        sessionMs = session,
                        subscribes = r.nextInt(5) != 0,
                        signals = r.nextInt(3),
                        kickAfterMs = kick,
                        waitKickMs = if (kick == null) waitKick else null,
                    )
                }
            }
        },
    )

    /** The interesting states a plan enters, from the plan alone. */
    private fun reached(plan: Plan): Set<String> = buildSet {
        val live = plan.attempts.takeWhile { it != Attempt.Off }
        if (live.size < plan.attempts.size) add("the server turns the channel off")
        var plainWaits = 0
        var previousKicked = false
        for (a in live) {
            val kicked = a is Attempt.Granted && a.kickAfterMs != null
            if (kicked) add("a network change ends a session")
            if (kicked && previousKicked && (a as Attempt.Granted).kickAfterMs!! < MIN_KICK - 2 * SETTLE) {
                add("the kick floor holds a reconnect back")
            }
            if (a.waitKickMs != null) add("a network change cuts a wait")
            if (a is Attempt.Granted && a.subscribes && a.signals > 0) add("signals arrive in a session")
            if (a is Attempt.Granted && a.stable && plainWaits >= 2) add("a stable session resets the backoff")
            plainWaits = when {
                kicked || a.waitKickMs != null -> 0
                a is Attempt.Granted && a.stable -> 1
                else -> plainWaits + 1
            }
            if (plainWaits >= 5) add("the backoff reaches its cap")
            previousKicked = kicked
        }
    }

    private val refusing = Constructed(
        "a broker that keeps refusing",
        setOf("the backoff reaches its cap"),
        Plan(List(6) { Attempt.Unavailable() }),
    )
    private val stableAfterFailures = Constructed(
        "a stable session after failures",
        setOf("a stable session resets the backoff"),
        Plan(listOf(Attempt.Unavailable(), Attempt.Unavailable(), Attempt.Granted(120_000), Attempt.Unavailable(), Attempt.Unavailable())),
    )
    private val handover = Constructed(
        "a cell handover during a session",
        setOf("a network change ends a session"),
        Plan(listOf(Attempt.Granted(300_000, kickAfterMs = 30_000), Attempt.Unavailable())),
    )
    private val flapping = Constructed(
        "a flapping network",
        setOf("a network change ends a session", "the kick floor holds a reconnect back"),
        Plan(List(3) { Attempt.Granted(300_000, kickAfterMs = 100) }),
    )
    private val turnedOff = Constructed(
        "the server turns the channel off",
        setOf("the server turns the channel off", "a network change cuts a wait"),
        Plan(listOf(Attempt.Unavailable(waitKickMs = 1_000), Attempt.Unavailable(), Attempt.Off)),
    )
    private val signals = Constructed(
        "signals in a session",
        setOf("signals arrive in a session"),
        Plan(listOf(Attempt.Granted(1_000, signals = 2), Attempt.Unavailable())),
    )

    private fun drive(plan: Plan, random: Random, note: (String) -> Unit): List<Ev> {
        val events = mutableListOf<Ev>()
        runTest {
            var started = 0
            lateinit var channel: SignalChannel
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
            fun seen(where: String) {
                events += Ev.Seen(currentTime, where, channel.state.value)
            }
            fun kickIn(ms: Long, where: String) {
                backgroundScope.launch {
                    delay(ms)
                    events += Ev.Kick(currentTime)
                    seen(where)
                    note("t=$currentTime network changed")
                    channel.networkChanged()
                    // Inside the settle time, which is at least SETTLE.
                    delay(SETTLE / 2)
                    seen("settle")
                }
            }
            fun current() = plan.attempts.getOrNull(started - 1) ?: Attempt.Unavailable()
            channel = SignalChannel(
                tickets = {
                    val index = started++
                    val a = current()
                    events += Ev.Start(currentTime, index)
                    seen("ticket")
                    note("t=$currentTime attempt $index: $a")
                    when (a) {
                        Attempt.Off -> SignalChannel.TicketResult.Off
                        is Attempt.Unavailable -> {
                            a.waitKickMs?.let { kickIn(it, "wait") }
                            SignalChannel.TicketResult.Unavailable("scripted")
                        }
                        is Attempt.Granted -> SignalChannel.TicketResult.Granted(TICKET)
                    }
                },
                connect = { _, onSubscribed, onSignal ->
                    val a = current() as Attempt.Granted
                    a.kickAfterMs?.let { kickIn(it, if (a.subscribes) "live session" else "session") }
                    try {
                        if (a.subscribes) {
                            events += Ev.Subscribed(currentTime)
                            onSubscribed()
                            seen("subscribed")
                            repeat(a.signals) { onSignal() }
                        }
                        delay(a.sessionMs)
                        events += Ev.SessionEnd(currentTime, kicked = false)
                        a.waitKickMs?.let { kickIn(it, "wait") }
                        SignalConnection.End.Dropped("scripted")
                    } catch (e: CancellationException) {
                        events += Ev.SessionEnd(currentTime, kicked = true)
                        throw e
                    }
                },
                onSync = { events += Ev.Sync(currentTime) },
                minBackoffMs = MIN_BACKOFF,
                maxBackoffMs = MAX_BACKOFF,
                stableAfterMs = STABLE_AFTER,
                settleMs = SETTLE,
                minKickIntervalMs = MIN_KICK,
                random = random,
                clock = { currentTime },
                log = {},
            )
            // A second start while running must not start a second loop.
            channel.start(scope)
            channel.start(scope)
            runCurrent()
            advanceTimeBy(plan.horizon)
            runCurrent()
            events += Ev.Stopped(currentTime, channel.state.value)
            if (plan.endByScope) scope.cancel() else channel.stop()
            runCurrent()
            advanceTimeBy(3 * SILENCE_BOUND)
            runCurrent()
            events += Ev.Ended(currentTime, channel.state.value)
        }
        return events
    }

    /** One attempt as recorded: when it started, when it was over, how. */
    private data class Done(val start: Long, val attempt: Attempt, val subscribedAt: Long?, val end: Long?, val kicked: Boolean)

    private fun attempts(plan: Plan, timeline: List<Ev>): List<Done> {
        val starts = timeline.withIndex().filter { it.value is Ev.Start }
        return starts.mapIndexed { i, (at, ev) ->
            val until = starts.getOrNull(i + 1)?.index ?: timeline.size
            val inside = timeline.subList(at, until)
            val a = plan.attempts.getOrNull((ev as Ev.Start).index) ?: Attempt.Unavailable()
            val sessionEnd = inside.filterIsInstance<Ev.SessionEnd>().firstOrNull()
            Done(
                start = ev.t,
                attempt = a,
                subscribedAt = inside.filterIsInstance<Ev.Subscribed>().firstOrNull()?.t,
                end = if (a is Attempt.Granted) sessionEnd?.t else ev.t,
                kicked = sessionEnd?.kicked == true,
            )
        }
    }

    private val property = oracleProperty(
        id = "signal-channel",
        laws = listOf(
            Law(
                "C1",
                "While the channel runs and the server has not turned it off, it is never idle longer than the " +
                    "max backoff (or the kick floor) before it asks for a ticket again.",
                "SignalChannel KDoc; the 2026-12-11 pilot stall",
            ),
            Law(
                "C2",
                "Between attempts without a network change the wait is jittered within [b/2, b], with b doubling " +
                    "from the min to the max backoff and reset only by a session that stayed up stableAfter.",
                "SignalChannel KDoc",
            ),
            Law(
                "C3",
                "A network change ends a session or a wait at once; the reconnect comes after the settle time and " +
                    "at least minKickInterval after the previous network change it acted on, and resets the backoff.",
                "SignalChannel KDoc (networkChanged)",
            ),
            Law("C4", "Once the server answers with no ticket, the loop stops and asks no more.", "SignalChannel KDoc"),
            Law("C5", "Every new subscription syncs once, and every signal syncs once.", "SignalChannel KDoc; README"),
            Law(
                "C6",
                "The reported state says what the loop is doing: Connecting while it asks and connects, Live once " +
                    "subscribed, Waiting between attempts and while settling, Off once the server turned it off " +
                    "(kept if the scope then ends), Stopped after stop() or when the scope ends a running loop.",
                "SignalChannel.State",
            ),
            Law("C7", "start() never starts a second loop, and once stop() runs or the scope ends no ticket is asked for.", "SignalChannel.start/stop"),
        ),
        histories = Histories(generate = ::draw, shrink = { p -> listShrinks(p.attempts).map { Plan(it) } }),
        resolve = { it },
        driver = { plan, run -> run.observe("timeline", drive(plan, run.random, run::note)) },
        check = { plan, trace ->
            @Suppress("UNCHECKED_CAST")
            val timeline = trace.at("timeline") as List<Ev>
            val stopAt = timeline.indexOfFirst { it is Ev.Stopped }
            val stopped = timeline[stopAt] as Ev.Stopped
            val ended = timeline.last() as Ev.Ended
            val after = timeline.subList(stopAt + 1, timeline.size)
            val done = attempts(plan, timeline.subList(0, stopAt + 1))
            val syncs = timeline.filterIsInstance<Ev.Sync>()
            judge {
                holds("timeline", "crash", done.isNotEmpty(), "the loop never asked for a ticket")
                holds("start", "C7", timeline.none { it is Ev.Start && it.t == done[0].start && it.index != 0 }, "two attempts started at once: a second loop")
                val offReached = done.any { it.attempt == Attempt.Off }
                for (e in timeline.filterIsInstance<Ev.Seen>()) {
                    val owed = when (e.where) {
                        "ticket", "session" -> SignalChannel.State.Connecting
                        "subscribed", "live session" -> SignalChannel.State.Live
                        else -> SignalChannel.State.Waiting // "wait", "settle"
                    }
                    if (e.t > stopped.t) continue
                    differs("state at ${e.where} t=${e.t}", "C6", e.state, owed, "the channel reported the wrong state")
                }
                holds("after the end", "C7", after.none { it is Ev.Start }, "asked for a ticket after ${if (plan.endByScope) "its scope ended" else "stop()"}")
                differs(
                    "after the end", "C6", ended.state,
                    if (offReached && plan.endByScope) SignalChannel.State.Off else SignalChannel.State.Stopped,
                    "the state after the loop ended",
                )
                var backoff = MIN_BACKOFF
                var lastKick: Long? = null
                for ((i, d) in done.withIndex()) {
                    val a = d.attempt
                    val next = done.getOrNull(i + 1)
                    val cp = "attempt $i"
                    if (a == Attempt.Off) {
                        holds(cp, "C4", next == null, "asked for a ticket again at ${next?.start} after the server turned it off")
                        holds(cp, "C4", stopped.state == SignalChannel.State.Off, "ended ${stopped.state}, not Off")
                        break
                    }
                    if (a is Attempt.Granted) {
                        if (a.subscribes && d.subscribedAt != null) {
                            val at = syncs.count { it.t == d.subscribedAt }
                            holds(cp, "C5", at == 1 + a.signals, "$at syncs at the subscription, owed ${1 + a.signals}")
                        }
                        val end = d.end ?: break // still in its session at the horizon
                        if (a.kickAfterMs != null) {
                            val kick = d.start + a.kickAfterMs
                            holds(cp, "C3", d.kicked && end == kick, "session ended at $end (kicked=${d.kicked}), the network changed at $kick")
                            val floor = lastKick?.let { it + MIN_KICK } ?: Long.MIN_VALUE
                            if (next == null) {
                                holds(cp, "C1", stopped.t - end <= maxOf(2 * SETTLE, floor - end), "idle from $end to ${stopped.t}")
                            } else {
                                holds(cp, "C3", next.start >= maxOf(end + SETTLE, floor), "reconnected at ${next.start}, owed no earlier than ${maxOf(end + SETTLE, floor)}")
                                holds(cp, "C1", next.start <= maxOf(end + 2 * SETTLE, floor), "reconnected at ${next.start}, owed by ${maxOf(end + 2 * SETTLE, floor)}")
                            }
                            backoff = MIN_BACKOFF
                            lastKick = end
                            continue
                        }
                        holds(cp, "C3", !d.kicked, "the session was cut with no network change")
                        if (a.stable) backoff = MIN_BACKOFF
                    }
                    val end = d.end ?: break
                    if (next == null) {
                        holds(cp, "C1", stopped.t - end <= SILENCE_BOUND, "silent from $end to ${stopped.t} while running")
                        break
                    }
                    val wait = a.waitKickMs
                    if (wait != null) {
                        val kick = end + wait
                        val floor = lastKick?.let { it + MIN_KICK } ?: Long.MIN_VALUE
                        holds(cp, "C3", next.start >= maxOf(kick + SETTLE, floor), "reconnected at ${next.start}, owed no earlier than ${maxOf(kick + SETTLE, floor)}")
                        holds(cp, "C1", next.start <= maxOf(kick + 2 * SETTLE, floor), "reconnected at ${next.start}, owed by ${maxOf(kick + 2 * SETTLE, floor)}")
                        backoff = MIN_BACKOFF
                        lastKick = kick
                    } else {
                        val gap = next.start - end
                        holds(cp, "C1", gap <= SILENCE_BOUND, "idle $gap ms before the next attempt")
                        holds(cp, "C2", gap in backoff / 2..backoff, "waited $gap ms, owed [${backoff / 2}, $backoff]")
                        backoff = minOf(2 * backoff, MAX_BACKOFF)
                    }
                }
            }
        },
        reached = ::reached,
        constructed = listOf(refusing, stableAfterFailures, handover, flapping, turnedOff, signals),
        calibrations = listOf(
            Calibration("the loop goes quiet after a few failures", "C1", refusing.name) { t ->
                withTimeline(t) { tl ->
                    val third = tl.indexOfLast { it is Ev.Start && it.index == 2 }
                    tl.filterIndexed { i, e -> i <= third || e !is Ev.Start }
                }
            },
            Calibration("no backoff between failures", "C2", refusing.name) { t ->
                withTimeline(t) { tl ->
                    val first = tl.first { it is Ev.Start } as Ev.Start
                    tl.map { if (it is Ev.Start && it.index == 1) it.copy(t = first.t + 1) else it }
                }
            },
            Calibration("a handover does not end the session", "C3", handover.name) { t ->
                withTimeline(t) { tl -> tl.map { if (it is Ev.SessionEnd) Ev.SessionEnd(300_000, kicked = false) else it } }
            },
            Calibration("a flapping network reconnects in a loop", "C3", flapping.name) { t ->
                withTimeline(t) { tl ->
                    val ends = tl.filterIsInstance<Ev.SessionEnd>()
                    tl.map { if (it is Ev.Start && it.index == 2) it.copy(t = ends[1].t + SETTLE) else it }
                }
            },
            Calibration("keeps asking after the server turned it off", "C4", turnedOff.name) { t ->
                withTimeline(t) { tl ->
                    val stop = tl.indexOfFirst { it is Ev.Stopped }
                    tl.subList(0, stop) + Ev.Start(tl[stop].t, 3) + tl.subList(stop, tl.size)
                }
            },
            Calibration("no sync on subscribe", "C5", signals.name) { t ->
                withTimeline(t) { tl -> tl.filterNot { it is Ev.Sync } }
            },
            Calibration("still Live after the session ended", "C6", handover.name) { t ->
                withTimeline(t) { tl -> tl.map { if (it is Ev.Seen && it.where == "settle") it.copy(state = SignalChannel.State.Live) else it } }
            },
            Calibration("stop() leaves the loop running", "C7", refusing.name) { t ->
                withTimeline(t) { tl -> tl.dropLast(1) + Ev.Start(tl.last().t - 1, 99) + tl.last() }
            },
        ),
        owns = listOf(
            "agent-core/src/main/java/com/openmdm/agent/signals/SignalChannel.kt",
        ),
        runs = 300,
    )

    /**
     * Gap-check survivors judged equivalent (read by the gap check, matched per line).
     *
     * Left after these (2026-12-11, 139 mutants): the constructor defaults for `clock` and `log`,
     * which the oracle injects; three continuation-resume returns (`settleAfterKick`, `run`,
     * `attempt`) that are not reached on virtual time; and one conditional at line 194, past the
     * end of the file, in kotlinx `select` code inlined into `untilKicked`.
     */
    @Suppress("unused")
    private val equivalent = listOf(
        "SignalChannel.kt | if (job?.isActive == true) kicks.trySend(Unit) | a change sent while stopped is drained by kicks.tryReceive() before the next attempt",
        "SignalChannel.kt | random.nextLong(backoff / 2 + 1) | backoff / 2 - 1 only narrows the jitter by 2 ms, still inside [b/2, b]",
        "SignalChannel.kt | while (kotlinx.coroutines.currentCoroutineContext().isActive) | a cancelled loop throws at its next suspension anyway",
        "SignalChannel.kt | data class Unavailable(val reason: String) | the reason is only logged",
        "SignalChannel.kt | log(\"Signal session ended after | log text only",
        "SignalChannel.kt | internal suspend fun run() { | coroutine state-machine plumbing (throwOnFailure)",
        "SignalChannel.kt | job = scope.launch { run() } | coroutine plumbing of the launched block",
        "SignalChannel.kt | val attempt = untilKicked { attempt() } | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | settleAfterKick(\" | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | if (untilKicked { delay(jittered(backoff)) } == null) { | COROUTINE_SUSPENDED check at a suspension point (the == null branch itself is killed by C2/C3)",
        "SignalChannel.kt | delay(maxOf(jittered(settleMs * 2), floor)) | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | private suspend fun attempt(): Attempt = | coroutine state-machine plumbing",
        "SignalChannel.kt | when (val result = tickets()) { | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | is TicketResult.Granted -> { | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | val end = connect( | COROUTINE_SUSPENDED check at a suspension point",
        "SignalChannel.kt | }, | the onSubscribed lambda returns Unit",
        "SignalChannel.kt | coroutineScope { | coroutine plumbing of untilKicked",
        "SignalChannel.kt | val work = async { block() } | coroutine plumbing of untilKicked",
        "SignalChannel.kt | work.onAwait { it } | select clause plumbing",
        "SignalChannel.kt | kicks.onReceive { null } | select clause plumbing",
        "SignalChannel.kt |                     return | returning null instead of Unit from a suspend function; nothing reads it",
    )

    private fun withTimeline(trace: Trace, change: (List<Ev>) -> List<Ev>): Trace =
        trace.map {
            @Suppress("UNCHECKED_CAST")
            if (it.checkpoint == "timeline") Observation("timeline", change(it.value as List<Ev>)) else it
        }

    @Test
    fun everyLawHolds() {
        property.verify()
    }
}
