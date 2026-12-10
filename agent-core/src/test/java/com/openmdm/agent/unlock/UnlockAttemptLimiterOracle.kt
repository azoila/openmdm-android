package com.openmdm.agent.unlock

import br.com.zoila.oracles.Calibration
import br.com.zoila.oracles.Constructed
import br.com.zoila.oracles.Histories
import br.com.zoila.oracles.Law
import br.com.zoila.oracles.Trace
import br.com.zoila.oracles.judge
import br.com.zoila.oracles.listShrinks
import br.com.zoila.oracles.oracleProperty
import org.junit.Test
import kotlin.random.Random

/**
 * Oracle for [UnlockAttemptLimiter], the throttle on the on-site technician
 * unlock code. A reboot is played the way LocalUnlockManager does it: its
 * expiry timer has already run [UnlockAttemptLimiter.expireIfEnded] at the end
 * of a lockout, then the elapsed clock restarts, the persisted state is loaded
 * into a new limiter and [UnlockAttemptLimiter.restoreAfterReboot] runs.
 *
 * How the oracle knows: the model keeps a failure count, a lockout count and
 * the lockout's end on its own clock.
 */
class UnlockAttemptLimiterOracle {

    private companion object {
        const val MAX = 5
        const val BASE = 60_000L
        const val CAP = 30 * 60_000L
        fun duration(k: Int): Long = minOf(CAP, BASE * (1L shl minOf(k - 1, 20)))
    }

    private sealed interface Step {
        data object Wrong : Step
        data object Right : Step
        data class Advance(val ms: Long) : Step
        /** Power cycle: the elapsed clock restarts at [bootAt]. */
        data class Reboot(val bootAt: Long) : Step
    }

    private data class Seen(val outcome: String, val consulted: Boolean)

    /** What the spec owes each attempt, and the law that owes it. */
    private data class Owed(val outcome: String, val law: String)

    private fun model(steps: List<Step>): List<Owed> {
        var now = 0L
        var failures = 0
        var lockouts = 0
        var lockEnd = 0L
        var lockedByReboot = false
        var endedBeforeReboot = false
        val owed = mutableListOf<Owed>()
        for (s in steps) when (s) {
            is Step.Advance -> now += s.ms
            is Step.Reboot -> {
                val active = lockEnd > now
                endedBeforeReboot = endedBeforeReboot || (!active && lockouts > 0 && failures == 0 && lockEnd > 0)
                now = s.bootAt
                // An active lockout restarts in full; one that had ended stays ended.
                lockEnd = if (active) now + duration(lockouts) else 0L
                lockedByReboot = active
            }
            Step.Wrong, Step.Right -> {
                if (lockEnd > now) {
                    owed += Owed("LockedOut(${lockEnd - now})", if (lockedByReboot) "U5" else "U2")
                    continue
                }
                val after = if (endedBeforeReboot) "U6" else null
                endedBeforeReboot = false
                lockedByReboot = false
                if (s == Step.Right) {
                    failures = 0; lockouts = 0; lockEnd = 0L
                    owed += Owed("Accepted", after ?: "U4")
                } else if (++failures < MAX) {
                    owed += Owed("Rejected(${MAX - failures})", after ?: "U1")
                } else {
                    failures = 0
                    lockouts++
                    lockEnd = now + duration(lockouts)
                    owed += Owed("LockedOut(${duration(lockouts)}, started)", after ?: "U3")
                }
            }
        }
        return owed
    }

    // A technician guesses in bursts; a burst of five or more starts a lockout.
    private fun draw(r: Random): List<Step> = List(r.nextInt(2, 16)) {
        when (r.nextInt(12)) {
            in 0..5 -> wrongs(r.nextInt(1, 8))
            6 -> listOf(Step.Right)
            7 -> listOf(Step.Reboot(r.nextLong(1_000, 120_000)))
            else -> listOf(Step.Advance(listOf(1_000L, 30_000L, BASE - 1, BASE, 2 * BASE, 10 * BASE, CAP)[r.nextInt(7)]))
        }
    }.flatten()

    private fun reached(steps: List<Step>): Set<String> = buildSet {
        val owed = model(steps)
        owed.forEach { o ->
            if (o.outcome.startsWith("LockedOut") && o.law == "U2") add("an attempt during a lockout")
            if (o.law == "U5") add("a lockout survives a reboot")
            if (o.law == "U6") add("a reboot after a lockout ended")
        }
        if (owed.count { it.outcome.endsWith("started)") } >= 3) add("a third lockout in a row")
    }

    private fun wrongs(n: Int) = List(n) { Step.Wrong }

