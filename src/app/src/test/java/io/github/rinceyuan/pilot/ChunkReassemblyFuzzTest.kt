package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.network.ChunkEncoder
import io.github.rinceyuan.pilot.network.ChunkReassembler
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of [ChunkEncoder] / [ChunkReassembler]: several payloads are chunked with a small
 * envelope limit, their chunks shuffled, interleaved and partly delivered twice, and fed to one reassembler.
 *
 * Whole-message redelivery is dropped before the reassembler by the AWPS sequenceId check (handleIncomingFrame), so
 * only individual chunks are duplicated here: not every chunk of a message is delivered again after it completed.
 */
class ChunkReassemblyFuzzTest {

    private fun randomText(rnd: Random): String {
        // Whole code points: multi-byte UTF-8 sequences then straddle chunk boundaries.
        val alphabet = listOf("a", "b", "X", "0", " ", "\"", "\\", "\n", "{", "}", "[", ",", ":", "é", "中", "文", "😀")
        return buildString { repeat(rnd.nextInt(600)) { append(alphabet.random(rnd)) } }
    }

    private fun payload(rnd: Random, n: Int): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", n)
        put("text", randomText(rnd))
        putJsonArray("items") { repeat(rnd.nextInt(20)) { add(kotlinx.serialization.json.JsonPrimitive(rnd.nextInt())) } }
    }

    private fun JsonObject.kind() = this["kind"]!!.jsonPrimitive.content

    @Test
    fun shuffledInterleavedAndDuplicatedChunks_reassembleEachPayloadExactlyOnce() {
        for (seed in 0L until 3_000L) {
            val rnd = Random(seed)
            val limit = 180 + rnd.nextInt(400)
            val payloads = List(1 + rnd.nextInt(4)) { payload(rnd, it) }
            val streams = payloads.map { p ->
                val env = ChunkEncoder.encode(p, maxEnvelopeBytes = limit)
                env.forEach { assertTrue("seed $seed: envelope over $limit bytes", it.toString().toByteArray().size <= limit) }
                if (env.size == 1 && env[0].kind() == "message") {
                    assertEquals("seed $seed", p, env[0]["data"])
                }
                env.filter { it.kind() == "chunk" }
            }
            // Each message's chunks in random order, some (never all) of them twice, merged into one random stream.
            val perMessage = streams.map { chunks ->
                val dupCount = if (chunks.size > 1) rnd.nextInt(chunks.size) else 0
                (chunks + chunks.shuffled(rnd).take(dupCount)).shuffled(rnd).toMutableList()
            }
            val reassembler = ChunkReassembler()
            val out = ArrayList<JsonElement>()
            val queues = perMessage.filter { it.isNotEmpty() }.toMutableList()
            while (queues.isNotEmpty()) {
                val q = queues[rnd.nextInt(queues.size)]
                reassembler.acceptChunk(q.removeAt(0))?.let { out += it }
                if (q.isEmpty()) queues.remove(q)
            }
            val expected = payloads.filterIndexed { i, _ -> streams[i].isNotEmpty() }
            assertEquals("seed $seed: each chunked payload exactly once", expected.sortedBy { it["id"].toString() }, out.sortedBy { (it as JsonObject)["id"].toString() })
        }
    }
}
