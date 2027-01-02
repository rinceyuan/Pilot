package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.reduceAction
import io.github.rinceyuan.pilot.network.reducePendingMessages
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of the chat action reducer: random but protocol-plausible AHP action streams for 1-3
 * turns, optionally perturbed (an action delivered twice, an action arriving after its turn ended, adjacent
 * independent actions swapped), with state invariants checked after every single action.
 *
 * Reordering only swaps causally independent neighbours: the host orders a chat's actions by serverSeq, so an update
 * of a part never precedes its creation. Late arrival only moves an action no later action of the same entity depends
 * on. Duplicates (snapshot + replay overlap, see the replay gate in AhpSessionSubscription) may land anywhere later.
 */
class ReducerFuzzTest {

    private companion object {
        const val BUG_1 = "BUG-1: a late/duplicate toolCallStart, toolCallReady or inputRequested reopens an ended turn"
        const val BUG_2 = "BUG-2: a duplicate turnStarted reopens an ended turn"
        const val BUG_3 = "BUG-3: a late/duplicate toolCallStart, toolCallReady or toolCallComplete revives a finished tool"
        const val BUG_4 = "BUG-4: a duplicate inputRequested reopens an answered input request"
    }

    private class Act(
        val json: JsonObject,
        /** Turn the action belongs to (also for actions without a `turnId` field, e.g. chat/inputRequested). */
        val turn: String?,
        /** Entities the action touches; actions sharing one are causally ordered. */
        val keys: Set<String>,
        /** chat/turnStarted or an end action: ordered against every action of its turn. */
        val boundary: Boolean = false,
        val note: String = ""
    ) {
        val type: String get() = json["type"]!!.jsonPrimitive.content
        fun noted(n: String) = Act(json, turn, keys, boundary, n)
        override fun toString() = (if (note.isEmpty()) "" else "[$note] ") + json
    }

    private class Violation(val code: String, val step: Int, val message: String)

    // ---- generator ------------------------------------------------------------------------------------------------

    private fun generate(rnd: Random): List<Act> {
        val out = ArrayList<Act>()
        val turnCount = 1 + rnd.nextInt(3)
        var queuedForNext: String? = null
        var pmSeq = 0
        for (t in 0 until turnCount) {
            val turnId = "t$t"
            val queued = queuedForNext
            queuedForNext = null
            if (queued != null) {
                // Spec: consuming a queued message is pendingMessageRemoved, then turnStarted naming it.
                if (rnd.nextBoolean()) out += Act(pendingRemoved(queued, "queued"), null, setOf("pm:$queued"))
            }
            out += Act(turnStarted(turnId, t, queued), turnId, setOfNotNull("turn:$turnId", queued?.let { "pm:$it" }), boundary = true)
            var seq = 0
            repeat(1 + rnd.nextInt(6)) {
                when (rnd.nextInt(11)) {
                    0, 1, 2 -> {
                        val partId = "$turnId-p${seq++}"
                        val reasoning = rnd.nextInt(3) == 0
                        val k = setOf("e:$partId")
                        out += Act(responsePart(turnId, partId, reasoning, "s${rnd.nextInt(10)}"), turnId, k)
                        repeat(rnd.nextInt(5)) {
                            val chunk = "-${rnd.nextInt(100)}"
                            val json = if (reasoning && rnd.nextBoolean()) reasoningDelta(turnId, partId, chunk) else delta(turnId, partId, chunk)
                            out += Act(json, turnId, k)
                        }
                    }
                    3, 4, 5 -> out += toolCall(rnd, turnId, "$turnId-c${seq++}")
                    6, 7 -> {
                        val reqId = "$turnId-r${seq++}"
                        val k = setOf("e:$reqId")
                        out += Act(inputRequested(reqId), turnId, k)
                        repeat(rnd.nextInt(3)) { out += Act(inputAnswerChanged(reqId, "a${rnd.nextInt(10)}"), turnId, k) }
                        if (rnd.nextInt(3) != 0) {
                            out += Act(inputCompleted(reqId, listOf("accept", "decline", "cancel")[rnd.nextInt(3)]), turnId, k)
                        }
                    }
                    8, 9 -> if (t < turnCount - 1 && queuedForNext == null) {
                        val id = "q${pmSeq++}"
                        out += Act(pendingSet(id, "queued"), null, setOf("pm:$id"))
                        queuedForNext = id
                    } else {
                        // A queued message the user withdraws again.
                        val id = "q${pmSeq++}"
                        out += Act(pendingSet(id, "queued"), null, setOf("pm:$id"))
                        out += Act(pendingRemoved(id, "queued"), null, setOf("pm:$id"))
                    }
                    else -> {
                        val id = "s${pmSeq++}"
                        out += Act(pendingSet(id, "steering"), null, setOf("pm:$id"))
                        if (rnd.nextBoolean()) out += Act(pendingRemoved(id, "steering"), null, setOf("pm:$id"))
                    }
                }
            }
            // The last turn may still be running when the stream is cut.
            if (t < turnCount - 1 || rnd.nextBoolean()) {
                val end = when (rnd.nextInt(3)) {
                    0 -> turnEnd("chat/turnComplete", turnId)
                    1 -> turnEnd("chat/turnCancelled", turnId)
                    else -> chatError(turnId)
                }
                out += Act(end, turnId, setOf("turn:$turnId"), boundary = true)
            }
        }
        return out
    }

