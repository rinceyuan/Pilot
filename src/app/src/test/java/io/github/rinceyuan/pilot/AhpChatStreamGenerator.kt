package io.github.rinceyuan.pilot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.random.Random

/**
 * Seeded random but valid AHP chat action streams, as a host emits them: 1-4 turns (the last one possibly still
 * running), every action after its entity's creation, tool calls following the spec's state machine, input requests
 * with synced drafts, pending messages, resumable errors and their chat/turnResume. Texts mix unicode, escapes and
 * JSON-looking content.
 */
internal object AhpChatStreamGenerator {

    private val texts = listOf(
        "ls", "hello", "修复这个 bug", "emoji 🚀👩‍💻", "quote \" and \\ back", "line\nbreak", "tab\tsep", "\u2028sep\u2029",
        "<b>tag</b>", "a".repeat(40), "混合 mixed ✓", "   padded   ", "{\"json\": [1, 2]}", "$", "null", "0"
    )

    private fun Random.text() = texts[nextInt(texts.size)] + nextInt(100)

    private class Gen(val rnd: Random) {
        val out = ArrayList<JsonObject>()
        var seq = 0
        var pm = 0
        val tools = LinkedHashMap<String, String>() // tool call id -> wire status
        val markdown = ArrayList<String>()
        val reasoning = ArrayList<String>()
        val inputs = LinkedHashMap<String, Boolean>() // request id -> still pending
        val queued = ArrayList<String>()
        var steering: String? = null
    }

    fun generate(rnd: Random): List<JsonObject> {
        val g = Gen(rnd)
        val turnCount = 1 + rnd.nextInt(4)
        for (t in 0 until turnCount) {
            val turnId = "turn-$t"
            // Spec: consuming a queued message is pendingMessageRemoved, then turnStarted naming it.
            val fromQueue = if (g.queued.isNotEmpty() && rnd.nextBoolean()) g.queued.removeAt(0) else null
            if (fromQueue != null) g.out += obj("chat/pendingMessageRemoved") { put("kind", "queued"); put("id", fromQueue) }
            g.out += obj("chat/turnStarted") {
                put("turnId", turnId)
                put("startedAt", "2026-01-01T00:0$t:00Z")
                putJsonObject("message") {
                    put("text", rnd.text())
                    putJsonObject("origin") { put("kind", "user") }
                    if (rnd.nextBoolean()) putJsonObject("model") {
                        put("id", listOf("gpt-5", "claude-x", "M365/claude")[rnd.nextInt(3)])
                        if (rnd.nextBoolean()) putJsonObject("config") { put("reasoningEffort", "high") }
                    }
                }
                fromQueue?.let { put("queuedMessageId", it) }
            }
            g.tools.clear(); g.markdown.clear(); g.reasoning.clear(); g.inputs.clear()
            var last = t == turnCount - 1
            while (true) {
                repeat(rnd.nextInt(14)) { step(g, turnId) }
                if (last && rnd.nextInt(3) == 0) break // the last turn may still be running
                val end = rnd.nextInt(4)
                g.out += when (end) {
                    0 -> obj("chat/turnCancelled") { put("turnId", turnId); put("duration", 100 + rnd.nextInt(900)) }
                    1 -> obj("chat/error") {
                        put("turnId", turnId); put("duration", 100 + rnd.nextInt(900))
                        putJsonObject("part") {
                            put("kind", "error")
                            putJsonObject("error") { put("errorType", "provider"); put("message", listOf("rate limited", "Model is not available", "boom")[rnd.nextInt(3)]) }
                            if (rnd.nextBoolean()) put("resumable", true)
                        }
                    }
                    else -> obj("chat/turnComplete") { put("turnId", turnId); put("duration", 100 + rnd.nextInt(900)) }
                }
                // Tools the end settled are final; a resumed turn streams new ones only.
                g.tools.keys.forEach { g.tools[it] = "ended" }
                g.inputs.keys.forEach { g.inputs[it] = false }
                val resumable = end == 1 && ((g.out.last()["part"] as JsonObject)["resumable"] != null)
                if (resumable && rnd.nextBoolean()) {
                    g.out += obj("chat/turnResume") { put("turnId", turnId) }
                    continue
                }
                break
            }
        }
        return g.out
    }

