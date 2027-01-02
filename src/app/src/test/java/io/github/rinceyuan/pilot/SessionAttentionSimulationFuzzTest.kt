package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.COMPLETED_ALERT_LIVE_HOLD_MS
import io.github.rinceyuan.pilot.data.COMPLETED_ALERT_SETTLE_MS
import io.github.rinceyuan.pilot.data.SEEN_FINISHED_GRACE_MS
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.applySessionAttentionReading
import io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates
import io.github.rinceyuan.pilot.service.evaluatePinnedBackgroundRefresh
import io.github.rinceyuan.pilot.ui.AppScreen
import io.github.rinceyuan.pilot.ui.attentionReadOnHost
import io.github.rinceyuan.pilot.ui.mergeHostSessionState
import io.github.rinceyuan.pilot.ui.mergeWorkerPinnedAttention
import io.github.rinceyuan.pilot.ui.shouldPostSessionAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/**
 * Seeded simulation of the session list's attention flow as MainViewModel runs it: sessions change on the PC (turns
 * start, end, ask, get answered, get read), the task feed reports cloud sessions in order but late, list refreshes and
 * host probes answer late (an older answer may land after newer news), and the user opens / leaves chats, opens the
 * image studio and sends the app to the background. Checked throughout:
 * - a 待处理 badge is never dropped while its session still waits for the user and the user has not opened it;
 * - a 已完成 badge or alert only refers to a completion the user has not seen, and each completion alerts once;
 * - an alert due while the user is not looking at the list goes out as a notification;
 * - once things settle, the badges match what the sessions really do.
 * A task feed event that lands after a refresh already listed something newer replays an earlier state until the next
 * event; what that flips is accepted (skipping such events instead missed short turns entirely).
 */
class SessionAttentionSimulationFuzzTest {

    private enum class Truth { RUNNING, WAITING, IDLE }

    /** A turn ending on the host (running or waiting to idle); [watched]: its chat was on screen then. */
    private class Completion(val atMs: Long, val watched: Boolean) {
        var alerts = 0
    }

    private class WorldSession(val id: String, val hostOnly: Boolean) {
        var truth = Truth.IDLE
        var cloudUpdatedAt = 0L
        var readOnHost = true
        var waitingSince = 0L
        val completions = mutableListOf<Completion>()
    }

    private class FeedEvent(val sid: String, val state: String, val updatedAt: String, val deliverAt: Long)
    private class Refresh(val startedAt: Long, val landsAt: Long, val cloud: List<SessionSummary>)
    private class Probe(val askedAt: Long, val landsAt: Long, val list: List<SessionSummary>)
    private class CompletedJob(val since: Long?, val completion: Completion?, var checkAt: Long, var holdUntil: Long? = null)

    private class Violation(msg: String) : AssertionError(msg)

    private class Sim(seed: Long) {
        val rnd = Random(seed)
        var now = 1_800_000_000_000L
        val trace = ArrayDeque<String>()
        val world = List(5) { WorldSession("s$it", hostOnly = it >= 3) }
        fun w(id: String) = world.first { it.id == id }

        // App state (MainViewModel).
        val list = LinkedHashMap<String, SessionSummary>()
        val lastCloud = LinkedHashMap<String, SessionSummary>()
        val feedPatches = HashMap<String, Triple<String, String, Long>>()
        var hostCache: List<SessionSummary>? = null
        var hostSeenAtMs: Long? = null
        var attention: Map<String, SessionAttention> = emptyMap()
        val observed = HashMap<String, String>()
        val changedAt = HashMap<String, Long>()
        var foreground = true
        var screen = AppScreen.SESSIONS
        var studioReturn = AppScreen.SESSIONS
        var activeId: String? = null
        var leftChatAt = 0L
        val jobs = HashMap<String, CompletedJob>()
        val cloudDataAt = HashMap<String, Long>()
        val dataAt = HashMap<String, Long>()
        val lastOpenedAt = HashMap<String, Long>()
        val lastViewedAt = HashMap<String, Long>()
        var seenFinished: Pair<String, Long>? = null
        var replayingSid: String? = null
        val badgeCompletion = HashMap<String, Completion?>()

