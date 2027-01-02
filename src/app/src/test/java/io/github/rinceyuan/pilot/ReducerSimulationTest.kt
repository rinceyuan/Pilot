package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.mergeDeltaBypassTurns
import io.github.rinceyuan.pilot.network.reduceAction
import io.github.rinceyuan.pilot.network.reduceActionsBatch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded simulation of host action streams: a simple host model emits AHP chat actions, and the reducer's
 * result is checked against the model, against batched delivery and against malformed input.
 */
class ReducerSimulationTest {

    private class ExpectedTool(var status: ToolCallStatus, var output: String = "")

    private class ExpectedTurn(val id: String, val userText: String) {
        val text = LinkedHashMap<String, StringBuilder>()
        val tools = LinkedHashMap<String, ExpectedTool>()
        val inputs = LinkedHashMap<String, String?>()
        var state: String? = null
    }

    private class Stream(val actions: List<JsonObject>, val expected: List<ExpectedTurn>)

    private fun hostStream(rnd: Random): Stream {
        val actions = ArrayList<JsonObject>()
        val expected = ArrayList<ExpectedTurn>()
        val turnCount = 1 + rnd.nextInt(4)
        for (t in 0 until turnCount) {
            val turnId = "turn-$t"
            val exp = ExpectedTurn(turnId, "ask $t")
            expected += exp
            actions += buildJsonObject {
                put("type", "chat/turnStarted")
                put("turnId", turnId)
                put("startedAt", "2026-01-01T00:0$t:00Z")
                putJsonObject("message") { put("text", exp.userText) }
            }
            var partSeq = 0
            repeat(1 + rnd.nextInt(5)) {
                when (rnd.nextInt(4)) {
                    0, 1 -> {
                        val reasoning = rnd.nextInt(3) == 0
                        val partId = "$turnId-p${partSeq++}"
                        val first = "s${rnd.nextInt(100)}"
                        actions += buildJsonObject {
                            put("type", "chat/responsePart")
                            put("turnId", turnId)
                            putJsonObject("part") {
                                put("kind", if (reasoning) "reasoning" else "markdown")
                                put("id", partId)
                                put("content", first)
                            }
                        }
                        val sb = StringBuilder(first)
                        repeat(rnd.nextInt(6)) {
                            val chunk = "-${rnd.nextInt(1000)}"
                            sb.append(chunk)
                            actions += buildJsonObject {
                                put("type", "chat/delta")
                                put("turnId", turnId)
                                put("partId", partId)
                                put(listOf("content", "delta", "text")[rnd.nextInt(3)], chunk)
                            }
                        }
                        exp.text[partId] = sb
                    }
                    2 -> {
                        val callId = "$turnId-call${partSeq++}"
                        actions += buildJsonObject {
                            put("type", "chat/toolCallStart")
                            put("turnId", turnId)
                            put("toolCallId", callId)
                            put("toolName", "bash")
                            put("displayName", "Run")
                        }
                        val tool = ExpectedTool(ToolCallStatus.RUNNING)
                        exp.tools[callId] = tool
                        if (rnd.nextBoolean()) {
                            actions += buildJsonObject {
                                put("type", "chat/toolCallReady")
                                put("turnId", turnId)
                                put("toolCallId", callId)
                                put("confirmationTitle", "Allow?")
                            }
                            tool.status = ToolCallStatus.PENDING_CONFIRMATION
                            if (rnd.nextInt(4) != 0) {
                                val approved = rnd.nextInt(4) != 0
                                actions += buildJsonObject {
                                    put("type", "chat/toolCallConfirmed")
                                    put("turnId", turnId)
                                    put("toolCallId", callId)
                                    put("approved", approved)
                                }
                                tool.status = if (approved) ToolCallStatus.RUNNING else ToolCallStatus.CANCELLED
                            }
                        }
                        if (tool.status == ToolCallStatus.RUNNING) {
                            // Output streams as toolCallContentChanged, each replacing the content so far
                            // (toolCallDelta carries the parameters, not output).
                            repeat(rnd.nextInt(3)) {
                                tool.output += "o${rnd.nextInt(100)}"
                                actions += buildJsonObject {
                                    put("type", "chat/toolCallContentChanged")
                                    put("turnId", turnId)
                                    put("toolCallId", callId)
                                    put("content", buildJsonArray {
                                        add(buildJsonObject { put("type", "text"); put("text", tool.output) })
                                    })
                                }
                            }
                            if (rnd.nextInt(3) != 0) {
                                val ok = rnd.nextInt(4) != 0
                                val result = "result-${rnd.nextInt(100)}"
                                actions += buildJsonObject {
                                    put("type", "chat/toolCallComplete")
                                    put("turnId", turnId)
                                    put("toolCallId", callId)
                                    putJsonObject("result") {
                                        put("success", ok)
                                        put("content", buildJsonArray {
                                            add(buildJsonObject { put("type", "text"); put("text", result) })
                                        })
                                    }
                                }
                                tool.status = if (ok) ToolCallStatus.COMPLETED else ToolCallStatus.FAILED
                                tool.output = result
                            }
                        }
                    }
                    else -> {
                        val reqId = "$turnId-req${partSeq++}"
                        actions += buildJsonObject {
                            put("type", "chat/inputRequested")
                            put("turnId", turnId)
                            putJsonObject("request") {
                                put("id", reqId)
                                put("message", "pick one")
                            }
                        }
                        exp.inputs[reqId] = null
                        if (rnd.nextBoolean()) {
                            actions += buildJsonObject {
                                put("type", "chat/inputCompleted")
                                put("turnId", turnId)
                                put("requestId", reqId)
                                put("response", "accept")
                            }
                            exp.inputs[reqId] = "accept"
                        }
                    }
                }
            }
            // The last turn may still be running when the stream is cut.
            if (t < turnCount - 1 || rnd.nextBoolean()) {
                val end = listOf("chat/turnComplete", "chat/turnCancelled", "chat/turnError")[rnd.nextInt(3)]
                actions += buildJsonObject {
                    put("type", end)
                    put("turnId", turnId)
                }
                exp.state = when (end) {
                    "chat/turnCancelled" -> "cancelled"
                    "chat/turnError" -> "error"
                    else -> "completed"
                }
                val settled = when (end) {
                    "chat/turnCancelled" -> ToolCallStatus.CANCELLED
                    "chat/turnError" -> ToolCallStatus.FAILED
                    else -> ToolCallStatus.COMPLETED
                }
                exp.tools.values.forEach {
                    if (it.status == ToolCallStatus.RUNNING || it.status == ToolCallStatus.PENDING_CONFIRMATION) {
                        it.status = settled
                    }
                }
            }
        }
        return Stream(actions, expected)
    }