    private fun toolCall(rnd: Random, turnId: String, callId: String): List<Act> {
        val k = setOf("e:$callId")
        val out = ArrayList<Act>()
        fun add(json: JsonObject) { out += Act(json, turnId, k) }
        val taskComplete = rnd.nextInt(6) == 0
        add(toolStart(turnId, callId, if (taskComplete) "task_complete" else "bash"))
        repeat(rnd.nextInt(3)) { add(toolDelta(turnId, callId, "o${rnd.nextInt(100)}")) }
        var running = true
        when (rnd.nextInt(3)) {
            0 -> {
                add(toolReady(turnId, callId, needsConfirmation = true))
                when (rnd.nextInt(4)) {
                    0 -> running = false // left pending: the turn end settles it
                    1 -> { add(toolConfirmed(turnId, callId, approved = false)); running = false }
                    else -> add(toolConfirmed(turnId, callId, approved = true))
                }
            }
            1 -> add(toolReady(turnId, callId, needsConfirmation = false))
        }
        if (running) {
            if (rnd.nextBoolean()) add(toolContentChanged(turnId, callId, "c${rnd.nextInt(100)}"))
            if (rnd.nextInt(4) == 0) {
                // Mid-execution re-confirmation (spec: running -> pending-confirmation -> running).
                add(toolReady(turnId, callId, needsConfirmation = true))
                add(toolConfirmed(turnId, callId, approved = true))
            }
            if (rnd.nextInt(4) != 0) {
                val resultConfirmation = rnd.nextInt(4) == 0
                add(toolComplete(turnId, callId, success = rnd.nextInt(4) != 0, resultConfirmation))
                if (resultConfirmation && rnd.nextInt(3) != 0) add(toolResultConfirmed(turnId, callId, rnd.nextBoolean()))
            }
        }
        return out
    }

    // ---- perturbations --------------------------------------------------------------------------------------------

    private fun dependent(a: Act, b: Act): Boolean =
        a.keys.any { it in b.keys } ||
            (a.boundary && b.turn != null && b.turn == a.turn) ||
            (b.boundary && a.turn != null && a.turn == b.turn)