        val feed = ArrayDeque<FeedEvent>()
        var refresh: Refresh? = null
        var probe: Probe? = null

        fun t(ms: Long) = (ms / 100) % 100_000

        fun log(s: String) {
            trace.addLast("${t(now)}: $s")
            if (trace.size > 60) trace.removeFirst()
        }

        fun fail(msg: String): Nothing = throw Violation("$msg\n  attention=$attention list=${list.values.map { "${it.id}=${it.state}${if (it.hostIsRead == true) "/read" else ""}" }} observed=$observed " +
            "truth=${world.map { "${it.id}=${it.truth}${if (it.readOnHost) "/read" else ""}" }} fg=$foreground screen=$screen active=$activeId\n  " +
            trace.joinToString("\n  "))

        fun viewing(id: String) = foreground && screen == AppScreen.CHAT && activeId == id

        fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

        fun cloudState(t: Truth) = when (t) {
            Truth.RUNNING -> "in_progress"
            Truth.WAITING -> "waiting_for_input"
            Truth.IDLE -> "idle"
        }

        // The host lists a session waiting for input as running (status InProgress | InputNeeded).
        fun hostState(t: Truth) = if (t == Truth.IDLE) "idle" else "in_progress"

        fun cloudSnapshot() = world.filter { !it.hostOnly }.map {
            SessionSummary(id = it.id, state = cloudState(it.truth), lastUpdatedAt = iso(it.cloudUpdatedAt), environmentId = "h1", ahpResourceUri = "ahp-session:/${it.id}")
        }

        fun hostSnapshot() = world.map {
            SessionSummary(id = it.id, state = hostState(it.truth), environmentId = "h1", ahpResourceUri = "ahp-session:/${it.id}", hostIsRead = it.readOnHost)
        }

        // --- MainViewModel.mergeSessionsWithHostCache, for the states only.
        fun mergeWithHost(cloud: List<SessionSummary>): List<SessionSummary> {
            val cache = hostCache ?: return cloud
            val cloudIds = cloud.mapTo(HashSet()) { it.id }
            return cache.filter { it.id !in cloudIds } + cloud.map { c ->
                val live = cache.firstOrNull { it.id == c.id } ?: return@map c
                c.copy(state = mergeHostSessionState(c.state, c.lastUpdatedAt, live.state, hostSeenAtMs))
            }
        }

        /** Shows [merged] as the list; each row's [dataAt] is the newest news it was made from. */
        fun publish(merged: List<SessionSummary>) {
            list.clear()
            for (s in merged) {
                list[s.id] = s
                dataAt[s.id] = newestNotWaitingNews(s.id)
            }
        }

        /** When the app last heard something that may say [sid] no longer waits (a host lists waiting as running). */
        fun newestNotWaitingNews(sid: String): Long {
            val hostIdle = hostCache?.firstOrNull { it.id == sid }?.state == "idle"
            return maxOf(cloudDataAt[sid] ?: Long.MIN_VALUE, if (hostIdle) hostSeenAtMs ?: Long.MIN_VALUE else Long.MIN_VALUE)
        }

        fun listSessions() = list.values.toList()

        /** A 已完成 alert / lasting badge of [sid] must stand for a turn end [c] the user has not seen. */
        fun checkSeen(sid: String, c: Completion, what: String) {
            if (c.watched) fail("$what for $sid: the user watched that turn end (${t(c.atMs)})")
            if (c.atMs <= (lastOpenedAt[sid] ?: Long.MIN_VALUE)) {
                fail("$what for $sid: the user opened it (${t(lastOpenedAt[sid]!!)}) after it ended (${t(c.atMs)})")
            }
        }

