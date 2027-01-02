package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.LiveSessionState
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.awaitUserMessageAck
import io.github.rinceyuan.pilot.network.cancelPendingMessage
import io.github.rinceyuan.pilot.network.cancelTurn
import io.github.rinceyuan.pilot.network.completeInputRequest
import io.github.rinceyuan.pilot.network.confirmToolCall
import io.github.rinceyuan.pilot.network.reorderQueuedMessages
import io.github.rinceyuan.pilot.network.sendUserMessage
import io.github.rinceyuan.pilot.network.syncDraftToHost
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * Seeded random scenarios in which the user acts while the host runs turns, asks for tool approvals and asks
 * questions on two sessions, and the client attaches, switches, loses its socket, sleeps and reattaches under random
 * reconnect answers and relay duplicates. User actions (send / steer / queue, approve, deny, answer, cancel the turn,
 * withdraw a pending message, reorder the queue, sync the draft) are issued at random moments, also while an attach
 * is still connecting. [FakeAhpHost.validateClientActions] makes the host judge each arriving action like the real one.
 *
 * Invariants, once the client's own retries settled:
 * - an action the client reports as sent reaches the host exactly once, on the chat shown when it was issued (an
 *   approval / answer / cancel that never arrived is tolerated only while the phone still offers it again);
 * - an action reported as not sent never reaches the host;
 * - no action reaches a chat other than the one shown;
 * - no approval / answer reaches the host for a tool / question that is not pending there;
 * - each session's final transcript and pending messages on the phone equal the host's.
 *
 * Failures fully explained by a known bug still open (see Run.classifyTranscript) are tagged [known:...] and
 * listed in the report without failing the run (FUZZ_STRICT fails on them too); anything else fails it.
 *
 * Environment knobs (run with `--rerun`): FUZZ_SEEDS (count, default 45), FUZZ_SEED_START, FUZZ_ONLY (one seed),
 * FUZZ_MINIMIZE (seed to reduce to a minimal step list, FUZZ_MINIMIZE_TAG keeps a failure category), FUZZ_TRACE (host
 * trace in the report), FUZZ_STRICT. The report is written to build/user-action-fuzz-report.txt.
 */
class UserActionFuzzTest {

    enum class UserKind { SEND, STEER, APPROVE, DENY, ANSWER, CANCEL, CANCEL_PENDING, DRAFT, REORDER }

    sealed class Step {
        /** The host advances session [s] by up to [n] actions (chosen from its state with [seed]). */
        data class Host(val s: Int, val n: Int, val seed: Long) : Step()
        /** Opens session [s]; [async] leaves it connecting while the next steps run. */
        data class Attach(val s: Int, val async: Boolean = false) : Step()
        data class CloseSocket(val preserveResume: Boolean) : Step()
        object ScreenOff : Step() { override fun toString() = "ScreenOff" }
        object SleepCloseAll : Step() { override fun toString() = "SleepCloseAll" }
        data class HostDrop(val forgetRelay: Boolean) : Step()
        data class Mode(val mode: String) : Step()
        /** n > 0: the relay re-sends the current connection's last n frames; 0: it redelivers everything unacked. */
        data class Dup(val n: Int) : Step()
        data class Pause(val ms: Long) : Step()
        object HostRestart : Step() { override fun toString() = "HostRestart" }
        /** The user acts on what the phone shows; [pick] chooses among the candidates (tools, questions, ...). */
        data class User(val kind: UserKind, val pick: Int = 0) : Step()
    }

    // ---------- scenario generation ----------

    private val userWeights = listOf(
        UserKind.SEND to 20, UserKind.STEER to 8, UserKind.APPROVE to 18, UserKind.DENY to 6, UserKind.ANSWER to 14,
        UserKind.CANCEL to 7, UserKind.CANCEL_PENDING to 8, UserKind.DRAFT to 7, UserKind.REORDER to 5
    )

    private fun userKind(r: Random): UserKind {
        var roll = r.nextInt(userWeights.sumOf { it.second })
        for ((k, w) in userWeights) { if (roll < w) return k; roll -= w }
        return UserKind.SEND
    }

    private fun generate(seed: Long): List<Step> {
        val r = Random(seed)
        val steps = mutableListOf<Step>()
        repeat(r.nextInt(12, 28)) {
            val roll = r.nextInt(100)
            steps += when {
                roll < 34 -> Step.Host(if (r.nextInt(3) == 0) 1 else 0, r.nextInt(2, 7), r.nextLong())
                roll < 45 -> Step.Attach(r.nextInt(2), async = r.nextInt(3) == 0)
                roll < 74 -> Step.User(userKind(r), r.nextInt(1000))
                roll < 78 -> Step.CloseSocket(r.nextBoolean())
                roll < 80 -> Step.ScreenOff
                roll < 82 -> Step.SleepCloseAll
                roll < 86 -> Step.HostDrop(r.nextBoolean())
                roll < 90 -> Step.Mode(listOf("replay", "snapshot", "missingChat")[r.nextInt(3)])
                roll < 94 -> Step.Dup(r.nextInt(0, 5))
                // At most one restart: after a second one both new processes count serverSeq from 0, and a seq cached
                // in the first cannot be told from the second's (no epoch in AHP); that is not about user actions.
                roll < 96 && Step.HostRestart !in steps -> Step.HostRestart
                else -> Step.Pause(r.nextLong(20, 300))
            }
            // Like the app's automatic reconnect, a lost connection is usually reopened soon.
            val disruptive = steps.last().let { it is Step.CloseSocket || it is Step.HostDrop || it == Step.ScreenOff || it == Step.SleepCloseAll || it == Step.HostRestart }
            if (disruptive && r.nextInt(10) < 6) steps += Step.Attach(r.nextInt(2), async = r.nextInt(3) == 0)
        }
        return steps
    }

