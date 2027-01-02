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
class FakeAhpHost(val name: String = "fake") : Closeable {
    val json = Json { ignoreUnknownKeys = true }
    val server = MockWebServer()

    /** A host session and its chat; [turns] is the chat snapshot (AHP wire shape). */
    class Session(val sessionUri: String, val chatUri: String, @Volatile var title: String) {
        val turns = CopyOnWriteArrayList<JsonObject>()
        /** Turns older than the snapshot window, served by `fetchTurns` (delivered as `chat/turnsLoaded`). */
        val olderTurns = CopyOnWriteArrayList<JsonObject>()
        /** With [trackChatState]: turns the host ran after [turns], kept up to date by the emitted chat actions. */
        val tracked = ArrayList<TrackedTurn>()
        /** With [trackChatState]: the steering slot and queued messages, in host order. */
        val pending = ArrayList<TrackedPending>()
    }

    /** A host-side turn rebuilt from emitted actions (see [trackChatState]). */
    class TrackedTurn(val id: String, val user: String, val startedAt: String? = null) {
        val parts = LinkedHashMap<String, TrackedPart>()
        var ended = false
        var cancelled = false
    }

    /**
     * kind is "markdown", "toolCall" or "inputRequest". [status] is a tool call's wire status ("running",
     * "pending-confirmation", "completed", "cancelled") or an input request's response ("pending" until answered).
     */
    class TrackedPart(val kind: String, val text: StringBuilder = StringBuilder(), var status: String = "running")

    class TrackedPending(val id: String, val kind: String, val text: String)

    /**
     * With [trackChatState]: client actions are judged against the tracked chat state like the real host does
     * (a second turn while one runs, an approval for a tool not awaiting one, an answer to a question no longer
     * pending and a cancel of a turn not running are rejected) and every arrival is recorded in [clientActions].
     */
    @Volatile var validateClientActions = false

    /** A client action as it reached the host, with the host's verdict (see [validateClientActions]). */
    class ClientActionArrival(
        val channel: String,
        val type: String,
        val key: String?,
        val text: String?,
        /** Turn the targeted tool call / input request belonged to on the host when it arrived. */
        val turnId: String?,
        val rejection: String?,
        val atMs: Long = System.currentTimeMillis()
    ) {
        val accepted get() = rejection == null
        override fun toString() = "$type key=$key on ${channel.substringAfterLast('/')}${rejection?.let { " REJECTED($it)" } ?: ""}"
    }

    val clientActions = CopyOnWriteArrayList<ClientActionArrival>()

    /** Runs [block] on the host's action lock (host decisions and emits stay consistent with client arrivals). */
    fun <T> locked(block: () -> T): T = synchronized(lock, block)

    /**
     * Emitted chat actions (turnStarted, responsePart, delta, toolCallStart/Complete, turnComplete) update the chat's
     * state, so snapshots served afterwards (subscribe, snapshot reconnects) carry them like the real host's. Actions,
     * their delivery and snapshot answers are then serialized on one lock, as on the single-threaded real host: a
     * snapshot's fromSeq never lags an action it already contains.
     */
    @Volatile var trackChatState = false

    /** Readable log of connections, subscriptions, reconnect answers and action deliveries (for investigating). */
    val trace = CopyOnWriteArrayList<String>()
    private fun trace(line: String) { trace += line }

    /** Consistent copy of a chat's tracked turns (host ground truth). */
    fun trackedTurns(chatUri: String): List<TrackedTurn> = synchronized(lock) {
        val s = sessions.values.firstOrNull { it.chatUri == chatUri } ?: return emptyList()
        s.tracked.map { t ->
            TrackedTurn(t.id, t.user, t.startedAt).also { c ->
                c.ended = t.ended
                t.parts.forEach { (k, p) -> c.parts[k] = TrackedPart(p.kind, StringBuilder(p.text), p.status) }
            }
        }
    }

