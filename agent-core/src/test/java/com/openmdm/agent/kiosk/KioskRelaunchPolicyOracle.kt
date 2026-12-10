package com.openmdm.agent.kiosk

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
 * Oracle for [KioskRelaunchPolicy]: what the launcher does each time the
 * kiosk app falls back to it. Histories are runs of the kiosk app (launched, alive
 * for some time, returned), with deliberate resets in between.
 *
 * How the oracle knows: the model counts quick retries and rounds since the
 * last run that lasted two minutes.
 */
class KioskRelaunchPolicyOracle {

    private companion object {
        val N = KioskBootOrchestrator.MAX_KIOSK_RETRIES
        const val QUICK = 5_000L
        const val STABLE = 2 * 60_000L
        const val BASE = 5 * 60_000L
        const val CAP = 30 * 60_000L
        fun roundDelay(r: Int) = minOf(CAP, BASE * (1L shl minOf(r - 1, 20)))
    }

    private sealed interface Step {
        /** The kiosk app starts and lives [aliveMs], then falls back to the launcher. */
        data class Run(val aliveMs: Long) : Step
        /** Kiosk left on purpose or re-entered from scratch. */
        data object Reset : Step
        /**
         * The launcher came back fresh (activity recreated, or reset) while the
         * kiosk app was already running; it crashes with no launch on record.
         */
        data object FreshLauncherReturn : Step
    }

    private data class Owed(val decision: String, val law: String)

    private fun model(steps: List<Step>): List<Owed> {
        var quick = 0
        var rounds = 0
        val owed = mutableListOf<Owed>()
        for (s in steps) when (s) {
            Step.Reset -> { quick = 0; rounds = 0 }
            Step.FreshLauncherReturn -> {
                // A fresh policy, and a run of unknown length is no proof of health.
                quick = 1; rounds = 0
                owed += Owed("Retry(1, $QUICK)", "K4")
            }
            is Step.Run -> {
                val healthy = s.aliveMs >= STABLE
                if (healthy) { quick = 0; rounds = 0 }
                if (quick < N) {
                    quick++
                    owed += Owed("Retry($quick, $QUICK)", if (healthy) "K3" else "K1")
                } else {
                    quick = 0
                    rounds++
                    owed += Owed("GiveUp($rounds, ${roundDelay(rounds)})", "K2")
                }
            }
        }
        return owed
    }

    private fun draw(r: Random): List<Step> = if (r.nextInt(4) == 0) {
        // A crash loop long enough to reach the cap, with the odd healthy run.
        List(r.nextInt(12, 40)) { if (r.nextInt(20) == 0) Step.Run(STABLE) else Step.Run(500) }
    } else List(r.nextInt(1, 40)) {
        if (r.nextInt(15) == 0) Step.Reset
        else if (r.nextInt(20) == 0) Step.FreshLauncherReturn
        else Step.Run(listOf(500L, 10_000L, STABLE - 1, STABLE, 3_600_000L)[if (r.nextInt(4) == 0) r.nextInt(2, 5) else r.nextInt(2)])
    }

    private fun reached(steps: List<Step>): Set<String> = buildSet {
        val owed = model(steps)
        if (owed.count { it.decision.startsWith("GiveUp") } >= 3) add("three rounds given up")
        if (owed.any { it.decision.startsWith("GiveUp") && it.decision.endsWith(", $CAP)") }) add("the round delay is capped")
        if (owed.any { it.law == "K3" } && owed.any { it.decision.startsWith("GiveUp") }) add("a healthy run after a give-up")
        if (Step.FreshLauncherReturn in steps) add("a return to a fresh launcher")
    }

    private fun crashes(n: Int): List<Step> = List(n) { Step.Run(3_000) }

    private val crashLoop = Constructed(
        "the kiosk app dies seconds after every launch",
        setOf("three rounds given up", "the round delay is capped"),
        crashes(4 * 6),
    )
    private val recovered = Constructed(
        "a round is given up, then the kiosk app runs for an hour and crashes",
        setOf("a healthy run after a give-up"),
        crashes(4) + Step.Run(3_600_000) + crashes(2),
    )

