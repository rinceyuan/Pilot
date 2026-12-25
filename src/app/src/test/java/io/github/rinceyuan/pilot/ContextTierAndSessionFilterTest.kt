package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.ActiveTasksSummary
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.mergeDeltaBypassTurns
import io.github.rinceyuan.pilot.network.reduceAction
import io.github.rinceyuan.pilot.network.resolveModelSelectionFromTurns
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
}
