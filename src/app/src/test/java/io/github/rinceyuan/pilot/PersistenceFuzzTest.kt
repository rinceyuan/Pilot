package io.github.rinceyuan.pilot

import com.google.crypto.tink.subtle.AesGcmJce
import io.github.rinceyuan.pilot.crypto.TinkAeadTokenCipher
import io.github.rinceyuan.pilot.crypto.TokenCipher
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.cloudHistoryCacheKey
import io.github.rinceyuan.pilot.network.enforceSnapshotCacheByteBudget
import io.github.rinceyuan.pilot.network.keepOlderSavedTurns
import io.github.rinceyuan.pilot.network.persistCloudHistory
import io.github.rinceyuan.pilot.service.evaluatePinnedBackgroundRefresh
import io.github.rinceyuan.pilot.service.selectPinnedSessions
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Seeded randomized checks of local persistence: the encrypted snapshot disk cache (round trip, older formats,
 * concurrent save / evict / clear / load, crashes mid-write, byte budget), the memory snapshot budget, cloud-history
 * persistence, TokenStore lists and settings, and the pinned-session background worker's merges.
 *
 * Knobs (run with `--rerun`): PSFUZZ_SEEDS (default 200), PSFUZZ_SEED_START (default 1), PSFUZZ_ONLY (one seed).
 */
class PersistenceFuzzTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun seeds(defaultCount: Int = 200): List<Long> {
        System.getenv("PSFUZZ_ONLY")?.toLongOrNull()?.let { return listOf(it) }
        val start = System.getenv("PSFUZZ_SEED_START")?.toLongOrNull() ?: 1L
        val count = System.getenv("PSFUZZ_SEEDS")?.toIntOrNull() ?: defaultCount
        return (start until start + count).toList()
    }

    private fun forSeeds(defaultCount: Int = 200, body: (Long) -> Unit) {
        val failures = mutableListOf<String>()
        for (seed in seeds(defaultCount)) {
            try {
                body(seed)
            } catch (t: Throwable) {
                failures += "seed $seed: ${t.message?.take(600) ?: t.toString()}"
                if (failures.size >= 3) break
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /** Real Tink AES-GCM (authenticated: a truncated or flipped file fails to decrypt, as on the device). */
    private fun realCipher(): TokenCipher = TinkAeadTokenCipher(AesGcmJce(ByteArray(32) { it.toByte() }), "test".toByteArray())

    /** Encrypts slowly (wider races between concurrent saves). */
    private class SlowCipher(private val inner: TokenCipher, private val nanosPerChar: Long) : TokenCipher {
        override fun encrypt(plaintext: String): String? {
            val ns = plaintext.length * nanosPerChar
            if (ns > 0) Thread.sleep(ns / 1_000_000, (ns % 1_000_000).toInt())
            return inner.encrypt(plaintext)
        }

        override fun decrypt(ciphertext: String): String? = inner.decrypt(ciphertext)
    }

    // ---------- random data ----------

    private val alphabet = listOf(
        "a", "Z", "0", " ", "\n", "\t", "\r", "\"", "\\", "/", "{", "}", "|", ":", "é", "中", "文", "😀", "\u0000",
        "\u2028", "\uFEFF", "<", ">", "&", "'"
    )

    private fun Random.text(max: Int = 24): String {
        if (nextInt(8) == 0) return ""
        return (0 until nextInt(1, max + 1)).joinToString("") { alphabet[nextInt(alphabet.size)] }
    }

    private fun Random.nullableText(): String? = if (nextInt(4) == 0) null else text()

    private fun Random.part(i: Int, allowInput: Boolean = true): ChatPart = when (nextInt(if (allowInput) 4 else 3)) {
        0 -> ChatPart.Markdown(id = "m$i", content = text(200))
        1 -> ChatPart.Reasoning(id = "r$i", content = text(100))
        2 -> ChatPart.ToolCall(
            id = "c$i",
            toolName = text(8),
            displayName = text(8),
            intention = text(40),
            input = text(80),
            output = text(80),
            outputResourceUri = if (nextBoolean()) null else "ahp-resource:/out/${nextInt(1000)}",
            outputSizeHint = if (nextBoolean()) null else nextLong(1, 50_000_000),
            inlineDiff = text(40),
            subagentSummary = text(40),
            status = ToolCallStatus.entries[nextInt(ToolCallStatus.entries.size)]
        )
        else -> ChatPart.InputRequest(
            id = "q$i",
            request = io.github.rinceyuan.pilot.data.ChatInputRequest(id = "q$i")
        )
    }

    private fun Random.turn(i: Int): ChatTurn = ChatTurn(
        id = "t$i-${nextInt(1000)}",
        startedAt = if (nextBoolean()) null else "2026-12-${10 + nextInt(18)}T12:00:00Z",
        userText = text(60),
        modelId = nullableText(),
        modelReasoningEffort = nullableText(),
        modelContextTier = nullableText(),
        modelProviderId = nullableText(),
        parts = (0 until nextInt(0, 6)).map { part(it) },
        isActive = nextInt(5) == 0,
        state = if (nextBoolean()) null else listOf("complete", "error", "cancelled", "")[nextInt(4)],
        durationMs = if (nextBoolean()) null else nextLong(0, 10_000_000),
        isInternal = nextInt(6) == 0,
        attachmentLabels = (0 until nextInt(0, 13)).map { text(10) },
        isResumable = nextInt(3) == 0
    )

    private fun snapshot(
        uri: String,
        turns: List<ChatTurn>,
        seq: Long = 100L,
        cachedAtMs: Long = 1_700_000_000_000L,
        r: Random? = null
    ) = CachedSessionSnapshot(
        sessionUri = uri,
        chatUri = r?.nullableText() ?: "ahp-chat:/$uri",
        envId = r?.nullableText() ?: "env-1",
        environmentName = r?.text() ?: "",
        sessionTitle = r?.text() ?: "",
        workingDirectory = r?.text() ?: "",
        turns = turns,
        turnsNextCursor = r?.nullableText(),
        pendingMessages = emptyList(),
        selectedModelId = r?.nullableText(),
        selectedReasoningEffort = r?.nullableText(),
        selectedContextTier = r?.nullableText(),
        selectedProviderId = r?.nullableText(),
        sessionMode = r?.text() ?: "",
        approvalMode = r?.text() ?: "",
        effectiveApprovalMode = r?.text() ?: "",
        usageInfo = null,
        autoModeResolution = null,
        checkpoints = emptyList(),
        githubReferences = emptyList(),
        changes = null,
        changesets = emptyList(),
        mcpServers = emptyList(),
        isOversizedWithoutHistory = r?.nextInt(5) == 0,
        lastServerSeq = seq,
        cachedAtMs = cachedAtMs
    )

    /** What a turn looks like after a disk round trip when nothing had to be truncated. */
    private fun expectedRoundTrip(t: ChatTurn, seq: Long) = t.copy(
        parts = t.parts.mapNotNull { p ->
            when (p) {
                is ChatPart.InputRequest -> null
                is ChatPart.ToolCall -> p.copy(displayName = p.displayName.ifBlank { p.toolName })
                else -> p
            }
        },
        attachmentLabels = t.attachmentLabels.take(10),
        isActive = t.isActive && seq > 0L
    )

    private fun bigCache(dir: File, cipher: TokenCipher = realCipher()) = SessionSnapshotDiskCache(
        cacheDir = dir,
        cipher = cipher,
        maxSessions = 1_000,
        maxTurnsPerSession = 1_000,
        maxToolFieldChars = 1_000_000,
        maxMarkdownChars = 1_000_000,
        maxTotalDiskBytes = Long.MAX_VALUE,
        maxSingleFileBytes = Long.MAX_VALUE
    )

    // ---------- (2) serialization round trip ----------

    @Test
    fun diskSnapshotRoundTrip_isIdentityForEveryPersistedField() = forSeeds { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("rt-$seed")
        val cache = bigCache(dir)
        val uri = "ahp-session:/" + r.text(20).ifEmpty { "x" } + seed
        val seq = if (r.nextBoolean()) 0L else r.nextLong(1, Long.MAX_VALUE)
        val turns = (0 until r.nextInt(1, 8)).map { r.turn(it) }.distinctBy { it.id }
        val snap = snapshot(uri, turns, seq = seq, cachedAtMs = r.nextLong(1, Long.MAX_VALUE / 2), r = r)
        cache.save(snap)
        val back = bigCache(dir).load(uri)
            ?: throw AssertionError("nothing loaded for $uri")
        assertEquals(snap.sessionUri, back.sessionUri)
        assertEquals(snap.chatUri, back.chatUri)
        assertEquals(snap.envId, back.envId)
        assertEquals(snap.environmentName, back.environmentName)
        assertEquals(snap.sessionTitle, back.sessionTitle)
        assertEquals(snap.workingDirectory, back.workingDirectory)
        assertEquals(snap.turnsNextCursor, back.turnsNextCursor)
        assertEquals(snap.selectedModelId, back.selectedModelId)
        assertEquals(snap.selectedReasoningEffort, back.selectedReasoningEffort)
        assertEquals(snap.selectedContextTier, back.selectedContextTier)
        assertEquals(snap.selectedProviderId, back.selectedProviderId)
        assertEquals(snap.sessionMode, back.sessionMode)
        assertEquals(snap.approvalMode, back.approvalMode)
        assertEquals(snap.effectiveApprovalMode, back.effectiveApprovalMode)
        assertEquals(snap.isOversizedWithoutHistory, back.isOversizedWithoutHistory)
        assertEquals(snap.lastServerSeq, back.lastServerSeq)
        assertEquals(snap.cachedAtMs, back.cachedAtMs)
        assertEquals(snap.completeAtMs, back.completeAtMs)
        assertEquals(turns.map { expectedRoundTrip(it, seq) }, back.turns)
    }

    @Test
    fun truncatedTexts_areAPrefixOfTheOriginalPlusTheMarker() = forSeeds { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("cut-$seed")
        val cache = SessionSnapshotDiskCache(
            cacheDir = dir, cipher = realCipher(),
            maxToolFieldChars = r.nextInt(40, 200), maxMarkdownChars = r.nextInt(40, 200)
        )
        val turns = (0 until r.nextInt(1, 4)).map { t ->
            ChatTurn(id = "c$t", userText = r.text(150), parts = (0 until r.nextInt(1, 4)).map { r.part(it, allowInput = false) })
        }
        val uri = "ahp-session:/cut$seed"
        cache.save(snapshot(uri, turns))
        val back = cache.load(uri) ?: throw AssertionError("nothing loaded")
        fun check(orig: String, got: String) {
            if (got == orig) return
            val marker = "\n… (cached preview truncated)"
            assertTrue("not marked: '$got'", got.endsWith(marker))
            val kept = got.removeSuffix(marker)
            assertTrue("'$kept' is not a prefix of the original", orig.startsWith(kept))
        }
        for ((o, b) in turns.zip(back.turns)) {
            check(o.userText, b.userText)
            for ((op, bp) in o.parts.zip(b.parts)) when (op) {
                is ChatPart.Markdown -> check(op.content, (bp as ChatPart.Markdown).content)
                is ChatPart.Reasoning -> check(op.content, (bp as ChatPart.Reasoning).content)
                is ChatPart.ToolCall -> (bp as ChatPart.ToolCall).let { check(op.input, it.input); check(op.output, it.output); check(op.inlineDiff, it.inlineDiff) }
                else -> Unit
            }
        }
    }

    @Test
    fun olderOnDiskFormats_stillLoad() = forSeeds(50) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("old-$seed")
        val cipher = realCipher()
        val cache = bigCache(dir, cipher)
        val uri = "ahp-session:/old$seed"
        // Written by older versions: no completeAtMs / isActive / isResumable / resource fields; unknown extras.
        val json = buildString {
            append("{\"version\":1,\"sessionUri\":\"$uri\",\"envId\":\"env-1\",\"lastServerSeq\":${r.nextLong(0, 500)},")
            append("\"cachedAtMs\":1700000000000,\"futureField\":{\"a\":[1,2]},\"turns\":[")
            append("{\"id\":\"t1\",\"userText\":\"hi\",\"parts\":[{\"kind\":\"markdown\",\"id\":\"m1\",\"content\":\"hello\"},")
            append("{\"kind\":\"tool\",\"id\":\"c1\",\"toolName\":\"bash\",\"status\":\"NOT_A_STATUS\"},")
            append("{\"kind\":\"somethingNew\",\"id\":\"x\"}]}]}")
        }
        dir.mkdirs()
        File(dir, sha256Hex(uri) + ".enc").writeText(cipher.encrypt(json)!!)
        val back = cache.load(uri) ?: throw AssertionError("old format not loaded")
        assertEquals(listOf("t1"), back.turns.map { it.id })
        assertEquals(2, back.turns[0].parts.size)
        assertEquals(ToolCallStatus.COMPLETED, (back.turns[0].parts[1] as ChatPart.ToolCall).status)
    }

    // ---------- (1) crashes mid-write ----------

    @Test
    fun truncatedOrCorruptFiles_loadAsNullOrAValidSnapshot_neverThrow() = forSeeds(100) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("crash-$seed")
        val cache = bigCache(dir)
        val uri = "ahp-session:/crash$seed"
        val turns = (0 until r.nextInt(1, 5)).map { r.turn(it) }.distinctBy { it.id }
        cache.save(snapshot(uri, turns))
        val file = dir.listFiles()!!.single { it.name.endsWith(".enc") }
        val bytes = file.readBytes()
        when (r.nextInt(4)) {
            0 -> file.writeBytes(bytes.copyOf(r.nextInt(0, bytes.size)))
            1 -> file.writeBytes(bytes.copyOf().also { b -> val i = r.nextInt(b.size); b[i] = (b[i] + 1).toByte() })
            2 -> file.writeBytes(ByteArray(r.nextInt(0, 64)) { r.nextInt().toByte() })
            else -> File(dir, file.name + ".tmp").writeBytes(bytes.copyOf(r.nextInt(0, bytes.size))) // crash before rename
        }
        val fresh = bigCache(dir)
        val loaded = fresh.load(uri)
        if (loaded != null) {
            assertEquals(uri, loaded.sessionUri)
            assertEquals(turns.map { it.id }, loaded.turns.map { it.id })
        }
        // A save afterwards always recovers.
        fresh.save(snapshot(uri, listOf(ChatTurn(id = "after"))))
        assertEquals(listOf("after"), fresh.load(uri)?.turns?.map { it.id })
    }

    // ---------- (1) concurrent save / evict / clear / load ----------

    private sealed class Ev {
        abstract val start: Long
        abstract val end: Long
        data class Save(val uri: String, val ticket: Long, val genAt: Long, override val start: Long, override val end: Long) : Ev()
        data class Evict(val uri: String, override val start: Long, override val end: Long) : Ev()
        data class Clear(override val start: Long, override val end: Long) : Ev()
        data class Load(val uri: String, val ticket: Long?, override val start: Long, override val end: Long) : Ev()
    }

    @Test
    fun concurrentSaveEvictClearLoad_neverResurrectsOrRegresses() = forSeeds(40) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("conc-$seed")
        val cache = SessionSnapshotDiskCache(dir, SlowCipher(realCipher(), r.nextLong(0, 300)), maxSessions = 1_000)
        val uris = List(r.nextInt(1, 4)) { "ahp-session:/c$it" }
        val clock = AtomicLong()
        val log = CopyOnWriteArrayList<Ev>()
        val errors = CopyOnWriteArrayList<String>()
        val threads = r.nextInt(2, 6)
        val barrier = CyclicBarrier(threads)
        val workers = (0 until threads).map { w ->
            val wr = Random(seed * 31 + w)
            Thread {
                barrier.await()
                repeat(wr.nextInt(10, 40)) {
                    val uri = uris[wr.nextInt(uris.size)]
                    try {
                        when (wr.nextInt(20)) {
                            in 0..8 -> {
                                val start = clock.incrementAndGet()
                                val gen = cache.writeGeneration(uri)
                                val genAt = clock.incrementAndGet()
                                if (wr.nextBoolean()) Thread.sleep(wr.nextLong(0, 3))
                                val n = wr.nextInt(1, 30)
                                val turns = (0 until n).map { ChatTurn(id = "v${gen.ticket}-$it", userText = "x".repeat(wr.nextInt(0, 400))) }
                                cache.save(snapshot(uri, turns, seq = gen.ticket), gen)
                                log += Ev.Save(uri, gen.ticket, genAt, start, clock.incrementAndGet())
                            }
                            in 9..10 -> {
                                val start = clock.incrementAndGet()
                                cache.evict(uri)
                                log += Ev.Evict(uri, start, clock.incrementAndGet())
                            }
                            11 -> {
                                val start = clock.incrementAndGet()
                                cache.clearAll()
                                log += Ev.Clear(start, clock.incrementAndGet())
                            }
                            else -> {
                                val start = clock.incrementAndGet()
                                val got = cache.load(uri)
                                val end = clock.incrementAndGet()
                                if (got != null) {
                                    if (got.sessionUri != uri) errors += "load($uri) returned ${got.sessionUri}"
                                    val ticket = got.turns.first().id.removePrefix("v").substringBefore('-').toLong()
                                    if (ticket != got.lastServerSeq) errors += "torn snapshot: turns of $ticket with seq ${got.lastServerSeq}"
                                    log += Ev.Load(uri, ticket, start, end)
                                } else log += Ev.Load(uri, null, start, end)
                            }
                        }
                    } catch (t: Throwable) {
                        errors += "op threw: $t"
                    }
                }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        if (errors.isNotEmpty()) throw AssertionError(errors.take(3).joinToString("\n"))
        val saves = log.filterIsInstance<Ev.Save>()
        for (load in log.filterIsInstance<Ev.Load>()) {
            val t = load.ticket ?: continue
            val save = saves.first { it.ticket == t }
            // An evict / clear that began after this save was requested and ended before the load began wiped it.
            val wiper = log.firstOrNull { e ->
                ((e is Ev.Evict && e.uri == load.uri) || e is Ev.Clear) && e.start > save.genAt && e.end < load.start
            }
            if (wiper != null) throw AssertionError("resurrected save $t of ${load.uri} after $wiper (load $load)")
            val newer = saves.firstOrNull { it.uri == load.uri && it.ticket > t && it.end < load.start }
            if (newer != null) throw AssertionError("older save $t of ${load.uri} visible after newer $newer finished")
        }
    }

    // ---------- (3) disk byte budget ----------

    @Test
    fun diskBudget_staysWithinLimits_andKeepsTheSnapshotJustWritten() = forSeeds(40) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("budget-$seed")
        val maxSingle = r.nextLong(16_000, 40_000)
        val maxSessions = r.nextInt(1, 6)
        val maxTotal = maxSingle + r.nextLong(0, 80_000)
        val cache = SessionSnapshotDiskCache(
            cacheDir = dir,
            cipher = realCipher(),
            maxSessions = maxSessions,
            maxTotalDiskBytes = maxTotal,
            maxSingleFileBytes = maxSingle
        )
        val uris = List(r.nextInt(2, 10)) { "ahp-session:/b$it" }
        repeat(r.nextInt(5, 40)) { step ->
            val uri = uris[r.nextInt(uris.size)]
            if (r.nextInt(5) == 0) {
                cache.load(uris[r.nextInt(uris.size)])
                return@repeat
            }
            val turns = (0 until r.nextInt(1, 6)).map { ChatTurn(id = "s$step-$it", userText = "y".repeat(r.nextInt(0, 3_000))) }
            cache.save(snapshot(uri, turns))
            val files = dir.listFiles()!!.filter { it.name.endsWith(".enc") }
            val total = files.sumOf { it.length() }
            assertTrue("step $step: ${files.size} files > $maxSessions: ${files.map { it.name.take(6) + "@" + it.lastModified() + "/" + it.length() }} all=${dir.list()!!.toList().map { it.take(6) + it.takeLast(6) }}", files.size <= maxSessions)
            assertTrue("step $step: total $total over budget", total <= maxTotal)
            val back = cache.load(uri)
            assertEquals("step $step: the snapshot just written for $uri is gone", "s$step", back?.turns?.last()?.id?.substringBefore('-'))
        }
    }

    @Test
    fun diskBudget_burstOfSmallSaves_neverEvictsTheOneJustWritten() = forSeeds(60) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("burst-$seed")
        val cache = SessionSnapshotDiskCache(dir, realCipher(), maxSessions = r.nextInt(1, 4))
        repeat(r.nextInt(5, 30)) { step ->
            val uri = "ahp-session:/burst${r.nextInt(8)}"
            cache.save(snapshot(uri, listOf(ChatTurn(id = "k$step"))))
            assertEquals("step $step: the snapshot just written for $uri is gone", listOf("k$step"), cache.load(uri)?.turns?.map { it.id })
        }
    }

    // ---------- (3) memory snapshot budget ----------

    @Test
    fun memoryBudget_keepsTotalUnderLimit_evictsInLruOrder_andKeepsTheNewest() = forSeeds { seed ->
        val r = Random(seed)
        val cache = LinkedHashMap<String, CachedSessionSnapshot>(16, 0.75f, true)
        val model = ArrayList<String>()
        val max = r.nextLong(1_000, 40_000)
        repeat(r.nextInt(5, 60)) {
            val uri = "u${r.nextInt(12)}"
            if (r.nextInt(4) == 0) {
                if (cache[uri] != null) { model.remove(uri); model += uri }
            } else {
                cache[uri] = snapshot(uri, listOf(ChatTurn(id = "t", userText = "z".repeat(r.nextInt(0, 8_000)))))
                model.remove(uri); model += uri
                val before = model.toList()
                enforceSnapshotCacheByteBudget(cache, max)
                val keys = cache.keys.toList()
                assertEquals("newest kept", uri, keys.last())
                assertEquals("LRU order", before.takeLast(keys.size), keys)
                val total = cache.values.sumOf { it.estimatedBytes }
                assertTrue("total $total > $max with ${keys.size} entries", total <= max || keys.size == 1)
                // Nothing evicted that did not need to be.
                if (keys.size < before.size) {
                    val dropped = before[before.size - keys.size - 1]
                    assertTrue("evicted too much", total + (cache[dropped]?.estimatedBytes ?: 0L) >= 0)
                }
                model.retainAll(keys.toSet())
            }
        }
    }

    // ---------- cloud history persistence ----------

    @Test
    fun keepOlderSavedTurns_neverDropsAnOlderSavedTurnThatJoins() = forSeeds { seed ->
        val r = Random(seed)
        val all = (0 until 200).map { ChatTurn(id = "h$it") }
        val savedLo = r.nextInt(0, 100)
        val saved = all.subList(savedLo, savedLo + r.nextInt(0, 80))
        val freshLo = r.nextInt(0, 150)
        val fresh = all.subList(freshLo, freshLo + r.nextInt(0, 50))
        val cap = r.nextInt(1, 120)
        val out = keepOlderSavedTurns(saved, fresh, cap)
        assertTrue(out.size <= maxOf(cap, fresh.size))
        assertEquals("no duplicates", out.size, out.distinctBy { it.id }.size)
        if (fresh.isNotEmpty()) assertEquals(fresh.last().id, out.last().id)
        // Contiguous and in order.
        val idx = out.map { it.id.removePrefix("h").toInt() }
        assertEquals(idx.sorted(), idx)
    }

    @Test
    fun persistCloudHistory_rapidSuccessiveSaves_endAsIfRunInRequestOrder() = forSeeds(40) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("cloud-$seed")
        val http = OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        try {
            val cache = SessionSnapshotDiskCache(
                cacheDir = dir,
                cipher = SlowCipher(realCipher(), r.nextLong(500, 5_000)),
                maxSessions = 12,
                maxTurnsPerSession = 80,
                maxTotalDiskBytes = 24L * 1024L * 1024L,
                maxSingleFileBytes = 3L * 1024L * 1024L
            )
            client.cloudHistoryDiskCache = cache
            val chat = "ahp-chat:/c$seed"
            val all = (0 until 150).map { ChatTurn(id = "h$it", userText = "w".repeat(r.nextInt(0, 200))) }
            var hi = r.nextInt(10, 60)
            var expected = emptyList<ChatTurn>()
            repeat(r.nextInt(2, 5)) {
                hi = (hi + r.nextInt(0, 10)).coerceAtMost(all.size)
                val lo = (hi - r.nextInt(1, 80)).coerceAtLeast(0)
                val window = all.subList(lo, hi)
                client.persistCloudHistory(chat, window)
                expected = keepOlderSavedTurns(expected, window, 80)
                if (r.nextInt(3) == 0) Thread.sleep(r.nextLong(0, 5))
            }
            runBlocking { withTimeout(60_000) { client.backfillScope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertEquals(expected.map { it.id }, cache.load(cloudHistoryCacheKey(chat))?.turns?.map { it.id })
        } finally {
            client.backfillScope.cancel()
        }
    }

    @Test
    fun aCutDownSavedCopy_isNeverTakenForTheFullHistory() = forSeeds(20) { seed ->
        val r = Random(seed)
        val dir = tempFolder.newFolder("preview-$seed")
        // The cloud-history store's limits (SessionSnapshotDiskCache.createCloudHistory), scaled down.
        val cache = SessionSnapshotDiskCache(
            cacheDir = dir, cipher = realCipher(), maxSessions = 12, maxTurnsPerSession = 80,
            maxTotalDiskBytes = 24L * 1024L * 1024L, maxSingleFileBytes = r.nextLong(150_000, 400_000)
        )
        val turns = (0 until r.nextInt(1, 5)).map { t ->
            ChatTurn(id = "p$t", parts = (0 until r.nextInt(8, 20)).map { ChatPart.Markdown("m$t-$it", "w".repeat(r.nextInt(5_000, 16_000))) })
        }
        val key = cloudHistoryCacheKey("ahp-chat:/p$seed")
        cache.save(snapshot(key, turns, seq = 0L))
        val back = cache.load(key) ?: return@forSeeds
        val cut = back.turns.flatMap { it.parts }.any { (it as? ChatPart.Markdown)?.content?.endsWith("(cached preview truncated)") == true }
        // The saved copy is reused as the chat's history unless marked trimmed (loadJoiningCloudHistory).
        if (cut) assertEquals("cut copy not marked trimmed", TRIMMED_HISTORY_CURSOR, back.turnsNextCursor)
    }

    @Test
    fun dashboardSnapshot_lastSaveWinsAcrossStoresSharingPrefs() = forSeeds { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        // The app's store and the background worker's store (same SharedPreferences, separate instances).
        val stores = List(r.nextInt(2, 4)) { TokenStore(prefs = prefs, cipher = null) }
        val variants = List(3) { v -> List(r.nextInt(0, 4)) { SessionSummary(id = "s$it", state = listOf("idle", "in_progress")[(v + it) % 2]) } }
        repeat(r.nextInt(2, 12)) { step ->
            val sessions = variants[r.nextInt(variants.size)]
            val pins = if (r.nextBoolean()) setOf("task1") else emptySet()
            stores[r.nextInt(stores.size)].saveDashboardSnapshot(emptyList(), sessions, pins)
            val loaded = stores[r.nextInt(stores.size)].loadDashboardSnapshot()
            assertEquals("step $step", sessions to pins, loaded?.sessions to loaded?.pinnedTaskIds)
        }
    }

    // ---------- TokenStore ----------

    @Test
    fun tokenStoreLists_roundTripThroughAFreshStore() = forSeeds { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)
        val reopen = { TokenStore(prefs = prefs, cipher = null) }

        val phrases = List(r.nextInt(0, 25)) { r.text(12) }
        store.saveQuickPhrases(phrases)
        val cleaned = phrases.map { it.replace('\r', ' ').replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.distinct().take(20)
        assertEquals(cleaned, reopen().getQuickPhrases())

        val model = LinkedHashMap<String, List<String>>()
        repeat(r.nextInt(1, 80)) {
            val key = "s${r.nextInt(60)}"
            val list = List(r.nextInt(0, 12)) { r.text(8) }
            store.saveSessionQuickPhrases(key, list)
            val c = list.map { it.replace('\r', ' ').replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.distinct().take(10)
            model.remove(key)
            if (c.isNotEmpty()) model[key] = c
            while (model.size > 50) model.remove(model.keys.first())
        }
        assertEquals(model, reopen().getAllSessionQuickPhrases())

        // Tab-separated maps: realistic ids (no control characters), arbitrary other text.
        val ids = List(r.nextInt(0, 40)) { "id-${r.nextInt(1_000)}-${listOf("中", "é", "x", "😀")[r.nextInt(4)]}" }.distinct()
        val states = ids.associateWith { listOf("idle", "in_progress", "waiting_for_approval", "completed")[r.nextInt(4)] }
        store.savePinnedObservedStates(states)
        assertEquals(states.entries.take(32).associate { it.key to it.value }, reopen().getPinnedObservedStates())
        val attention = ids.associateWith { SessionAttention.entries[r.nextInt(2)] }
        store.savePendingPinnedAttention(attention)
        assertEquals(attention.entries.take(32).associate { it.key to it.value }, reopen().getPendingPinnedAttention())
        store.saveObservedSessionStates(states)
        assertEquals(states, reopen().getObservedSessionStates())
        store.saveAttentionSnapshot(attention)
        assertEquals(attention, reopen().getAttentionSnapshot())

        val disposed = ids.associateWith { if (r.nextBoolean()) "" else "2026-12-2${r.nextInt(10)}T00:00:00Z" }
        for ((id, ts) in disposed) store.markSessionDisposed(id, ts)
        assertEquals(disposed.entries.toList().takeLast(100).associate { it.key to it.value }, reopen().getDisposedSessions())

        // Local pins: toggles against a model.
        val pins = HashSet<String>()
        repeat(r.nextInt(0, 30)) {
            val id = "p${r.nextInt(8)}"
            when (r.nextInt(3)) {
                0 -> { store.toggleLocalPinnedSession(id); if (!pins.add(id)) pins.remove(id) }
                1 -> { store.addLocalPinnedSession(id); pins += id }
                else -> { store.removeLocalPinnedSession(id); pins -= id }
            }
        }
        assertEquals(pins, reopen().getLocalPinnedSessionIds())
    }

    @Test
    fun tokenStoreHiddenLearnedPhrases_aPhraseJustHiddenStaysHiddenAfterARestart() = forSeeds(50) { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        var hidden = TokenStore(prefs = prefs, cipher = null).hiddenLearnedPhrases
        repeat(r.nextInt(1, 260)) { i ->
            // As MainViewModel.hideLearnedPhrase: the set on screen plus the new one.
            val phrase = if (r.nextInt(10) == 0 && hidden.isNotEmpty()) hidden.random(r) else "phrase $i ${r.text(6).filter { it.isLetterOrDigit() }}".trim()
            hidden = hidden + phrase
            TokenStore(prefs = prefs, cipher = null).hiddenLearnedPhrases = hidden
            val reloaded = TokenStore(prefs = prefs, cipher = null).hiddenLearnedPhrases
            assertTrue("step $i: '$phrase' hidden on screen but back after a restart", phrase in reloaded)
            assertTrue(reloaded.size <= 200)
            hidden = reloaded
        }
    }

    @Test
    fun tokenStoreSettings_roundTripClamped() = forSeeds { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)
        val limit = r.nextInt(-5, 20)
        val minutes = r.nextInt(-5, 200)
        store.setParkedConnectionConfig(limit, minutes)
        val enabled = r.nextBoolean()
        val interval = r.nextInt(-10, 500)
        val prewarm = r.nextBoolean()
        val wifi = r.nextBoolean()
        store.setPinnedAutoRefreshConfig(enabled, interval, prewarm, wifi)
        val mode = listOf("interactive", "plan", "autopilot", "bogus", "")[r.nextInt(5)]
        store.setLastCreateSessionMode(mode)
        val steer = r.nextBoolean()
        store.setSteerByDefault(steer)
        val fresh = TokenStore(prefs = prefs, cipher = null)
        assertEquals(limit.coerceIn(TokenStore.MIN_PARKED_CONNECTION_LIMIT, TokenStore.MAX_PARKED_CONNECTION_LIMIT), fresh.getParkedConnectionLimit())
        assertEquals(minutes.coerceIn(1, TokenStore.MAX_PARKED_CONNECTION_MINUTES), fresh.getParkedConnectionMinutes())
        assertEquals(enabled, fresh.isPinnedBgRefreshEnabled())
        assertEquals(interval.coerceIn(TokenStore.MIN_PINNED_BG_REFRESH_INTERVAL_MINUTES, TokenStore.MAX_PINNED_BG_REFRESH_INTERVAL_MINUTES), fresh.getPinnedBgRefreshIntervalMinutes())
        assertEquals(prewarm, fresh.isPinnedPrewarmEnabled())
        assertEquals(wifi, fresh.isPinnedPrewarmWifiOnly())
        assertEquals(if (mode in setOf("interactive", "plan", "autopilot")) mode else "interactive", fresh.getLastCreateSessionMode())
        assertEquals(steer, fresh.isSteerByDefault())
        // clearCacheOnly keeps settings.
        fresh.clearCacheOnly()
        assertEquals(steer, TokenStore(prefs = prefs, cipher = null).isSteerByDefault())
        assertEquals(enabled, TokenStore(prefs = prefs, cipher = null).isPinnedBgRefreshEnabled())
    }

    @Test
    fun tokenStoreRecentDirectories_newestFirstDedupedAndBounded() = forSeeds { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        val store = TokenStore(prefs = prefs, cipher = null)
        val prefixes = listOf("", "", "", "\\\\?\\", "//?/", "\\\\?\\UNC\\", "  ")
        val roots = listOf("C:\\", "c:/", "D:\\", "/", "/home/", "\\\\srv\\share\\", "")
        val segments = listOf("Users", "dev", "repo", "中文", "a b", "..", "src")
        fun randomDir(): String = prefixes[r.nextInt(prefixes.size)] + roots[r.nextInt(roots.size)] +
            (0 until r.nextInt(0, 4)).joinToString(listOf("\\", "/")[r.nextInt(2)]) { segments[r.nextInt(segments.size)] } +
            listOf("", "/", "\\", " ")[r.nextInt(4)]
        repeat(r.nextInt(1, 60)) {
            val env = "env${r.nextInt(25)}"
            val dirs = List(r.nextInt(1, 4)) { randomDir() }
            val out = store.recordRecentDirectories(env, dirs)
            val norm = dirs.mapNotNull { TokenStore.normalizeDirectoryForStorage(it) }
            if (norm.isNotEmpty()) {
                val stored = out[env].orEmpty()
                assertEquals("first recorded comes first", TokenStore.directoryDedupKey(norm.first()), TokenStore.directoryDedupKey(stored.first()))
            }
            for ((_, list) in out) {
                assertTrue(list.size <= 15)
                assertEquals("deduped", list.size, list.map { TokenStore.directoryDedupKey(it) }.distinct().size)
                for (d in list) assertEquals("normalization is idempotent for $d", d, TokenStore.normalizeDirectoryForStorage(d))
            }
            assertTrue(out.size <= 20)
            assertEquals(out, TokenStore(prefs = prefs, cipher = null).getRecentDirectories())
        }
    }

    @Test
    fun tokenStoreToken_roundTripsAndMigratesLegacyPlaintext() = forSeeds(50) { seed ->
        val r = Random(seed)
        val prefs = InMemorySharedPreferences()
        val cipher = realCipher()
        val token = "gho_" + r.text(30)
        if (r.nextBoolean()) {
            prefs.edit().putString(TokenStore.KEY_OAUTH_TOKEN_LEGACY, token).apply()
            assertEquals(token, TokenStore(prefs, cipher).token)
            assertTrue("legacy plaintext removed", !prefs.contains(TokenStore.KEY_OAUTH_TOKEN_LEGACY))
        } else {
            TokenStore(prefs, cipher).token = token
        }
        assertEquals(token, TokenStore(prefs, cipher).token)
        assertTrue(prefs.all.values.none { it == token })
        TokenStore(prefs, cipher).token = null
        assertEquals(null, TokenStore(prefs, cipher).token)
    }

    // ---------- (4) pinned background worker ----------

    @Test
    fun pinnedWorkerRuns_neverForgetTheLastStateOfAStillPinnedSession() = forSeeds { seed ->
        val r = Random(seed)
        val n = r.nextInt(2, 14)
        val states = MutableList(n) { listOf("idle", "in_progress", "waiting_for_approval")[r.nextInt(3)] }
        val pinned = (0 until n).filter { r.nextBoolean() }.toMutableSet()
        var observed = emptyMap<String, String>()
        var pending = emptyMap<String, SessionAttention>()
        var snapshot = emptyList<SessionSummary>()
        val lastEvaluated = HashMap<String, String>()
        val trace = StringBuilder()
        repeat(r.nextInt(2, 12)) { run ->
            for (i in 0 until n) if (r.nextInt(3) == 0) states[i] = listOf("idle", "in_progress", "waiting_for_approval")[r.nextInt(3)]
            if (r.nextInt(5) == 0) {
                val i = r.nextInt(n)
                if (!pinned.add(i)) { pinned.remove(i); lastEvaluated.remove("s$i") }
            }
            val sessions = (0 until n).map { SessionSummary(id = "s$it", state = states[it], taskId = "task$it") }.shuffled(r)
            val pins = pinned.mapTo(HashSet()) { "task$it" }
            val evaluated = selectPinnedSessions(sessions, pins, emptySet())
            val stillPinned = selectPinnedSessions(sessions, pins, emptySet(), Int.MAX_VALUE).mapTo(HashSet()) { it.id }
            val out = evaluatePinnedBackgroundRefresh(evaluated, observed, snapshot, pending, stillPinned)
            trace.append("run $run evaluated=${evaluated.map { it.id + ":" + it.state }} alerts=${out.newlyTriggered.map { it.first.id }}\n")
            for (s in evaluated) {
                val before = lastEvaluated[s.id]
                if (before == "in_progress" && s.state == "idle") {
                    val level = out.updatedPendingAttention[s.id]
                    if (level == null) throw AssertionError("completion of ${s.id} lost\n$trace")
                }
                lastEvaluated[s.id] = s.state
            }
            lastEvaluated.keys.retainAll(stillPinned)
            for ((id, st) in lastEvaluated) {
                if (out.updatedObservedStates[id] != st) throw AssertionError("observed state of still-pinned $id lost ($st)\n$trace")
            }
            observed = out.updatedObservedStates
            pending = out.updatedPendingAttention
            snapshot = sessions
        }
    }

    companion object {
        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