    private fun perturb(base: List<Act>, rnd: Random): List<Act> {
        val acts = base.toMutableList()
        repeat(rnd.nextInt(4)) {
            when (rnd.nextInt(3)) {
                0 -> {
                    val i = rnd.nextInt(acts.size)
                    val j = i + 1 + rnd.nextInt(acts.size - i)
                    acts.add(j, acts[i].noted("dup"))
                }
                1 -> repeat(10) attempt@{
                    val i = rnd.nextInt(acts.size)
                    val a = acts[i]
                    if (a.boundary || a.turn == null) return@attempt
                    val end = (i + 1 until acts.size).firstOrNull { acts[it].boundary && acts[it].turn == a.turn }
                        ?: return@attempt
                    if ((i + 1 until end).any { acts[it].keys.any { k -> k in a.keys } }) return@attempt
                    val to = end + 1 + rnd.nextInt(acts.size - end)
                    acts.add(to, a.noted("late"))
                    acts.removeAt(i)
                    return@repeat
                }
                else -> repeat(10) attempt@{
                    if (acts.size < 2) return@repeat
                    val i = rnd.nextInt(acts.size - 1)
                    if (dependent(acts[i], acts[i + 1])) return@attempt
                    val a = acts[i]
                    acts[i] = acts[i + 1].noted("swap")
                    acts[i + 1] = a.noted("swap")
                    return@repeat
                }
            }
        }
        return acts
    }

    // ---- invariants -----------------------------------------------------------------------------------------------

    private val endTypes = setOf("chat/turnComplete", "chat/turnCancelled", "chat/turnError", "chat/error")
    private val terminalStatuses = setOf(ToolCallStatus.COMPLETED, ToolCallStatus.FAILED, ToolCallStatus.CANCELLED)

    private fun ChatPart.text(): String? = (this as? ChatPart.Markdown)?.content ?: (this as? ChatPart.Reasoning)?.content