    // ---------- views ----------

    private data class PartView(val id: String, val v: String)
    private data class TurnView(val id: String, val active: Boolean, val parts: List<PartView>)
    private data class ChatView(val turns: List<TurnView>, val pending: List<String>)

    private fun view(s: LiveSessionState) = ChatView(
        s.turns.map { t ->
            TurnView(t.id, t.isActive, t.parts.map { p ->
                when (p) {
                    is ChatPart.Markdown -> PartView(p.id, "m:${p.content}")
                    is ChatPart.ToolCall -> PartView(p.id, "tool:${p.status}")
                    is ChatPart.Reasoning -> PartView(p.id, "r:${p.content}")
                    is ChatPart.InputRequest -> PartView(p.id, "input:${p.request.response ?: "pending"}")
                }
            })
        },
        s.pendingMessages.map { "${it.kind}:${it.id}" }
    )

    /** A user action as issued, and what the client reported about it. */
    private class Rec(val n: Int, val kind: UserKind, val key: String, val shownBefore: String?) {
        @Volatile var shownAfter: String? = null
        /** true = reported sent, false = reported not sent, null = no report (draft) or not settled. */
        @Volatile var reported: Boolean? = null
        @Volatile var detail: String? = null
        @Volatile var settled = false
        /** The client said it could not confirm delivery (composer restored with a "may have arrived" hint). */
        @Volatile var unsure = false
        override fun toString() = "#$n $kind key=$key shown=${shownBefore?.substringAfterLast('/')}" +
            "${if (shownAfter != shownBefore) "->${shownAfter?.substringAfterLast('/')}" else ""} reported=$reported" +
            (detail?.let { " ($it)" } ?: "")
    }

