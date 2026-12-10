package com.openmdm.agent.signals

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Turns a burst of signals into few syncs. The first request runs at once;
 * requests within [windowMs] of the last run collapse into one run at the
 * end of the window, so the last signal of a burst is never lost.
 *
 * A sync enqueues a heartbeat, which fetches everything pending, so one run
 * after a burst covers every signal in it.
 */
class SyncCoalescer(
    private val scope: CoroutineScope,
    private val windowMs: Long = 2_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sync: () -> Unit,
) {
    private var lastRun = Long.MIN_VALUE / 2
    private var trailing: Job? = null

    @Synchronized
    fun request() {
        if (trailing?.isActive == true) return
        val wait = lastRun + windowMs - clock()
        if (wait <= 0) {
            lastRun = clock()
            sync()
            return
        }
        trailing = scope.launch {
            delay(wait)
            synchronized(this@SyncCoalescer) { lastRun = clock() }
            sync()
        }
    }
}
