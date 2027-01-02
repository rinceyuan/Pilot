package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.crypto.TokenCipher
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache
import io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.prewarmPinnedSessionSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * Seeded random scenarios for the pinned-session prewarm and the snapshot cache: the host streams on 2-3 sessions
 * while background prewarms (a separate probe client each, possibly several at once, possibly racing a foreground open
 * of the same session) catch cached snapshots up, the user opens and leaves chats, the host restarts, reconnect answers
 * change (replay / snapshot / missingChat), and the app process restarts (a new client on the same disk cache).
 *
 * Checked: every snapshot put into the memory cache is a consistent (turns, lastServerSeq) pair in some host numbering
 * and never goes back (older numbering, or lower seq in the same one); the foreground chat still shows the host's
 * transcript after background prewarms; before the final opens no replayable cache entry (memory or disk) has a seq
 * from an older numbering the app could not detect; after a final open each session shows exactly the host's
 * transcript.
 *
 * Knobs (run with `--rerun`): PWFUZZ_SEEDS (default 50), PWFUZZ_SEED_START, PWFUZZ_ONLY, PWFUZZ_REPEAT (runs per seed,
 * the first failure counts), PWFUZZ_MINIMIZE (seed), PWFUZZ_TRACE. Report:
 * build/pwfuzz-report.txt.
 */
class PrewarmCacheFuzzTest {

    sealed class Step {
        /** With [gapMs] > 0 the actions stream in the background, [gapMs] apart, while the next steps run. */
        data class Emit(val s: Int, val actions: List<JsonObject>, val batch: Boolean, val gapMs: Long = 0L) : Step() {
            override fun toString() = "Emit(s$s${if (batch) ", batch" else ""}${if (gapMs > 0) ", streamed ${gapMs}ms" else ""}: " +
                "${actions.joinToString { ConnectionFuzzTest.describe(it) }})"
        }
        /** The relay's connect / reconnect tickets take this long (wider races between probes and opens). */
        data class Slow(val ms: Long) : Step()
        /** Foreground open (attach) of session [s]. */
        data class Open(val s: Int) : Step()
        /** The user leaves the chat (the live chat is saved to the cache). */
        object Leave : Step() { override fun toString() = "Leave" }
        /** Background prewarm of session [s], started [delayMs] later; runs alongside the following steps. */
        data class Prewarm(val s: Int, val delayMs: Long) : Step()
        /** Waits for the background prewarms. */
        object Join : Step() { override fun toString() = "Join" }
        data class Mode(val mode: String) : Step()
        object HostDrop : Step() { override fun toString() = "HostDrop" }
        object HostRestart : Step() { override fun toString() = "HostRestart" }
        /** The app process dies and starts again: a new client on the same disk cache. */
        object ProcessRestart : Step() { override fun toString() = "ProcessRestart" }
        data class Pause(val ms: Long) : Step()
    }

    // ---------- scenario generation ----------

    private class Shadow(n: Int) {
        class T(val id: String) { var ended = false; val md = mutableListOf<String>(); val tools = mutableMapOf<String, Boolean>() }
        val turns = List(n) { mutableListOf<T>() }
        var counter = 0

        fun active(s: Int) = turns[s].lastOrNull { !it.ended }

        fun apply(s: Int, a: JsonObject): Boolean {
            val type = a.str("type")
            val tid = a.str("turnId")
            val act = active(s)
            if (type == "chat/turnStarted") {
                if (act != null || turns.any { l -> l.any { it.id == tid } }) return false
                turns[s] += T(tid!!)
                return true
            }
            if (act == null || act.id != tid) return false
            when (type) {
                "chat/responsePart" -> {
                    val pid = (a["part"] as JsonObject).str("id")!!
                    if (pid in act.md) return false
                    act.md += pid
                }
                "chat/delta" -> if (a.str("partId") !in act.md) return false
                "chat/toolCallStart" -> { val c = a.str("toolCallId")!!; if (c in act.tools) return false; act.tools[c] = false }
                "chat/toolCallComplete" -> { val c = a.str("toolCallId")!!; if (act.tools[c] != false) return false; act.tools[c] = true }
                "chat/turnComplete" -> act.ended = true
                else -> return false
            }
            return true
        }

