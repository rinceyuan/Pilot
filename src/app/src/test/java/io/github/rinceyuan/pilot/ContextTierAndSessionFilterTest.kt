package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.ActiveTasksSummary
import io.github.rinceyuan.pilot.network.AhpHostRestart
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.mergeDeltaBypassTurns
import io.github.rinceyuan.pilot.network.reduceAction
import io.github.rinceyuan.pilot.network.resolveModelSelectionFromTurns
import io.github.rinceyuan.pilot.network.stampMissingModel
import io.github.rinceyuan.pilot.ui.chat.formatDuration
import io.github.rinceyuan.pilot.ui.chat.MarkdownBlock
import io.github.rinceyuan.pilot.ui.chat.parseMarkdownBlocks
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.ui.MainUiState
import io.github.rinceyuan.pilot.ui.SessionFilter
import io.github.rinceyuan.pilot.ui.filterRemovedOrArchivedSessions
import io.github.rinceyuan.pilot.ui.isLikelyStaleRunningSession
import io.github.rinceyuan.pilot.ui.runningSessionCountsByHost
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextTierAndSessionFilterTest {

    @Test
    fun pendingInputRequest_onlyInARunningTurn() {
        fun ask(id: String) = ChatPart.InputRequest(id, io.github.rinceyuan.pilot.data.ChatInputRequest(id = id, message = "?"))
        val oldUnanswered = ChatTurn(id = "t1", userText = "a", parts = listOf(ask("q1")))
        // A finished turn's unanswered question (e.g. from the cloud history) waits for nothing.
        assertNull(AhpParser.findPendingInputRequest(listOf(oldUnanswered, ChatTurn(id = "t2", userText = "b", isActive = true))))
        val running = ChatTurn(id = "t3", userText = "c", isActive = true, parts = listOf(ask("q3")))
        assertEquals("q3", AhpParser.findPendingInputRequest(listOf(oldUnanswered, running))?.id)
    }

    @Test
    fun parseAvailableModelsAndTurnsPreserveLongContextTier() {
        val initJson = Json.parseToJsonElement(
            """
            {
              "snapshots": [
                {
                  "resource": "ahp-root://",
                  "state": {
                    "agents": [
                      {
                        "provider": "copilot",
                        "models": [
                          {
                            "id": "gemini-4-neon",
                            "name": "Gemini 4 Neon",
                            "maxContextWindow": 200000,
                            "configSchema": {
                              "properties": {
                                "reasoningEffort": { "enum": ["low", "medium", "high"] },
                                "contextTier": { "enum": ["default", "long_context"] }
                              }
                            }
                          }
                        ]
                      }
                    ]
                  }
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val models = AhpParser.parseAvailableModels(initJson)
        assertEquals(1, models.size)
        assertEquals(listOf("default", "long_context"), models[0].contextTiers)

        val turnAction = Json.parseToJsonElement(
            """
            {
              "type": "chat/turnStarted",
              "turnId": "t1",
              "message": {
                "text": "hello",
                "model": {
                  "id": "gemini-4-neon",
                  "config": {
                    "reasoningEffort": "high",
                    "contextTier": "long_context",
                    "providerId": "copilot"
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val turns = AhpParser.reduceAction(emptyList(), turnAction)
        assertEquals(1, turns.size)
        assertEquals("long_context", turns[0].modelContextTier)
        assertEquals("copilot", turns[0].modelProviderId)

        val resolved = resolveModelSelectionFromTurns(
            turns = turns,
            availableModels = models,
            fallbackModelId = null,
            fallbackEffort = null,
            fallbackContextTier = null,
            fallbackProviderId = null
        )
        assertEquals("gemini-4-neon", resolved.modelId)
        assertEquals("high", resolved.reasoningEffort)
        assertEquals("long_context", resolved.contextTier)
        assertEquals("copilot", resolved.providerId)
    }

    @Test
    fun resolveModelSelectionDropsUnsupportedContextTierForTargetModel() {
        val models = listOf(
            ModelOption(
                id = "small-model",
                name = "Small",
                reasoningEfforts = listOf("low"),
                contextTiers = listOf("default")
            )
        )
        val turns = listOf(
            ChatTurn(
                id = "t1",
                modelId = "small-model",
                modelReasoningEffort = "high",
                modelContextTier = "long_context",
                modelProviderId = "copilot"
            )
        )
        val resolved = resolveModelSelectionFromTurns(
            turns = turns,
            availableModels = models,
            fallbackModelId = null,
            fallbackEffort = null,
            fallbackContextTier = null,
            fallbackProviderId = null
        )
        assertEquals("small-model", resolved.modelId)
        assertNull(resolved.reasoningEffort)
        assertNull(resolved.contextTier)
    }

    @Test
    fun filterRemovedOrArchivedSessionsDropsDeletedAndArchivedHistory() {
        val keptLive = SessionSummary(
            id = "s-live",
            name = "Active",
            state = "in_progress",
            taskId = "t-live",
            environmentId = "env-1",
            ahpResourceUri = "ahp-session:/s-live",
            lastUpdatedAt = "2026-12-23T01:00:00Z"
        )
        val archivedHistory = SessionSummary(
            id = "s-archived",
            name = "Archived",
            state = "cancelled",
            taskId = "t-archived",
            lastUpdatedAt = "2026-12-22T14:00:00Z"
        )
        val locallyDeleted = SessionSummary(
            id = "s-deleted",
            name = "Deleted",
            state = "completed",
            taskId = "t-deleted",
            lastUpdatedAt = "2026-12-20T01:00:00Z"
        )
        val keptHistory = SessionSummary(
            id = "s-kept",
            name = "Kept",
            state = "completed",
            taskId = "t-kept",
            lastUpdatedAt = "2026-12-22T12:00:00Z"
        )
        val olderBeyondWindow = SessionSummary(
            id = "s-old",
            name = "Older",
            state = "completed",
            taskId = "t-old",
            lastUpdatedAt = "2026-12-01T00:00:00Z"
        )

        val activeTasks = ActiveTasksSummary(
            activeTaskIds = setOf("t-live", "t-kept"),
            isExhaustive = false,
            oldestUpdatedAt = "2026-12-10T00:00:00Z"
        )

        val filtered = filterRemovedOrArchivedSessions(
            sessions = listOf(keptLive, archivedHistory, locallyDeleted, keptHistory, olderBeyondWindow),
            activeTasks = activeTasks,
            localDeletedKeys = setOf("t-deleted"),
            onlineHostIds = setOf("env-1")
        )

        assertEquals(listOf("s-live", "s-kept", "s-old"), filtered.map { it.id })
        assertTrue(filtered.none { it.id == "s-archived" || it.id == "s-deleted" })
    }

    @Test
    fun filterKeepsSessionsWithoutTimestampAndComparesInstantsNotStrings() {
        val noTimestamp = SessionSummary(id = "s-none", name = "None", state = "completed", taskId = "t-none")
        // Lexicographically "…00.5Z" < "…00Z" but the instant is later than the window start
        val fractional = SessionSummary(
            id = "s-frac",
            name = "Frac",
            state = "completed",
            taskId = "t-frac",
            lastUpdatedAt = "2026-12-10T00:00:00.5Z"
        )
        val filtered = filterRemovedOrArchivedSessions(
            sessions = listOf(noTimestamp, fractional),
            activeTasks = ActiveTasksSummary(
                activeTaskIds = emptySet(),
                isExhaustive = false,
                oldestUpdatedAt = "2026-12-10T00:00:00Z"
            ),
            localDeletedKeys = emptySet(),
            onlineHostIds = emptySet()
        )
        assertEquals(listOf("s-none"), filtered.map { it.id })
    }

    @Test
    fun historyMergeKeepsOlderCachedTurnsFirstAndFinishedLiveContent() {
        fun turn(id: String, at: String, text: String = "", active: Boolean = false) = ChatTurn(
            id = id,
            startedAt = at,
            userText = "q-$id",
            isActive = active,
            parts = if (text.isEmpty()) emptyList() else listOf(ChatPart.Markdown(id = "$id-md", content = text))
        )
        // Cache holds t1..t3; the cloud window has moved on to t2..t4 and its t3 copy predates the final answer.
        val cached = listOf(
            turn("t1", "2026-12-25T01:00:00Z", "one"),
            turn("t2", "2026-12-25T02:00:00Z", "two"),
            turn("t3", "2026-12-25T03:00:00Z", "three, complete answer")
        )
        val history = listOf(
            turn("t2", "2026-12-25T02:00:00Z", "two"),
            turn("t3", "2026-12-25T03:00:00Z", "three"),
            turn("t4", "2026-12-25T04:00:00Z", "four")
        )
        val merged = AhpParser.mergeDeltaBypassTurns(history, cached, preReconnectTurnIds = emptySet())
        assertEquals(listOf("t1", "t2", "t3", "t4"), merged.map { it.id })
        assertEquals(
            "three, complete answer",
            (merged[2].parts.single() as ChatPart.Markdown).content
        )
    }

    @Test
    fun toolCallCompleteReadsNestedResultAndResultConfirmation() {
        fun act(raw: String) = Json.parseToJsonElement(raw).jsonObject
        val started = AhpParser.reduceAction(
            listOf(ChatTurn(id = "t1", isActive = true)),
            act("""{"type":"chat/toolCallStart","turnId":"t1","toolCallId":"c1","toolName":"bash","invocationMessage":{"markdown":"Run **ls**"}}""")
        )
        val failed = AhpParser.reduceAction(
            started,
            act("""{"type":"chat/toolCallComplete","turnId":"t1","toolCallId":"c1","result":{"success":false,"error":{"message":"exit 2"}}}""")
        )
        val failedCall = failed[0].parts.filterIsInstance<ChatPart.ToolCall>().single()
        assertEquals("Run **ls**", failedCall.displayName)
        assertEquals(ToolCallStatus.FAILED, failedCall.status)
        assertEquals("exit 2", failedCall.output)

        val needsConfirm = AhpParser.reduceAction(
            started,
            act("""{"type":"chat/toolCallComplete","turnId":"t1","toolCallId":"c1","result":{"success":true},"requiresResultConfirmation":true}""")
        )
        assertEquals(
            ToolCallStatus.PENDING_RESULT_CONFIRMATION,
            needsConfirm[0].parts.filterIsInstance<ChatPart.ToolCall>().single().status
        )
    }

    @Test
    fun staleCachedTaskListKeepsSessionsUpdatedAfterIt() {
        val cached = ActiveTasksSummary(activeTaskIds = setOf("t-a"), isExhaustive = true, oldestUpdatedAt = null)
        val archivedBefore = SessionSummary(
            id = "s-old", name = "Old", state = "completed", taskId = "t-old",
            lastUpdatedAt = "2026-12-01T00:00:00Z"
        )
        val newAfterCache = SessionSummary(
            id = "s-new", name = "New", state = "completed", taskId = "t-new",
            lastUpdatedAt = "2026-12-20T00:00:00Z"
        )
        val filtered = filterRemovedOrArchivedSessions(
            sessions = listOf(archivedBefore, newAfterCache),
            activeTasks = cached,
            localDeletedKeys = emptySet(),
            onlineHostIds = emptySet(),
            keepUpdatedAfter = Instant.parse("2026-12-10T00:00:00Z")
        )
        assertEquals(listOf("s-new"), filtered.map { it.id })
    }

    @Test
    fun archiveTombstoneExpiresWhileDeleteTombstoneIsPermanent() {
        val now = 10_000_000_000L
        val archive = TokenStore.parseRemovedSessionEntry("archive|${now - TokenStore.ARCHIVE_TOMBSTONE_TTL_MS - 1}|t-a")!!
        val freshArchive = TokenStore.parseRemovedSessionEntry("archive|${now - 1_000}|t-b")!!
        val delete = TokenStore.parseRemovedSessionEntry("delete|1|t-c")!!
        assertFalse(TokenStore.isRemovedEntryActive(archive, now))
        assertTrue(TokenStore.isRemovedEntryActive(freshArchive, now))
        assertTrue(TokenStore.isRemovedEntryActive(delete, now))
        assertEquals("delete|1|t-c", TokenStore.formatRemovedSessionEntry(delete))
        assertNull(TokenStore.parseRemovedSessionEntry("legacy-plain-id"))
    }

    @Test
    fun pinnedManualSelectionWinsOverRemoteTurnModel() {
        val turns = listOf(ChatTurn(id = "t1", modelId = "remote-model", modelContextTier = "default"))
        val resolved = resolveModelSelectionFromTurns(
            turns = turns,
            availableModels = emptyList(),
            fallbackModelId = "my-model",
            fallbackEffort = "high",
            fallbackContextTier = "long_context",
            fallbackProviderId = null,
            preferFallback = true
        )
        assertEquals("my-model", resolved.modelId)
        assertEquals("high", resolved.reasoningEffort)
        assertEquals("long_context", resolved.contextTier)

        val pinnedDefault = resolveModelSelectionFromTurns(
            turns = turns,
            availableModels = emptyList(),
            fallbackModelId = null,
            fallbackEffort = null,
            fallbackContextTier = null,
            fallbackProviderId = null,
            preferFallback = true
        )
        assertNull(pinnedDefault.modelId)
    }

    @Test
    fun onlyResumableErrorTurnsCanBeResumed() {
        fun errorAction(resumable: Boolean?) = Json.parseToJsonElement(
            """{"type":"chat/turnError","turnId":"t1","part":{"kind":"error","error":{"message":"boom"}${
                if (resumable != null) ",\"resumable\":$resumable" else ""
            }}}"""
        ).jsonObject
        val started = listOf(ChatTurn(id = "t1", isActive = true))

        assertTrue(AhpParser.reduceAction(started, errorAction(true)).single().isResumable)
        assertFalse(AhpParser.reduceAction(started, errorAction(null)).single().isResumable)

        val cancelled = AhpParser.reduceAction(
            started,
            Json.parseToJsonElement("""{"type":"chat/turnCancelled","turnId":"t1"}""").jsonObject
        ).single()
        assertFalse(cancelled.isResumable)

        val snapshotTurn = AhpParser.parseTurn(
            Json.parseToJsonElement(
                """{"id":"t2","state":"error","responseParts":[{"kind":"error","resumable":true,"error":{"message":"x"}}]}"""
            ).jsonObject,
            isActive = false
        )
        assertTrue(snapshotTurn.isResumable)
    }

    @Test
    fun staleRunningSessionsAreFlagged() {
        val now = Instant.parse("2026-12-23T10:00:00Z")
        val running = SessionSummary(id = "r", state = "in_progress", lastUpdatedAt = "2026-12-23T04:00:00Z")
        assertTrue(isLikelyStaleRunningSession(running, liveControllable = false, isStaleOnHost = false, now = now))
        assertFalse(isLikelyStaleRunningSession(running, liveControllable = true, isStaleOnHost = false, now = now))
        assertTrue(isLikelyStaleRunningSession(running, liveControllable = true, isStaleOnHost = true, now = now))
        val recent = running.copy(lastUpdatedAt = "2026-12-23T09:50:00Z")
        assertFalse(isLikelyStaleRunningSession(recent, liveControllable = false, isStaleOnHost = false, now = now))
        assertFalse(isLikelyStaleRunningSession(running.copy(state = "idle"), liveControllable = false, isStaleOnHost = false, now = now))
    }

    @Test
    fun runningCountsOnlyIncludeLiveHostConfirmedSessions() {
        fun s(id: String, env: String, state: String = "in_progress") = SessionSummary(
            id = id, state = state, environmentId = env, ahpResourceUri = "ahp-session:/$id"
        )
        val counts = runningSessionCountsByHost(
            sessions = listOf(s("a", "h1"), s("b", "h1"), s("c", "h1", "idle"), s("gone", "h1"), s("d", "h2"), s("e", "off")),
            onlineHostIds = setOf("h1", "h2"),
            hostActiveSessionUris = mapOf("h1" to setOf("ahp-session:/a", "ahp-session:/b", "ahp-session:/c"))
        )
        assertEquals(mapOf("h1" to 2, "h2" to 1), counts)
    }

    @Test
    fun unreadBadgeSurvivesSessionBrieflyMissingFromRefresh() {
        val done = io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates(
            previousStates = mapOf("a" to "in_progress", "b" to "idle"),
            updatedSessions = listOf(SessionSummary(id = "a", state = "idle"), SessionSummary(id = "b", state = "idle")),
            activeChatSessionId = null,
            currentAttention = emptyMap()
        )
        assertEquals(mapOf("a" to SessionAttention.COMPLETED), done)
        // "a" (a host-only session) is absent from the next refresh, e.g. its host's discovery cache was cold.
        val afterGap = io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates(
            previousStates = mapOf("a" to "idle", "b" to "idle"),
            updatedSessions = listOf(SessionSummary(id = "b", state = "idle")),
            activeChatSessionId = null,
            currentAttention = done
        )
        assertEquals(SessionAttention.COMPLETED, afterGap["a"])
        val opened = io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates(
            previousStates = mapOf("a" to "idle", "b" to "idle"),
            updatedSessions = listOf(SessionSummary(id = "a", state = "idle")),
            activeChatSessionId = "a",
            currentAttention = afterGap
        )
        assertEquals(null, opened["a"])
    }

    @Test
    fun waitingBadge_clearsWhenTheSessionGoesStraightToIdle() {
        val next = io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates(
            previousStates = mapOf("a" to "waiting_for_user"),
            updatedSessions = listOf(SessionSummary(id = "a", state = "idle")),
            activeChatSessionId = null,
            currentAttention = mapOf("a" to SessionAttention.NEEDS_ATTENTION)
        )
        assertEquals(null, next["a"])
    }

    @Test
    fun savedCloudHistory_neverShrinksToTheTurnsOnScreen() {
        val saved = (1..49).map { ChatTurn(id = "t$it") }
        val screen = (25..51).map { ChatTurn(id = "t$it") }
        val kept = io.github.rinceyuan.pilot.network.keepOlderSavedTurns(saved, screen, cap = 80)
        assertEquals((1..51).map { "t$it" }, kept.map { it.id })
        // No overlap (another numbering, or nothing saved): the fresh list as is.
        assertEquals(listOf("x1"), io.github.rinceyuan.pilot.network.keepOlderSavedTurns(saved, listOf(ChatTurn(id = "x1")), 80).map { it.id })
        assertEquals((23..102).map { "t$it" }, io.github.rinceyuan.pilot.network.keepOlderSavedTurns((1..100).map { ChatTurn(id = "t$it") }, (98..102).map { ChatTurn(id = "t$it") }, 80).map { it.id })
    }

    @Test
    fun offlineSessionsSortAfterLiveOnes() {
        fun s(id: String, env: String, state: String = "idle") = SessionSummary(
            id = id, state = state, environmentId = env, ahpResourceUri = "ahp-session:/$id"
        )
        val ordered = io.github.rinceyuan.pilot.ui.orderLiveSessionsFirst(
            sessions = listOf(s("dormant", "h1"), s("off", "h2"), s("live", "h1"), s("done", "h1", "completed"), s("ask", "h2"), s("unknown", "h3"), s("pinOff", "h2")),
            onlineHostIds = setOf("h1", "h3"),
            hostActiveSessionUris = mapOf("h1" to setOf("ahp-session:/live")),
            attention = mapOf("ask" to SessionAttention.NEEDS_ATTENTION),
            isPinned = { it.id == "pinOff" }
        )
        assertEquals(listOf("pinOff", "ask", "live", "unknown", "dormant", "off", "done"), ordered.map { it.id })
    }

    @Test
    fun deltaBypassMergeKeepsCachedTurnsTheCloudHistoryLacks() {
        fun turn(id: String, at: String, reply: Boolean = true) = ChatTurn(
            id = id, startedAt = at, userText = "q-$id",
            parts = if (reply) listOf(ChatPart.Markdown(id = "$id-md", content = "a-$id")) else emptyList()
        )
        val cache = listOf(
            turn("t1", "2026-12-28T01:00:00Z"),
            turn("t2", "2026-12-28T03:19:10Z"),
            turn("t3", "2026-12-28T07:17:40Z"),
            turn("ghost", "2026-12-28T07:20:00Z", reply = false)
        )
        val history = listOf(turn("t1", "2026-12-28T01:00:00Z"), turn("t3", "2026-12-28T07:17:40Z"))
        val merged = AhpParser.mergeDeltaBypassTurns(history, cache, preReconnectTurnIds = cache.mapTo(HashSet()) { it.id })
        assertEquals(listOf("t1", "t2", "t3"), merged.map { it.id })
    }

    @Test
    fun backfillMergeMatchesCloudTurnsToHostTurnsWithOtherIds() {
        fun turn(id: String, at: String, text: String) = ChatTurn(
            id = id, startedAt = at, userText = text,
            parts = listOf(ChatPart.Markdown(id = "$id-md", content = "a-$id"))
        )
        // Cloud history names turns after event ids; the host uses its own ids (terminal + phone turns).
        val history = listOf(
            turn("ev-0", "2026-12-28T09:00:00Z", "older"),
            turn("ev-1", "2026-12-28T10:32:19.638Z", ""),
            turn("ev-2", "2026-12-28T11:01:23.121Z", "还没可优化的")
        )
        val cached = listOf(
            turn("copilot-turn-06b6", "2026-12-28T10:32:20.277Z", ""),
            turn("a448663f", "2026-12-28T11:01:23.900Z", "还没可优化的"),
            turn("05b17aad", "2026-12-28T11:06:04Z", "还没可优化的")
        )
        val merged = AhpParser.mergeDeltaBypassTurns(history, cached, preReconnectTurnIds = emptySet())
        assertEquals(listOf("ev-0", "copilot-turn-06b6", "a448663f", "05b17aad"), merged.map { it.id })
        assertEquals(listOf("a-copilot-turn-06b6"), merged[1].parts.map { (it as ChatPart.Markdown).content })
    }

    @Test
    fun backfillMergePairsUnmatchedTurnsBetweenSharedTurns() {
        fun turn(id: String, at: String?, text: String) = ChatTurn(
            id = id, startedAt = at, userText = text,
            parts = listOf(ChatPart.Markdown(id = "$id-md", content = "a-$id"))
        )
        // Host-named turns whose cached copy has no start time escaped text/time alignment and were appended after
        // the newest turn (device: hist=80 live=80 -> 95 turns with copilot-turn-* copies at the bottom).
        val history = listOf(
            turn("s1", "2026-12-28T09:00:00Z", "a"),
            turn("ev-1", "2026-12-28T10:32:19Z", ""),
            turn("ev-2", "2026-12-28T10:40:00Z", "继续"),
            turn("s2", "2026-12-28T11:25:10Z", "b"),
            turn("s3", "2026-12-28T11:27:02Z", "c")
        )
        val cached = listOf(
            turn("s1", "2026-12-28T09:00:00Z", "a"),
            turn("copilot-turn-06b6", null, ""),
            turn("copilot-turn-361a", null, "<reminder>继续"),
            turn("s2", "2026-12-28T11:25:10Z", "b"),
            turn("s3", "2026-12-28T11:27:02Z", "c")
        )
        val merged = AhpParser.mergeDeltaBypassTurns(history, cached, preReconnectTurnIds = emptySet())
        assertEquals(listOf("s1", "copilot-turn-06b6", "copilot-turn-361a", "s2", "s3"), merged.map { it.id })
    }

    @Test
    fun replayedOlderTurnIsInsertedByStartTime() {
        fun started(id: String, at: String) = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"type":"chat/turnStarted","turnId":"$id","startedAt":"$at","message":{"text":"$id"}}"""
        ).jsonObject
        var turns = AhpParser.reduceAction(emptyList(), started("a", "2026-12-28T01:06:52Z"))
        turns = AhpParser.reduceAction(turns, started("ping", "2026-12-28T07:17:40Z"))
        turns = AhpParser.reduceAction(turns, started("kernel", "2026-12-28T06:21:31Z"))
        assertEquals(listOf("a", "kernel", "ping"), turns.map { it.id })
        // Within the skew slack a new turn still goes last.
        turns = AhpParser.reduceAction(turns, started("late", "2026-12-28T07:17:10Z"))
        assertEquals("late", turns.last().id)
    }

    @Test
    fun backfillMergeKeepsAnUnmatchedOlderCachedTurnOutOfTheBottom() {
        fun turn(id: String, at: String, text: String) = ChatTurn(
            id = id, startedAt = at, userText = text,
            parts = listOf(ChatPart.Markdown(id = "$id-md", content = "a-$id"))
        )
        // Cloud keeps 80 turns, the disk copy only the newest 25: its first turn is a host-named one whose cloud
        // copy has another id and text, and it starts inside the history window.
        val history = listOf(
            turn("c1", "2026-12-28T09:00:00Z", "a"),
            turn("ev-2", "2026-12-28T10:32:19Z", ""),
            turn("s3", "2026-12-28T11:00:00Z", "b"),
            turn("s4", "2026-12-28T12:00:00Z", "c")
        )
        val diskCopy = listOf(
            turn("copilot-turn-f99c", "2026-12-28T10:35:00Z", "<resume>"),
            turn("s3", "2026-12-28T11:00:00Z", "b"),
            turn("s4", "2026-12-28T12:00:00Z", "c")
        )
        val merged = AhpParser.mergeDeltaBypassTurns(history, diskCopy, preReconnectTurnIds = emptySet())
        assertEquals("s4", merged.last().id)
        assertEquals(listOf("c1", "ev-2", "copilot-turn-f99c", "s3", "s4"), merged.map { it.id })
    }

    @Test
    fun sessionListIsOrderedByRecentActivity() {
        fun s(id: String, updated: String?, created: String? = null) =
            SessionSummary(id = id, state = "idle", lastUpdatedAt = updated, createdAt = created)
        // Host sessions missing from the cloud page used to come first as a block, however old.
        val merged = listOf(
            s("hostOnlyOld", "2026-12-26T07:52:00Z"),
            s("noTime", null),
            s("cloudNew", "2026-12-28T13:43:13.021319217Z"),
            s("createdOnly", null, "2026-12-28T10:00:00Z"),
            s("tieA", "2026-12-28T12:00:00Z"),
            s("tieB", "2026-12-28T12:00:00Z")
        )
        assertEquals(
            listOf("cloudNew", "tieA", "tieB", "createdOnly", "hostOnlyOld", "noTime"),
            io.github.rinceyuan.pilot.ui.sortByRecentActivity(merged).map { it.id }
        )
    }

    @Test
    fun pcNotOpenSessionsSortAfterLiveBeforeOffline() {
        fun s(id: String, env: String) = SessionSummary(id = id, state = "idle", environmentId = env, ahpResourceUri = "ahp-session:/$id")
        val ordered = io.github.rinceyuan.pilot.ui.orderLiveSessionsFirst(
            sessions = listOf(s("off", "h2"), s("notOpen", "h1"), s("live", "h1")),
            onlineHostIds = setOf("h1"),
            hostActiveSessionUris = emptyMap(),
            attention = emptyMap(),
            pcNotOpenUris = setOf("ahp-session:/notOpen")
        )
        assertEquals(listOf("live", "notOpen", "off"), ordered.map { it.id })
    }

    @Test
    fun liveTab_leavesSessionsOfAnOfflineHostToHistory() {
        fun s(id: String, env: String) = SessionSummary(id = id, state = "idle", environmentId = env, ahpResourceUri = "ahp-session:/$id")
        val envs = listOf(
            io.github.rinceyuan.pilot.data.EnvironmentInfo(id = "on", kind = "user-local", status = "online"),
            io.github.rinceyuan.pilot.data.EnvironmentInfo(id = "off", kind = "user-local", status = "offline")
        )
        val sessions = listOf(s("a", "on"), s("b", "off"))
        val live = MainUiState(sessions = sessions, environments = envs, filter = SessionFilter.LIVE)
        assertEquals(listOf("a"), live.filteredSessions.map { it.id })
        assertEquals(listOf("b"), live.copy(filter = SessionFilter.HISTORY).filteredSessions.map { it.id })
        // Host list not loaded yet: nothing is moved out of the live tab.
        assertEquals(listOf("a", "b"), live.copy(environments = emptyList()).filteredSessions.map { it.id })
    }

    @Test
    fun pinnedSessionsSortBeforeAttention() {
        val sessions = listOf("p", "x", "done", "todo").map { SessionSummary(id = it) }
        val state = MainUiState(
            sessions = sessions,
            filter = SessionFilter.ALL,
            localPinnedSessionIds = setOf("p"),
            attentionSessions = mapOf("done" to SessionAttention.COMPLETED, "todo" to SessionAttention.NEEDS_ATTENTION)
        )
        assertEquals(listOf("p", "todo", "done", "x"), state.filteredSessions.map { it.id })
    }

    @Test
    fun durationsUseTheCompactSpacedFormat() {
        assertEquals(
            listOf("8.0s", "9.9s", "42s", "1m", "5m 48s", "59m 59s", "1h", "1h 15m"),
            listOf(8_000L, 9_960L, 42_700L, 60_400L, 348_000L, 3_599_000L, 3_600_000L, 4_512_000L).map(::formatDuration)
        )
    }

    @Test
    fun aLiveTurnWithoutTextIsNotFoldedIntoAHistoryTurnTheLiveListHolds() {
        val a = ChatTurn(id = "A", userText = "a")
        val b = ChatTurn(id = "B", userText = "", isActive = true)
        val merged = AhpParser.mergeDeltaBypassTurns(listOf(a), listOf(a, b), preReconnectTurnIds = emptySet())
        assertEquals(listOf("A", "B"), merged.map { it.id })
    }

    @Test
    fun anApprovalOfATurnThatEndedWithoutItsActionIsNoLongerPending() {
        fun obj(vararg kv: Pair<String, Any>) = kotlinx.serialization.json.buildJsonObject {
            kv.forEach { (k, v) ->
                when (v) {
                    is String -> put(k, kotlinx.serialization.json.JsonPrimitive(v))
                    is kotlinx.serialization.json.JsonObject -> put(k, v)
                }
            }
        }
        val actions = listOf(
            obj("type" to "chat/turnStarted", "turnId" to "A", "message" to obj("text" to "go")),
            obj("type" to "chat/toolCallStart", "turnId" to "A", "toolCallId" to "c1", "toolName" to "bash"),
            obj("type" to "chat/toolCallReady", "turnId" to "A", "toolCallId" to "c1", "confirmationTitle" to "Run bash?"),
            // A's turnCancelled was missed (cancelled on the PC during a replay gap).
            obj("type" to "chat/turnStarted", "turnId" to "B", "message" to obj("text" to "next"))
        )
        val turns = actions.fold(emptyList<ChatTurn>()) { acc, a -> AhpParser.reduceAction(acc, a) }
        assertEquals(null, AhpParser.findPendingApprovalTool(turns))
    }

    @Test
    fun historyBackfillFillsModelTheLiveTurnLacks() {
        val live = ChatTurn(id = "t1", userText = "a", durationMs = 157_000L)
        val cloud = ChatTurn(id = "t1", userText = "a", modelId = "m1", modelReasoningEffort = "high", durationMs = 1L)
        val merged = AhpParser.mergeDeltaBypassTurns(listOf(cloud), listOf(live), preReconnectTurnIds = emptySet()).single()
        assertEquals("m1", merged.modelId)
        assertEquals("high", merged.modelReasoningEffort)
        assertEquals(157_000L, merged.durationMs)
        val own = AhpParser.mergeDeltaBypassTurns(listOf(cloud), listOf(live.copy(modelId = "m2")), emptySet()).single()
        assertEquals("m2", own.modelId)

        val stamped = listOf(live, live.copy(id = "t2"), live.copy(id = "t3", modelId = "m2"))
            .stampMissingModel(setOf("t1", "t3"), "cur", "low", null, null)
        assertEquals(listOf("cur", null, "m2"), stamped.map { it.modelId })
        assertEquals("low", stamped[0].modelReasoningEffort)
    }

    @Test
    fun historyBackfillKeepsRunningTurnActive() {
        val done = ChatTurn(id = "t1", userText = "a", state = "completed")
        val running = ChatTurn(id = "t2", userText = "b", isActive = true)
        val cloudCopyOfRunning = ChatTurn(id = "t2", userText = "b", isActive = false)
        val merged = AhpParser.mergeDeltaBypassTurns(
            historicalTurns = listOf(done, cloudCopyOfRunning),
            currentStateTurns = listOf(done, running),
            preReconnectTurnIds = emptySet()
        )
        assertEquals(listOf("t1", "t2"), merged.map { it.id })
        assertTrue(merged.last().isActive)

        // Live-only attach: the live copy holds only parts streamed after reconnect
        val earlier = ChatPart.Markdown(id = "p1", content = "before reconnect")
        val stale = ChatPart.Markdown(id = "p2", content = "par")
        val fresh = ChatPart.Markdown(id = "p2", content = "partial now complete")
        val newer = ChatPart.Markdown(id = "p3", content = "after reconnect")
        val mergedParts = AhpParser.mergeDeltaBypassTurns(
            historicalTurns = listOf(cloudCopyOfRunning.copy(parts = listOf(earlier, stale))),
            currentStateTurns = listOf(running.copy(parts = listOf(fresh, newer))),
            preReconnectTurnIds = emptySet()
        ).single()
        assertTrue(mergedParts.isActive)
        assertEquals(listOf(earlier, fresh, newer), mergedParts.parts)
    }

    @Test
    fun filterParsesOffsetTimestamps() {
        val inWindow = SessionSummary(
            id = "s-offset",
            name = "Offset",
            state = "completed",
            taskId = "t-offset",
            lastUpdatedAt = "2026-12-10T08:00:01+08:00"
        )
        val filtered = filterRemovedOrArchivedSessions(
            sessions = listOf(inWindow),
            activeTasks = ActiveTasksSummary(
                activeTaskIds = emptySet(),
                isExhaustive = false,
                oldestUpdatedAt = "2026-12-10T00:00:00Z"
            ),
            localDeletedKeys = emptySet(),
            onlineHostIds = emptySet()
        )
        assertTrue(filtered.isEmpty())
    }

    @Test
    fun turnStartedEndsAStaleActiveTurnThatMissedItsEnd() {
        val stale = ChatTurn(id = "old", userText = "earlier", isActive = true)
        val started = Json.parseToJsonElement(
            """{"type":"chat/turnStarted","turnId":"new","message":{"text":"next"}}"""
        ).jsonObject
        val turns = AhpParser.reduceAction(listOf(stale), started)
        assertEquals(listOf("old", "new"), turns.map { it.id })
        assertFalse(turns[0].isActive)
        assertTrue(turns[1].isActive)

        val completed = Json.parseToJsonElement("""{"type":"chat/turnComplete","turnId":"cur"}""").jsonObject
        val afterEnd = AhpParser.reduceAction(
            listOf(stale, ChatTurn(id = "cur", userText = "now", isActive = true)),
            completed
        )
        assertTrue(afterEnd.none { it.isActive })
    }

    private fun act(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun List<ChatTurn>.reduce(vararg actions: String) = actions.fold(this) { t, a -> AhpParser.reduceAction(t, act(a)) }

    @Test
    fun lateContentUpdateKeepsAFinishedToolFinished() {
        val turns = listOf(ChatTurn(id = "t1", isActive = true)).reduce(
            """{"type":"chat/toolCallStart","turnId":"t1","toolCallId":"c1","toolName":"bash"}""",
            """{"type":"chat/toolCallComplete","turnId":"t1","toolCallId":"c1","result":{"success":true}}""",
            """{"type":"chat/toolCallContentChanged","turnId":"t1","toolCallId":"c1","content":"tail"}"""
        )
        val call = turns.single().parts.filterIsInstance<ChatPart.ToolCall>().single()
        assertEquals(ToolCallStatus.COMPLETED, call.status)
        assertEquals("tail", call.output)
    }

    @Test
    fun endedTurn_staysEndedWhenLateUpdatesArrive() {
        val done = emptyList<ChatTurn>().reduce(
            """{"type":"chat/turnStarted","turnId":"t1","message":{"text":"go"}}""",
            """{"type":"chat/toolCallStart","turnId":"t1","toolCallId":"c1","toolName":"task_complete"}""",
            """{"type":"chat/turnComplete","turnId":"t1"}""",
            // Stragglers after the end action: they must not leave the chat "running" for good.
            """{"type":"chat/toolCallComplete","turnId":"t1","toolCallId":"c1","success":true}""",
            """{"type":"chat/toolCallContentChanged","turnId":"t1","toolCallId":"c1","content":"tail"}""",
            """{"type":"chat/responsePart","turnId":"t1","part":{"kind":"markdown","id":"m9","content":"late"}}""",
            """{"type":"chat/delta","turnId":"t1","partId":"m9","content":" text"}"""
        )
        assertNull(done.lastOrNull { it.isActive })
        assertEquals("t1", done.single().id)
    }

    @Test
    fun approvalAppliedAfterTheToolEnded_keepsItEnded() {
        val turns = listOf(ChatTurn(id = "t1", isActive = true)).reduce(
            """{"type":"chat/toolCallStart","turnId":"t1","toolCallId":"c1","toolName":"bash"}""",
            """{"type":"chat/toolCallComplete","turnId":"t1","toolCallId":"c1","result":{"success":true}}""",
            """{"type":"chat/toolCallConfirmed","turnId":"t1","toolCallId":"c1","approved":true}"""
        )
        assertEquals(ToolCallStatus.COMPLETED, turns.single().parts.filterIsInstance<ChatPart.ToolCall>().single().status)
    }

    @Test
    fun inputAnswerDraftFromAnotherClient_inTheAhpShape_isShown() {
        assertEquals("foo", AhpParser.formatSingleInputAnswer(act(
            """{"state":"draft","value":{"kind":"text","value":"foo"}}"""
        )))
        assertEquals("b / other", AhpParser.formatSingleInputAnswer(act(
            """{"state":"draft","value":{"kind":"selected","value":"b","freeformValues":["other"]}}"""
        )))
        assertNull(AhpParser.formatSingleInputAnswer(act("""{"state":"skipped"}""")))
    }

    @Test
    fun updateForAnUnknownTurn_addsNoInvisibleRunningTurn() {
        val turns = listOf(ChatTurn(id = "t1", userText = "go", state = "completed"))
            .reduce("""{"type":"chat/toolCallComplete","turnId":"gone","toolCallId":"c7","success":true}""")
        assertEquals(listOf("t1"), turns.map { it.id })
        assertNull(turns.lastOrNull { it.isActive })
    }

    @Test
    fun endOfATurnHeldUnderAnotherId_endsTheTurnRunningHere() {
        val turns = listOf(ChatTurn(id = "local-id", userText = "go", isActive = true))
            .reduce("""{"type":"chat/turnComplete","turnId":"host-id"}""")
        assertNull(turns.lastOrNull { it.isActive })
        // A turn that really still runs comes back with its next action.
        val revived = turns.reduce("""{"type":"chat/delta","turnId":"local-id","content":"more"}""")
        assertEquals("local-id", revived.lastOrNull { it.isActive }?.id)
    }

    @Test
    fun guessedEndOfAnotherId_keepsTheApprovalOfTheTurnRunningHere() {
        val waiting = emptyList<ChatTurn>().reduce(
            """{"type":"chat/turnStarted","turnId":"local-id","message":{"text":"go"}}""",
            """{"type":"chat/toolCallStart","turnId":"local-id","toolCallId":"c1","toolName":"bash"}""",
            """{"type":"chat/toolCallReady","turnId":"local-id","toolCallId":"c1","confirmationTitle":"Run bash?"}"""
        )
        // The guess may be wrong; the host then sends nothing more for this turn until it is approved.
        val turns = waiting.reduce("""{"type":"chat/turnComplete","turnId":"host-id"}""")
        val tool = turns.single().parts.filterIsInstance<ChatPart.ToolCall>().single()
        assertEquals(ToolCallStatus.PENDING_CONFIRMATION, tool.status)
    }

    @Test
    fun markdownParagraphsAreSeparateBlocks_soAStreamingReplyReRendersOnlyItsTail() {
        val blocks = parseMarkdownBlocks("one\nline two\n\n  \n   indented\n   too\n```kt\ncode\n\nmore\n```\nfour")
        assertEquals(
            listOf(
                MarkdownBlock.ProseBlock("one\nline two"),
                MarkdownBlock.ParagraphGap,
                MarkdownBlock.ProseBlock("   indented\n   too"),
                MarkdownBlock.CodeBlock(code = "code\n\nmore", language = "kt"),
                MarkdownBlock.ProseBlock("four")
            ),
            blocks
        )
    }

    @Test
    fun handoffTitleAvoidsDuplicateSuffixAndHandlesPlaceholders() {
        assertEquals("[M] MacOS Enviroment (续)", AhpParser.buildHandoffSessionTitle("[M] MacOS Enviroment"))
        assertEquals("[M] MacOS Enviroment (续)", AhpParser.buildHandoffSessionTitle("[M] MacOS Enviroment (续)"))
        assertEquals("会话接力", AhpParser.buildHandoffSessionTitle(""))
        assertEquals("会话接力", AhpParser.buildHandoffSessionTitle("新远程会话"))
    }

    @Test
    fun handoffPromptIncludesSessionIdCwdRecapAndPendingMessage() {
        val turns = listOf(
            ChatTurn(
                id = "t-done",
                userText = "5也可以做",
                parts = listOf(
                    ChatPart.ToolCall(
                        id = "tc1",
                        toolName = "task_complete",
                        displayName = "Task complete",
                        output = "第 5 项完成：MySQL 二进制日志已关闭",
                        status = ToolCallStatus.COMPLETED
                    )
                )
            )
        )
        val withDraft = AhpParser.buildSessionHandoffPrompt(
            sourceSessionId = "ahp-session:/31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb",
            sourceTitle = "[M] MacOS Enviroment",
            workingDirectory = "/Users/work",
            recentTurns = turns,
            pendingUserMessage = "继续检查 Battery Monitor"
        )
        assertTrue(withDraft.contains("31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb"))
        assertTrue(withDraft.contains("/Users/work"))
        assertTrue(withDraft.contains("session_store_sql"))
        assertTrue(withDraft.contains("events.jsonl"))
        assertTrue(withDraft.contains("第 5 项完成：MySQL 二进制日志已关闭"))
        assertTrue(withDraft.contains("继续检查 Battery Monitor"))

        val withoutDraft = AhpParser.buildSessionHandoffPrompt(
            sourceSessionId = "5e6ca488-7b1d-4926-9815-3325ebd536a2",
            sourceTitle = "[P] NAS Security",
            workingDirectory = "C:\\Users\\j-zhangyiyuan",
            recentTurns = emptyList(),
            pendingUserMessage = "   "
        )
        assertTrue(withoutDraft.contains("5e6ca488-7b1d-4926-9815-3325ebd536a2"))
        assertTrue(withoutDraft.contains("等待我下一步指示"))
    }

    @Test
    fun handoffModelSelectionFallsBackFromByokToSafeCloudModelOrAuto() {
        val catalog = listOf(
            ModelOption(id = "auto", name = "Auto"),
            ModelOption(
                id = "claude-opus-5.5",
                name = "Claude Opus 5.5",
                reasoningEfforts = listOf("medium", "high"),
                contextTiers = listOf("default", "long_context")
            ),
            ModelOption(id = "M365/claude-opus-5.5", name = "M365 Claude Opus 5.5")
        )
        // BYOK model maps to matching bare cloud model when offered
        val mapped = AhpParser.resolveHandoffModelSelection(
            selectedModelId = "M365/claude-opus-5.5",
            selectedReasoningEffort = "high",
            selectedContextTier = "long_context",
            availableModels = catalog
        )
        assertEquals(Triple("claude-opus-5.5", "high", "long_context"), mapped)

        // BYOK model without a bare cloud match falls back to host default / auto (null)
        val noBareMatch = AhpParser.resolveHandoffModelSelection(
            selectedModelId = "M365/internal-only-model",
            selectedReasoningEffort = "high",
            selectedContextTier = "long_context",
            availableModels = catalog
        )
        assertEquals(Triple(null, null, null), noBareMatch)

        // BYOK model with empty catalog never passes the provider-qualified id into createSession
        val emptyCatalog = AhpParser.resolveHandoffModelSelection(
            selectedModelId = "M365/claude-opus-5.5",
            selectedReasoningEffort = "high",
            selectedContextTier = "long_context",
            availableModels = emptyList()
        )
        assertEquals(Triple(null, null, null), emptyCatalog)
    }

    @Test
    fun systemNoticeFailureCheckIgnoresKeywordsInCommandOrAgentName() {
        val okShell = io.github.rinceyuan.pilot.ui.chat.describeSystemNotice(
            """Shell command "Check error and fail logs" (shellId: 99) completed successfully with exit code 0."""
        )
        assertFalse(okShell.isFailure)
        assertEquals("后台命令「Check error and fail logs」已完成", okShell.summary)

        val failShell = io.github.rinceyuan.pilot.ui.chat.describeSystemNotice(
            """Shell command "Build APK" (shellId: 100) exited with exit code 1."""
        )
        assertTrue(failShell.isFailure)
        assertEquals("后台命令「Build APK」失败", failShell.summary)

        val okAgent = io.github.rinceyuan.pilot.ui.chat.describeSystemNotice(
            """Agent "fix-error-handler" (explore) finished."""
        )
        assertFalse(okAgent.isFailure)
        assertEquals("子 agent「fix-error-handler」已完成", okAgent.summary)
    }

    @Test
    fun hostRestartDetectsWindowsVsPosixAcrossHints() {
        assertTrue(AhpHostRestart.isWindowsHost("win32", null))
        assertTrue(AhpHostRestart.isWindowsHost(null, """\\?\C:\Users\alice\Downloads"""))
        assertTrue(AhpHostRestart.isWindowsHost(null, null, terminalTitle = "C:\\Windows\\system32\\cmd.exe"))
        assertFalse(AhpHostRestart.isWindowsHost("darwin", "/Users/work"))
        assertFalse(AhpHostRestart.isWindowsHost("linux", "/root"))
        assertFalse(AhpHostRestart.isWindowsHost(null, "/Users/work"))
        assertEquals("""C:\Users\alice\Downloads""", AhpHostRestart.sanitizeWorkingDirectory("""\\?\C:\Users\alice\Downloads"""))
        assertEquals("""\\srv\share\proj""", AhpHostRestart.sanitizeWorkingDirectory("""\\?\UNC\srv\share\proj"""))
        assertEquals("C:\\Bob\u2019\u2019s ''x''", AhpHostRestart.escapePowerShellSingleQuoted("C:\\Bob\u2019s 'x'"))
    }

    @Test
    fun hostRestartWindowsCommandFitsCmdLimitAndDecompressesCleanly() {
        val sid = "5e6ca488-7b1d-4926-9815-3325ebd536a2"
        val cmd = AhpHostRestart.buildLauncherCommand(
            isWindows = true,
            targetSessionId = sid,
            workingDirectory = """\\?\C:\Users\O'Brien\Downloads"""
        )
        // Must stay comfortably below cmd.exe's 8,191-character command-line limit and have zero $/%.
        assertTrue("cmd length=${cmd.length} must fit cmd.exe limit", cmd.length < 5000)
        assertTrue(cmd.startsWith("powershell -NoProfile -ExecutionPolicy Bypass -Command \""))
        assertFalse(cmd.contains('$'))
        assertFalse(cmd.contains('%'))
        // Typed command must not contain literal markers that PTY echo could mistake for runtime output.
        assertFalse(cmd.contains(AhpHostRestart.DISPATCHED_MARKER))
        assertFalse(cmd.contains(AhpHostRestart.ERROR_MARKER_PREFIX))

        val gzB64 = Regex("""FromBase64String\('([^']+)'\)""").find(cmd)!!.groupValues[1]
        val decompressed = java.util.zip.GZIPInputStream(
            java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(gzB64))
        ).use { it.readBytes().toString(Charsets.UTF_8) }
        assertTrue(decompressed.contains(sid))
        assertTrue(decompressed.contains("""C:\Users\O''Brien\Downloads"""))
        assertTrue(decompressed.contains("wt.exe"))
        assertTrue(decompressed.contains("Wait-Ready"))
        assertTrue(decompressed.contains("acceptRemoteConnections"))
        assertTrue(decompressed.contains("Read-Owner"))
        assertTrue(decompressed.contains("plain-host"))
        assertTrue(decompressed.contains("path-fallback"))
        assertTrue(decompressed.contains("pilot-restart-host.log"))
        assertTrue(decompressed.contains(AhpHostRestart.DISPATCHED_MARKER))
        assertTrue(decompressed.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}no_live_owner"))
        assertTrue(decompressed.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}unsupported_host_process"))
        assertTrue(decompressed.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}exe_not_found"))
        assertTrue(decompressed.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}remote_not_persisted"))
        assertTrue(decompressed.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}worker_start_failed"))
    }

    @Test
    fun hostRestartPosixCommandDecodesAndValidatesSessionId() {
        assertTrue(AhpHostRestart.isSafeSessionId("31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb"))
        assertFalse(AhpHostRestart.isSafeSessionId("abc; rm -rf /"))
        assertFalse(AhpHostRestart.isSafeSessionId("abc$(whoami)"))

        val sid = "31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb"
        val cmd = AhpHostRestart.buildLauncherCommand(
            isWindows = false,
            targetSessionId = sid,
            workingDirectory = "/Users/work/my'dir"
        )
        assertTrue(cmd.startsWith("sh -c '"))
        assertFalse(cmd.contains(AhpHostRestart.DISPATCHED_MARKER))
        assertFalse(cmd.contains(AhpHostRestart.ERROR_MARKER_PREFIX))

        val b64 = Regex("""printf "%s" "([^"]+)"""").find(cmd)!!.groupValues[1]
        val script = String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8)
        assertTrue(script.contains("SID='$sid'"))
        assertTrue(script.contains("""PREF_CWD='/Users/work/my'"'"'dir'"""))
        assertTrue(script.contains("screen"))
        assertTrue(script.contains("tmux"))
        assertTrue(script.contains("pty.openpty()"))
        assertTrue(script.contains("comm="))
        assertTrue(script.contains("xcode-select -p"))
        assertTrue(script.contains("is_copilot_cli_owner"))
        assertTrue(script.contains("acceptRemoteConnections"))
        assertTrue(script.contains("read_live_owner"))
        assertTrue(script.contains("plain-host"))
        assertTrue(script.contains("path-fallback"))
        assertTrue(script.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}unsupported_host_process"))
        assertTrue(script.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}exe_not_found"))
        assertTrue(script.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}remote_not_persisted"))
        assertTrue(script.contains("${AhpHostRestart.ERROR_MARKER_PREFIX}worker_start_failed"))
        assertTrue(script.contains("stop_candidate"))
        assertTrue(script.contains(AhpHostRestart.DISPATCHED_MARKER))
    }

    @Test
    fun hostRestartMarkerParserStripsAnsiEscapes() {
        val ansiErr = "\u001B[0m\u001B[?25l${AhpHostRestart.ERROR_MARKER_PREFIX}remote_not_persisted\u001B[?25h\r\n"
        val errResult = AhpHostRestart.parseMarkerOutcome(ansiErr)!!
        assertTrue(errResult.isFailure)
        assertTrue(errResult.exceptionOrNull()!!.message!!.contains("acceptRemoteConnections"))

        val ansiOk = "C:\\Users\\demo>\u001B[32m${AhpHostRestart.DISPATCHED_MARKER}\u001B[0m\r\n"
        val okResult = AhpHostRestart.parseMarkerOutcome(ansiOk)!!
        assertTrue(okResult.isSuccess)

        assertNull(AhpHostRestart.parseMarkerOutcome("\u001B[2Jnormal shell prompt> "))
    }

    @Test
    fun completedAlert_waitsUntilTheSessionStaysFinished() {
        val attention = mapOf(
            "queued" to SessionAttention.COMPLETED,
            "asks" to SessionAttention.NEEDS_ATTENTION,
            "older" to SessionAttention.COMPLETED
        )
        val changedAt = mapOf("queued" to 10_000L, "asks" to 10_000L)
        val settling = io.github.rinceyuan.pilot.data.settledAttention(attention, changedAt, nowMs = 10_500L)
        assertEquals(mapOf("asks" to SessionAttention.NEEDS_ATTENTION, "older" to SessionAttention.COMPLETED), settling)
        assertEquals(attention, io.github.rinceyuan.pilot.data.settledAttention(attention, changedAt, nowMs = 15_000L))
    }
}