    private fun foldSequential(actions: List<JsonObject>): List<ChatTurn> =
        actions.fold(emptyList()) { acc, a -> AhpParser.reduceAction(acc, a) }

    private fun foldBatched(actions: List<JsonObject>, rnd: Random): List<ChatTurn> {
        var turns = emptyList<ChatTurn>()
        var i = 0
        while (i < actions.size) {
            val n = 1 + rnd.nextInt(8)
            turns = AhpParser.reduceActionsBatch(turns, actions.subList(i, minOf(actions.size, i + n)))
            i += n
        }
        return turns
    }

    private fun assertInvariants(turns: List<ChatTurn>, ctx: String) {
        assertEquals("$ctx: duplicate turn ids", turns.size, turns.map { it.id }.toSet().size)
        assertTrue("$ctx: more than one active turn", turns.count { it.isActive } <= 1)
        for (turn in turns) {
            assertEquals("$ctx: duplicate part ids in ${turn.id}", turn.parts.size, turn.parts.map { it.id }.toSet().size)
            if (!turn.isActive && turn.state != null) {
                val stillRunning = turn.parts.filterIsInstance<ChatPart.ToolCall>().filter { it.status == ToolCallStatus.RUNNING }
                assertTrue("$ctx: finished ${turn.id} has running tools $stillRunning", stillRunning.isEmpty())
            }
        }
    }

    @Test
    fun reducedState_matchesHostModel() {
        for (seed in 0 until 400) {
            val stream = hostStream(Random(seed))
            val turns = foldSequential(stream.actions)
            val ctx = "seed $seed"
            assertInvariants(turns, ctx)
            assertEquals("$ctx: turn ids", stream.expected.map { it.id }, turns.map { it.id })
            for ((exp, turn) in stream.expected.zip(turns)) {
                assertEquals("$ctx: userText", exp.userText, turn.userText)
                assertEquals("$ctx: state of ${turn.id}", exp.state, turn.state)
                assertEquals("$ctx: active ${turn.id}", exp.state == null, turn.isActive)
                for ((partId, sb) in exp.text) {
                    val part = turn.parts.firstOrNull { it.id == partId }
                    val content = (part as? ChatPart.Markdown)?.content ?: (part as? ChatPart.Reasoning)?.content
                    assertEquals("$ctx: text of $partId", sb.toString(), content)
                }
                for ((callId, tool) in exp.tools) {
                    val part = turn.parts.firstOrNull { it.id == callId } as? ChatPart.ToolCall
                        ?: fail("$ctx: missing tool $callId") as Nothing
                    assertEquals("$ctx: status of $callId", tool.status, part.status)
                    assertEquals("$ctx: output of $callId", tool.output, part.output)
                }
                for ((reqId, response) in exp.inputs) {
                    val part = turn.parts.firstOrNull { it.id == reqId } as? ChatPart.InputRequest
                        ?: fail("$ctx: missing input request $reqId") as Nothing
                    assertEquals("$ctx: response of $reqId", response, part.request.response)
                }
            }
        }
    }

    @Test
    fun batchedDelivery_matchesSequentialReduction() {
        for (seed in 0 until 400) {
            val stream = hostStream(Random(seed))
            val sequential = foldSequential(stream.actions)
            val batched = foldBatched(stream.actions, Random(seed * 31 + 7))
            assertEquals("seed $seed", sequential, batched)
        }
    }