        fun setAttention(next: Map<String, SessionAttention>, openedId: String? = null) {
            for ((sid, level) in attention) {
                if (level != SessionAttention.NEEDS_ATTENTION || next[sid] == SessionAttention.NEEDS_ATTENTION) continue
                if (sid == openedId || viewing(sid) || sid == replayingSid) continue
                // Dropped by a list made from news of this very wait: an older answer overrode a newer one.
                val ws = w(sid)
                if (ws.truth == Truth.WAITING && (dataAt[sid] ?: Long.MIN_VALUE) >= ws.waitingSince) {
                    fail("待处理 of $sid dropped while it still waits (since ${t(ws.waitingSince)}) and was never opened")
                }
            }
            for ((sid, level) in next) {
                if (attention[sid] == level) continue
                if (level == SessionAttention.COMPLETED) {
                    // A badge may flash up for a turn followed at once by the next one (the settle then drops its alert).
                    badgeCompletion[sid] = if (sid == replayingSid) null else w(sid).completions.lastOrNull() ?: fail("已完成 badge for $sid that never completed")
                }
            }
            attention = next
        }

        // --- MainViewModel.reconcileSessionAttention
        fun reconcile(updated: List<SessionSummary>, source: String) {
            val active = if (foreground && screen == AppScreen.CHAT) activeId else null
            val seen = seenFinished?.takeIf { now - it.second < SEEN_FINISHED_GRACE_MS }?.first
            val reading = applySessionAttentionReading(observed, changedAt, updated, active, attention, now, seen)
            if (reading.seenFinishedSpent) seenFinished = null
            if (reading.flips.isNotEmpty()) log("via $source: ${reading.flips}")
            setAttention(reading.next)
            for (id in reading.cancelIds) jobs.remove(id)
            for ((sid, level) in reading.newlyTriggered) {
                if (level == SessionAttention.NEEDS_ATTENTION) {
                    if (shouldPostSessionAlert(foreground, screen, activeId, sid)) log("notify 待处理 $sid")
                    else if (!foreground || screen != AppScreen.SESSIONS) fail("待处理 of $sid neither notified nor shown on the list")
                } else {
                    jobs[sid] = CompletedJob(since = changedAt[sid], completion = badgeCompletion[sid], checkAt = now + COMPLETED_ALERT_SETTLE_MS)
                }
            }
        }

        fun liveTurnStillRunning(sid: String): Boolean {
            if (activeId != sid) return false
            val subscribed = screen != AppScreen.SESSIONS || now - leftChatAt < 60_000L
            return subscribed && w(sid).truth != Truth.IDLE
        }

        // --- the settle job launched for each new 已完成
        fun runJob(sid: String, job: CompletedJob) {
            if (job.holdUntil == null) job.holdUntil = now + COMPLETED_ALERT_LIVE_HOLD_MS
            val same = attention[sid] == SessionAttention.COMPLETED && changedAt[sid] == job.since
            if (liveTurnStillRunning(sid) && now < job.holdUntil!! && same) {
                job.checkAt = now + 1_000L
                return
            }
            jobs.remove(sid)
            if (!same) return
            job.completion?.let { c ->
                checkSeen(sid, c, "已完成 alert")
                if (++c.alerts > 1) fail("已完成 alert for $sid twice for the completion at ${t(c.atMs)}")
            }
            val notify = shouldPostSessionAlert(foreground, screen, activeId, sid)
            if (!notify && (!foreground || screen != AppScreen.SESSIONS)) fail("已完成 of $sid neither notified nor shown on the list")
            log("alert 已完成 $sid${if (notify) " (notification)" else " (band)"}")
        }

