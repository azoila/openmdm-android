package com.openmdm.agent.service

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
 * Oracle for [PendingInstalls]: the per-package install lock that decides
 * whether an installApp command starts an install, waits on one, or is refused.
 *
 * How the oracle knows: the model tracks installs as numbered generations
 * (which the real class cannot see) and replays the same events over plain
 * maps. A result broadcast in the plan names the generation it answers, the
 * way the real PackageInstaller session would.
 */
class PendingInstallsOracle {

    private companion object {
        const val TIMEOUT = 10 * 60 * 1000L
        val PACKAGES = listOf("com.example.kiosk", "com.example.other")
    }

    /**
     * An APK build: two builds per package; the sha may be missing or upper-cased,
     * and the same build may come from different URLs (presigned links differ per command).
     */
    private data class Apk(val build: Int, val sha: ShaForm, val link: Int = 0) {
        val url get() = "https://cdn/app-$build.apk?sig=$link"
        val sha256: String? get() = when (sha) {
            ShaForm.Absent -> null
            ShaForm.Lower -> "ab$build".repeat(8)
            ShaForm.Upper -> "AB$build".repeat(8)
        }
    }

    private enum class ShaForm { Absent, Lower, Upper }

    // What is drawn: loose intents, made feasible by [resolve].
    private sealed interface Drawn {
        data class Claim(val pkg: Int, val apk: Apk, val replay: Boolean) : Drawn
        data class Commit(val pkg: Int) : Drawn
        data class Result(val pkg: Int, val stale: Boolean) : Drawn
        data class InitFail(val pkg: Int) : Drawn
        data class Advance(val ms: Long) : Drawn
    }

    // What both sides read: concrete, feasible steps.
    private sealed interface Step {
        data class Claim(val pkg: String, val apk: Apk, val cmd: String) : Step
        data class Commit(val pkg: String) : Step
        /** The broadcast for install generation [gen] of [pkg]. */
        data class Result(val pkg: String, val gen: Int) : Step
        data class InitFail(val pkg: String) : Step
        data class Advance(val ms: Long) : Step
    }

    private data class Plan(val steps: List<Step>)

    // ---- the model -------------------------------------------------------

    private class Install(val gen: Int, val apk: Apk, first: String) {
        val cmds = mutableListOf(first)
        var committedAt: Long? = null
        var resulted = false
    }

    /** The spec, as a state machine; [resolve] and [model] both read it. */
    private class Spec {
        var now = 0L
        var nextGen = 1
        val current = mutableMapOf<String, Install>()
        /** Installs given up on after the timeout; their broadcast may still come. */
        val abandoned = mutableMapOf<String, MutableList<Install>>()

        fun live(i: Install) = i.committedAt.let { it == null || now - it < TIMEOUT }

        /** The sha names the build when both commands carry one; otherwise only the URL can. */
        fun sameApk(a: Apk, b: Apk) =
            if (a.sha256 != null && b.sha256 != null) a.build == b.build else a.url == b.url

        /** Expected observation for each step. */
        fun apply(s: Step): String? = when (s) {
            is Step.Advance -> { now += s.ms; null }
            is Step.Claim -> {
                val cur = current[s.pkg]
                when {
                    cur != null && live(cur) && !sameApk(cur.apk, s.apk) -> "Conflict"
                    cur != null && live(cur) -> { if (s.cmd !in cur.cmds) cur.cmds += s.cmd; "Joined" }
                    else -> {
                        val dropped = cur?.cmds?.filter { it != s.cmd }.orEmpty()
                        if (cur != null) abandoned.getOrPut(s.pkg) { mutableListOf() } += cur
                        current[s.pkg] = Install(nextGen++, s.apk, s.cmd)
                        "Started$dropped"
                    }
                }
            }
            is Step.Commit -> { current[s.pkg]?.committedAt = now; null }
            is Step.InitFail -> current.remove(s.pkg)!!.cmds.toString()
            is Step.Result -> {
                val cur = current[s.pkg]
                if (cur != null && cur.gen == s.gen) {
                    current.remove(s.pkg)
                    cur.cmds.toString()
                } else {
                    // Its commands were already failed as abandoned: it answers no one now.
                    abandoned.getValue(s.pkg).first { it.gen == s.gen }.resulted = true
                    "[]"
                }
            }
        }
    }

