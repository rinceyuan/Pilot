package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.EncryptionKeyInfo
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.network.ChunkEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.Closeable
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process stand-in for the Mission Control REST API, the Azure Web PubSub reliable relay and an AHP host,
 * so the real [io.github.rinceyuan.pilot.network.AhpSessionClient] can be driven through connect, subscribe,
 * streaming, send and resume paths with injected faults.
 */
class FakeAhpHost : Closeable {
    val json = Json { ignoreUnknownKeys = true }
    val server = MockWebServer()

    val sessionUri = "ahp-session:/fake-1"
    val chatUri = "ahp-chat:/fake-1"
    val hostGroup = "to-host"

    /** Turns of the chat snapshot (AHP wire shape). */
    val snapshotTurns = CopyOnWriteArrayList<JsonObject>()
    @Volatile var serverSeq = 100L
        private set

    /** Every JSON-RPC message the client sent, in arrival order. */
    val received = CopyOnWriteArrayList<JsonObject>()

    // --- fault knobs ---
    /** Relay acks for client `sendToGroup` frames are withheld (the frame is still delivered to the host). */
    @Volatile var withholdAcks = false
    /** Responses larger than this are split into chunk envelopes. */
    @Volatile var chunkBytes: Int? = null
    @Volatile var shuffleChunks = false
    /** Hook run when the client calls a method, before the host answers; return true to drop the answer. */
    @Volatile var beforeAnswer: ((method: String, params: JsonObject) -> Boolean)? = null
    /** The chat snapshot claims to be this many actions older than the host's current serverSeq. */
    @Volatile var chatFromSeqLag = 0L
    /** Every action the host delivered (dispatchAction params), for `reconnect` replay. */
    val actionLog = CopyOnWriteArrayList<JsonObject>()
    private val sentFrames = CopyOnWriteArrayList<String>()
    /** Rejects client dispatchActions of these action types instead of echoing them. */
    val rejectActionTypes = ConcurrentHashMap.newKeySet<String>()

    inner class Conn(val connectionId: String) {
        @Volatile var socket: WebSocket? = null
        var nextSeq = 1L
        val unacked = TreeMap<Long, String>()
        var reconnectionToken = "rt-$connectionId-0"
    }

    private val lock = Any()
    private val conns = ConcurrentHashMap<String, Conn>()
    @Volatile var current: Conn? = null
        private set
    private val connCounter = AtomicInteger(0)
    private val clientCounter = AtomicInteger(0)
    val connectCount = AtomicInteger(0)
    val resumeCount = AtomicInteger(0)

