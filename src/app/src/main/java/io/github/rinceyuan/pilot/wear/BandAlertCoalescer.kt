package io.github.rinceyuan.pilot.wear

/**
 * Keeps band notifications to one buzz per event. Device: the same 已完成 went to the band twice ~5 s apart (once
 * without the host name, before the host list loaded), and leaving the app pushed five at once (five buzzes).
 * An alert equal to one of the same session sent within [dedupMs] (host prefix ignored; short, as a band reply can
 * finish a turn again within a minute) is dropped; alerts arriving together are sent as one after a short wait.
 */
internal class BandAlertCoalescer(private val dedupMs: Long = 30_000L) {
    enum class Offer { DUPLICATE, QUEUED, QUEUED_FIRST }

    internal class Alert(val title: String, val body: String, val sid: String?, val key: String)

    /** An alert sent, on its way or queued, for [dedupMs]. */
    private class Recent(val alert: Alert, val at: Long)

    private val recent = ArrayList<Recent>()
    private val pending = ArrayList<Alert>()

    /** Duplicates of an alert on its way, by its notification: sent after all if that one does not arrive. */
    private val held = HashMap<Drained, MutableList<Alert>>()

    /**
     * One notification to send. [sid]: the session it is about, null for a batch of several (or unknown ones); taken
     * from the batch itself, as a later drain could overwrite shared state before this one's send returned.
     */
    class Drained internal constructor(val title: String, val body: String, val sid: String?, internal val alerts: List<Alert>)

    /** QUEUED_FIRST: the caller schedules [drain] (the batch was empty). */
    @Synchronized
    fun offer(title: String, body: String, nowMs: Long, sid: String? = null): Offer {
        recent.removeAll { nowMs - it.at >= dedupMs }
        val alert = Alert(title, body, sid, stripHost(title) + "\n" + body)
        // Only the same session's: two sessions with one title ("Copilot 会话" on two hosts) finishing together
        // buzzed once, the second dropped as a repeat of the first.
        val same = recent.firstOrNull { it.alert.key == alert.key && (it.alert.sid == null || sid == null || it.alert.sid == sid) }
        if (same != null) {
            held.entries.firstOrNull { (d, _) -> same.alert in d.alerts }?.value?.add(alert)
            return Offer.DUPLICATE
        }
        val first = pending.isEmpty()
        if (sid != null) {
            // A newer alert of a session replaces its queued one (待处理 then 已完成: only 已完成), which never reached
            // the band, and one held to be resent.
            pending.filter { it.sid == sid }.forEach { old -> pending.remove(old); recent.removeAll { it.alert === old } }
            held.values.forEach { list -> list.removeAll { it.sid == sid } }
        }
        recent.add(Recent(alert, nowMs))
        pending.add(alert)
        return if (first) Offer.QUEUED_FIRST else Offer.QUEUED
    }

    /** The batch as one notification (the caller then reports [sent] or [notSent]), or null when it is empty. */
    @Synchronized
    fun drain(): Drained? {
        if (pending.isEmpty()) return null
        val out = pending.singleOrNull()?.let { it.title to it.body }
            ?: ("${pending.size} 个会话有更新" to pending.joinToString("\n") { stripHost(it.title) })
        val drained = Drained(out.first, out.second, pending.map { it.sid }.distinct().singleOrNull(), pending.toList())
        held[drained] = ArrayList()
        pending.clear()
        return drained
    }

    /** [drained] reached the band. */
    @Synchronized
    fun sent(drained: Drained) {
        held.remove(drained)
    }

    /**
     * [drained] never reached the band: the same alerts offered again are not duplicates of it, and the ones offered
     * while it was on its way are queued again. True when that started a batch: the caller schedules [drain].
     */
    @Synchronized
    fun notSent(drained: Drained, nowMs: Long): Boolean {
        recent.removeAll { it.alert in drained.alerts }
        val again = held.remove(drained).orEmpty()
        return again.map { offer(it.title, it.body, nowMs, it.sid) }.any { it == Offer.QUEUED_FIRST }
    }

    /** Band alerts turned off: drops the batch and forgets what is on its way. */
    @Synchronized
    fun clear() {
        recent.removeAll { it.alert in pending }
        pending.clear()
        held.clear()
    }

    private fun stripHost(title: String): String = title.replace(HOST_PREFIX, "")

    private companion object {
        val HOST_PREFIX = Regex("^\\[[^\\]]*]\\s*")
    }
}