    private inner class Run(val steps: List<Step>, val trace: Boolean = System.getenv("FUZZ_TRACE") != null) {
        val host = FakeAhpHost("a").apply { trackChatState = true; validateClientActions = true; forgetClientsOnRestart = true }
        val second = host.addSession("a-2")
        val uris = listOf(host.sessionUri to host.chatUri, second.sessionUri to second.chatUri)
        val hostSessions = listOf(host.sessions[host.sessionUri]!!, second)
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        val log = StringBuilder()
        val recs = CopyOnWriteArrayList<Rec>()
        val background = CopyOnWriteArrayList<Thread>()
        /** Turns the user cancelled (no further approvals are picked there). */
        val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var attachThread: Thread? = null
        val resyncChats = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var hostCounter = 0

        init {
            host.snapshotTurns += host.turn("a1-t0", "hello", "a1-t0-m" to "hi")
            second.turns += host.turn("a2-t0", "other", "a2-t0-m" to "second")
            if (trace) client.onDiagEvent = { _, msg -> host.trace += "  client: $msg" }
            // Like MainViewModel, a refused optimistic action (approval, answer) reloads the chat; its final attach
            // stands in for that reload.
            client.onOptimisticActionRejected = { client.state.value.chatUri?.let { resyncChats += it } }
        }

        fun expected(s: Int): ChatView = host.locked {
            val static = if (s == 0) TurnView("a1-t0", false, listOf(PartView("a1-t0-m", "m:hi")))
            else TurnView("a2-t0", false, listOf(PartView("a2-t0-m", "m:second")))
            val sess = hostSessions[s]
            ChatView(
                listOf(static) + sess.tracked.map { t ->
                    TurnView(t.id, !t.ended, t.parts.map { (id, p) ->
                        PartView(id, when (p.kind) {
                            "markdown" -> "m:${p.text}"
                            "inputRequest" -> "input:${p.status}"
                            else -> "tool:" + when (p.status) {
                                "pending-confirmation" -> ToolCallStatus.PENDING_CONFIRMATION
                                "completed" -> ToolCallStatus.COMPLETED
                                "cancelled" -> ToolCallStatus.CANCELLED
                                else -> ToolCallStatus.RUNNING
                            }
                        })
                    })
                },
                sess.pending.filter { it.kind == "steering" }.map { "steering:${it.id}" } +
                    sess.pending.filter { it.kind != "steering" }.map { "${it.kind}:${it.id}" }
            )
        }

        fun joinAttach() {
            attachThread?.join(10_000)
            attachThread = null
        }

        fun attach(s: Int, reload: Boolean = false): Boolean {
            val res = runCatching {
                runBlocking {
                    withTimeout(8_000) { client.attachToSession("gh-token", host.env, uris[s].first, "Fake session", reloadFullHistory = reload) }
                }
            }
            res.exceptionOrNull()?.let { log.append("  attach(s$s) threw ${it::class.simpleName}: ${it.message}\n") }
            return res.isSuccess
        }

        /** Host actions for session [s] from its current state (called on the host lock). */
        fun plan(s: Int, r: Random): List<JsonObject> {
            val sess = hostSessions[s]
            val prefix = "a${s + 1}-h"
            val active = sess.tracked.lastOrNull { !it.ended }
            if (active == null) {
                val next = sess.pending.firstOrNull()
                return when {
                    next != null -> listOf(buildJsonObject {
                        put("type", "chat/turnStarted"); put("turnId", "$prefix${++hostCounter}")
                        put(if (next.kind == "steering") "steeringMessageId" else "queuedMessageId", next.id)
                        putJsonObject("message") { put("text", next.text) }
                    })
                    r.nextInt(3) == 0 -> listOf(ConnectionFuzzTest.turnStarted("$prefix${++hostCounter}", "cli"))
                    else -> emptyList()
                }
            }
            val parts = active.parts
            // The host waits for the user's approval / answer.
            if (parts.values.any { it.status == "pending-confirmation" || (it.kind == "inputRequest" && it.status == "pending") }) return emptyList()
            val md = parts.filterValues { it.kind == "markdown" }.keys.toList()
            val running = parts.filterValues { it.kind == "toolCall" && it.status == "running" }.keys.toList()
            val steering = sess.pending.firstOrNull { it.kind == "steering" }
            val id = "${active.id}-${++hostCounter}"
            fun word() = (1..r.nextInt(1, 4)).map { "abcdefghij"[r.nextInt(10)] }.joinToString("")
            val roll = r.nextInt(100)
            return when {
                roll < 12 -> listOf(ConnectionFuzzTest.part(active.id, id, word()))
                roll < 30 && md.isNotEmpty() -> listOf(ConnectionFuzzTest.delta(active.id, md.random(r), word()))
                roll < 50 -> listOf(ConnectionFuzzTest.toolStart(active.id, id)) +
                    if (r.nextInt(4) > 0) listOf(toolReady(active.id, id)) else emptyList()
                roll < 60 && running.isNotEmpty() -> listOf(ConnectionFuzzTest.toolDone(active.id, running.random(r)))
                roll < 72 -> listOf(inputRequested(active.id, id))
                roll < 78 && steering != null -> listOf(buildJsonObject {
                    put("type", "chat/pendingMessageRemoved"); put("id", steering.id); put("kind", "steering")
                })
                roll < 90 -> listOf(ConnectionFuzzTest.complete(active.id))
                md.isNotEmpty() -> listOf(ConnectionFuzzTest.delta(active.id, md.random(r), word()))
                else -> listOf(ConnectionFuzzTest.part(active.id, id, word()))
            }
        }

        fun user(step: Step.User, n: Int) {
            val st = client.state.value
            val shown = st.chatUri
            fun <T> pick(list: List<T>): T? = if (list.isEmpty()) null else list[step.pick % list.size]
            val open = st.turns.filter { it.isActive && it.id !in cancelled }
            fun rec(key: String) = Rec(n, step.kind, key, shown).also { recs += it }
            fun done(r: Rec, ok: Boolean?) { r.shownAfter = client.state.value.chatUri; r.reported = ok; r.settled = true }
            when (step.kind) {
                UserKind.SEND, UserKind.STEER -> {
                    val r = rec("u$n")
                    val res = runCatching { client.sendUserMessage(r.key, sendAsSteering = step.kind == UserKind.STEER) }
                    r.shownAfter = client.state.value.chatUri
                    res.onFailure { r.detail = "threw: ${it.message}"; r.reported = false; r.settled = true }
                    res.onSuccess { sent ->
                        background += Thread {
                            val err = runCatching { runBlocking { client.awaitUserMessageAck(sent.pendingAck) } }
                            r.detail = err.getOrNull() ?: err.exceptionOrNull()?.let { "ack threw: $it" }
                            // "Could not confirm" (the chat changed or the reconnect showed nothing) is no verdict.
                            r.unsure = err.getOrNull()?.contains("未能确认") == true
                            r.reported = if (r.unsure) null else err.isSuccess && err.getOrNull() == null
                            r.settled = true
                        }.apply { isDaemon = true; start() }
                    }
                }
                UserKind.APPROVE, UserKind.DENY -> {
                    val (turn, tool) = pick(open.flatMap { t ->
                        t.parts.filterIsInstance<ChatPart.ToolCall>().filter { it.status == ToolCallStatus.PENDING_CONFIRMATION }.map { t.id to it.id }
                    }) ?: return
                    val r = rec(tool)
                    done(r, client.confirmToolCall(turn, tool, approved = step.kind == UserKind.APPROVE))
                }
                UserKind.ANSWER -> {
                    val req = pick(open.flatMap { t -> t.parts.filterIsInstance<ChatPart.InputRequest>().filter { it.request.isPending }.map { it.id } }) ?: return
                    val r = rec(req)
                    done(r, client.completeInputRequest(req, "accept"))
                }
                UserKind.CANCEL -> {
                    val turn = st.activeTurnId?.takeIf { it !in cancelled } ?: return
                    val r = rec(turn)
                    val ok = client.cancelTurn(turn)
                    if (ok) cancelled += turn
                    done(r, ok)
                }
                UserKind.CANCEL_PENDING -> {
                    val p = pick(st.pendingMessages.filter { !it.handedOff }) ?: return
                    val r = rec(p.id)
                    done(r, client.cancelPendingMessage(p.id, p.kind))
                }
                UserKind.DRAFT -> {
                    val r = rec("d$n")
                    client.syncDraftToHost(r.key)
                    done(r, null)
                }
                UserKind.REORDER -> {
                    val queued = st.pendingMessages.filter { it.kind != "steering" }.map { it.id }
                    if (queued.size < 2) return
                    val order = queued.reversed()
                    val r = rec(order.joinToString(","))
                    done(r, client.reorderQueuedMessages(order))
                }
            }
        }

        fun exec(step: Step, n: Int) {
            host.trace += ">> #$n $step"
            when (step) {
                is Step.Host -> {
                    val r = Random(step.seed)
                    repeat(step.n) {
                        host.locked { plan(step.s, r).forEach { host.emit(uris[step.s].second, it) } }
                    }
                }
                is Step.Attach -> {
                    joinAttach()
                    if (step.async) attachThread = Thread { attach(step.s) }.apply { isDaemon = true; start() }
                    else attach(step.s)
                }
                is Step.CloseSocket -> client.closeSocketInternal(preserveAwpsResume = step.preserveResume)
                Step.ScreenOff -> client.suspendForScreenOff()
                Step.SleepCloseAll -> { client.closeAllParkedConnections("fuzz sleep"); client.closeSocketInternal() }
                is Step.HostDrop -> { host.dropConnection(); if (step.forgetRelay) host.forgetRelayConnections() }
                is Step.Mode -> host.reconnectMode = step.mode
                is Step.Dup -> if (step.n > 0) host.resendRecentOnCurrent(step.n) else host.redeliverUnacked()
                is Step.Pause -> Thread.sleep(step.ms)
                Step.HostRestart -> host.restart()
                is Step.User -> user(step, n)
            }
        }

        /** Shows session [s] until the phone matches the host (or 5 s pass), then stays quiet a moment. */
        fun settleOn(s: Int): Pair<LiveSessionState, ChatView> {
            val deadline = System.currentTimeMillis() + 5_000
            while (true) {
                val st = client.state.value
                if (st.sessionUri == uris[s].first && st.phase == ConnectionPhase.CONNECTED && view(st) == expected(s)) {
                    Thread.sleep(300)
                    return client.state.value to expected(s)
                }
                if (System.currentTimeMillis() > deadline) return st to expected(s)
                Thread.sleep(25)
            }
        }

        /** Problems found, each starting with a [category] tag; empty when every invariant holds. */
        fun run(): List<String> = try {
            attach(0)
            steps.forEachIndexed { i, st -> exec(st, i) }
            joinAttach()
            val problems = mutableListOf<String>()
            val finals = HashMap<Int, LiveSessionState>()
            for (s in listOf(0, 1)) {
                host.trace += ">> final Attach(s=$s)"
                val reload = uris[s].second in resyncChats
                if (!attach(s, reload)) attach(s, reload)
                if (s == 0) {
                    // Sends still waiting for their verdict settle now that a chat is connected again.
                    val until = System.currentTimeMillis() + 35_000
                    background.forEach { it.join((until - System.currentTimeMillis()).coerceAtLeast(1)) }
                }
                val (st, want) = settleOn(s)
                finals[s] = st
                val got = view(st)
                if (st.sessionUri != uris[s].first || st.phase != ConnectionPhase.CONNECTED || got != want) {
                    val shownRight = st.sessionUri == uris[s].first && st.phase == ConnectionPhase.CONNECTED
                    val tag = if (shownRight) classifyTranscript(got, want) else "[transcript]"
                    problems += "$tag session s$s: phase=${st.phase} shown=${st.sessionUri} err=${st.errorMessage}\n" +
                        "    want=$want\n    got =$got"
                }
            }
            problems += checkActions(finals)
            for (r in recs) stats.merge("${r.kind}:${when { r.unsure -> "unsure"; r.reported == true -> "sent"; r.reported == false -> "notSent"; else -> "?" }}", 1, Int::plus)
            for (a in host.clientActions.filter { it.type.startsWith("chat/") }) stats.merge("host:${a.type.removePrefix("chat/")}:${if (a.accepted) "ok" else "rejected"}", 1, Int::plus)
            if (problems.isNotEmpty()) {
                problems[0] = problems[0] + "\n  actions:\n    ${recs.joinToString("\n    ")}" +
                    "\n  host arrivals:\n    ${host.clientActions.filter { it.type.startsWith("chat/") }.joinToString("\n    ")}\n$log" +
                    (if (trace) "  trace:\n    ${host.trace.joinToString("\n    ")}\n" else "")
            }
            problems
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }

        /**
         * "[transcript]", or the tag of a known bug still open when it explains the difference:
         * - turn-order: the same turns in another order (see bug_sendRacingAHostTurn_keepsTheOptimisticTurnOutOfOrder).
         * (lost-echo, an accepted send's echo acked and then dropped as the socket closed, is fixed: frames and the
         * socket's close take one lock in AhpSessionClient.)
         */
        fun classifyTranscript(got: ChatView, want: ChatView): String {
            fun sorted(v: ChatView) = v.copy(turns = v.turns.sortedBy { it.id })
            return if (sorted(got) == sorted(want)) "[known:turn-order]" else "[transcript]"
        }
        fun checkActions(finals: Map<Int, LiveSessionState>): List<String> {
            val problems = mutableListOf<String>()
            val arrivals = host.clientActions.toList()
            val acceptedCancels = arrivals.filter { it.type == "chat/turnCancelled" && it.accepted }
            fun family(k: UserKind) = when (k) {
                UserKind.SEND, UserKind.STEER -> "send"
                UserKind.APPROVE, UserKind.DENY -> "confirm"
                else -> k.name
            }
            fun arrivalsOf(family: String, key: String) = arrivals.filter { a ->
                when (family) {
                    "send" -> (a.type == "chat/turnStarted" || a.type == "chat/pendingMessageSet") && a.text == key
                    "confirm" -> a.type == "chat/toolCallConfirmed" && a.key == key
                    "ANSWER" -> a.type == "chat/inputCompleted" && a.key == key
                    "CANCEL" -> a.type == "chat/turnCancelled" && a.key == key
                    "CANCEL_PENDING" -> a.type == "chat/pendingMessageRemoved" && a.key == key
                    "DRAFT" -> a.type == "chat/draftChanged" && a.key == key
                    else -> a.type == "chat/queuedMessagesReordered" && a.key == key
                }
            }
            for ((group, rs) in recs.groupBy { family(it.kind) to it.key }) {
                val (fam, key) = group
                val got = arrivalsOf(fam, key)
                val accepted = got.filter { it.accepted }
                val what = "${rs.joinToString { "#${it.n} ${it.kind}" }} ($key)"
                val shownChats = rs.flatMap { listOf(it.shownBefore, it.shownAfter) }.filterNotNull().toSet()
                got.filter { it.channel !in shownChats }.forEach {
                    problems += "[wrong-chat] $what reached ${it.channel} while $shownChats was shown"
                }
                rs.filter { !it.settled }.forEach { problems += "[unsettled] #${it.n} ${it.kind}: no verdict ($it)" }
                val sent = rs.count { it.reported == true }
                if (sent == 0 && rs.all { it.reported == false } && (if (fam == "send") accepted else got).isNotEmpty()) {
                    problems += "[not-sent-but-delivered] $what reported not sent (${rs.last().detail}) but the host got it: $got"
                }
                when (fam) {
                    "send" -> if (sent > 0) {
                        if (accepted.size != 1) problems += "[sent-but-${if (accepted.isEmpty()) "lost" else "duplicated"}] $what reported sent, host accepted ${accepted.size}: $got"
                        else if (got.size > 1) problems += "[duplicate] $what reached the host ${got.size} times: $got"
                    }
                    "confirm", "ANSWER" -> if (sent > 0) {
                        got.filter { !it.accepted && acceptedCancels.none { c -> c.key == it.turnId && c.atMs <= it.atMs } }.forEach {
                            problems += "[non-pending] $what reached the host when it was not pending: $it" +
                                if (accepted.isNotEmpty()) " (after the accepted copy)" else ""
                        }
                        if (accepted.isEmpty() && got.none { !it.accepted }) {
                            val s = uris.indexOfFirst { it.second == rs.last().shownBefore }
                            val offered = finals[s]?.turns?.flatMap { it.parts }?.any { p ->
                                p.id == key && ((p is ChatPart.ToolCall && p.status == ToolCallStatus.PENDING_CONFIRMATION) ||
                                    (p is ChatPart.InputRequest && p.request.isPending))
                            } == true
                            if (!offered) problems += "[sent-but-lost] $what reported sent, never reached the host, and the phone no longer offers it"
                        }
                    }
                    else -> if (got.size > maxOf(sent, rs.count { it.reported == null })) {
                        problems += "[duplicate] $what reached the host ${got.size} times: $got"
                    }
                }
            }
            return problems
        }
    }

