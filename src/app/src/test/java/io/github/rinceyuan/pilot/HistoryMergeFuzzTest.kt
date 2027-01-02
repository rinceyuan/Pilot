package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.mergeDeltaBypassTurns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of [mergeDeltaBypassTurns], the merge behind the "backfill merged" log line
 * (AhpSessionSubscription: cloud/disk history merged into the live turn list).
 *
 * A random "true" conversation is cut into a cloud/disk history window and an overlapping live window the way the
 * merge's comments describe them: the cloud copy may predate a live turn's last parts or carry shortened text, the
 * live copy may be a shrunk cache preview or only hold parts streamed since a reconnect, the newest live turn may still
 * run, and host-named (`copilot-turn-*`) live turns carry another id (and other part ids) than their cloud copy,
 * sometimes without a start time.
 */
class HistoryMergeFuzzTest {

    private class Scenario(
        val hist: List<ChatTurn>,
        val live: List<ChatTurn>,
        val pre: Set<String>,
        /** Turn id (cloud or host-named) to its index in the true conversation. */
        val trueIndex: Map<String, Int>
    ) {
        override fun toString() = buildString {
            appendLine("  hist=${hist.map(::show)}")
            appendLine("  live=${live.map(::show)}")
            append("  pre=$pre")
        }
    }

    private companion object {
        val BASE: Instant = Instant.parse("2026-03-01T10:00:00Z")

        fun show(t: ChatTurn) = "${t.id}(${t.userText.ifEmpty { "∅" }}${if (t.startedAt == null) ",noStart" else ""}" +
            "${if (t.isActive) ",active" else ""}:${t.parts.joinToString(",") { "${it.id}=${it.text()?.length}" }})"

        fun ChatPart.text(): String? = when (this) {
            is ChatPart.Markdown -> content
            is ChatPart.Reasoning -> content
            is ChatPart.ToolCall -> output
            else -> null
        }
    }

    private fun ChatPart.shortened(rnd: Random): ChatPart {
        val t = text() ?: return this
        val cut = t.take(1 + rnd.nextInt(t.length))
        return when (this) {
            is ChatPart.Markdown -> copy(content = cut)
            is ChatPart.Reasoning -> copy(content = cut)
            is ChatPart.ToolCall -> copy(output = cut)
            else -> this
        }
    }

    private fun ChatPart.renamed(prefix: String): ChatPart = when (this) {
        is ChatPart.Markdown -> copy(id = prefix + id)
        is ChatPart.Reasoning -> copy(id = prefix + id)
        is ChatPart.ToolCall -> copy(id = prefix + id)
        is ChatPart.InputRequest -> copy(id = prefix + id)
    }

