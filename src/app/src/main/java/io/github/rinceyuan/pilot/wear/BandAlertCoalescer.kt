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

    /** The session the last drained notification was about; null for a batch of several (or unknown ones). */
    var lastDrainedSid: String? = null
        private set

    /** QUEUED_FIRST: the caller schedules [drain] (the batch was empty). */
    @Synchronized
    fun offer(title: String, body: String, nowMs: Long, sid: String? = null): Offer {
        lastSentAt.entries.removeAll { nowMs - it.value >= dedupMs }
        val key = stripHost(title) + "\n" + body
        if (key in lastSentAt) return Offer.DUPLICATE
        lastSentAt[key] = nowMs
        pending.add(title to body)
        pendingSids.add(sid)
        return if (pending.size == 1) Offer.QUEUED_FIRST else Offer.QUEUED
    }

    /** The batch as one notification (title, body), or null when it is empty. */
    @Synchronized
    fun drain(): Pair<String, String>? {
        if (pending.isEmpty()) return null
        val out = pending.singleOrNull() ?: ("${pending.size} 个会话有更新" to pending.joinToString("\n") { stripHost(it.first) })
        lastDrainedSid = pendingSids.distinct().singleOrNull()
        pending.clear()
        pendingSids.clear()
        return out
    }

    private fun stripHost(title: String): String = title.replace(HOST_PREFIX, "")

    private companion object {
        val HOST_PREFIX = Regex("^\\[[^\\]]*]\\s*")
    }
}
