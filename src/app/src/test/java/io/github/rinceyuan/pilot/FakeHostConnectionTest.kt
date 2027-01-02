package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.network.renameSession
import io.github.rinceyuan.pilot.network.AUTOMATIONS_CHANNEL
import io.github.rinceyuan.pilot.network.closeAutomations
import io.github.rinceyuan.pilot.network.openAutomations
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.LiveSessionState
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.createAndAttachSession
import io.github.rinceyuan.pilot.network.ensureConnected
import io.github.rinceyuan.pilot.network.loadOlderTurns
import io.github.rinceyuan.pilot.network.prewarmHostConnection
import io.github.rinceyuan.pilot.network.awaitUserMessageAck
import io.github.rinceyuan.pilot.network.completeInputRequest
import io.github.rinceyuan.pilot.network.confirmToolCall
import io.github.rinceyuan.pilot.network.openChangeset
import io.github.rinceyuan.pilot.network.updateSessionConfig
import io.github.rinceyuan.pilot.network.sendUserMessage
import io.github.rinceyuan.pilot.network.cancelPendingMessage
import io.github.rinceyuan.pilot.network.fetchBackgroundAndAutopilotStatus
import io.github.rinceyuan.pilot.network.retryCloudHistoryBackfill
import io.github.rinceyuan.pilot.network.writeHostTextFile
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Drives the real AhpSessionClient against [FakeAhpHost] with network faults injected. */
class FakeHostConnectionTest {

    private lateinit var host: FakeAhpHost
    private lateinit var client: AhpSessionClient
    private lateinit var http: okhttp3.OkHttpClient
    private val extraHosts = mutableListOf<FakeAhpHost>()

    /** Host that GitHub API calls currently reach (the REST endpoints carry no usable host id in JVM tests). */
    @Volatile private var routeTo: FakeAhpHost? = null