    val env: EnvironmentInfo = EnvironmentInfo(
        id = "env-fake",
        name = "Fake host",
        kind = "user-local",
        status = "online",
        encryptionKeys = listOf(
            EncryptionKeyInfo(
                keyId = "k1",
                algorithm = "hpke-x25519-hkdf-sha256-aes256gcm",
                publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 9).toByte() }),
                use = "auth-token"
            )
        )
    )

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                val path = url.encodedPath
                return when {
                    path.endsWith("/connect") || path.endsWith("/reconnect") -> {
                        connectCount.incrementAndGet()
                        val clientId = url.queryParameter("client_id") ?: "client-${clientCounter.incrementAndGet()}"
                        val wsUrl = server.url("/client/hubs/ahp").toString().replaceFirst("http", "ws")
                        val body = buildJsonObject {
                            put("wps_endpoint", wsUrl)
                            put("access_token", "relay-token")
                            put("client_id", clientId)
                            putJsonObject("groups") {
                                put("to_host", hostGroup)
                                put("to_client", "to-client-$clientId")
                            }
                        }
                        MockResponse().setResponseCode(200).setBody(body.toString())
                    }
                    path.startsWith("/client/hubs/ahp") -> {
                        val resumeId = url.queryParameter("awps_connection_id")
                        val conn = if (resumeId != null) {
                            val existing = conns[resumeId]
                            if (existing == null || url.queryParameter("awps_reconnection_token") != existing.reconnectionToken) {
                                return MockResponse().setResponseCode(404)
                            }
                            resumeCount.incrementAndGet()
                            existing
                        } else {
                            Conn("conn-${connCounter.incrementAndGet()}").also { conns[it.connectionId] = it }
                        }
                        MockResponse().withWebSocketUpgrade(relayListener(conn, resumed = resumeId != null))
                    }
                    else -> MockResponse().setResponseCode(404).setBody("{}")
                }
            }
        }
        server.start()
    }

    /** Client whose GitHub API calls go to this fake. */
    fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            if (req.url.host == "api.github.com") {
                val target = req.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                chain.proceed(req.newBuilder().url(target).build())
            } else chain.proceed(req)
        }
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun relayListener(conn: Conn, resumed: Boolean) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                conn.socket = webSocket
                current = conn
                conn.reconnectionToken = "rt-${conn.connectionId}-${System.nanoTime()}"
                webSocket.send(buildJsonObject {
                    put("type", "system")
                    put("event", "connected")
                    put("connectionId", conn.connectionId)
                    put("reconnectionToken", conn.reconnectionToken)
                }.toString())
                // Reliable protocol: everything the client has not acked is redelivered after a resume.
                if (resumed) conn.unacked.values.forEach { webSocket.send(it) }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = json.parseToJsonElement(text) as? JsonObject ?: return
            when (frame["type"]?.jsonPrimitive?.contentOrNull) {
                "sequenceAck" -> synchronized(lock) {
                    val id = frame["sequenceId"]?.jsonPrimitive?.longOrNull ?: return
                    conn.unacked.headMap(id, true).clear()
                }
                "joinGroup" -> ack(webSocket, frame)
                "sendToGroup" -> {
                    if (!withholdAcks) ack(webSocket, frame)
                    val data = frame["data"] as? JsonObject ?: return
                    when (data["kind"]?.jsonPrimitive?.contentOrNull) {
                        "message" -> (data["data"] as? JsonObject)?.let { handleRpc(conn, it) }
                        "chunk" -> clientChunks.acceptChunk(data)?.let { (it as? JsonObject)?.let { rpc -> handleRpc(conn, rpc) } }
                        else -> Unit
                    }
                }
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = detach(webSocket)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = detach(webSocket)

        private fun detach(webSocket: WebSocket) = synchronized(lock) {
            if (conn.socket === webSocket) conn.socket = null
        }
    }

    private val clientChunks = io.github.rinceyuan.pilot.network.ChunkReassembler(json)

    private fun ack(ws: WebSocket, frame: JsonObject) {
        val ackId = frame["ackId"]?.jsonPrimitive?.intOrNull ?: return
        ws.send(buildJsonObject { put("type", "ack"); put("ackId", ackId); put("success", true) }.toString())
    }

    private fun handleRpc(conn: Conn, rpc: JsonObject) {
        received += rpc
        if (hostDown) return
        val method = rpc["method"]?.jsonPrimitive?.contentOrNull ?: return
        val params = rpc["params"] as? JsonObject ?: JsonObject(emptyMap())
        val id = rpc["id"]?.jsonPrimitive?.intOrNull
        if (beforeAnswer?.invoke(method, params) == true) return
        if (method == "dispatchAction") {
            handleClientAction(params)
            return
        }
        if (id == null) return
        val result: JsonElement = when (method) {
            "initialize" -> buildJsonObject {
                put("serverSeq", serverSeq)
                put("defaultDirectory", "C:\\work")
                putJsonArray("snapshots") {}
                putJsonObject("_meta") {
                    putJsonObject("copilot.authChallenge") { put("challenge", "challenge-1") }
                    put("copilot.keepAliveTimeoutMs", 900_000)
                }
            }
            "subscribe" -> subscribeResult(params["channel"]?.jsonPrimitive?.contentOrNull)
            "reconnect" -> {
                val last = params["lastSeenServerSeq"]?.jsonPrimitive?.longOrNull ?: 0L
                buildJsonObject {
                    put("type", "replay")
                    put("serverSeq", serverSeq)
                    put("actions", JsonArray(actionLog.filter {
                        (it["serverSeq"]?.jsonPrimitive?.longOrNull ?: 0L) > last
                    }))
                    putJsonArray("missing") {}
                    putJsonObject("_meta") {
                        putJsonObject("copilot.authChallenge") { put("challenge", "challenge-2") }
                    }
                }
            }
            "listSessions" -> buildJsonObject {
                putJsonArray("items") { add(buildJsonObject { put("resource", sessionUri) }) }
            }
            else -> buildJsonObject {}
        }
        sendRpc(conn, buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        })
    }

    private fun subscribeResult(channel: String?): JsonObject = when (channel) {
        sessionUri -> buildJsonObject {
            putJsonObject("snapshot") {
                put("fromSeq", serverSeq)
                putJsonObject("state") {
                    put("title", "Fake session")
                    putJsonArray("chats") { add(buildJsonObject { put("resource", chatUri) }) }
                }
            }
        }
        chatUri -> buildJsonObject {
            putJsonObject("snapshot") {
                put("fromSeq", serverSeq - chatFromSeqLag)
                putJsonObject("state") {
                    put("turns", JsonArray(snapshotTurns.toList()))
                }
            }
        }
        else -> buildJsonObject {}
    }

    private fun handleClientAction(params: JsonObject) {
        val action = params["action"] as? JsonObject ?: return
        val type = action["type"]?.jsonPrimitive?.contentOrNull
        val channel = params["channel"]?.jsonPrimitive?.contentOrNull ?: return
        val origin = buildJsonObject {
            put("clientId", "client-${clientCounter.get()}")
            params["clientSeq"]?.let { put("clientSeq", it) }
        }
        if (type in rejectActionTypes) {
            notify("dispatchAction", buildJsonObject {
                put("channel", channel)
                put("serverSeq", ++serverSeq)
                put("action", action)
                put("origin", origin)
                put("rejectionReason", "rejected by fake host")
            })
            return
        }
        emit(channel, action, origin)
    }

    /** Host-originated action on [channel] (e.g. streamed reply), delivered with the next serverSeq. */
    fun emit(channel: String, action: JsonObject, origin: JsonObject? = null) {
        val seq = synchronized(lock) { ++serverSeq }
        val params = buildJsonObject {
            put("channel", channel)
            put("serverSeq", seq)
            put("action", action)
            if (origin != null) put("origin", origin)
        }
        actionLog += params
        notify("dispatchAction", params)
    }

    /** Several host actions in one AHP batch envelope. */
    fun emitBatch(channel: String, actions: List<JsonObject>) {
        val items = buildJsonArray {
            for (a in actions) {
                val seq = synchronized(lock) { ++serverSeq }
                add(buildJsonObject {
                    put("kind", "message")
                    putJsonObject("data") {
                        put("jsonrpc", "2.0")
                        put("method", "dispatchAction")
                        put("params", buildJsonObject {
                            put("channel", channel)
                            put("serverSeq", seq)
                            put("action", a)
                        }.also { actionLog += it })
                    }
                })
            }
        }
        relay(current ?: return, buildJsonObject { put("kind", "batch"); put("items", items) })
    }

    private fun notify(method: String, params: JsonObject) {
        sendRpc(current ?: return, buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        })
    }

    private fun sendRpc(conn: Conn, rpc: JsonObject) {
        val limit = chunkBytes
        val envelopes = if (limit != null) ChunkEncoder.encode(rpc, maxEnvelopeBytes = limit) else listOf(
            buildJsonObject { put("kind", "message"); put("data", rpc) }
        )
        val ordered = if (shuffleChunks && envelopes.size > 1) envelopes.reversed() else envelopes
        ordered.forEach { relay(conn, it) }
    }

    /** Wraps an envelope in a reliable AWPS group message; kept for redelivery until the client acks it. */
    private fun relay(conn: Conn, envelope: JsonObject) = synchronized(lock) {
        val seq = conn.nextSeq++
        val frame = buildJsonObject {
            put("type", "message")
            put("from", "group")
            put("group", "to-client")
            put("dataType", "json")
            put("data", envelope)
            put("sequenceId", seq)
        }.toString()
        conn.unacked[seq] = frame
        sentFrames += frame
        conn.socket?.send(frame)
    }

    /** Sends the last [count] delivered frames again with their original sequence ids (relay redelivery). */
    fun resendRecent(count: Int) = synchronized(lock) {
        sentFrames.takeLast(count).forEach { current?.socket?.send(it) }
    }

    /** The relay lost the client's connections (e.g. it restarted): AWPS resume is refused from now on. */
    fun forgetRelayConnections() = synchronized(lock) {
        conns.clear()
    }

    /** Re-sends the newest frames as the relay does when it misses an ack (same sequence ids). */
    fun redeliverUnacked() = synchronized(lock) {
        val conn = current ?: return
        conn.unacked.values.forEach { conn.socket?.send(it) }
    }

    /** Network loss: the socket dies without a close handshake; the relay keeps the connection for resume. */
    fun dropConnection() = synchronized(lock) {
        // Server-side sockets have no Call to cancel; failing the socket closes its streams without a close frame.
        (current?.socket as? okhttp3.internal.ws.RealWebSocket)?.failWebSocket(java.io.IOException("network lost"), null)
        current?.socket = null
    }

    /** The host process is gone: the relay still answers, but no JSON-RPC is answered or echoed. */
    @Volatile var hostDown = false

    /** Relay tells the client the host side went away. */
    fun sendRelayClosed(reason: String) {
        current?.socket?.send(buildJsonObject { put("type", "disconnected"); put("message", reason) }.toString())
    }

    fun turn(id: String, user: String, vararg markdown: Pair<String, String>, state: String = "complete") = buildJsonObject {
        put("id", id)
        put("state", state)
        putJsonObject("message") { put("text", user) }
        putJsonArray("responseParts") {
            for ((pid, text) in markdown) add(buildJsonObject { put("kind", "markdown"); put("id", pid); put("content", text) })
        }
    }

    fun receivedMethods(): List<String> = received.mapNotNull { it["method"]?.jsonPrimitive?.contentOrNull }

    fun receivedActions(type: String): List<JsonObject> = received.filter {
        it["method"]?.jsonPrimitive?.contentOrNull == "dispatchAction"
    }.mapNotNull { ((it["params"] as? JsonObject)?.get("action") as? JsonObject) }
        .filter { it["type"]?.jsonPrimitive?.contentOrNull == type }

    override fun close() {
        runCatching { conns.values.forEach { it.socket?.close(1000, "test end") } }
        runCatching { server.shutdown() }
    }

    companion object {
        fun str(v: String) = JsonPrimitive(v)
    }
}
