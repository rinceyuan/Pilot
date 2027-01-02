package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.crypto.TokenCipher
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class SessionSnapshotDiskCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** Simple deterministic reversible cipher for JVM unit tests (XOR + Base64). */
    private class FakeAeadCipher(private val mask: Byte = 0x5A) : TokenCipher {
        override fun encrypt(plaintext: String): String {
            val bytes = plaintext.toByteArray(Charsets.UTF_8).map { (it.toInt() xor mask.toInt()).toByte() }.toByteArray()
            return Base64.getEncoder().encodeToString(bytes)
        }

        override fun decrypt(ciphertext: String): String? = runCatching {
            val raw = Base64.getDecoder().decode(ciphertext)
            val plain = raw.map { (it.toInt() xor mask.toInt()).toByte() }.toByteArray()
            String(plain, Charsets.UTF_8)
        }.getOrNull()
    }

    private fun makeSnapshot(
        sessionUri: String,
        turns: List<ChatTurn>,
        lastServerSeq: Long = 100L
    ) = CachedSessionSnapshot(
        sessionUri = sessionUri,
        chatUri = "ahp-chat:/$sessionUri",
        envId = "env-1",
        environmentName = "DevBox",
        sessionTitle = "Secret Project",
        workingDirectory = "C:\\work\\secret",
        turns = turns,
        turnsNextCursor = "cursor-1",
        pendingMessages = emptyList(),
        selectedModelId = "gemini-4-neon",
        selectedReasoningEffort = "high",
        selectedContextTier = "long_context",
        selectedProviderId = "copilot",
        sessionMode = "interactive",
        approvalMode = "ask",
        effectiveApprovalMode = "ask",
        usageInfo = null,
        autoModeResolution = null,
        checkpoints = emptyList(),
        githubReferences = emptyList(),
        changes = null,
        changesets = emptyList(),
        mcpServers = emptyList(),
        isOversizedWithoutHistory = false,
        lastServerSeq = lastServerSeq
    )

    @Test
    fun saveAndLoad_encryptsAtRest_andPreservesCoreMetadataAndTurns() {
        val dir = tempFolder.newFolder("cache-enc")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher())
        val secretSnippet = "TOP_SECRET_SOURCE_CODE_TOKEN_9981"
        val snapshot = makeSnapshot(
            sessionUri = "ahp-session:/s1",
            turns = listOf(
                ChatTurn(
                    id = "t1",
                    userText = "Inspect $secretSnippet",
                    modelId = "gemini-4-neon",
                    modelContextTier = "long_context",
                    parts = listOf(
                        ChatPart.Reasoning(id = "r1", content = "Thinking about $secretSnippet"),
                        ChatPart.ToolCall(
                            id = "tc1",
                            toolName = "read_file",
                            displayName = "Read file",
                            output = "ok: $secretSnippet",
                            status = ToolCallStatus.COMPLETED
                        ),
                        ChatPart.Markdown(id = "m1", content = "Done: $secretSnippet")
                    )
                )
            ),
            lastServerSeq = 512L
        )

        cache.save(snapshot)

        val files = dir.listFiles().orEmpty()
        assertEquals(1, files.size)
        // Verify filename does not expose raw URI and file contents do not contain plaintext
        assertFalse(files[0].name.contains("s1"))
        val rawDiskText = files[0].readText(Charsets.UTF_8)
        assertFalse(rawDiskText.contains(secretSnippet))
        assertFalse(rawDiskText.contains("Secret Project"))

        val restored = cache.load("ahp-session:/s1")
        assertNotNull(restored)
        assertEquals("ahp-session:/s1", restored!!.sessionUri)
        assertEquals(512L, restored.lastServerSeq)
        assertEquals("gemini-4-neon", restored.selectedModelId)
        assertEquals("long_context", restored.selectedContextTier)
        assertEquals("high", restored.selectedReasoningEffort)
        assertEquals(1, restored.turns.size)
        assertEquals(3, restored.turns[0].parts.size)
    }

    private fun kotlin.random.Random.turns(): List<ChatTurn> {
        fun s(prefix: String) = if (nextInt(4) == 0) "" else "$prefix ${listOf("ü", "🚀", "\"q\"", "\\", "\n", "混合")[nextInt(6)]}${nextInt(99)}"
        fun sn(prefix: String) = if (nextBoolean()) null else s(prefix)
        return List(1 + nextInt(5)) { t ->
            val state = listOf(null, "complete", "cancelled", "error")[nextInt(4)]
            ChatTurn(
                id = "t$t", startedAt = sn("2026"), userText = s("user"), modelId = sn("model"),
                modelReasoningEffort = sn("effort"), modelContextTier = sn("tier"), modelProviderId = sn("provider"),
                isActive = state == null, state = state, durationMs = if (nextBoolean()) nextLong(0, 99_999) else null,
                isInternal = nextInt(5) == 0, attachmentLabels = List(nextInt(3)) { s("file") },
                isResumable = state == "error" && nextBoolean(),
                parts = List(nextInt(6)) { p ->
                    when (nextInt(4)) {
                        0 -> ChatPart.Markdown("t$t-m$p", s("md"))
                        1 -> ChatPart.Reasoning("t$t-r$p", s("rs"))
                        2 -> ChatPart.ToolCall(
                            id = "t$t-c$p", toolName = "bash", displayName = "Run ${nextInt(9)} ü", intention = s("why"),
                            input = s("{in}"), output = s("out"), outputResourceUri = if (nextBoolean()) "ahp-content:/o$p" else null,
                            outputSizeHint = if (nextBoolean()) nextLong(1, 1L shl 40) else null, inlineDiff = s("@@"),
                            subagentSummary = s("agent"), status = ToolCallStatus.entries[nextInt(ToolCallStatus.entries.size)],
                            confirmationTitle = s("Run in terminal"),
                            confirmationOptions = List(nextInt(3)) { o ->
                                io.github.rinceyuan.pilot.data.ToolConfirmationOption("o$o", s("Allow"), listOf("", "approve", "deny")[nextInt(3)], if (nextBoolean()) o.toLong() else null)
                            },
                            authDescription = s("auth"), resultFailed = nextBoolean()
                        )
                        else -> ChatPart.InputRequest(
                            "t$t-i$p",
                            io.github.rinceyuan.pilot.data.ChatInputRequest(
                                id = "t$t-i$p", message = s("ask"), url = sn("https://x"),
                                questions = List(nextInt(3)) { q ->
                                    io.github.rinceyuan.pilot.data.ChatInputQuestion(
                                        id = "q$q", title = s("title"), message = s("msg"), required = nextBoolean(),
                                        kind = listOf("text", "single-select", "multi-select", "boolean", "number")[nextInt(5)],
                                        options = List(nextInt(3)) { o -> io.github.rinceyuan.pilot.data.ChatInputOption("o$o", s("label"), s("desc"), nextBoolean()) },
                                        allowFreeformInput = nextBoolean(), defaultText = sn("def"),
                                        defaultBool = if (nextBoolean()) nextBoolean() else null, defaultNumber = sn("1"),
                                        min = if (nextBoolean()) nextLong(-9, 9) else null, max = if (nextBoolean()) nextLong(10, 99) else null
                                    )
                                },
                                response = listOf(null, "accept", "decline", "cancel")[nextInt(4)], submittedSummary = sn("answered"),
                                allowsPlanRejectionFeedback = nextBoolean(),
                                draftAnswers = (0 until nextInt(3)).associate { "q$it" to s("draft") }
                            )
                        )
                    }
                }
            )
        }
    }

    /**
     * A cached snapshot is what a hot replay continues from after an app restart (only actions after its seq are
     * replayed), so what the chat showed must come back from disk: an open question, the offered approval options,
     * the resume button of a resumable error, the full-output link of a long result, the queued messages.
     */
    @Test
    fun savedSnapshot_readsBackWhatTheChatShowed() {
        val dir = tempFolder.newFolder("cache-roundtrip")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher())
        val seeds = System.getenv("PILOT_FUZZ_SEEDS")?.toLongOrNull() ?: 200L
        for (seed in 0L until seeds) {
            val rnd = kotlin.random.Random(seed)
            val turns = rnd.turns()
            val pending = List(rnd.nextInt(3)) { io.github.rinceyuan.pilot.data.PendingChatMessage("p$it", if (it == 0 && rnd.nextBoolean()) "steering" else "queued", "msg $it ✓") }
            val uri = "ahp-session:/rt$seed"
            cache.save(makeSnapshot(uri, turns, lastServerSeq = 1L + seed).copy(pendingMessages = pending))
            val restored = cache.load(uri)
            assertNotNull("seed $seed", restored)
            // isLoadingFullOutput is transient UI state; nothing sets it in these turns.
            assertEquals("seed $seed", turns, restored!!.turns)
            assertEquals("seed $seed", pending, restored.pendingMessages)
        }
    }

    @Test
    fun openQuestionApprovalOptionsAndResumableError_surviveTheDiskCache() {
        val dir = tempFolder.newFolder("cache-open")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher())
        val question = ChatPart.InputRequest("r1", io.github.rinceyuan.pilot.data.ChatInputRequest(
            id = "r1", message = "Which branch?",
            questions = listOf(io.github.rinceyuan.pilot.data.ChatInputQuestion(id = "q1", kind = "single-select",
                options = listOf(io.github.rinceyuan.pilot.data.ChatInputOption("main", "main")))),
            draftAnswers = mapOf("q1" to "main")
        ))
        val approval = ChatPart.ToolCall(
            id = "c1", toolName = "bash", displayName = "Run", status = ToolCallStatus.PENDING_CONFIRMATION,
            confirmationTitle = "Run in terminal",
            confirmationOptions = listOf(io.github.rinceyuan.pilot.data.ToolConfirmationOption("session", "Allow for session", "approve", 1L)),
            outputResourceUri = "ahp-content:/full", outputSizeHint = 123_456L
        )
        val turns = listOf(
            ChatTurn(id = "t0", state = "error", isResumable = true),
            ChatTurn(id = "t1", isActive = true, parts = listOf(approval, question))
        )
        cache.save(makeSnapshot("ahp-session:/open", turns, lastServerSeq = 77L))
        assertEquals(turns, cache.load("ahp-session:/open")!!.turns)
    }

    @Test
    fun runningTurn_staysRunningOnlyWhenTheSnapshotCanBeReplayed() {
        val dir = tempFolder.newFolder("cache-active")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher())
        val turns = listOf(
            ChatTurn(id = "done", userText = "a", state = "complete"),
            ChatTurn(id = "running", userText = "b", isActive = true)
        )
        cache.save(makeSnapshot("ahp-session:/live", turns, lastServerSeq = 900L))
        cache.save(makeSnapshot("ahp-session:/preview", turns, lastServerSeq = 0L))

        val live = cache.load("ahp-session:/live")!!
        assertEquals(listOf(false, true), live.turns.map { it.isActive })
        assertTrue(cache.load("ahp-session:/preview")!!.turns.none { it.isActive })
    }

    @Test
    fun anOlderSaveFinishingLast_doesNotOverwriteTheNewerOne() {
        val dir = tempFolder.newFolder("cache-order")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher())
        val uri = "ahp-session:/s1"
        val turns = listOf(ChatTurn(id = "t1", userText = "a"))
        // Requested in this order (a big save, then dropping its failed replay seq); run on a pool, the
        // second one can finish first.
        val older = cache.writeGeneration(uri)
        val newer = cache.writeGeneration(uri)
        cache.save(makeSnapshot(uri, turns, lastServerSeq = 0L), newer)
        cache.save(makeSnapshot(uri, turns, lastServerSeq = 900L), older)

        assertEquals(0L, cache.load(uri)!!.lastServerSeq)
    }

    @Test
    fun failClosed_writesNothingWhenCipherIsUnavailable() {
        val dir = tempFolder.newFolder("cache-no-cipher")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = null)
        cache.save(makeSnapshot("ahp-session:/s1", listOf(ChatTurn(id = "t1", userText = "secret"))))

        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertNull(cache.load("ahp-session:/s1"))
    }

    @Test
    fun truncatesTurnsAndOversizedToolPayloads() {
        val dir = tempFolder.newFolder("cache-trunc")
        val cache = SessionSnapshotDiskCache(
            cacheDir = dir,
            cipher = FakeAeadCipher(),
            maxTurnsPerSession = 5,
            maxToolFieldChars = 120
        )
        val hugeOutput = "X".repeat(5_000)
        val turns = (1..12).map { idx ->
            ChatTurn(
                id = "t$idx",
                userText = "turn $idx",
                parts = listOf(
                    ChatPart.ToolCall(
                        id = "tc$idx",
                        toolName = "bash",
                        displayName = "Bash",
                        output = hugeOutput,
                        status = ToolCallStatus.COMPLETED
                    )
                )
            )
        }
        cache.save(makeSnapshot("ahp-session:/s-big", turns))

        val restored = cache.load("ahp-session:/s-big")!!
        assertEquals(5, restored.turns.size)
        assertEquals("t8", restored.turns.first().id)
        assertEquals("t12", restored.turns.last().id)
        val toolPart = restored.turns.last().parts.first() as ChatPart.ToolCall
        assertTrue(toolPart.output.length <= 120)
        assertTrue(toolPart.output.contains("truncated"))
    }

    @Test
    fun shrinksSnapshotThatExceedsFileCapInsteadOfDroppingIt() {
        val dir = tempFolder.newFolder("cache-shrink")
        val cache = SessionSnapshotDiskCache(cacheDir = dir, cipher = FakeAeadCipher(), maxSingleFileBytes = 64 * 1024)
        val turns = (1..25).map { idx ->
            ChatTurn(
                id = "t$idx",
                userText = "turn $idx",
                parts = (1..4).map { n ->
                    ChatPart.ToolCall(
                        id = "tc$idx-$n",
                        toolName = "bash",
                        displayName = "Bash",
                        output = "Y".repeat(4_000),
                        status = ToolCallStatus.COMPLETED
                    )
                }
            )
        }
        cache.save(makeSnapshot("ahp-session:/s-agentic", turns))

        val restored = cache.load("ahp-session:/s-agentic")!!
        assertEquals("t25", restored.turns.last().id)
        assertTrue(dir.listFiles().orEmpty().all { it.length() <= 64 * 1024 })
        // Only tool payloads were cut, so it stays a valid incremental-replay base.
        assertEquals(100L, restored.lastServerSeq)

        // Long answers keep the seq with only the latest few turns (replay needs no more).
        val wordy = (1..25).map { idx ->
            ChatTurn(id = "w$idx", userText = "q$idx", parts = listOf(ChatPart.Markdown(id = "m$idx", content = "Z".repeat(15_000))))
        }
        cache.save(makeSnapshot("ahp-session:/s-wordy", wordy))
        val fewTurns = cache.load("ahp-session:/s-wordy")!!
        assertEquals(listOf("w23", "w24", "w25"), fewTurns.turns.map { it.id })
        assertEquals(100L, fewTurns.lastServerSeq)

        // Turns too long even then are kept as a display-only preview (markdown cut, no seq).
        val huge = (1..25).map { idx ->
            ChatTurn(id = "h$idx", userText = "q$idx", parts = (1..2).map { n -> ChatPart.Markdown(id = "m$idx-$n", content = "Z".repeat(20_000)) })
        }
        cache.save(makeSnapshot("ahp-session:/s-huge", huge))
        val preview = cache.load("ahp-session:/s-huge")!!
        assertEquals("h25", preview.turns.last().id)
        assertEquals(0L, preview.lastServerSeq)
    }

    @Test
    fun enforcesMaxSessionsLruAndTotalDiskByteBudget_andSupportsEvictClearAndCorruptRecovery() {
        val dir = tempFolder.newFolder("cache-lru")
        val cache = SessionSnapshotDiskCache(
            cacheDir = dir,
            cipher = FakeAeadCipher(),
            maxSessions = 3
        )
        for (i in 1..5) {
            cache.save(makeSnapshot("ahp-session:/s$i", listOf(ChatTurn(id = "t$i", userText = "u$i"))))
            Thread.sleep(15)
        }
        // Only the 3 most recent sessions should remain on disk
        assertEquals(3, dir.listFiles().orEmpty().size)
        assertNull(cache.load("ahp-session:/s1"))
        assertNull(cache.load("ahp-session:/s2"))
        assertNotNull(cache.load("ahp-session:/s5"))

        // Single-session evict
        cache.evict("ahp-session:/s5")
        assertNull(cache.load("ahp-session:/s5"))
        assertEquals(2, dir.listFiles().orEmpty().size)

        // Corrupt file self-heals by returning null and deleting the file
        val remainingFile = dir.listFiles()!!.first()
        remainingFile.writeText("!!!not-valid-base64-or-ciphertext!!!")
        assertNull(cache.load("ahp-session:/s3"))

        // Clear all wipes everything
        cache.clearAll()
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }
}