    /** Drops intents the real flow can't produce, gives commands ids and results their generation. */
    private fun resolve(drawn: List<Drawn>): Plan {
        val spec = Spec()
        var nextCmd = 1
        val lastCmd = mutableMapOf<String, Pair<String, Apk>>()
        val steps = mutableListOf<Step>()
        for (d in drawn) {
            val step: Step? = when (d) {
                is Drawn.Advance -> Step.Advance(d.ms)
                is Drawn.Claim -> {
                    val pkg = PACKAGES[d.pkg]
                    val prev = lastCmd[pkg]
                    // A replay re-sends a command still waiting on its result, same APK.
                    val waiting = prev != null && spec.current[pkg]?.cmds?.contains(prev.first) == true
                    if (d.replay && waiting) Step.Claim(pkg, prev!!.second, prev.first)
                    else Step.Claim(pkg, d.apk, "c${nextCmd++}").also { lastCmd[pkg] = it.cmd to it.apk }
                }
                is Drawn.Commit -> {
                    val cur = spec.current[PACKAGES[d.pkg]]
                    if (cur != null && cur.committedAt == null) Step.Commit(PACKAGES[d.pkg]) else null
                }
                is Drawn.InitFail -> {
                    val cur = spec.current[PACKAGES[d.pkg]]
                    if (cur != null && cur.committedAt == null) Step.InitFail(PACKAGES[d.pkg]) else null
                }
                is Drawn.Result -> {
                    val pkg = PACKAGES[d.pkg]
                    val cur = spec.current[pkg]
                    val late = spec.abandoned[pkg].orEmpty().firstOrNull { it.committedAt != null && !it.resulted }
                    when {
                        d.stale && late != null -> Step.Result(pkg, late.gen)
                        !d.stale && cur?.committedAt != null -> Step.Result(pkg, cur.gen)
                        else -> null
                    }
                }
            }
            if (step != null) { spec.apply(step); steps += step }
        }
        return Plan(steps)
    }

    private fun model(plan: Plan): List<String?> {
        val spec = Spec()
        return plan.steps.map { spec.apply(it) }
    }

    // ---- histories -------------------------------------------------------

    private fun draw(r: Random): List<Drawn> = List(r.nextInt(4, 40)) {
        val pkg = if (r.nextInt(5) == 0) 1 else 0
        when (r.nextInt(10)) {
            0, 1, 2 -> Drawn.Claim(pkg, Apk(r.nextInt(2), ShaForm.entries[r.nextInt(3)], link = r.nextInt(2)), replay = r.nextInt(6) == 0)
            3, 4 -> Drawn.Commit(pkg)
            5 -> Drawn.Result(pkg, stale = false)
            6 -> Drawn.Result(pkg, stale = true)
            7 -> Drawn.InitFail(pkg)
            else -> Drawn.Advance(listOf(1_000L, 5 * 60_000L, TIMEOUT - 1, TIMEOUT, TIMEOUT + 60_000L)[r.nextInt(5)])
        }
    }

    private fun reached(p: Plan): Set<String> = buildSet {
        val spec = Spec()
        for (s in p.steps) {
            val out = spec.apply(s)
            when {
                s is Step.Claim && out == "Joined" -> add("a command joins an install")
                s is Step.Claim && out == "Conflict" -> add("a different APK is refused")
                s is Step.Claim && out != null && out.startsWith("Started[") && out != "Started[]" -> add("a takeover after the result timeout")
                s is Step.Result && out == "[]" -> add("a late result for an abandoned install")
                s is Step.InitFail && out != null && out.count { it == ',' } >= 1 -> add("an initiation failure with waiters")
            }
        }
    }

    // ---- constructed histories (incidents) --------------------------------

    private val v1 = Apk(1, ShaForm.Lower)
    private val v2 = Apk(2, ShaForm.Lower)
    private val p = PACKAGES[0]

    private val joined = Constructed(
        "a replayed install waits on the one in flight",
        setOf("a command joins an install"),
        listOf<Drawn>(Drawn.Claim(0, v1, false), Drawn.Commit(0), Drawn.Claim(0, v1.copy(sha = ShaForm.Upper), false), Drawn.Result(0, false)),
    )
    private val conflict = Constructed(
        "a newer build arrives mid-install",
        setOf("a different APK is refused"),
        listOf<Drawn>(Drawn.Claim(0, v1, false), Drawn.Claim(0, v2, false)),
    )
    private val takeover = Constructed(
        "the broadcast never comes; the next command takes over",
        setOf("a takeover after the result timeout"),
        listOf<Drawn>(Drawn.Claim(0, v1, false), Drawn.Commit(0), Drawn.Advance(TIMEOUT), Drawn.Claim(0, v1, false)),
    )
    private val initFail = Constructed(
        "the download fails while a replay waits",
        setOf("an initiation failure with waiters"),
        listOf<Drawn>(Drawn.Claim(0, v1, false), Drawn.Claim(0, v1, false), Drawn.InitFail(0)),
    )
    private val late = Constructed(
        "the abandoned install's broadcast arrives during the new install",
        setOf("a late result for an abandoned install"),
        listOf<Drawn>(
            Drawn.Claim(0, v1, false), Drawn.Commit(0), Drawn.Advance(TIMEOUT + 60_000L),
            Drawn.Claim(0, v2, false), Drawn.Result(0, stale = true),
        ),
    )

    // ---- the property ----------------------------------------------------

    private fun replace(trace: Trace, index: Int, value: String): Trace =
        trace.mapIndexed { i, o -> if (i == index) o.copy(value = value) else o }