        // --- the task feed: an event patches the list and the last cloud list, then reconciles
        fun deliverFeed(ev: FeedEvent) {
            // Not newer than the cloud data listed (a refresh answered first): an earlier state replayed. What it flips
            // is put right by the next event; known and accepted (skipping such events missed whole short turns).
            val known = lastCloud[ev.sid]?.lastUpdatedAt?.let { Instant.parse(it) }
            replayingSid = ev.sid.takeIf { known != null && !Instant.parse(ev.updatedAt).isAfter(known) }
            log("feed ${ev.sid}=${ev.state}${if (replayingSid != null) " (replayed)" else ""}")
            list[ev.sid]?.let { list[ev.sid] = it.copy(state = ev.state, lastUpdatedAt = ev.updatedAt) }
            lastCloud[ev.sid]?.let { lastCloud[ev.sid] = it.copy(state = ev.state, lastUpdatedAt = ev.updatedAt) }
            feedPatches[ev.sid] = Triple(ev.state, ev.updatedAt, now)
            val genAt = Instant.parse(ev.updatedAt).toEpochMilli()
            cloudDataAt[ev.sid] = maxOf(cloudDataAt[ev.sid] ?: Long.MIN_VALUE, genAt)
            dataAt[ev.sid] = newestNotWaitingNews(ev.sid)
            reconcile(listSessions(), "feed")
            replayingSid = null
            if (rnd.nextInt(3) == 0) startRefresh()
        }

        fun startRefresh() {
            val landsAt = now + rnd.nextLong(100, 3_000)
            refresh = Refresh(now, landsAt, cloudSnapshot())
        }

        fun landRefresh(r: Refresh) {
            log("refresh lands (asked ${t(r.startedAt)})")
            val normalized = r.cloud.map { s ->
                val p = feedPatches[s.id]
                val patched = p != null && p.third >= r.startedAt
                cloudDataAt[s.id] = if (patched) maxOf(r.startedAt, Instant.parse(p!!.second).toEpochMilli()) else r.startedAt
                if (patched) s.copy(state = p!!.first, lastUpdatedAt = p.second) else s
            }
            lastCloud.clear()
            normalized.forEach { lastCloud[it.id] = it }
            val merged = mergeWithHost(normalized)
            publish(merged)
            reconcile(merged, "refresh")
            if (foreground && screen == AppScreen.SESSIONS && probe == null && rnd.nextBoolean()) {
                probe = Probe(now, now + rnd.nextLong(200, 4_000), hostSnapshot())
                log("probe asked")
            }
        }

        fun landProbe(p: Probe) {
            log("probe lands (asked ${t(p.askedAt)}) ${p.list.map { "${it.id}=${it.state}${if (it.hostIsRead == true) "/read" else ""}" }}")
            hostCache = p.list
            hostSeenAtMs = p.askedAt
            val merged = mergeWithHost(lastCloud.values.toList())
            publish(merged)
            reconcile(merged, "host")
            val cleared = attentionReadOnHost(attention, changedAt, p.list, p.askedAt)
            if (cleared.isNotEmpty()) {
                log("read on host: $cleared")
                setAttention(attention - cleared)
                cleared.forEach { jobs.remove(it) }
            }
        }

        // --- things happening on the PC
        fun worldChange() {
            val s = world.random(rnd)
            val before = s.truth
            when (s.truth) {
                Truth.IDLE -> if (rnd.nextInt(3) == 0) s.readOnHost = true else s.truth = Truth.RUNNING
                Truth.RUNNING -> s.truth = if (rnd.nextInt(3) == 0) Truth.WAITING else Truth.IDLE
                Truth.WAITING -> s.truth = if (rnd.nextInt(4) == 0) Truth.IDLE else Truth.RUNNING
            }
            if (s.truth == before) {
                log("PC read ${s.id}")
                return
            }
            if (s.truth == Truth.IDLE) {
                val watched = viewing(s.id)
                s.completions += Completion(now, watched)
                // The phone marks a turn it shows read on the host; otherwise it is unread there.
                s.readOnHost = watched
            }
            if (s.truth == Truth.WAITING) s.waitingSince = now
            log("PC ${s.id} $before -> ${s.truth}")
            if (!s.hostOnly) {
                s.cloudUpdatedAt = now
                val at = maxOf(feed.lastOrNull()?.deliverAt ?: 0L, now + rnd.nextLong(50, 2_000))
                feed.addLast(FeedEvent(s.id, cloudState(s.truth), iso(now), at))
            }
        }