    private val freshLauncher = Constructed(
        "the agent restarts while the kiosk app runs; the kiosk app then crashes",
        setOf("a return to a fresh launcher"),
        crashes(2) + Step.FreshLauncherReturn + crashes(1),
    )

    private fun replace(trace: Trace, index: Int, value: String): Trace =
        trace.mapIndexed { i, o -> if (i == index) o.copy(value = value) else o }

    private val property = oracleProperty(
        id = "kiosk-relaunch-policy",
        laws = listOf(
            Law("K1", "Within a round the first $N returns relaunch after 5 s, attempt counted from 1.", "KioskRelaunchPolicy KDoc"),
            Law("K2", "The return after $N quick retries gives the round up and relaunches after min(5 min × 2^(r−1), 30 min); it never stops relaunching.", "KioskRelaunchPolicy KDoc, 1.17"),
            Law("K4", "A launcher that starts fresh while the kiosk app runs treats its first return as attempt 1 of a new round, and doesn't crash.", "LauncherActivity: new policy on recreate; reset() on kiosk re-entry"),
            Law("K3", "A run of at least 2 min was healthy: the next return starts over at attempt 1, round 0.", "KioskRelaunchPolicy KDoc"),
        ),
        histories = Histories(generate = ::draw, shrink = { listShrinks(it) }),
        resolve = { it },
        driver = { steps, run ->
            var now = 0L
            var policy = KioskRelaunchPolicy({ now })
            for (s in steps) {
                run.note(s.toString())
                when (s) {
                    Step.Reset -> policy.reset()
                    Step.FreshLauncherReturn -> {
                        policy = KioskRelaunchPolicy({ now })
                        now += 60_000L
                        run.observe("decision", when (val d = policy.onReturned()) {
                            is KioskRelaunchPolicy.Decision.Retry -> "Retry(${d.attempt}, ${d.delayMs})"
                            is KioskRelaunchPolicy.Decision.GiveUp -> "GiveUp(${d.round}, ${d.delayMs})"
                        })
                        now += QUICK
                    }
                    is Step.Run -> {
                        policy.onLaunched()
                        now += s.aliveMs
                        run.observe("decision", when (val d = policy.onReturned()) {
                            is KioskRelaunchPolicy.Decision.Retry -> "Retry(${d.attempt}, ${d.delayMs})"
                            is KioskRelaunchPolicy.Decision.GiveUp -> "GiveUp(${d.round}, ${d.delayMs})"
                        }.also { now += if (it.startsWith("Retry")) QUICK else 0 })
                        // The wait before the relaunch passes on the same clock.
                    }
                }
            }
        },
        check = { steps, trace ->
            val owed = model(steps)
            val seen = trace.map { it.value as String }
            judge {
                holds("decisions", "crash", seen.size == owed.size, "${seen.size} decisions observed, ${owed.size} returns")
                owed.forEachIndexed { i, o -> differs("return $i", o.law, seen[i], o.decision, "the launcher decided differently from the spec") }
            }
        },
        reached = ::reached,
        constructed = listOf(crashLoop, recovered, freshLauncher),
        calibrations = listOf(
            Calibration("pre-1.17: gives up for good after a round", "K2", crashLoop.name) { t -> replace(t, 7, "GiveUp(1, ${Long.MAX_VALUE})") },
            Calibration("the round delay is never capped", "K2", crashLoop.name) { t -> replace(t, 23, "GiveUp(6, ${BASE * 32})") },
            Calibration("pre-1.17: the counter never resets", "K3", recovered.name) { t -> replace(t, 4, "Retry(4, $QUICK)") },
        ),
        owns = listOf(
            "agent/src/main/java/com/openmdm/agent/kiosk/KioskRelaunchPolicy.kt",
        ),
        runs = 500,
    )

    /** Survivors of the gap check, judged equivalent (read literally by gaps.sh). */
    @Suppress("unused")
    private val equivalent = listOf(
        "KioskRelaunchPolicy.kt | if (round <= 1) return ROUND_BASE_DELAY_MS | 1L shl 0 is 1: round 1 gets the base delay without the guard",
        "KioskRelaunchPolicy.kt | if (round <= 1) return ROUND_BASE_DELAY_MS (boundary) | round 0 never happens and would also get the base delay",
    )

    @Test
    fun everyLawHolds() {
        property.verify()
    }
}
