package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import io.github.rinceyuan.pilot.network.extendsReplayableSnapshot
import io.github.rinceyuan.pilot.network.cloudHistoryJoins
import io.github.rinceyuan.pilot.network.shouldAttemptFastResume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastReentryTest {

    private fun sampleSnapshot(
        envId: String? = "env-1",
        chatUri: String? = "ahp-chat:/c1",
        turns: List<ChatTurn> = listOf(ChatTurn(id = "t1", startedAt = "", userText = "hi")),
        isOversizedWithoutHistory: Boolean = false,
        lastServerSeq: Long = 42L
    ) = CachedSessionSnapshot(
        sessionUri = "ahp-session:/s1",
        chatUri = chatUri,
        envId = envId,
        environmentName = "DevBox",
        sessionTitle = "Test",
        workingDirectory = "C:\\work",
        turns = turns,
        turnsNextCursor = null,
        pendingMessages = emptyList(),
        selectedModelId = null,
        selectedReasoningEffort = null,
        selectedContextTier = null,
        selectedProviderId = null,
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
        isOversizedWithoutHistory = isOversizedWithoutHistory,
        lastServerSeq = lastServerSeq
    )

    @Test
    fun canIncrementalReplayFor_requiresMatchingEnvSeqChatUriAndNonEmptyTurns() {
        assertTrue(sampleSnapshot().canIncrementalReplayFor("env-1"))
        assertFalse(sampleSnapshot().canIncrementalReplayFor("env-2"))
        assertFalse(sampleSnapshot(chatUri = null).canIncrementalReplayFor("env-1"))
        assertFalse(sampleSnapshot(turns = emptyList()).canIncrementalReplayFor("env-1"))
        assertFalse(sampleSnapshot(lastServerSeq = 0L).canIncrementalReplayFor("env-1"))
        assertFalse(sampleSnapshot(isOversizedWithoutHistory = true).canIncrementalReplayFor("env-1"))
    }

    @Test
    fun extendsReplayableSnapshot_onlyWhenTheTurnsReachBackToTheCachedOnes() {
        val cached = sampleSnapshot(turns = listOf(ChatTurn(id = "t1"), ChatTurn(id = "t2")))
        // Cached turns plus a replayed one: the seq may advance while the older history still downloads.
        assertTrue(extendsReplayableSnapshot(listOf(ChatTurn(id = "t1"), ChatTurn(id = "t2"), ChatTurn(id = "t3")), cached))
        // A live-only transcript that starts after the cached turns is partial.
        assertFalse(extendsReplayableSnapshot(listOf(ChatTurn(id = "t3")), cached))
        assertFalse(extendsReplayableSnapshot(listOf(ChatTurn(id = "t1")), sampleSnapshot(lastServerSeq = 0L)))
        assertFalse(extendsReplayableSnapshot(listOf(ChatTurn(id = "t1")), null))
    }

    @Test
    fun shouldAttemptFastResume_enablesOnNormalReentryWhenSocketDropped_andSkipsOnReloadFullHistory() {
        assertTrue(
            shouldAttemptFastResume(
                forceReconnect = false,
                hasLiveSocket = false,
                reloadFullHistory = false,
                hasMatchingTarget = true
            )
        )
        assertTrue(
            shouldAttemptFastResume(
                forceReconnect = true,
                hasLiveSocket = true,
                reloadFullHistory = false,
                hasMatchingTarget = true
            )
        )
        assertFalse(
            shouldAttemptFastResume(
                forceReconnect = false,
                hasLiveSocket = true,
                reloadFullHistory = false,
                hasMatchingTarget = true
            )
        )
        assertFalse(
            shouldAttemptFastResume(
                forceReconnect = true,
                hasLiveSocket = false,
                reloadFullHistory = true,
                hasMatchingTarget = true
            )
        )
        assertFalse(
            shouldAttemptFastResume(
                forceReconnect = false,
                hasLiveSocket = false,
                reloadFullHistory = false,
                hasMatchingTarget = false
            )
        )
    }

    @Test
    fun savedCloudHistoryIsReusedOnlyWhenItJoinsTheTurnsOnScreen() {
        val saved = listOf(
            ChatTurn(id = "h1", startedAt = "2026-12-30T10:00:00Z"),
            ChatTurn(id = "h2", startedAt = "2026-12-30T11:00:00Z")
        )
        // Shares a turn.
        assertTrue(cloudHistoryJoins(saved, listOf(ChatTurn(id = "h2"), ChatTurn(id = "n1"))))
        // Other ids (host-named turns), but the saved copy reaches the first turn on screen.
        assertTrue(cloudHistoryJoins(saved, listOf(ChatTurn(id = "x", startedAt = "2026-12-30T11:00:00Z"))))
        assertTrue(cloudHistoryJoins(saved, emptyList()))
        // Ends before the turns on screen start: the turns in between are missing, so download again.
        assertFalse(cloudHistoryJoins(saved, listOf(ChatTurn(id = "n5", startedAt = "2026-12-31T09:00:00Z"))))
        assertFalse(cloudHistoryJoins(saved, listOf(ChatTurn(id = "n5"))))
        assertFalse(cloudHistoryJoins(emptyList(), listOf(ChatTurn(id = "n5"))))
    }

    @Test
    fun snapshotWithARunningTurnIsNeverTakenAsComplete() {
        // The host's chat modifiedAt does not move while a turn runs; a cut-off turn must not pass as complete.
        val running = sampleSnapshot(turns = listOf(ChatTurn(id = "t1"), ChatTurn(id = "t2", isActive = true)))
        assertEquals(0L, running.completeAtMs)
        val idle = sampleSnapshot(turns = listOf(ChatTurn(id = "t1"), ChatTurn(id = "t2")))
        assertEquals(idle.cachedAtMs, idle.completeAtMs)
    }

    @Test
    fun savedHistoryFillsTheGapOnlyWhenItReachesTheFirstLiveTurn() {
        val current = listOf(ChatTurn(id = "c1"), ChatTurn(id = "c2"), ChatTurn(id = "live1"))
        val reachesLive = listOf(ChatTurn(id = "c2"), ChatTurn(id = "missed"), ChatTurn(id = "live1"))
        val stopsShort = listOf(ChatTurn(id = "c2"), ChatTurn(id = "missed"))
        assertTrue(io.github.rinceyuan.pilot.network.cloudHistoryFillsGap(reachesLive, current, "c2"))
        assertFalse(io.github.rinceyuan.pilot.network.cloudHistoryFillsGap(stopsShort, current, "c2"))
        assertFalse("no live turn yet: nothing proves the gap closed", io.github.rinceyuan.pilot.network.cloudHistoryFillsGap(reachesLive, current.take(2), "c2"))

        // A downloaded copy that lags the host (no live turn in it) keeps the card while live turns follow the gap.
        val gapAfter = { g: String, h: List<ChatTurn>, c: List<ChatTurn>, f: Boolean -> io.github.rinceyuan.pilot.network.remainingUnsyncedGap(g, h, c, f) }
        assertEquals("c2", gapAfter("c2", stopsShort, current, true))
        assertNull(gapAfter("c2", reachesLive, current, true))
        assertNull("nothing after the gap yet: a download closes it", gapAfter("c2", stopsShort, current.take(2), true))
        assertEquals("a saved copy proves nothing there", "c2", gapAfter("c2", stopsShort, current.take(2), false))
    }
}