    private val property = oracleProperty(
        id = "pending-installs",
        laws = listOf(
            Law("P1", "While an install of one APK is live, a command for a different APK of the same package is refused.", "PendingInstalls KDoc"),
            Law("P2", "A command for the APK already installing waits on it, and gets that install's result, starter first.", "PendingInstalls KDoc"),
            Law(
                "P3", "A committed install whose result hasn't come within the timeout frees the package; the next command starts and its waiters are failed as abandoned.",
                "PendingInstalls KDoc", limits = "clock steps drawn at 1 s, 5 min, timeout − 1 ms, timeout, timeout + 1 min",
            ),
            Law("P4", "Every command gets at most one outcome.", "MDM command protocol"),
            Law(
                "P5", "A result answers only the install it belongs to: a late broadcast from an abandoned install frees nothing and credits no one.",
                "PendingInstalls.release KDoc (install ids, Dec 2026)",
            ),
        ),
        histories = Histories(generate = ::draw, shrink = { listShrinks(it) }),
        resolve = ::resolve,
        driver = { plan, run ->
            var now = 0L
            val pending = PendingInstalls(TIMEOUT, { now })
            // Install ids in start order: generation n is the n-th install started.
            val ids = mutableListOf<String>()
            val currentId = mutableMapOf<String, String>()
            for (s in plan.steps) {
                run.note(s.toString())
                when (s) {
                    is Step.Advance -> now += s.ms
                    is Step.Claim -> run.observe("step", when (val c = pending.claim(s.pkg, s.cmd, s.apk.url, s.apk.sha256)) {
                        is PendingInstalls.Claim.Started -> { ids += c.installId; currentId[s.pkg] = c.installId; "Started${c.abandoned}" }
                        PendingInstalls.Claim.Joined -> "Joined"
                        PendingInstalls.Claim.Conflict -> "Conflict"
                    })
                    is Step.Commit -> pending.markCommitted(s.pkg)
                    // The broadcast carries the id of the install it answers.
                    is Step.Result -> run.observe("step", pending.release(s.pkg, ids[s.gen - 1]).toString())
                    is Step.InitFail -> run.observe("step", pending.release(s.pkg, currentId.getValue(s.pkg)).toString())
                }
            }
        },
        check = { plan, trace ->
            val expected = model(plan)
            val observed = trace.map { it.value as String }
            judge {
                // P4 first: it reads only what the code said, so it holds even if the model is wrong.
                val outcomes = mutableMapOf<String, Int>()
                var o = 0
                plan.steps.forEachIndexed { i, s ->
                    if (expected[i] == null) return@forEachIndexed
                    val got = observed.getOrNull(o++) ?: return@forEachIndexed
                    val ids = when {
                        s is Step.Claim && got == "Conflict" -> listOf(s.cmd)
                        s is Step.Claim && !got.startsWith("Started") -> emptyList()
                        else -> got.removePrefix("Started").trim('[', ']').split(", ").filter { it.isNotBlank() }
                    }
                    ids.forEach { outcomes[it] = (outcomes[it] ?: 0) + 1 }
                }
                val twice = outcomes.filterValues { it > 1 }
                holds("outcomes", "P4", twice.isEmpty(), "commands reported more than once: $twice")

                o = 0
                plan.steps.forEachIndexed { i, s ->
                    val want = expected[i] ?: return@forEachIndexed
                    val got = observed.getOrNull(o++)
                    val law = when {
                        s is Step.Claim && (want == "Conflict" || got == "Conflict") -> "P1"
                        s is Step.Claim && (want == "Joined" || got == "Joined") -> "P2"
                        s is Step.Claim -> "P3"
                        s is Step.Result && want == "[]" -> "P5"
                        else -> "P2"
                    }
                    differs("step $i: $s", law, got, want, "the lock answered differently from the spec")
                }
            }
        },
        reached = ::reached,
        constructed = listOf(joined, conflict, takeover, initFail, late),
        calibrations = listOf(
            Calibration("the joined command is dropped from the result", "P2", joined.name) { t -> replace(t, 2, "[c1]") },
            Calibration("a different build joins the install", "P1", conflict.name) { t -> replace(t, 1, "Joined") },
            Calibration("the abandoned command is never failed", "P3", takeover.name) { t -> replace(t, 1, "Started[]") },
            Calibration("a waiter is reported twice", "P4", initFail.name) { t -> replace(t, 2, "[c1, c2, c1]") },
        ),
        owns = listOf(
            "agent/src/main/java/com/openmdm/agent/service/PendingInstalls.kt",
        ),
        runs = 600,
        describe = { d -> resolve(d).steps.joinToString(" → ") },
    )

    /** Survivors of the gap check, judged equivalent (read literally by gaps.sh). */
    @Suppress("unused")
    private val equivalent = listOf(
        "PendingInstalls.kt | entries[packageName] ?: return emptyList() | the mutant returns the same empty list",
        "PendingInstalls.kt | entries[packageName]?.committedAt = now() | markCommitted only follows the same command's Started claim, so the entry is always there",
    )

    @Test
    fun everyLawHolds() {
        property.verify()
    }
}
