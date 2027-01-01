package io.github.rinceyuan.pilot.network

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import io.github.rinceyuan.pilot.data.TaskFeedChangeEvent
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Real-time Mission Control Task Feed WebSocket client (`GET /cmc_internal/api/agents/feed/connect`).
 * Emits [TaskFeedChangeEvent] whenever remote sessions or host states change so the Session List
 * stays live without manual pull-to-refresh.
 */
class TaskFeedClient(
    private val wsHttp: OkHttpClient,
    private val api: CmcApiClient,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val _events = MutableSharedFlow<TaskFeedChangeEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<TaskFeedChangeEvent> = _events.asSharedFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    /** Set when the feed stopped because GitHub rejected the token (HTTP 401); cleared by a new token. */
    private val _authFailed = MutableStateFlow(false)
    val authFailed: StateFlow<Boolean> = _authFailed.asStateFlow()
    @Volatile
    private var authFailedToken: String? = null

    @Volatile
    private var activeSocket: WebSocket? = null
    @Volatile
    private var manualReconnectRequested = false
    @Volatile
    private var backoffWake: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var loopJob: Job? = null
    private var currentToken: String? = null

    private suspend fun sleepOrWake(ms: Long): Boolean {
        val signal = kotlinx.coroutines.CompletableDeferred<Unit>()
        backoffWake = signal
        return try {
            if (manualReconnectRequested) {
                true
            } else {
                kotlinx.coroutines.withTimeoutOrNull(ms) { signal.await() } != null
            }
        } finally {
            if (backoffWake === signal) backoffWake = null
        }
    }

    /** The token was just accepted elsewhere (login, a successful REST refresh): allow the feed again. */
    fun onTokenValidated(scope: CoroutineScope, token: String) {
        if (authFailedToken != token) return
        authFailedToken = null
        _authFailed.value = false
        start(scope, token)
    }

    fun start(scope: CoroutineScope, token: String) {
        if (currentToken == token && loopJob?.isActive == true) return
        // A rejected token stays rejected; retrying only kept the radio busy (also while the screen is off).
        if (token == authFailedToken) return
        stop()
        _authFailed.value = false
        currentToken = token
        loopJob = scope.launch {
            var backoffMs = 3_000L
            while (isActive) {
                try {
                    val conn = api.connectTaskFeed(token)
                    val wsUrl = conn.url?.takeIf { it.isNotBlank() } ?: run {
                        val base = conn.wpsEndpoint?.takeIf { it.isNotBlank() }
                            ?: throw IllegalStateException("TaskFeed 未返回 WebSocket 地址")
                        val tok = conn.accessToken.orEmpty()
                        if (base.contains("access_token=") || tok.isBlank()) base
                        else {
                            val sep = if (base.contains("?")) "&" else "?"
                            "$base${sep}access_token=${URLEncoder.encode(tok, "UTF-8")}"
                        }
                    }
                    val refreshAfterMs = (conn.reconnectInMs ?: 420_000L).coerceIn(60_000L, 600_000L)
                    val startedAt = System.currentTimeMillis()
                    manualReconnectRequested = false
                    runSingleSocket(wsUrl, conn.subprotocol, refreshAfterMs)
                    val livedMs = System.currentTimeMillis() - startedAt
                    if (manualReconnectRequested || livedMs >= 5_000L) {
                        manualReconnectRequested = false
                        backoffMs = 3_000L
                    } else {
                        val woken = sleepOrWake(backoffMs)
                        if (woken) {
                            manualReconnectRequested = false
                            backoffMs = 3_000L
                        } else {
                            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (auth: CmcAuthException) {
                    _isConnected.value = false
                    if (auth.code == 401) {
                        Log.w("TaskFeed", "Feed stopped: token rejected (HTTP 401)")
                        authFailedToken = token
                        _authFailed.value = true
                        return@launch
                    }
                    // 403 (SSO / IP policy) may clear after a network change, which wakes this wait early.
                    Log.w("TaskFeed", "Feed forbidden (HTTP 403); retrying in 10 min")
                    if (sleepOrWake(10 * 60_000L)) manualReconnectRequested = false
                    backoffMs = 3_000L
                } catch (t: Throwable) {
                    Log.w("TaskFeed", "Feed connection error: ${t.message}")
                    _isConnected.value = false
                    val woken = sleepOrWake(backoffMs)
                    if (woken) {
                        manualReconnectRequested = false
                        backoffMs = 3_000L
                    } else {
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                    }
                }
            }
        }
    }

    private suspend fun runSingleSocket(wsUrl: String, subprotocol: String, refreshAfterMs: Long) {
        val request = Request.Builder()
            .url(wsUrl)
            .header("Sec-WebSocket-Protocol", subprotocol)
            .build()

        suspendCancellableCoroutine<Unit> { cont ->
            val done = AtomicBoolean(false)
            val refreshTimer = java.util.Timer("task-feed-refresh", true)
            fun finish() {
                if (done.compareAndSet(false, true)) {
                    refreshTimer.cancel()
                    _isConnected.value = false
                    if (cont.isActive) cont.resume(Unit)
                }
            }

            val ws = wsHttp.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeSocket = webSocket
                    _isConnected.value = true
                    Log.d("TaskFeed", "Connected to Mission Control TaskFeed")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    parseFeedFrame(text)?.let { ev -> _events.tryEmit(ev) }
                }

                // OkHttp reports a server close only here and waits for ours: without it onClosed never came and the
                // feed sat on a dead socket reporting connected until the ping timed out (~90 s of lost events).
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeSocket === webSocket) activeSocket = null
                    finish()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeSocket === webSocket) activeSocket = null
                    Log.w("TaskFeed", "Feed socket failed: ${t.message}")
                    finish()
                }
            })
            activeSocket = ws

            // Schedule graceful refresh before JWT expiry
            refreshTimer.schedule(object : java.util.TimerTask() {
                override fun run() {
                    runCatching { ws.close(1000, "token refresh") }
                }
            }, refreshAfterMs)

            cont.invokeOnCancellation {
                done.set(true)
                refreshTimer.cancel()
                runCatching { ws.cancel() }
                if (activeSocket === ws) activeSocket = null
                _isConnected.value = false
            }
        }
    }

    /**
     * Forces an immediate socket recycle or wakes an offline backoff sleep (e.g. after Wi-Fi <-> 5G handoff)
     * so the loop reconnects immediately on the new default network without waiting up to 30s.
     */
    fun reconnectNow() {
        manualReconnectRequested = true
        backoffWake?.complete(Unit)
        val ws = activeSocket ?: return
        activeSocket = null
        _isConnected.value = false
        runCatching { ws.cancel() }
    }

    internal fun parseFeedFrame(raw: String): TaskFeedChangeEvent? {
        val frame = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        if (frame["type"]?.jsonPrimitive?.contentOrNull != "message") return null
        val data = frame["data"] as? JsonObject ?: return null
        if (data["type"]?.jsonPrimitive?.contentOrNull != "task.changed") return null
        val task = data["task"] as? JsonObject ?: return null
        val taskId = task["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val envObj = task["environment"] as? JsonObject
        return TaskFeedChangeEvent(
            taskId = taskId,
            state = task["state"]?.jsonPrimitive?.contentOrNull,
            updatedAt = task["updated_at"]?.jsonPrimitive?.contentOrNull,
            archivedAt = task["archived_at"]?.jsonPrimitive?.contentOrNull,
            latestSessionId = task["latest_session_id"]?.jsonPrimitive?.contentOrNull,
            environmentId = envObj?.get("id")?.jsonPrimitive?.contentOrNull
        )
    }

    fun stop() {
        // An explicit stop (logout) ends the block; a later login may reuse the same, now valid token.
        authFailedToken = null
        _authFailed.value = false
        backoffWake?.cancel()
        backoffWake = null
        manualReconnectRequested = false
        loopJob?.cancel()
        loopJob = null
        currentToken = null
        runCatching { activeSocket?.close(1000, "stop") }
        activeSocket = null
        _isConnected.value = false
    }
}