        /** The chat on screen: its finished turn is marked read on the host (MainViewModel's markCurrentSessionRead). */
        fun noteViewing() {
            activeId?.let {
                if (!viewing(it)) return
                lastViewedAt[it] = now
                if (w(it).truth == Truth.IDLE) w(it).readOnHost = true
            }
        }

        /** MainViewModel.noteChatLeftView: the chat on screen leaves it; a turn seen ending there is no news. */
        fun leaveView() {
            val id = activeId ?: return
            if (!viewing(id)) return
            seenFinished = if (w(id).truth == Truth.IDLE) id to now else null
        }

        // --- the user
        fun openChat(id: String) {
            noteViewing()
            log("open $id")
            screen = AppScreen.CHAT
            activeId = id
            lastOpenedAt[id] = now
            setAttention(attention - id, openedId = id)
            jobs.remove(id)
            if (w(id).truth == Truth.IDLE) w(id).readOnHost = true
        }

        fun leaveChat() {
            noteViewing()
            leaveView()
            log("back to list")
            screen = AppScreen.SESSIONS
            leftChatAt = now
            startRefresh()
        }

        fun userAction() {
            when (rnd.nextInt(10)) {
                0, 1 -> if (foreground && screen == AppScreen.SESSIONS) openChat(world.random(rnd).id)
                2 -> if (foreground && screen == AppScreen.CHAT) leaveChat()
                3 -> if (foreground && screen == AppScreen.CHAT) {
                    val s = w(activeId!!)
                    if (s.truth == Truth.WAITING) {
                        log("answer on phone ${s.id}")
                        s.truth = Truth.RUNNING
                        if (!s.hostOnly) {
                            s.cloudUpdatedAt = now
                            val at = maxOf(feed.lastOrNull()?.deliverAt ?: 0L, now + rnd.nextLong(50, 2_000))
                            feed.addLast(FeedEvent(s.id, cloudState(s.truth), iso(now), at))
                        }
                    }
                }
                4 -> if (foreground && screen != AppScreen.IMAGE_STUDIO) {
                    noteViewing()
                    leaveView()
                    log("image studio")
                    studioReturn = screen
                    screen = AppScreen.IMAGE_STUDIO
                } else if (foreground) {
                    log("studio closed")
                    screen = studioReturn
                    // MainViewModel.closeImageStudio: back in the chat, what it got meanwhile is read.
                    if (screen == AppScreen.CHAT) activeId?.let { id ->
                        setAttention(attention - id, openedId = id)
                        jobs.remove(id)
                        lastOpenedAt[id] = now
                    }
                }
                5 -> if (foreground) {
                    noteViewing()
                    leaveView()
                    log("background")
                    foreground = false
                } else {
                    resume()
                }
                else -> startRefresh()
            }
        }

        /** MainViewModel.onAppResumed. */
        fun resume() {
            log("foreground")
            foreground = true
            if (screen == AppScreen.CHAT) activeId?.let { id ->
                lastOpenedAt[id] = now
                setAttention(attention - id, openedId = id)
                jobs.remove(id)
                if (w(id).truth == Truth.IDLE) w(id).readOnHost = true
            }
            if (screen == AppScreen.SESSIONS) startRefresh()
        }

        /** Runs everything due up to [until] in time order. */
        fun advanceTo(until: Long) {
            while (true) {
                val next = listOfNotNull(
                    feed.firstOrNull()?.deliverAt,
                    refresh?.landsAt,
                    probe?.landsAt,
                    jobs.values.minOfOrNull { it.checkAt }
                ).minOrNull()
                if (next == null || next > until) break
                now = maxOf(now, next)
                val f = feed.firstOrNull()
                val r = refresh
                val p = probe
                when {
                    f != null && f.deliverAt == next -> deliverFeed(feed.removeFirst())
                    r != null && r.landsAt == next -> { refresh = null; landRefresh(r) }
                    p != null && p.landsAt == next -> { probe = null; landProbe(p) }
                    else -> jobs.entries.first { it.value.checkAt == next }.let { (sid, job) -> runJob(sid, job) }
                }
            }
            now = until
            noteViewing()
        }

