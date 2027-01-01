package io.github.rinceyuan.pilot.wear

/**
 * Keeps band notifications to one buzz per event. Device: the same 已完成 went to the band twice ~5 s apart (once
 * without the host name, before the host list loaded), and leaving the app pushed five at once (five buzzes).
 * An alert equal to one sent within [dedupMs] (host prefix ignored; short, as a band reply can finish a turn again
 * within a minute) is dropped; alerts arriving together are sent
 * as one after a short wait.
 */
internal class BandAlertCoalescer(private val dedupMs: Long = 30_000L) {
    enum class Offer { DUPLICATE, QUEUED, QUEUED_FIRST }

    private val lastSentAt = HashMap<String, Long>()
    private val pending = ArrayList<Pair<String, String>>()
    private val pendingSids = ArrayList<String?>()
    private val pendingKeys = ArrayList<String>()

    /**
     * One notification to send. [sid]: the session it is about, null for a batch of several (or unknown ones); taken
     * from the batch itself, as a later drain could overwrite shared state before this one's send returned.
     */
    class Drained(val title: String, val body: String, val sid: String?, internal val keys: List<String>)

    /** QUEUED_FIRST: the caller schedules [drain] (the batch was empty). */
    @Synchronized
    fun offer(title: String, body: String, nowMs: Long, sid: String? = null): Offer {
        lastSentAt.entries.removeAll { nowMs - it.value >= dedupMs }
        val key = stripHost(title) + "\n" + body
        if (key in lastSentAt) return Offer.DUPLICATE
        lastSentAt[key] = nowMs
        pending.add(title to body)
        pendingSids.add(sid)
        pendingKeys.add(key)
        return if (pending.size == 1) Offer.QUEUED_FIRST else Offer.QUEUED
    }

    /** The batch as one notification, or null when it is empty. */
    @Synchronized
    fun drain(): Drained? {
        if (pending.isEmpty()) return null
        val out = pending.singleOrNull() ?: ("${pending.size} 个会话有更新" to pending.joinToString("\n") { stripHost(it.first) })
        val drained = Drained(out.first, out.second, pendingSids.distinct().singleOrNull(), pendingKeys.toList())
        pending.clear()
        pendingSids.clear()
        pendingKeys.clear()
        return drained
    }

    /** [drained] never reached the band: the same alerts offered again are not duplicates of it. */
    @Synchronized
    fun notSent(drained: Drained) {
        drained.keys.forEach { lastSentAt.remove(it) }
    }

    private fun stripHost(title: String): String = title.replace(HOST_PREFIX, "")

    private companion object {
        val HOST_PREFIX = Regex("^\\[[^\\]]*]\\s*")
    }
}
