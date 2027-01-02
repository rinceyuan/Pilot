package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.reduceAction
import io.github.rinceyuan.pilot.network.reduceActionsBatch
import io.github.rinceyuan.pilot.network.reducePendingMessages
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Differential fuzzing of the two ways the app learns a chat's state: reducing the host's live actions from an empty
 * chat ([AhpParser.reduceAction] / [AhpParser.reducePendingMessages]) and parsing the host's `ChatState` snapshot of
 * the same chat ([AhpParser.parseChatSnapshot] / [AhpParser.parsePendingMessages]). Both feed the same screen (a
 * re-subscribe replaces the reduced turns with the parsed ones, the cloud history merge pairs them by part id), so
 * for the same chat they must show the same thing.
 *
 * [SpecHost] builds the snapshot the way the AHP spec (ahp-spec-5f16d81, docs/guide/state-model.md and the action
 * descriptions in schema/actions.schema.json) says the host reducer does. Sequences are valid host streams: every
 * action follows its entity's creation and the tool call state machine.
 */
class ChatSnapshotDifferentialFuzzTest {

    // ---- spec host model ------------------------------------------------------------------------------------------

    private companion object {
        /**
         * Tools still open when their turn ends: the spec host force-cancels them ('skipped'), the app's reducer
         * settles them by how the turn ended (completed / failed / cancelled). Deliberately kept: on a lossy stream the
         * open tool usually is one whose toolCallComplete was missed, so "completed" is the better guess. The host
         * model follows the app here unless PILOT_FUZZ_SPEC_SETTLE is set.
         */
        val SETTLE_LIKE_APP = System.getenv("PILOT_FUZZ_SPEC_SETTLE") == null
    }

    private class HostPart(val kind: String) {
        val fields = LinkedHashMap<String, JsonElement>()
        /** kind == "toolCall": the ToolCallState. */
        val tool = LinkedHashMap<String, JsonElement>()
        /** kind == "inputRequest": the request's answers, keyed by question id. */
        val answers = LinkedHashMap<String, JsonElement>()
        var request: JsonObject? = null
        fun str(k: String) = (fields[k] as? JsonPrimitive)?.contentOrNull
        fun toolStr(k: String) = (tool[k] as? JsonPrimitive)?.contentOrNull

        fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind)
            fields.forEach { (k, v) -> put(k, v) }
            when (kind) {
                "toolCall" -> put("toolCall", JsonObject(tool))
                "inputRequest" -> put("request", JsonObject(request!!.filterKeys { it != "answers" } +
                    (if (answers.isEmpty()) emptyMap() else mapOf("answers" to JsonObject(answers)))))
            }
        }
    }

    private class HostTurn(val id: String, val startedAt: String, val message: JsonElement) {
        val parts = ArrayList<HostPart>()
        var state: String? = null
        var duration: Long? = null

        fun toJson(active: Boolean): JsonObject = buildJsonObject {
            put("id", id)
            put("startedAt", startedAt)
            duration?.let { put("duration", it) }
            put("message", message)
            put("responseParts", JsonArray(parts.map { it.toJson() }))
            if (!active) put("state", state)
        }
    }

    /** The host's chat reducer as the AHP spec describes it. */
    private class SpecHost {
        val turns = ArrayList<HostTurn>()
        var active: HostTurn? = null
        var steering: JsonObject? = null
        val queued = ArrayList<JsonObject>()

        private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
        private fun turn(a: JsonObject) = active?.takeIf { it.id == a.s("turnId") }
        private fun tool(a: JsonObject) = turn(a)?.parts?.firstOrNull { it.kind == "toolCall" && it.toolStr("toolCallId") == a.s("toolCallId") }
        private fun input(id: String?) = (listOfNotNull(active) + turns).asSequence()
            .flatMap { it.parts }.firstOrNull { it.kind == "inputRequest" && it.request?.s("id") == id }

        private fun end(t: HostTurn, state: String, a: JsonObject) {
            // "When a turn completes, non-terminal tool calls in responseParts are force-cancelled with reason 'skipped'."
            t.parts.filter { it.kind == "toolCall" && it.toolStr("status") !in setOf("completed", "cancelled") }.forEach {
                if (SETTLE_LIKE_APP && state != "cancelled") {
                    it.tool["status"] = JsonPrimitive("completed")
                    it.tool["success"] = JsonPrimitive(state != "error")
                } else {
                    it.tool["status"] = JsonPrimitive("cancelled")
                    it.tool["reason"] = JsonPrimitive("skipped")
                }
            }
            t.state = state
            t.duration = (a["duration"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            turns += t
            active = null
        }

        fun apply(a: JsonObject) {
            when (a.s("type")) {
                "chat/turnStarted" -> {
                    active = HostTurn(a.s("turnId")!!, a.s("startedAt")!!, a["message"]!!)
                    a.s("queuedMessageId")?.let { id -> queued.removeAll { it.s("id") == id } }
                }
                "chat/responsePart" -> {
                    val p = a["part"] as JsonObject
                    if (p.s("kind") == "error") return // spec: error parts only enter through chat/error
                    turn(a)?.parts?.add(HostPart(p.s("kind")!!).also { hp -> p.forEach { (k, v) -> if (k != "kind") hp.fields[k] = v } })
                }
                "chat/delta", "chat/reasoning" -> {
                    val kind = if (a.s("type") == "chat/delta") "markdown" else "reasoning"
                    val p = turn(a)?.parts?.firstOrNull { it.kind == kind && it.str("id") == a.s("partId") } ?: return
                    p.fields["content"] = JsonPrimitive(p.str("content").orEmpty() + a.s("content"))
                }
                "chat/toolCallStart" -> turn(a)?.parts?.add(HostPart("toolCall").also { p ->
                    listOf("toolCallId", "toolName", "displayName", "intention").forEach { k -> a[k]?.let { p.tool[k] = it } }
                    p.tool["status"] = JsonPrimitive("streaming")
                })
                "chat/toolCallDelta" -> tool(a)?.let { p ->
                    a.s("content")?.let { p.tool["partialInput"] = JsonPrimitive(p.toolStr("partialInput").orEmpty() + it) }
                    a["invocationMessage"]?.let { p.tool["invocationMessage"] = it }
                }
                "chat/toolCallReady" -> tool(a)?.let { p ->
                    p.tool.remove("partialInput")
                    listOf("invocationMessage", "toolInput", "intention").forEach { k -> a[k]?.let { p.tool[k] = it } }
                    if (a["confirmed"] != null) {
                        p.tool["status"] = JsonPrimitive("running")
                        p.tool["confirmed"] = a["confirmed"]!!
                        p.tool.remove("confirmationTitle"); p.tool.remove("options")
                    } else {
                        p.tool["status"] = JsonPrimitive("pending-confirmation")
                        p.tool.remove("confirmed")
                        listOf("confirmationTitle", "options").forEach { k -> a[k]?.let { p.tool[k] = it } ?: p.tool.remove(k) }
                    }
                }
                "chat/toolCallConfirmed" -> tool(a)?.let { p ->
                    p.tool.remove("confirmationTitle"); p.tool.remove("options")
                    if ((a["approved"] as JsonPrimitive).content == "true") {
                        p.tool["status"] = JsonPrimitive("running")
                        p.tool["confirmed"] = a["confirmed"]!!
                        a["editedToolInput"]?.let { p.tool["toolInput"] = it }
                    } else {
                        p.tool["status"] = JsonPrimitive("cancelled")
                        p.tool["reason"] = a["reason"]!!
                    }
                }
                "chat/toolCallContentChanged" -> tool(a)?.let { it.tool["content"] = a["content"]!! }
                "chat/toolCallComplete" -> tool(a)?.let { p ->
                    val r = a["result"] as JsonObject
                    val needsConfirmation = (a["requiresResultConfirmation"] as? JsonPrimitive)?.content == "true"
                    p.tool["status"] = JsonPrimitive(if (needsConfirmation) "pending-result-confirmation" else "completed")
                    r.forEach { (k, v) -> p.tool[k] = v }
                }
                "chat/toolCallResultConfirmed" -> tool(a)?.let { p ->
                    if ((a["approved"] as JsonPrimitive).content == "true") {
                        p.tool["status"] = JsonPrimitive("completed")
                    } else {
                        p.tool["status"] = JsonPrimitive("cancelled")
                        p.tool["reason"] = JsonPrimitive("result-denied")
                    }
                }
                "chat/inputRequested" -> {
                    val req = a["request"] as JsonObject
                    val existing = input(req.s("id"))
                    if (existing != null && existing.fields["response"] == null) {
                        existing.request = req
                        (req["answers"] as? JsonObject)?.let { existing.answers.clear(); existing.answers.putAll(it) }
                    } else if (existing == null) {
                        active?.parts?.add(HostPart("inputRequest").also { p ->
                            p.request = req
                            (req["answers"] as? JsonObject)?.let { p.answers.putAll(it) }
                        })
                    }
                }
                "chat/inputAnswerChanged" -> input(a.s("requestId"))?.let { p ->
                    val q = a.s("questionId")!!
                    val answer = a["answer"]
                    if (answer == null) p.answers.remove(q) else p.answers[q] = answer
                }
                "chat/inputCompleted" -> input(a.s("requestId"))?.let { p ->
                    p.fields["response"] = a["response"]!!
                    (a["answers"] as? JsonObject)?.let { p.answers.clear(); p.answers.putAll(it) }
                }
                "chat/pendingMessageSet" -> {
                    val pm = buildJsonObject { put("id", a["id"]!!); put("message", a["message"]!!) }
                    if (a.s("kind") == "steering") steering = pm
                    else {
                        val i = queued.indexOfFirst { it.s("id") == a.s("id") }
                        if (i >= 0) queued[i] = pm else queued += pm
                    }
                }
                "chat/pendingMessageRemoved" ->
                    if (a.s("kind") == "steering") { if (steering?.s("id") == a.s("id")) steering = null }
                    else queued.removeAll { it.s("id") == a.s("id") }
                "chat/turnComplete" -> turn(a)?.let { end(it, "complete", a) }
                "chat/turnCancelled" -> turn(a)?.let { end(it, "cancelled", a) }
                "chat/error" -> turn(a)?.let { t ->
                    val p = a["part"] as JsonObject
                    t.parts += HostPart("error").also { hp -> p.forEach { (k, v) -> if (k != "kind") hp.fields[k] = v } }
                    end(t, "error", a)
                }
                "chat/turnResume" -> {
                    val t = turns.lastOrNull()?.takeIf { it.id == a.s("turnId") && it.state == "error" } ?: return
                    turns.removeAt(turns.lastIndex)
                    t.state = null
                    t.duration = null
                    active = t
                }
            }
        }

        fun snapshot(): JsonObject = buildJsonObject {
            put("resource", "ahp-chat:/c")
            put("title", "chat")
            put("status", 1)
            put("modifiedAt", "2026-01-01T00:00:00Z")
            put("turns", JsonArray(turns.map { it.toJson(active = false) }))
            active?.let { put("activeTurn", it.toJson(active = true)) }
            steering?.let { put("steeringMessage", buildJsonObject { it.forEach { (k, v) -> put(k, v) }; put("kind", "steering") }) }
            put("queuedMessages", JsonArray(queued.map { q -> buildJsonObject { q.forEach { (k, v) -> put(k, v) }; put("kind", "queued") } }))
        }
    }

    // ---- comparison -----------------------------------------------------------------------------------------------

    /** What the chat screen shows of a turn list; both sources must agree on it. */
    private fun view(turns: List<ChatTurn>): List<String> = turns.flatMap { t ->
        val state = when (t.state) { "complete" -> "completed"; else -> t.state }
        listOf(
            "turn ${t.id} active=${t.isActive} state=$state user=${t.userText} model=${t.modelId}/${t.modelReasoningEffort} " +
                // A running turn shows no duration (a resumed one keeps the errored run's until it ends again).
                "at=${t.startedAt} dur=${t.durationMs.takeUnless { t.isActive }} resumable=${t.isResumable}"
        ) + t.parts.map { p ->
            when (p) {
                is ChatPart.Markdown -> "  markdown ${p.id}: ${p.content}"
                is ChatPart.Reasoning -> "  reasoning ${p.id}: ${p.content}"
                is ChatPart.ToolCall -> "  tool ${p.id} ${p.toolName} '${p.displayName}' ${p.status} intention=${p.intention} " +
                    "in=${p.input} out=${p.output}" +
                    (if (p.status == ToolCallStatus.PENDING_CONFIRMATION) " title=${p.confirmationTitle} options=${p.confirmationOptions}" else "")
                is ChatPart.InputRequest -> "  input ${p.id} msg=${p.request.message} questions=${p.request.questions.map { it.id }} " +
                    "response=${p.request.response}" +
                    (if (p.request.isPending) " drafts=${p.request.draftAnswers}" else " answers=${p.request.submittedSummary}")
            }
        }
    }

    private fun pendingView(p: List<PendingChatMessage>) = p.map { "${it.kind} ${it.id}: ${it.text}" }

    private class Outcome(val seed: Long, val actions: List<JsonObject>, val reduced: List<String>, val parsed: List<String>)

    private fun run(seed: Long): Outcome? {
        val actions = AhpChatStreamGenerator.generate(Random(seed))
        val host = SpecHost()
        var turns = emptyList<ChatTurn>()
        var pending = emptyList<PendingChatMessage>()
        for (a in actions) {
            host.apply(a)
            turns = AhpParser.reduceAction(turns, a)
            pending = AhpParser.reducePendingMessages(pending, a)
        }
        val snapshot = host.snapshot()
        // The snapshot passes through the wire: parse what the host would serialize.
        val wire = kotlinx.serialization.json.Json.parseToJsonElement(snapshot.toString()) as JsonObject
        val reduced = view(turns) + pendingView(pending)
        val parsed = view(AhpParser.parseChatSnapshot(wire)) + pendingView(AhpParser.parsePendingMessages(wire))
        return if (reduced == parsed) null else Outcome(seed, actions, reduced, parsed)
    }

    private fun firstDifference(o: Outcome): String {
        val i = (0 until maxOf(o.reduced.size, o.parsed.size)).first { o.reduced.getOrNull(it) != o.parsed.getOrNull(it) }
        return "reduced: ${o.reduced.getOrNull(i)}\n   parsed:  ${o.parsed.getOrNull(i)}"
    }

    /**
     * The smallest failing prefix, then single actions dropped while the two sources still disagree and every
     * remaining action still changes the host's state (a valid stream: no action before its entity's creation).
     */
    private fun shrink(o: Outcome): List<JsonObject> {
        fun fails(acts: List<JsonObject>): Boolean {
            val host = SpecHost()
            var turns = emptyList<ChatTurn>()
            var pending = emptyList<PendingChatMessage>()
            for (a in acts) {
                val before = host.snapshot()
                host.apply(a)
                if (host.snapshot() == before) return false
                turns = AhpParser.reduceAction(turns, a); pending = AhpParser.reducePendingMessages(pending, a)
            }
            val snap = host.snapshot()
            return view(turns) + pendingView(pending) != view(AhpParser.parseChatSnapshot(snap)) + pendingView(AhpParser.parsePendingMessages(snap))
        }
        var cur = o.actions
        cur = cur.subList(0, (1..cur.size).firstOrNull { fails(cur.subList(0, it)) } ?: return cur)
        var i = cur.size - 2
        while (i >= 0) {
            val cand = cur.subList(0, i) + cur.subList(i + 1, cur.size)
            if (cand.isNotEmpty() && cand.first()["type"]?.jsonPrimitive?.content == "chat/turnStarted" && fails(cand)) cur = cand
            i--
        }
        return cur
    }

    /**
     * Neither path may throw on a host value of an unexpected shape: the history download applies actions without
     * the live path's per-action guard, and a snapshot that throws is never shown.
     */
    @Test
    fun mistypedFieldsAnywhere_neverThrow() {
        val failures = ArrayList<String>()
        val seeds = (System.getenv("PILOT_FUZZ_SEEDS")?.toLongOrNull() ?: 3000L)
        for (seed in 0L until seeds) {
            val rnd = Random(seed)
            val actions = AhpChatStreamGenerator.generate(rnd)
            val host = SpecHost()
            actions.forEach(host::apply)
            var turns = emptyList<ChatTurn>()
            var pending = emptyList<PendingChatMessage>()
            var step = "?"
            try {
                for (a in actions) {
                    val m = AhpChatStreamGenerator.mutate(rnd, a, 0.08) as? JsonObject ?: continue
                    step = "reduce $m"
                    turns = AhpParser.reduceAction(turns, m)
                    pending = AhpParser.reducePendingMessages(pending, m)
                }
                val snap = AhpChatStreamGenerator.mutate(rnd, host.snapshot(), 0.03) as? JsonObject ?: continue
                step = "parse $snap"
                AhpParser.parseChatSnapshot(snap)
                AhpParser.parsePendingMessages(snap)
                AhpParser.parseSessionMeta(JsonObject(mapOf("chats" to JsonArray(listOf(snap)), "activity" to (snap["turns"] ?: kotlinx.serialization.json.JsonNull))))
            } catch (e: Throwable) {
                failures += "seed $seed: $e at ${e.stackTrace.firstOrNull { it.className.contains("pilot.network") }}\n   on $step".take(1500)
            }
        }
        assertTrue("${failures.size} of $seeds:\n" + failures.take(5).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun reducedLiveActions_matchParsedHostSnapshot() {
        val seeds = (System.getenv("PILOT_FUZZ_SEEDS")?.toLongOrNull() ?: 3000L)
        val failures = (0L until seeds).mapNotNull { run(it) }
        if (failures.isEmpty()) return
        val groups = failures.groupBy { o ->
            val i = (0 until maxOf(o.reduced.size, o.parsed.size)).first { o.reduced.getOrNull(it) != o.parsed.getOrNull(it) }
            val a = o.reduced.getOrNull(i).orEmpty().trim().split(' ')
            val b = o.parsed.getOrNull(i).orEmpty().trim().split(' ')
            a.firstOrNull() + (0 until maxOf(a.size, b.size)).filter { a.getOrNull(it) != b.getOrNull(it) }
                .joinToString(",") { k -> (a.getOrNull(k) ?: b.getOrNull(k)).orEmpty().substringBefore('=').takeIf { '=' in (a.getOrNull(k) ?: "") } ?: "#$k" }
        }
        val report = buildString {
            appendLine("${failures.size} of $seeds sequences disagree")
            for ((_, cases) in groups.entries.sortedByDescending { it.value.size }.take(8)) {
                val o = cases.minBy { it.actions.size }
                appendLine("== ${cases.size} sequences, e.g. seed ${o.seed}:\n   ${firstDifference(o)}")
                shrink(o).forEach { appendLine("     $it") }
            }
        }
        println(report)
        assertTrue(report, false)
    }

    // ---- minimal reproductions of the bugs the fuzzers found -------------------------------------------------------

    private fun act(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json) as JsonObject

    private fun reduce(vararg json: String): List<ChatTurn> = json.fold(emptyList()) { acc, a -> AhpParser.reduceAction(acc, act(a)) }

    private fun parseTurn(json: String) = AhpParser.parseChatSnapshot(act("""{"turns":[$json]}""")).single()

    private val start = """{"type":"chat/turnStarted","turnId":"t","startedAt":"2026-01-01T00:00:00Z","message":{"text":"go"}}"""

    @Test
    fun idlessParts_haveTheSameIdLiveAndInTheSnapshot() {
        val live = reduce(
            start,
            """{"type":"chat/responsePart","turnId":"t","part":{"kind":"systemNotification","content":"Subagent finished"}}""",
            """{"type":"chat/error","turnId":"t","duration":5,"part":{"kind":"error","error":{"errorType":"x","message":"boom"}}}"""
        ).single()
        val snapshot = """{"id":"t","state":"error","message":{"text":"go"},"responseParts":[
            {"kind":"systemNotification","content":"Subagent finished"},{"kind":"error","error":{"errorType":"x","message":"boom"}}]}"""
        // Random ids differed between the two (and between two parses), so the cloud merge listed both copies.
        assertEquals(live.parts.map { it.id }, parseTurn(snapshot).parts.map { it.id })
        assertEquals(parseTurn(snapshot).parts.map { it.id }, parseTurn(snapshot).parts.map { it.id })
    }

    @Test
    fun toolCallDelta_streamsParameters_notTheToolOutput() {
        val tool = reduce(
            start,
            """{"type":"chat/toolCallStart","turnId":"t","toolCallId":"c","toolName":"bash","displayName":"Bash"}""",
            """{"type":"chat/toolCallDelta","turnId":"t","toolCallId":"c","content":"{\"command\":\"l"}""",
            """{"type":"chat/toolCallDelta","turnId":"t","toolCallId":"c","content":"s\"}"}""",
            """{"type":"chat/toolCallReady","turnId":"t","toolCallId":"c","invocationMessage":"Run ls","toolInput":"{\"command\":\"ls\"}","confirmed":"not-needed"}""",
            """{"type":"chat/toolCallComplete","turnId":"t","toolCallId":"c","result":{"success":true,"pastTenseMessage":"Ran ls"}}"""
        ).single().parts.single() as ChatPart.ToolCall
        assertEquals("", tool.output)
        assertEquals("{\"command\":\"ls\"}", tool.input)
        // While streaming, the snapshot has the same partial parameters.
        val streaming = parseTurn("""{"id":"t","message":{"text":"go"},"responseParts":[{"kind":"toolCall","toolCall":
            {"toolCallId":"c","toolName":"bash","displayName":"Bash","status":"streaming","partialInput":"{\"command\":\"l"}}]}""")
        assertEquals("{\"command\":\"l", (streaming.parts.single() as ChatPart.ToolCall).input)
    }

    @Test
    fun snapshotToolCard_isNamedLikeTheLiveOne() {
        val live = reduce(
            start,
            """{"type":"chat/toolCallStart","turnId":"t","toolCallId":"c","toolName":"bash","displayName":"Bash"}""",
            """{"type":"chat/toolCallReady","turnId":"t","toolCallId":"c","invocationMessage":"Run ls","toolInput":"ls","confirmed":"not-needed"}"""
        ).single().parts.single() as ChatPart.ToolCall
        val parsed = parseTurn("""{"id":"t","message":{"text":"go"},"responseParts":[{"kind":"toolCall","toolCall":
            {"toolCallId":"c","toolName":"bash","displayName":"Bash","invocationMessage":"Run ls","toolInput":"ls","confirmed":"not-needed","status":"running"}}]}""")
        assertEquals(live.displayName, (parsed.parts.single() as ChatPart.ToolCall).displayName)
    }

    @Test
    fun failedToolError_andApprovedFailedResult_matchTheHost() {
        val parsed = parseTurn("""{"id":"t","state":"complete","message":{"text":"go"},"responseParts":[{"kind":"toolCall","toolCall":
            {"toolCallId":"c","toolName":"bash","displayName":"Bash","invocationMessage":"Run","status":"completed","success":false,
             "pastTenseMessage":"Ran","error":{"message":"exit 2"},"confirmed":"not-needed"}}]}""")
        assertEquals("exit 2", (parsed.parts.single() as ChatPart.ToolCall).output)

        val approved = reduce(
            start,
            """{"type":"chat/toolCallStart","turnId":"t","toolCallId":"c","toolName":"bash","displayName":"Bash"}""",
            """{"type":"chat/toolCallReady","turnId":"t","toolCallId":"c","invocationMessage":"Run","confirmed":"not-needed"}""",
            """{"type":"chat/toolCallComplete","turnId":"t","toolCallId":"c","result":{"success":false,"pastTenseMessage":"Ran"},"requiresResultConfirmation":true}""",
            """{"type":"chat/toolCallResultConfirmed","turnId":"t","toolCallId":"c","approved":true}"""
        ).single().parts.single() as ChatPart.ToolCall
        assertEquals(ToolCallStatus.FAILED, approved.status)
    }

    @Test
    fun syncedInputDrafts_areKeptBySnapshotAndBecomeTheAnswers() {
        val parsed = parseTurn("""{"id":"t","message":{"text":"go"},"responseParts":[{"kind":"inputRequest","request":
            {"id":"r","message":"Name?","questions":[{"id":"q1","kind":"text"}],"answers":{"q1":{"state":"draft","value":{"kind":"text","value":"Ada"}}}}}]}""")
        assertEquals(mapOf("q1" to "Ada"), (parsed.parts.single() as ChatPart.InputRequest).request.draftAnswers)

        val answered = reduce(
            start,
            """{"type":"chat/inputRequested","request":{"id":"r","message":"Name?","questions":[{"id":"q1","kind":"text"}]}}""",
            """{"type":"chat/inputAnswerChanged","requestId":"r","questionId":"q1","answer":{"state":"draft","value":{"kind":"text","value":"Ada"}}}""",
            """{"type":"chat/inputCompleted","requestId":"r","response":"accept"}"""
        ).single().parts.single() as ChatPart.InputRequest
        assertEquals("Ada", answered.request.submittedSummary)
    }

    @Test
    fun chatErrorWithAMessageOfAnotherShape_stillEndsTheTurn() {
        val turn = AhpParser.reduceActionsBatch(reduce(start), listOf(
            act("""{"type":"chat/error","turnId":"t","duration":5,"part":{"kind":"error","error":{"errorType":"x","message":{"text":"boom"}}}}""")
        )).single()
        assertEquals("error", turn.state)
        assertEquals(false, turn.isActive)
    }
}