        fun next(s: Int, r: Random): JsonObject {
            val act = active(s) ?: return ConnectionFuzzTest.turnStarted("k$s-t${++counter}", "u$counter")
            val running = act.tools.filterValues { !it }.keys
            val roll = r.nextInt(100)
            return when {
                roll < 20 -> ConnectionFuzzTest.part(act.id, "${act.id}-p${act.md.size + act.tools.size}", word(r))
                roll < 55 && act.md.isNotEmpty() -> ConnectionFuzzTest.delta(act.id, act.md.random(r), word(r))
                roll < 65 -> ConnectionFuzzTest.toolStart(act.id, "${act.id}-c${act.md.size + act.tools.size}")
                roll < 75 && running.isNotEmpty() -> ConnectionFuzzTest.toolDone(act.id, running.random(r))
                roll < 90 -> ConnectionFuzzTest.complete(act.id)
                act.md.isNotEmpty() -> ConnectionFuzzTest.delta(act.id, act.md.random(r), word(r))
                else -> ConnectionFuzzTest.part(act.id, "${act.id}-p${act.md.size + act.tools.size}", word(r))
            }
        }

        private fun word(r: Random) = (1..r.nextInt(1, 4)).map { "abcdefghij"[r.nextInt(10)] }.joinToString("")
    }

    private data class Scenario(val sessions: Int, val steps: List<Step>) {
        override fun toString() = "sessions=$sessions\n    ${steps.joinToString("\n    ")}"
    }

    private fun generate(seed: Long): Scenario {
        val r = Random(seed)
        val n = if (r.nextBoolean()) 2 else 3
        val shadow = Shadow(n)
        val steps = mutableListOf<Step>()
        repeat(r.nextInt(12, 26)) {
            val roll = r.nextInt(100)
            steps += when {
                roll < 34 -> {
                    val s = r.nextInt(n)
                    val batch = r.nextInt(5) == 0
                    val gap = if (!batch && r.nextInt(3) == 0) r.nextLong(5, 40) else 0L
                    val k = if (batch) r.nextInt(2, 4) else if (gap > 0) r.nextInt(2, 7) else r.nextInt(1, 4)
                    Step.Emit(s, List(k) { shadow.next(s, r).also { a -> check(shadow.apply(s, a)) } }, batch, gap)
                }
                roll < 46 -> Step.Open(r.nextInt(n))
                roll < 51 -> Step.Leave
                roll < 70 -> Step.Prewarm(r.nextInt(n), if (r.nextInt(3) == 0) r.nextLong(1, 120) else 0L)
                roll < 75 -> Step.Join
                roll < 81 -> Step.Mode(listOf("replay", "replay", "snapshot", "missingChat")[r.nextInt(4)])
                roll < 85 -> Step.HostDrop
                // One restart at most: the fake counts from 0 again, so two short lifetimes share their seqs and a
                // seq saved in the first is undetectable in the second by any client (no epoch in the protocol).
                roll < 89 -> if (steps.none { it == Step.HostRestart }) Step.HostRestart else Step.HostDrop
                roll < 94 -> Step.ProcessRestart
                roll < 97 -> Step.Pause(r.nextLong(10, 150))
                else -> Step.Slow(listOf(0L, 60L, 200L)[r.nextInt(3)])
            }
        }
        return Scenario(n, steps)
    }

    private fun valid(sc: Scenario): Boolean {
        val shadow = Shadow(sc.sessions)
        return sc.steps.all { st -> st !is Step.Emit || st.actions.all { shadow.apply(st.s, it) } }
    }

    // ---------- views ----------

    private data class PartView(val id: String, val v: String)
    private data class TurnView(val id: String, val active: Boolean, val parts: List<PartView>)

