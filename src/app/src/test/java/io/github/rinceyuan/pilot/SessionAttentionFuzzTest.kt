package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates
import io.github.rinceyuan.pilot.data.newlyTriggeredAttention
import io.github.rinceyuan.pilot.data.settledAttention
import io.github.rinceyuan.pilot.network.ActiveTasksSummary
import io.github.rinceyuan.pilot.service.mergeDashboardSessionsPreservingHostOnly
import io.github.rinceyuan.pilot.ui.filterRemovedOrArchivedSessions
import io.github.rinceyuan.pilot.ui.isSessionLocallyRemoved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of the session-list helpers: attention badges (computeSessionAttentionUpdates,
 * settledAttention, newlyTriggeredAttention), the dashboard cache merge and the removed/archived filter.
 */
class SessionAttentionFuzzTest {

    private val states = listOf("in_progress", "idle", "completed", "waiting_for_input", "needs_approval", "failed", "IDLE", "In_Progress")
    private val ids = List(6) { "s$it" }
    private val BASE = Instant.parse("2026-03-01T10:00:00Z")

    private fun waiting(s: String) = s.lowercase().let { it.contains("wait") || it.contains("attention") || it.contains("approval") || it.contains("input") }

    private fun randomAttention(rnd: Random) = ids.filter { rnd.nextInt(3) == 0 }
        .associateWith { if (rnd.nextBoolean()) SessionAttention.COMPLETED else SessionAttention.NEEDS_ATTENTION }

    @Test
    fun randomRefreshes_keepAttentionInvariants() {
        for (seed in 0L until 5_000L) {
            val rnd = Random(seed)
            val prevStates = ids.filter { rnd.nextInt(4) != 0 }.associateWith { states.random(rnd) }
            val updated = ids.filter { rnd.nextInt(3) != 0 }.map { SessionSummary(id = it, state = states.random(rnd)) }
            val active = if (rnd.nextBoolean()) ids.random(rnd) else null
            val current = randomAttention(rnd)
            val next = computeSessionAttentionUpdates(prevStates, updated, active, current)
            val ctx = "seed $seed prev=$prevStates updated=${updated.map { it.id to it.state }} active=$active current=$current -> $next"

            if (updated.isNotEmpty()) assertTrue("$ctx: active chat badged", active == null || active !in next)
            val updatedIds = updated.mapTo(HashSet()) { it.id }
            for ((sid, level) in current) {
                // Missing from a refresh (or unchanged) keeps the badge.
                if (sid != active && sid !in updatedIds) assertEquals("$ctx: $sid badge dropped while absent", level, next[sid])
            }
            for (s in updated) {
                if (s.id == active) continue
                val prev = prevStates[s.id]?.lowercase()
                val cur = s.state.lowercase()
                if (prev == null || prev == cur) {
                    assertEquals("$ctx: ${s.id} badge changed without a state change", current[s.id], next[s.id])
                    continue
                }
                when {
                    waiting(cur) -> assertEquals(ctx, SessionAttention.NEEDS_ATTENTION, next[s.id])
                    cur == "in_progress" -> assertEquals("$ctx: running again keeps a badge", null, next[s.id])
                    prev == "in_progress" && (cur == "idle" || cur == "completed") && !waiting(prev) ->
                        assertTrue("$ctx: finished run not badged", next[s.id] != null)
                }
                // A badge only escalates to NEEDS_ATTENTION by entering a waiting state.
                if (next[s.id] == SessionAttention.NEEDS_ATTENTION) assertTrue(ctx, waiting(cur) || current[s.id] == SessionAttention.NEEDS_ATTENTION)
            }

            // Notifications fire once per new or escalated badge; nothing fires for a repeat.
            val fired = newlyTriggeredAttention(current, next)
            assertEquals(ctx, fired.size, fired.map { it.first }.toSet().size)
            for ((sid, level) in fired) {
                assertEquals(ctx, next[sid], level)
                assertTrue(ctx, current[sid] == null || (current[sid] == SessionAttention.COMPLETED && level == SessionAttention.NEEDS_ATTENTION))
            }
            assertTrue(ctx, newlyTriggeredAttention(next, next).isEmpty())

            // Settling only holds back fresh completions, and what passes at some time still passes later.
            val now = 100_000L
            val changedAt = next.keys.filter { rnd.nextBoolean() }.associateWith { now - rnd.nextLong(0, 10_000) }
            val settled = settledAttention(next, changedAt, now)
            assertTrue(ctx, next.entries.containsAll(settled.entries))
            next.filterValues { it == SessionAttention.NEEDS_ATTENTION }.forEach { (sid, _) -> assertTrue(ctx, sid in settled) }
            val later = settledAttention(next, changedAt, now + rnd.nextLong(0, 10_000))
            assertTrue(ctx, later.keys.containsAll(settled.keys))
        }
    }