    @Before
    fun setUp() {
        host = FakeAhpHost("a")
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        routeTo = host
        http = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val target = routeTo
                if (req.url.host == "api.github.com" && target != null) {
                    val url = req.url.newBuilder().scheme("http").host(target.server.hostName).port(target.server.port).build()
                    chain.proceed(req.newBuilder().url(url).build())
                } else chain.proceed(req)
            }
            .build()
        client = AhpSessionClient(http, CmcApiClient(http))
    }

    @After
    fun tearDown() {
        runCatching { client.closeAllParkedConnections("test end") }
        runCatching { client.closeSocketInternal() }
        host.close()
        extraHosts.forEach { it.close() }
    }

    private fun attach(target: FakeAhpHost = host, sessionUri: String = target.sessionUri, forceReconnect: Boolean = false) = runBlocking {
        routeTo = target
        withTimeout(25_000) { client.attachToSession("gh-token", target.env, sessionUri, "Fake session", forceReconnect = forceReconnect) }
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
    fun aRefusedRename_putsTheTitleBack() {
        attach()
        val before = awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }.sessionTitle
        host.rejectActionTypes += "session/titleChanged"
        assertTrue(client.renameSession("新名字"))
        assertEquals("新名字", client.state.value.sessionTitle)
        awaitState("title restored") { it.sessionTitle == before }
    }

    @Test
    fun leavingAChatWithAQueuedSend_staysAttachedUntilTheHostStartsIt() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        fun detaches() = host.receivedMethods().count { it == "unsubscribe" } + host.receivedActions("session/activeClientRemoved").size
        // The host queued our latest send (its turn has not started): leaving must not drop its sponsor.
        client.lastSend = AhpSessionClient.LastSend(host.chatUri, "m-queued", System.currentTimeMillis())
        assertTrue("screen-off sleep must wait for it", client.holdsQueuedSend())
        client.unsubscribeCurrent()
        Thread.sleep(300)
        assertEquals(0, detaches())
        assertTrue(client.holdsQueuedSend())

        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", "t-queued"); put("queuedMessageId", "m-queued")
            putJsonObject("message") { put("text", "继续") }
        })
        val deadline = System.currentTimeMillis() + 5_000
        while (host.receivedActions("session/activeClientRemoved").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, host.receivedActions("session/activeClientRemoved").size)
        assertEquals(2, host.receivedMethods().count { it == "unsubscribe" })
        assertFalse(client.holdsQueuedSend())

        // A send the host already started does not hold the next leave.
        attach()
        awaitState("reattached") { it.phase == ConnectionPhase.CONNECTED }
        client.lastSend = AhpSessionClient.LastSend(host.chatUri, "m-run", System.currentTimeMillis()).also { it.started = true }
        val before = detaches()
        client.unsubscribeCurrent()
        val deadline2 = System.currentTimeMillis() + 5_000
        while (detaches() < before + 3 && System.currentTimeMillis() < deadline2) Thread.sleep(20)
        assertEquals(before + 3, detaches())
    }

    @Test
    fun leavingAChatWithTwoQueuedSends_staysAttachedUntilTheLastOneStarts() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        for (id in listOf("m-a", "m-b")) host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/pendingMessageSet"); put("id", id); put("kind", "queued")
            putJsonObject("message") { put("text", id) }
        })
        awaitState("both queued") { it.pendingMessages.size == 2 }
        client.lastSend = AhpSessionClient.LastSend(host.chatUri, "m-b", System.currentTimeMillis())
        client.unsubscribeCurrent()
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", "t-a"); put("queuedMessageId", "m-a")
            putJsonObject("message") { put("text", "m-a") }
        })
        Thread.sleep(400)
        assertTrue("the second one still needs us as its sponsor", host.receivedActions("session/activeClientRemoved").isEmpty())
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", "t-b"); put("queuedMessageId", "m-b")
            putJsonObject("message") { put("text", "m-b") }
        })
        val deadline = System.currentTimeMillis() + 5_000
        while (host.receivedActions("session/activeClientRemoved").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, host.receivedActions("session/activeClientRemoved").size)
    }

    @Test
    fun aDroppedSocket_keepsWhatItReceivedForTheNextReplay() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        host.emit(host.chatUri, complete("t2"))
        awaitState("t2 done") { st -> st.turns.any { it.id == "t2" && !it.isActive } }
        val seq = client.lastSeenServerSeq.get()
        host.dropConnection()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        val cached = client.getCachedSessionSnapshot(host.sessionUri)
        assertEquals("the retry resumes after what was received, not from an older save", seq, cached?.lastServerSeq)
        assertTrue(cached!!.turns.any { it.id == "t2" })
    }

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
        val ackResult = runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 2_000) }
        val turnId = host.receivedActions("chat/turnStarted").single()["turnId"]!!.jsonPrimitive.content
        val s = awaitState("rolled back") { st -> st.turns.none { it.id == turnId } }
        assertTrue("error shown: ${s.errorMessage}", s.errorMessage.orEmpty().contains("拒绝"))
        // The caller restores the composer only for a non-null result; otherwise the typed text is lost.
        assertTrue("rejection must be reported to the sender: $ackResult", ackResult.orEmpty().contains("rejected by fake host"))
    }

    @Test
    fun aRejectionAfterTheSenderStoppedWaiting_stillGivesTheTextBack() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        val late = java.util.concurrent.atomic.AtomicReference<String?>(null)
        client.onLateSendRejected = { _, text, _ -> late.set(text) }
        host.rejectActionTypes += "chat/turnStarted"
        host.rejectionDelayMs = io.github.rinceyuan.pilot.network.HOST_VERDICT_WAIT_MS + 800L
        val result = client.sendUserMessage("please run")
        assertNull("no verdict within the wait", runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 2_000) })
        val deadline = System.currentTimeMillis() + 5_000
        while (late.get() == null && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("please run", late.get())
    }

    @Test
    fun sendRejectedForExpiredAuth_reauthenticatesAndReturnsTextForResend() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        val authsBefore = host.receivedMethods().count { it == "authenticate" }
        host.rejectActionTypes += "chat/turnStarted"
        host.rejectionReason = "client is not authorized; authenticate with a valid credential"
        val result = client.sendUserMessage("please run")
        val ackResult = runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 2_000) }
        assertTrue("sender told to resend: $ackResult", ackResult != null)
        val deadline = System.currentTimeMillis() + 5_000
        while (host.receivedMethods().count { it == "authenticate" } <= authsBefore && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue("re-authenticated", host.receivedMethods().count { it == "authenticate" } > authsBefore)
        host.rejectActionTypes.clear()
        val again = client.sendUserMessage("please run")
        assertNull(runBlocking { client.awaitUserMessageAck(again.pendingAck, timeoutMs = 2_000) })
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

    @Test
    fun coldReturnToAHost_showsTheCatchUpStepWhileReplaying() {
        client.maxParkedConnections = 0
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        awaitState("on A") { it.phase == ConnectionPhase.CONNECTED && it.turns.isNotEmpty() }
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, complete("t2"))
        // The host forgot A's client (idle too long): no fast reconnect, a new socket with the full handshake.
        client.reconnectTickets.remove(host.env.id)
        var activeAtReplay: String? = null
        host.beforeAnswer = { method, _ ->
            if (method == "reconnect") {
                activeAtReplay = client.state.value.connectionProgress.activeStep?.label
            }
            false
        }
        attach()
        awaitState("back on A") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" }
        }
        assertTrue("replayed incrementally", host.receivedMethods().contains("reconnect"))
        assertEquals("补齐增量状态", activeAtReplay)
    }

    @Test
    fun quickSwitchWhileAnAuthenticateIsPending_holdsSendsForTheNextOne() {
        host.reconnectDropsAuth = true
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.answerDelay = { method, _ ->
            when (method) {
                "authenticate" -> 300L
                "reconnect" -> 1_500L
                else -> null
            }
        }
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        // The first switch's authenticate is still unanswered when this reconnect drops the auth it restores.
        val switching = Thread { runCatching { attach(sessionUri = second.sessionUri) } }.apply { start() }
        Thread.sleep(600)
        client.rpcNotify("dispatchAction", buildJsonObject {
            put("channel", second.sessionUri)
            putJsonObject("action") { put("type", "test/probe") }
        })
        switching.join(10_000)
        Thread.sleep(800)
        assertEquals("sent between the reconnect and its authenticate", 0, host.unauthenticatedDispatches.get())
    }

    @Test
    fun hostSwitch_parksSocketAndCatchesUpOnReturn() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming on A") { text(it, "t2-m") == "a" }

        attach(hostB)
        val onB = awaitState("on host B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        assertTrue("A parked", client.hasParkedConnection(host.env.id))
        assertTrue("B's view has no A turns", onB.turns.none { it.id == "t2" })

        // Host A keeps working while the phone looks at B.
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))

        attach(host)
        val back = awaitState("back on A") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("ab", text(back, "t2-m"))
        assertTrue("no B turns leak into A", back.turns.none { it.id == "b1" })
        assertEquals("parked socket reused, no new connect", 1, host.connectCount.get())
        host.emit(host.chatUri, turnStarted("t3", "more"))
        host.emit(host.chatUri, part("t3", "t3-m", "z"))
        awaitState("live again on A") { text(it, "t3-m") == "z" }
    }

    @Test
    fun fullParkingPool_keepsThePinnedHostsSocket() {
        val hosts = listOf("b", "c", "d").map { FakeAhpHost(it).also { h -> extraHosts += h } }
        client.configureParking(maxConnections = 2, maxMinutes = 30)
        client.preferredParkHostIds = setOf(host.env.id)
        attach()
        for (h in hosts) {
            attach(h)
            awaitState("on ${h.env.id}") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == h.sessionUri }
        }
        // Parking c filled the pool past its limit: b goes, not the older pinned host.
        assertTrue("pinned host kept", client.hasParkedConnection(host.env.id))
        assertTrue("other host evicted", !client.hasParkedConnection(hosts[0].env.id))
        assertTrue(client.hasParkedConnection(hosts[1].env.id))
    }

    @Test
    fun sameHostSessionSwitch_backReplaysMissedActions() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming") { text(it, "t2-m") == "a" }

        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))
        host.emit(second.chatUri, turnStarted("s3", "x"))

        attach()
        val back = awaitState("back on session 1") { st ->
            st.sessionUri == host.sessionUri && st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("ab", text(back, "t2-m"))
        assertTrue("session 2 turns stay out", back.turns.none { it.id == "s2" || it.id == "s3" })
        assertEquals(1, host.connectCount.get())
    }

    @Test
    fun sameHostSessionSwitch_backDoesNotWaitForReauthentication() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.beforeAnswer = { method, _ ->
            if (method == "authenticate") Thread.sleep(1_500)
            false
        }
        val startedAt = System.currentTimeMillis()
        attach()
        awaitState("back on session 1") { st -> st.sessionUri == host.sessionUri && st.phase == ConnectionPhase.CONNECTED }
        val took = System.currentTimeMillis() - startedAt
        assertTrue("attach waited for authenticate: $took ms", took < 1_200)
        // Requests sent meanwhile wait for the credentials and then go through.
        val sent = client.sendUserMessage("next", sendAsSteering = false)
        assertNull(runBlocking { client.awaitUserMessageAck(sent.pendingAck, timeoutMs = 5_000) })
        val methods = host.receivedMethods()
        assertTrue("sent before authenticate: $methods", methods.lastIndexOf("authenticate") < methods.lastIndexOf("dispatchAction"))
        assertEquals(1, host.connectCount.get())
    }

    @Test
    fun backgroundReauthenticationRejected_isReportedAndDropsTheSocket() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        val reported = java.util.concurrent.atomic.AtomicInteger()
        client.onReauthFailed = { reported.incrementAndGet() }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.rejectAuthenticate = true
        attach()
        awaitState("dropped") { it.phase == ConnectionPhase.ERROR }
        assertEquals("keys reported suspect", 1, reported.get())
    }

    @Test
    fun sameHostSessionSwitch_reconnectSnapshotIsAppliedWithoutResubscribing() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        // The host can no longer replay from the phone's seq and answers with the current state instead.
        host.snapshotTurns += host.turn("t2", "go", "t2-m" to "done")
        host.reconnectMode = "snapshot"
        val subscribesBefore = host.receivedMethods().count { it == "subscribe" }

        attach()
        val back = awaitState("back on session 1") { st ->
            st.sessionUri == host.sessionUri && st.phase == ConnectionPhase.CONNECTED && text(st, "t2-m") == "done"
        }
        assertTrue("session 2 turns stay out", back.turns.none { it.id == "s2" })
        assertEquals("snapshot reused", subscribesBefore, host.receivedMethods().count { it == "subscribe" })
    }

    @Test
    fun liveActionHeldBeforeASnapshotReconnect_isNotAppliedTwice() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.reconnectMode = "snapshot"
        // Arrives before the answer, so the snapshot (fromSeq = the host's seq then) already holds it.
        host.emitBeforeReconnectAnswer = host.chatUri to turnStarted("ghost", "already in the snapshot")
        attach()
        awaitState("back on session 1") { it.sessionUri == host.sessionUri && it.phase == ConnectionPhase.CONNECTED }
        Thread.sleep(500)
        assertTrue("held action within the snapshot dropped", client.state.value.turns.none { it.id == "ghost" })
    }

    @Test
    fun sessionSwitchStress_actionsOfTheOtherSessionNeverLeakIn() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        host.emit(host.chatUri, turnStarted("x1", "one"))
        attach(sessionUri = second.sessionUri)
        host.emit(second.chatUri, turnStarted("y1", "two"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val pump = Thread {
            var i = 0
            while (running.get()) {
                host.emit(host.chatUri, delta("x1", "x1-m", "${i}"))
                host.emit(second.chatUri, delta("y1", "y1-m", "${i}"))
                i++
                Thread.sleep(1)
            }
        }.apply { isDaemon = true; start() }
        try {
            repeat(25) { round ->
                val target = if (round % 2 == 0) host.sessionUri else second.sessionUri
                attach(sessionUri = target)
                val foreign = if (target == host.sessionUri) setOf("y1", "s2") else setOf("x1", "t1")
                Thread.sleep(40)
                val st = client.state.value
                assertEquals("round $round shows the wrong session", target, st.sessionUri)
                val leaked = st.turns.filter { it.id in foreign }.map { it.id }
                assertTrue("round $round: other session's turns leaked in: $leaked", leaked.isEmpty())
            }
        } finally {
            running.set(false)
            pump.join(2_000)
        }
    }

    private fun toolPart(s: LiveSessionState, id: String) =
        s.turns.flatMap { it.parts }.filterIsInstance<ChatPart.ToolCall>().firstOrNull { it.id == id }

    private fun inputPart(s: LiveSessionState, id: String) =
        s.turns.flatMap { it.parts }.filterIsInstance<ChatPart.InputRequest>().firstOrNull { it.id == id }

    /** Drops the connection on the first client dispatch of [actionType]; the frame never reaches the host. */
    private fun loseNext(actionType: String) {
        var armed = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type"))?.jsonPrimitive?.contentOrNull
            if (armed && method == "dispatchAction" && type == actionType) {
                armed = false
                host.dropConnection()
                true
            } else false
        }
    }

    @Test
    fun toolApprovalLostInADrop_isAskedAgainAfterReconnect() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallStart"); put("turnId", "t2"); put("toolCallId", "c1"); put("toolName", "bash")
        })
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallReady"); put("turnId", "t2"); put("toolCallId", "c1"); put("confirmationTitle", "Run bash?")
        })
        awaitState("waiting for approval") { toolPart(it, "c1")?.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION }
        loseNext("chat/toolCallConfirmed")
        assertTrue(client.confirmToolCall("t2", "c1", approved = true))
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.beforeAnswer = null
        attach()
        awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        // The host never got the approval and still waits: either the phone resent it, or it asks again.
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            val resent = host.receivedActions("chat/toolCallConfirmed").size >= 2 // the first copy was lost
            val askingAgain = toolPart(client.state.value, "c1")?.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION
            if (resent || askingAgain) return
            Thread.sleep(50)
        }
        fail("approval lost: phone shows ${toolPart(client.state.value, "c1")?.status}, host never received it")
    }

    @Test
    fun autopilotObjectiveRefusedByTheHost_isNotAskedAgain_evenAfterARestart() {
        // The CLI host does not implement it and "degrades": not the standard -32601.
        host.rpcErrors["extensions/getAutopilotObjectiveState"] = -32603 to "relay host does not implement vendor method"
        var saved: Map<String, Long> = emptyMap()
        client.onAutopilotObjectiveUnsupportedChanged = { saved = it }
        attach()
        runBlocking {
            client.fetchBackgroundAndAutopilotStatus()
            client.fetchBackgroundAndAutopilotStatus()
        }
        assertEquals(1, host.receivedMethods().count { it == "extensions/getAutopilotObjectiveState" })
        val restarted = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        restarted.seedAutopilotObjectiveUnsupported(saved)
        assertTrue(restarted.autopilotObjectiveUnsupported(host.env.id))
    }

    @Test
    fun autopilotObjectiveSessionError_doesNotMarkTheHost() {
        // A host implementing the method answers "session not found" for an unloaded session: not a refusal.
        host.rpcErrors["extensions/getAutopilotObjectiveState"] = -32001 to "session not found"
        attach()
        runBlocking { client.fetchBackgroundAndAutopilotStatus() }
        assertFalse(client.autopilotObjectiveUnsupported(host.env.id))
    }

    @Test
    fun toolApproval_isNotSentToThePreviousChatWhileAnotherAttaches() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallStart"); put("turnId", "t2"); put("toolCallId", "c1"); put("toolName", "bash")
        })
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallReady"); put("turnId", "t2"); put("toolCallId", "c1"); put("confirmationTitle", "Run bash?")
        })
        awaitState("waiting for approval") { toolPart(it, "c1")?.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION }
        // An attach of another chat shows its cached snapshot before its subscription replaces this one.
        val subscribed = client.state.value.chatUri
        client._state.value = client._state.value.copy(chatUri = "ahp-chat:/another")
        assertFalse(client.confirmToolCall("t2", "c1", approved = true))
        Thread.sleep(300)
        assertTrue(host.receivedActions("chat/toolCallConfirmed").isEmpty())
        assertEquals(io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION, toolPart(client.state.value, "c1")?.status)
        client._state.value = client._state.value.copy(chatUri = subscribed)
        assertTrue(client.confirmToolCall("t2", "c1", approved = true))
    }

    @Test
    fun confirmedToolApproval_isNotResentAfterALaterReconnect() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallStart"); put("turnId", "t2"); put("toolCallId", "c1"); put("toolName", "bash")
        })
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallReady"); put("turnId", "t2"); put("toolCallId", "c1"); put("confirmationTitle", "Run bash?")
        })
        awaitState("waiting for approval") { toolPart(it, "c1")?.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION }
        assertTrue(client.confirmToolCall("t2", "c1", approved = true))
        val deadline = System.currentTimeMillis() + 3_000
        while (host.receivedActions("chat/toolCallConfirmed").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        Thread.sleep(300) // echo applied
        host.dropConnection()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        attach()
        awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        Thread.sleep(1_000)
        assertEquals("approval sent once", 1, host.receivedActions("chat/toolCallConfirmed").size)
    }

    @Test
    fun toolApprovalAppliedButEchoLost_snapshotReconnectDoesNotResend() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallStart"); put("turnId", "t2"); put("toolCallId", "c1"); put("toolName", "bash")
        })
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/toolCallReady"); put("turnId", "t2"); put("toolCallId", "c1"); put("confirmationTitle", "Run bash?")
        })
        awaitState("waiting for approval") { toolPart(it, "c1")?.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION }
        // The host applies the approval, but the socket dies before its echo gets out, and the relay forgets it.
        var armed = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type"))?.jsonPrimitive?.contentOrNull
            if (armed && method == "dispatchAction" && type == "chat/toolCallConfirmed") {
                armed = false
                host.dropConnection()
                host.forgetRelayConnections()
            }
            false
        }
        assertTrue(client.confirmToolCall("t2", "c1", approved = true))
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.beforeAnswer = null
        host.snapshotTurns += buildJsonObject {
            put("id", "t2"); put("state", "in_progress")
            putJsonObject("message") { put("text", "go") }
            put("responseParts", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("kind", "toolCall")
                    putJsonObject("toolCall") { put("toolCallId", "c1"); put("toolName", "bash"); put("status", "running") }
                })
            })
        }
        host.reconnectMode = "snapshot"
        attach()
        awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        Thread.sleep(1_000)
        assertEquals("approval not resent", 1, host.receivedActions("chat/toolCallConfirmed").size)
        assertNull("no false rejection banner", client.state.value.errorMessage)
    }

    @Test
    fun inputAnswerLostInADrop_isAskedAgainAfterReconnect() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/inputRequested"); put("turnId", "t2")
            putJsonObject("request") { put("id", "q1"); put("message", "Continue?") }
        })
        awaitState("question shown") { inputPart(it, "q1")?.request?.isPending == true }
        loseNext("chat/inputCompleted")
        assertTrue(client.completeInputRequest("q1", "accept"))
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.beforeAnswer = null
        attach()
        awaitState("reconnected") { it.phase == ConnectionPhase.CONNECTED }
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            val resent = host.receivedActions("chat/inputCompleted").size >= 2 // the first copy was lost
            val askingAgain = inputPart(client.state.value, "q1")?.request?.isPending == true
            if (resent || askingAgain) return
            Thread.sleep(50)
        }
        fail("answer lost: phone shows response=${inputPart(client.state.value, "q1")?.request?.response}, host never received it")
    }

    @Test
    fun queuedMessage_isShownPendingThenRunsAsItsOwnTurn() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "busy"))
        awaitState("turn running") { it.activeTurnId == "t2" }
        val result = client.sendUserMessage("after that")
        assertNull(runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 3_000) })
        val queued = host.receivedActions("chat/pendingMessageSet").single()
        val qid = queued["id"]!!.jsonPrimitive.content
        awaitState("pending shown once") { st -> st.pendingMessages.count { it.id == qid } == 1 }
        host.emit(host.chatUri, complete("t2"))
        host.emit(host.chatUri, buildJsonObject {
            put("type", "chat/turnStarted"); put("turnId", "t3"); put("queuedMessageId", qid)
            putJsonObject("message") { put("text", "after that") }
        })
        host.emit(host.chatUri, part("t3", "t3-m", "ok"))
        val s = awaitState("queued message running") { text(it, "t3-m") == "ok" }
        assertTrue("pending cleared: ${s.pendingMessages}", s.pendingMessages.isEmpty())
        assertEquals("after that", s.turns.single { it.id == "t3" }.userText)
        assertTrue("no ghost turn for the queued id", s.turns.none { it.id == qid })
        assertEquals("t3", s.activeTurnId)
    }

    @Test
    fun steeringMessage_replacesPreviousAndClearsWhenConsumed() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "busy"))
        awaitState("turn running") { it.activeTurnId == "t2" }
        val first = client.sendUserMessage("focus on A", sendAsSteering = true)
        assertNull(runBlocking { client.awaitUserMessageAck(first.pendingAck, timeoutMs = 3_000) })
        val second = client.sendUserMessage("no, focus on B", sendAsSteering = true)
        assertNull(runBlocking { client.awaitUserMessageAck(second.pendingAck, timeoutMs = 3_000) })
        val ids = host.receivedActions("chat/pendingMessageSet").map { it["id"]!!.jsonPrimitive.content }
        val s1 = awaitState("one steering entry") { st -> st.pendingMessages.count { it.kind == "steering" } == 1 }
        assertEquals("latest steering kept", ids.last(), s1.pendingMessages.single { it.kind == "steering" }.id)
        host.emit(host.chatUri, buildJsonObject { put("type", "chat/pendingMessageRemoved"); put("id", ids.last()); put("kind", "steering") })
        awaitState("steering consumed") { it.pendingMessages.isEmpty() }
    }

    @Test
    fun withdrawRefusedAsHandedOff_marksSteeringHandedOffWithoutError() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "busy"))
        awaitState("turn running") { it.activeTurnId == "t2" }
        val sent = client.sendUserMessage("one more thing", sendAsSteering = true)
        assertNull(runBlocking { client.awaitUserMessageAck(sent.pendingAck, timeoutMs = 3_000) })
        val id = host.receivedActions("chat/pendingMessageSet").single()["id"]!!.jsonPrimitive.content
        val handedOff = mutableListOf<String>()
        client.onPendingMessageHandedOff = { handedOff += it }
        host.rejectActionTypes += "chat/pendingMessageRemoved"
        host.rejectionReason = "the pending message was already handed to the runtime and cannot be changed or removed"
        assertTrue(client.cancelPendingMessage(id, kind = "steering"))
        val s = awaitState("marked handed off") { st -> st.pendingMessages.any { it.id == id && it.handedOff } }
        assertNull("no raw host error: ${s.errorMessage}", s.errorMessage)
        assertEquals(listOf(id), handedOff)
    }

    @Test
    fun changesetUpdatesRightAfterSubscribeReply_areNotLost() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.afterAnswer = { method, params ->
            val ch = params["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (method == "subscribe" && ch.startsWith("ahp-changeset:")) {
                // The host finishes computing right after the "computing" snapshot, in one batch.
                host.emitBatch(ch, listOf(
                    buildJsonObject {
                        put("type", "changeset/contentChanged")
                        put("files", kotlinx.serialization.json.buildJsonArray {
                            add(buildJsonObject { put("id", "f1"); put("path", "src/a.txt") })
                        })
                    },
                    buildJsonObject { put("type", "changeset/statusChanged"); put("status", "ready") }
                ))
            }
        }
        runBlocking { withTimeout(10_000) { client.openChangeset() } }
        val s = awaitState("changeset ready with its file") { st ->
            st.changesetViewer.status == "ready" && st.changesetViewer.files.any { it.id == "f1" }
        }
        assertTrue("not stuck computing", !s.changesetViewer.isLoading)
    }

    @Test
    fun loadOlderTurns_insertsPageInOrderAndAppliesFollowingActions() {
        val session = host.sessions[host.sessionUri]!!
        session.olderTurns += host.turn("t-2", "oldest", "o2" to "a")
        session.olderTurns += host.turn("t-1", "older", "o1" to "b", state = "in_progress")
        attach()
        val before = awaitState("snapshot with cursor") { it.phase == ConnectionPhase.CONNECTED && it.turnsNextCursor != null }
        assertEquals(listOf("t1"), before.turns.map { it.id })
        runBlocking { withTimeout(10_000) { client.loadOlderTurns() } }
        val s = awaitState("older page merged") { st -> st.turns.size == 3 }
        assertEquals(listOf("t-2", "t-1", "t1"), s.turns.map { it.id })
        assertEquals("action after turnsLoaded hit the loaded turn", "cancelled", s.turns.first { it.id == "t-2" }.state)
        assertNull("no more pages", s.turnsNextCursor)
        assertTrue(!s.isLoadingOlderTurns)
    }

    @Test
    fun sessionConfigChange_isSentAsConfigObject_andRolledBackWhenRejected() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        assertTrue(client.updateSessionConfig("approvalMode", "allow-all"))
        val deadline = System.currentTimeMillis() + 3_000
        while (host.receivedActions("session/configChanged").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val sent = host.receivedActions("session/configChanged").single()
        assertEquals("allow-all", (sent["config"] as JsonObject)["approvalMode"]!!.jsonPrimitive.content)
        awaitState("applied") { it.approvalMode == "allow-all" }

        host.rejectActionTypes += "session/configChanged"
        val original = client.state.value.sessionMode
        assertTrue(client.updateSessionConfig("mode", "plan"))
        awaitState("rejected change rolled back") { it.sessionMode == original && it.approvalMode == "allow-all" }
        // Two changes in flight, both rejected: the UI must end on the original value, not the first rejected one.
        assertTrue(client.updateSessionConfig("mode", "plan"))
        assertTrue(client.updateSessionConfig("mode", "autopilot"))
        Thread.sleep(500)
        awaitState("both rolled back") { it.sessionMode == original }
    }

    private fun dropWhileStreamingThenCatchUp(mode: String): LiveSessionState {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("first part") { text(it, "t2-m") == "a" }
        host.dropConnection()
        host.forgetRelayConnections()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))
        // The host's current truth, used by snapshot-style answers.
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        host.snapshotTurns += host.turn("t2", "go", "t2-m" to "ab")
        host.reconnectMode = mode
        attach()
        val s = awaitState("caught up ($mode)") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive }
        }
        host.emit(host.chatUri, turnStarted("t3", "more"))
        host.emit(host.chatUri, part("t3", "t3-m", "z"))
        awaitState("live after $mode") { text(it, "t3-m") == "z" }
        return s
    }

    @Test
    fun reconnectReportingChatMissing_resubscribesWithoutDuplicates() {
        val s = dropWhileStreamingThenCatchUp("missingChat")
        assertEquals("ab", text(s, "t2-m"))
        assertEquals(listOf("t1", "t2"), s.turns.map { it.id })
    }

    @Test
    fun reconnectAnsweringWithSnapshots_appliesHostTruth() {
        val s = dropWhileStreamingThenCatchUp("snapshot")
        assertEquals("ab", text(s, "t2-m"))
        assertEquals(listOf("t1", "t2"), s.turns.map { it.id })
    }

    @Test
    fun screenOffSuspend_resumeReplaysWhatStreamedMeanwhile() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming") { text(it, "t2-m") == "a" }
        client.suspendForScreenOff()
        awaitState("suspended") { it.phase == ConnectionPhase.DISCONNECTED }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, delta("t2", "t2-m", "c"))
        host.emit(host.chatUri, complete("t2"))
        attach()
        val s = awaitState("resumed") { st -> st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive } }
        assertEquals("abc", text(s, "t2-m"))
    }

    @Test
    fun createSession_attachFailure_reportsCreatedSessionAndRecovers() {
        routeTo = host
        runBlocking { withTimeout(20_000) { client.ensureConnectedForTest() } }
        var failOnce = true
        host.beforeAnswer = { method, params ->
            val ch = params["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (failOnce && method == "subscribe" && ch.startsWith("ahp-session:/") && ch != host.sessionUri) {
                failOnce = false
                host.dropConnection()
                true
            } else false
        }
        val error = runCatching {
            runBlocking { withTimeout(30_000) { client.createAndAttachSession("gh-token", host.env) } }
        }.exceptionOrNull()
        val created = error as? io.github.rinceyuan.pilot.network.SessionCreatedAttachFailedException
            ?: fail("expected SessionCreatedAttachFailedException, got $error") as Nothing
        assertTrue("host has the session", created.sessionUri in host.sessions.keys)
        attach(sessionUri = created.sessionUri)
        awaitState("attached to created session") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == created.sessionUri }
    }

    @Test
    fun connectionLostRightAfterSend_messageThatReachedHostIsNotReportedAsFailed() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.withholdAcks = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type"))?.jsonPrimitive?.contentOrNull
            // The host takes the message, then the phone's network dies before the ack and echo arrive.
            if (method == "dispatchAction" && type == "chat/turnStarted") host.dropConnection()
            false
        }
        val result = client.sendUserMessage("run it")
        val ackResult = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.coroutineScope {
                val ack = async { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000) }
                awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
                host.beforeAnswer = null
                host.withholdAcks = false
                withTimeout(25_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") }
                ack.await()
            }
        }
        val turnId = host.receivedActions("chat/turnStarted").single()["turnId"]!!.jsonPrimitive.content
        val s = awaitState("echo applied after resume") { st -> st.turns.any { it.id == turnId } }
        println("ack after drop: $ackResult; turns=${s.turns.map { it.id }}; error=${s.errorMessage}")
        assertEquals("message is on the host exactly once", 1, s.turns.count { it.id == turnId })
        assertNull("the host has the message, so the composer must not be restored for a resend: $ackResult", ackResult)
    }

    @Test
    fun connectionLostBeforeHostGotMessage_isRolledBackAfterReconnect() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.withholdAcks = true
        host.beforeAnswer = { method, params ->
            val type = ((params["action"] as? JsonObject)?.get("type"))?.jsonPrimitive?.contentOrNull
            if (method == "dispatchAction" && type == "chat/turnStarted") {
                host.dropConnection()
                true // lost on the way: the host never sees it
            } else false
        }
        val result = client.sendUserMessage("run it")
        val started = System.currentTimeMillis()
        val ackResult = runBlocking {
            kotlinx.coroutines.coroutineScope {
                val ack = async { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000) }
                awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
                host.beforeAnswer = null
                host.withholdAcks = false
                withTimeout(25_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") }
                ack.await()
            }
        }
        val elapsed = System.currentTimeMillis() - started
        println("lost-before-host: $ackResult after ${elapsed}ms")
        assertTrue("composer restored with an honest reason: $ackResult", ackResult.orEmpty().contains("未能确认"))
        assertTrue("decided soon after reconnecting (${elapsed}ms)", elapsed < 10_000)
        assertTrue(client.state.value.turns.none { it.userText == "run it" })
    }

    @Test
    fun relayRefusesSend_rollsBackAtOnceAsRejected() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.rejectSends = true
        val result = client.sendUserMessage("run it")
        val started = System.currentTimeMillis()
        val ackResult = runBlocking { client.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000) }
        assertTrue("got $ackResult", ackResult.orEmpty().contains("group send denied"))
        assertTrue("no waiting for a reconnect", System.currentTimeMillis() - started < 2_000)
        assertTrue(client.state.value.turns.none { it.userText == "run it" })
    }

    @Test
    fun quickSessionSwitch_lateSnapshotOfAbandonedSessionIsIgnored() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.snapshotTurns += host.turn("t9", "late", "t9-m" to "stale")
        // Session 1's chat snapshot is slow; the user leaves before it arrives.
        host.answerDelay = { method, params ->
            if (method == "subscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == host.chatUri) 1_500L else null
        }
        runBlocking {
            val first = launch { runCatching { client.attachToSession("gh-token", host.env, host.sessionUri, "S1", forceReconnect = false, reloadFullHistory = true) } }
            Thread.sleep(300)
            first.cancel()
            first.join()
            host.answerDelay = null
            withTimeout(20_000) { client.attachToSession("gh-token", host.env, second.sessionUri, "S2") }
        }
        awaitState("on session 2") { it.sessionUri == second.sessionUri && text(it, "s2-m") == "second" }
        Thread.sleep(2_000)
        val s = client.state.value
        assertEquals(second.sessionUri, s.sessionUri)
        assertTrue("late session-1 snapshot leaked: ${s.turns.map { it.id }}", s.turns.none { it.id == "t1" || it.id == "t9" })
        host.emit(second.chatUri, turnStarted("s3", "new"))
        awaitState("session 2 still live") { st -> st.turns.any { it.id == "s3" } }
    }

    @Test
    fun restoredParkedSocket_isNotDroppedWhileTheHostIsSlowToAnswer() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        attach()
        attach(sessionUri = second.sessionUri)
        attach(hostB)
        // Back on A's first session: the host takes 5 s to wake it and answers nothing meanwhile.
        host.beforeAnswer = { method, _ ->
            if (method == "reconnect" || method == "ping") Thread.sleep(5_000)
            false
        }
        attach(host)
        awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri }
        assertEquals("parked socket kept", 1, host.connectCount.get())
    }

    @Test
    fun returningToARecentlyHeardParkedHost_doesNotWaitForAPing() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        // Pings go unanswered: the return must not depend on one (it cost ~0.5 s per switch on device).
        host.beforeAnswer = { method, _ -> method == "ping" }
        val startedAt = System.currentTimeMillis()
        attach(host)
        awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri }
        assertTrue("took ${System.currentTimeMillis() - startedAt} ms", System.currentTimeMillis() - startedAt < 3_000)
        assertEquals("parked socket reused", 1, host.connectCount.get())
    }

    @Test
    fun restoredParkedSocketThatDiedSilently_failsOverToAFreshConnection() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        // The parked socket still looks open, but nothing sent on it arrives any more (not even at the relay).
        host.blackholeCurrentSocket()
        attach(host)
        val s = awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("fresh connection", 2, host.connectCount.get())
    }

    @Test
    fun replayTheHostDropped_isNotTriedAgainForAsLargeABacklog() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        client.replayDropMinBacklog = 4 // the fake host's backlogs are a few seqs, real ones thousands
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        fun busyOnSecond(tag: String) {
            attach(sessionUri = second.sessionUri)
            awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == second.sessionUri }
            // Session 2 runs on while session 1 waits: the host's seq moves far past session 1's cached one.
            repeat(8) { i -> host.emit(second.chatUri, turnStarted("$tag$i", "busy $i")) }
            awaitState("busy $tag") { st -> st.turns.any { it.id == "${tag}7" } }
        }
        busyOnSecond("x")
        var dropReplay = true
        host.beforeAnswer = { method, _ ->
            if (method == "reconnect" && dropReplay) {
                host.relayClose()
                true
            } else false
        }
        attach()
        awaitState("back on 1 after the drop") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertNotNull("drop remembered", client.replayDropBacklog(host.sessionUri))

        dropReplay = false
        // As after a restart or 20 minutes: only the remembered backlog may keep the replay off.
        client.hotReplayFailedAtMs.clear()
        busyOnSecond("y")
        val reconnects = host.receivedMethods().count { it == "reconnect" }
        attach()
        val s = awaitState("back on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("no replay of a backlog that large", reconnects, host.receivedMethods().count { it == "reconnect" })
    }

    @Test
    fun lightweightChatOnMobileData_marksTheGapInsteadOfDownloadingTheHistory() {
        host.historyEvents = { historyOk() }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        attach(sessionUri = second.sessionUri)
        awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == second.sessionUri }
        // Session 1 turned heavy while away and its replay is off: the return attaches live-only from the cloud.
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        client.hotReplayFailedAtMs[host.sessionUri] = System.currentTimeMillis()
        client.isMeteredNetwork = { true }
        attach()
        val s = awaitState("back on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("the gap follows the last cached turn", "t1", s.unsyncedAfterTurnId)
        Thread.sleep(500)
        assertEquals("nothing downloaded on mobile data", 0, host.historyRequests.get())

        client.retryCloudHistoryBackfill("gh-token", null)
        awaitState("download done") { !it.isLoadingOlderTurns }
        assertEquals("a tap downloads it", 1, host.historyRequests.get())
    }

    @Test
    fun lightweightChatOnMobileData_downloadsWhenTheUserAllowedIt() {
        host.historyEvents = { historyOk() }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        attach(sessionUri = second.sessionUri)
        awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == second.sessionUri }
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        client.hotReplayFailedAtMs[host.sessionUri] = System.currentTimeMillis()
        client.isMeteredNetwork = { true }
        client.autoDownloadHistoryOnMetered = true
        attach()
        val s = awaitState("back on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        // The cloud has no record of it (empty history): the cached turns stay, and the gap is not offered as a tap.
        assertEquals("hi there", text(s, "t1-m"))
        assertTrue("no gap left to tap", s.unsyncedAfterTurnId == null || s.isOversizedWithoutHistory)
        assertEquals("downloaded as on Wi-Fi", 1, host.historyRequests.get())
    }

    @Test
    fun lightweightChatWhoseCloudHistoryAddedNothing_waitsForATapNextTime() {
        host.historyEvents = { historyOk() }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        val first = awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        attach(sessionUri = second.sessionUri)
        awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == second.sessionUri }
        // Its last download held only the turn the cache shows (the cloud export lags the host).
        client.noteCloudHistoryDownloaded(host.chatUri, host.sessionUri, first.turns)
        assertTrue("remembered", client.cloudHistoryStale(host.chatUri))
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        client.hotReplayFailedAtMs[host.sessionUri] = System.currentTimeMillis()
        attach()
        val s = awaitState("back on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("the gap follows the last cached turn", "t1", s.unsyncedAfterTurnId)
        Thread.sleep(500)
        assertEquals("not downloaded on Wi-Fi", 0, host.historyRequests.get())
        assertEquals("the gap card says the cloud copy lags", host.chatUri, s.cloudHistoryLag?.chatUri)

        // A download that brings a turn the screen lacks makes the chat download as usual again.
        client.noteCloudHistoryDownloaded(host.chatUri, host.sessionUri, s.turns + first.turns.first().copy(id = "t0"))
        assertFalse(client.cloudHistoryStale(host.chatUri))
        assertNull(client.state.value.cloudHistoryLag)
    }

    @Test
    fun bigReplayOnMobileData_opensLightWithAGapInsteadOfReplaying() {
        host.historyEvents = { historyOk() }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        attach(sessionUri = second.sessionUri)
        awaitState("on 2") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == second.sessionUri }
        assertTrue("a replay's size is recorded", client.lastReplayChars >= 0L)
        client.bigReplays[host.sessionUri] = 3L * 1024 * 1024 to System.currentTimeMillis()
        client.isMeteredNetwork = { true }
        val reconnects = host.receivedMethods().count { it == "reconnect" }
        attach()
        val s = awaitState("back on 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("the gap follows the cached turns", "t1", s.unsyncedAfterTurnId)
        assertEquals("nothing downloaded", 0, host.historyRequests.get())
        assertEquals("one reconnect from the host's current seq, no replay from the cached one", reconnects + 1, host.receivedMethods().count { it == "reconnect" })
        assertFalse("not lightweight for good", host.chatUri in client.proactiveBypassChatUris)
    }

    @Test
    fun processRestart_resumesWithTheSavedClientIdInsteadOfAFullHandshake() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        client.cacheCurrentSessionSnapshot()
        val snapshot = client.getCachedSessionSnapshot(host.sessionUri)!!
        client.hostProfiles[host.env.id] = AhpSessionClient.HostProfile(
            listOf(io.github.rinceyuan.pilot.data.ModelOption(id = "m1", name = "Model 1")), "C:\\work"
        )
        val saved = client.exportReconnectState()
        // The process dies: its sockets go, only what was saved survives.
        client.closeAllParkedConnections("process death")
        client.closeSocketInternal()
        host.emit(host.chatUri, turnStarted("t2", "while away"))
        host.emit(host.chatUri, part("t2", "t2-m", "done"))

        client = AhpSessionClient(http, CmcApiClient(http))
        client.importReconnectState(saved)
        synchronized(client.sessionSnapshotCacheLock) { client.sessionSnapshotCache[host.sessionUri] = snapshot }
        attach()
        val s = awaitState("resumed") { st -> st.phase == ConnectionPhase.CONNECTED && text(st, "t2-m") == "done" }
        assertEquals("hi there", text(s, "t1-m"))
        assertEquals("no second initialize", 1, host.receivedMethods().count { it == "initialize" })
        assertEquals(listOf("m1"), s.availableModels.map { it.id })
    }

    @Test
    fun hostLeftEarlier_resumesWithItsClientIdInsteadOfAFullHandshake() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        // A's parked socket is gone (screen-off sleep, network change); B is still the live socket.
        client.closeAllParkedConnections("screen off")
        host.emit(host.chatUri, turnStarted("t2", "while away"))
        host.emit(host.chatUri, part("t2", "t2-m", "done"))

        attach(host)
        val s = awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && text(st, "t2-m") == "done" }
        assertTrue(s.turns.none { it.id == "b1" })
        assertEquals("no second initialize on A", 1, host.receivedMethods().count { it == "initialize" })
        assertTrue("B kept for a quick switch back", client.hasParkedConnection(hostB.env.id))
        host.emit(host.chatUri, turnStarted("t3", "live"))
        awaitState("live on A") { st -> st.turns.any { it.id == "t3" } }
    }

    @Test
    fun screenOffSleep_unlockReusesTheParkedSocket() {
        attach()
        client.suspendForScreenOff()
        assertTrue("parked through sleep", client.hasParkedConnection(host.env.id))
        attach()
        awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("no new connection", 1, host.connectCount.get())
        assertEquals(0, host.resumeCount.get())
    }

    @Test
    fun screenOffSleep_unlockWithinAMinuteResumesTheAwpsSession() {
        client.maxParkedConnections = 0
        attach()
        client.suspendForScreenOff()
        attach(forceReconnect = true)
        awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("AWPS session resumed", 1, host.resumeCount.get())
        assertEquals(1, host.connectCount.get())
    }

    @Test
    fun screenOffSleep_unlockAfterTheAwpsWindowSkipsTheResume() {
        attach()
        client.suspendForScreenOff()
        client.awpsSessionLostAtMs = System.currentTimeMillis() - AhpSessionClient.AWPS_RESUME_WINDOW_MS - 1_000L
        attach(forceReconnect = true)
        awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("expired session not tried", 0, host.resumeCount.get())
    }

    @Test
    fun networkSwitchProbe_keepsALiveSocketAndReportsADeadOne() {
        attach()
        assertTrue("live socket", runBlocking { client.currentSocketStillCarriesTraffic(timeoutMs = 3_000) })
        assertEquals("not reconnected", 1, host.connectCount.get())
        host.blackholeCurrentSocket()
        val startedAt = System.currentTimeMillis()
        assertFalse("dead socket", runBlocking { client.currentSocketStillCarriesTraffic(timeoutMs = 1_000) })
        assertTrue("bounded wait", System.currentTimeMillis() - startedAt < 2_500)
    }

    @Test
    fun socketDroppedForResume_startsTheAwpsWindow() {
        attach()
        // A socket found dead on a send-ack timeout is dropped keeping its AWPS session for a resume.
        client.closeSocketInternal(preserveAwpsResume = true)
        assertTrue("resume window started", client.awpsSessionLostAtMs > 0L)
        client.awpsSessionLostAtMs -= AhpSessionClient.AWPS_RESUME_WINDOW_MS + 1_000L
        attach(forceReconnect = true)
        awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("expired session not tried", 0, host.resumeCount.get())
    }

    @Test
    fun prewarmOfAHostLeftEarlier_usesItsClientIdInsteadOfInitialize() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        client.closeAllParkedConnections("screen off")
        runBlocking { client.prewarmHostConnection("gh-token", host.env.also { routeTo = host }, parkSubscribedSession = true) }
        assertTrue("A warm", client.isConnectedToHost(host.env.id))
        assertEquals("no second initialize on A", 1, host.receivedMethods().count { it == "initialize" })
        assertTrue("B parked", client.hasParkedConnection(hostB.env.id))
        // The warm socket serves the next open of A as a hot switch.
        host.emit(host.chatUri, turnStarted("t2", "meanwhile"))
        attach(host)
        awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" } }
        assertEquals(1, host.receivedMethods().count { it == "initialize" })
        val sent = client.sendUserMessage("next", sendAsSteering = false)
        assertNull(runBlocking { client.awaitUserMessageAck(sent.pendingAck, timeoutMs = 5_000) })
    }

    @Test
    fun attachWhileAPrewarmOfItsHostFetchesItsTicket_usesThePrewarmedSocket() {
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        // Back on the session list: the chat is cached, so its next open may resume.
        client.cacheCurrentSessionSnapshot()
        host.dropConnection()
        host.forgetRelayConnections()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.restDelayMs = 1_000
        val prewarm = Thread {
            runBlocking { client.prewarmHostConnection("gh-token", host.env.also { routeTo = host }, parkSubscribedSession = true) }
        }.apply { start() }
        Thread.sleep(300)
        host.restDelayMs = 0
        // The prewarm is still waiting for its relay ticket (no socket yet) when the session is opened.
        val tickets = host.connectCount.get()
        attach()
        prewarm.join(10_000)
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("only the prewarm's ticket", tickets, host.connectCount.get())
    }

    @Test
    fun screenOffKeepAlive_renewsTheHostsMemoryOfTheClientAndClosesTheSocket() {
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        client.suspendForScreenOff()
        client.closeAllParkedConnections("test")
        // Asleep for 15 min: the host would forget the client in a few more.
        client.hostAliveAtMs[host.env.id] = System.currentTimeMillis() - 15 * 60_000L
        client.reconnectTickets[host.env.id]?.let { t ->
            client.reconnectTickets[host.env.id] = AhpSessionClient.ReconnectTicket(t.clientId, t.atMs - 15 * 60_000L)
        }
        assertTrue((client.hostClientSilentMs(host.env.id) ?: 0L) >= 15 * 60_000L)
        // Its host session list is not fresh any more after the sleep.
        client.hostActiveSessionsReadAtMs.clear()
        val initializes = host.receivedMethods().count { it == "initialize" }
        val shownListSessions = host.receivedMethods().count { it == "listSessions" }
        val shown = client.state.value

        assertTrue("renewed", runBlocking { client.refreshHostClient("gh-token", host.env.also { routeTo = host }) { true } })
        // The chat on screen keeps its client id and its host's session list; nothing asks the host for sessions.
        assertEquals(shown.localClientId, client.state.value.localClientId)
        assertEquals(shown.hostActiveSessionUris, client.state.value.hostActiveSessionUris)
        Thread.sleep(300)
        assertEquals("no listSessions on a socket closed at once", 0, host.receivedMethods().count { it == "listSessions" } - shownListSessions)
        assertFalse("socket closed again", client.isConnectedToHost(host.env.id))
        assertTrue("idle again from now", (client.hostClientSilentMs(host.env.id) ?: Long.MAX_VALUE) < 60_000L)
        assertEquals("a resume, not a new client", initializes, host.receivedMethods().count { it == "initialize" })
    }

    @Test
    fun slowReconnect_explainsThatTheHostMayBeWakingTheSession() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.beforeAnswer = { method, _ ->
            if (method == "reconnect") Thread.sleep(4_500)
            false
        }
        val attachThread = Thread { attach() }.apply { start() }
        val waiting = awaitState("hint shown") { st ->
            st.phase == ConnectionPhase.CONNECTING && st.connectionProgress.steps.any { it.detail.contains("唤醒休眠") }
        }
        assertEquals(host.sessionUri, waiting.sessionUri)
        attachThread.join(15_000)
        awaitState("connected") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri }
    }

    @Test
    fun prewarmFromTheSessionList_parksTheChatLeftSubscribed() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        attach()
        runBlocking { client.prewarmHostConnection("gh-token", hostB.env.also { routeTo = hostB }, parkSubscribedSession = true) }
        assertTrue("B warm", client.isConnectedToHost(hostB.env.id))
        assertTrue("A parked", client.hasParkedConnection(host.env.id))
    }

    @Test
    fun parkedSocketDiesWhileAway_returnConnectsAfresh() {
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        hostB.snapshotTurns += hostB.turn("b1", "on b", "b1-m" to "from b")
        attach()
        attach(hostB)
        awaitState("on B") { it.phase == ConnectionPhase.CONNECTED && text(it, "b1-m") == "from b" }
        host.dropConnection()
        host.forgetRelayConnections()
        Thread.sleep(300)
        // The host keeps working while the phone is away (every change is an action, also in its snapshot).
        host.emit(host.chatUri, turnStarted("t2", "later"))
        host.emit(host.chatUri, part("t2", "t2-m", "done while away"))
        host.emit(host.chatUri, complete("t2"))
        host.snapshotTurns += host.turn("t2", "later", "t2-m" to "done while away")
        attach(host)
        val s = awaitState("back on A") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && text(st, "t2-m") != null }
        assertEquals("done while away", text(s, "t2-m"))
        assertTrue(s.turns.none { it.id == "b1" })
    }

    @Test
    fun hostRestart_reconnectDoesNotTrustStaleSequenceNumbers() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming") { text(it, "t2-m") == "a" }
        host.restart()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        // The restarted host finishes the turn (its counter starts again at 1).
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        host.snapshotTurns += host.turn("t2", "go", "t2-m" to "ab")
        attach()
        val s = awaitState("caught up after host restart") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("ab", text(s, "t2-m"))
        host.emit(host.chatUri, turnStarted("t3", "next"))
        host.emit(host.chatUri, part("t3", "t3-m", "z"))
        awaitState("live after restart") { text(it, "t3-m") == "z" }
    }

    @Test
    fun hostRestart_laterDropDoesNotResumeFromTheOldProcessSeq() {
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming") { text(it, "t2-m") == "a" }
        client.suspendForScreenOff() // caches the session with the old process's seq (~102)
        host.restart()
        host.emit(host.chatUri, complete("t2"))
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        host.snapshotTurns += host.turn("t2", "go", "t2-m" to "a")
        attach()
        awaitState("recovered after restart") { st -> st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t2" && !it.isActive } }
        // The new process is still below the old seq when the network drops, and passes it while the phone is
        // offline: resuming from the old cached seq would skip everything in between.
        host.emit(host.chatUri, turnStarted("t3", "long"))
        host.emit(host.chatUri, part("t3", "t3-m", "0"))
        val expected = StringBuilder("0")
        repeat(10) { i -> host.emit(host.chatUri, delta("t3", "t3-m", "-$i")); expected.append("-$i") }
        awaitState("streamed") { text(it, "t3-m") == expected.toString() }
        host.dropConnection()
        host.forgetRelayConnections()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        repeat(120) { i -> host.emit(host.chatUri, delta("t3", "t3-m", "+$i")); expected.append("+$i") }
        host.emit(host.chatUri, complete("t3"))
        attach()
        val s = awaitState("caught up") { st -> st.phase == ConnectionPhase.CONNECTED && st.turns.any { it.id == "t3" && !it.isActive } }
        assertEquals(expected.toString(), text(s, "t3-m"))
    }

    @Test
    fun hostRestart_switchingBackToCachedSessionReloadsIt() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("streaming") { text(it, "t2-m") == "a" }
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.restart()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, complete("t2"))
        host.snapshotTurns.clear()
        host.snapshotTurns += host.turn("t1", "hello", "t1-m" to "hi there")
        host.snapshotTurns += host.turn("t2", "go", "t2-m" to "ab")
        attach()
        val s = awaitState("session 1 after host restart") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" && !it.isActive }
        }
        assertEquals("ab", text(s, "t2-m"))
    }

    @Test
    fun hostRestartWhoseReplayCarriesNoSeq_isNoticedAtConnectAndTheChatReloads() {
        host.reconnectOmitsServerSeq = true
        host.forgetClientsOnRestart = true
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.restart()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        // The new process ran a turn (kept on disk, in the snapshot); its seqs start again from 1.
        host.emit(host.chatUri, turnStarted("t2", "after restart"))
        host.emit(host.chatUri, complete("t2"))
        host.snapshotTurns += host.turn("t2", "after restart", "t2-m" to "new")
        attach()
        awaitState("session 1 reloaded") { st ->
            st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" }
        }
    }

    private fun historyOk() = okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("{\"events\":[]}")

    @Test
    fun liveOnlyChat_retriesAFailedCloudHistoryDownloadAndOffersAManualRetry() {
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        var failing = true
        host.historyEvents = { if (failing) okhttp3.mockwebserver.MockResponse().setResponseCode(500).setBody("boom") else historyOk() }
        attach()
        val failed = awaitState("history given up", timeoutMs = 20_000) { it.historyBackfillMissing && !it.isLoadingOlderTurns }
        assertEquals(ConnectionPhase.CONNECTED, failed.phase)
        assertEquals("first try plus two retries", 3, host.historyRequests.get())

        failing = false
        client.retryCloudHistoryBackfill("gh-token", null)
        awaitState("manual retry done") { !it.historyBackfillMissing && !it.isLoadingOlderTurns }
        assertEquals(4, host.historyRequests.get())
    }

    @Test
    fun heavyChatLoadedFromHostSnapshot_switchingBackSkipsTheCloudHistory() {
        host.historyEvents = { historyOk() }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("full host snapshot") { it.phase == ConnectionPhase.CONNECTED && it.turns.isNotEmpty() }
        // Later measured as heavy (e.g. a slow subscribe), so returning to it would normally backfill from the cloud.
        client.seedOversizedChatUris(listOf(host.chatUri))

        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        attach()
        awaitState("back on session 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        Thread.sleep(1_500)
        assertEquals("the host transcript was already complete", 0, host.historyRequests.get())
    }

    @Test
    fun liveOnlyChat_emptyCloudHistoryIsNotRequestedAgainOnReturn() {
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        host.historyEvents = { historyOk().setHeadersDelay(2_000, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        awaitState("empty history settled", timeoutMs = 10_000) { it.phase == ConnectionPhase.CONNECTED && !it.isLoadingOlderTurns }
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "live"))
        host.emit(host.chatUri, complete("t2"))
        awaitState("live turn") { text(it, "t2-m") == "live" }

        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        attach()
        awaitState("back on session 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        Thread.sleep(3_000)
        assertEquals("an empty cloud history is final", 1, host.historyRequests.get())
    }

    @Test
    fun fastReconnect_heavyChatMissing_keepsTheAuthenticatedSocketForTheLightweightAttach() {
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        host.dropConnection()
        host.forgetRelayConnections()
        awaitState("drop noticed") { it.phase == ConnectionPhase.ERROR || it.phase == ConnectionPhase.DISCONNECTED }
        client.seedOversizedChatUris(listOf(host.chatUri))
        host.historyEvents = { historyOk() }
        // The host can no longer replay the chat from the old seq; from the session snapshot's seq it can.
        host.reconnectMode = "missingChat"
        host.afterAnswer = { method, _ -> if (method == "reconnect") host.reconnectMode = "replay" }
        val initializes = host.receivedMethods().count { it == "initialize" }
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri && text(it, "t1-m") == "hi there" }
        assertTrue("fast reconnect tried", "reconnect" in host.receivedMethods())
        assertEquals("no second handshake", initializes, host.receivedMethods().count { it == "initialize" })
    }

    @Test
    fun attachLeftDuringItsReplay_theSocketWhoseAuthTheReconnectDroppedIsNotReused() {
        host.reconnectDropsAuth = true
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        // Back to session 1: its replay's reconnect reaches the host, but the chat is left before the answer.
        host.answerDelay = { method, _ -> if (method == "reconnect") 1_500L else null }
        val reconnects = host.receivedMethods().count { it == "reconnect" }
        runBlocking {
            val left = launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") }
            }
            withTimeout(5_000) { while (host.receivedMethods().count { it == "reconnect" } == reconnects) kotlinx.coroutines.delay(20) }
            left.cancel()
            left.join()
        }
        host.answerDelay = null
        host.emit(host.chatUri, turnStarted("t2", "meanwhile"))
        attach()
        awaitState("session 1 caught up") { st -> st.phase == ConnectionPhase.CONNECTED && st.sessionUri == host.sessionUri && st.turns.any { it.id == "t2" } }
        assertEquals("no reconnect on the unauthenticated socket", 0, host.missingAnswers.get())
    }

    @Test
    fun hotReplayGivingUp_showsTheSubscribeStepsThatFollow() {
        val second = host.addSession("a-2").also { it.turns += host.turn("s2", "other", "s2-m" to "second") }
        attach()
        attach(sessionUri = second.sessionUri)
        awaitState("on session 2") { it.phase == ConnectionPhase.CONNECTED && text(it, "s2-m") == "second" }
        host.reconnectMode = "missingChat"
        // What the card lists when the subscribe after the failed replay reaches the host (the attach is too quick to sample).
        var stepsAtSubscribe: List<String>? = null
        host.beforeAnswer = { method, params ->
            if (method == "subscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == host.sessionUri && stepsAtSubscribe == null) {
                stepsAtSubscribe = client.state.value.connectionProgress.steps.map { it.label }
            }
            false
        }
        attach()
        awaitState("back on session 1") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertTrue("steps at subscribe: $stepsAtSubscribe", stepsAtSubscribe?.contains("订阅会话状态") == true)
    }

    @Test
    fun screenOffAfterAnUnansweredReconnect_doesNotResumeThatConnection() {
        attach()
        awaitState("on 1") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        // As rpcCallOnce marks a socket whose reconnect got no answer (the host may have dropped its auth).
        client.authLostSocket = client.webSocket
        client.authLostAwpsConnectionId = client.awpsConnectionId
        // Not parked, so locking keeps its AWPS session: resuming it would bring back the same host connection.
        client.suspendForScreenOff()
        attach(forceReconnect = true)
        awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("not resumed", 0, host.resumeCount.get())
    }

    @Test
    fun lightweightChatWithoutCloudHistory_subscribesWithoutAFutileBypassReconnect() {
        client.seedOversizedChatUris(listOf(host.chatUri))
        client.seedHistoryUnavailableChatUris(listOf(host.chatUri))
        attach()
        awaitState("full host snapshot") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        assertEquals("no bypass reconnect", 0, host.receivedMethods().count { it == "reconnect" })
        assertEquals(0, host.historyRequests.get())
    }

    @Test
    fun screenOff_doesNotAbortTheCloudHistoryDownload() {
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        host.historyEvents = { historyOk().setHeadersDelay(2_500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        attach()
        awaitState("backfill running") { it.isLoadingOlderTurns }
        client.suspendForScreenOff()
        val s = awaitState("backfill finished", timeoutMs = 10_000) { !it.isLoadingOlderTurns }
        assertTrue("the download ran to the end instead of being cancelled", !s.historyBackfillMissing)
        assertEquals(1, host.historyRequests.get())
    }

    @Test
    fun historyDownload_isSharedByAnAttachRestartedBeforeItsHandoff() {
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        host.historyEvents = { historyOk().setHeadersDelay(4_000, java.util.concurrent.TimeUnit.MILLISECONDS) }
        // Holds the first attach after it showed the history as loading but before it handed the download off.
        host.answerDelay = { method, _ -> if (method == "extensions/readPendingMessages") 3_000L else null }
        runBlocking {
            val first = launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") }
            }
            awaitState("history shown as loading") { it.isLoadingOlderTurns }
            first.cancel()
            first.join()
            host.answerDelay = null
            withTimeout(25_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session", forceReconnect = true) }
        }
        val s = awaitState("backfill finished", timeoutMs = 15_000) { it.phase == ConnectionPhase.CONNECTED && !it.isLoadingOlderTurns }
        assertTrue(!s.historyBackfillMissing)
        assertEquals("the re-attach joined the running download instead of starting over", 1, host.historyRequests.get())
    }

    @Test
    fun hostTextFile_isWrittenInChunksAfterTheUserGrantsAccess() {
        host.fsNeedsGrant = true
        val text = buildString { repeat(25_000) { append("line $it 诊断\n") } }
        val asked = mutableListOf<String>()
        val path = runBlocking {
            withTimeout(20_000) {
                client.writeHostTextFile("gh-token", host.env, "C:\\work\\proj", "pilot-diagnostics", "d.log", text) { grant ->
                    asked += grant.uri
                    true
                }
            }
        }
        assertEquals("C:\\work\\proj\\pilot-diagnostics\\d.log", path)
        assertEquals(listOf("file:///C:/work/proj/pilot-diagnostics"), asked)
        val written = host.writtenFiles["file:///C:/work/proj/pilot-diagnostics/d.log"]?.toByteArray()
        assertEquals(text, written?.toString(Charsets.UTF_8))
        assertTrue("written in several chunks", host.receivedMethods().count { it == "resourceWrite" } >= 2)
    }

    @Test
    fun newTurnRefusedWhileHostTurnRuns_marksThatTurnRunningAndHandsTheMessageBack() {
        host.snapshotTurns += host.turn("host-turn", "long job", "h-m" to "working")
        attach()
        host.rejectActionTypes += "chat/turnStarted"
        host.rejectionReason = "chat/turnStarted rejected: turn 'host-turn' is already active; " +
            "dispatch chat/pendingMessageSet with kind=queued to enqueue 'x' instead"
        val handedBack = java.util.concurrent.CompletableFuture<io.github.rinceyuan.pilot.data.RetryableSend>()
        client.onTurnAlreadyActive = { handedBack.complete(it) }

        val first = runBlocking { client.sendUserMessage("next step") }
        assertEquals(io.github.rinceyuan.pilot.network.SendMessageOutcome.STARTED, first.outcome)
        assertEquals("next step", handedBack.get(5, java.util.concurrent.TimeUnit.SECONDS).text)
        val s = awaitState("host turn running again") { it.activeTurnId == "host-turn" }
        assertNull(s.errorMessage)
        assertTrue("optimistic turn rolled back", s.turns.none { it.userText == "next step" })
        assertNull("no failure reported for the handed-back send", runBlocking { client.awaitUserMessageAck(first.pendingAck) })

        val again = runBlocking { client.sendUserMessage("next step", sendAsSteering = true) }
        assertEquals(io.github.rinceyuan.pilot.network.SendMessageOutcome.STEERING, again.outcome)
        assertNull(runBlocking { client.awaitUserMessageAck(again.pendingAck) })
        assertTrue(host.receivedActions("chat/pendingMessageSet").any { it.toString().contains("next step") })
    }

    @Test
    fun liveOnlyAttach_doesNotKeepARestoredTurnRunningThatEndedMeanwhile() {
        client.seedOversizedChatUris(listOf(host.chatUri), definitive = listOf(host.chatUri))
        host.historyEvents = { historyOk().setHeadersDelay(2_500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        // A cached snapshot restored a turn as running; the host finished it while the phone was away.
        client._state.value = client._state.value.copy(
            sessionUri = host.sessionUri,
            chatUri = host.chatUri,
            turns = listOf(io.github.rinceyuan.pilot.data.ChatTurn(id = "ended-meanwhile", userText = "go", isActive = true))
        )
        attach()
        val s = awaitState("attached live-only") { it.phase == ConnectionPhase.CONNECTED }
        assertNull("no turn left spinning", s.activeTurnId)

        // A turn that really is still running comes back with its next action.
        host.emit(host.chatUri, part("ended-meanwhile", "em-m", "more"))
        awaitState("running again") { it.activeTurnId == "ended-meanwhile" }
    }

    // Fast resume from the older cached seq must start from the cached turns, not the newer ones on screen.
    @Test
    fun fastResumeOntoNewerTurnsOfTheSameSession_doesNotApplyActionsTwice() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        host.emit(host.chatUri, turnStarted("t2", "go"))
        host.emit(host.chatUri, part("t2", "t2-m", "a"))
        awaitState("a") { text(it, "t2-m") == "a" }
        client.cacheCurrentSessionSnapshot()
        assertTrue(client.getCachedSessionSnapshot(host.sessionUri)!!.lastServerSeq > 0L)
        host.emit(host.chatUri, delta("t2", "t2-m", "b"))
        host.emit(host.chatUri, delta("t2", "t2-m", "c"))
        awaitState("abc") { text(it, "t2-m") == "abc" }
        // Another host's connection (e.g. Automations) resets lastSubscription: the save on leaving keeps the older cache.
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        routeTo = hostB
        runBlocking { withTimeout(15_000) { client.ensureConnected("gh-token", hostB.env) } }
        client.cacheCurrentSessionSnapshot()
        // Screen-off sleep closes every socket; the chat stays on screen.
        client.closeAllParkedConnections("sleep")
        client.closeSocketInternal()
        assertEquals(host.sessionUri, client.state.value.sessionUri)
        val reconnects = host.receivedMethods().count { it == "reconnect" }
        attach()
        val s = awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("fast resume used", reconnects + 1, host.receivedMethods().count { it == "reconnect" })
        assertEquals("abc", text(s, "t2-m"))
    }

    @Test
    fun fastResumeOfALongChat_keepsTurnsBeforeTheCachedWindow() {
        // More turns than the cache keeps (AhpSessionClient.MAX_CACHED_TURNS_PER_SESSION).
        repeat(AhpSessionClient.MAX_CACHED_TURNS_PER_SESSION + 10) { i ->
            host.snapshotTurns.add(0, host.turn("old$i", "q$i", "old$i-m" to "a$i"))
        }
        attach()
        val total = awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }.turns.size
        assertTrue(total > AhpSessionClient.MAX_CACHED_TURNS_PER_SESSION)
        client.cacheCurrentSessionSnapshot()
        val hostB = FakeAhpHost("b").also { extraHosts += it }
        routeTo = hostB
        runBlocking { withTimeout(15_000) { client.ensureConnected("gh-token", hostB.env) } }
        client.closeAllParkedConnections("sleep")
        client.closeSocketInternal()
        attach()
        val s = awaitState("back") { it.phase == ConnectionPhase.CONNECTED && it.sessionUri == host.sessionUri }
        assertEquals("nothing new: the screen keeps every turn", total, s.turns.size)
    }

    // The bypass's reconnect moves the seq past session actions it discards when it falls back to chat/subscribe.
    @Test
    fun lightweightBypassFallingBackToSubscribe_keepsSessionUpdatesFromItsReconnect() {
        client.seedOversizedChatUris(listOf(host.chatUri))
        // The session changes after its snapshot; the change arrives with the bypass's reconnect.
        host.emitBeforeReconnectAnswer = host.sessionUri to buildJsonObject {
            put("type", "session/titleChanged"); put("title", "Renamed meanwhile")
        }
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED && text(it, "t1-m") == "hi there" }
        val methods = host.received.map { "${it.str("method")} ${(it["params"] as? JsonObject)?.str("channel")}" }
        val reconnectAt = methods.indexOf("reconnect ahp-root://")
        assertTrue("the bypass ran", reconnectAt >= 0)
        assertTrue("then fell back to chat/subscribe", methods.lastIndexOf("subscribe ${host.chatUri}") > reconnectAt)
        Thread.sleep(300)
        assertEquals("Renamed meanwhile", client.state.value.sessionTitle)
    }

    @Test
    fun automationUpdateInFlightWhenTheSheetCloses_doesNotReappearInTheNextSheet() {
        attach()
        awaitState("connected") { it.phase == ConnectionPhase.CONNECTED }
        runBlocking { withTimeout(10_000) { client.openAutomations() } }
        assertTrue(client.state.value.automations.subscribed)
        // The host publishes a change just before it processes our unsubscribe.
        host.beforeAnswer = { method, params ->
            if (method == "unsubscribe" && params["channel"]?.jsonPrimitive?.contentOrNull == AUTOMATIONS_CHANNEL) {
                host.emit(AUTOMATIONS_CHANNEL, buildJsonObject {
                    put("type", "automation/set")
                    putJsonObject("automation") {
                        put("resource", "ahp-automation:/old-host-job")
                        putJsonObject("definition") { put("title", "Old host job") }
                    }
                })
            }
            false
        }
        client.closeAutomations()
        Thread.sleep(500)
        // Whatever sheet opens next (maybe on another host) starts from its own snapshot, not from this entry.
        assertEquals(emptyList<Any>(), client.state.value.automations.entries)
    }

    private suspend fun AhpSessionClient.ensureConnectedForTest() = ensureConnected("gh-token", host.env)

    @Suppress("unused")
    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull
}