    private fun view(turns: List<ChatTurn>) = turns.map { t ->
        TurnView(t.id, t.isActive, t.parts.map { p ->
            when (p) {
                is ChatPart.Markdown -> PartView(p.id, "m:${p.content}")
                is ChatPart.ToolCall -> PartView(p.id, "tool:${p.status}")
                is ChatPart.Reasoning -> PartView(p.id, "r:${p.content}")
                is ChatPart.InputRequest -> PartView(p.id, "input")
            }
        })
    }

    /** Rebuilds a chat from its static turn and host actions, like the fake host's tracked state. */
    private class Rebuild(s: Int) {
        class P(val kind: String, val text: StringBuilder = StringBuilder(), var done: Boolean = false)
        class T(val id: String) { var ended = false; val parts = LinkedHashMap<String, P>() }
        val static = TurnView("k$s-t0", false, listOf(PartView("k$s-t0-m", "m:hi$s")))
        val turns = mutableListOf<T>()

        fun apply(a: JsonObject) {
            val turn = a.str("turnId")?.let { id -> turns.firstOrNull { it.id == id } }
            when (a.str("type")) {
                "chat/turnStarted" -> if (turn == null) { turns.forEach { it.ended = true }; turns += T(a.str("turnId")!!) }
                "chat/responsePart" -> {
                    val p = a["part"] as JsonObject
                    turn?.parts?.put(p.str("id")!!, P("markdown", StringBuilder(p.str("content").orEmpty())))
                }
                "chat/delta" -> turn?.parts?.get(a.str("partId"))?.text?.append(a.str("content").orEmpty())
                "chat/toolCallStart" -> turn?.parts?.getOrPut(a.str("toolCallId")!!) { P("toolCall") }
                "chat/toolCallComplete" -> turn?.parts?.get(a.str("toolCallId"))?.done = true
                "chat/turnComplete" -> turn?.let { t -> t.ended = true; t.parts.values.filter { it.kind == "toolCall" }.forEach { it.done = true } }
            }
        }

        fun view() = listOf(static) + turns.map { t ->
            TurnView(t.id, !t.ended, t.parts.map { (id, p) ->
                PartView(id, if (p.kind == "markdown") "m:${p.text}" else "tool:${if (p.done) "COMPLETED" else "RUNNING"}")
            })
        }
    }