    private fun randomSession(rnd: Random, id: String, hosts: List<String>): SessionSummary {
        val host = if (rnd.nextInt(4) == 0) null else hosts.random(rnd)
        return SessionSummary(
            id = id,
            state = listOf("in_progress", "idle", "completed", "disposed").random(rnd),
            taskId = if (rnd.nextBoolean()) "task-$id" else if (rnd.nextBoolean()) "" else null,
            environmentId = host,
            ahpResourceUri = if (host != null && rnd.nextInt(4) != 0) "ahp-session:/$id" else null,
            lastUpdatedAt = if (rnd.nextInt(6) == 0) null else BASE.plusSeconds(rnd.nextLong(0, 3_600)).toString()
        )
    }

    @Test
    fun randomDashboards_mergePreservesFreshAndOnlineHostOnlySessions() {
        val hosts = listOf("h1", "h2", "h3")
        for (seed in 0L until 5_000L) {
            val rnd = Random(seed)
            val pool = List(8) { "s$it" }
            val fresh = List(rnd.nextInt(8)) { randomSession(rnd, pool.random(rnd), hosts) }
            val cached = List(rnd.nextInt(8)) { randomSession(rnd, pool.random(rnd), hosts) }
            val online = hosts.filter { rnd.nextBoolean() }.toSet()
            val merged = mergeDashboardSessionsPreservingHostOnly(fresh, cached, online)
            val ctx = "seed $seed fresh=$fresh cached=$cached online=$online -> $merged"
            val mergedIds = merged.map { it.id }
            assertEquals("$ctx: duplicate ids", mergedIds.size, mergedIds.toSet().size)
            // Every fresh session is kept (its first copy), in the fresh order, ahead of preserved ones.
            val freshFirst = fresh.distinctBy { it.id }
            assertEquals(ctx, freshFirst, merged.take(freshFirst.size))
            for (s in merged.drop(freshFirst.size)) {
                assertTrue("$ctx: preserved ${s.id} is not host-only on an online host",
                    s.taskId.isNullOrBlank() && s.isLiveCapable && s.environmentId in online && s in cached)
            }
            for (c in cached) {
                if (c.taskId.isNullOrBlank() && c.isLiveCapable && c.environmentId in online) {
                    assertTrue("$ctx: host-only ${c.id} lost", c.id in mergedIds)
                }
            }
            assertEquals(ctx, merged, mergeDashboardSessionsPreservingHostOnly(merged, cached, online))
        }
    }

    @Test
    fun randomSessionLists_filterOnlyDropsRemovedOrInactiveTasks() {
        val hosts = listOf("h1", "h2")
        for (seed in 0L until 5_000L) {
            val rnd = Random(seed)
            val sessions = List(rnd.nextInt(10)) { randomSession(rnd, "s$it", hosts) }
            val removed = sessions.flatMap { listOfNotNull(it.id, it.taskId) }.filter { rnd.nextInt(5) == 0 }.toSet()
            val online = hosts.filter { rnd.nextBoolean() }.toSet()
            val active = if (rnd.nextInt(4) == 0) null else ActiveTasksSummary(
                activeTaskIds = sessions.mapNotNull { it.taskId }.filter { rnd.nextBoolean() }.toSet(),
                isExhaustive = rnd.nextBoolean(),
                oldestUpdatedAt = if (rnd.nextBoolean()) BASE.plusSeconds(rnd.nextLong(0, 3_600)).toString() else null
            )
            val keepAfter = if (rnd.nextInt(3) == 0) BASE.plusSeconds(rnd.nextLong(0, 3_600)) else null
            val out = filterRemovedOrArchivedSessions(sessions, active, removed, online, keepAfter)
            val ctx = "seed $seed sessions=$sessions removed=$removed online=$online active=$active keepAfter=$keepAfter -> ${out.map { it.id }}"
            // Order-preserving subset.
            assertEquals(ctx, sessions.filter { it in out }, out)
            for (s in sessions) {
                val locallyRemoved = isSessionLocallyRemoved(s, removed)
                if (locallyRemoved) assertTrue("$ctx: removed ${s.id} shown", s !in out)
                if (locallyRemoved) continue
                val onlineActive = s.isLiveCapable && s.environmentId in online && (s.state == "in_progress" || s.state == "idle")
                val taskId = s.taskId?.takeIf { it.isNotBlank() }
                if (active == null || taskId == null || taskId in active.activeTaskIds || onlineActive) {
                    assertTrue("$ctx: ${s.id} dropped without a reason", s in out)
                }
            }
            // More online hosts or fewer tombstones never hide a session.
            assertTrue(ctx, filterRemovedOrArchivedSessions(sessions, active, removed, online + hosts, keepAfter).containsAll(out))
            assertTrue(ctx, filterRemovedOrArchivedSessions(sessions, active, emptySet(), online, keepAfter).containsAll(out))
        }
    }
}
