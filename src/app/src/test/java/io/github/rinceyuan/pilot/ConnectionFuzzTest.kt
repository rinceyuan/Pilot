package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.LiveSessionState
import io.github.rinceyuan.pilot.network.attachToSession
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * Seeded random scenarios against [FakeAhpHost]: the host streams turns on two sessions while the client attaches,
 * switches, loses its socket, sleeps and reattaches under random reconnect answers and duplicate deliveries. At the
 * end each session's transcript on the phone must equal the host's.
 *
 * Environment knobs (for investigating; run with `--rerun`): FUZZ_SEEDS (count, default 60), FUZZ_SEED_START,
 * FUZZ_ONLY (one seed), FUZZ_MINIMIZE (seed to reduce to a minimal step list), FUZZ_TRACE (host-side trace in the
 * report), FUZZ_SETTLE / FUZZ_SETTLE_ATTACH_ONLY (wait for in-flight actions before client steps; by default they race). The report is written
 * to build/fuzz-report.txt.
 */
class ConnectionFuzzTest {

    sealed class Step {
        data class Emit(val s: Int, val actions: List<JsonObject>, val batch: Boolean) : Step() {
            override fun toString() = "Emit(s$s${if (batch) ", batch" else ""}: ${actions.joinToString { describe(it) }})"
        }
        data class Attach(val s: Int) : Step()
        data class CloseSocket(val preserveResume: Boolean) : Step()
        object ScreenOff : Step() { override fun toString() = "ScreenOff" }
        object SleepCloseAll : Step() { override fun toString() = "SleepCloseAll" }
        data class HostDrop(val forgetRelay: Boolean) : Step()
        data class Mode(val mode: String) : Step()
        /** n > 0: the relay re-sends the current connection's last n frames; 0: it redelivers everything unacked. */
        data class Dup(val n: Int) : Step()
        data class Pause(val ms: Long) : Step()
        /** The host process restarts (seq counts from 0 again, the replay buffer is gone, transcripts survive). */
        object HostRestart : Step() { override fun toString() = "HostRestart" }
        /** The client opens a session on a second host (parking the first host's socket). */
        object OtherHost : Step() { override fun toString() = "OtherHost" }
    }

    // ---------- scenario generation ----------

    /** The host's view while generating: which turn runs and which parts and tools it has. */
    private class Shadow {
        class T(val id: String) { var ended = false; val md = mutableListOf<String>(); val tools = mutableMapOf<String, Boolean>() }
        val turns = List(2) { mutableListOf<T>() }
        var counter = 0

        fun active(s: Int) = turns[s].lastOrNull { !it.ended }

        /** Applies [a] to session [s]; false when the real host could not have sent it. */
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
            val act = active(s) ?: return turnStarted("a${s + 1}-t${++counter}", "u$counter")
            val running = act.tools.filterValues { !it }.keys
            val roll = r.nextInt(100)
            return when {
                roll < 20 -> part(act.id, "${act.id}-p${act.md.size + act.tools.size}", word(r))
                roll < 55 && act.md.isNotEmpty() -> delta(act.id, act.md.random(r), word(r))
                roll < 65 -> toolStart(act.id, "${act.id}-c${act.md.size + act.tools.size}")
                roll < 75 && running.isNotEmpty() -> toolDone(act.id, running.random(r))
                roll < 90 -> complete(act.id)
                act.md.isNotEmpty() -> delta(act.id, act.md.random(r), word(r))
                else -> part(act.id, "${act.id}-p${act.md.size + act.tools.size}", word(r))
            }
        }