    /** Simple reversible cipher (the disk cache refuses to write plaintext). */
    private class XorCipher : TokenCipher {
        override fun encrypt(plaintext: String): String =
            Base64.getEncoder().encodeToString(plaintext.toByteArray().map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun decrypt(ciphertext: String): String? = runCatching {
            String(Base64.getDecoder().decode(ciphertext).map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        }.getOrNull()
    }

    // ---------- running ----------

    /** One host numbering: actions from [startSeq] (exclusive) up to [endSeq]. */
    private class Epoch(val startSeq: Long, var endSeq: Long, val actions: List<JsonObject>)

    private class Put(val proc: Int, val uri: String, val snap: CachedSessionSnapshot, val origin: String, val epochAtPut: Int)

    private inner class Run(val seed: Long, val sc: Scenario, val trace: Boolean = System.getenv("PWFUZZ_TRACE") != null) {
        val name = "pw$seed-${System.nanoTime() % 100000}"
        val host = FakeAhpHost(name).apply { trackChatState = true; forgetClientsOnRestart = true; deliverToAllSubscribed = true }
        val sessions = listOf(host.sessions[host.sessionUri]!!) + (2..sc.sessions).map { host.addSession("$name-$it") }
        val http = host.httpClient()
        val diskDir = File("build/pwfuzz-tmp/$name").apply { deleteRecursively(); mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val jobs = CopyOnWriteArrayList<Job>()
        val puts = CopyOnWriteArrayList<Put>()
        val archived = mutableListOf<Epoch>()
        @Volatile var proc = 0
        /** Raised before each host restart: an upper bound for the numbering of anything put since. */
        @Volatile var epochBound = 0
        val log = StringBuilder()
        val violations = mutableListOf<String>()
        var client = newClient()
        /** Foreground session and whether it showed the host's transcript since its last open. */
        var fg: Int? = null
        var fgHealthy = false

        init {
            sessions.forEachIndexed { s, sess -> sess.turns += host.turn("k$s-t0", "hello", "k$s-t0-m" to "hi$s") }
        }

        inner class ObservingCache : LinkedHashMap<String, CachedSessionSnapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSessionSnapshot>?): Boolean =
                size > AhpSessionClient.MAX_CACHED_SESSION_SNAPSHOTS

            override fun put(key: String, value: CachedSessionSnapshot): CachedSessionSnapshot? {
                val origin = Thread.currentThread().stackTrace.asSequence()
                    .filter { it.className.startsWith("io.github.rinceyuan.pilot.network") }
                    .map { it.methodName }
                    .filter { it != "put" && !it.startsWith("invoke") && !it.startsWith("access$") }.take(3).joinToString("<") +
                    "@" + Thread.currentThread().name.take(24)
                puts += Put(proc, key, value, origin, epochBound)
                synchronized(stats) { stats.merge("put by ${origin.substringBefore('<').substringBefore('@')}", 1, Int::plus) }
                if (trace) synchronized(log) { log.append("  [${System.currentTimeMillis() % 100000} put] s${chatIndex(value.chatUri)} seq=${value.lastServerSeq} by $origin\n") }
                return super.put(key, value)
            }
        }

        fun newClient(): AhpSessionClient {
            val c = AhpSessionClient(http, CmcApiClient(http))
            AhpSessionClient::class.java.getDeclaredField("sessionSnapshotCache").apply { isAccessible = true }.set(c, ObservingCache())
            c.snapshotDiskCache = SessionSnapshotDiskCache(cacheDir = diskDir, cipher = XorCipher())
            c.onDiagEvent = { tag, msg ->
                if (trace && tag != "PinnedPrewarm") synchronized(log) { log.append("  [${System.currentTimeMillis() % 100000} $tag] ${msg.take(200)}\n") }
                if (tag == "PinnedPrewarm") {
                    synchronized(log) { log.append("  [$tag] $msg\n") }
                    val kind = msg.substringBefore(' ').let { k ->
                        if (k == "skipped") "skipped: " + msg.substringAfter(": ").replace(Regex("[0-9]+"), "#").take(60) else k
                    }
                    synchronized(stats) { stats.merge("prewarm $kind", 1, Int::plus) }
                }
            }
            return c
        }

        fun uri(s: Int) = sessions[s].sessionUri
        fun chatIndex(chatUri: String?) = sessions.indexOfFirst { it.chatUri == chatUri }

        fun expected(s: Int): List<TurnView> {
            val r = Rebuild(s)
            host.trackedTurns(sessions[s].chatUri).forEach { t ->
                // Rebuilt from host state (it survives restarts) rather than the action logs.
                r.turns += Rebuild.T(t.id).also { c ->
                    c.ended = t.ended
                    t.parts.forEach { (id, p) -> c.parts[id] = Rebuild.P(p.kind, StringBuilder(p.text), p.status == "completed") }
                }
            }
            return r.view()
        }

        fun epochs(): List<Epoch> = archived + Epoch(if (archived.isEmpty()) 100L else 0L, host.serverSeq, host.actionLog.toList())

        /** The chat [s] as of [seq] in numbering [e]. */
        fun stateAt(s: Int, eps: List<Epoch>, e: Int, seq: Long): List<TurnView> {
            val r = Rebuild(s)
            val chat = sessions[s].chatUri
            for ((i, ep) in eps.withIndex()) {
                if (i > e) break
                for (p in ep.actions) {
                    if (p.str("channel") != chat) continue
                    if (i == e && (p["serverSeq"]?.jsonPrimitive?.longOrNull ?: 0L) > seq) continue
                    r.apply(p["action"] as JsonObject)
                }
            }
            return r.view()
        }

        /** Numberings in which [snap] is the chat as of its seq (a replay from that seq would complete it exactly). */
        fun matchingEpochs(snap: CachedSessionSnapshot, eps: List<Epoch> = epochs()): List<Int> {
            val s = chatIndex(snap.chatUri).takeIf { it >= 0 } ?: return emptyList()
            val got = view(snap.turns)
            return eps.indices.filter { e ->
                val ep = eps[e]
                if (snap.lastServerSeq < ep.startSeq || snap.lastServerSeq > ep.endSeq) return@filter false
                val want = stateAt(s, eps, e, snap.lastServerSeq)
                got == want || (snap.turnsNextCursor == TRIMMED_HISTORY_CURSOR && got.size < want.size && want.takeLast(got.size) == got)
            }
        }

        fun describeSnap(snap: CachedSessionSnapshot) =
            "seq=${snap.lastServerSeq} cachedAt=${snap.cachedAtMs} turns=${view(snap.turns)}"

        fun attach(s: Int): Boolean {
            val res = runCatching {
                runBlocking { withTimeout(10_000) { client.attachToSession("gh-token", host.env, uri(s), "Session $s") } }
            }
            res.exceptionOrNull()?.let { log.append("  attach(s$s) threw ${it::class.simpleName}: ${it.message}\n") }
            return res.isSuccess
        }

        /** Waits until the client shows session [s] connected with the host's transcript. */
        fun awaitShows(s: Int, timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val st = client.state.value
                if (st.sessionUri == uri(s) && st.phase == ConnectionPhase.CONNECTED && view(st.turns) == expected(s)) return true
                if (System.currentTimeMillis() > deadline) return false
                Thread.sleep(20)
            }
        }

