package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.SessionUsageInfo
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.FAST_RECONNECT_CHAT_MAX_TURNS
import io.github.rinceyuan.pilot.network.RelayClosedException
import io.github.rinceyuan.pilot.network.SubscribeFailureKind
import io.github.rinceyuan.pilot.network.buildChatSubscribeParams
import io.github.rinceyuan.pilot.network.classifySubscribeFailure
import io.github.rinceyuan.pilot.network.isProactivelyHeavySession
import io.github.rinceyuan.pilot.network.nextChunkAwareDeadline
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongContextAttachTest {

    @Test
    fun unansweredStop_keepsBusyTurnRunning_butClearsOneLongQuiet() {
        val http = OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val chatUri = "ahp-chat:/c"
        val now = System.currentTimeMillis()
        fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString()
        client._state.value = io.github.rinceyuan.pilot.network.LiveSessionState(
            chatUri = chatUri,
            turns = listOf(
                io.github.rinceyuan.pilot.data.ChatTurn(id = "fresh", startedAt = iso(now - 6_000), isActive = true),
                io.github.rinceyuan.pilot.data.ChatTurn(id = "stale", startedAt = iso(now - 10 * 60_000), isActive = true)
            )
        )
        // Device log: a turn 6 s old (host still starting MCP servers) was cleared as "already ended".
        assertNull(client.settleUnansweredCancel(chatUri, "fresh"))
        assertTrue(client._state.value.turns.first { it.id == "fresh" }.isActive)

        client.lastTurnActionId = "stale"
        client.lastTurnActionAtMs = now - 5_000
        assertNull(client.settleUnansweredCancel(chatUri, "stale"))

        client.lastTurnActionAtMs = now - 5 * 60_000
        assertTrue(client.settleUnansweredCancel(chatUri, "stale") != null)
        assertFalse(client._state.value.turns.first { it.id == "stale" }.isActive)
    }

    @Test
    fun classifySubscribeFailure_distinguishesRelayDropTimeoutAndOther() {
        assertEquals(
            SubscribeFailureKind.RELAY_DROP,
            classifySubscribeFailure(RelayClosedException("relay closed"))
        )
        assertEquals(
            SubscribeFailureKind.RELAY_DROP,
            classifySubscribeFailure(IllegalStateException("宿主机主动断开连接"))
        )
        assertEquals(
            SubscribeFailureKind.TIMEOUT,
            classifySubscribeFailure(IllegalStateException("宿主机响应超时 (subscribe, 20s)"))
        )
        assertEquals(
            SubscribeFailureKind.TIMEOUT,
            classifySubscribeFailure(IllegalStateException("WebSocket 已关闭"))
        )
        assertEquals(
            SubscribeFailureKind.OTHER,
            classifySubscribeFailure(IllegalStateException("RPC -32001: session not found"))
        )
        assertEquals(
            SubscribeFailureKind.RELAY_DROP,
            classifySubscribeFailure(
                io.github.rinceyuan.pilot.network.AhpRpcException(
                    -32603,
                    "the response to 'subscribe' is 34455511 bytes, over this connection's 33554432-byte frame limit; the channel is not subscribed",
                    null
                )
            )
        )
    }

    @Test
    fun slowSnapshotBypass_cachesInMemoryFirst_andPromotesToOversizedOnRepeatedTimeout() {
        val http = OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val detected = mutableListOf<String>()
        val cleared = mutableListOf<String>()
        client.onOversizedChatDetected = { uri, _ -> detected.add(uri) }
        client.onOversizedChatCleared = { cleared.add(it) }

        val chatUri = "ahp-chat:/heavy-session"
        assertFalse(client.shouldUseLightweightAttach(chatUri))

        // First timeout: cached in-memory only, not yet persisted as permanently oversized
        client.recordSlowSnapshotBypass(chatUri, definitiveRelayDrop = false)
        assertTrue(client.shouldUseLightweightAttach(chatUri))
        assertTrue(detected.isEmpty())

        // Second consecutive timeout: promoted to persistent oversizedChatUris
        client.recordSlowSnapshotBypass(chatUri, definitiveRelayDrop = false)
        assertTrue(client.shouldUseLightweightAttach(chatUri))
        assertEquals(listOf(chatUri), detected)

        // Successful normal subscribe (e.g. after /compact) clears both in-memory and persistent marks
        client.clearSnapshotBypassMarks(chatUri)
        assertFalse(client.shouldUseLightweightAttach(chatUri))
        assertEquals(listOf(chatUri), cleared)
    }

    @Test
    fun definitiveRelayDrop_promotesImmediatelyToOversized() {
        val http = OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val detected = mutableListOf<String>()
        client.onOversizedChatDetected = { uri, _ -> detected.add(uri) }

        val chatUri = "ahp-chat:/32mb-session"
        client.recordSlowSnapshotBypass(chatUri, definitiveRelayDrop = true)
        assertTrue(client.shouldUseLightweightAttach(chatUri))
        assertEquals(listOf(chatUri), detected)
    }

    @Test
    fun isProactivelyHeavySession_triggersOnHighTokensOrManyCheckpointsOnlyWithHistoryTaskId() {
        val light = SessionUsageInfo(currentTokens = 25_000L, tokenLimit = 200_000L)
        val heavy = SessionUsageInfo(currentTokens = 120_000L, tokenLimit = 200_000L)
        val heavyConv = SessionUsageInfo(currentTokens = 130_000L, conversationTokens = 105_000L)

        assertFalse(isProactivelyHeavySession(light, checkpointCount = 3, historyTaskId = "task-1"))
        assertTrue(isProactivelyHeavySession(heavy, checkpointCount = 2, historyTaskId = "task-1"))
        assertTrue(isProactivelyHeavySession(heavyConv, checkpointCount = 0, historyTaskId = "task-1"))
        assertTrue(isProactivelyHeavySession(light, checkpointCount = 15, historyTaskId = "task-1"))
        // Without a cloud historyTaskId, do not skip chat/subscribe proactively
        assertFalse(isProactivelyHeavySession(heavy, checkpointCount = 20, historyTaskId = null))
        assertFalse(isProactivelyHeavySession(heavy, checkpointCount = 20, historyTaskId = "  "))
    }

    @Test
    fun buildChatSubscribeParams_appliesCustomMaxTurns() {
        val http = OkHttpClient()
        val client = AhpSessionClient(http, CmcApiClient(http))
        val params = client.buildChatSubscribeParams("ahp-chat:/test", maxTurns = FAST_RECONNECT_CHAT_MAX_TURNS)
        val view = params["view"]!!.jsonObject
        assertEquals(FAST_RECONNECT_CHAT_MAX_TURNS, view["turns"]!!.jsonPrimitive.int)
    }

    @Test
    fun chunkAwareDeadline_extendsWhileChunksFlowAndStopsAtHardCap() {
        val sent = 1_000L
        val idle = 12_000L
        val max = 90_000L
        // No chunk yet: plain idle timeout applies (slow snapshot generation still falls back fast)
        assertNull(nextChunkAwareDeadline(sent, lastChunkAtMs = 0L, idleTimeoutMs = idle, maxWhileStreamingMs = max, currentDeadline = sent + idle))
        // Chunk at +10s: wait 12s past the last chunk
        assertEquals(sent + 10_000L + idle, nextChunkAwareDeadline(sent, sent + 10_000L, idle, max, currentDeadline = sent + idle))
        // Stalled since last extension: give up
        assertNull(nextChunkAwareDeadline(sent, sent + 10_000L, idle, max, currentDeadline = sent + 10_000L + idle))
        // Still streaming near the cap: clamp to the hard cap
        assertEquals(sent + max, nextChunkAwareDeadline(sent, sent + 85_000L, idle, max, currentDeadline = sent + 80_000L))
        // Feature disabled for ordinary RPCs
        assertNull(nextChunkAwareDeadline(sent, sent + 5_000L, idle, maxWhileStreamingMs = 0L, currentDeadline = sent + idle))
        // Wider gap between chunks once streaming: a 15s gap no longer aborts the transfer
        assertEquals(
            sent + 30_000L + 20_000L,
            nextChunkAwareDeadline(sent, sent + 30_000L, idle, max, currentDeadline = sent + 22_000L, chunkGapMs = 20_000L)
        )
    }
}