    private fun generate(rnd: Random): Scenario {
        val n = 1 + rnd.nextInt(8)
        val truthParts = List(n) { i ->
            List(rnd.nextInt(4)) { j ->
                val body = "c$i.$j:" + "x".repeat(4 + rnd.nextInt(20))
                when (rnd.nextInt(3)) {
                    0 -> ChatPart.Markdown("m$i.$j", body)
                    1 -> ChatPart.Reasoning("r$i.$j", body)
                    else -> ChatPart.ToolCall("k$i.$j", toolName = "bash", displayName = "bash", output = body)
                }
            }
        }
        // Turns may follow each other within the alignment slack, and short prompts repeat.
        val gaps = List(n) { 10L + rnd.nextLong(900) }
        val start = List(n) { i -> BASE.plusSeconds(gaps.take(i).sum()) }
        val text = List(n) { i -> if (rnd.nextInt(4) == 0) "continue" else "ask $i" }
        val hs = rnd.nextInt(n + 1)
        val he = hs + rnd.nextInt(n - hs + 1)
        val ls = rnd.nextInt(n)
        val le = if (rnd.nextInt(5) != 0) n else ls + 1 + rnd.nextInt(n - ls)
        val trueIndex = HashMap<String, Int>()
        val hist = (hs until he).map { i ->
            val inLive = i in ls until le
            var parts = truthParts[i]
            // A background fetch can predate the live turn's last parts; a cloud copy can carry shorter text.
            if (inLive && parts.isNotEmpty() && rnd.nextInt(3) == 0) parts = parts.dropLast(1)
            parts = parts.map { if (rnd.nextInt(5) == 0) it.shortened(rnd) else it }
            trueIndex["e$i"] = i
            ChatTurn(
                id = "e$i", startedAt = start[i].toString(), userText = text[i], modelId = "m",
                parts = parts, isActive = false, state = "complete", durationMs = 1000L
            )
        }
        val live = (ls until le).map { i ->
            val hostNamed = rnd.nextInt(6) == 0
            val id = if (hostNamed) "copilot-turn-$i" else "e$i"
            trueIndex[id] = i
            var parts = truthParts[i]
            // A live-only attach holds only the parts streamed since the reconnect.
            if (parts.isNotEmpty() && rnd.nextInt(4) == 0) parts = parts.drop(1 + rnd.nextInt(parts.size))
            parts = parts.map { if (rnd.nextInt(5) == 0) it.shortened(rnd) else it }
            if (hostNamed) parts = parts.map { it.renamed("h") }
            val running = i == n - 1 && le == n && rnd.nextBoolean()
            // A turn joined mid-way has no text yet; the merge folds such a first new live turn into the last cloud
            // turn, which is only right when it is that turn (the cloud history also holds the in-flight turn).
            val joinedMidway = hostNamed && i == ls && i == he - 1 && rnd.nextBoolean()
            ChatTurn(
                id = id,
                // A cached copy of a host-named turn may lack its start time; otherwise it is close to the cloud one.
                startedAt = if (joinedMidway || (hostNamed && rnd.nextBoolean())) null else start[i].plusSeconds(rnd.nextLong(0, 10)).toString(),
                userText = if (joinedMidway) "" else text[i],
                parts = parts,
                isActive = running,
                state = if (running) null else "complete"
            )
        }
        // The backfill passes no pre-reconnect ids; the reconnect paths do.
        val pre = if (rnd.nextInt(3) == 0) live.filter { rnd.nextInt(3) == 0 }.mapTo(HashSet()) { it.id } else emptySet()
        return Scenario(hist, live, pre, trueIndex)
    }

    private fun merge(h: List<ChatTurn>, l: List<ChatTurn>, pre: Set<String>) =
        AhpParser.mergeDeltaBypassTurns(h, l, pre)