        fun clearPrewarmBackoffs(s: Int) {
            io.github.rinceyuan.pilot.network.prewarmFailedAtMs.remove(uri(s))
            client.prewarmReplayDroppedAtMs.remove(uri(s))
            prewarmGlobal<MutableMap<String, *>>("hostSlowAtMs").remove(host.env.id)
            prewarmGlobal<MutableMap<String, *>>("prewarmMissingFromSeq").remove(uri(s))
        }

        /** Host emits run here in step order; streamed ones overlap the steps after them. */
        val hostExec: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor()

        fun flushEmits() { hostExec.submit {}.get() }

        fun joinPrewarms() {
            runBlocking { withTimeoutOrNull(40_000) { jobs.toList().joinAll() } ?: log.append("  prewarms did not finish\n") }
            jobs.clear()
        }

        fun checkForeground(where: String) {
            val s = fg ?: return
            if (!fgHealthy) return
            if (!awaitShows(s, 3_000)) {
                val st = client.state.value
                violations += "foreground s$s changed $where: shown=${st.sessionUri} phase=${st.phase}\n" +
                    "    want=${expected(s)}\n    got =${view(st.turns)}"
                fgHealthy = false
            }
        }

        fun exec(step: Step) {
            host.trace += ">> $step"
            when (step) {
                is Step.Emit -> {
                    val chat = sessions[step.s].chatUri
                    val done = hostExec.submit {
                        if (step.batch) host.emitBatch(chat, step.actions)
                        else step.actions.forEach { if (step.gapMs > 0) Thread.sleep(step.gapMs); host.emit(chat, it) }
                    }
                    if (step.gapMs == 0L) done.get()
                }
                is Step.Slow -> host.restDelayMs = step.ms
                is Step.Open -> {
                    val ok = attach(step.s)
                    fg = step.s
                    fgHealthy = ok && awaitShows(step.s, 3_000)
                    if (ok && !fgHealthy) log.append("  open(s${step.s}) did not show the host's transcript at once\n")
                }
                Step.Leave -> { client.unsubscribeCurrent(); fg = null; fgHealthy = false }
                is Step.Prewarm -> {
                    clearPrewarmBackoffs(step.s)
                    val c = client
                    val u = uri(step.s)
                    jobs += scope.launch {
                        if (step.delayMs > 0) delay(step.delayMs)
                        val r = runCatching { withTimeout(20_000) { c.prewarmPinnedSessionSnapshot("gh-token", host.env, u) } }
                        synchronized(log) { log.append("  prewarm(s${step.s}) -> ${r.exceptionOrNull()?.let { "threw $it" } ?: r.getOrNull()?.let { "seq=${it.lastServerSeq} turns=${it.turns.size}" }}\n") }
                    }
                }
                Step.Join -> { flushEmits(); joinPrewarms(); checkForeground("after background prewarms") }
                is Step.Mode -> host.reconnectMode = step.mode
                Step.HostDrop -> { host.dropConnection(); fgHealthy = false }
                Step.HostRestart -> {
                    epochBound++
                    val start = epochs().last().startSeq
                    val (lastSeq, log) = host.restart()
                    archived += Epoch(start, lastSeq, log)
                    fgHealthy = false
                }
                Step.ProcessRestart -> processRestart()
                is Step.Pause -> Thread.sleep(step.ms)
            }
        }

