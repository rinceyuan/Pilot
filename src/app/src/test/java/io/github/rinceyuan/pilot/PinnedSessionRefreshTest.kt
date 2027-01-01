package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.EncryptionKeyInfo
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.PINNED_PREWARM_COOLDOWN_MS
import io.github.rinceyuan.pilot.network.PINNED_PREWARM_FAILURE_COOLDOWN_MS
import io.github.rinceyuan.pilot.network.PinnedSessionPrewarmer
import io.github.rinceyuan.pilot.network.RecentlyOpenedSessions
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.commitPrewarmedSnapshot
import io.github.rinceyuan.pilot.network.isSettledStateForPrewarm
import io.github.rinceyuan.pilot.network.prewarmPinnedSessionSnapshot
import io.github.rinceyuan.pilot.network.shouldPrewarmPinnedSession
import io.github.rinceyuan.pilot.service.evaluatePinnedBackgroundRefresh
import io.github.rinceyuan.pilot.service.mergeDashboardSessionsPreservingHostOnly
import io.github.rinceyuan.pilot.service.selectPinnedSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

class PinnedSessionRefreshTest {

    @Test
    fun recentlyOpenedSessions_keepsTheLastOpenedWithinTheWindow_newestFirst() {
        val recent = RecentlyOpenedSessions(maxCount = 2, windowMs = 1_000L)
        recent.note("a", nowMs = 0L)
        recent.note("b", nowMs = 100L)
        recent.note("a", nowMs = 200L)
        recent.note("c", nowMs = 300L)
        assertEquals(listOf("c", "a"), recent.ids(nowMs = 400L))
        assertFalse(recent.contains("b", nowMs = 400L))
        // "a" was opened 1 s before: out of the window, "c" still in.
        assertEquals(listOf("c"), recent.ids(nowMs = 1_200L))
        assertTrue(recent.contains("c", nowMs = 1_200L))
        assertFalse(recent.contains("a", nowMs = 1_200L))

        // Saved and restored across a restart: the newest maxCount entries, same order.
        val restored = RecentlyOpenedSessions(maxCount = 2, windowMs = 1_000L)
        restored.restore(mapOf("x" to 50L) + recent.entries())
        assertEquals(listOf("c", "a"), restored.ids(nowMs = 400L))
    }

    private fun sampleHost(
        id: String = "env-1",
        status: String = "online",
        withKey: Boolean = true
    ) = EnvironmentInfo(
        id = id,
        name = "Copilot CLI on PC",
        kind = "user-local",
        status = status,
        encryptionKeys = if (withKey) {
            listOf(
                EncryptionKeyInfo(
                    keyId = "k1",
                    algorithm = "hpke-x25519-hkdf-sha256-aes256gcm",
                    publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                    use = "auth-token"
                )
            )
        } else emptyList()
    )

    private fun sampleSession(
        id: String,
        state: String = "idle",
        taskId: String? = "task-$id",
        envId: String? = "env-1",
        uri: String? = "ahp-session:/$id",
        updatedAt: String? = "2026-12-27T12:05:00Z"
    ) = SessionSummary(
        id = id,
        name = "Session $id",
        state = state,
        taskId = taskId,
        environmentId = envId,
        ahpResourceUri = uri,
        lastUpdatedAt = updatedAt
    )

    private fun sampleCached(
        sessionId: String = "s1",
        envId: String = "env-1",
        seq: Long = 100L,
        cachedAtMs: Long = Instant.parse("2026-12-27T12:00:00Z").toEpochMilli(),
        oversized: Boolean = false
    ) = CachedSessionSnapshot(
        sessionUri = "ahp-session:/$sessionId",
        chatUri = "ahp-chat:/$sessionId",
        envId = envId,
        environmentName = "PC",
        sessionTitle = "Session $sessionId",
        workingDirectory = "C:\\repo",
        turns = listOf(ChatTurn(id = "t1", userText = "hi", parts = listOf(ChatPart.Markdown("m1", "hello")))),
        turnsNextCursor = null,
        pendingMessages = emptyList(),
        selectedModelId = null,
        selectedReasoningEffort = null,
        selectedContextTier = null,
        selectedProviderId = null,
        sessionMode = "interactive",
        approvalMode = "default",
        effectiveApprovalMode = "default",
        usageInfo = null,
        autoModeResolution = null,
        checkpoints = emptyList(),
        githubReferences = emptyList(),
        changes = null,
        changesets = emptyList(),
        mcpServers = emptyList(),
        isOversizedWithoutHistory = oversized,
        lastServerSeq = seq,
        cachedAtMs = cachedAtMs
    )