    /** Returns the first broken invariant as (code, message), or null. */
    private fun check(s: Scenario): Pair<String, String>? {
        val merged = try {
            merge(s.hist, s.live, s.pre)
        } catch (e: Throwable) {
            return "throws" to e.toString()
        }
        val ids = merged.map { it.id }
        if (ids.toSet().size != ids.size) return "unique-ids" to "duplicate ids $ids"
        merged.forEach { if (it.id !in s.trueIndex) return "unknown-id" to "merged invented ${it.id}" }
        // A host-named turn without a start time outside a gap between two shared turns cannot be told apart from a
        // new turn (same text is no proof: "continue" is sent often); the merge keeps it as new (alignAnchoredGaps).
        val histIds = s.hist.mapTo(HashSet()) { it.id }
        val shared = s.live.indices.filter { s.live[it].id in histIds }
        val unplaceable = s.live.filterIndexed { i, t ->
            t.id !in histIds && t.startedAt == null && !(shared.isNotEmpty() && i > shared.first() && i < shared.last())
        }.mapTo(HashSet()) { it.id }
        val idx = merged.filter { it.id !in unplaceable }.map { s.trueIndex.getValue(it.id) }
        if (idx.toSet().size != idx.size) return "turn-once" to "a turn is shown twice: $ids"
        if (idx != idx.sorted()) return "order" to "out of conversation order: $ids"

        for (l in s.live) {
            if (l.id in s.pre) continue
            val m = merged.firstOrNull { it.id == l.id } ?: return "live-kept" to "live turn ${l.id} lost: $ids"
            if (m.isActive != l.isActive) return "live-wins" to "${l.id} active ${l.isActive} -> ${m.isActive}"
            for (lp in l.parts) {
                val mp = m.parts.firstOrNull { it.id == lp.id } ?: return "live-wins" to "${l.id} lost live part ${lp.id}"
                if ((mp.text()?.length ?: 0) < (lp.text()?.length ?: 0)) return "live-wins" to "${l.id}/${lp.id} text shrank"
            }
            if (m.parts.map { it.id }.toSet().size != m.parts.size) return "unique-parts" to "${m.id}: ${m.parts.map { it.id }}"
        }
        val mergedIdx = merged.mapTo(HashSet()) { s.trueIndex.getValue(it.id) }
        for (h in s.hist) {
            if (s.trueIndex.getValue(h.id) !in mergedIdx) return "hist-kept" to "history turn ${h.id} lost: $ids"
        }
        // Per part, the richer copy of a turn both sides name alike wins.
        for (h in s.hist) {
            val m = merged.firstOrNull { it.id == h.id } ?: continue
            for (hp in h.parts) {
                val mp = m.parts.firstOrNull { it.id == hp.id } ?: return "hist-parts" to "${h.id} lost cloud part ${hp.id}"
                if ((mp.text()?.length ?: 0) < (hp.text()?.length ?: 0)) return "hist-parts" to "${h.id}/${hp.id} text shrank"
            }
        }
        if (s.pre.isEmpty()) {
            // The merged list is saved as the next history (persistCloudHistory) and becomes the live list on the
            // next backfill: merging again must not change it.
            val again = merge(s.hist, merged, emptySet())
            if (again != merged) return "idempotent-live" to "merge(h, merge(h,l)) = ${again.map(::show)}\n  vs ${merged.map(::show)}"
            val reHist = merge(merged.map { it.copy(isActive = false) }, s.live, emptySet())
            if (reHist.map { it.id } != ids) return "idempotent-hist" to "merge(merge(h,l), l) ids ${reHist.map { it.id }} vs $ids"
        }
        return null
    }

    private fun shrink(s: Scenario, code: String): Scenario {
        var cur = s
        fun fails(c: Scenario) = check(c)?.first == code
        var changed = true
        while (changed) {
            changed = false
            val candidates = sequence {
                for (i in cur.hist.indices) yield(Scenario(cur.hist.filterIndexed { j, _ -> j != i }, cur.live, cur.pre, cur.trueIndex))
                for (i in cur.live.indices) yield(Scenario(cur.hist, cur.live.filterIndexed { j, _ -> j != i }, cur.pre - cur.live[i].id, cur.trueIndex))
                for (p in cur.pre) yield(Scenario(cur.hist, cur.live, cur.pre - p, cur.trueIndex))
                for (i in cur.hist.indices) for (k in cur.hist[i].parts.indices) {
                    yield(Scenario(cur.hist.mapIndexed { j, t -> if (j != i) t else t.copy(parts = t.parts.filterIndexed { q, _ -> q != k }) }, cur.live, cur.pre, cur.trueIndex))
                }
                for (i in cur.live.indices) for (k in cur.live[i].parts.indices) {
                    yield(Scenario(cur.hist, cur.live.mapIndexed { j, t -> if (j != i) t else t.copy(parts = t.parts.filterIndexed { q, _ -> q != k }) }, cur.pre, cur.trueIndex))
                }
            }
            val next = candidates.firstOrNull(::fails)
            if (next != null) {
                cur = next
                changed = true
            }
        }
        return cur
    }