        fun processRestart() {
            // The process dies with its prewarms; nothing of it may write the disk cache afterwards.
            val old = client
            old.snapshotDiskCache = null
            jobs.forEach { it.cancel() }
            joinPrewarms()
            old.backfillScope.cancel()
            runCatching { old.closeAllParkedConnections("process death") }
            runCatching { old.closeSocketInternal() }
            // Saves already handed to the disk pool may land.
            Thread.sleep(150)
            sessions.forEach { io.github.rinceyuan.pilot.network.notePrewarmOpenEnded(it.sessionUri) }
            proc++
            client = newClient()
            // What MainViewModel persists and seeds at start.
            client.seedHostSeqResets(old.hostSeqResetAtMs.mapValues { it.value to it.value })
            client.seedPrewarmProbeClientIds(old.prewarmProbeClientIds.toMap())
            fg = null
            fgHealthy = false
        }

        fun checkPuts() {
            val eps = epochs()
            val last = HashMap<String, Triple<Int, Long, Int>>() // uri -> (epoch, seq, proc)
            for (p in puts) {
                if (p.snap.lastServerSeq <= 0L) continue
                // A numbering that had not begun when the snapshot was put cannot be its own.
                val m = matchingEpochs(p.snap, eps).filter { it <= p.epochAtPut }
                if (m.isEmpty()) {
                    val s = chatIndex(p.snap.chatUri)
                    violations += "inconsistent pair put by ${p.origin} (proc ${p.proc}, epoch ${p.epochAtPut}) for s$s: ${describeSnap(p.snap)}\n" +
                        eps.indices.filter { p.snap.lastServerSeq in eps[it].startSeq..eps[it].endSeq }
                            .joinToString("\n") { e -> "    host in epoch $e at that seq: ${stateAt(s, eps, e, p.snap.lastServerSeq)}" }
                    continue
                }
                val e = m.max()
                val prev = last[p.uri]?.takeIf { it.third == p.proc }
                if (prev != null && (e < prev.first || (e == prev.first && p.snap.lastServerSeq < prev.second))) {
                    violations += "cache went back by ${p.origin} for s${chatIndex(p.snap.chatUri)}: (epoch ${prev.first}, seq ${prev.second}) -> (epoch $e, seq ${p.snap.lastServerSeq})"
                }
                last[p.uri] = Triple(e, p.snap.lastServerSeq, p.proc)
            }
        }

        /** Before the final opens: a replayable entry from an older numbering must be detectably so. */
        fun checkCacheBeforeFinal() {
            val eps = epochs()
            for (s in sessions.indices) {
                val mem = client.getCachedSessionSnapshot(uri(s))
                val disk = client.snapshotDiskCache?.load(uri(s))?.let { d ->
                    val resetAt = client.hostSeqResetAtMs[d.envId]
                    if (resetAt != null && d.lastServerSeq > 0L && d.cachedAtMs < resetAt) d.copy(lastServerSeq = 0L) else d
                }
                for ((where, snap) in listOf("memory" to mem, "disk" to disk)) {
                    if (snap == null || snap.lastServerSeq <= 0L) continue
                    val m = matchingEpochs(snap, eps)
                    if (m.isEmpty()) {
                        violations += "inconsistent $where cache for s$s before the final open: ${describeSnap(snap)}"
                    } else if (eps.lastIndex !in m && snap.lastServerSeq <= host.serverSeq) {
                        violations += "$where cache for s$s holds a seq from numbering ${m.max()} the host no longer uses (now ${eps.lastIndex}, host seq ${host.serverSeq}): ${describeSnap(snap)}"
                    }
                }
            }
        }