        fun run(steps: Int) {
            startRefresh()
            repeat(steps) {
                if (rnd.nextInt(5) < 2) worldChange() else userAction()
                advanceTo(now + rnd.nextLong(0, if (rnd.nextInt(8) == 0) 20_000 else 2_500))
            }
            // Settle: the user is back on the list, every answer has landed, the host was read again and the list
            // refreshed after it.
            if (!foreground) resume()
            if (screen != AppScreen.SESSIONS) { noteViewing(); leaveView(); screen = AppScreen.SESSIONS; leftChatAt = now; log("back to list (settle)") }
            advanceTo(now + 10_000)
            probe = Probe(now, now + 500, hostSnapshot())
            advanceTo(now + 1_000)
            startRefresh()
            advanceTo(now + 80_000)
            checkSettled()
        }

        fun checkSettled() {
            for (s in world) {
                val att = attention[s.id]
                if (att == SessionAttention.NEEDS_ATTENTION && s.truth != Truth.WAITING) fail("settled: 待处理 on ${s.id} which is ${s.truth}")
                if (att == SessionAttention.COMPLETED && s.truth != Truth.IDLE) fail("settled: 已完成 on ${s.id} which is ${s.truth}")
                if (att == SessionAttention.COMPLETED) badgeCompletion[s.id]?.let { c -> checkSeen(s.id, c, "settled 已完成") }
                val lastSeen = maxOf(lastViewedAt[s.id] ?: Long.MIN_VALUE, lastOpenedAt[s.id] ?: Long.MIN_VALUE)
                // A host-only session's waiting is not known: the host lists it as running (see hostState).
                if (!s.hostOnly && s.truth == Truth.WAITING && s.waitingSince > lastSeen && att != SessionAttention.NEEDS_ATTENTION) {
                    fail("settled: ${s.id} waits since ${t(s.waitingSince)} unseen but has no 待处理")
                }
            }
        }
    }

    @Test
    fun randomSessionLifecycles_keepBadgesAndAlertsHonest() {
        val seeds = (System.getenv("ATTN_SIM_SEEDS")?.toLongOrNull() ?: 1_000L)
        for (seed in 0L until seeds) {
            val sim = Sim(seed)
            try {
                sim.run(steps = 250)
            } catch (v: Violation) {
                fail("seed $seed: ${v.message}")
            }
        }
    }

    /**
     * The app goes to the background with pinned sessions badged, the pinned-session worker checks them a few times
     * while it is away, and the app merges what the worker found on return: for the sessions the worker tracks its
     * badges are the newer ones.
     */
    @Test
    fun randomWorkerRunsWhileAway_resumeKeepsTheWorkersBadges() {
        val states = listOf("in_progress", "idle", "waiting_for_input")
        val ids = List(4) { "p$it" }
        for (seed in 0L until 3_000L) {
            val rnd = Random(seed)
            var observed = ids.associateWith { states.random(rnd) }
            val appAttention = ids.mapNotNull { id ->
                when {
                    observed[id] == "waiting_for_input" -> id to SessionAttention.NEEDS_ATTENTION
                    observed[id] == "idle" && rnd.nextBoolean() -> id to SessionAttention.COMPLETED
                    else -> null
                }
            }.toMap() + (if (rnd.nextInt(4) == 0) mapOf("other" to SessionAttention.COMPLETED) else emptyMap())
            var pending = appAttention.filterKeys { it in ids }
            repeat(1 + rnd.nextInt(3)) {
                val sessions = ids.map { SessionSummary(id = it, state = if (rnd.nextBoolean()) states.random(rnd) else observed.getValue(it)) }
                val out = evaluatePinnedBackgroundRefresh(sessions, observed, emptyList(), pending, ids.toSet())
                observed = out.updatedObservedStates
                pending = out.updatedPendingAttention
            }
            val active = if (rnd.nextInt(4) == 0) ids.random(rnd) else null
            val merged = mergeWorkerPinnedAttention(appAttention, pending, observed.keys, active)
            val ctx = "seed $seed app=$appAttention worker=$pending observed=$observed active=$active -> $merged"
            for (id in ids) {
                if (id == active) continue
                assertEquals("$ctx: $id", pending[id], merged[id])
            }
            assertEquals(ctx, appAttention["other"], merged["other"])
        }
    }