    /**
     * Cases the merge cannot tell apart (the fixed [bug_repeatedPromptWithinSlack_replacesOlderCloudTurn] aside): a live
     * turn the history lacks has the same text as a different cloud turn the live list lacks, started within the
     * 2-minute slack, and it started before that cloud turn ended (plus 15 s clock skew) or the cloud turn has no
     * duration: only one turn runs at a time, so the live one is taken for its copy.
     */
    private fun hitsMisalignmentBug(s: Scenario): Boolean {
        val histIds = s.hist.mapTo(HashSet()) { it.id }
        val liveIds = s.live.mapTo(HashSet()) { it.id }
        return s.live.any { l ->
            l.id !in histIds && l.startedAt != null && s.hist.any { h ->
                h.id !in liveIds && h.userText.trim() == l.userText.trim() &&
                    (h.durationMs == null ||
                        Instant.parse(l.startedAt).toEpochMilli() <= Instant.parse(h.startedAt).toEpochMilli() + h.durationMs!! + 15_000) &&
                    s.trueIndex[h.id] != s.trueIndex[l.id] &&
                    kotlin.math.abs(Instant.parse(h.startedAt).epochSecond - Instant.parse(l.startedAt).epochSecond) <= 120
            }
        }
    }

    private val SKIP_KNOWN = true

    @Test
    fun randomHistoryAndLiveWindows_mergeKeepsInvariants() {
        val failures = LinkedHashMap<String, MutableList<Pair<Long, Scenario>>>()
        val runs = 20_000L
        var knownHits = 0
        for (seed in 0L until runs) {
            val s = generate(Random(seed))
            if (SKIP_KNOWN && hitsMisalignmentBug(s)) {
                knownHits++
                continue
            }
            val (code, _) = check(s) ?: continue
            failures.getOrPut(code) { ArrayList() } += seed to s
        }
        println("skipped $knownHits/$runs scenarios the merge cannot tell apart")
        if (failures.isEmpty()) return
        val report = buildString {
            for ((code, cases) in failures) {
                val (seed, s) = cases.minBy { it.second.hist.size + it.second.live.size }
                val minimal = shrink(s, code)
                appendLine("== $code: ${cases.size}/$runs scenarios, e.g. seed $seed; minimal: ${check(minimal)!!.second}")
                appendLine(minimal)
            }
        }
        println(report)
        assertTrue("merge invariant violations:\n$report", false)
    }

    /**
     * The user sends "continue" twice 40 s apart. The cloud export lags (it holds only the first), the live list holds
     * only the second. alignHistoricalTurnIds (AhpActionReducer.kt) takes any live turn the history lacks with the same
     * text started within TURN_ALIGN_SLACK_MS for a renamed copy of a cloud turn, so the second replaces the first: the
     * first turn vanishes from the chat (and from the disk copy saved from the merge).
     */
    @Test
    fun bug_repeatedPromptWithinSlack_replacesOlderCloudTurn() {
        val first = ChatTurn(
            id = "e0", startedAt = "2026-03-01T10:00:00Z", userText = "continue", durationMs = 5_000L, state = "complete",
            parts = listOf(ChatPart.Markdown("m0", "first answer"))
        )
        val second = ChatTurn(
            id = "e1", startedAt = "2026-03-01T10:00:40Z", userText = "continue", isActive = true,
            parts = listOf(ChatPart.Markdown("m1", "second answer"))
        )
        val merged = AhpParser.mergeDeltaBypassTurns(listOf(first), listOf(second), emptySet())
        assertEquals(listOf("e0", "e1"), merged.map { it.id })

        // Same cause, older live turn: hist=[e5, e6], live=[e4, e5] gives [e5, e4] (e6 lost, order broken).
        val t4 = first.copy(id = "e4", startedAt = "2026-03-01T10:00:00Z")
        val t5 = first.copy(id = "e5", startedAt = "2026-03-01T10:00:30Z")
        val t6 = first.copy(id = "e6", startedAt = "2026-03-01T10:01:00Z")
        assertEquals(listOf("e4", "e5", "e6"), AhpParser.mergeDeltaBypassTurns(listOf(t5, t6), listOf(t4, t5), emptySet()).map { it.id })
    }
}