        fun run(): String? = try {
            // Each session opened once (cached when the next one opens), then the scenario.
            for (s in sessions.indices) attach(s)
            fg = sessions.lastIndex
            fgHealthy = awaitShows(sessions.lastIndex, 3_000)
            sc.steps.forEach(::exec)
            flushEmits()
            joinPrewarms()
            checkForeground("after the last step")
            checkPuts()
            checkCacheBeforeFinal()
            for (s in sessions.indices) {
                host.trace += ">> final Open(s$s)"
                var ok = attach(s)
                if (!ok) ok = attach(s)
                val shows = awaitShows(s, 5_000)
                Thread.sleep(150)
                val st = client.state.value
                val got = view(st.turns)
                val leaked = got.filter { !it.id.startsWith("k$s-") }.map { it.id }
                if (!shows || got != expected(s) || leaked.isNotEmpty()) {
                    violations += "final open of s$s (attach ok=$ok): phase=${st.phase} shown=${st.sessionUri} err=${st.errorMessage}\n" +
                        "    leaked=$leaked\n    want=${expected(s)}\n    got =$got"
                    break
                }
            }
            if (violations.isEmpty()) null
            else violations.joinToString("\n  ") + "\n" + log +
                (if (trace) "  puts:\n    ${puts.joinToString("\n    ") { "p${it.proc} e${it.epochAtPut} ${it.origin} s${chatIndex(it.snap.chatUri)} ${describeSnap(it.snap)}" }}\n" +
                    "  trace:\n    ${host.trace.joinToString("\n    ")}\n" else "")
        } finally {
            hostExec.shutdownNow()
            jobs.forEach { it.cancel() }
            scope.cancel()
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            client.backfillScope.cancel()
            host.close()
            diskDir.deleteRecursively()
        }
    }

    private fun runScenario(seed: Long, sc: Scenario, trace: Boolean = System.getenv("PWFUZZ_TRACE") != null): String? =
        Run(seed, sc, trace).run()

    private fun envLong(name: String): Long? = System.getenv(name)?.toLongOrNull()

    @Test
    fun randomPrewarmScenarios_keepTheCacheConsistentAndEndWithTheHostsTranscript() {
        envLong("PWFUZZ_MINIMIZE")?.let { minimize(it); return }
        val seeds = envLong("PWFUZZ_ONLY")?.let { listOf(it) }
            ?: (envLong("PWFUZZ_SEED_START") ?: 1L).let { start -> (start until start + (envLong("PWFUZZ_SEEDS") ?: 50L)).toList() }
        val failures = mutableListOf<String>()
        val started = System.currentTimeMillis()
        val repeat = envLong("PWFUZZ_REPEAT")?.toInt() ?: 1
        for (seed in seeds) {
            val sc = generate(seed)
            val f = (1..repeat).firstNotNullOfOrNull { runScenario(seed, sc) } ?: continue
            failures += "seed $seed\n  $sc\n  $f"
        }
        val report = "ran ${seeds.size} scenarios in ${System.currentTimeMillis() - started} ms; ${failures.size} failed\n" +
            stats.entries.sortedBy { it.key }.joinToString("\n", postfix = "\n\n") { "  ${it.key}: ${it.value}" } +
            failures.joinToString("\n\n")
        File("build").mkdirs()
        File("build/pwfuzz-report.txt").writeText(report)
        assertTrue(report, failures.isEmpty())
    }

