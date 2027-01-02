package io.github.rinceyuan.pilot

import android.util.JsonReader
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.network.CmcApiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import kotlin.random.Random

/**
 * The cloud history download (`tasks/{id}/events`, AHP media type) is parsed while it streams
 * ([CmcApiClient.parseAhpHistoryEvents], android.util.JsonReader, see the JVM stand-in in src/test/java/android/util).
 * Fuzzed against a tree reading of the same document: the same turns whatever the field order, unknown fields
 * (nested too), nulls, wrongly typed known fields, non-object events, unicode escapes and huge strings; and on
 * malformed or truncated input nothing but an IOException escapes.
 */
class CloudHistoryStreamingFuzzTest {

    private val api = CmcApiClient(OkHttpClient())
    private val chat = "ahp-chat:/main"

    // ---- reference: the documented semantics on a parsed tree ------------------------------------------------------

    /** What the streaming reader keeps of an action value (see CmcApiClient.readJsonElement). */
    private fun streamed(el: JsonElement, depth: Int = 0): JsonElement {
        if (depth > 16) return JsonNull
        return when (el) {
            is JsonObject -> JsonObject(el.mapValues { (k, v) ->
                if (k == "data" && depth >= 2 && v is JsonPrimitive && v.isString) JsonPrimitive(if (v.content.length > 256) "" else v.content)
                else streamed(v, depth + 1)
            })
            is JsonArray -> JsonArray(el.map { streamed(it, depth + 1) })
            JsonNull -> JsonNull
            is JsonPrimitive -> when {
                el.isString -> JsonPrimitive(el.content.take(20_000))
                el.booleanOrNull != null -> el
                else -> el.content.toLongOrNull()?.let(::JsonPrimitive) ?: el.content.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(el.content)
            }
        }
    }