    @Test
    fun waitingCloudState_isNotReplacedByTheHostListingItAsRunningOrByAnOlderIdleReading() {
        val cloudAt = "2026-12-28T00:10:00Z"
        val before = Instant.parse("2026-12-28T00:09:00Z").toEpochMilli()
        val after = Instant.parse("2026-12-28T00:11:00Z").toEpochMilli()
        assertEquals("waiting_for_input", mergeHostSessionState("waiting_for_input", cloudAt, "in_progress", after))
        assertEquals("waiting_for_input", mergeHostSessionState("waiting_for_input", cloudAt, "idle", before))
        // Answered or cancelled on the PC after the cloud's update.
        assertEquals("idle", mergeHostSessionState("waiting_for_input", cloudAt, "idle", after))
    }

    @Test
    fun hostOnlyTurnListedAsRead_orSeenEndingInTheChatJustLeft_isNotBadgedCompleted() {
        val prev = mapOf("h" to "in_progress", "c" to "in_progress")
        val read = computeSessionAttentionUpdates(prev, listOf(SessionSummary(id = "h", state = "idle", hostIsRead = true)), null, emptyMap())
        assertEquals(emptyMap<String, SessionAttention>(), read)
        val unread = computeSessionAttentionUpdates(prev, listOf(SessionSummary(id = "h", state = "idle", hostIsRead = false)), null, emptyMap())
        assertEquals(mapOf("h" to SessionAttention.COMPLETED), unread)
        val seen = computeSessionAttentionUpdates(prev, listOf(SessionSummary(id = "c", state = "idle")), null, emptyMap(), seenFinishedSessionId = "c")
        assertEquals(emptyMap<String, SessionAttention>(), seen)
    }

    @Test
    fun aTurnStartedAfterLeavingTheChat_isBadgedWhenItEnds_withinTheSeenFinishedGrace() {
        // Left with its turn seen ended (the feed already said idle); a turn then runs from the band or the PC.
        var seen: String? = "c"
        val observed = mutableMapOf("c" to "idle")
        val changedAt = mutableMapOf<String, Long>()
        var attention = emptyMap<String, SessionAttention>()
        for ((i, state) in listOf("in_progress", "idle").withIndex()) {
            val reading = applySessionAttentionReading(observed, changedAt, listOf(SessionSummary(id = "c", state = state)), null, attention, i * 1_000L, seen)
            if (reading.seenFinishedSpent) seen = null
            attention = reading.next
        }
        assertEquals(mapOf("c" to SessionAttention.COMPLETED), attention)
        // The late end of the turn the user watched is still absorbed, and that uses the grace up.
        val late = applySessionAttentionReading(mutableMapOf("c" to "in_progress"), mutableMapOf(), listOf(SessionSummary(id = "c", state = "idle")), null, emptyMap(), 0L, "c")
        assertEquals(emptyMap<String, SessionAttention>(), late.next)
        assertTrue(late.seenFinishedSpent)
    }

    @Test
    fun alertsNotify_unlessTheListOrThatChatIsOnScreen() {
        assertTrue(shouldPostSessionAlert(true, AppScreen.IMAGE_STUDIO, "a", "a"))
        assertTrue(shouldPostSessionAlert(true, AppScreen.CHAT, "a", "b"))
        assertFalse(shouldPostSessionAlert(true, AppScreen.CHAT, "a", "a"))
        assertFalse(shouldPostSessionAlert(true, AppScreen.SESSIONS, null, "a"))
        assertTrue(shouldPostSessionAlert(false, AppScreen.SESSIONS, null, "a"))
    }
}