        private fun word(r: Random) = (1..r.nextInt(1, 4)).map { "abcdefghij"[r.nextInt(10)] }.joinToString("")
    }

    private fun generate(seed: Long): List<Step> {
        val r = Random(seed)
        val shadow = Shadow()
        val steps = mutableListOf<Step>()
        repeat(r.nextInt(10, 26)) {
            val roll = r.nextInt(100)
            steps += when {
                roll < 42 -> {
                    val s = if (r.nextInt(3) == 0) 1 else 0
                    val batch = r.nextInt(5) == 0
                    val n = if (batch) r.nextInt(2, 5) else r.nextInt(1, 4)
                    Step.Emit(s, List(n) { shadow.next(s, r).also { a -> check(shadow.apply(s, a)) } }, batch)
                }
                roll < 56 -> Step.Attach(r.nextInt(2))
                roll < 62 -> Step.CloseSocket(r.nextBoolean())
                roll < 66 -> Step.ScreenOff
                roll < 70 -> Step.SleepCloseAll
                roll < 76 -> Step.HostDrop(r.nextBoolean())
                roll < 83 -> Step.Mode(listOf("replay", "snapshot", "missingChat")[r.nextInt(3)])
                roll < 89 -> Step.Dup(r.nextInt(0, 5))
                roll < 92 -> Step.HostRestart
                roll < 96 -> Step.OtherHost
                else -> Step.Pause(r.nextLong(20, 200))
            }
        }
        return steps
    }

    private fun valid(steps: List<Step>): Boolean {
        val shadow = Shadow()
        return steps.all { st -> st !is Step.Emit || st.actions.all { shadow.apply(st.s, it) } }
    }

    // ---------- running ----------

    private data class PartView(val id: String, val v: String)
    private data class TurnView(val id: String, val active: Boolean, val parts: List<PartView>)

    private fun view(s: LiveSessionState) = s.turns.map { t ->
        TurnView(t.id, t.isActive, t.parts.map { p ->
            when (p) {
                is ChatPart.Markdown -> PartView(p.id, "m:${p.content}")
                is ChatPart.ToolCall -> PartView(p.id, "tool:${p.status}")
                is ChatPart.Reasoning -> PartView(p.id, "r:${p.content}")
                is ChatPart.InputRequest -> PartView(p.id, "input")
            }
        })
    }

    private inner class Run(
        val steps: List<Step>,
        val trace: Boolean = System.getenv("FUZZ_TRACE") != null,
        /**
         * Lets live actions land before the client acts. Without it nearly every scenario hits the known
         * leave-while-an-action-is-in-flight race (see [bug_leavingWhileAnActionIsInFlight_losesItForGood]).
         */
        val settleBeforeClientSteps: Boolean = System.getenv("FUZZ_SETTLE") != null
    ) {
        // Like the real host after a restart, a reconnect needs a fresh initialize first.
        val host = FakeAhpHost("a").apply { trackChatState = true; forgetClientsOnRestart = true }
        val second = host.addSession("a-2")
        val uris = listOf(host.sessionUri to host.chatUri, second.sessionUri to second.chatUri)
        val hostB by lazy { FakeAhpHost("b").apply { trackChatState = true } }
        /** Host that GitHub API calls reach (the REST endpoints carry no usable host id in JVM tests). */
        @Volatile var routeTo: FakeAhpHost = host
        val http: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "api.github.com") {
                    val t = routeTo
                    chain.proceed(req.newBuilder().url(req.url.newBuilder().scheme("http").host(t.server.hostName).port(t.server.port).build()).build())
                } else chain.proceed(req)
            }
            .build()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val log = StringBuilder()
        val usedHostB get() = steps.any { it == Step.OtherHost }

        init {
            host.snapshotTurns += host.turn("a1-t0", "hello", "a1-t0-m" to "hi")
            second.turns += host.turn("a2-t0", "other", "a2-t0-m" to "second")
        }

        fun expected(s: Int): List<TurnView> {
            val static = if (s == 0) TurnView("a1-t0", false, listOf(PartView("a1-t0-m", "m:hi")))
            else TurnView("a2-t0", false, listOf(PartView("a2-t0-m", "m:second")))
            return listOf(static) + host.trackedTurns(uris[s].second).map { t ->
                TurnView(t.id, !t.ended, t.parts.map { (id, p) ->
                    PartView(id, if (p.kind == "markdown") "m:${p.text}" else "tool:${if (p.status == "completed") "COMPLETED" else "RUNNING"}")
                })
            }
        }

        fun attach(s: Int): Boolean {
            routeTo = host
            val res = runCatching {
                runBlocking { withTimeout(8_000) { client.attachToSession("gh-token", host.env, uris[s].first, "Fake session") } }
            }
            res.exceptionOrNull()?.let { log.append("  attach(s$s) threw ${it::class.simpleName}: ${it.message}\n") }
            return res.isSuccess
        }

        /** Waits (briefly) until a live subscription shows everything the host sent, so no action is in flight. */
        fun settle() {
            val deadline = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < deadline) {
                val st = client.state.value
                val s = uris.indexOfFirst { it.first == st.sessionUri }
                if (s < 0 || !client.isConnectedToHost(host.env.id) || view(st) == expected(s)) return
                Thread.sleep(10)
            }
        }

        fun exec(step: Step) {
            val settles = if (System.getenv("FUZZ_SETTLE_ATTACH_ONLY") != null) step is Step.Attach
                else step !is Step.Emit && step !is Step.Mode
            if (settleBeforeClientSteps && settles) settle()
            host.trace += ">> $step"
            when (step) {
                is Step.Emit -> if (step.batch) host.emitBatch(uris[step.s].second, step.actions)
                    else step.actions.forEach { host.emit(uris[step.s].second, it) }
                is Step.Attach -> attach(step.s)
                is Step.CloseSocket -> client.closeSocketInternal(preserveAwpsResume = step.preserveResume)
                Step.ScreenOff -> client.suspendForScreenOff()
                Step.SleepCloseAll -> { client.closeAllParkedConnections("fuzz sleep"); client.closeSocketInternal() }
                is Step.HostDrop -> { host.dropConnection(); if (step.forgetRelay) host.forgetRelayConnections() }
                is Step.Mode -> host.reconnectMode = step.mode
                is Step.Dup -> if (step.n > 0) host.resendRecentOnCurrent(step.n) else host.redeliverUnacked()
                is Step.Pause -> Thread.sleep(step.ms)
                Step.HostRestart -> host.restart()
                Step.OtherHost -> {
                    routeTo = hostB
                    runCatching {
                        runBlocking { withTimeout(8_000) { client.attachToSession("gh-token", hostB.env, hostB.sessionUri, "Host B") } }
                    }.exceptionOrNull()?.let { log.append("  attach(host b) threw ${it::class.simpleName}: ${it.message}\n") }
                }
            }
        }

        /** Null when both sessions end up showing the host's transcript. */
        fun run(): String? = try {
            attach(0)
            steps.forEach(::exec)
            var failure: String? = null
            for (s in listOf(0, 1)) {
                if (settleBeforeClientSteps) settle()
                host.trace += ">> final Attach(s=$s)"
                var ok = attach(s)
                if (!ok) ok = attach(s)
                val want = expected(s)
                val deadline = System.currentTimeMillis() + 5_000
                var got: List<TurnView>
                var st: LiveSessionState
                while (true) {
                    st = client.state.value
                    got = view(st)
                    val settled = st.sessionUri == uris[s].first && st.phase == ConnectionPhase.CONNECTED && got == want
                    if (settled) {
                        // Quiet: late duplicates or leaks must not change it afterwards.
                        Thread.sleep(250)
                        st = client.state.value
                        got = view(st)
                        break
                    }
                    if (System.currentTimeMillis() > deadline) break
                    Thread.sleep(25)
                }
                val foreignPrefix = if (s == 0) "a2-" else "a1-"
                val leaked = got.filter { it.id.startsWith(foreignPrefix) }.map { it.id }
                if (st.sessionUri != uris[s].first || st.phase != ConnectionPhase.CONNECTED || got != want || leaked.isNotEmpty()) {
                    failure = "session s$s (attach ok=$ok): phase=${st.phase} shown=${st.sessionUri} err=${st.errorMessage}\n" +
                        "  leaked=$leaked\n  want=$want\n  got =$got\n$log" +
                        (if (trace) "  trace:\n    ${host.trace.joinToString("\n    ")}\n" else "")
                    break
                }
            }
            failure
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
            if (usedHostB) hostB.close()
        }
    }

    private fun runSteps(steps: List<Step>): String? = Run(steps).run()

    private fun envLong(name: String): Long? = System.getenv(name)?.toLongOrNull()

    @Test
    fun randomScenarios_endWithTheHostsTranscript() {
        envLong("FUZZ_MINIMIZE")?.let { minimize(it); return }
        val seeds = envLong("FUZZ_ONLY")?.let { listOf(it) }
            ?: (envLong("FUZZ_SEED_START") ?: 1L).let { start -> (start until start + (envLong("FUZZ_SEEDS") ?: 60L)).toList() }
        val failures = mutableListOf<String>()
        val started = System.currentTimeMillis()
        for (seed in seeds) {
            val steps = generate(seed)
            val f = runSteps(steps) ?: continue
            failures += "seed $seed\n  steps=${steps.joinToString("\n    ", "\n    ")}\n  $f"
        }
        val report = "ran ${seeds.size} scenarios in ${System.currentTimeMillis() - started} ms; ${failures.size} failed\n\n" +
            failures.joinToString("\n\n")
        File("build").mkdirs()
        File("build/fuzz-report.txt").writeText(report)
        assertTrue(report, failures.isEmpty())
    }

    /** Runs [steps] without settling [times] times; returns the failures (the races below are timing dependent). */
    private fun failuresOf(steps: List<Step>, times: Int = 10): List<String> =
        (1..times).mapNotNull { Run(steps, trace = true, settleBeforeClientSteps = false).run() }

    private fun streamingBurst(): List<JsonObject> =
        listOf(turnStarted("a1-t1", "go"), part("a1-t1", "a1-t1-p0", "e")) + (1..20).map { delta("a1-t1", "a1-t1-p0", "$it,") }

    /**
     * Fixed: re-opening (or leaving) a chat while a live action is being applied loses that action for good. The
     * socket thread records an action's serverSeq (handleActionParams / the batch path of handleEnvelope call
     * updateServerSeq) before the action reaches _state; cacheCurrentSessionSnapshot, run by unsubscribeCurrent on
     * the attach thread, reads _state.turns and then lastSeenServerSeq, so the cached (turns, seq) pair can claim an
     * action its turns lack. tryHotIncrementalReplay restores those turns and replays from that seq: the action is
     * never sent again (minimal seed: 1 step, failed 7 of 10 runs).
     */
    @Test
    fun bug_leavingWhileAnActionIsInFlight_losesItForGood() {
        val failures = failuresOf(listOf(Step.Emit(0, streamingBurst(), batch = false)))
        assertTrue("${failures.size} of 10 runs lost streamed text:\n${failures.firstOrNull()}", failures.isEmpty())
    }

    /**
     * Fixed: dropping the socket (closeSocketInternal, also used by screen-off sleep) while a frame is being handled
     * loses that frame's action for good. The frame passed the `webSocket === ws` check and was acked, its serverSeq
     * is recorded, and then the action is dropped because closeSocketInternal already cleared currentChatUri
     * (handleActionParams: `channel == currentChatUri` is false). The next attach reconnects from that seq and the
     * host never replays it.
     */
    @Test
    fun bug_closingTheSocketWhileAnActionIsInFlight_losesItForGood() {
        val failures = failuresOf(listOf(Step.Emit(0, streamingBurst(), batch = false), Step.CloseSocket(preserveResume = false)))
        assertTrue("${failures.size} of 10 runs lost streamed text:\n${failures.firstOrNull()}", failures.isEmpty())
    }

    /** Greedy reduction of a failing seed into build/fuzz-report.txt. */
    private fun minimize(seed: Long) {
        var steps = generate(seed)
        val out = StringBuilder("minimizing seed $seed (${steps.size} steps)\n")
        // Timing-dependent failures: a candidate still fails when any of a few runs does.
        fun fails(c: List<Step>, tries: Int = 3) = valid(c) && (1..tries).any { runSteps(c) != null }
        if (!fails(steps, tries = 8)) {
            File("build/fuzz-report.txt").writeText("$out does not fail reliably\n")
            return
        }
        var chunk = maxOf(1, steps.size / 2)
        while (chunk >= 1) {
            var i = 0
            var removed = false
            while (i < steps.size) {
                val cand = steps.take(i) + steps.drop(i + chunk)
                if (cand != steps && fails(cand)) { steps = cand; removed = true } else i += chunk
            }
            if (!removed) chunk /= 2
        }
        // Single emitted actions inside a step.
        var progress = true
        while (progress) {
            progress = false
            loop@ for ((si, st) in steps.withIndex()) {
                if (st !is Step.Emit || st.actions.size < 2) continue
                for (ai in st.actions.indices) {
                    val cand = steps.toMutableList().also { it[si] = st.copy(actions = st.actions.filterIndexed { k, _ -> k != ai }) }
                    if (fails(cand)) { steps = cand; progress = true; break@loop }
                }
            }
        }
        var failure: String? = null
        var failedRuns = 0
        repeat(10) { runSteps(steps)?.let { f -> failure = failure ?: f; failedRuns++ } }
        out.append("fails in $failedRuns of 10 runs\n")
        out.append("minimal (${steps.size} steps):\n    ${steps.joinToString("\n    ")}\n\n$failure\n")
        File("build").mkdirs()
        File("build/fuzz-report.txt").writeText(out.toString())
    }

    companion object {
        private fun JsonObject.str(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content

        fun describe(a: JsonObject): String = when (a.str("type")) {
            "chat/turnStarted" -> "start ${a.str("turnId")}"
            "chat/responsePart" -> (a["part"] as JsonObject).let { "part ${it.str("id")}='${it.str("content")}'" }
            "chat/delta" -> "delta ${a.str("partId")}+'${a.str("content")}'"
            "chat/toolCallStart" -> "tool ${a.str("toolCallId")}"
            "chat/toolCallComplete" -> "toolDone ${a.str("toolCallId")}"
            "chat/turnComplete" -> "complete ${a.str("turnId")}"
            else -> a.toString()
        }

        fun turnStarted(id: String, user: String) = buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", id)
            putJsonObject("message") { put("text", user) }
        }

        fun part(turn: String, id: String, content: String) = buildJsonObject {
            put("type", "chat/responsePart"); put("turnId", turn)
            putJsonObject("part") { put("kind", "markdown"); put("id", id); put("content", content) }
        }

        fun delta(turn: String, partId: String, chunk: String) = buildJsonObject {
            put("type", "chat/delta"); put("turnId", turn); put("partId", partId); put("content", chunk)
        }

        fun toolStart(turn: String, callId: String) = buildJsonObject {
            put("type", "chat/toolCallStart"); put("turnId", turn); put("toolCallId", callId); put("toolName", "bash")
        }

        fun toolDone(turn: String, callId: String) = buildJsonObject {
            put("type", "chat/toolCallComplete"); put("turnId", turn); put("toolCallId", callId)
            putJsonObject("result") { put("success", true) }
        }

        fun complete(turn: String) = buildJsonObject { put("type", "chat/turnComplete"); put("turnId", turn) }
    }
}