    /** A string, number or boolean as text; anything else is absent. */
    private fun text(el: JsonElement?): String? = (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private fun reference(doc: JsonElement): List<ChatTurn> {
        val events = (doc as? JsonObject)?.get("events") as? JsonArray ?: return emptyList()
        var turns = emptyList<ChatTurn>()
        for (e in events) {
            val ev = e as? JsonObject ?: continue
            val data = (ev["payload"] as? JsonObject)?.get("data") as? JsonObject
            if (!text(data?.get("rejectionReason")).isNullOrBlank()) continue
            val action = data?.get("action")?.let { streamed(it) } as? JsonObject
            turns = CmcApiClient.reduceAhpHistoryRecord(turns, text(ev["root_chat_uri"]), text(data?.get("channel")), action)
        }
        return turns.map { if (it.isActive) it.copy(isActive = false) else it }
    }

    private fun streamParse(text: String): List<ChatTurn> = JsonReader(StringReader(text)).use { api.parseAhpHistoryEvents(it) }

    // ---- document generator --------------------------------------------------------------------------------------

    private fun Random.junk(depth: Int = 0): JsonElement = AhpChatStreamGenerator.junk(this, depth)

    /** A value of the wrong JSON type for a field that should hold [expected]. */
    private fun Random.wrongType(expected: String): JsonElement {
        while (true) {
            val v = junk(2)
            val kind = when (v) { is JsonObject -> "object"; is JsonArray -> "array"; JsonNull -> "null"; is JsonPrimitive -> if (v.isString) "string" else "scalar" }
            if (kind != expected) return v
        }
    }

    private fun Random.document(actions: List<JsonObject>): JsonObject {
        val events = ArrayList<JsonElement>()
        for (a in actions) {
            if (nextInt(12) == 0) events += junk()
            val data = LinkedHashMap<String, JsonElement>()
            data["channel"] = when (nextInt(20)) {
                0 -> JsonPrimitive("ahp-chat:/subagent")
                1 -> wrongType("string")
                else -> JsonPrimitive(chat)
            }
            data["action"] = if (nextInt(40) == 0) wrongType("object") else a
            when (nextInt(12)) {
                0 -> data["rejectionReason"] = JsonPrimitive("chat/turnStarted rejected: turn is already active")
                1 -> data["rejectionReason"] = wrongType("string")
                2 -> data["rejectionReason"] = JsonPrimitive("")
            }
            if (nextInt(4) == 0) data["serverSeq"] = JsonPrimitive(nextLong(1, 1L shl 40))
            if (nextInt(6) == 0) data["origin"] = junk()
            val payload = LinkedHashMap<String, JsonElement>()
            payload["data"] = if (nextInt(50) == 0) wrongType("object") else JsonObject(data.shuffled(this))
            if (nextInt(4) == 0) payload["type"] = JsonPrimitive("action")
            val ev = LinkedHashMap<String, JsonElement>()
            ev["payload"] = if (nextInt(50) == 0) wrongType("object") else JsonObject(payload.shuffled(this))
            when (nextInt(10)) {
                0 -> {}
                1 -> ev["root_chat_uri"] = JsonNull
                2 -> ev["root_chat_uri"] = wrongType("string")
                else -> ev["root_chat_uri"] = JsonPrimitive(chat)
            }
            if (nextBoolean()) ev["id"] = JsonPrimitive("ev-${nextInt(1_000_000)}")
            if (nextInt(3) == 0) ev["created_at"] = JsonPrimitive("2026-01-01T00:00:00Z")
            if (nextInt(5) == 0) ev["extra"] = junk()
            events += JsonObject(ev.shuffled(this))
        }
        val root = LinkedHashMap<String, JsonElement>()
        root["events"] = JsonArray(events)
        if (nextBoolean()) root["next_cursor"] = if (nextBoolean()) JsonNull else JsonPrimitive("c${nextInt(99)}")
        if (nextInt(3) == 0) root["meta"] = junk()
        return JsonObject(root.shuffled(this))
    }

    private fun <V> Map<String, V>.shuffled(rnd: Random): Map<String, V> = entries.shuffled(rnd).associate { it.key to it.value }

    /** Huge strings and inline binary payloads, which the streaming reader caps (20 000 chars, "data" > 256 chars). */
    private fun Random.withHugeStrings(actions: List<JsonObject>): List<JsonObject> = actions.map { a ->
        when {
            a["type"] == JsonPrimitive("chat/delta") && nextInt(10) == 0 ->
                JsonObject(a + ("content" to JsonPrimitive("長".repeat(15_000 + nextInt(10_000)))))
            a["type"] == JsonPrimitive("chat/toolCallContentChanged") && nextInt(3) == 0 ->
                JsonObject(a + ("content" to JsonArray(listOf(
                    buildJsonObject { put("type", "embeddedResource"); put("data", "A".repeat(200 + nextInt(200))); put("text", "shot") }
                ))))
            else -> a
        }
    }

    /** JSON text with random whitespace and characters randomly written as \u escapes. */
    private fun Random.write(el: JsonElement, sb: StringBuilder = StringBuilder()): StringBuilder {
        fun ws() { if (nextInt(6) == 0) sb.append(listOf(" ", "\n", "\t", "\r\n  ")[nextInt(4)]) }
        fun str(s: String) {
            sb.append('"')
            for (c in s) when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c < ' ' -> sb.append("\\u%04x".format(c.code))
                nextInt(30) == 0 -> sb.append("\\u%04X".format(c.code))
                c == '/' && nextBoolean() -> sb.append("\\/")
                else -> sb.append(c)
            }
            sb.append('"')
        }
        ws()
        when (el) {
            is JsonObject -> {
                sb.append('{')
                el.entries.forEachIndexed { i, (k, v) -> if (i > 0) sb.append(','); ws(); str(k); ws(); sb.append(':'); write(v, sb) }
                ws(); sb.append('}')
            }
            is JsonArray -> {
                sb.append('[')
                el.forEachIndexed { i, v -> if (i > 0) sb.append(','); write(v, sb) }
                ws(); sb.append(']')
            }
            is JsonPrimitive -> if (el.isString) str(el.content) else sb.append(el.content)
        }
        ws()
        return sb
    }

    // ---- properties ----------------------------------------------------------------------------------------------

    private val seeds = System.getenv("PILOT_FUZZ_SEEDS")?.toLongOrNull() ?: 2000L