    // --- Option A tests ---

    @Test
    fun selectPinnedSessions_includesServerAndLocalPins_andEnforcesCap() {
        val sessions = (1..12).map { i ->
            sampleSession(id = "s$i", taskId = if (i <= 10) "t$i" else null)
        }
        val selected = selectPinnedSessions(
            sessions = sessions,
            pinnedTaskIds = (1..9).map { "t$it" }.toSet(),
            localPinnedSessionIds = setOf("s11", "s12"),
            maxCount = TokenStore.MAX_PINNED_BG_SESSIONS
        )
        assertEquals(TokenStore.MAX_PINNED_BG_SESSIONS, selected.size)
        assertEquals((1..8).map { "s$it" }, selected.map { it.id })

        val mixed = selectPinnedSessions(
            sessions = sessions,
            pinnedTaskIds = setOf("t2"),
            localPinnedSessionIds = setOf("s11")
        )
        assertEquals(listOf("s2", "s11"), mixed.map { it.id })
    }

    @Test
    fun mergeDashboardSessionsPreservingHostOnly_keepsOnlineHostOnlyAndDropsOfflineOrCloudDuplicates() {
        val freshCloud = listOf(
            sampleSession(id = "cloud-1", taskId = "t-cloud-1", envId = "env-online")
        )
        val prevCached = listOf(
            sampleSession(id = "cloud-1", taskId = "t-cloud-1", envId = "env-online"),
            sampleSession(id = "local-online", taskId = null, envId = "env-online"),
            sampleSession(id = "local-offline", taskId = null, envId = "env-offline"),
            sampleSession(id = "archived-cloud", taskId = "t-old", envId = "env-online")
        )
        val merged = mergeDashboardSessionsPreservingHostOnly(
            freshCloudSessions = freshCloud,
            previousCachedSessions = prevCached,
            onlineHostIds = setOf("env-online")
        )
        assertEquals(listOf("cloud-1", "local-online"), merged.map { it.id })
    }

    @Test
    fun evaluatePinnedBackgroundRefresh_keepsAttentionOfSessionsItDidNotEvaluate() {
        val outcome = evaluatePinnedBackgroundRefresh(
            pinnedSessions = listOf(sampleSession(id = "s1", state = "in_progress")),
            previousObservedStates = mapOf("s1" to "idle"),
            previousSnapshotSessions = emptyList(),
            previousPendingAttention = mapOf(
                "s1" to SessionAttention.COMPLETED,
                "local-pin" to SessionAttention.NEEDS_ATTENTION,
                "archived-elsewhere" to SessionAttention.NEEDS_ATTENTION
            ),
            stillPinnedIds = setOf("s1", "local-pin")
        )
        // A session gone from the list or the pins loses its entry (and the worker cancels its alert).
        assertEquals(mapOf("local-pin" to SessionAttention.NEEDS_ATTENTION), outcome.updatedPendingAttention)
    }