    private fun applyTracked(channel: String, action: JsonObject) {
        if (!trackChatState) return
        val s = sessions.values.firstOrNull { it.chatUri == channel } ?: return
        fun str(k: String) = action[k]?.jsonPrimitive?.contentOrNull
        val turn = str("turnId")?.let { id -> s.tracked.firstOrNull { it.id == id } }
        when (str("type")) {
            "chat/turnStarted" -> {
                listOfNotNull(str("queuedMessageId"), str("steeringMessageId")).forEach { id -> s.pending.removeAll { it.id == id } }
                if (turn == null) {
                    s.tracked.forEach { it.ended = true }
                    s.tracked += TrackedTurn(str("turnId")!!, (action["message"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty(), str("startedAt"))
                }
            }
            "chat/toolCallReady" -> if (action["confirmationTitle"] != null) {
                turn?.parts?.get(str("toolCallId"))?.takeIf { it.status == "running" }?.status = "pending-confirmation"
            }
            "chat/toolCallConfirmed" -> turn?.parts?.get(str("toolCallId"))?.let {
                it.status = if (action["approved"]?.jsonPrimitive?.contentOrNull == "false") "cancelled" else "running"
            }
            "chat/inputRequested" -> (action["request"] as? JsonObject)?.let { req ->
                val id = req["id"]?.jsonPrimitive?.contentOrNull ?: return
                turn?.parts?.put(id, TrackedPart("inputRequest", StringBuilder(req["message"]?.jsonPrimitive?.contentOrNull.orEmpty()), "pending"))
            }
            "chat/inputCompleted" -> s.tracked.forEach { t ->
                t.parts[str("requestId")]?.takeIf { it.kind == "inputRequest" }?.status = str("response") ?: "accept"
            }
            "chat/turnCancelled" -> turn?.let { t ->
                t.ended = true
                t.cancelled = true
                t.parts.values.filter { it.kind == "toolCall" && (it.status == "running" || it.status == "pending-confirmation") }
                    .forEach { it.status = "cancelled" }
            }
            "chat/pendingMessageSet" -> {
                val id = str("id") ?: return
                val kind = str("kind") ?: "queued"
                val text = (action["message"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                val idx = s.pending.indexOfFirst { it.id == id }
                when {
                    kind == "steering" -> { s.pending.removeAll { it.kind == "steering" || it.id == id }; s.pending.add(0, TrackedPending(id, kind, text)) }
                    idx >= 0 -> s.pending[idx] = TrackedPending(id, kind, text)
                    else -> s.pending += TrackedPending(id, kind, text)
                }
            }
            "chat/pendingMessageRemoved" -> s.pending.removeAll { it.id == str("id") }
            "chat/queuedMessagesReordered" -> {
                val order = (action["order"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty().distinct()
                val steering = s.pending.filter { it.kind == "steering" }
                val queued = s.pending.filter { it.kind != "steering" }
                val reordered = order.mapNotNull { id -> queued.firstOrNull { it.id == id } } + queued.filter { it.id !in order }
                s.pending.clear(); s.pending += steering + reordered
            }
            "chat/responsePart" -> {
                val p = action["part"] as? JsonObject ?: return
                val id = p["id"]?.jsonPrimitive?.contentOrNull ?: return
                turn?.parts?.put(id, TrackedPart("markdown", StringBuilder(p["content"]?.jsonPrimitive?.contentOrNull.orEmpty())))
            }
            "chat/delta" -> turn?.parts?.get(str("partId"))?.text?.append(str("content").orEmpty())
            "chat/toolCallStart" -> turn?.parts?.getOrPut(str("toolCallId")!!) { TrackedPart("toolCall") }
            "chat/toolCallComplete" -> turn?.parts?.get(str("toolCallId"))?.status = "completed"
            "chat/turnComplete" -> turn?.let { t ->
                t.ended = true
                t.parts.values.filter { it.kind == "toolCall" && (it.status == "running" || it.status == "pending-confirmation") }
                    .forEach { it.status = "completed" }
            }
        }
    }

    private fun trackedJson(t: TrackedTurn) = buildJsonObject {
        put("id", t.id)
        t.startedAt?.let { put("startedAt", it) }
        if (t.ended) put("state", if (t.cancelled) "cancelled" else "complete")
        putJsonObject("message") { put("text", t.user) }
        putJsonArray("responseParts") {
            for ((id, p) in t.parts) add(buildJsonObject {
                put("kind", p.kind)
                put("id", id)
                when (p.kind) {
                    "markdown" -> put("content", p.text.toString())
                    "inputRequest" -> {
                        putJsonObject("request") { put("id", id); put("message", p.text.toString()) }
                        if (p.status != "pending") put("response", p.status)
                    }
                    else -> putJsonObject("toolCall") {
                        put("toolCallId", id); put("toolName", "bash"); put("status", p.status)
                        if (p.status == "pending-confirmation") put("confirmationTitle", "Run bash?")
                    }
                }
            })
        }
    }

    private fun pendingJson(p: TrackedPending) = buildJsonObject {
        put("id", p.id); put("kind", p.kind)
        putJsonObject("message") { put("text", p.text) }
    }

    /** Verdict of the host on a client action (null = accepted), see [validateClientActions]. */
    private fun judgeClientAction(channel: String, action: JsonObject): Pair<String?, String?> {
        fun str(k: String) = action[k]?.jsonPrimitive?.contentOrNull
        if (!channel.startsWith("ahp-chat:")) return null to null
        val s = sessions.values.firstOrNull { it.chatUri == channel } ?: return "unknown chat $channel" to null
        val active = s.tracked.lastOrNull { !it.ended }
        fun owner(partId: String?) = s.tracked.firstOrNull { it.parts.containsKey(partId) }
        return when (str("type")) {
            "chat/turnStarted" -> when {
                active != null -> "turn '${active.id}' is already active"
                s.tracked.any { it.id == str("turnId") } -> "turn '${str("turnId")}' already exists"
                else -> null
            } to null
            "chat/pendingMessageRemoved" ->
                (if (s.pending.any { it.id == str("id") }) null else "pending message '${str("id")}' not found") to null
            "chat/turnCancelled" -> (if (active != null && active.id == str("turnId")) null
                else "turn '${str("turnId")}' is not active" + (active?.let { "; the active turn is '${it.id}'" } ?: "")) to str("turnId")
            "chat/toolCallConfirmed" -> {
                val t = owner(str("toolCallId"))
                (if (t != null && t === active && t.parts[str("toolCallId")]?.status == "pending-confirmation") null
                    else "tool call '${str("toolCallId")}' is not awaiting confirmation") to t?.id
            }
            "chat/inputCompleted" -> {
                val t = owner(str("requestId"))
                (if (t != null && t === active && t.parts[str("requestId")]?.status == "pending") null
                    else "input request '${str("requestId")}' is not pending") to t?.id
            }
            else -> null to null
        }
    }

    val sessions = ConcurrentHashMap<String, Session>()
    private val defaultSession = addSession("$name-1")
    val sessionUri get() = defaultSession.sessionUri
    val chatUri get() = defaultSession.chatUri
    val hostGroup = "to-host"

    /** Turns of the default chat snapshot (AHP wire shape). */
    val snapshotTurns get() = defaultSession.turns

    fun addSession(id: String, title: String = "Session $id") =
        Session("ahp-session:/$id", "ahp-chat:/$id", title).also { sessions[it.sessionUri] = it }

    /**
     * Answer to `reconnect`: "replay" (missed actions of the subscribed channels), "missingChat" (the chat channel
     * is reported missing and must be re-subscribed) or "snapshot" (fresh snapshots instead of a replay).
     */
    @Volatile var reconnectMode = "replay"
    /** Emitted on the reconnecting connection before the `reconnect` answer is built (so its seq is within it). */
    @Volatile var emitBeforeReconnectAnswer: Pair<String, JsonObject>? = null
    /**
     * Like the real host: `reconnect` drops the connection's authentication until the next `authenticate`, and a
     * `reconnect` on a connection left unauthenticated that way reports its session and chat channels missing.
     */
    @Volatile var reconnectDropsAuth = false
    /** Like the real host: `reconnect` answers carry no serverSeq (only their actions do). */
    @Volatile var reconnectOmitsServerSeq = false
    /** Like the real host: after [restart] a `reconnect` without `initialize` first is refused (-32008). */
    @Volatile var forgetClientsOnRestart = false
    @Volatile private var restarted = false
    /** Client actions that arrived while a `reconnect` had dropped the connection's auth (see [reconnectDropsAuth]). */
    val unauthenticatedDispatches = AtomicInteger(0)
    /** `reconnect` answers that reported channels missing. */
    val missingAnswers = AtomicInteger(0)
    @Volatile var serverSeq = 100L
        private set

    /** Every JSON-RPC message the client sent, in arrival order. */
    val received = CopyOnWriteArrayList<JsonObject>()

    // --- fault knobs ---
    /** Relay acks for client `sendToGroup` frames are withheld (the frame is still delivered to the host). */
    @Volatile var withholdAcks = false
    /** The relay refuses client `sendToGroup` frames (`success: false`) and does not forward them. */
    @Volatile var rejectSends = false
    /** Answers `authenticate` with an error (e.g. the host restarted with new keys). */
    @Volatile var rejectAuthenticate = false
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
    private var afterAnswerOnce: (() -> Unit)? = null

    /** Runs right after the host answered a request (same thread, so anything it sends follows the answer). */
    @Volatile var afterAnswer: ((method: String, params: JsonObject) -> Unit)? = null
    /** Delay (ms) before answering a request, or null to answer at once. */
    @Volatile var answerDelay: ((method: String, params: JsonObject) -> Long?)? = null
    @Volatile var rejectionReason = "rejected by fake host"
    /** Rejections of [rejectActionTypes] arrive this late (the sender may have stopped waiting for a verdict). */
    @Volatile var rejectionDelayMs = 0L
    /** Rejects client dispatchActions of these action types instead of echoing them. */
    val rejectActionTypes = ConcurrentHashMap.newKeySet<String>()
    /** Methods ("method" or "method channel") answered with this JSON-RPC error (code, message) instead of a result. */
    val rpcErrors = ConcurrentHashMap<String, Pair<Int, String>>()
    /** Answers the legacy cloud history request (`tasks/{id}/events`) by attempt number (1-based); null = 404. */
    @Volatile var historyEvents: ((attempt: Int) -> MockResponse)? = null
    val historyRequests = AtomicInteger(0)
    /** Files written through `resourceWrite`, by file URI. */
    val writtenFiles = ConcurrentHashMap<String, java.io.ByteArrayOutputStream>()
    /** File system access is denied (-32009) until the client `resourceRequest`s a covering directory. */
    @Volatile var fsNeedsGrant = false
    private val grantedUris = ConcurrentHashMap.newKeySet<String>()

    inner class Conn(val connectionId: String) {
        @Volatile var socket: WebSocket? = null
        /** AHP channels the client subscribed to on this connection. */
        val subscribed = ConcurrentHashMap.newKeySet<String>()
        var nextSeq = 1L
        val unacked = TreeMap<Long, String>()
        /** Every frame relayed on this connection, for [resendRecentOnCurrent]. */
        val sent = ArrayList<String>()
        var reconnectionToken = "rt-$connectionId-0"
        /** A `reconnect` dropped this connection's authentication and no authenticate followed yet. */
        @Volatile var authDropped = false
        @Volatile var initialized = false
    }

    private val lock = Any()
    private val conns = ConcurrentHashMap<String, Conn>()
    @Volatile var current: Conn? = null
        private set
    private val connCounter = AtomicInteger(0)
    private val clientCounter = AtomicInteger(0)
    val connectCount = AtomicInteger(0)
    /** Delay (ms) of the REST connect / reconnect answer (the relay ticket). */
    @Volatile var restDelayMs = 0L
    val resumeCount = AtomicInteger(0)

    val env: EnvironmentInfo = EnvironmentInfo(
        id = "env-$name",
        name = "Fake host $name",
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
                            .setHeadersDelay(restDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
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
                    path.endsWith("/events") && historyEvents != null -> {
                        if (request.getHeader("Accept")?.contains("ahp") == true) {
                            MockResponse().setResponseCode(200).setBody("{\"events\":[]}")
                        } else {
                            historyEvents!!.invoke(historyRequests.incrementAndGet())
                        }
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
                trace("open ${conn.connectionId}${if (resumed) " resumed, redelivering ${conn.unacked.size}" else ""}")
                // Reliable protocol: everything the client has not acked is redelivered after a resume.
                if (resumed) conn.unacked.values.forEach { webSocket.send(it) }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (blackholedSockets.contains(webSocket)) return
            val frame = json.parseToJsonElement(text) as? JsonObject ?: return
            when (frame["type"]?.jsonPrimitive?.contentOrNull) {
                "sequenceAck" -> synchronized(lock) {
                    val id = frame["sequenceId"]?.jsonPrimitive?.longOrNull ?: return
                    conn.unacked.headMap(id, true).clear()
                }
                "joinGroup" -> ack(webSocket, frame)
                "sendToGroup" -> {
                    if (rejectSends) {
                        val ackId = frame["ackId"]?.jsonPrimitive?.intOrNull ?: return
                        webSocket.send(buildJsonObject {
                            put("type", "ack"); put("ackId", ackId); put("success", false)
                            putJsonObject("error") { put("name", "Forbidden"); put("message", "group send denied") }
                        }.toString())
                        return
                    }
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
            if (conn.socket === webSocket) trace("closed ${conn.connectionId}")
            if (conn.socket === webSocket) conn.socket = null
        }
    }

    private val clientChunks = io.github.rinceyuan.pilot.network.ChunkReassembler(json)

    private fun ack(ws: WebSocket, frame: JsonObject) {
        val ackId = frame["ackId"]?.jsonPrimitive?.intOrNull ?: return
        ws.send(buildJsonObject { put("type", "ack"); put("ackId", ackId); put("success", true) }.toString())
    }

    private fun handleRpc(conn: Conn, rpc: JsonObject) {
        if (trackChatState) synchronized(lock) { handleRpcLocked(conn, rpc) } else handleRpcLocked(conn, rpc)
    }

    private fun handleRpcLocked(conn: Conn, rpc: JsonObject) {
        received += rpc
        if (hostDown) return
        val method = rpc["method"]?.jsonPrimitive?.contentOrNull ?: return
        val params = rpc["params"] as? JsonObject ?: JsonObject(emptyMap())
        val id = rpc["id"]?.jsonPrimitive?.intOrNull
        if (method != "dispatchAction" && method != "ping") {
            val detail = if (method == "reconnect") "last=${params["lastSeenServerSeq"]} subs=${params["subscriptions"]} mode=$reconnectMode"
                else params["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
            trace("${conn.connectionId} <- $method $detail (hostSeq=$serverSeq)")
        }
        // The host registers a subscription before it builds the snapshot, so later actions reach the client.
        if (method == "subscribe") params["channel"]?.jsonPrimitive?.contentOrNull?.let { conn.subscribed += it }
        if (beforeAnswer?.invoke(method, params) == true) return
        if (method == "dispatchAction") {
            if (reconnectDropsAuth && conn.authDropped) unauthenticatedDispatches.incrementAndGet()
            handleClientAction(params)
            return
        }
        // The client sends unsubscribe as a notification (no id).
        if (method == "unsubscribe") params["channel"]?.jsonPrimitive?.contentOrNull?.let { conn.subscribed -= it }
        if (id == null) return
        if (method == "authenticate" && !rejectAuthenticate) conn.authDropped = false
        if (method == "initialize") conn.initialized = true
        if (method == "reconnect" && forgetClientsOnRestart && restarted && !conn.initialized) {
            sendRpc(conn, buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") { put("code", -32008); put("message", "no connection state to continue: this connection has not completed `initialize`") }
            })
            return
        }
        if (method == "authenticate" && rejectAuthenticate) {
            sendRpc(conn, buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") { put("code", -32001); put("message", "authentication failed") }
            })
            return
        }
        (rpcErrors[method] ?: rpcErrors["$method ${params["channel"]?.jsonPrimitive?.contentOrNull}"])?.let { (code, message) ->
            sendRpc(conn, buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") { put("code", code); put("message", message) }
            })
            return
        }
        if (method == "resourceRequest") params["uri"]?.jsonPrimitive?.contentOrNull?.let { grantedUris += it }
        if (method == "resourceMkdir" || method == "resourceWrite") {
            val uri = params["uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (fsNeedsGrant && grantedUris.none { uri.startsWith(it) }) {
                val dir = if (method == "resourceMkdir") uri else uri.substringBeforeLast('/')
                sendRpc(conn, buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    putJsonObject("error") {
                        put("code", -32009)
                        put("message", "permission denied")
                        putJsonObject("data") { putJsonObject("request") { put("uri", dir); put("write", true) } }
                    }
                })
                return
            }
            if (method == "resourceWrite") {
                val bytes = Base64.getDecoder().decode(params["data"]?.jsonPrimitive?.contentOrNull.orEmpty())
                val append = params["mode"]?.jsonPrimitive?.contentOrNull == "append"
                val file = if (append) writtenFiles.getOrPut(uri) { java.io.ByteArrayOutputStream() }
                else java.io.ByteArrayOutputStream().also { writtenFiles[uri] = it }
                synchronized(file) { file.write(bytes) }
            }
        }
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
            "subscribe" -> {
                val channel = params["channel"]?.jsonPrimitive?.contentOrNull
                channel?.let { conn.subscribed += it }
                subscribeResult(channel)
            }
            "createSession" -> {
                val uri = params["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
                addSession(uri.removePrefix("ahp-session:/"), "New session")
                buildJsonObject {}
            }
            "createTerminal" -> {
                params["channel"]?.jsonPrimitive?.contentOrNull?.let { createdTerminals[it] = params }
                buildJsonObject {}
            }
            "reconnect" -> {
                val last = params["lastSeenServerSeq"]?.jsonPrimitive?.longOrNull ?: 0L
                val subs = (params["subscriptions"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                conn.subscribed.clear()
                conn.subscribed += subs
                emitBeforeReconnectAnswer?.let { (ch, action) -> emitBeforeReconnectAnswer = null; emit(ch, action) }
                val chats = subs.filter { it.startsWith("ahp-chat:") }.toSet()
                val unauthenticated = reconnectDropsAuth && conn.authDropped
                if (reconnectDropsAuth) conn.authDropped = true
                buildJsonObject {
                    if (!reconnectOmitsServerSeq) put("serverSeq", serverSeq)
                    putJsonObject("_meta") {
                        putJsonObject("copilot.authChallenge") { put("challenge", "challenge-2") }
                    }
                    when (reconnectMode) {
                        "snapshot" -> {
                            put("type", "snapshot")
                            putJsonArray("snapshots") {
                                for (ch in subs) {
                                    val snap = (subscribeResult(ch)["snapshot"] as? JsonObject) ?: continue
                                    add(buildJsonObject {
                                        put("resource", ch)
                                        snap.forEach { (k, v) -> put(k, v) }
                                    })
                                }
                            }
                        }
                        else -> {
                            put("type", "replay")
                            val missing = when {
                                unauthenticated -> subs.filter { it != "ahp-root://" }.toSet()
                                reconnectMode == "missingChat" -> chats
                                else -> emptySet()
                            }
                            if (missing.isNotEmpty()) missingAnswers.incrementAndGet()
                            put("actions", JsonArray(actionLog.filter {
                                val ch = it["channel"]?.jsonPrimitive?.contentOrNull
                                ch in subs && ch !in missing && (it["serverSeq"]?.jsonPrimitive?.longOrNull ?: 0L) > last
                            }))
                            putJsonArray("missing") { missing.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                }
            }
            "unsubscribe" -> {
                params["channel"]?.jsonPrimitive?.contentOrNull?.let { conn.subscribed -= it }
                buildJsonObject {}
            }
            "fetchTurns" -> {
                // Like the CLI: answer empty and deliver the page as a chat/turnsLoaded action, followed by an
                // action that refers to one of the loaded turns.
                val chat = params["channel"]?.jsonPrimitive?.contentOrNull
                val session = sessions.values.firstOrNull { it.chatUri == chat }
                if (session != null && chat != null) {
                    val older = session.olderTurns.toList()
                    afterAnswerOnce = {
                        emitBatch(chat, listOf(
                            buildJsonObject { put("type", "chat/turnsLoaded"); put("turns", JsonArray(older)) },
                            buildJsonObject {
                                put("type", "chat/turnCancelled")
                                put("turnId", older.first()["id"]!!.jsonPrimitive.content)
                            }
                        ))
                    }
                }
                buildJsonObject {}
            }
            "listSessions" -> buildJsonObject {
                putJsonArray("items") { add(buildJsonObject { put("resource", sessionUri) }) }
            }
            else -> buildJsonObject {}
        }
        if (method == "reconnect" && result is JsonObject) {
            val seqs = (result["actions"] as? JsonArray)?.map { (it as JsonObject)["serverSeq"] }
            trace("${conn.connectionId} -> reconnect ${result["type"]} actions=$seqs missing=${result["missing"]}")
        }
        if (method == "subscribe" && result is JsonObject) {
            trace("${conn.connectionId} -> subscribe fromSeq=${(result["snapshot"] as? JsonObject)?.get("fromSeq")}")
        }
        val answer = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
        val delay = answerDelay?.invoke(method, params)
        if (delay == null) {
            sendRpc(conn, answer)
            afterAnswer?.invoke(method, params)
            afterAnswerOnce?.let { afterAnswerOnce = null; it() }
        } else {
            Thread {
                Thread.sleep(delay)
                sendRpc(conn, answer)
            }.apply { isDaemon = true }.start()
        }
    }

    /** `createTerminal` params by channel. */
    val createdTerminals = ConcurrentHashMap<String, JsonObject>()
    /** Title a created shell has already set when the client subscribes to it (null: terminals have no snapshot). */
    @Volatile var terminalTitleAtSubscribe: String? = null

    private fun subscribeResult(channel: String?): JsonObject {
        val bySession = sessions[channel]
        val byChat = sessions.values.firstOrNull { it.chatUri == channel }
        val terminal = channel?.let { createdTerminals[it] }
        val terminalTitle = terminalTitleAtSubscribe
        return when {
            terminal != null && terminalTitle != null -> buildJsonObject {
                putJsonObject("snapshot") {
                    put("fromSeq", serverSeq)
                    putJsonObject("state") {
                        put("title", terminalTitle)
                        terminal["claim"]?.let { put("claim", it) }
                        putJsonArray("content") {}
                        putJsonObject("lifecycle") { put("status", "running") }
                    }
                }
            }
            bySession != null -> buildJsonObject {
                putJsonObject("snapshot") {
                    put("fromSeq", serverSeq)
                    putJsonObject("state") {
                        put("title", bySession.title)
                        putJsonArray("chats") { add(buildJsonObject { put("resource", bySession.chatUri) }) }
                    }
                }
            }
            channel?.startsWith("ahp-changeset:") == true -> buildJsonObject {
                putJsonObject("snapshot") {
                    put("fromSeq", serverSeq)
                    putJsonObject("state") {
                        put("status", "computing")
                        putJsonArray("files") {}
                    }
                }
            }
            byChat != null -> buildJsonObject {
                putJsonObject("snapshot") {
                    put("fromSeq", serverSeq - chatFromSeqLag)
                    putJsonObject("state") {
                        put("turns", JsonArray(byChat.turns.toList() + byChat.tracked.filter { it.ended }.map(::trackedJson)))
                        byChat.tracked.firstOrNull { !it.ended }?.let { put("activeTurn", trackedJson(it)) }
                        if (byChat.pending.isNotEmpty()) {
                            byChat.pending.firstOrNull { it.kind == "steering" }?.let { put("steeringMessage", pendingJson(it)) }
                            putJsonArray("queuedMessages") { byChat.pending.filter { it.kind != "steering" }.forEach { add(pendingJson(it)) } }
                        }
                        if (byChat.olderTurns.isNotEmpty()) put("turnsNextCursor", "older-1")
                    }
                }
            }
            else -> buildJsonObject {}
        }
    }

    private fun handleClientAction(params: JsonObject) {
        val action = params["action"] as? JsonObject ?: return
        val type = action["type"]?.jsonPrimitive?.contentOrNull
        val channel = params["channel"]?.jsonPrimitive?.contentOrNull ?: return
        val origin = buildJsonObject {
            put("clientId", "client-${clientCounter.get()}")
            params["clientSeq"]?.let { put("clientSeq", it) }
        }
        if (validateClientActions && trackChatState) {
            val (rejection, turnId) = synchronized(lock) { judgeClientAction(channel, action) }
            fun str(k: String) = action[k]?.jsonPrimitive?.contentOrNull
            val key = when (type) {
                "chat/turnStarted", "chat/turnCancelled" -> str("turnId")
                "chat/pendingMessageSet", "chat/pendingMessageRemoved" -> str("id")
                "chat/toolCallConfirmed" -> str("toolCallId")
                "chat/inputCompleted" -> str("requestId")
                "chat/draftChanged" -> (action["draft"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                "chat/queuedMessagesReordered" -> (action["order"] as? JsonArray)?.joinToString(",") { it.jsonPrimitive.content }
                else -> null
            }
            val text = (action["message"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            clientActions += ClientActionArrival(channel, type.orEmpty(), key, text, turnId, rejection)
            trace("client ${clientActions.last()}")
            if (rejection != null) {
                val reject = {
                    notify("dispatchAction", buildJsonObject {
                        put("channel", channel)
                        put("serverSeq", ++serverSeq)
                        put("action", action)
                        put("origin", origin)
                        put("rejectionReason", rejection)
                    })
                }
                val delayMs = rejectionDelayMs
                if (delayMs > 0L) Thread { Thread.sleep(delayMs); reject() }.apply { isDaemon = true }.start() else reject()
                return
            }
        }
        if (type in rejectActionTypes) {
            val reject = {
                notify("dispatchAction", buildJsonObject {
                    put("channel", channel)
                    put("serverSeq", ++serverSeq)
                    put("action", action)
                    put("origin", origin)
                    put("rejectionReason", rejectionReason)
                })
            }
            val delayMs = rejectionDelayMs
            if (delayMs > 0L) Thread { Thread.sleep(delayMs); reject() }.start() else reject()
            return
        }
        emit(channel, action, origin)
    }

    /** Host-originated action on [channel] (e.g. streamed reply), delivered with the next serverSeq. */
    fun emit(channel: String, action: JsonObject, origin: JsonObject? = null) {
        // Like the real host, its own state follows what it announces (later snapshots carry the new title).
        if (action["type"]?.jsonPrimitive?.contentOrNull == "session/titleChanged") {
            sessions[channel]?.title = action["title"]?.jsonPrimitive?.contentOrNull ?: sessions[channel]!!.title
        }
        if (trackChatState) synchronized(lock) { emitLocked(channel, action, origin) } else emitLocked(channel, action, origin)
    }

    private fun emitLocked(channel: String, action: JsonObject, origin: JsonObject?) {
        val seq = synchronized(lock) { applyTracked(channel, action); ++serverSeq }
        val params = buildJsonObject {
            put("channel", channel)
            put("serverSeq", seq)
            put("action", action)
            if (origin != null) put("origin", origin)
        }
        actionLog += params
        if (deliverToAllSubscribed) {
            val targets = conns.values.filter { channel in it.subscribed }
            trace("emit #$seq ${channel.substringAfterLast('/')} ${action["type"]?.jsonPrimitive?.contentOrNull} -> ${targets.map { it.connectionId }}")
            val rpc = buildJsonObject { put("jsonrpc", "2.0"); put("method", "dispatchAction"); put("params", params) }
            targets.forEach { sendRpc(it, rpc) }
            return
        }
        val live = current?.subscribed?.contains(channel) == true
        trace("emit #$seq ${channel.substringAfterLast('/')} ${action["type"]?.jsonPrimitive?.contentOrNull} ${action["partId"] ?: action["toolCallId"] ?: (action["part"] as? JsonObject)?.get("id") ?: action["turnId"]}" +
            if (live) " -> ${current?.connectionId}${if (current?.socket == null) " (no socket)" else ""}" else " (not subscribed)")
        if (live) notify("dispatchAction", params)
    }

    /**
     * Several clients at once (a foreground client and background probes): host actions go to every relay connection
     * subscribed to their channel, not only the newest one ([current]), and a network loss drops all sockets.
     */
    @Volatile var deliverToAllSubscribed = false

    /** Several host actions in one AHP batch envelope. */
    fun emitBatch(channel: String, actions: List<JsonObject>) {
        if (trackChatState) synchronized(lock) { emitBatchLocked(channel, actions) } else emitBatchLocked(channel, actions)
    }

    private fun emitBatchLocked(channel: String, actions: List<JsonObject>) {
        val items = buildJsonArray {
            for (a in actions) {
                val seq = synchronized(lock) { applyTracked(channel, a); ++serverSeq }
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
        if (deliverToAllSubscribed) {
            val targets = conns.values.filter { channel in it.subscribed }
            trace("emitBatch ${actions.size} on ${channel.substringAfterLast('/')} up to #$serverSeq -> ${targets.map { it.connectionId }}")
            targets.forEach { relay(it, buildJsonObject { put("kind", "batch"); put("items", items) }) }
            return
        }
        // Like the real host, a tracking host only streams to connections subscribed to the chat.
        val live = current?.subscribed?.contains(channel) == true
        trace("emitBatch ${actions.size} on ${channel.substringAfterLast('/')} up to #$serverSeq${if (live) " -> ${current?.connectionId}" else " (not subscribed)"}")
        if (trackChatState && !live) return
        relay(current ?: return, buildJsonObject { put("kind", "batch"); put("items", items) })
    }

    /** The relay closes the client's connection (as when a replay exceeds its frame limit). */
    fun relayClose(reason: String = "连接已由宿主机关闭") {
        relay(current ?: return, buildJsonObject { put("kind", "closed"); put("reason", reason) })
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
        conn.sent += frame
        conn.socket?.send(frame)
    }

    /** Sends the last [count] delivered frames again with their original sequence ids (relay redelivery). */
    fun resendRecent(count: Int) = synchronized(lock) {
        sentFrames.takeLast(count).forEach { current?.socket?.send(it) }
    }

    /** Like [resendRecent], limited to frames the current connection carried (a relay never mixes connections). */
    fun resendRecentOnCurrent(count: Int) = synchronized(lock) {
        val conn = current ?: return
        conn.sent.takeLast(count).forEach { conn.socket?.send(it) }
    }

    /**
     * The host process restarted: sockets die, the relay forgets them, and the new process counts serverSeq from
     * scratch with an empty replay buffer (sessions and their transcripts survive on disk).
     */
    fun restart(): Pair<Long, List<JsonObject>> {
        dropConnection()
        forgetRelayConnections()
        return synchronized(lock) {
            // The old process's last seq and actions, taken atomically with the reset.
            val old = serverSeq to actionLog.toList()
            serverSeq = 0L
            actionLog.clear()
            restarted = true
            old
        }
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
        if (deliverToAllSubscribed) conns.values.forEach { c ->
            (c.socket as? okhttp3.internal.ws.RealWebSocket)?.failWebSocket(java.io.IOException("network lost"), null)
            c.socket = null
        }
        // Server-side sockets have no Call to cancel; failing the socket closes its streams without a close frame.
        (current?.socket as? okhttp3.internal.ws.RealWebSocket)?.failWebSocket(java.io.IOException("network lost"), null)
        current?.socket = null
    }

    /** The host process is gone: the relay still answers, but no JSON-RPC is answered or echoed. */
    @Volatile var hostDown = false

    private val blackholedSockets = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<WebSocket, Boolean>())

    /** The current socket's TCP connection died silently: whatever the client sends there gets no answer, not even a relay ack. */
    fun blackholeCurrentSocket() = synchronized(lock) {
        current?.socket?.let { blackholedSockets += it }
    }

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