    /**
     * Fixed (found by seed 133): re-opening the chat on screen while the previous open's re-authentication is still
     * unanswered left the chat shown as CONNECTED but unsubscribed: live actions never arrived again, and session
     * echoes still moved the seq, so the cached (turns, seq) pair skipped the missed chat actions for good.
     *
     * The re-open's unsubscribeCurrent() queued its `unsubscribe` and `activeClientRemoved` notifications in the still
     * open auth gap (rpcNotify -> queueIfAuthGap). rpcCallOnce("reconnect") then opened a new gap and sent the
     * reconnect at once, ahead of that queue; the late answer to the first authenticate no longer closed the gap (other
     * generation), so the host received the stale unsubscribes after the reconnect that re-subscribed the chat. Now a
     * reconnect waits for the earlier gap (its authenticate delivers the queue) first.
     */
    @Test
    fun bug_reopeningWhileTheLastReauthIsPending_unsubscribesTheChatOnScreen() {
        val host = FakeAhpHost("reauth-gap").apply { trackChatState = true; deliverToAllSubscribed = true }
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        val second = host.addSession("reauth-gap-2")
        try {
            host.snapshotTurns += host.turn("t0", "hello", "t0-m" to "hi")
            second.turns += host.turn("u0", "hello", "u0-m" to "hi")
            runBlocking {
                withTimeout(10_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "A") }
                withTimeout(10_000) { client.attachToSession("gh-token", host.env, second.sessionUri, "B") }
                // Back to A by a hot incremental replay: reconnect, then an authenticate the attach does not wait for.
                host.answerDelay = { method, _ -> if (method == "authenticate") 400L else null }
                withTimeout(10_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "A") }
                withTimeout(10_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "A") }
                host.answerDelay = null
                delay(1_500)
            }
            host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("t1", "go"))
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline && client.state.value.turns.none { it.id == "t1" }) Thread.sleep(20)
            val st = client.state.value
            assertTrue(
                "the chat on screen (phase=${st.phase}) got no live action: ${st.turns.map { it.id }}\n" +
                    host.trace.joinToString("\n"),
                st.turns.any { it.id == "t1" }
            )
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    private fun minimize(seed: Long) {
        var sc = generate(seed)
        val out = StringBuilder("minimizing seed $seed (${sc.steps.size} steps)\n")
        fun fails(c: Scenario, tries: Int = 3) = valid(c) && (1..tries).any { runScenario(seed, c) != null }
        if (!fails(sc, tries = 6)) {
            File("build/pwfuzz-report.txt").writeText("$out does not fail reliably\n")
            return
        }
        var chunk = maxOf(1, sc.steps.size / 2)
        while (chunk >= 1) {
            var i = 0
            var removed = false
            while (i < sc.steps.size) {
                val cand = sc.copy(steps = sc.steps.take(i) + sc.steps.drop(i + chunk))
                if (cand != sc && fails(cand)) { sc = cand; removed = true } else i += chunk
            }
            if (!removed) chunk /= 2
        }
        var progress = true
        while (progress) {
            progress = false
            loop@ for ((si, st) in sc.steps.withIndex()) {
                if (st !is Step.Emit || st.actions.size < 2) continue
                for (ai in st.actions.indices) {
                    val cand = sc.copy(steps = sc.steps.toMutableList().also { it[si] = st.copy(actions = st.actions.filterIndexed { k, _ -> k != ai }) })
                    if (fails(cand)) { sc = cand; progress = true; break@loop }
                }
            }
        }
        var failure: String? = null
        var failedRuns = 0
        repeat(10) { runScenario(seed, sc, trace = true)?.let { f -> failure = failure ?: f; failedRuns++ } }
        out.append("fails in $failedRuns of 10 runs\nminimal ($sc)\n\n$failure\n")
        File("build").mkdirs()
        File("build/pwfuzz-report.txt").writeText(out.toString())
    }

    companion object {
        private val stats = java.util.TreeMap<String, Int>()

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

        @Suppress("UNCHECKED_CAST")
        private fun <T> prewarmGlobal(name: String): T =
            Class.forName("io.github.rinceyuan.pilot.network.PinnedSessionPrewarmerKt").getDeclaredField(name)
                .apply { isAccessible = true }.get(null) as T
    }
}