    private val locked = Constructed(
        "five wrong codes, then a guess during the lockout",
        setOf("an attempt during a lockout"),
        wrongs(5) + Step.Advance(10_000) + Step.Right,
    )
    private val escalating = Constructed(
        "three lockouts in a row, waited out each time",
        setOf("a third lockout in a row", "an attempt during a lockout"),
        wrongs(5) + Step.Advance(BASE) + wrongs(5) + Step.Advance(2 * BASE) + wrongs(5) + Step.Wrong,
    )
    private val rebootLocked = Constructed(
        "the car is switched off and on during a lockout",
        setOf("a lockout survives a reboot"),
        wrongs(5) + Step.Advance(30_000) + Step.Reboot(5_000) + Step.Advance(40_000) + Step.Wrong,
    )
    private val rebootAfter = Constructed(
        "the technician waits the lockout out, the car restarts, then they type the right code",
        setOf("a reboot after a lockout ended"),
        wrongs(5) + Step.Advance(2 * BASE) + Step.Reboot(5_000) + Step.Right,
    )

    private fun replaceAttempt(trace: Trace, index: Int, seen: Seen): Trace =
        trace.mapIndexed { i, o -> if (i == index) o.copy(value = seen) else o }

    private val property = oracleProperty(
        id = "unlock-attempt-limiter",
        laws = listOf(
            Law("U1", "Fewer than five wrong codes in a row are rejected with the attempts left.", "UnlockAttemptLimiter KDoc"),
            Law("U2", "During a lockout the code is never checked and the answer is the time left.", "UnlockAttemptLimiter KDoc"),
            Law("U3", "The k-th lockout since the last correct code lasts min(1 min × 2^(k−1), 30 min).", "UnlockAttemptLimiter KDoc"),
            Law("U4", "A correct code outside a lockout unlocks and clears every count.", "UnlockAttemptLimiter KDoc"),
            Law("U5", "A power cycle never shortens an active lockout: it restarts in full.", "UnlockAttemptLimiter KDoc"),
            Law(
                "U6", "A lockout that had already ended is not restarted by a power cycle.",
                "UnlockAttemptLimiter KDoc (expireIfEnded)",
            ),
        ),
        histories = Histories(generate = ::draw, shrink = { listShrinks(it) }),
        resolve = { it },
        driver = { steps, run ->
            var now = 0L
            var limiter = UnlockAttemptLimiter({ now })
            for (s in steps) {
                run.note(s.toString())
                when (s) {
                    is Step.Advance -> now += s.ms
                    is Step.Reboot -> {
                        // LocalUnlockManager's timer persisted the end of a lockout that ran out.
                        limiter.expireIfEnded()
                        now = s.bootAt
                        limiter = UnlockAttemptLimiter({ now }, limiter.state).also { it.restoreAfterReboot() }
                    }
                    Step.Wrong, Step.Right -> {
                        var consulted = false
                        val out = limiter.attempt { consulted = true; s == Step.Right }
                        run.observe("attempt", Seen(when (out) {
                            UnlockAttemptLimiter.Outcome.Accepted -> "Accepted"
                            is UnlockAttemptLimiter.Outcome.Rejected -> "Rejected(${out.attemptsLeft})"
                            is UnlockAttemptLimiter.Outcome.LockedOut ->
                                if (out.justTriggered) "LockedOut(${out.remainingMs}, started)" else "LockedOut(${out.remainingMs})"
                        }, consulted))
                    }
                }
            }
        },
        check = { steps, trace ->
            val owed = model(steps)
            val seen = trace.map { it.value as Seen }
            judge {
                holds("attempts", "crash", seen.size == owed.size, "${seen.size} attempts observed, ${owed.size} played")
                owed.forEachIndexed { i, o ->
                    val locked = o.outcome.startsWith("LockedOut(") && !o.outcome.endsWith("started)")
                    holds("attempt $i", o.law, !(locked && seen[i].consulted), "the code was checked during a lockout")
                    differs("attempt $i", o.law, seen[i].outcome, o.outcome, "the limiter answered differently from the spec")
                }
            }
        },
        reached = ::reached,
        constructed = listOf(locked, escalating, rebootLocked, rebootAfter),
        calibrations = listOf(
            Calibration("a locked screen checks the code", "U2", locked.name) { t -> replaceAttempt(t, 5, Seen("LockedOut(50000)", true)) },
            Calibration("the lockout never escalates", "U3", escalating.name) { t -> replaceAttempt(t, 9, Seen("LockedOut(60000, started)", false)) },
            Calibration("a reboot clears the lockout", "U5", rebootLocked.name) { t -> replaceAttempt(t, 5, Seen("Rejected(4)", true)) },
            Calibration("the fifth wrong code is only rejected", "U3", locked.name) { t -> replaceAttempt(t, 4, Seen("Rejected(0)", true)) },
        ),
        owns = listOf(
            "agent-core/src/main/java/com/openmdm/agent/unlock/UnlockAttemptLimiter.kt",
        ),
        runs = 1000,
    )

    @Test
    fun everyLawHolds() {
        property.verify()
    }
}
