package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.reducePendingMessages
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of [reducePendingMessages] over random streams of pendingMessageSet / Removed,
 * queuedMessagesReordered and turnStarted drawn from a small id pool (so ids collide, change kind, and come back).
 */
class PendingMessagesFuzzTest {

    private fun set(id: String, kind: String, text: String) = buildJsonObject {
        put("type", "chat/pendingMessageSet"); put("kind", kind); put("id", id)
        putJsonObject("message") { put("text", text) }
    }

    private fun removed(id: String) = buildJsonObject { put("type", "chat/pendingMessageRemoved"); put("id", id) }

    private fun reordered(order: List<String>) = buildJsonObject {
        put("type", "chat/queuedMessagesReordered")
        putJsonArray("order") { order.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    }

    private fun turnStarted(turnId: String, queuedId: String?) = buildJsonObject {
        put("type", "chat/turnStarted"); put("turnId", turnId)
        if (queuedId != null) put("queuedMessageId", queuedId)
    }

    private fun randomAction(rnd: Random, current: List<PendingChatMessage>, step: Int): JsonObject {
        val pool = List(5) { "p$it" }
        return when (rnd.nextInt(10)) {
            0, 1, 2, 3 -> set(
                pool.random(rnd),
                if (rnd.nextInt(4) == 0) "steering" else "queued",
                // A blank text is not a message (parseSinglePendingMessage) and must change nothing.
                if (rnd.nextInt(8) == 0) " " else "text $step"
            )
            4, 5 -> removed(if (current.isNotEmpty() && rnd.nextBoolean()) current.random(rnd).id else pool.random(rnd))
            6, 7 -> {
                // The host's new order of its queued messages: a permutation, possibly naming ids we never saw or
                // leaving some of ours out.
                val queued = current.filter { it.kind != "steering" }.map { it.id }.shuffled(rnd)
                val order = queued.filter { rnd.nextInt(5) != 0 } + (if (rnd.nextInt(4) == 0) listOf("unknown$step") else emptyList())
                reordered(order.shuffled(rnd))
            }
            else -> turnStarted("t$step", if (current.isNotEmpty() && rnd.nextBoolean()) current.random(rnd).id else null)
        }
    }

    private fun check(prev: List<PendingChatMessage>, a: JsonObject, next: List<PendingChatMessage>): String? {
        val ids = next.map { it.id }
        if (ids.toSet().size != ids.size) return "duplicate ids $ids"
        val steering = next.indices.filter { next[it].kind == "steering" }
        if (steering.size > 1 || steering.any { it != 0 }) return "steering not alone at the front: $next"
        val type = a["type"]!!.toString().trim('"')
        val id = a["id"]?.toString()?.trim('"')
        when (type) {
            "chat/pendingMessageRemoved" -> if (id in ids) return "$id still pending after its removal"
            "chat/turnStarted" -> {
                val consumed = a["queuedMessageId"]?.toString()?.trim('"')
                if (consumed != null && consumed in ids) return "$consumed still pending after its turn started"
                if (next.any { it !in prev } || next.size != prev.filter { it.id != consumed }.size) return "turnStarted changed others"
            }
            "chat/queuedMessagesReordered" -> {
                if (next.sortedBy { it.id } != prev.sortedBy { it.id }) return "reorder is not a permutation: $prev -> $next"
                val order = (a["order"] as kotlinx.serialization.json.JsonArray).map { it.toString().trim('"') }
                val named = next.filter { it.kind != "steering" && it.id in order }.map { it.id }
                if (named != order.filter { o -> named.contains(o) }) return "reorder ignores the host order $order: $next"
                if (next.firstOrNull()?.kind != prev.firstOrNull()?.kind && prev.any { it.kind == "steering" }) return "steering moved"
            }
            "chat/pendingMessageSet" -> {
                val text = (a["message"] as JsonObject)["text"]!!.toString().trim('"')
                if (text.isBlank()) {
                    if (next != prev) return "blank set changed the list"
                } else {
                    val m = next.singleOrNull { it.id == id } ?: return "set $id missing"
                    if (m.text != text) return "set $id kept old text"
                    // Everything else stays, except an older steering message the single steering slot replaces.
                    val kind = a["kind"]!!.toString().trim('"')
                    val lost = prev.filter { p -> p.id != id && next.none { it.id == p.id } }
                    if (lost.any { !(kind == "steering" && it.kind == "steering") }) return "set $id dropped $lost"
                    // A queued update keeps its place.
                    val before = prev.indexOfFirst { it.id == id }
                    if (kind != "steering" && before >= 0 && next.indexOfFirst { it.id == id } != before) return "set $id moved"
                }
            }
        }
        return null
    }

    @Test
    fun randomPendingStreams_keepInvariants() {
        for (seed in 0L until 5_000L) {
            val rnd = Random(seed)
            var pending = emptyList<PendingChatMessage>()
            val trace = ArrayList<JsonObject>()
            // Ids removed (or consumed) and not set again since: they must never reappear.
            val gone = HashSet<String>()
            repeat(1 + rnd.nextInt(30)) { step ->
                val a = randomAction(rnd, pending, step)
                trace += a
                val next = AhpParser.reducePendingMessages(pending, a)
                check(pending, a, next)?.let { fail -> throw AssertionError("seed $seed step $step: $fail\n${trace.joinToString("\n")}") }
                when (a["type"].toString().trim('"')) {
                    "chat/pendingMessageRemoved" -> gone += a["id"].toString().trim('"')
                    "chat/turnStarted" -> a["queuedMessageId"]?.let { gone += it.toString().trim('"') }
                    "chat/pendingMessageSet" -> if (next.any { it.id == a["id"].toString().trim('"') }) gone -= a["id"].toString().trim('"')
                }
                val back = next.filter { it.id in gone }
                assertTrue("seed $seed step $step: removed ${back.map { it.id }} came back\n${trace.joinToString("\n")}", back.isEmpty())
                pending = next
            }
        }
    }

    /**
     * An `order` naming one queued id twice (a host glitch or a retried reorder merged into one) yields the message
     * twice: duplicate pending ids, and a reorder that is not a permutation. reducePendingMessages, case
     * "chat/queuedMessagesReordered": `order.mapNotNull { byId[it] }` does not de-duplicate.
     */
    @Test
    fun bug_reorderWithRepeatedId_duplicatesMessage() {
        val pending = listOf(PendingChatMessage("a", "queued", "A"), PendingChatMessage("b", "queued", "B"))
        val next = AhpParser.reducePendingMessages(pending, reordered(listOf("b", "a", "b")))
        assertEquals(listOf("b", "a"), next.map { it.id })
    }
}