    private fun check(acts: List<Act>): Violation? {
        var turns = emptyList<ChatTurn>()
        var pending = emptyList<PendingChatMessage>()
        val ended = HashSet<String>()
        val guessEnded = HashSet<String>()
        val terminalTools = HashSet<Pair<String, String>>()
        val resolvedInputs = HashSet<String>()
        var lastStarted: String? = null
        for ((i, act) in acts.withIndex()) {
            val a = act.json
            val type = act.type
            val prev = turns
            try {
                turns = AhpParser.reduceAction(prev, a)
                pending = AhpParser.reducePendingMessages(pending, a)
            } catch (e: Throwable) {
                return Violation("throws", i, "reducer threw $e")
            }
            val turnId = a["turnId"]?.jsonPrimitive?.contentOrNull
            when (type) {
                // A duplicate start of a turn the host already ended is ignored (chat/turnResume resumes one).
                "chat/turnStarted" -> if (turnId !in ended) lastStarted = turnId
                in endTypes -> if (prev.any { it.id == turnId }) ended += turnId!!
                "chat/inputCompleted" -> {
                    val reqId = a["requestId"]!!.jsonPrimitive.content
                    if (prev.any { t -> t.parts.any { it is ChatPart.InputRequest && it.id == reqId } }) resolvedInputs += reqId
                }
            }
            fun v(code: String, msg: String) = Violation(code, i, msg)

            if (turns.map { it.id }.toSet().size != turns.size) return v("unique-turns", "duplicate turn ids ${turns.map { it.id }}")
            for (t in turns) {
                if (t.parts.map { it.id }.toSet().size != t.parts.size) return v("unique-parts", "duplicate part ids in ${t.id}: ${t.parts.map { it.id }}")
            }
            // Deliberate exception: a turn the reducer only guessed had ended (cleared locally, no end action, state
            // still null) runs again on its next update ("A later action of a really running one revives it",
            // runsOnUpdate), even while another turn is marked running.
            val active = turns.filter { it.isActive && !(it.id in guessEnded && it.state == null && it.id !in ended) }
            if (active.size > 1) return v("one-active", "active turns ${active.map { it.id }}")
            active.singleOrNull()?.let {
                if (it.id != lastStarted) return v("active-is-last-started", "active ${it.id}, last started $lastStarted")
            }
            for (t in turns) {
                if (t.id in ended && t.isActive) return v("ended-stays-ended", "${t.id} active again (state=${t.state})")
            }
            for (t in turns) for (p in t.parts) {
                if (p is ChatPart.ToolCall && (t.id to p.id) in terminalTools && p.status !in terminalStatuses) {
                    return v("tool-terminal", "tool ${p.id} went back to ${p.status}")
                }
            }
            for (t in turns) {
                if (t.id in ended && !t.isActive) {
                    val open = t.parts.filterIsInstance<ChatPart.ToolCall>().filter { it.status !in terminalStatuses }
                    if (open.isNotEmpty()) return v("ended-tools-settled", "ended ${t.id} has ${open.map { it.id to it.status }}")
                }
            }
            // A responsePart carries the host's whole copy of a part and may replace it; nothing else may cut text.
            if (type != "chat/responsePart") {
                for (pt in prev) {
                    val nt = turns.firstOrNull { it.id == pt.id } ?: return v("text-monotonic", "turn ${pt.id} vanished")
                    for (pp in pt.parts) {
                        val before = pp.text() ?: continue
                        val np = nt.parts.firstOrNull { it.id == pp.id } ?: return v("text-monotonic", "part ${pp.id} vanished")
                        val after = np.text()
                        if (after == null || !after.startsWith(before)) {
                            return v("text-monotonic", "part ${pp.id}: '$before' -> '$after'")
                        }
                    }
                }
            }
            for (t in turns) for (p in t.parts) {
                if (p is ChatPart.InputRequest && p.id in resolvedInputs && p.request.isPending) {
                    return v("input-resolved", "request ${p.id} pending again in ${t.id}")
                }
            }
            if (pending.map { it.id }.toSet().size != pending.size) return v("pending-unique", "pending ids ${pending.map { it.id }}")
            val steering = pending.indices.filter { pending[it].kind == "steering" }
            if (steering.size > 1 || steering.any { it != 0 }) return v("pending-steering-slot", "pending $pending")
            val goneId = when (type) {
                "chat/pendingMessageRemoved" -> a["id"]?.jsonPrimitive?.contentOrNull
                "chat/turnStarted" -> a["queuedMessageId"]?.jsonPrimitive?.contentOrNull
                else -> null
            }
            if (goneId != null && pending.any { it.id == goneId }) return v("pending-consumed", "$goneId still pending")

            for (pt in prev) {
                val endedHere = type in endTypes && turnId == pt.id
                if (pt.isActive && !endedHere && turns.firstOrNull { it.id == pt.id }?.isActive == false) guessEnded += pt.id
            }
            // Only a status the host decided is final: endedWithoutItsAction cancels a guessed-ended turn's tools,
            // and that guess may be revised by the tool's next action.
            val toolCallId = a["toolCallId"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { type in setOf("chat/toolCallComplete", "chat/toolCallConfirmed", "chat/toolCallResultConfirmed") }
            for (t in turns) for (p in t.parts) {
                if (p !is ChatPart.ToolCall || p.status !in terminalStatuses || t.id != turnId) continue
                val before = prev.firstOrNull { it.id == t.id }?.parts?.firstOrNull { it.id == p.id } as? ChatPart.ToolCall
                if (type in endTypes || (p.id == toolCallId && before?.status != p.status)) terminalTools += t.id to p.id
            }
        }
        return null
    }

    private val creatorTypes = setOf("chat/responsePart", "chat/toolCallStart", "chat/inputRequested")

    /** Keeps shrunk sequences inside the generator's domain: no action before its turn's or its entity's creation. */
    private fun wellFormed(acts: List<Act>): Boolean {
        val seen = HashSet<String>()
        for (a in acts) {
            if (a.type == "chat/turnStarted") seen += "turn:${a.turn}"
            else if (a.turn != null && "turn:${a.turn}" !in seen) return false
            val entity = a.keys.firstOrNull { it.startsWith("e:") } ?: continue
            if (a.type in creatorTypes) seen += entity else if (entity !in seen) return false
        }
        return true
    }

    private fun shrink(acts: List<Act>, code: String): List<Act> {
        var cur = acts.subList(0, check(acts)!!.step + 1).toList()
        var changed = true
        while (changed) {
            changed = false
            var chunk = maxOf(1, cur.size / 2)
            while (chunk >= 1) {
                var i = 0
                while (i < cur.size) {
                    val cand = cur.subList(0, i) + cur.subList(minOf(cur.size, i + chunk), cur.size)
                    if (cand.isNotEmpty() && wellFormed(cand) && check(cand)?.code == code) {
                        cur = cand
                        changed = true
                    } else {
                        i += chunk
                    }
                }
                chunk /= 2
            }
        }
        return cur
    }

    /**
     * Real bugs not fixed yet, keyed by invariant and the type of the action that broke it (the four found were fixed).
     * A sequence hitting one is not checked further (the state is already wrong). Remove an entry once fixed.
     */
    private val knownBugs: Map<Pair<String, String>, String> = emptyMap()

    @Test
    fun randomActionStreams_keepReducerInvariants() {
        val failures = LinkedHashMap<String, MutableList<Pair<Long, List<Act>>>>()
        val knownHits = HashMap<String, Int>()
        val sequences = 5000
        for (seed in 0L until sequences) {
            val rnd = Random(seed)
            val base = generate(rnd)
            val acts = if (rnd.nextInt(4) == 0) base else perturb(base, rnd)
            val violation = check(acts) ?: continue
            val trigger = acts[violation.step]
            val known = knownBugs[violation.code to trigger.type]
            if (known != null) {
                knownHits[known] = (knownHits[known] ?: 0) + 1
                continue
            }
            val group = "${violation.code} @ ${trigger.type}${if (trigger.note.isEmpty()) "" else " [${trigger.note}]"}"
            failures.getOrPut(group) { ArrayList() } += seed to acts
        }
        knownHits.forEach { (bug, n) -> println("known bug hit in $n of $sequences sequences: $bug") }
        if (failures.isEmpty()) return
        val report = buildString {
            for ((group, cases) in failures) {
                val (seed, acts) = cases.minBy { it.second.size }
                val code = check(acts)!!.code
                val minimal = shrink(acts, code)
                appendLine("== $group: ${cases.size} sequences, e.g. seed $seed; minimal (${check(minimal)!!.message}):")
                minimal.forEach { appendLine("   $it") }
            }
        }
        println(report)
        assertTrue("invariant violations:\n$report", false)
    }

    // ---- minimal reproductions of the real bugs the fuzzer found -------------------------------------------------

    private fun reduce(vararg actions: JsonObject): List<ChatTurn> =
        actions.fold(emptyList()) { acc, a -> AhpParser.reduceAction(acc, a) }

    private fun List<ChatTurn>.tool(turnId: String, callId: String) =
        single { it.id == turnId }.parts.single { it.id == callId } as ChatPart.ToolCall

    @Test
    fun bug1_lateToolOrInputAction_reopensEndedTurn() {
        for (late in listOf(toolStart("t0", "t0-c0", "bash"), toolReady("t0", "t0-c0", needsConfirmation = true), inputRequested("t0-r0"))) {
            val turns = reduce(turnStarted("t0", 0), turnEnd("chat/turnCancelled", "t0"), late)
            assertFalse("${late["type"]} reopened the cancelled turn", turns.single().isActive)
        }
        // With a newer turn running, the late action leaves two turns marked running.
        val turns = reduce(turnStarted("t0", 0), turnEnd("chat/turnCancelled", "t0"), turnStarted("t1", 1), toolStart("t0", "t0-c0", "bash"))
        assertEquals(listOf("t1"), turns.filter { it.isActive }.map { it.id })
    }

    @Test
    fun bug2_duplicateTurnStarted_reopensEndedTurn() {
        val turns = reduce(turnStarted("t0", 0), turnEnd("chat/turnComplete", "t0"), turnStarted("t0", 0))
        assertFalse(turns.single().isActive)
        assertEquals("completed", turns.single().state)
    }

    @Test
    fun bug3_lateToolAction_revivesFinishedTool() {
        val completed = reduce(turnStarted("t0", 0), toolStart("t0", "t0-c0", "bash"), toolComplete("t0", "t0-c0", success = true, requiresResultConfirmation = false))
        for (dup in listOf(toolStart("t0", "t0-c0", "bash"), toolReady("t0", "t0-c0", needsConfirmation = false))) {
            assertEquals("${dup["type"]}", ToolCallStatus.COMPLETED, AhpParser.reduceAction(completed, dup).tool("t0", "t0-c0").status)
        }
        // A late result needing confirmation turns a tool of an ended turn into an approval nobody can answer.
        val turns = reduce(
            turnStarted("t0", 0), toolStart("t0", "t0-c0", "bash"), turnEnd("chat/turnComplete", "t0"),
            toolComplete("t0", "t0-c0", success = false, requiresResultConfirmation = true)
        )
        assertTrue(turns.tool("t0", "t0-c0").status in terminalStatuses)
    }

    @Test
    fun bug4_duplicateInputRequested_reopensAnsweredRequest() {
        val turns = reduce(turnStarted("t0", 0), inputRequested("t0-r0"), inputCompleted("t0-r0", "decline"), inputRequested("t0-r0"))
        val req = turns.single().parts.single { it.id == "t0-r0" } as ChatPart.InputRequest
        assertEquals("decline", req.request.response)
        // No turnId on the action: a duplicate arriving while the next turn runs lands there as a new pending copy.
        val later = reduce(
            turnStarted("t0", 0), inputRequested("t0-r0"), inputCompleted("t0-r0", "decline"), turnEnd("chat/turnComplete", "t0"),
            turnStarted("t1", 1), inputRequested("t0-r0")
        )
        assertTrue(later.single { it.id == "t1" }.parts.none { it.id == "t0-r0" })
    }

    // ---- action builders (AHP actions.schema.json) ----------------------------------------------------------------

    private fun turnStarted(turnId: String, t: Int, queuedMessageId: String? = null) = buildJsonObject {
        put("type", "chat/turnStarted")
        put("turnId", turnId)
        put("startedAt", "2026-01-01T00:${10 + 5 * t}:00Z")
        putJsonObject("message") { put("text", "ask $turnId") }
        if (queuedMessageId != null) put("queuedMessageId", queuedMessageId)
    }

    private fun responsePart(turnId: String, partId: String, reasoning: Boolean, content: String) = buildJsonObject {
        put("type", "chat/responsePart")
        put("turnId", turnId)
        putJsonObject("part") {
            put("kind", if (reasoning) "reasoning" else "markdown")
            put("id", partId)
            put("content", content)
        }
    }

    private fun delta(turnId: String, partId: String, content: String) = buildJsonObject {
        put("type", "chat/delta"); put("turnId", turnId); put("partId", partId); put("content", content)
    }

    private fun reasoningDelta(turnId: String, partId: String, content: String) = buildJsonObject {
        put("type", "chat/reasoning"); put("turnId", turnId); put("partId", partId); put("content", content)
    }

    private fun toolStart(turnId: String, callId: String, toolName: String) = buildJsonObject {
        put("type", "chat/toolCallStart"); put("turnId", turnId); put("toolCallId", callId)
        put("toolName", toolName); put("displayName", "Run $toolName")
    }

    private fun toolDelta(turnId: String, callId: String, content: String) = buildJsonObject {
        put("type", "chat/toolCallDelta"); put("turnId", turnId); put("toolCallId", callId); put("content", content)
    }

    private fun toolReady(turnId: String, callId: String, needsConfirmation: Boolean) = buildJsonObject {
        put("type", "chat/toolCallReady"); put("turnId", turnId); put("toolCallId", callId)
        put("invocationMessage", "Running $callId")
        put("toolInput", "echo $callId")
        if (needsConfirmation) {
            put("confirmationTitle", "Allow?")
            putJsonArray("options") {
                add(buildJsonObject { put("id", "allow"); put("label", "Allow"); put("kind", "approve") })
                add(buildJsonObject { put("id", "deny"); put("label", "Deny"); put("kind", "deny") })
            }
        } else {
            put("confirmed", "not-needed")
        }
    }

    private fun toolConfirmed(turnId: String, callId: String, approved: Boolean) = buildJsonObject {
        put("type", "chat/toolCallConfirmed"); put("turnId", turnId); put("toolCallId", callId)
        put("approved", approved)
        if (approved) put("confirmed", "user-action") else put("reason", "denied")
    }

    private fun toolContentChanged(turnId: String, callId: String, text: String) = buildJsonObject {
        put("type", "chat/toolCallContentChanged"); put("turnId", turnId); put("toolCallId", callId)
        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
    }

    private fun toolComplete(turnId: String, callId: String, success: Boolean, requiresResultConfirmation: Boolean) = buildJsonObject {
        put("type", "chat/toolCallComplete"); put("turnId", turnId); put("toolCallId", callId)
        putJsonObject("result") {
            put("success", success)
            put("pastTenseMessage", "Ran $callId")
            put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "result of $callId") }) })
        }
        if (requiresResultConfirmation) put("requiresResultConfirmation", true)
    }

    private fun toolResultConfirmed(turnId: String, callId: String, approved: Boolean) = buildJsonObject {
        put("type", "chat/toolCallResultConfirmed"); put("turnId", turnId); put("toolCallId", callId); put("approved", approved)
    }

    /** ChatInputRequestedAction has no turnId: the request belongs to the running turn. */
    private fun inputRequested(reqId: String) = buildJsonObject {
        put("type", "chat/inputRequested")
        putJsonObject("request") {
            put("id", reqId)
            put("message", "question $reqId")
            putJsonArray("questions") {
                add(buildJsonObject { put("id", "q1"); put("kind", "text"); put("message", "name?") })
            }
        }
    }

    private fun inputAnswerChanged(reqId: String, value: String) = buildJsonObject {
        put("type", "chat/inputAnswerChanged"); put("requestId", reqId); put("questionId", "q1")
        putJsonObject("answer") {
            put("state", "draft")
            putJsonObject("value") { put("kind", "text"); put("value", value) }
        }
    }

    private fun inputCompleted(reqId: String, response: String) = buildJsonObject {
        put("type", "chat/inputCompleted"); put("requestId", reqId); put("response", response)
        if (response == "accept") putJsonObject("answers") {
            putJsonObject("q1") {
                put("state", "submitted")
                putJsonObject("value") { put("kind", "text"); put("value", "final") }
            }
        }
    }

    private fun pendingSet(id: String, kind: String) = buildJsonObject {
        put("type", "chat/pendingMessageSet"); put("kind", kind); put("id", id)
        putJsonObject("message") { put("text", "pending $id") }
    }

    private fun pendingRemoved(id: String, kind: String) = buildJsonObject {
        put("type", "chat/pendingMessageRemoved"); put("kind", kind); put("id", id)
    }

    private fun turnEnd(type: String, turnId: String) = buildJsonObject {
        put("type", type); put("turnId", turnId); put("duration", 1234)
    }

    private fun chatError(turnId: String) = buildJsonObject {
        put("type", "chat/error"); put("turnId", turnId); put("duration", 1234)
        putJsonObject("part") {
            put("kind", "error")
            putJsonObject("error") { put("errorType", "model"); put("message", "boom") }
        }
    }
}