    private fun mutate(el: JsonElement, rnd: Random, depth: Int = 0): JsonElement {
        if (el !is JsonObject || el.isEmpty()) return el
        val keys = el.keys.toList()
        val target = keys[rnd.nextInt(keys.size)]
        val replacement: JsonElement? = when (rnd.nextInt(7)) {
            0 -> null
            1 -> JsonNull
            2 -> JsonPrimitive(rnd.nextInt())
            3 -> JsonPrimitive(rnd.nextBoolean())
            4 -> buildJsonObject { put("x", 1) }
            5 -> JsonArray(listOf(JsonPrimitive("a")))
            else -> if (depth < 2) mutate(el.getValue(target), rnd, depth + 1) else JsonPrimitive("")
        }
        return JsonObject(el.toMutableMap().apply {
            if (replacement == null) remove(target) else put(target, replacement)
        })
    }

    @Test
    fun malformedActions_neverAbortABatch() {
        for (seed in 0 until 400) {
            val rnd = Random(seed)
            val stream = hostStream(rnd)
            val actions = stream.actions.map { if (rnd.nextInt(3) == 0) mutate(it, rnd) as JsonObject else it }
            try {
                var turns = emptyList<ChatTurn>()
                for (a in actions) {
                    // Single-action and multi-action batches take different paths.
                    turns = AhpParser.reduceActionsBatch(turns, listOf(a))
                }
                AhpParser.reduceActionsBatch(emptyList(), actions)
            } catch (e: Exception) {
                fail("seed $seed: malformed action escaped the batch reducer: $e")
            }
        }
    }

    @Test
    fun malformedSnapshots_parseWithoutThrowing() {
        for (seed in 0 until 400) {
            val rnd = Random(seed)
            val turns = buildJsonArray {
                repeat(1 + rnd.nextInt(3)) { t ->
                    add(buildJsonObject {
                        put("id", "turn-$t")
                        put("state", "complete")
                        putJsonObject("message") { put("text", "hi") }
                        put("responseParts", buildJsonArray {
                            add(buildJsonObject { put("kind", "markdown"); put("id", "m$t"); put("content", "x") })
                            add(buildJsonObject {
                                put("kind", "toolCall")
                                putJsonObject("toolCall") {
                                    put("toolCallId", "c$t"); put("toolName", "bash"); put("status", "completed")
                                }
                            })
                        })
                    })
                }
            }
            var snapshot: JsonElement = buildJsonObject { put("turns", turns) }
            repeat(1 + rnd.nextInt(3)) {
                // Mutate inside a random turn or part, not only the top level.
                val obj = snapshot as JsonObject
                val arr = obj["turns"] as? JsonArray
                snapshot = if (arr != null && arr.isNotEmpty() && rnd.nextBoolean()) {
                    val idx = rnd.nextInt(arr.size)
                    val turn = arr[idx]
                    val mutatedTurn = if (turn is JsonObject && rnd.nextBoolean()) {
                        val parts = turn["responseParts"] as? JsonArray
                        if (parts != null && parts.isNotEmpty()) {
                            val p = rnd.nextInt(parts.size)
                            JsonObject(turn.toMutableMap().apply {
                                put("responseParts", JsonArray(parts.toMutableList().also { it[p] = mutate(it[p], rnd) }))
                            })
                        } else mutate(turn, rnd)
                    } else mutate(turn, rnd)
                    JsonObject(obj.toMutableMap().apply { put("turns", JsonArray(arr.toMutableList().also { it[idx] = mutatedTurn })) })
                } else mutate(obj, rnd)
            }
            try {
                (snapshot as? JsonObject)?.let { AhpParser.parseChatSnapshot(it) }
            } catch (e: Exception) {
                fail("seed $seed: snapshot parse threw $e for $snapshot")
            }
        }
    }

    @Test
    fun deltaBypassMerge_keepsTurnsUniqueAndHistoryComplete() {
        for (seed in 0 until 400) {
            val rnd = Random(seed)
            val all = foldSequential(hostStream(rnd).actions)
            if (all.isEmpty()) continue
            // History is a window of the turns; the live cache is an overlapping (possibly older) window.
            val hStart = rnd.nextInt(all.size)
            val history = all.subList(hStart, all.size).map { it.copy(isActive = false) }
            val lStart = rnd.nextInt(all.size)
            val live = all.subList(lStart, minOf(all.size, lStart + 1 + rnd.nextInt(all.size)))
            val pre = live.filter { rnd.nextInt(4) == 0 }.mapTo(HashSet()) { it.id }
            val merged = AhpParser.mergeDeltaBypassTurns(history, live, pre)
            val ctx = "seed $seed"
            assertEquals("$ctx: duplicate ids ${merged.map { it.id }}", merged.size, merged.map { it.id }.toSet().size)
            val mergedIds = merged.map { it.id }
            // Every historical turn survives (the last one may be folded under the first live turn's id).
            history.dropLast(1).forEach { assertTrue("$ctx: lost ${it.id}", it.id in mergedIds) }
            // Order follows the conversation.
            val order = all.map { it.id }
            val idx = mergedIds.mapNotNull { id -> order.indexOf(id).takeIf { it >= 0 } }
            assertEquals("$ctx: out of order $mergedIds", idx.sorted(), idx)
        }
    }
}
