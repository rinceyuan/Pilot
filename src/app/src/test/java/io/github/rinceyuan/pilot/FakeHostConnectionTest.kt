package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.LiveSessionState
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.awaitUserMessageAck
import io.github.rinceyuan.pilot.network.sendUserMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Drives the real AhpSessionClient against [FakeAhpHost] with network faults injected. */
class FakeHostConnectionTest {

    private lateinit var host: FakeAhpHost
    private lateinit var client: AhpSessionClient

    @Before
    fun setUp() {
        host = FakeAhpHost()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        val http = host.httpClient()
        client = AhpSessionClient(http, CmcApiClient(http))
    }

    @After
    fun tearDown() {
        runCatching { client.closeSocketInternal() }
        host.close()
    }

    private fun attach() = runBlocking {
        withTimeout(25_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") }
    }

    private fun awaitState(what: String, timeoutMs: Long = 6_000, cond: (LiveSessionState) -> Boolean): LiveSessionState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = client.state.value
            if (cond(s)) return s
            Thread.sleep(20)
        }
        val s = client.state.value
        fail("timed out waiting for $what; phase=${s.phase} error=${s.errorMessage} turns=${s.turns.map { t -> t.id to t.parts.map(::describe) }}")
        error("unreachable")
    }

    private fun describe(p: ChatPart) = when (p) {
        is ChatPart.Markdown -> "${p.id}:${p.content}"
        is ChatPart.Reasoning -> "${p.id}:r:${p.content}"
        is ChatPart.ToolCall -> "${p.id}:tool:${p.status}"
        is ChatPart.InputRequest -> "${p.id}:input"
    }

    private fun text(s: LiveSessionState, partId: String): String? =
        s.turns.flatMap { it.parts }.filterIsInstance<ChatPart.Markdown>().firstOrNull { it.id == partId }?.content

    private fun turnStarted(id: String, user: String) = buildJsonObject {
        put("type", "chat/turnStarted"); put("turnId", id)
        putJsonObject("message") { put("text", user) }
    }

    private fun part(turn: String, id: String, content: String) = buildJsonObject {
        put("type", "chat/responsePart"); put("turnId", turn)
        putJsonObject("part") { put("kind", "markdown"); put("id", id); put("content", content) }
    }

    private fun delta(turn: String, partId: String, chunk: String) = buildJsonObject {
        put("type", "chat/delta"); put("turnId", turn); put("partId", partId); put("content", chunk)
    }

    private fun complete(turn: String) = buildJsonObject { put("type", "chat/turnComplete"); put("turnId", turn) }

    @Test
    fun attach_loadsSnapshotAndConnects() {
        attach()
        val s = awaitState("connected with snapshot") { it.phase == ConnectionPhase.CONNECTED && it.turns.isNotEmpty() }
        assertEquals(host.chatUri, s.chatUri)
        assertEquals("hi there", text(s, "t1-m"))
        assertTrue(host.receivedMethods().containsAll(listOf("initialize", "authenticate", "subscribe")))
    }

    @Test
    fun liveStreaming_appliesSingleAndBatchedActions() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emitBatch(host.chatUri, listOf(delta("t2", "t2-m", "c"), delta("t2", "t2-m", "d"), complete("t2")))
        val s = awaitState("streamed reply") { st -> st.turns.any { it.id == "t2" && !it.isActive } }
        assertEquals("abcd", text(s, "t2-m"))
        assertNull(s.activeTurnId)
    }

    @Test
    fun relayRedelivery_doesNotDuplicateStreamedText() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        awaitState("first deltas") { text(it, "t2-m") == "ab" }
        host.resendRecent(2)
        host.emit(host.chatUri, delta("t2", "t2-m", "c"))
        val s = awaitState("after redelivery") { text(it, "t2-m")?.endsWith("c") == true }
        assertEquals("abc", text(s, "t2-m"))
    }

    @Test
    fun networkDrop_awpsResumeDeliversActionsSentWhileOffline() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("first part") { text(it, "t2-m") == "a" }
        host.dropConnection()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, delta("t2", "t2-m", "c"))
        host.emit(host.chatUri, complete("t2"))
        attach()
        val s = awaitState("resumed and caught up") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("abc", text(s, "t2-m"))
        assertEquals("AWPS resume should be used", 1, host.resumeCount.get())
        assertEquals("no new REST connect for a resume", 1, host.connectCount.get())
    }

    @Test
    fun networkDrop_relayForgotConnection_fastReconnectReplaysMissedActions() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("first part") { text(it, "t2-m") == "a" }
        host.dropConnection()
        host.forgetRelayConnections()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))
        attach()
        val s = awaitState("replayed") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("ab", text(s, "t2-m"))
        assertTrue("reconnect RPC used", "reconnect" in host.receivedMethods())
        // Live streaming continues on the new connection.
        host.emit(host.chatUri, turnStarted("t3", "next"))
        host.emit(host.chatUri, part("t3", "t3-m", "z"))
        awaitState("live after reconnect") { text(it, "t3-m") == "z" }
    }

    @Test
    fun liveActionArrivingBeforeChatSnapshot_isAppliedOnTop() {
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi", state = "in_progress")
        host.beforeAnswer = { method, params ->
            if (method == "subscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == host.chatUri) {
                // The host streamed one more chunk after taking the snapshot, and it reaches the phone first.
                host.emit(host.chatUri, delta("t1", "t1-m", " there"))
                host.chatFromSeqLag = 1
            }
            false
        }
        attach()
        val s = awaitState("delta applied after snapshot") { text(it, "t1-m") == "hi there" }
        assertEquals("hi there", text(s, "t1-m"))
    }

    @Test
    fun chunkedSnapshotOutOfOrder_isReassembled() {
        val long = "x".repeat(6_000)
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to long)
        host.chunkBytes = 700
        host.shuffleChunks = true
        attach()
        val s = awaitState("big snapshot") { it.phase == ConnectionPhase.CONNECTED && it.turns.isNotEmpty() }
        assertEquals(long, text(s, "t1-m"))
    }

    @Test
    fun sendMessage_echoConfirmsDeliveryWithoutDuplicateTurn() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        val result = client.sendUserMessage("please run")
        val err = runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 3_000) }
        assertNull(err)
        val sent = host.receivedActions("chat/turnStarted").single()
        val turnId = sent["turnId"]!!.jsonPrimitive.content
        host.emit(host.chatUri, part(turnId, "r1", "ok"))
        val s = awaitState("reply in sent turn") { text(it, "r1") == "ok" }
        assertEquals(1, s.turns.count { it.id == turnId })
        assertEquals("please run", s.turns.single { it.id == turnId }.userText)
    }

    @Test
    fun sendMessage_relayAckLostButHostEchoed_isNotRolledBack() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.withholdAcks = true
        val result = client.sendUserMessage("please run")
        val err = runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 800) }
        assertNull("echo proves delivery: $err", err)
        val turnId = host.receivedActions("chat/turnStarted").single()["turnId"]!!.jsonPrimitive.content
        assertTrue(client.state.value.turns.any { it.id == turnId })
    }

    @Test
    fun sendMessage_rejectedByHost_rollsBackOptimisticTurn() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.rejectActionTypes += "chat/turnStarted"
        val result = client.sendUserMessage("please run")
        runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 2_000) }
        val turnId = host.receivedActions("chat/turnStarted").single()["turnId"]!!.jsonPrimitive.content
        val s = awaitState("rolled back") { st -> st.turns.none { it.id == turnId } }
        assertTrue("error shown: ${s.errorMessage}", s.errorMessage.orEmpty().contains("拒绝"))
    }

    @Test
    fun hostGoneWhileSubscribing_failsWithoutMarkingChatOversized() {
        host.beforeAnswer = { method, params ->
            if (method == "subscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == host.chatUri) {
                host.hostDown = true
                host.sendRelayClosed("host went away")
                true
            } else false
        }
        val oversized = mutableListOf<String>()
        client.onOversizedChatDetected = { uri, _ -> oversized += uri }
        val started = System.currentTimeMillis()
        val error = runCatching { attach() }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started
        println("host-gone attach failed after ${elapsed}ms with $error")
        assertTrue("attach must fail while the host is gone", error != null)
        // A retryable failure, not "snapshot too large" (which stops auto-reconnect).
        assertTrue("got $error", !error?.message.orEmpty().contains("32MB"))
        assertTrue("small chat persisted as oversized: $oversized", oversized.isEmpty())
        assertTrue("chat must keep the normal attach path", !client.shouldUseLightweightAttach(host.chatUri))
        // Once the host is back, a normal attach loads the full chat again.
        host.hostDown = false
        host.beforeAnswer = null
        attach()
        val s = awaitState("recovered") { it.phase == ConnectionPhase.CONNECTED && it.turns.isNotEmpty() }
        assertEquals("hi there", text(s, "t1-m"))
    }

    @Suppress("unused")
    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull
}
