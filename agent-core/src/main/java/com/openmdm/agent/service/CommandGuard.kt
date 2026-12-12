package com.openmdm.agent.service

/**
 * Keeps one command from running twice in this process.
 *
 * A command can reach the service several times within a second: the push
 * message and the signal channel each trigger a heartbeat, both heartbeats
 * return the command before its ack lands, and the persisted copy comes back
 * once more from its CommandWorker. Two guards:
 *
 * - [startRun]/[endRun]: a command id runs at most once at a time.
 * - [claimDelivery]: a command executed immediately (never persisted) is
 *   accepted once per [deliveryTtlMs]; later deliveries of the same id are
 *   duplicates of one the agent already handled.
 */
class CommandGuard(
    private val deliveryTtlMs: Long = DEFAULT_DELIVERY_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val running = HashSet<String>()
    private val delivered = LinkedHashMap<String, Long>()

    /** True when [id] was not running; the caller must call [endRun] when done. */
    @Synchronized
    fun startRun(id: String): Boolean = running.add(id)

    @Synchronized
    fun endRun(id: String) {
        running.remove(id)
    }

    /** True the first time [id] is delivered within the TTL window. */
    @Synchronized
    fun claimDelivery(id: String): Boolean {
        val now = clock()
        val iterator = delivered.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value >= deliveryTtlMs) iterator.remove() else break
        }
        if (delivered.containsKey(id)) return false
        delivered[id] = now
        return true
    }

    companion object {
        const val DEFAULT_DELIVERY_TTL_MS = 10 * 60 * 1000L
    }
}