    private fun runSteps(steps: List<Step>, trace: Boolean = System.getenv("FUZZ_TRACE") != null) = Run(steps, trace).run()

    private fun envLong(name: String): Long? = System.getenv(name)?.toLongOrNull()

    private val stats = java.util.concurrent.ConcurrentHashMap<String, Int>()

    @Test
    fun randomUserActions_reachTheHostOnceAndEndWithItsTranscript() {
        envLong("FUZZ_MINIMIZE")?.let { minimize(it); return }
        val baseSeeds = envLong("FUZZ_ONLY")?.let { listOf(it) }
            ?: (envLong("FUZZ_SEED_START") ?: 1L).let { start -> (start until start + (envLong("FUZZ_SEEDS") ?: 45L)).toList() }
        // A timing-dependent seed often only fails under load: FUZZ_REPEAT runs each seed that many times.
        val seeds = baseSeeds.flatMap { seed -> List((envLong("FUZZ_REPEAT") ?: 1L).toInt()) { seed } }
        val strict = System.getenv("FUZZ_STRICT") != null
        val failures = mutableListOf<String>()
        val known = mutableListOf<String>()
        val started = System.currentTimeMillis()
        for (seed in seeds) {
            val steps = generate(seed)
            val problems = runSteps(steps)
            if (problems.isEmpty()) continue
            val entry = "seed $seed ${problems.map { it.substringBefore(']') + "]" }.distinct()}\n" +
                "  steps=${steps.withIndex().joinToString("\n    ", "\n    ") { (i, s) -> "#$i $s" }}\n  ${problems.joinToString("\n  ")}"
            if (strict || problems.any { !it.startsWith("[known:") }) failures += entry else known += entry
        }
        val report = "ran ${seeds.size} scenarios in ${System.currentTimeMillis() - started} ms; ${failures.size} failed, " +
            "${known.size} only hit known bugs (bug_* tests)\ncoverage: ${stats.toSortedMap()}\n\n" +
            failures.joinToString("\n\n") + "\n\n---- known bugs only ----\n\n" + known.joinToString("\n\n")
        File("build").mkdirs()
        File("build/user-action-fuzz-report.txt").writeText(report)
        assertTrue(report, failures.isEmpty())
    }

    // ---------- reproductions of bugs found by the scenarios above ----------

    /** One host with two sessions whose client actions are judged (see [FakeAhpHost.validateClientActions]). */
    private class Rig : java.io.Closeable {
        val host = FakeAhpHost("a").apply { trackChatState = true; validateClientActions = true }
        val second = host.addSession("a-2")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))

        init {
            host.snapshotTurns += host.turn("a1-t0", "hello", "a1-t0-m" to "hi")
            second.turns += host.turn("a2-t0", "other", "a2-t0-m" to "second")
        }

        fun attach(sessionUri: String) {
            runBlocking { withTimeout(8_000) { client.attachToSession("gh-token", host.env, sessionUri, "Fake session") } }
        }

        fun awaitState(what: String, timeoutMs: Long = 5_000, cond: (LiveSessionState) -> Boolean): LiveSessionState {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                client.state.value.let { if (cond(it)) return it }
                Thread.sleep(20)
            }
            throw AssertionError("timed out waiting for $what: ${client.state.value.turns.map { it.id to it.isActive }}")
        }

        /** Sends [text] while the phone shows a quiet turn the host still runs (so the send probes it with a new turn). */
        fun sendRefusedByTheHost(text: String): Pair<String, java.util.concurrent.Future<String?>> {
            val sent = client.sendUserMessage(text)
            val msgId = sent.pendingAck!!.msgId
            val verdict = java.util.concurrent.CompletableFuture.supplyAsync { runBlocking { client.awaitUserMessageAck(sent.pendingAck) } }
            val deadline = System.currentTimeMillis() + 3_000
            while (host.clientActions.none { it.key == msgId } && System.currentTimeMillis() < deadline) Thread.sleep(5)
            check(host.clientActions.single { it.key == msgId }.rejection != null) { "the host accepted the probe" }
            return msgId to verdict
        }

        override fun close() {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    /**
     * Fixed: the relay acks a send at once; the host's verdict follows a moment later. When the socket goes in
     * between (screen off, network loss, a re-attach), the refusal is lost with it (or arrives after dispatchedSeqs
     * was cleared and is not recognized as ours). awaitHostVerdict then timed out and reported the message as sent,
     * and after the reconnect the phone kept its optimistic turn running while the host never ran the message. Now
     * the verdict wait lets the reconnect tell, and a refusal naming an awaited send is always ours.
     */
    @Test
    fun bug_sendRefusedWhileTheSocketCloses_isReportedSentAndLeavesAGhostTurn() = Rig().use { rig ->
        val host = rig.host
        // The host runs a turn the phone only knows from the snapshot (quiet), so the next send probes it.
        host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("a1-busy", "cli"))
        rig.attach(host.sessionUri)
        rig.awaitState("busy turn shown") { it.phase == ConnectionPhase.CONNECTED && it.activeTurnId == "a1-busy" }
        host.rejectionDelayMs = 300
        val (msgId, verdict) = rig.sendRefusedByTheHost("hello")
        rig.client.closeSocketInternal() // e.g. the screen goes off right after sending
        Thread.sleep(600) // the refusal went to the closed connection
        rig.attach(host.sessionUri)
        val err = verdict.get(30, java.util.concurrent.TimeUnit.SECONDS)
        val st = rig.awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        Thread.sleep(500)
        val shown = rig.client.state.value.turns.map { it.id to it.isActive }
        assertTrue("the host refused it, yet it is reported as sent (err=$err); phone shows $shown", err != null)
        assertTrue("ghost turn of the refused message: $shown", rig.client.state.value.turns.none { it.id == msgId })
        assertTrue("host turn no longer shown running: $shown (${st.activeTurnId})", rig.client.state.value.activeTurnId == "a1-busy")
    }

    /**
     * Fixed: a refusal that arrives after the user switched to another chat only reaches the chat the phone left (kept
     * lingering because the send might be queued): handleActionParams rolls back the optimistic turn only when
     * `channel == currentChatUri`, so the left chat's cached snapshot keeps the refused message as a running turn (and
     * the probed host turn as idle). Returning there shows that ghost turn forever (the replay has nothing to fix it).
     * rollbackUnackedUserMessage has the same gap (`if (s.chatUri != tracked.chatUri) return@update s`): a send whose
     * relay delivery failed after the switch ("重连失败，消息未发出") also comes back as a running ghost turn, or as a
     * queued message the host never got. Both now also roll back the chat's cached snapshot (rollBackInChat).
     */
    @Test
    fun bug_sendRefusedAfterSwitchingChats_leavesAGhostTurnInTheChatLeft() = Rig().use { rig ->
        val host = rig.host
        host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("a1-busy", "cli"))
        rig.attach(host.sessionUri)
        rig.awaitState("busy turn shown") { it.phase == ConnectionPhase.CONNECTED && it.activeTurnId == "a1-busy" }
        host.rejectionDelayMs = 200
        val (msgId, verdict) = rig.sendRefusedByTheHost("hello")
        rig.attach(rig.second.sessionUri) // the user switches right after sending; the refusal lands meanwhile
        Thread.sleep(400)
        rig.attach(host.sessionUri)
        val err = verdict.get(30, java.util.concurrent.TimeUnit.SECONDS)
        rig.awaitState("first chat shown") { it.phase == ConnectionPhase.CONNECTED && it.chatUri == host.chatUri }
        Thread.sleep(500)
        val back = rig.client.state.value.turns.map { it.id to it.isActive }
        assertTrue("refusal reported: $err", err != null)
        assertTrue("ghost turn of the refused message after returning: $back", back.none { it.first == msgId })
        assertTrue("host turn shown running after returning: $back", rig.client.state.value.activeTurnId == "a1-busy")
    }

    /**
     * Fixed: the TURN_ALREADY_ACTIVE branch of handleActionParams checks `channel == currentChatUri` once, then applies
     * `markTurnRunning(…, busyTurnId)` to `_state` without checking `s.chatUri`. When the user switches chats in
     * between (the attach thread unsubscribes and shows the target's cached turns while the socket thread is still
     * in that branch), the old chat's busy turn is added, running, to the newly shown chat and stays there. Seen in
     * the scenarios as a turn of the other session in the final transcript; here the socket thread is paused at the
     * branch's diagnostic log (an empty turn started long ago) to hit the window deterministically. Now the update goes
     * through rollBackInChat, which touches the screen only while it shows that chat.
     */
    @Test
    fun bug_sendRefusedWhileSwitchingChats_leaksTheBusyTurnIntoTheNewChat() = Rig().use { rig ->
        val host = rig.host
        host.emit(rig.second.chatUri, buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", "a2-busy")
            put("startedAt", java.time.Instant.now().minusSeconds(600).toString())
            putJsonObject("message") { put("text", "cli") }
        })
        rig.attach(host.sessionUri) // cached with its seq: returning to it replays onto its cached turns
        rig.attach(rig.second.sessionUri)
        rig.awaitState("busy turn shown") { it.phase == ConnectionPhase.CONNECTED && it.activeTurnId == "a2-busy" }
        val switching = java.util.concurrent.atomic.AtomicReference<Thread>()
        rig.client.onDiagEvent = { _, msg ->
            if (msg.contains("host holds empty turn") && switching.get() == null) {
                // The user opens the first chat right now; the socket thread goes on once that chat is shown.
                switching.set(Thread { runCatching { rig.attach(host.sessionUri) } }.apply { start() })
                val deadline = System.currentTimeMillis() + 3_000
                while (rig.client.state.value.chatUri != host.chatUri && System.currentTimeMillis() < deadline) Thread.sleep(5)
            }
        }
        rig.sendRefusedByTheHost("hello")
        val deadline = System.currentTimeMillis() + 3_000
        while (switching.get() == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
        switching.get()?.join(10_000) ?: error("the refusal never took the TURN_ALREADY_ACTIVE branch")
        rig.awaitState("first chat shown") { it.phase == ConnectionPhase.CONNECTED && it.chatUri == host.chatUri }
        Thread.sleep(500)
        val shown = rig.client.state.value.turns.map { it.id to it.isActive }
        assertTrue("second chat's busy turn leaked into the first: $shown", shown.none { it.first == "a2-busy" })
    }

    /**
     * Fixed: a send while the phone shows a quiet running turn probes it with a new turn and clears that turn's
     * running flag (sendUserMessage). Only the immediate "not sent" path restored it (markTurnRunning); when the probe
     * was lost with the connection, awaitUserMessageAck rolled back through rollbackUnackedUserMessage, which removed
     * the optimistic turn but left the host's turn shown as ended. A later action of that turn would revive it
     * (runsOnUpdate), but a turn waiting for the user's approval sends none: the phone showed an idle chat while the
     * host waited on the user.
     * Now the rollback shows the probed turn (PendingSendAck.probedTurnId) running again.
     */
    @Test
    fun bug_probeSendLostWithTheConnection_leavesTheRunningTurnShownEnded() = Rig().use { rig ->
        val host = rig.host
        host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("a1-busy", "cli"))
        host.emit(host.chatUri, ConnectionFuzzTest.toolStart("a1-busy", "a1-busy-c"))
        host.emit(host.chatUri, toolReady("a1-busy", "a1-busy-c"))
        rig.attach(host.sessionUri)
        rig.awaitState("busy turn shown") { it.phase == ConnectionPhase.CONNECTED && it.activeTurnId == "a1-busy" }
        host.withholdAcks = true
        var armed = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type") as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (armed && method == "dispatchAction" && type == "chat/turnStarted") {
                armed = false
                host.dropConnection()
                host.forgetRelayConnections()
                true
            } else false
        }
        val sent = rig.client.sendUserMessage("hello")
        val verdict = java.util.concurrent.CompletableFuture.supplyAsync { runBlocking { rig.client.awaitUserMessageAck(sent.pendingAck) } }
        rig.awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.beforeAnswer = null
        host.withholdAcks = false
        rig.attach(host.sessionUri)
        val err = verdict.get(40, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("the probe never reached the host", host.clientActions.none { it.type == "chat/turnStarted" })
        rig.awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        Thread.sleep(500)
        assertTrue("host turn (waiting for approval) shown ended after the rolled-back probe (err=$err): " +
            "${rig.client.state.value.turns.map { it.id to it.isActive }}", rig.client.state.value.activeTurnId == "a1-busy")
    }

    /**
     * Fixed: an approval lost with a dying socket is resent by trackUnconfirmedInteraction once a new connection to
     * the same chat is up, but that loop gave up as soon as another chat was shown (`s.chatUri != chatUri -> return`).
     * The optimistic "running" status stayed in the chat's cached snapshot, and returning there (replay onto the cache)
     * showed the tool approved and running while the host still waited for the approval. Now the loop keeps waiting
     * for the user's return to that chat.
     */
    @Test
    fun bug_approvalLostInADropThenSwitchingChats_isNeverResentNorOfferedAgain() = Rig().use { rig ->
        val host = rig.host
        rig.attach(rig.second.sessionUri)
        rig.attach(host.sessionUri)
        host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("a1-h", "go"))
        host.emit(host.chatUri, ConnectionFuzzTest.toolStart("a1-h", "a1-c"))
        host.emit(host.chatUri, toolReady("a1-h", "a1-c"))
        rig.awaitState("approval asked") { s -> s.turns.any { t -> t.parts.any { it.id == "a1-c" && (it as? ChatPart.ToolCall)?.status == ToolCallStatus.PENDING_CONFIRMATION } } }
        var armed = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type") as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (armed && method == "dispatchAction" && type == "chat/toolCallConfirmed") {
                armed = false
                host.dropConnection()
                host.forgetRelayConnections()
                true
            } else false
        }
        assertTrue(rig.client.confirmToolCall("a1-h", "a1-c", approved = true))
        rig.awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.beforeAnswer = null
        rig.attach(rig.second.sessionUri) // the user looks at the other chat; the reconnect happens there
        Thread.sleep(600)
        rig.attach(host.sessionUri)
        rig.awaitState("back on the first chat") { it.phase == ConnectionPhase.CONNECTED && it.chatUri == host.chatUri }
        Thread.sleep(1_500)
        val status = rig.client.state.value.turns.flatMap { it.parts }.filterIsInstance<ChatPart.ToolCall>().firstOrNull { it.id == "a1-c" }?.status
        val received = host.clientActions.count { it.type == "chat/toolCallConfirmed" && it.accepted }
        assertTrue("approval lost: host got $received, phone shows $status", received == 1 || status == ToolCallStatus.PENDING_CONFIRMATION)
    }

    /**
     * A new turn is shown at the end of the chat when sent. If a host turn that started (and ended) before the send
     * reached the host is still on its way to the phone, it is appended after the optimistic turn, and the echo of
     * the sent turn does not move it: the phone lists the user's message before a turn that ran before it, until a
     * snapshot reloads the chat.
     */
    @Ignore("BUG: an optimistic turn stays ahead of a host turn that ran before it")
    @Test
    fun bug_sendRacingAHostTurn_keepsTheOptimisticTurnOutOfOrder() = Rig().use { rig ->
        val host = rig.host
        rig.attach(host.sessionUri)
        rig.awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        var armed = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type") as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (armed && method == "dispatchAction" && type == "chat/turnStarted") {
                armed = false
                // Another client's short turn ran just before our message got to the host.
                host.emit(host.chatUri, ConnectionFuzzTest.turnStarted("a1-cli", "from the terminal"))
                host.emit(host.chatUri, ConnectionFuzzTest.complete("a1-cli"))
            }
            false
        }
        val sent = rig.client.sendUserMessage("hello")
        val err = runBlocking { rig.client.awaitUserMessageAck(sent.pendingAck) }
        assertTrue("send accepted: $err", err == null)
        val msgId = sent.pendingAck!!.msgId
        val st = rig.awaitState("both turns shown") { s -> s.turns.any { it.id == "a1-cli" } && s.turns.any { it.id == msgId } }
        val hostOrder = host.trackedTurns(host.chatUri).map { it.id }
        val phoneOrder = st.turns.map { it.id }.filter { it in hostOrder }
        assertTrue("phone order $phoneOrder, host order $hostOrder", phoneOrder == hostOrder)
    }

    /** Greedy reduction of a failing seed into build/user-action-fuzz-report.txt. */
    private fun minimize(seed: Long) {
        var steps = generate(seed)
        val tag = System.getenv("FUZZ_MINIMIZE_TAG")
        val out = StringBuilder("minimizing seed $seed (${steps.size} steps)${tag?.let { " for [$it]" } ?: ""}\n")
        fun failsOnce(c: List<Step>) = runSteps(c, trace = false).any { tag == null || it.startsWith("[$tag]") }
        fun fails(c: List<Step>, tries: Int = 3) = (1..tries).any { failsOnce(c) }
        if (!fails(steps, tries = 6)) {
            File("build").mkdirs()
            File("build/user-action-fuzz-report.txt").writeText("$out does not fail reliably\n")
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
        var first: List<String>? = null
        var failedRuns = 0
        repeat(10) { runSteps(steps, trace = true).takeIf { p -> p.any { tag == null || it.startsWith("[$tag]") } }?.let { first = first ?: it; failedRuns++ } }
        out.append("fails in $failedRuns of 10 runs\nminimal (${steps.size} steps):\n    ${steps.joinToString("\n    ")}\n\n${first?.joinToString("\n")}\n")
        File("build").mkdirs()
        File("build/user-action-fuzz-report.txt").writeText(out.toString())
    }

    companion object {

        fun toolReady(turn: String, callId: String) = buildJsonObject {
            put("type", "chat/toolCallReady"); put("turnId", turn); put("toolCallId", callId); put("confirmationTitle", "Run bash?")
        }

        fun inputRequested(turn: String, id: String) = buildJsonObject {
            put("type", "chat/inputRequested"); put("turnId", turn)
            putJsonObject("request") { put("id", id); put("message", "Continue?") }
        }
    }
}