    @Test
    fun evaluatePinnedBackgroundRefresh_seedsFromSnapshot_detectsTransitions_dedupsAndEscalates() {
        val prevSnapshot = listOf(
            sampleSession(id = "s1", state = "in_progress"),
            sampleSession(id = "s2", state = "idle")
        )
        // Run 1: s1 transitions in_progress -> idle; s2 stays idle
        val run1 = evaluatePinnedBackgroundRefresh(
            pinnedSessions = listOf(
                sampleSession(id = "s1", state = "idle"),
                sampleSession(id = "s2", state = "idle")
            ),
            previousObservedStates = emptyMap(),
            previousSnapshotSessions = prevSnapshot,
            previousPendingAttention = emptyMap()
        )
        assertEquals(1, run1.newlyTriggered.size)
        assertEquals("s1" to SessionAttention.COMPLETED, run1.newlyTriggered.single().let { it.first.id to it.second })
        assertEquals(mapOf("s1" to SessionAttention.COMPLETED), run1.updatedPendingAttention)

        // Run 2: same states -> zero duplicate alerts, badge preserved
        val run2 = evaluatePinnedBackgroundRefresh(
            pinnedSessions = listOf(
                sampleSession(id = "s1", state = "idle"),
                sampleSession(id = "s2", state = "idle")
            ),
            previousObservedStates = run1.updatedObservedStates,
            previousSnapshotSessions = prevSnapshot,
            previousPendingAttention = run1.updatedPendingAttention
        )
        assertTrue(run2.newlyTriggered.isEmpty())
        assertEquals(mapOf("s1" to SessionAttention.COMPLETED), run2.updatedPendingAttention)

        // Run 3: s1 escalates to waiting_for_approval -> triggers NEEDS_ATTENTION
        val run3 = evaluatePinnedBackgroundRefresh(
            pinnedSessions = listOf(
                sampleSession(id = "s1", state = "waiting_for_approval"),
                sampleSession(id = "s2", state = "idle")
            ),
            previousObservedStates = run2.updatedObservedStates,
            previousSnapshotSessions = prevSnapshot,
            previousPendingAttention = run2.updatedPendingAttention
        )
        assertEquals(1, run3.newlyTriggered.size)
        assertEquals("s1" to SessionAttention.NEEDS_ATTENTION, run3.newlyTriggered.single().let { it.first.id to it.second })

        // Run 4: s1 resumes running -> clears badge without alert
        val run4 = evaluatePinnedBackgroundRefresh(
            pinnedSessions = listOf(
                sampleSession(id = "s1", state = "in_progress"),
                sampleSession(id = "s2", state = "idle")
            ),
            previousObservedStates = run3.updatedObservedStates,
            previousSnapshotSessions = prevSnapshot,
            previousPendingAttention = run3.updatedPendingAttention
        )
        assertTrue(run4.newlyTriggered.isEmpty())
        assertTrue(run4.updatedPendingAttention.isEmpty())
    }

    @Test
    fun tokenStore_persistsPinnedAutoRefreshSettingsAndBackgroundAttention_andClearCachePreservesPrefs() {
        val store = TokenStore(prefs = InMemorySharedPreferences(), cipher = null)
        assertTrue(store.isPinnedBgRefreshEnabled())
        assertEquals(15, store.getPinnedBgRefreshIntervalMinutes())
        assertTrue(store.isPinnedPrewarmEnabled())
        assertTrue(store.isPinnedPrewarmWifiOnly())

        store.setPinnedAutoRefreshConfig(
            bgRefreshEnabled = false,
            intervalMinutes = 5, // clamped up to 15
            prewarmEnabled = true,
            prewarmWifiOnly = false
        )
        assertFalse(store.isPinnedBgRefreshEnabled())
        assertEquals(15, store.getPinnedBgRefreshIntervalMinutes())
        assertTrue(store.isPinnedPrewarmEnabled())
        assertFalse(store.isPinnedPrewarmWifiOnly())

        store.savePinnedObservedStates(mapOf("s1" to "in_progress", "s2" to "idle"))
        assertEquals(mapOf("s1" to "in_progress", "s2" to "idle"), store.getPinnedObservedStates())

        store.savePendingPinnedAttention(mapOf("s1" to SessionAttention.COMPLETED, "s2" to SessionAttention.NEEDS_ATTENTION))
        store.clearPendingPinnedAttentionFor("s1")
        assertEquals(mapOf("s2" to SessionAttention.NEEDS_ATTENTION), store.getPendingPinnedAttention())

        // removeLocalPinnedSession removes existing entry and is a no-op when absent
        assertEquals(setOf("loc-1"), store.toggleLocalPinnedSession("loc-1"))
        assertEquals(setOf("loc-1"), store.removeLocalPinnedSession("loc-missing"))
        assertTrue(store.removeLocalPinnedSession("loc-1").isEmpty())

        store.setLastPinnedBgRefreshAtMs(123456L)
        store.clearCacheOnly()
        assertTrue(store.getPinnedObservedStates().isEmpty())
        assertTrue(store.getPendingPinnedAttention().isEmpty())
        assertEquals(0L, store.getLastPinnedBgRefreshAtMs())
        // User settings survive clearCacheOnly
        assertFalse(store.isPinnedBgRefreshEnabled())
        assertFalse(store.isPinnedPrewarmWifiOnly())
    }

    // --- Option B tests ---