    @Test
    fun streamingParse_matchesTreeReading() {
        val failures = ArrayList<String>()
        for (seed in 0L until seeds) {
            val rnd = Random(seed)
            val actions = AhpChatStreamGenerator.generate(rnd).let { if (rnd.nextInt(3) == 0) rnd.withHugeStrings(it) else it }
            val doc = rnd.document(actions)
            val text = rnd.write(doc).toString()
            val tree = Json.parseToJsonElement(text)
            val want = runCatching { reference(tree) }
            val got = runCatching { streamParse(text) }
            if (got.exceptionOrNull() != null || want.exceptionOrNull() != null) {
                failures += "seed $seed: stream ${got.exceptionOrNull()} / tree ${want.exceptionOrNull()}"
            } else if (got.getOrThrow() != want.getOrThrow()) {
                val g = got.getOrThrow(); val w = want.getOrThrow()
                val i = (0 until maxOf(g.size, w.size)).first { g.getOrNull(it) != w.getOrNull(it) }
                failures += "seed $seed: turn $i\n  stream: ${g.getOrNull(i)}\n  tree:   ${w.getOrNull(i)}"
            }
        }
        assertTrue("${failures.size} of $seeds documents:\n" + failures.take(5).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun anActionOfAnotherShape_doesNotFailTheWholeHistory() {
        val text = """{"events":[
            {"payload":{"data":{"channel":"$chat","action":{"type":"chat/turnStarted","turnId":"t1","startedAt":"2026-01-01T00:00:00Z","message":{"text":"hi"}}}}},
            {"payload":{"data":{"channel":"$chat","action":{"type":{"name":"chat/delta"},"turnId":"t1"}}}},
            {"payload":{"data":{"channel":"$chat","action":{"type":"chat/turnComplete","turnId":"t1","duration":3}}}}]}"""
        val turns = streamParse(text)
        assertEquals(listOf("t1"), turns.map { it.id })
        assertEquals("completed", turns.single().state)
    }

    @Test
    fun malformedOrTruncatedDownload_failsOnlyWithAnIoError() {
        val failures = ArrayList<String>()
        for (seed in 0L until seeds) {
            val rnd = Random(seed)
            val text = rnd.write(rnd.document(AhpChatStreamGenerator.generate(rnd))).toString()
            val broken = when (rnd.nextInt(4)) {
                0 -> text.substring(0, rnd.nextInt(text.length)) // connection cut mid-download
                1 -> text.substring(0, rnd.nextInt(text.length)) + text.substring(rnd.nextInt(text.length))
                2 -> StringBuilder(text).also { sb -> repeat(1 + rnd.nextInt(3)) { sb.setCharAt(rnd.nextInt(sb.length), "{}[]\",:x0 \\"[rnd.nextInt(11)]) } }.toString()
                else -> listOf("", "null", "[]", "\"events\"", "{\"events\":{}}", "<html>502</html>", "{\"events\":[1,\"x\",null,[]]}")[rnd.nextInt(7)]
            }
            val err = runCatching { streamParse(broken) }.exceptionOrNull()
            // The framework reader reports a malformed \u escape as NumberFormatException, not as an IOException.
            val readerError = err is java.io.IOException || (err is NumberFormatException && err.message.orEmpty().startsWith("\\u"))
            if (err != null && !readerError) failures += "seed $seed: $err at ${err.stackTrace.firstOrNull { it.className.contains("pilot.network") }} on ${broken.take(300)}"
        }
        assertTrue("${failures.size} of $seeds inputs:\n" + failures.take(5).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun anyWellFormedDocument_neverThrows() {
        val failures = ArrayList<String>()
        for (seed in 0L until seeds) {
            val rnd = Random(seed)
            // Valid actions with one field of each of a few of them replaced by a value of another type.
            val actions = AhpChatStreamGenerator.generate(rnd).map { a ->
                if (rnd.nextInt(4) != 0) a else {
                    val key = a.keys.elementAt(rnd.nextInt(a.size))
                    JsonObject(a + (key to rnd.junk(1)))
                }
            }
            val text = rnd.write(rnd.document(actions)).toString()
            val err = runCatching { streamParse(text) }.exceptionOrNull()
            if (err != null) failures += "seed $seed: $err at ${err.stackTrace.firstOrNull { it.className.contains("pilot.network") }}"
        }
        assertTrue("${failures.size} of $seeds documents:\n" + failures.take(5).joinToString("\n"), failures.isEmpty())
    }
}