    private fun step(g: Gen, turnId: String) {
        val rnd = g.rnd
        fun id(prefix: String) = "$turnId-$prefix${g.seq++}"
        fun pick(list: Collection<String>) = list.elementAt(rnd.nextInt(list.size))
        fun toolsIn(vararg s: String) = g.tools.filterValues { it in s }.keys
        when (rnd.nextInt(17)) {
            0, 1 -> {
                val pid = id("md")
                g.markdown += pid
                g.out += obj("chat/responsePart") { put("turnId", turnId); putJsonObject("part") { put("kind", "markdown"); put("id", pid); put("content", rnd.text()) } }
            }
            2, 3 -> if (g.markdown.isNotEmpty()) g.out += obj("chat/delta") { put("turnId", turnId); put("partId", pick(g.markdown)); put("content", rnd.text()) }
            4 -> {
                val pid = id("rs")
                g.reasoning += pid
                g.out += obj("chat/responsePart") { put("turnId", turnId); putJsonObject("part") { put("kind", "reasoning"); put("id", pid); put("content", rnd.text()) } }
            }
            5 -> if (g.reasoning.isNotEmpty()) g.out += obj("chat/reasoning") { put("turnId", turnId); put("partId", pick(g.reasoning)); put("content", rnd.text()) }
            6 -> {
                val cid = id("tc")
                g.tools[cid] = "streaming"
                val name = listOf("bash", "view", "edit", "task_complete")[rnd.nextInt(4)]
                g.out += obj("chat/toolCallStart") {
                    put("turnId", turnId); put("toolCallId", cid); put("toolName", name)
                    put("displayName", if (name == "task_complete") "Task complete" else "Run $name")
                    if (rnd.nextBoolean()) put("intention", rnd.text())
                }
            }
            7 -> if (toolsIn("streaming").isNotEmpty()) g.out += obj("chat/toolCallDelta") {
                put("turnId", turnId); put("toolCallId", pick(toolsIn("streaming")))
                put("content", "{\"command\":\"${rnd.nextInt(100)}")
            }
            8 -> if (toolsIn("streaming", "running").isNotEmpty()) {
                val cid = pick(toolsIn("streaming", "running"))
                val confirm = rnd.nextBoolean() || g.tools[cid] == "running"
                g.tools[cid] = if (confirm) "pending-confirmation" else "running"
                g.out += obj("chat/toolCallReady") {
                    put("turnId", turnId); put("toolCallId", cid)
                    put("invocationMessage", if (rnd.nextBoolean()) JsonPrimitive("Running ${rnd.text()}") else buildJsonObject { put("markdown", "Running **x**") })
                    put("toolInput", "{\"command\":\"${rnd.text()}\"}")
                    if (confirm) {
                        put("confirmationTitle", "Run in terminal")
                        if (rnd.nextBoolean()) putJsonArray("options") {
                            add(buildJsonObject { put("id", "allow"); put("label", "Allow"); put("kind", "approve"); put("group", 0) })
                            add(buildJsonObject { put("id", "skip"); put("label", "Skip"); put("kind", "deny"); put("group", 1) })
                        }
                    } else put("confirmed", "not-needed")
                }
            }
            9 -> if (toolsIn("pending-confirmation").isNotEmpty()) {
                val cid = pick(toolsIn("pending-confirmation"))
                val approved = rnd.nextInt(3) != 0
                g.tools[cid] = if (approved) "running" else "cancelled"
                g.out += obj("chat/toolCallConfirmed") {
                    put("turnId", turnId); put("toolCallId", cid); put("approved", approved)
                    if (approved) {
                        put("confirmed", "user-action")
                        if (rnd.nextInt(4) == 0) put("editedToolInput", "{\"command\":\"edited\"}")
                    } else put("reason", "denied")
                }
            }
            10 -> if (toolsIn("running").isNotEmpty()) g.out += obj("chat/toolCallContentChanged") {
                put("turnId", turnId); put("toolCallId", pick(toolsIn("running")))
                putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "partial ${rnd.text()}") }) }
            }
            11, 12 -> if (toolsIn("running").isNotEmpty()) {
                val cid = pick(toolsIn("running"))
                val needsConfirmation = rnd.nextInt(5) == 0
                val success = rnd.nextInt(4) != 0
                g.tools[cid] = if (needsConfirmation) "pending-result-confirmation" else "completed"
                g.out += obj("chat/toolCallComplete") {
                    put("turnId", turnId); put("toolCallId", cid)
                    putJsonObject("result") {
                        put("success", success)
                        put("pastTenseMessage", "Ran it")
                        if (rnd.nextBoolean()) putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "out ${rnd.text()}") }) }
                        if (!success && rnd.nextBoolean()) putJsonObject("error") { put("message", "exit ${rnd.nextInt(9) + 1}") }
                    }
                    if (needsConfirmation) put("requiresResultConfirmation", true)
                }
            }
            13 -> if (toolsIn("pending-result-confirmation").isNotEmpty()) {
                val cid = pick(toolsIn("pending-result-confirmation"))
                val approved = rnd.nextBoolean()
                g.tools[cid] = if (approved) "completed" else "cancelled"
                g.out += obj("chat/toolCallResultConfirmed") { put("turnId", turnId); put("toolCallId", cid); put("approved", approved) }
            }
            14 -> {
                val pending = g.inputs.filterValues { it }.keys
                when {
                    pending.isEmpty() || rnd.nextInt(3) == 0 -> {
                        val rid = id("in")
                        g.inputs[rid] = true
                        g.out += obj("chat/inputRequested") {
                            putJsonObject("request") {
                                put("id", rid); put("message", rnd.text())
                                putJsonArray("questions") {
                                    add(buildJsonObject { put("id", "q1"); put("title", "Name"); put("kind", "text") })
                                    add(buildJsonObject { put("id", "q2"); put("title", "Why"); put("kind", "text") })
                                }
                            }
                        }
                    }
                    rnd.nextBoolean() -> g.out += obj("chat/inputAnswerChanged") {
                        put("requestId", pick(pending)); put("questionId", listOf("q1", "q2")[rnd.nextInt(2)])
                        if (rnd.nextInt(5) != 0) putJsonObject("answer") {
                            put("state", "draft")
                            putJsonObject("value") { put("kind", "text"); put("value", rnd.text()) }
                        }
                    }
                    else -> {
                        val rid = pick(pending)
                        g.inputs[rid] = false
                        g.out += obj("chat/inputCompleted") {
                            put("requestId", rid)
                            val response = listOf("accept", "accept", "decline", "cancel")[rnd.nextInt(4)]
                            put("response", response)
                            if (response == "accept" && rnd.nextBoolean()) putJsonObject("answers") {
                                putJsonObject("q1") { put("state", "submitted"); putJsonObject("value") { put("kind", "text"); put("value", "final ${rnd.nextInt(9)}") } }
                            }
                        }
                    }
                }
            }
            15 -> {
                val id = "pm${g.pm++}"
                val kind = if (rnd.nextInt(3) == 0) "steering" else "queued"
                if (kind == "steering") g.steering = id else g.queued += id
                g.out += obj("chat/pendingMessageSet") {
                    put("kind", kind); put("id", id)
                    putJsonObject("message") { put("text", rnd.text()); putJsonObject("origin") { put("kind", "user") } }
                }
            }
            else -> when {
                g.steering != null && rnd.nextBoolean() -> {
                    g.out += obj("chat/pendingMessageRemoved") { put("kind", "steering"); put("id", g.steering!!) }
                    g.steering = null
                }
                g.queued.isNotEmpty() -> {
                    val id = g.queued.removeAt(rnd.nextInt(g.queued.size))
                    g.out += obj("chat/pendingMessageRemoved") { put("kind", "queued"); put("id", id) }
                }
                else -> g.out += obj("chat/responsePart") {
                    put("turnId", turnId)
                    putJsonObject("part") { put("kind", "systemNotification"); put("content", "Subagent finished ${rnd.nextInt(9)}") }
                }
            }
        }
    }

    private fun obj(type: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject { put("type", type); body() }

    /** Any JSON value: nulls, booleans, integers, decimals, odd strings, nested arrays and objects. */
    fun junk(rnd: Random, depth: Int = 0): JsonElement = when (if (depth > 3) rnd.nextInt(5) else rnd.nextInt(8)) {
        0 -> JsonNull
        1 -> JsonPrimitive(rnd.nextBoolean())
        2 -> JsonPrimitive(rnd.nextLong(-1_000_000, 1_000_000))
        3 -> JsonPrimitive(listOf("1.5e3", "-0.25", "12345678901234567890")[rnd.nextInt(3)].toBigDecimal())
        4 -> JsonPrimitive(listOf("", "x", "ünï©ødé 🚀", "\u0000\u001f", "\"quoted\"", "ahp-chat:/x", "2026-01-01T00:00:00Z")[rnd.nextInt(7)])
        5 -> JsonArray(List(rnd.nextInt(3)) { junk(rnd, depth + 1) })
        else -> JsonObject((0 until rnd.nextInt(4)).associate { "k$it" to junk(rnd, depth + 1) })
    }

    /** [el] with each node replaced by [junk] with probability [p] (wrong types, nulls, nested unknown objects). */
    fun mutate(rnd: Random, el: JsonElement, p: Double): JsonElement = when {
        rnd.nextDouble() < p -> junk(rnd)
        el is JsonObject -> JsonObject(el.mapValues { mutate(rnd, it.value, p) } +
            (if (rnd.nextInt(8) == 0) mapOf("_unknown" to junk(rnd)) else emptyMap()))
        el is JsonArray -> JsonArray(el.map { mutate(rnd, it, p) })
        else -> el
    }
}