    @Test
    fun shouldPrewarmPinnedSession_enforcesAllGuardsAndCooldowns() {
        val now = Instant.parse("2026-12-27T12:10:00Z").toEpochMilli()
        val host = sampleHost()
        val cached = sampleCached(cachedAtMs = Instant.parse("2026-12-27T12:00:00Z").toEpochMilli())
        val settled = sampleSession(id = "s1", state = "idle", updatedAt = "2026-12-27T12:05:00Z")

        assertTrue(isSettledStateForPrewarm("idle"))
        assertTrue(isSettledStateForPrewarm("waiting_for_approval"))
        assertFalse(isSettledStateForPrewarm("in_progress"))
        assertFalse(isSettledStateForPrewarm("queued"))

        // Eligible baseline
        assertTrue(
            shouldPrewarmPinnedSession(
                session = settled,
                isPinned = true,
                activeChatSessionId = null,
                cached = cached,
                hostEnv = host,
                lastAttemptAtMs = 0L,
                lastFailureAtMs = 0L,
                nowMs = now,
                requireNewerThanCache = true
            )
        )
        // Rejected when currently open in chat
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, "s1", cached, host, 0L, 0L, now, false)
        )
        // Rejected when not pinned
        assertFalse(
            shouldPrewarmPinnedSession(settled, false, null, cached, host, 0L, 0L, now, false)
        )
        // Rejected while running
        assertFalse(
            shouldPrewarmPinnedSession(settled.copy(state = "in_progress"), true, null, cached, host, 0L, 0L, now, false)
        )
        // Rejected when host lacks HPKE key (cold-start snapshot)
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, null, cached, sampleHost(withKey = false), 0L, 0L, now, false)
        )
        // Rejected when snapshot is oversized or has no replay seq
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, null, sampleCached(seq = 0L), host, 0L, 0L, now, false)
        )
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, null, sampleCached(oversized = true), host, 0L, 0L, now, false)
        )
        // Rejected by attempt / failure cooldown
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, null, cached, host, now - PINNED_PREWARM_COOLDOWN_MS + 1_000L, 0L, now, false)
        )
        assertFalse(
            shouldPrewarmPinnedSession(settled, true, null, cached, host, 0L, now - PINNED_PREWARM_FAILURE_COOLDOWN_MS + 1_000L, now, false)
        )
        // Rejected when requireNewerThanCache=true and updatedAt <= cachedAtMs
        assertFalse(
            shouldPrewarmPinnedSession(
                settled.copy(lastUpdatedAt = "2026-12-27T11:59:00Z"),
                true, null, cached, host, 0L, 0L, now, requireNewerThanCache = true
            )
        )
    }

    @Test
    fun commitPrewarmedSnapshot_rejectsActiveSession_evictedGeneration_andSeqRegression() {
        val http = okhttp3.OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val base = sampleCached(sessionId = "s1", seq = 100L)
        val gen0 = client.snapshotCacheGeneration.get()
        assertTrue(client.commitPrewarmedSnapshot(base, expectedMemGen = gen0, diskGeneration = null, writeDisk = false))

        // Seq regression rejected
        assertFalse(
            client.commitPrewarmedSnapshot(base.copy(lastServerSeq = 99L), expectedMemGen = gen0, diskGeneration = null, writeDisk = false)
        )
        assertEquals(100L, client.getCachedSessionSnapshot(base.sessionUri)?.lastServerSeq)

        // Eviction bumps generation so in-flight prewarm cannot resurrect deleted cache
        client.evictSessionSnapshot(base.sessionUri)
        assertFalse(
            client.commitPrewarmedSnapshot(base.copy(lastServerSeq = 120L), expectedMemGen = gen0, diskGeneration = null, writeDisk = false)
        )
        assertNull(client.getCachedSessionSnapshot(base.sessionUri))

        // Active session guard
        val gen1 = client.snapshotCacheGeneration.get()
        client.currentSessionUri = base.sessionUri
        assertFalse(
            client.commitPrewarmedSnapshot(base.copy(lastServerSeq = 120L), expectedMemGen = gen1, diskGeneration = null, writeDisk = false)
        )
        client.currentSessionUri = null

        // The host restarted while the probe ran (another connection found it): its old-numbering seq is not kept.
        val probeStarted = System.currentTimeMillis() - 1_000L
        client.invalidateHostSeqs(base.envId!!)
        assertFalse(
            client.commitPrewarmedSnapshot(
                base.copy(lastServerSeq = 130L), expectedMemGen = client.snapshotCacheGeneration.get(),
                diskGeneration = null, writeDisk = false, probeStartedAtMs = probeStarted
            )
        )
    }

    @Test
    fun prewarmer_serializesQueue_andCancelsWhenUserOpensSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val host = sampleHost()
            val executed = CopyOnWriteArrayList<String>()
            val s1 = sampleSession(id = "s1", state = "idle")
            val s2 = sampleSession(id = "s2", state = "idle")
            val prewarmer = PinnedSessionPrewarmer(
                scope = scope,
                isEnabled = { true },
                isNetworkAllowed = { true },
                isUserAttachBusy = { false },
                activeChatSessionId = { null },
                resolveToken = { "gh-token" },
                resolveHost = { host },
                isPinned = { true },
                loadCachedSnapshot = { uri -> sampleCached(sessionId = uri.removePrefix("ahp-session:/")) },
                runPrewarm = { _, _, uri ->
                    val id = uri.removePrefix("ahp-session:/")
                    executed += id
                    delay(120L)
                    sampleCached(sessionId = id, seq = 150L)
                }
            )
            prewarmer.enqueue(listOf(s1, s2), requireNewerThanCache = false, debounceMs = 20L)
            // Cancel s2 before it runs
            prewarmer.cancelForSession("s2")
            withTimeout(3_000) {
                while (executed.isEmpty()) delay(20L)
                delay(200L)
            }
            assertEquals(listOf("s1"), executed.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prewarmer_dropsAQueuedPrewarmWhenTheSessionRunsAgain() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val host = sampleHost()
            val executed = CopyOnWriteArrayList<String>()
            val prewarmer = PinnedSessionPrewarmer(
                scope = scope,
                isEnabled = { true },
                isNetworkAllowed = { true },
                isUserAttachBusy = { false },
                activeChatSessionId = { null },
                resolveToken = { "gh-token" },
                resolveHost = { host },
                isPinned = { true },
                loadCachedSnapshot = { uri -> sampleCached(sessionId = uri.removePrefix("ahp-session:/")) },
                runPrewarm = { _, _, uri ->
                    val id = uri.removePrefix("ahp-session:/")
                    executed += id
                    sampleCached(sessionId = id, seq = 150L)
                }
            )
            prewarmer.enqueue(listOf(sampleSession(id = "s1", state = "idle"), sampleSession(id = "s2", state = "idle")), requireNewerThanCache = false, debounceMs = 200L)
            // Queued turns: idle for 50 ms, then running again.
            prewarmer.noteSessionState("s1", "in_progress")
            prewarmer.enqueue(listOf(sampleSession(id = "s2", state = "in_progress")), requireNewerThanCache = false, debounceMs = 200L)
            delay(800L)
            assertEquals(emptyList<String>(), executed.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prewarmPinnedSessionSnapshot_replaysNewTurnsSilentlyWithoutTouchingMainStateOrAnnouncingClient() = runBlocking {
        val host = FakeAhpHost("pin")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) {
                client.attachToSession("gh-token", host.env, host.sessionUri, "Pinned Chat")
            }
            client.cacheCurrentSessionSnapshot()
            val initialCached = client.getCachedSessionSnapshot(host.sessionUri)
            assertNotNull(initialCached)
            val seqBefore = initialCached!!.lastServerSeq
            assertTrue(seqBefore > 0L)

            // Leave chat (simulate being on session list or another session) and let leave frames flush
            client.unsubscribeCurrent()
            delay(150L)
            val mainStateBefore = client.state.value
            val receivedCountBefore = host.received.size

            // Host produces a brand-new completed turn while user is away
            host.emit(
                host.chatUri,
                buildJsonObject {
                    put("type", "chat/turnStarted")
                    put("turnId", "t2")
                    putJsonObject("message") { put("text", "second") }
                }
            )
            host.emit(
                host.chatUri,
                buildJsonObject {
                    put("type", "chat/partDelta")
                    put("turnId", "t2")
                    put("partId", "m2")
                    put("kind", "markdown")
                    put("delta", "fresh background reply")
                }
            )
            host.emit(
                host.chatUri,
                buildJsonObject {
                    put("type", "chat/turnComplete")
                    put("turnId", "t2")
                }
            )

            // Option B silent prewarm runs on an isolated probe
            client.hotReplayFailedAtMs[host.sessionUri] = System.currentTimeMillis()
            val updated = withTimeout(15_000) {
                client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri)
            }
            assertNotNull(updated)
            assertFalse("the replay works again: the next open may use it", client.hotReplayRecentlyFailed(host.sessionUri))
            assertEquals(2, updated!!.turns.size)
            assertEquals("t2", updated.turns.last().id)
            assertFalse(updated.turns.last().isActive)
            assertTrue(updated.lastServerSeq > seqBefore)

            // Cached snapshot in main client now has t2 ready for instant reopen
            val cachedAfter = client.getCachedSessionSnapshot(host.sessionUri)
            assertEquals(2, cachedAfter?.turns?.size)
            assertEquals(updated.lastServerSeq, cachedAfter?.lastServerSeq)

            // Main client UI state and active session pointer were never disturbed
            assertEquals(mainStateBefore.turns.size, client.state.value.turns.size)
            assertNull(client.currentSessionUri)

            // Probe used incremental reconnect, did NOT announce itself as an active viewer or run a full subscribe
            val probeCalls = host.received.drop(receivedCountBefore)
            assertTrue("expected reconnect in $probeCalls", probeCalls.any { it["method"]?.jsonPrimitive?.contentOrNull == "reconnect" })
            assertTrue("unexpected subscribe in $probeCalls", probeCalls.none { it["method"]?.jsonPrimitive?.contentOrNull == "subscribe" })
            assertTrue("unexpected activeClient in $probeCalls", probeCalls.none { it.toString().contains("activeClient") })

            // After host restart (serverSeq reset below cached seq), prewarm aborts cleanly,
            // zeroes the dead pre-restart seq on the main cache, and preserves preview turns.
            host.restart()
            val afterRestart = withTimeout(15_000) {
                client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri)
            }
            assertNull(afterRestart)
            val invalidated = client.getCachedSessionSnapshot(host.sessionUri)
            assertEquals(2, invalidated?.turns?.size)
            assertEquals(0L, invalidated?.lastServerSeq)
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun prewarmTheHostCutsOff_isNotRetriedUntilOpened_andTheOpenSkipsTheHotReplay() = runBlocking {
        val host = FakeAhpHost("cut")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            host.beforeAnswer = { method, _ -> if (method == "reconnect") { host.relayClose(); true } else false }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertTrue("an open goes straight to the full subscribe", client.hotReplayRecentlyFailed(host.sessionUri))

            val reconnects = host.receivedMethods().count { it == "reconnect" }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals("not retried before an open", reconnects, host.receivedMethods().count { it == "reconnect" })
            // Nor after a process restart, which loses the in-memory mark.
            client.prewarmReplayDroppedAtMs.clear()
            io.github.rinceyuan.pilot.network.prewarmFailedAtMs.clear()
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals("not retried after a restart", reconnects, host.receivedMethods().count { it == "reconnect" })

            // The open's full load brings the cache past the seq that was cut off: the next open replays again.
            host.beforeAnswer = null
            host.emit(host.chatUri, buildJsonObject { put("type", "chat/turnStarted"); put("turnId", "t2"); putJsonObject("userMessage") { put("text", "second") } })
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            val before = host.receivedMethods().count { it == "reconnect" }
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            assertTrue("replayed from the new seq", host.receivedMethods().count { it == "reconnect" } > before)
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun oversizedChatWithoutCloudHistory_keepsItsCachedTurns() = runBlocking {
        val host = FakeAhpHost("nohist")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            // The chat grew past the host's 32 MiB snapshot limit, and its task has no cloud history (404).
            host.beforeAnswer = { method, params ->
                if (method == "subscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == host.chatUri) {
                    host.relayClose(); true
                } else false
            }
            withTimeout(20_000) {
                client.attachToSession("gh-token", host.env, host.sessionUri, "Chat", forceReconnect = true, reloadFullHistory = true)
            }
            val s = client.state.value
            assertEquals(io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTED, s.phase)
            assertEquals("the cached transcript stays on screen", listOf("t1"), s.turns.map { it.id })
            assertEquals("with the gap to the live turns marked", "t1", s.unsyncedAfterTurnId)
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun chatOverTheFrameLimit_answeredAsAnError_attachesLiveOnlyAtOnce() = runBlocking {
        val host = FakeAhpHost("framelimit")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            // A newer host answers instead of closing the relay.
            host.rpcErrors["subscribe ${host.chatUri}"] = -32603 to
                "the response to 'subscribe' is 34455511 bytes, over this connection's 33554432-byte frame limit; the channel is not subscribed"
            val connectsBefore = host.connectCount.get()
            withTimeout(20_000) {
                client.attachToSession("gh-token", host.env, host.sessionUri, "Chat", forceReconnect = true, reloadFullHistory = true)
            }
            val s = client.state.value
            assertEquals(io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTED, s.phase)
            assertEquals(listOf("t1"), s.turns.map { it.id })
            assertTrue(host.chatUri in client.definitiveOversizedChatUris)
            assertEquals("only the forced reconnect's own connection", 1, host.connectCount.get() - connectsBefore)
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun prewarmTheHostCannotReplay_isNotRepeatedFromTheSameSeq() = runBlocking {
        val host = FakeAhpHost("missing")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            host.reconnectMode = "missingChat"
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertTrue("an open skips the same doomed replay", client.hotReplayRecentlyFailed(host.sessionUri))

            val reconnects = host.receivedMethods().count { it == "reconnect" }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals("not asked again from the same seq", reconnects, host.receivedMethods().count { it == "reconnect" })
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun aSnapshotAnswer_isKeptAsTheNewCache() = runBlocking {
        val host = FakeAhpHost("snap")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            val seqBefore = client.getCachedSessionSnapshot(host.sessionUri)!!.lastServerSeq
            // Out of the host's replay window: it answers with full snapshots, here holding a newer turn.
            host.snapshotTurns += host.turn("t2", "second", "m2" to "reply 2")
            host.reconnectMode = "snapshot"
            val updated = withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) }
            assertNotNull("the snapshot was already downloaded: kept, not thrown away", updated)
            assertEquals(listOf("t1", "t2"), updated!!.turns.map { it.id })
            assertTrue(updated.lastServerSeq >= seqBefore)
            assertEquals(updated.lastServerSeq, client.getCachedSessionSnapshot(host.sessionUri)?.lastServerSeq)
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun alertText_isSkippedOnlyAfterAHeavyCatchUp() = runBlocking {
        val host = FakeAhpHost("alert-cost")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            // Too big for the relay as a whole, yet its catch-ups are small: the alert still gets its text.
            client.definitiveOversizedChatUris += host.chatUri
            assertFalse(client.alertTextTooCostly(host.sessionUri))
            client.noteReplayCutOff(host.sessionUri)
            assertFalse("one cut-off may be chance", client.alertTextTooCostly(host.sessionUri))
            client.noteReplayCutOff(host.sessionUri)
            assertTrue("cut off again and again", client.alertTextTooCostly(host.sessionUri))
            client.noteReplayWentThrough(host.sessionUri)
            assertFalse(client.alertTextTooCostly(host.sessionUri))
            client.heavyPrewarmChars[host.sessionUri] = 20L * 1024 * 1024
            assertTrue(client.alertTextTooCostly(host.sessionUri))
        } finally {
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun aHostThatJustTimedOut_getsNoBackgroundCatchUps() = runBlocking {
        val host = FakeAhpHost("slow-host")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            io.github.rinceyuan.pilot.network.noteHostSlow(host.env.id)
            val reconnects = host.receivedMethods().count { it == "reconnect" }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals("the busy host is left alone", reconnects, host.receivedMethods().count { it == "reconnect" })
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun noPrewarmStartsWhileTheSessionIsBeingOpened() = runBlocking {
        val host = FakeAhpHost("opening")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            // An open began (it cancels the probe); an alert-text fill waiting for the lock must not start a new one.
            io.github.rinceyuan.pilot.network.cancelPrewarmProbe(host.sessionUri)
            val reconnects = host.receivedMethods().count { it == "reconnect" }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals(reconnects, host.receivedMethods().count { it == "reconnect" })
            io.github.rinceyuan.pilot.network.notePrewarmOpenEnded(host.sessionUri)
            assertNotNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun aResumedProbeWhoseReplayIsCutOff_isNotReplayedAgainAfterAFullHandshake() = runBlocking {
        val host = FakeAhpHost("cut2")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            host.snapshotTurns += host.turn("t1", "first", "m1" to "reply 1")
            withTimeout(15_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Chat") }
            client.cacheCurrentSessionSnapshot()
            client.unsubscribeCurrent()
            delay(150L)
            // A prewarm that works leaves a probe client id for the next one to resume.
            assertNotNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            host.beforeAnswer = { method, _ -> if (method == "reconnect") { host.relayClose(); true } else false }
            val reconnects = host.receivedMethods().count { it == "reconnect" }
            assertNull(withTimeout(15_000) { client.prewarmPinnedSessionSnapshot("gh-token", host.env, host.sessionUri) })
            assertEquals("the backlog is not requested twice", reconnects + 1, host.receivedMethods().count { it == "reconnect" })
        } finally {
            runCatching { client.closeAllParkedConnections("test end") }
            runCatching { client.closeSocketInternal() }
            host.close()
        }
    }

    @Test
    fun resumeTicketsExpireByIdleTime_andOnlyAFreshProbeIdRefusedMarksTheHost() {
        val host = FakeAhpHost("idle")
        val client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        try {
            val now = System.currentTimeMillis()
            client.reconnectTickets["h1"] = AhpSessionClient.ReconnectTicket("c1", now - 3 * 60 * 60_000L)
            client.hostAliveAtMs["h1"] = now - 5 * 60_000L
            assertEquals("connected 5 min ago", "c1", client.reconnectClientIdFor("h1"))
            client.hostAliveAtMs["h1"] = now - 72 * 60_000L
            assertNull("idle 72 min: the host forgot it", client.reconnectClientIdFor("h1"))

            // A host that refused after 22 min is not offered a resume after 25 min any more; 10 min still is.
            client.reconnectTickets["h3"] = AhpSessionClient.ReconnectTicket("c3", now - 3 * 60 * 60_000L)
            client.noteResumeRefused("h3", idleMs = 22 * 60_000L, message = "RPC -32008: no connection state")
            client.hostAliveAtMs["h3"] = now - 25 * 60_000L
            assertNull(client.reconnectClientIdFor("h3"))
            client.reconnectTickets["h3"] = AhpSessionClient.ReconnectTicket("c3", now - 3 * 60 * 60_000L)
            client.hostAliveAtMs["h3"] = now - 10 * 60_000L
            assertEquals("c3", client.reconnectClientIdFor("h3"))
            client.noteResumeRefused("h4", idleMs = 2 * 60_000L, message = "RPC -32008")
            assertEquals("a refusal right after use is not a forgetting limit", AhpSessionClient.RECONNECT_TICKET_MAX_AGE_MS, client.resumeIdleLimitMs("h4"))

            // A chat whose replay the host cut off twice is not replayed again until one goes through.
            client.noteReplayCutOff("s")
            assertFalse(client.replayCutOffRepeatedly("s"))
            client.noteReplayCutOff("s")
            assertTrue(client.replayCutOffRepeatedly("s"))
            client.noteReplayWentThrough("s")
            assertFalse(client.replayCutOffRepeatedly("s"))

            client.noteProbeResumeRefused("h2", idAgeMs = 64 * 60_000L)
            assertTrue("an old id was only forgotten", client.probeResumeSupported("h2"))
            assertEquals("64 min is past the default limit anyway", AhpSessionClient.RECONNECT_TICKET_MAX_AGE_MS, client.resumeIdleLimitMs("h2"))
            client.noteProbeResumeRefused("h5", idAgeMs = 20 * 60_000L)
            assertEquals(20 * 60_000L, client.resumeIdleLimitMs("h5"))
            client.noteProbeResumeRefused("h2", idAgeMs = 2 * 60_000L)
            assertFalse(client.probeResumeSupported("h2"))

            // A cache clear forgets the replays the host dropped too (they were saved back on the next drop).
            client.recordReplayDrop("s9", 5_000L)
            assertNotNull(client.replayDropBacklog("s9"))
            client.forgetPrewarmProbeClients()
            assertNull(client.replayDropBacklog("s9"))

            // A replay the recorded drop would have turned away went through: the limit moves up past it.
            client.recordReplayDrop("s7", 3_550L)
            client.noteReplayWentThrough("s7", backlog = 1_000L)
            assertEquals("a smaller one says nothing", 3_550L, client.replayDropBacklog("s7"))
            client.noteReplayWentThrough("s7", backlog = 2_000L)
            assertTrue("a replay of 2000 is not skipped again", 2_000L < client.replayDropBacklog("s7")!! / 2)
            client.noteReplayWentThrough("s7", backlog = 5_241L)
            assertNull("one past the drop shows it was no size limit", client.replayDropBacklog("s7"))
        } finally {
            host.close()
        }
    }
}
