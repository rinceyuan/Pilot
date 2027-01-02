package io.github.rinceyuan.pilot.network

import android.util.Log
import io.github.rinceyuan.pilot.crypto.HpkeSealer
import io.github.rinceyuan.pilot.data.ActiveClientInfo
import io.github.rinceyuan.pilot.data.AutoModeResolution
import io.github.rinceyuan.pilot.data.AutoTierFailureNotice
import io.github.rinceyuan.pilot.data.AutopilotObjectiveInfo
import io.github.rinceyuan.pilot.data.BackgroundWorkItem
import io.github.rinceyuan.pilot.data.ChangesetContent
import io.github.rinceyuan.pilot.data.ChangesetDescriptor
import io.github.rinceyuan.pilot.data.ChangesetFileDiff
import io.github.rinceyuan.pilot.data.ChangesetViewerState
import io.github.rinceyuan.pilot.data.ChatCompletionItem
import io.github.rinceyuan.pilot.data.ChatInputAnswerPayload
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.CheckpointSummary
import io.github.rinceyuan.pilot.data.CompactionStatus
import io.github.rinceyuan.pilot.data.ConnectResponse
import io.github.rinceyuan.pilot.data.ConnectStepItem
import io.github.rinceyuan.pilot.data.ConnectStepState
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.ConnectionProgress
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.GitHubReferenceItem
import io.github.rinceyuan.pilot.data.McpServerInfo
import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.PendingImageAttachment
import io.github.rinceyuan.pilot.data.RemoteFileContent
import io.github.rinceyuan.pilot.data.RemoteProjectInfo
import io.github.rinceyuan.pilot.data.RemoteResourceEntry
import io.github.rinceyuan.pilot.data.SessionChangesSummary
import io.github.rinceyuan.pilot.data.SessionInputNeededAlert
import io.github.rinceyuan.pilot.data.SessionPlanState
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.SessionUsageInfo
import io.github.rinceyuan.pilot.data.ToolCallStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong


internal data class ResolvedModelSelection(
    val modelId: String?,
    val reasoningEffort: String?,
    val contextTier: String?,
    val providerId: String?
)

internal fun resolveModelSelectionFromTurns(
    turns: List<ChatTurn>,
    availableModels: List<ModelOption>,
    fallbackModelId: String?,
    fallbackEffort: String?,
    fallbackContextTier: String?,
    fallbackProviderId: String?,
    preferFallback: Boolean = false
): ResolvedModelSelection {
    // A null fallback model while pinned means the user explicitly picked "default model"
    if (preferFallback) {
        return ResolvedModelSelection(fallbackModelId, fallbackEffort, fallbackContextTier, fallbackProviderId)
    }
    // A turn the host rejected before any model ran (e.g. an unavailable provider/model pair) never took
    // effect; restoring its selection would make every later message fail the same way.
    val latestModelTurn = turns.lastOrNull { !it.modelId.isNullOrBlank() && !it.failedBeforeModelRan() }
    val modelId = latestModelTurn?.modelId ?: fallbackModelId
    val modelInfo = availableModels.firstOrNull { it.id == modelId }
    val rawEffort = latestModelTurn?.modelReasoningEffort ?: fallbackEffort
    val effort = rawEffort?.takeIf { e ->
        val allowed = modelInfo?.reasoningEfforts.orEmpty()
        allowed.isEmpty() || e in allowed
    }
    val rawTier = latestModelTurn?.modelContextTier ?: fallbackContextTier
    val tier = rawTier?.takeIf { t ->
        val allowed = modelInfo?.contextTiers.orEmpty()
        allowed.isEmpty() || t in allowed
    }
    val provider = latestModelTurn?.modelProviderId ?: fallbackProviderId
    return ResolvedModelSelection(
        modelId = modelId,
        reasoningEffort = effort,
        contextTier = tier,
        providerId = provider
    )
}

private fun ChatTurn.failedBeforeModelRan(): Boolean =
    state == "error" && parts.size <= 1 && parts.none { it is ChatPart.Reasoning || it is ChatPart.ToolCall }

internal fun AhpSessionClient.buildFullAttachProgress(hostLabel: String, includeCreate: Boolean = false): ConnectionProgress {
    val steps = buildList {
        add(ConnectStepItem("申请加密隧道", "向 GitHub 获取实时通道票据", ConnectStepState.ACTIVE))
        add(ConnectStepItem("建立实时通道", "连接宿主机 WebSocket 并加入频道"))
        add(ConnectStepItem("HPKE 加密校验", "端到端密钥握手与身份认证"))
        if (includeCreate) {
            add(ConnectStepItem("创建远程会话", "在宿主机初始化会话环境"))
        }
        add(ConnectStepItem("订阅会话状态", "读取工作目录、模型与配置"))
        add(ConnectStepItem("同步对话记录", "拉取实时对话快照"))
    }
    return ConnectionProgress(
        title = if (includeCreate) "正在 $hostLabel 创建新会话" else "正在连接 $hostLabel",
        steps = steps,
        startedAtMs = System.currentTimeMillis()
    )
}

internal fun AhpSessionClient.buildHotSwitchProgress(hostLabel: String, includeCreate: Boolean = false): ConnectionProgress {
    val steps = buildList {
        add(ConnectStepItem("复用加密通道", "沿用当前已认证连接", ConnectStepState.DONE))
        if (includeCreate) {
            add(ConnectStepItem("创建远程会话", "在宿主机初始化会话环境", ConnectStepState.ACTIVE))
            add(ConnectStepItem("订阅会话状态", "读取工作目录、模型与配置"))
        } else {
            add(ConnectStepItem("订阅会话状态", "读取工作目录、模型与配置", ConnectStepState.ACTIVE))
        }
        add(ConnectStepItem("同步对话记录", "拉取实时对话快照"))
    }
    return ConnectionProgress(
        title = if (includeCreate) "正在 $hostLabel 创建新会话" else "正在切换至 $hostLabel 会话",
        steps = steps,
        startedAtMs = System.currentTimeMillis()
    )
}

internal fun AhpSessionClient.buildFastReconnectProgress(hostLabel: String): ConnectionProgress = ConnectionProgress(
    title = "正在快速重连 $hostLabel",
    steps = listOf(
        ConnectStepItem("申请快速重连", "复用上次客户端会话", ConnectStepState.ACTIVE),
        ConnectStepItem("恢复实时通道", "重建 WebSocket 订阅"),
        ConnectStepItem("补齐增量状态", "同步断线期间的新消息")
    ),
    startedAtMs = System.currentTimeMillis()
)

/**
 * Runs a `reconnect` [block]; while it is still unanswered after a few seconds, the step explains why: the host is
 * most likely starting a dormant session's runtime (device: 10-20 s), and a reply can already be sent ahead.
 */
internal suspend fun <T> AhpSessionClient.withDormantSessionHint(
    hintText: String = "宿主机响应较慢，可能在唤醒休眠的会话（通常 10–20 秒），可先输入消息",
    block: suspend () -> T
): T {
    val hint = backfillScope.launch {
        kotlinx.coroutines.delay(DORMANT_SESSION_HINT_AFTER_MS)
        advanceStep("补齐增量状态", hintText)
    }
    try {
        return block()
    } finally {
        hint.cancel()
    }
}

internal const val DORMANT_SESSION_HINT_AFTER_MS = 3_000L

/** Host-wide seqs behind from which a hot replay says it is catching up (smaller ones answer within ~1 s). */
internal const val CATCH_UP_HINT_MIN_BACKLOG = 1_000L

internal const val REAUTH_TIMEOUT_MS = 25_000L

/** Adds [item] right before the step [before] unless the card already lists it (advanceStep ignores unlisted labels). */
internal fun AhpSessionClient.insertStepBefore(before: String, item: ConnectStepItem) {
    _state.update { s ->
        val steps = s.connectionProgress.steps
        val idx = steps.indexOfFirst { it.label == before }
        if (idx < 0 || steps.any { it.label == item.label }) s
        else s.copy(connectionProgress = s.connectionProgress.copy(steps = steps.toMutableList().apply { add(idx, item) }))
    }
}

internal fun AhpSessionClient.advanceStep(label: String, detail: String? = null) {
    _state.update { s ->
        val idx = s.connectionProgress.steps.indexOfFirst { it.label == label }
        if (idx >= 0) s.copy(connectionProgress = s.connectionProgress.activateStep(idx, detail))
        else s
    }
}

suspend fun AhpSessionClient.ensureConnected(
    token: String,
    env: EnvironmentInfo,
    forceReconnect: Boolean = false,
    keepConnectingPhase: Boolean = false,
    preserveProgressStep: Boolean = false,
    // Throwaway probes only call listSessions; skipping the root subscription avoids the ~40 KB root
    // snapshot (model catalogue with config schemas) in every probe's initialize response.
    subscribeRoot: Boolean = true
) = connectMutex.withLock {
    if (!forceReconnect && webSocket != null && connectedEnvId == env.id) return@withLock
    // Decided before this call sets CONNECTING itself: only an outer attach that already showed CONNECTING
    // still owns the phase. A chat in view that is not attached (e.g. Automations opened after a drop) must
    // end DISCONNECTED so auto-reconnect re-attaches it, not spin in CONNECTING or claim CONNECTED.
    val entryPhase = _state.value.phase
    val outerAttachInProgress = entryPhase == ConnectionPhase.CONNECTING && !_state.value.sessionUri.isNullOrBlank()
    val chatWasDown = entryPhase == ConnectionPhase.ERROR || entryPhase == ConnectionPhase.DISCONNECTED
    // A session opened while this (prewarm) handshake ran sets CONNECTING itself; that attach owns the phase.
    var setConnectingHere = false
    fun finalPhase(s: LiveSessionState): ConnectionPhase = when {
        keepConnectingPhase || outerAttachInProgress -> ConnectionPhase.CONNECTING
        !setConnectingHere && s.phase == ConnectionPhase.CONNECTING && !s.sessionUri.isNullOrBlank() -> ConnectionPhase.CONNECTING
        chatWasDown && !s.sessionUri.isNullOrBlank() && currentSessionUri == null -> ConnectionPhase.DISCONNECTED
        else -> ConnectionPhase.CONNECTED
    }
    if (!forceReconnect && restoreParkedConnection(env.id)) {
        _state.update {
            when (val phase = finalPhase(it)) {
                ConnectionPhase.CONNECTING -> it
                else -> it.copy(phase = phase, connectionProgress = ConnectionProgress(), errorMessage = null)
            }
        }
        return@withLock
    }

    lastSubscription = null
    // Keep the previous host's authenticated socket for a quick switch back instead of closing it.
    if (!forceReconnect && connectedEnvId != null && connectedEnvId != env.id) parkCurrentSocket()
    closeSocketInternal()
    lastSeenServerSeq.set(0L)
    if (!preserveProgressStep) {
        setConnectingHere = true
        _state.update { prev ->
            val progress = if (prev.connectionProgress.steps.any { it.label == "申请加密隧道" }) {
                prev.connectionProgress.activateStep(0)
            } else {
                buildFullAttachProgress(env.shortHostName)
            }
            prev.copy(
                phase = ConnectionPhase.CONNECTING,
                environmentName = env.name.ifBlank { env.hostname ?: env.id },
                connectionProgress = progress,
                errorMessage = null
            )
        }
    }

    val hpkeKey = env.findAuthHpkeKey()
        ?: throw IllegalStateException("在线宿主机未提供 HPKE 公钥，无法认证")

    if (!preserveProgressStep) advanceStep("申请加密隧道")
    val conn: ConnectResponse = api.connectEnvironment(token, env.id)
    var ws: WebSocket? = null
    try {
        if (!preserveProgressStep) advanceStep("建立实时通道")
        ws = openSocketAndJoinGroups(conn)

        // AHP v1.1.0 initialize handshake
        if (!preserveProgressStep) advanceStep("HPKE 加密校验", "初始化 AHP 协议...")
        val initParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("protocolVersions", buildJsonArray {
                add(JsonPrimitive("1.1.0"))
                add(JsonPrimitive("1.0.0"))
            })
            put("clientId", conn.clientId)
            putJsonObject("clientInfo") {
                put("name", "copilot-android")
                put("version", "1.0.1")
                put("title", "Copilot Android")
            }
            put("initialSubscriptions", buildJsonArray { if (subscribeRoot) add(JsonPrimitive("ahp-root://")) })
            put("locale", "zh-CN")
        }
        val initResult = rpcCall("initialize", initParams).jsonObject
        updateServerSeq(initResult["serverSeq"]?.jsonPrimitive?.longOrNull)
        noteHostSeqAtConnect(env.id, initResult["serverSeq"]?.jsonPrimitive?.longOrNull)
        val initActiveSessions = (initResult["snapshots"] as? JsonArray)
            ?.firstOrNull { (it as? JsonObject)?.get("resource")?.jsonPrimitive?.contentOrNull == "ahp-root://" }
            ?.let { ((it as? JsonObject)?.get("state") as? JsonObject)?.get("activeSessions") as? JsonArray }
            ?.let(AhpParser::parseActiveSessionUris)
        val models = AhpParser.parseAvailableModels(initResult)
        val defaultDir = AhpParser.normalizeRemoteDirectoryPath(
            initResult["defaultDirectory"]?.jsonPrimitive?.contentOrNull
        ).orEmpty()
        val initMeta = initResult["_meta"] as? JsonObject
        val keepAliveMs = initMeta?.get("copilot.keepAliveTimeoutMs")?.jsonPrimitive?.longOrNull
            ?.takeIf { it > 0L }
            ?: 60_000L
        val challenge = (initMeta?.get("copilot.authChallenge") as? JsonObject)
            ?.get("challenge")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("宿主机未返回 authChallenge")
        lastAuthChallenge = challenge

        // HPKE-sealed challenge-bound authenticate
        if (!preserveProgressStep) advanceStep("HPKE 加密校验", "完成端到端加密认证...")
        val sealedToken = HpkeSealer.sealAuthToken(
            keyId = hpkeKey.keyId,
            publicKeyBase64Url = hpkeKey.publicKey,
            challenge = challenge,
            oauthToken = token
        )
        val authParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("resource", "https://api.github.com")
            put("token", sealedToken)
        }
        rpcCall("authenticate", authParams)
        startAhpKeepAliveTimer(keepAliveMs)

        connectedEnvId = env.id
        lastReconnectEnvId = env.id
        lastReconnectClientId = conn.clientId
        lastAuthToken = token
        lastAuthEnv = env
        hostProfiles[env.id] = AhpSessionClient.HostProfile(models, defaultDir)
        val passiveWarning = if (conn.passive) {
            "当前连接为只读模式（passive），无法发送回复。请退出后粘贴电脑端 gh auth token 登录。"
        } else null
        _state.update {
            val nextHostMap = if (initActiveSessions != null) {
                it.hostActiveSessionUris + (env.id to initActiveSessions)
            } else it.hostActiveSessionUris
            val phase = finalPhase(it)
            val stillAttachingSession = phase == ConnectionPhase.CONNECTING
            it.copy(
                phase = phase,
                availableModels = models.ifEmpty { it.availableModels },
                defaultDirectory = defaultDir.ifBlank { it.defaultDirectory },
                localClientId = conn.clientId,
                hostActiveSessionUris = nextHostMap,
                connectionProgress = if (stillAttachingSession) it.connectionProgress else ConnectionProgress(),
                errorMessage = passiveWarning
            )
        }
    } catch (t: Throwable) {
        runCatching { ws?.close(1000, "handshake failed") }
        closeSocketInternal()
        if (t is kotlinx.coroutines.CancellationException) throw t
        _state.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                connectionProgress = ConnectionProgress(),
                errorMessage = "握手失败: ${t.message ?: "无法认证到宿主机"}"
            )
        }
        throw t
    }
}

/**
 * Records the host's serverSeq from a `reconnect` answer. A value below the seq we resumed from means the host
 * process restarted and counts from scratch: its replay buffer cannot hold what we missed (an empty "replay"
 * left a turn stuck half-streamed), and our seq must follow the new counter. Returns true in that case.
 */
internal fun AhpSessionClient.adoptHostSeqAfterReconnect(result: JsonObject, resumedFromSeq: Long, envId: String): Boolean {
    val hostSeq = result["serverSeq"]?.jsonPrimitive?.longOrNull ?: return false
    if (hostSeq < resumedFromSeq) {
        Log.w("AhpClient", "Host serverSeq went back ($resumedFromSeq -> $hostSeq): host restarted, reloading snapshots")
        onDiagEvent?.invoke("AhpPerf", "host restart detected seq $resumedFromSeq -> $hostSeq")
        lastSeenServerSeq.set(hostSeq)
        // Cached snapshots of this host carry the old process's seq; a later resume taking their max would jump
        // back to it and skip what the new process sent in between. Keep their turns, drop the seq (seq 0 =
        // no incremental replay from them).
        invalidateHostSeqs(envId)
        return true
    }
    updateServerSeq(hostSeq)
    return false
}

/**
 * Re-binds credentials after a successful `reconnect` RPC, which issued a fresh challenge in [reconnectResult]
 * (a token sealed with the previous one is rejected: -32011 "binds a challenge this connection did not issue",
 * probed on CLI 1.0.129), so authenticate cannot be pipelined behind reconnect.
 * The caller does not wait for it (device: 673 ms on average, on 73 of 76 attaches): the auth gap that `reconnect`
 * opened holds every other request and notification, including a fallback `subscribe`, until it is answered.
 * A failed one drops the socket like a lost connection so auto-reconnect rebuilds it.
 */
internal fun AhpSessionClient.reauthenticateAfterReconnect(
    token: String,
    env: EnvironmentInfo,
    reconnectResult: JsonObject,
    path: String
) {
    val hpkeKey = env.findAuthHpkeKey()
    val challenge = ((reconnectResult["_meta"] as? JsonObject)
        ?.get("copilot.authChallenge") as? JsonObject)
        ?.get("challenge")?.jsonPrimitive?.contentOrNull
        ?: lastAuthChallenge
    if (hpkeKey == null || challenge.isNullOrBlank()) {
        // No credentials to re-bind: nothing will close the auth gap that `reconnect` opened.
        closeAuthGap()
        return
    }
    val sealedToken = HpkeSealer.sealAuthToken(
        keyId = hpkeKey.keyId,
        publicKeyBase64Url = hpkeKey.publicKey,
        challenge = challenge,
        oauthToken = token
    )
    lastAuthChallenge = challenge
    val authWs = webSocket ?: run {
        // The socket is already gone: nothing can be authenticated, so fail what waits instead of expiring later.
        closeAuthGap(deliver = false)
        return
    }
    backfillScope.launch {
        val failure = runCatchingActive {
            rpcCall(
                "authenticate",
                buildJsonObject {
                    put("channel", "ahp-root://")
                    put("resource", "https://api.github.com")
                    put("token", sealedToken)
                },
                // A host still waking a large session answers late (device: 89 turns, a 15 s reconnect, then no
                // answer within 12 s): dropping the working socket then cost another 30 s of reconnects. A dead
                // socket is caught by its failure callback and the keep-alive long before this.
                timeoutMs = REAUTH_TIMEOUT_MS
            )
        }.exceptionOrNull() ?: return@launch
        // The attach already succeeded, so its failure path (which re-reads the host's keys before the next
        // reconnect, e.g. after a host restart with new keys) never runs: report it, or every retry fails alike.
        if (webSocket === authWs) onReauthFailed?.invoke()
        failCurrentSocket(authWs, "重新认证失败", "$path authenticate failed (${failure.message})")
    }
}

/**
 * Attempts AWPS fast reconnect (`/environments/{id}/reconnect?client_id=...`) + AHP `reconnect` RPC
 * with `lastSeenServerSeq` to replay missed deltas or apply fresh snapshots without a full HPKE round-trip.
 * Returns `true` if fast reconnect succeeded, or `false` to trigger standard full connect + subscribe.
 */
internal suspend fun AhpSessionClient.tryFastReconnect(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String,
    chatUri: String,
    fallbackTitle: String
): Boolean = connectMutex.withLock {
    // A prewarm of this host held the lock (it was still fetching its ticket, no socket yet, when this attach chose
    // this path): its fresh connection serves the hot path. Resuming here closed it and connected again (device:
    // 3-4 s waited, then the whole reconnect on top).
    if (webSocket != null && connectedEnvId == env.id) {
        onDiagEvent?.invoke("AhpPerf", "fast reconnect skipped: a prewarm just connected env=${env.id}")
        return@withLock false
    }
    val prevClientId = reconnectClientIdFor(env.id) ?: return@withLock false
    val idleMs = hostIdleMs(env.id, reconnectTickets[env.id]?.atMs ?: 0L)
    val idleMin = idleMs / 60_000
    val prevSeq = lastSeenServerSeq.get()
    if (prevSeq <= 0L) return@withLock false
    // Another host than the last authenticated one: its models and default directory come from its last
    // `initialize`, which this path skips. Without them the chat would show the previous host's.
    val crossHost = lastAuthEnv?.id != env.id
    val profile = hostProfiles[env.id]
    if (crossHost && profile == null) return@withLock false

    var ws: WebSocket? = null
    var gateToken: Long? = null
    try {
        closeSocketInternal()
        _state.update {
            it.copy(
                phase = ConnectionPhase.CONNECTING,
                environmentName = env.name.ifBlank { env.hostname ?: env.id },
                connectionProgress = buildFastReconnectProgress(env.shortHostName),
                errorMessage = null
            )
        }

        val conn = api.reconnectEnvironment(token, env.id, prevClientId)
        advanceStep("恢复实时通道")
        ws = openSocketAndJoinGroups(conn)

        advanceStep("补齐增量状态")
        gateToken = openReplayGate(setOf(sessionUri, chatUri))
        val reconnectParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("clientId", conn.clientId)
            put("lastSeenServerSeq", prevSeq)
            put("subscriptions", buildJsonArray {
                add(JsonPrimitive("ahp-root://"))
                add(JsonPrimitive(sessionUri))
                add(JsonPrimitive(chatUri))
            })
        }
        val result = withDormantSessionHint {
            rpcCall("reconnect", reconnectParams, timeoutMs = 15_000, maxWhileStreamingMs = RECONNECT_MAX_STREAMING_MS).jsonObject
        }
        val hostRestarted = adoptHostSeqAfterReconnect(result, prevSeq, env.id)
        // The reconnect answer carries no serverSeq; a snapshot from below prevSeq (this host's) is a restart. Taken
        // as the max (updateServerSeq), the old process's higher seq stayed and was cached as trusted.
        var restartSeenInSnapshot = false
        fun adoptSnapshotSeq(fromSeq: Long?) {
            if (fromSeq != null && fromSeq in 1 until prevSeq && !restartSeenInSnapshot) {
                restartSeenInSnapshot = true
                onDiagEvent?.invoke("AhpPerf", "host restart detected from a snapshot env=${env.id} seq $prevSeq -> $fromSeq")
                lastSeenServerSeq.set(fromSeq)
                invalidateHostSeqs(env.id)
            } else {
                updateServerSeq(fromSeq)
            }
        }
        connectedEnvId = env.id
        lastReconnectEnvId = env.id
        lastReconnectClientId = conn.clientId
        lastAuthToken = token
        lastAuthEnv = env
        currentSessionUri = sessionUri
        currentChatUri = chatUri
        if (crossHost && profile != null) {
            _state.update {
                it.copy(
                    availableModels = profile.availableModels.ifEmpty { it.availableModels },
                    defaultDirectory = profile.defaultDirectory.ifBlank { it.defaultDirectory }
                )
            }
        }

        val resultType = result["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        Log.d("AhpClient", "Fast reconnect succeeded: type=$resultType, prevSeq=$prevSeq, crossHost=$crossHost")
        val reconnectKeepAliveMs = (result["_meta"] as? JsonObject)
            ?.get("copilot.keepAliveTimeoutMs")?.jsonPrimitive?.longOrNull
            ?.takeIf { it > 0L }
            ?: lastKeepAliveTimeoutMs
        startAhpKeepAliveTimer(reconnectKeepAliveMs)

        // `reconnect` bumps the host connection generation and clears the previous generation's auth token.
        reauthenticateAfterReconnect(token, env, result, "fastReconnect")
        if (crossHost) refreshHostActiveSessionsInBackground(env.id)

        var appliedChatSnapshot = false
        when (resultType) {
            "replay" -> {
                val actions = (result["actions"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
                val reportedMissing = (result["missing"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .orEmpty()
                // After a host restart nothing since our seq can be replayed: reload both channels' snapshots.
                val missing = if (hostRestarted) (reportedMissing + sessionUri + chatUri).distinct() else reportedMissing
                if (chatUri in missing && shouldUseLightweightAttach(chatUri)) {
                    discardReplayGate(gateToken)
                    // The socket is open and authenticated: the caller's lightweight attach reuses it. Closing it
                    // redid the whole handshake (device: 3.2 s of a 21 s open). The same seq fails a hot replay too.
                    markHotReplayFailed(sessionUri, prevSeq)
                    onDiagEvent?.invoke(
                        "AhpPerf",
                        "fastReconnect fallback env=${env.id}: heavy chat missing from seq=$prevSeq (restart=$hostRestarted), keeping the socket"
                    )
                    return@withLock false
                }
                if (sessionUri !in missing && chatUri !in missing) {
                    releaseReplayGate(gateToken, actions)
                } else {
                    // Keep live actions held until the missing channels' snapshots are applied: released earlier
                    // they were applied to the old turns and then overwritten by the snapshot (seq already recorded).
                    actions.forEach { handleActionParams(it, bypassReplayGate = true) }
                    val snapshotFromSeq = HashMap<String, Long>()
                    if (sessionUri in missing) {
                        val snapResp = rpcCall("subscribe", buildJsonObject { put("channel", sessionUri) }, timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS, maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS).jsonObject
                        val snapObj = snapResp["snapshot"] as? JsonObject
                        val fromSeq = snapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull
                        adoptSnapshotSeq(fromSeq)
                        if (fromSeq != null) snapshotFromSeq[sessionUri] = fromSeq
                        (snapObj?.get("state") as? JsonObject)?.let { applySessionSnapshot(sessionUri, it, fallbackTitle) }
                    }
                    if (chatUri in missing) {
                        val snapResp = rpcCall(
                            "subscribe",
                            buildChatSubscribeParams(chatUri, maxTurns = FAST_RECONNECT_CHAT_MAX_TURNS),
                            timeoutMs = CHAT_SUBSCRIBE_TIMEOUT_MS,
                            maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS
                        ).jsonObject
                        val snapObj = snapResp["snapshot"] as? JsonObject
                        val fromSeq = snapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull
                        adoptSnapshotSeq(fromSeq)
                        if (fromSeq != null) snapshotFromSeq[chatUri] = fromSeq
                        (snapObj?.get("state") as? JsonObject)?.let {
                            applyChatSnapshot(chatUri, it)
                            appliedChatSnapshot = true
                        }
                    }
                    releaseReplayGate(gateToken) { held ->
                        val channel = held["channel"]?.jsonPrimitive?.contentOrNull
                        val floor = snapshotFromSeq[channel] ?: return@releaseReplayGate true
                        val seq = held["serverSeq"]?.jsonPrimitive?.longOrNull ?: return@releaseReplayGate true
                        seq > floor
                    }
                }
            }
            "snapshot" -> {
                val snapshots = result["snapshots"] as? JsonArray
                var gotSession = false
                var gotChat = false
                snapshots?.forEach { el ->
                    val sObj = el as? JsonObject ?: return@forEach
                    adoptSnapshotSeq(sObj["fromSeq"]?.jsonPrimitive?.longOrNull)
                    val res = sObj["resource"]?.jsonPrimitive?.contentOrNull
                    val stateObj = sObj["state"] as? JsonObject ?: return@forEach
                    when (res) {
                        sessionUri -> {
                            applySessionSnapshot(sessionUri, stateObj, fallbackTitle)
                            gotSession = true
                        }
                        chatUri -> {
                            applyChatSnapshot(chatUri, stateObj)
                            gotChat = true
                            appliedChatSnapshot = true
                        }
                    }
                }
                if (!gotSession || !gotChat) {
                    runCatching { ws.close(1000, "incomplete reconnect snapshot") }
                    closeSocketInternal()
                    return@withLock false
                }
                releaseReplayGate(gateToken, keepHeld = heldAfterReconnectSnapshots(result))
            }
            else -> {
                runCatching { ws.close(1000, "unknown reconnect response") }
                closeSocketInternal()
                return@withLock false
            }
        }

        val passiveWarning = if (conn.passive) {
            "当前连接为只读模式（passive），无法发送回复。请退出后粘贴电脑端 gh auth token 登录。"
        } else null
        lastSubscription = Subscription(env.id, sessionUri, chatUri)
        _state.update {
            val activeTurnId = it.turns.lastOrNull { t -> t.isActive }?.id
            val knownUnrecoverable = if (appliedChatSnapshot) {
                resolveUnrecoverableTurnFromSnapshot(sessionUri, it.turns)
            } else {
                unrecoverableStuckTurnBySession[sessionUri]
                    ?: activeTurnId?.takeIf { id -> id in unrecoverableStuckTurnIds }
            }
            it.copy(
                phase = ConnectionPhase.CONNECTED,
                sessionUri = sessionUri,
                chatUri = chatUri,
                localClientId = conn.clientId,
                stuckTurnId = knownUnrecoverable ?: if (appliedChatSnapshot) it.stuckTurnId?.takeIf { id -> id == activeTurnId } else it.stuckTurnId,
                unrecoverableStuckTurnId = knownUnrecoverable,
                connectionProgress = ConnectionProgress(),
                errorMessage = passiveWarning
            )
        }
        announceActiveClient(sessionUri)
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        runCatching { ws?.close(1000, "fast reconnect cancelled") }
        closeSocketInternal()
        throw ce
    } catch (t: Throwable) {
        Log.w("AhpClient", "Fast reconnect unavailable (${t.message}), falling back to full connect")
        onDiagEvent?.invoke("AhpPerf", "fastReconnect fallback env=${env.id} crossHost=$crossHost idle=${idleMin}min (${t.message?.take(80)})")
        // The host may no longer know this client id; the full connect records a fresh one.
        reconnectTickets.remove(env.id)
        noteResumeRefused(env.id, idleMs, t.message)
        runCatching { ws?.close(1000, "fast reconnect fallback") }
        closeSocketInternal()
        false
    } finally {
        gateToken?.let { discardReplayGate(it) }
    }
}

/**
 * Bypasses the host's 32 MiB full-snapshot transport ceiling when `chat/subscribe` closes the relay.
 * On an authenticated AHP connection (`initialize` + HPKE `authenticate`), calls `reconnect` with the
 * current `serverSeq` so the host enters `replay` mode (0-byte snapshot) for `ahp-chat`, then re-submits
 * `authenticate` for the bumped connection generation and backfills prior turns from cloud history while
 * preserving full live remote control.
 */
internal suspend fun AhpSessionClient.tryDeltaBypassForLargeChat(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String,
    chatUri: String,
    title: String,
    cwd: String,
    parsedMeta: AhpParser.ParsedSessionMeta,
    initialChangesets: List<ChangesetDescriptor>,
    initialActiveClients: List<ActiveClientInfo> = emptyList(),
    prevSeq: Long,
    passiveWarning: String?,
    historyTaskId: String? = null,
    reuseExistingConnection: Boolean = false,
    isConfirmedOversized: Boolean = true,
    // True once a full chat/subscribe already failed: a live-only attach beats an endless retry loop.
    acceptEmptyHistory: Boolean = false,
    // When the host's chat last changed (session snapshot `chats[].modifiedAt`), to detect a cloud history gap.
    hostChatModifiedAt: java.time.Instant? = null
): Boolean {
    if (prevSeq <= 0L) return false

    cancelHistoryBackfill()
    val taskId = historyTaskId?.takeIf { it.isNotBlank() }
        ?: sessionUri.removePrefix("ahp-session:/").trim()
    // Joins the download still running for this chat: an attach restarted before handing the history off (a
    // reconnect, a re-open) cancelled it and started over from 0 MB. A chat only estimated heavy falls back to
    // chat/subscribe when the first try fails inside the quick-history window, so its retries wait until then.
    // Known to have no cloud history in this process (404 or empty): the empty answer below takes the same branch.
    // The cached turns on screen are complete when the host's chat has not changed since they were cached: the
    // cloud history (device: 124 MB decoded, 14 s, for this chat after the host unloaded it) is then only loaded
    // when the user asks for older turns.
    val cachedComplete = hostChatModifiedAt != null && _state.value.let { s ->
        s.chatUri == chatUri && s.turns.isNotEmpty() &&
            getCachedSessionSnapshot(sessionUri)?.let { c ->
                // Only a snapshot taken from a live subscription (seq trusted) was complete when cached; a replay that
                // failed since dropped its seq but not that (device: hot replay error, then a 108 MB download).
                c.chatUri == chatUri && c.turns.isNotEmpty() && c.completeAtMs > 0L && c.turns.none { it.isActive } &&
                    c.completeAtMs - HOST_CLOCK_SKEW_MARGIN_MS >= hostChatModifiedAt.toEpochMilli()
            } == true
    }
    if (cachedComplete) onDiagEvent?.invoke("ChatPerf", "bypass history skipped chat=$chatUri: unchanged since cached")
    // The history saved after the last download is complete up to when it was saved: reused while the host's chat
    // has not changed since (device: a 2-turn chat downloaded 82 MB twice within 5 minutes).
    val savedHistory = if (!cachedComplete && hostChatModifiedAt != null) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { cloudHistoryDiskCache?.load(cloudHistoryCacheKey(chatUri)) }.getOrNull()
        }?.takeIf {
            it.turns.isNotEmpty() && it.turnsNextCursor != io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR &&
                it.cachedAtMs - HOST_CLOCK_SKEW_MARGIN_MS >= hostChatModifiedAt.toEpochMilli()
        }?.turns
    } else null
    if (savedHistory != null) onDiagEvent?.invoke("ChatPerf", "bypass history from disk chat=$chatUri turns=${savedHistory.size}")
    // On mobile data the cached turns stay on screen with a marked gap up to the live ones, loaded on a tap: the
    // whole cloud history was downloaded just to fill it (device: 66-108 MB decoded, ~10 MB on the wire, per open).
    // So does a chat whose last download added nothing to what the cache shows (its cloud export lags the host).
    val historyStale = cloudHistoryStale(chatUri)
    val deferLatest = !cachedComplete && savedHistory == null && !acceptEmptyHistory &&
        chatUri !in historyUnavailableChatUris && (historyDownloadsDeferred() || historyStale) &&
        _state.value.let { s -> s.chatUri == chatUri && s.turns.isNotEmpty() }
    if (deferLatest) onDiagEvent?.invoke("ChatPerf", "bypass history deferred chat=$chatUri: ${if (historyDownloadsDeferred()) "metered" else "last download added nothing"}, cached turns shown")
    val download = if (!cachedComplete && !deferLatest && savedHistory == null && taskId.isNotBlank() && chatUri !in historyUnavailableChatUris) {
        obtainCloudHistoryDownload(token, taskId, sessionUri, chatUri, retryAllowed = isConfirmedOversized || acceptEmptyHistory)
    } else null
    val historyDeferred: kotlinx.coroutines.Deferred<List<io.github.rinceyuan.pilot.data.ChatTurn>> =
        download?.result ?: kotlinx.coroutines.CompletableDeferred(savedHistory.orEmpty())
    // Only a real answer (empty, or HTTP 404) means the chat has no cloud history; a network / 5xx / auth
    // failure must not mark it unavailable for the whole process or clear its oversized marks.
    fun historyFetchFailed() = download?.failedOrCancelled == true
    // No cloud history (known from an earlier answer) and nothing cached: the bypass below could only end in its
    // "no cloud history" fallback to chat/subscribe, after a reconnect + authenticate (device: ~1.3 s) for nothing.
    if (download == null && savedHistory == null && !cachedComplete && !deferLatest && !isConfirmedOversized &&
        !acceptEmptyHistory && chatUri in historyUnavailableChatUris
    ) {
        onDiagEvent?.invoke("ChatPerf", "bypass skipped chat=$chatUri: no cloud history, subscribing")
        clearSnapshotBypassMarks(chatUri)
        return false
    }
    var gateToken: Long? = null

    return try {
        if (!reuseExistingConnection || webSocket == null || connectedEnvId != env.id) {
            // Re-establish a fresh authenticated AHP connection (initialize + HPKE authenticate) so
            // backend.require_auth succeeds when reconnect validates non-root subscriptions (ahp-session/ahp-chat).
            ensureConnected(
                token = token,
                env = env,
                forceReconnect = true,
                keepConnectingPhase = true,
                preserveProgressStep = true
            )
        }
        val activeClientId = lastReconnectClientId ?: return false
        val resumeSeq = maxOf(prevSeq, lastSeenServerSeq.get())
        gateToken = openReplayGate(setOf(sessionUri, chatUri))
        val preReconnectTurnIds = _state.value.turns.mapTo(HashSet()) { it.id }

        val reconnectParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("clientId", activeClientId)
            put("lastSeenServerSeq", resumeSeq)
            put("subscriptions", buildJsonArray {
                add(JsonPrimitive("ahp-root://"))
                add(JsonPrimitive(sessionUri))
                add(JsonPrimitive(chatUri))
            })
        }
        val result = rpcCall("reconnect", reconnectParams, timeoutMs = 15_000, maxWhileStreamingMs = RECONNECT_MAX_STREAMING_MS).jsonObject
        val resultType = result["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val missing = (result["missing"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        Log.d("AhpClient", "Delta-replay bypass result: type=$resultType, missing=$missing, resumeSeq=$resumeSeq, reused=$reuseExistingConnection")

        if (resultType != "replay" || chatUri in missing || adoptHostSeqAfterReconnect(result, resumeSeq, env.id)) {
            connectMutex.withLock { closeSocketInternal() }
            return false
        }

        // `reconnect` bumps the host connection generation and drops the prior generation's captured auth token.
        // Re-seal and re-submit `authenticate` immediately so subsequent RPCs (sendMessage, fetchTurns, setModel) work.
        val hpkeKey = env.findAuthHpkeKey()
        val reAuthChallenge = ((result["_meta"] as? JsonObject)
            ?.get("copilot.authChallenge") as? JsonObject)
            ?.get("challenge")?.jsonPrimitive?.contentOrNull
            ?: lastAuthChallenge
        if (hpkeKey != null && !reAuthChallenge.isNullOrBlank()) {
            val sealedToken = HpkeSealer.sealAuthToken(
                keyId = hpkeKey.keyId,
                publicKeyBase64Url = hpkeKey.publicKey,
                challenge = reAuthChallenge,
                oauthToken = token
            )
            rpcCall(
                "authenticate",
                buildJsonObject {
                    put("channel", "ahp-root://")
                    put("resource", "https://api.github.com")
                    put("token", sealedToken)
                },
                timeoutMs = 15_000
            )
            lastAuthChallenge = reAuthChallenge
        } else {
            // No credentials to re-bind: nothing will close the auth gap that `reconnect` opened.
            closeAuthGap()
        }

        updateServerSeq(result["serverSeq"]?.jsonPrimitive?.longOrNull)
        connectedEnvId = env.id
        lastReconnectEnvId = env.id
        lastReconnectClientId = activeClientId
        currentSessionUri = sessionUri
        currentChatUri = chatUri
        if (sessionUri in missing) {
            runCatchingActive {
                val snapResp = rpcCall("subscribe", buildJsonObject { put("channel", sessionUri) }, timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS, maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS).jsonObject
                updateServerSeq((snapResp["snapshot"] as? JsonObject)?.get("fromSeq")?.jsonPrimitive?.longOrNull)
            }
        }

        // Wait briefly for cloud history if it finishes fast; otherwise enter CONNECTED immediately so live
        // streaming and remote control are never blocked by multi-second cloud event downloads.
        advanceStep("同步对话记录", "实时通道已挂接，补齐云端历史...")
        val quickHistory = withTimeoutOrNull(1_500L) { historyDeferred.awaitHistory() }
        download?.retryAllowed?.set(true)

        if (currentSessionUri != sessionUri || currentChatUri != chatUri) {
            throw kotlinx.coroutines.CancellationException("会话已切换")
        }
        check(connectedEnvId == env.id) { "补齐历史期间实时连接已断开" }

        val expectedSub = Subscription(env.id, sessionUri, chatUri)
        val initialHistory = quickHistory.orEmpty()
        // No host-side fallback here: per the AHP chat-channel spec `fetchTurns` needs the snapshot's
        // turnsNextCursor (and replies via chat/turnsLoaded), which this path never receives.
        // Turns already in state (snapshot-cache preview or an earlier attach) are all pre-reconnect turns
        // that mergeDeltaBypassTurns drops, so they do not count as history here.
        val historyFailed = quickHistory != null && initialHistory.isEmpty() && historyFetchFailed()
        if (historyFailed) {
            if (!isConfirmedOversized && !acceptEmptyHistory) {
                // Only heuristically heavy: a normal chat/subscribe still works, and a transient failure must
                // not mark the history unavailable or clear the oversized marks.
                Log.w("AhpClient", "Lightweight attach for $chatUri: cloud history fetch failed; falling back to chat/subscribe")
                return false
            }
            Log.w("AhpClient", "Lightweight attach for $chatUri continues live-only; cloud history fetch failed")
        } else if (cachedComplete || deferLatest) {
            // Nothing was downloaded: says nothing about the cloud history.
        } else if (quickHistory != null && initialHistory.isEmpty()) {
            markHistoryUnavailable(chatUri)
            if (!isConfirmedOversized && !acceptEmptyHistory) {
                Log.w(
                    "AhpClient",
                    "Lightweight attach for $chatUri has no cloud history; clearing bypass marks to retry normal chat/subscribe"
                )
                clearSnapshotBypassMarks(chatUri)
                return false
            }
            Log.w("AhpClient", "Lightweight attach for $chatUri continues live-only without history")
        }
        // acceptEmptyHistory: chat/subscribe already failed, so falling back to it again would loop.
        if (!cachedComplete && !deferLatest && !isConfirmedOversized && !acceptEmptyHistory && chatUri !in cloudGapTooLargeChatUris && cloudHistoryMissesHostTurns(initialHistory, hostChatModifiedAt)) {
            // Device: a NAS session resumed by the CLI never exported its last two turns to the cloud; the phone
            // showed the chat without them even after a reload. The host snapshot has them.
            Log.w("AhpClient", "Cloud history for $chatUri ends before the host's last turn; using chat/subscribe")
            markCloudHistoryIncomplete(chatUri)
            clearSnapshotBypassMarks(chatUri)
            return false
        }
        if (initialHistory.isNotEmpty()) {
            markHistorySettled(chatUri)
        }
        if (download != null && quickHistory != null) noteCloudHistoryDownloaded(chatUri, sessionUri, initialHistory, preReconnectTurnIds)
        lastSubscription = expectedSub
        // The cloud has no history of this chat (404 or empty) and the host cannot send it (over 32 MiB).
        val noCloudHistory = quickHistory != null && initialHistory.isEmpty() && !historyFailed && !cachedComplete && !deferLatest
        _state.update { s ->
            // A failed fetch keeps the cached turns, and so does a chat without cloud history: dropped, the chat
            // showed nothing at all, and its "retry" button loaded it the same way again (device: 25 cached turns
            // gone, then three 11 s reloads, each ending empty). The gap to the live turns stays marked.
            val keepCached = (quickHistory == null || historyFailed || cachedComplete || deferLatest || noCloudHistory) &&
                s.chatUri == chatUri && s.turns.isNotEmpty()
            val mergedTurns = if (keepCached) {
                s.turns
            } else {
                AhpParser.mergeDeltaBypassTurns(
                    historicalTurns = initialHistory,
                    currentStateTurns = s.turns,
                    preReconnectTurnIds = preReconnectTurnIds
                )
            }.map { t ->
                // This replay starts at the host's current seq, so a turn that ended meanwhile never gets its end
                // action and kept spinning (a cached snapshot restores running turns). One still running is marked
                // active again by its next action, which the replay gate holds until after this update.
                if (t.isActive && t.id in preReconnectTurnIds) t.copy(isActive = false) else t
            }
            val resolved = resolveModelSelectionFromTurns(
                turns = initialHistory.ifEmpty { mergedTurns },
                availableModels = s.availableModels,
                fallbackModelId = s.selectedModelId,
                fallbackEffort = s.selectedReasoningEffort,
                fallbackContextTier = s.selectedContextTier,
                fallbackProviderId = s.selectedProviderId,
                preferFallback = s.modelSelectionPinnedByUser
            )
            val knownUnrecoverable = unrecoverableStuckTurnBySession[sessionUri]
                ?: mergedTurns.lastOrNull { it.isActive }?.id?.takeIf { it in unrecoverableStuckTurnIds }
            s.copy(
                phase = ConnectionPhase.CONNECTED,
                sessionUri = sessionUri,
                chatUri = chatUri,
                sessionTitle = title,
                workingDirectory = cwd,
                turns = mergedTurns,
                turnsNextCursor = null,
                isLoadingOlderTurns = (quickHistory == null),
                isSyncingLatestTurns = quickHistory == null && mergedTurns.isNotEmpty(),
                isOversizedWithoutHistory = quickHistory != null && (mergedTurns.isEmpty() || noCloudHistory),
                historyBackfillMissing = historyFailed,
                cloudHistoryOnDemand = (cachedComplete || deferLatest) && chatUri !in historyUnavailableChatUris,
                unsyncedAfterTurnId = if (deferLatest || (noCloudHistory && keepCached)) mergedTurns.lastOrNull()?.id else null,
                cloudHistoryLag = if (deferLatest && historyStale) cloudHistoryLag(chatUri) else null,
                pendingMessages = emptyList(),
                stuckTurnId = knownUnrecoverable ?: s.stuckTurnId,
                unrecoverableStuckTurnId = knownUnrecoverable,
                selectedModelId = resolved.modelId,
                selectedReasoningEffort = resolved.reasoningEffort,
                selectedContextTier = resolved.contextTier,
                selectedProviderId = resolved.providerId,
                sessionMode = parsedMeta.mode,
                approvalMode = parsedMeta.approvalMode,
                effectiveApprovalMode = parsedMeta.effectiveApprovalMode,
                effectiveAutoTier = parsedMeta.effectiveAutoTier,
                usageInfo = parsedMeta.usageInfo,
                autoModeResolution = parsedMeta.autoModeResolution,
                autoTierFailure = parsedMeta.autoTierFailure,
                checkpoints = parsedMeta.checkpoints,
                githubReferences = parsedMeta.githubReferences,
                steeringConsumedNotice = null,
                remoteDraftText = null,
                changes = parsedMeta.changes,
                changesets = initialChangesets.also {
                    sessionChangesetDescriptors = it
                    chatChangesetDescriptors = emptyList()
                },
                mcpServers = parsedMeta.mcpServers,
                compaction = parsedMeta.compaction,
                activityStatus = parsedMeta.activityLabel,
                backgroundWork = emptyList(),
                backgroundTaskHintCount = parsedMeta.backgroundTaskHintCount,
                autopilotObjective = null,
                inputNeededAlerts = parsedMeta.inputNeeded,
                connectionProgress = ConnectionProgress(),
                projectionStoppedReason = parsedMeta.projectionStoppedReason,
                modelCallFailure = parsedMeta.modelCallFailure,
                activeClients = initialActiveClients,
                errorMessage = passiveWarning
            )
        }

        if (initialHistory.isNotEmpty()) persistCloudHistory(chatUri, _state.value.turns.takeLast(CLOUD_HISTORY_DISK_TURNS))
        val actions = result["actions"] as? JsonArray
        releaseReplayGate(gateToken, actions?.mapNotNull { it as? JsonObject }.orEmpty())
        // Recover existing queued/steering pending messages after 32MB delta-replay bypass
        runCatchingActive {
            val pendingRes = rpcCall(
                "extensions/readPendingMessages",
                buildJsonObject { put("channel", sessionUri) },
                timeoutMs = 6_000
            ).jsonObject
            val recovered = AhpParser.parseReadPendingMessagesResult(pendingRes)
            if (recovered.isNotEmpty()) {
                _state.update { s ->
                    if (s.sessionUri != sessionUri || s.chatUri != chatUri) return@update s
                    val existingIds = s.pendingMessages.mapTo(HashSet()) { it.id }
                    s.copy(pendingMessages = recovered + s.pendingMessages.filterNot { it.id in existingIds })
                }
            }
        }
        announceActiveClient(sessionUri)

        if (quickHistory == null) {
            val gen = historyBackfillGen.incrementAndGet()
            activeHistoryBackfillChatUri = chatUri
            activeHistoryBackfillJob = backfillScope.launch {
                try {
                    val historicalTurns = historyDeferred.awaitHistory()
                    if (historyBackfillGen.get() != gen || _state.value.sessionUri != sessionUri) return@launch
                    if (download != null) noteCloudHistoryDownloaded(chatUri, sessionUri, historicalTurns, preReconnectTurnIds)
                    if (!isConfirmedOversized && !acceptEmptyHistory && chatUri !in cloudGapTooLargeChatUris && cloudHistoryMissesHostTurns(historicalTurns, hostChatModifiedAt)) {
                        markCloudHistoryIncomplete(chatUri)
                        clearSnapshotBypassMarks(chatUri)
                        onCloudHistoryIncomplete?.invoke(chatUri)
                    }
                    if (historicalTurns.isNotEmpty()) {
                        markHistorySettled(chatUri)
                    } else if (!historyFetchFailed()) {
                        markHistoryUnavailable(chatUri)
                    }
                    _state.update { s ->
                        if (historyBackfillGen.get() != gen || s.sessionUri != sessionUri || s.chatUri != chatUri) {
                            return@update s
                        }
                        val merged = if (historicalTurns.isNotEmpty()) {
                            AhpParser.mergeDeltaBypassTurns(
                                historicalTurns = historicalTurns,
                                currentStateTurns = s.turns,
                                preReconnectTurnIds = preReconnectTurnIds
                            )
                        } else {
                            s.turns
                        }
                        val resolved = resolveModelSelectionFromTurns(
                            turns = if (s.selectedModelId != null) emptyList() else historicalTurns,
                            availableModels = s.availableModels,
                            fallbackModelId = s.selectedModelId,
                            fallbackEffort = s.selectedReasoningEffort,
                            fallbackContextTier = s.selectedContextTier,
                            fallbackProviderId = s.selectedProviderId,
                            preferFallback = s.modelSelectionPinnedByUser
                        )
                        s.copy(
                            turns = merged,
                            selectedModelId = resolved.modelId,
                            selectedReasoningEffort = resolved.reasoningEffort,
                            selectedContextTier = resolved.contextTier,
                            selectedProviderId = resolved.providerId,
                            isLoadingOlderTurns = false,
                            isSyncingLatestTurns = false,
                            isOversizedWithoutHistory = merged.isEmpty(),
                            historyBackfillMissing = historicalTurns.isEmpty() && historyFetchFailed()
                        )
                    }
                    Log.i("AhpClient", "Background cloud history backfill completed: merged ${historicalTurns.size} turns")
                    if (historicalTurns.isNotEmpty() && _state.value.chatUri == chatUri) {
                        persistCloudHistory(chatUri, _state.value.turns.takeLast(CLOUD_HISTORY_DISK_TURNS))
                    }
                } finally {
                    if (historyBackfillGen.get() == gen) {
                        activeHistoryBackfillJob = null
                        activeHistoryBackfillChatUri = null
                        _state.update { s ->
                            if (s.sessionUri == sessionUri && s.chatUri == chatUri && (s.isLoadingOlderTurns || s.isSyncingLatestTurns)) {
                                s.copy(isLoadingOlderTurns = false, isSyncingLatestTurns = false)
                            } else s
                        }
                    }
                }
            }
            Log.i("AhpClient", "Delta-replay bypass SUCCEEDED (instant live): ${actions?.size ?: 0} deltas applied, cloud history streaming in background")
        } else {
            Log.i("AhpClient", "Delta-replay bypass SUCCEEDED: live remote control active with ${initialHistory.size} cloud turns + ${actions?.size ?: 0} live deltas")
        }
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.w("AhpClient", "Delta-replay bypass failed (reused=$reuseExistingConnection): ${t.message}")
        connectMutex.withLock { closeSocketInternal() }
        if (reuseExistingConnection) {
            return tryDeltaBypassForLargeChat(
                token = token,
                env = env,
                sessionUri = sessionUri,
                chatUri = chatUri,
                title = title,
                cwd = cwd,
                parsedMeta = parsedMeta,
                initialChangesets = initialChangesets,
                initialActiveClients = initialActiveClients,
                prevSeq = prevSeq,
                passiveWarning = passiveWarning,
                historyTaskId = historyTaskId,
                reuseExistingConnection = false,
                isConfirmedOversized = isConfirmedOversized,
                acceptEmptyHistory = acceptEmptyHistory,
                hostChatModifiedAt = hostChatModifiedAt
            )
        }
        return false
    } finally {
        gateToken?.let { discardReplayGate(it) }
    }
}

/**
 * The snapshot cache is normally saved when the chat is left. After a large download that was too late: the process
 * died 3 min after a 23 MB catch-up and the next open downloaded the same 23 MB again from the old seq (device).
 */
internal fun AhpSessionClient.saveAfterLargeCatchUp(downloadedChars: Long) {
    if (downloadedChars < LARGE_CATCH_UP_CHARS) return
    runCatching { cacheCurrentSessionSnapshot() }
}

private const val LARGE_CATCH_UP_CHARS = 1_000_000L

/** Applies a `reconnect` result of type `snapshot`; false (nothing applied) unless it holds both channels. */
/**
 * Live actions held while a `reconnect` answered with full snapshots: those up to a snapshot's fromSeq are already in
 * it, and applied again they duplicated text (subscribe and the missing-channel path filter the same way).
 */
internal fun heldAfterReconnectSnapshots(result: JsonObject): (JsonObject) -> Boolean {
    val floors = (result["snapshots"] as? JsonArray).orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val res = o["resource"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val from = o["fromSeq"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
        res to from
    }.toMap()
    return { held ->
        val floor = floors[held["channel"]?.jsonPrimitive?.contentOrNull]
        val seq = held["serverSeq"]?.jsonPrimitive?.longOrNull
        floor == null || seq == null || seq > floor
    }
}

internal fun AhpSessionClient.applyReconnectSnapshots(
    result: JsonObject,
    sessionUri: String,
    chatUri: String,
    fallbackTitle: String
): Boolean {
    val byResource = (result["snapshots"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
        .associateBy { it["resource"]?.jsonPrimitive?.contentOrNull }
    val sessionSnap = byResource[sessionUri]?.takeIf { it["state"] is JsonObject } ?: return false
    val chatSnap = byResource[chatUri]?.takeIf { it["state"] is JsonObject } ?: return false
    for (snap in listOf(sessionSnap, chatSnap)) updateServerSeq(snap["fromSeq"]?.jsonPrimitive?.longOrNull)
    applySessionSnapshot(sessionUri, sessionSnap["state"] as JsonObject, fallbackTitle)
    applyChatSnapshot(chatUri, chatSnap["state"] as JsonObject)
    onDiagEvent?.invoke("AhpPerf", "hotIncremental applied reconnect snapshot turns=${_state.value.turns.size}")
    return true
}

internal fun AhpSessionClient.applySessionSnapshot(sessionUri: String, sessionState: JsonObject, fallbackTitle: String) {
    val title = io.github.rinceyuan.pilot.data.resolveBestSessionTitle(
        sessionState["title"]?.jsonPrimitive?.contentOrNull,
        fallbackTitle
    )
    val cwd = AhpParser.normalizeRemoteDirectoryPath(
        ((sessionState["_meta"] as? JsonObject)?.get("copilot.context") as? JsonObject)
            ?.get("cwd")?.jsonPrimitive?.contentOrNull
            ?: (sessionState["workingDirectories"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
    ).orEmpty()
    val parsedMeta = AhpParser.parseSessionMeta(sessionState)
    val changesets = AhpParser.parseChangesetDescriptors(sessionState["changesets"] as? JsonArray)
    if (changesets.isNotEmpty()) {
        sessionChangesetDescriptors = changesets
    }
    val mergedChangesets = AhpParser.mergeChangesetDescriptors(sessionChangesetDescriptors, chatChangesetDescriptors)
    val activeClients = AhpParser.parseActiveClients(sessionState["activeClients"] as? JsonArray)
    val lifecycle = (sessionState["lifecycle"] as? JsonPrimitive)?.contentOrNull?.lowercase()
    val creationError = ((sessionState["creationError"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
    val creationFailed = creationError != null || lifecycle?.contains("fail") == true
    _state.update { s ->
        val prevContentByNum = s.checkpoints.associate { it.number to it.content }
        val mergedCheckpoints = if (parsedMeta.checkpoints.isNotEmpty()) {
            parsedMeta.checkpoints.map { cp -> cp.copy(content = prevContentByNum[cp.number] ?: cp.content) }
        } else s.checkpoints
        s.copy(
            sessionUri = sessionUri,
            sessionTitle = title,
            workingDirectory = cwd.ifBlank { s.workingDirectory },
            sessionMode = parsedMeta.mode.ifBlank { s.sessionMode },
            approvalMode = parsedMeta.approvalMode.ifBlank { s.approvalMode },
            effectiveApprovalMode = parsedMeta.effectiveApprovalMode.ifBlank { s.effectiveApprovalMode },
            effectiveAutoTier = parsedMeta.effectiveAutoTier ?: s.effectiveAutoTier,
            usageInfo = parsedMeta.usageInfo ?: s.usageInfo,
            autoModeResolution = parsedMeta.autoModeResolution ?: s.autoModeResolution,
            autoTierFailure = parsedMeta.autoTierFailure ?: s.autoTierFailure,
            checkpoints = mergedCheckpoints,
            githubReferences = parsedMeta.githubReferences.ifEmpty { s.githubReferences },
            backgroundTaskHintCount = parsedMeta.backgroundTaskHintCount,
            inputNeededAlerts = parsedMeta.inputNeeded,
            changes = parsedMeta.changes ?: s.changes,
            changesets = if (mergedChangesets.isNotEmpty()) mergedChangesets else s.changesets,
            mcpServers = parsedMeta.mcpServers.ifEmpty { s.mcpServers },
            compaction = parsedMeta.compaction,
            activityStatus = parsedMeta.activityLabel.ifBlank {
                // A worktree / clone target is still being provisioned before the session accepts turns.
                when {
                    lifecycle == "creating" -> SESSION_PREPARING_LABEL
                    s.activityStatus == SESSION_PREPARING_LABEL -> ""
                    else -> s.activityStatus
                }
            },
            projectionStoppedReason = parsedMeta.projectionStoppedReason,
            modelCallFailure = parsedMeta.modelCallFailure,
            activeClients = if (activeClients.isNotEmpty()) activeClients else s.activeClients,
            errorMessage = if (creationFailed) "宿主机创建会话失败：${creationError ?: "未知原因"}" else s.errorMessage
        )
    }
}

internal const val SESSION_PREPARING_LABEL = "宿主机正在准备会话…"

internal fun AhpSessionClient.buildChatSubscribeParams(chatUri: String, maxTurns: Int = 20): JsonObject = buildJsonObject {
    put("channel", chatUri)
    putJsonObject("delivery") {
        put("maxLatencyMs", 80)
    }
    // CLI 1.0.129 parses view.turns (i64) but ignores it: 5, 10, 20, 0 and -5 all return every turn,
    // and flowControl.receive limits are ignored too. Snapshot size is bounded only by the caching paths.
    putJsonObject("view") {
        put("turns", maxTurns)
    }
}

internal fun AhpSessionClient.announceActiveClient(sessionUri: String) {
    val cid = currentClientId?.takeIf { it.isNotBlank() } ?: return
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", sessionUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "session/activeClientSet")
            putJsonObject("activeClient") {
                put("clientId", cid)
                put("displayName", "Copilot Android")
                put("tools", buildJsonArray {})
            }
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
    }
}

internal fun AhpSessionClient.withdrawActiveClient(sessionUri: String) {
    val cid = currentClientId?.takeIf { it.isNotBlank() } ?: return
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", sessionUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "session/activeClientRemoved")
            put("clientId", cid)
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
    }
}

internal fun AhpSessionClient.applyChatSnapshot(chatUri: String, chatState: JsonObject) {
    val turns = AhpParser.parseChatSnapshot(chatState)
    historySettledChatUris += chatUri
    noteHostSeenIds(turns.map { it.id } + AhpParser.parsePendingMessages(chatState).map { it.id })
    reconcileInteractionsWithSnapshot(turns)
    val chatChangesets = AhpParser.parseChangesetDescriptors(chatState["changesets"] as? JsonArray)
    if (chatChangesets.isNotEmpty() || chatState.containsKey("changesets")) {
        chatChangesetDescriptors = chatChangesets
    }
    val mergedChangesets = AhpParser.mergeChangesetDescriptors(sessionChangesetDescriptors, chatChangesetDescriptors)
    val pendingMessages = AhpParser.parsePendingMessages(chatState)
    val turnsNextCursor = chatState["turnsNextCursor"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
    val (chatActivityLabel, chatActivityCompacting) = AhpParser.parseActivitySignal(chatState["activity"])
    _state.update { s ->
        val resolved = resolveModelSelectionFromTurns(
            turns = turns,
            availableModels = s.availableModels,
            fallbackModelId = s.selectedModelId,
            fallbackEffort = s.selectedReasoningEffort,
            fallbackContextTier = s.selectedContextTier,
            fallbackProviderId = s.selectedProviderId,
            preferFallback = s.modelSelectionPinnedByUser
        )
        val resolvedCompaction = if (chatActivityCompacting == true && !s.compaction.isCompacting) {
            s.compaction.copy(isCompacting = true, detail = chatActivityLabel.ifBlank { s.compaction.detail })
        } else s.compaction
        s.copy(
            chatUri = chatUri,
            turns = turns,
            turnsNextCursor = turnsNextCursor,
            isLoadingOlderTurns = false,
            historyBackfillMissing = false,
            cloudHistoryOnDemand = false,
            isSyncingLatestTurns = false,
            unsyncedAfterTurnId = null,
            pendingMessages = pendingMessages,
            selectedModelId = resolved.modelId,
            selectedReasoningEffort = resolved.reasoningEffort,
            selectedContextTier = resolved.contextTier,
            selectedProviderId = resolved.providerId,
            compaction = resolvedCompaction,
            activityStatus = chatActivityLabel.ifBlank { s.activityStatus },
            changesets = if (mergedChangesets.isNotEmpty()) mergedChangesets else s.changesets
        )
    }
}

/** A 10+ MB history download over mobile data fails now and then; retry it before giving up. 404 is final. */
private suspend fun AhpSessionClient.fetchCloudHistoryWithRetry(
    token: String,
    taskId: String,
    sessionUri: String,
    chatUri: String,
    retryAllowed: () -> Boolean = { true }
): List<io.github.rinceyuan.pilot.data.ChatTurn> {
    var attempt = 0
    while (true) {
        try {
            return api.fetchHistoricalTaskTurns(token, taskId, historyProgressReporter(sessionUri, chatUri))
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = t.message.orEmpty()
            val final = msg.contains("HTTP 404") || msg.contains("HTTP 401") || msg.contains("HTTP 403")
            // Only Logcat had these: a tap that ended 9 s later with nothing left no cause in the diagnostics log (device).
            onDiagEvent?.invoke(
                "NetDiag",
                "history download failed task=${taskId.take(8)} attempt=${attempt + 1}: ${t.javaClass.simpleName} ${msg.take(120)}"
            )
            if (!retryAllowed() || final || attempt >= HISTORY_FETCH_RETRY_DELAYS_MS.size) throw t
            Log.w("AhpClient", "Cloud history download failed (attempt ${attempt + 1}), retrying: ${t.message}")
            kotlinx.coroutines.delay(HISTORY_FETCH_RETRY_DELAYS_MS[attempt++])
            val retry = attempt
            _state.update { s ->
                if (s.sessionUri == sessionUri) s.copy(historyBackfillBytes = 0L, historyBackfillRetry = retry) else s
            }
        }
    }
}

internal val HISTORY_FETCH_RETRY_DELAYS_MS = listOf(2_000L, 6_000L)

/** The cloud parser keeps the newest 80 turns; the saved copy keeps as many. */
internal const val CLOUD_HISTORY_DISK_TURNS = 80

/** Phone and host clocks are compared (cache time vs the host's chat modifiedAt); allow them to differ this much. */
internal const val HOST_CLOCK_SKEW_MARGIN_MS = 10_000L

internal class CloudHistoryDownload(
    val taskId: String,
    val sessionUri: String,
    val chatUri: String,
    val retryAllowed: java.util.concurrent.atomic.AtomicBoolean
) {
    /** Failed with something other than 404: the chat may well have history, it just did not arrive. */
    val failed = java.util.concurrent.atomic.AtomicBoolean(false)
    val notFound = java.util.concurrent.atomic.AtomicBoolean(false)
    lateinit var result: kotlinx.coroutines.Deferred<List<io.github.rinceyuan.pilot.data.ChatTurn>>

    val failedOrCancelled: Boolean get() = failed.get() || result.isCancelled
}

/**
 * The still running cloud history download of [chatUri], or a new one. It runs in backfillScope on its own:
 * cancelling an attach no longer cancels it; leaving the chat or loading its full snapshot does. A finished one
 * is never reused: the bypass merge drops on-screen turns missing from the history, so it must be fresh.
 */
internal fun AhpSessionClient.obtainCloudHistoryDownload(
    token: String,
    taskId: String,
    sessionUri: String,
    chatUri: String,
    retryAllowed: Boolean
): CloudHistoryDownload = synchronized(cloudHistoryLock) {
    cloudHistoryDownload?.let { cur ->
        if (cur.taskId == taskId && cur.chatUri == chatUri && cur.result.isActive) {
            if (retryAllowed) cur.retryAllowed.set(true)
            return@synchronized cur
        }
        cur.result.cancel()
    }
    val download = CloudHistoryDownload(taskId, sessionUri, chatUri, java.util.concurrent.atomic.AtomicBoolean(retryAllowed))
    _state.update { s ->
        if (s.sessionUri == sessionUri) s.copy(historyBackfillBytes = 0L, historyBackfillRetry = 0) else s
    }
    download.result = backfillScope.async {
        runCatchingActive { fetchCloudHistoryWithRetry(token, taskId, sessionUri, chatUri) { download.retryAllowed.get() } }
            .onFailure {
                Log.w("AhpClient", "Cloud history download failed for taskId=$taskId: ${it.message}")
                if (it.message?.contains("HTTP 404") == true) download.notFound.set(true) else download.failed.set(true)
            }
            .getOrDefault(emptyList())
    }
    cloudHistoryDownload = download
    download
}

/** Awaits a shared download; one cancelled by someone else (the user left the chat) yields no turns. */
private suspend fun kotlinx.coroutines.Deferred<List<io.github.rinceyuan.pilot.data.ChatTurn>>.awaitHistory():
    List<io.github.rinceyuan.pilot.data.ChatTurn> = try {
    await()
} catch (ce: kotlinx.coroutines.CancellationException) {
    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.let { if (!it.isActive) throw ce }
    if (isCancelled) emptyList() else throw ce
}

/** Loads the cloud history of the live chat on request, or again after it failed or was interrupted. */
fun AhpSessionClient.retryCloudHistoryBackfill(token: String, historyTaskId: String?) {
    val s = _state.value
    if (!s.historyBackfillMissing && !s.cloudHistoryOnDemand && s.unsyncedAfterTurnId == null) return
    val sessionUri = s.sessionUri ?: return
    val chatUri = s.chatUri ?: return
    // The failed job may still be finishing; ensureOversizedHistoryBackfill would just wait on it.
    cancelHistoryBackfill(clearBackfilled = false)
    // A tap must load even when this process settled the chat earlier (the bypass attach can still offer it).
    backfilledHistoryChatUri = null
    historySettledChatUris -= chatUri
    ensureOversizedHistoryBackfill(token, sessionUri, chatUri, historyTaskId, userRequested = true)
}

/** Loads the older turns of the live (lightweight) chat from the cloud; false when it has no cloud history. */
fun AhpSessionClient.requestCloudHistory(token: String, historyTaskId: String?): Boolean {
    val s = _state.value
    val sessionUri = s.sessionUri ?: return false
    val chatUri = s.chatUri ?: return false
    // A chat opened light for a big replay on mobile data is lightweight for this visit (its gap needs the cloud).
    val lightweight = chatUri in oversizedChatUris || chatUri in proactiveBypassChatUris || chatUri in slowSnapshotChatUris ||
        s.unsyncedAfterTurnId != null
    if (!lightweight || chatUri in historyUnavailableChatUris) return false
    cancelHistoryBackfill(clearBackfilled = false)
    backfilledHistoryChatUri = null
    historySettledChatUris -= chatUri
    ensureOversizedHistoryBackfill(token, sessionUri, chatUri, historyTaskId, userRequested = true)
    return true
}

/**
 * The saved cloud history of [chatUri] when it still joins the turns on screen: it shares a turn with them, or
 * reaches past the first of them. Older than that it would leave a gap, so the history is downloaded again.
 */
private fun loadJoiningCloudHistory(
    cache: io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache?,
    chatUri: String,
    current: List<io.github.rinceyuan.pilot.data.ChatTurn>
): List<io.github.rinceyuan.pilot.data.ChatTurn>? {
    // A copy over the file cap was saved with fewer turns (marked trimmed): the cloud has the full 80.
    val saved = cache?.load(cloudHistoryCacheKey(chatUri))
        ?.takeIf { it.turnsNextCursor != io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR }
        ?.turns?.takeIf { it.isNotEmpty() } ?: return null
    return saved.takeIf { cloudHistoryJoins(it, current) }
}

/**
 * Whether [history] covers the gap after turn [gapAfterId] in [current]: it holds the first turn after the gap (the
 * first live one), so every turn in between is in it too.
 */
internal fun cloudHistoryFillsGap(
    history: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    current: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    gapAfterId: String
): Boolean {
    val idx = current.indexOfFirst { it.id == gapAfterId }
    val firstAfter = current.getOrNull(idx + 1)?.takeIf { idx >= 0 } ?: return false
    return history.any { it.id == firstAfter.id }
}

/**
 * The gap card left after [history] arrived for a chat showing [current] with a gap after [gap]. Only a history holding
 * the first live turn after the gap fills it: a lagging cloud copy (all its turns already on screen) cleared the card
 * anyway and left the hole unmarked for good. With no turn after the gap yet nothing shows a hole, and a fresh download
 * ([fetched]) closes it as before.
 */
internal fun remainingUnsyncedGap(
    gap: String?,
    history: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    current: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    fetched: Boolean
): String? = gap?.takeUnless {
    history.isNotEmpty() && (cloudHistoryFillsGap(history, current, it) || (fetched && current.lastOrNull()?.id == it))
}

internal fun cloudHistoryJoins(
    saved: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    current: List<io.github.rinceyuan.pilot.data.ChatTurn>
): Boolean {
    if (saved.isEmpty()) return false
    if (current.isEmpty()) return true
    val savedIds = saved.mapTo(HashSet()) { it.id }
    if (current.any { it.id in savedIds }) return true
    val savedLast = saved.last().startedAt?.let(::parseHistoryInstant)
    val currentFirst = current.first().startedAt?.let(::parseHistoryInstant)
    return savedLast != null && currentFirst != null && !savedLast.isBefore(currentFirst)
}

private fun parseHistoryInstant(raw: String): java.time.Instant? =
    runCatching { java.time.Instant.parse(raw) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(raw).toInstant() }.getOrNull()

internal fun cloudHistoryCacheKey(chatUri: String) = "cloud-history:$chatUri"

/**
 * Cloud-history saves run one at a time, in the order they were requested. Each one merges with the copy on disk; run
 * side by side, a later save read the disk before an earlier, longer one had written and then replaced it (its newer
 * ticket wins), so the older turns the earlier one kept were lost (fuzz).
 */
private val cloudHistoryPersistDispatcher = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)

/** Saves the newest turns of a merged cloud history so the next open (or a restart) does not download it again. */
internal fun AhpSessionClient.persistCloudHistory(chatUri: String, turns: List<io.github.rinceyuan.pilot.data.ChatTurn>) {
    val cache = cloudHistoryDiskCache ?: return
    if (turns.isEmpty()) return
    val key = cloudHistoryCacheKey(chatUri)
    // A running turn is saved cut off: such a copy still serves older turns, but its time must not vouch for it
    // being complete (the bypass reuses a copy saved after the chat's modifiedAt, which a running turn leaves).
    val running = turns.any { it.isActive }
    val snapshot = CachedSessionSnapshot(
        sessionUri = key, chatUri = chatUri, envId = null, environmentName = "", sessionTitle = "",
        workingDirectory = "", turns = turns.map { if (it.isActive) it.copy(isActive = false) else it },
        turnsNextCursor = null, pendingMessages = emptyList(), selectedModelId = null, selectedReasoningEffort = null,
        selectedContextTier = null, selectedProviderId = null, sessionMode = "", approvalMode = "",
        effectiveApprovalMode = "", usageInfo = null, autoModeResolution = null, checkpoints = emptyList(),
        githubReferences = emptyList(), changes = null, changesets = emptyList(), mcpServers = emptyList(),
        isOversizedWithoutHistory = false,
        cachedAtMs = if (running) 0L else System.currentTimeMillis()
    )
    // Ticket and queue position taken together: the queue order is the ticket order.
    synchronized(cache) {
        val generation = cache.writeGeneration(key)
        backfillScope.launch(cloudHistoryPersistDispatcher) {
            runCatching {
                // Never shrinks: a list saved from a screen holding fewer turns (device: 49 saved turns replaced by the
                // 25 on screen) keeps the saved ones before its first turn.
                val saved = cache.load(key)?.turns.orEmpty()
                cache.save(snapshot.copy(turns = keepOlderSavedTurns(saved, snapshot.turns, CLOUD_HISTORY_DISK_TURNS)), generation)
            }
        }
    }
}

/** [fresh] with the [saved] turns that come before its first one (same chat, same ids), newest [cap] kept. */
internal fun keepOlderSavedTurns(
    saved: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    fresh: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    cap: Int
): List<io.github.rinceyuan.pilot.data.ChatTurn> {
    val first = fresh.firstOrNull()?.id ?: return fresh
    val at = saved.indexOfFirst { it.id == first }
    if (at <= 0) return fresh
    val freshIds = fresh.mapTo(HashSet()) { it.id }
    return (saved.subList(0, at).filter { it.id !in freshIds } + fresh).takeLast(cap)
}

private fun AhpSessionClient.historyProgressReporter(sessionUri: String, chatUri: String): (Long) -> Unit = { bytes ->
    _state.update { s ->
        // chatUri is still null while the bypass attach that started this download runs.
        if (s.sessionUri == sessionUri && (s.chatUri == null || s.chatUri == chatUri)) s.copy(historyBackfillBytes = bytes) else s
    }
}

/**
 * Ensures an oversized (>32 MiB) chat whose live connection was restored via AWPS native resume or
 * AHP fast reconnect still has its cloud history backfilled (preserving any in-flight backfill job
 * or launching a fresh backfill if none has succeeded yet).
 */
internal fun AhpSessionClient.ensureOversizedHistoryBackfill(
    token: String,
    sessionUri: String,
    chatUri: String,
    historyTaskId: String?,
    // The user asked for the older turns; otherwise only a chat with nothing to show on unmetered network downloads.
    userRequested: Boolean = false
) {
    // Chats only heuristically heavy (or slow once) also attach live-only; their interrupted backfill must resume too.
    val lightweight = chatUri in oversizedChatUris || chatUri in proactiveBypassChatUris || chatUri in slowSnapshotChatUris ||
        (_state.value.chatUri == chatUri && _state.value.unsyncedAfterTurnId != null)
    if (!lightweight || chatUri in historyUnavailableChatUris) {
        // Nothing to load: a tapped "load from the cloud" header would otherwise stay and do nothing.
        _state.update { s ->
            if (s.chatUri == chatUri && (s.cloudHistoryOnDemand || (userRequested && s.historyBackfillMissing))) {
                s.copy(cloudHistoryOnDemand = false, historyBackfillMissing = s.historyBackfillMissing && !userRequested)
            } else s
        }
        return
    }
    if (activeHistoryBackfillJob?.isActive == true && activeHistoryBackfillChatUri == chatUri) {
        _state.update { s ->
            if (s.sessionUri == sessionUri && s.chatUri == chatUri && !s.isLoadingOlderTurns) {
                s.copy(isLoadingOlderTurns = true)
            } else s
        }
        return
    }
    if (backfilledHistoryChatUri == chatUri && _state.value.turns.isNotEmpty()) return
    // A disk copy keeps only the newest turns; there the backfill still restores the older ones.
    val current = _state.value
    val diskTrimmed = current.turnsNextCursor == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR &&
        current.turns.size <= io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache.MAX_DISK_TURNS_PER_SESSION
    if (chatUri in historySettledChatUris && current.turns.isNotEmpty() && !diskTrimmed) {
        backfilledHistoryChatUri = chatUri
        return
    }

    val taskId = historyTaskId?.takeIf { it.isNotBlank() }
        ?: sessionUri.removePrefix("ahp-session:/").trim()
    if (taskId.isBlank()) return

    cancelHistoryBackfill(clearBackfilled = false)
    val gen = historyBackfillGen.incrementAndGet()
    activeHistoryBackfillChatUri = chatUri
    // Downloading only on request: the full cloud event stream is ~10 MB for a long chat and was fetched on every
    // open (device: 3.7 GB in 26 h). What the cache shows (plus the replay) is what the user usually reads.
    val autoDownload = userRequested || (current.turns.isEmpty() && !historyDownloadsDeferred())
    if (userRequested) {
        _state.update { s ->
            if (s.sessionUri == sessionUri && s.chatUri == chatUri) {
                s.copy(isLoadingOlderTurns = true, historyBackfillMissing = false, cloudHistoryOnDemand = false)
            } else s
        }
    }
    activeHistoryBackfillJob = backfillScope.launch {
        var download: CloudHistoryDownload? = null
        try {
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                loadJoiningCloudHistory(cloudHistoryDiskCache, chatUri, _state.value.turns)
            }
            // A tap on the gap downloads unless the saved copy already reaches past it (device: 25 MB for no new turn).
            val onScreen = _state.value
            val gapId = onScreen.unsyncedAfterTurnId
            val saved = if (userRequested && gapId != null && loaded != null &&
                !cloudHistoryFillsGap(loaded, onScreen.turns, gapId)
            ) null else loaded
            if (saved == null && !autoDownload) {
                _state.update { s ->
                    if (historyBackfillGen.get() != gen || s.sessionUri != sessionUri || s.chatUri != chatUri) return@update s
                    s.copy(
                        cloudHistoryOnDemand = true,
                        turnsNextCursor = s.turnsNextCursor.takeUnless { it == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR }
                    )
                }
                onDiagEvent?.invoke("ChatPerf", "backfill deferred chat=$chatUri turns=${current.turns.size} metered=${isMeteredNetwork()} deferred=${historyDownloadsDeferred()}")
                return@launch
            }
            if (saved == null) {
                _state.update { s ->
                    if (s.sessionUri == sessionUri && s.chatUri == chatUri) {
                        s.copy(isLoadingOlderTurns = true, historyBackfillMissing = false, cloudHistoryOnDemand = false)
                    } else s
                }
            }
            val fetched = saved == null
            val historicalTurns = saved ?: obtainCloudHistoryDownload(token, taskId, sessionUri, chatUri, retryAllowed = true)
                .also { download = it }.result.awaitHistory()
            val dl = download
            // A local-only session (no cloud task; the session id fallback 404s) has no history to fetch.
            val fetchFailed = dl?.failedOrCancelled == true
            if (fetchFailed && historicalTurns.isEmpty()) {
                onDiagEvent?.invoke(
                    "NetDiag",
                    "history download gave nothing chat=$chatUri: ${if (dl?.failed?.get() == true) "failed" else "cancelled"}"
                )
            }
            // An empty answer is final like a 404, as on the live-only attach (device: a chat whose cloud task has
            // no events re-requested it on every switch back); only a failed or cancelled download is retried.
            if (dl?.notFound?.get() == true || (historicalTurns.isEmpty() && !fetchFailed)) markHistoryUnavailable(chatUri)
            if (historyBackfillGen.get() != gen || _state.value.sessionUri != sessionUri) return@launch
            if (historicalTurns.isNotEmpty()) {
                markHistorySettled(chatUri)
            }
            if (fetched) noteCloudHistoryDownloaded(chatUri, sessionUri, historicalTurns)
            val before = _state.value.turns
            _state.update { s ->
                if (historyBackfillGen.get() != gen || s.sessionUri != sessionUri || s.chatUri != chatUri) {
                    return@update s
                }
                val merged = if (historicalTurns.isNotEmpty()) {
                    AhpParser.mergeDeltaBypassTurns(
                        historicalTurns = historicalTurns,
                        currentStateTurns = s.turns,
                        preReconnectTurnIds = emptySet()
                    )
                } else {
                    s.turns
                }
                val resolved = resolveModelSelectionFromTurns(
                    turns = if (s.selectedModelId != null) emptyList() else historicalTurns,
                    availableModels = s.availableModels,
                    fallbackModelId = s.selectedModelId,
                    fallbackEffort = s.selectedReasoningEffort,
                    fallbackContextTier = s.selectedContextTier,
                    fallbackProviderId = s.selectedProviderId,
                    preferFallback = s.modelSelectionPinnedByUser
                )
                s.copy(
                    turns = merged,
                    selectedModelId = resolved.modelId,
                    selectedReasoningEffort = resolved.reasoningEffort,
                    selectedContextTier = resolved.contextTier,
                    selectedProviderId = resolved.providerId,
                    isLoadingOlderTurns = false,
                    isOversizedWithoutHistory = merged.isEmpty(),
                    historyBackfillMissing = historicalTurns.isEmpty() && fetchFailed,
                    cloudHistoryOnDemand = false,
                    unsyncedAfterTurnId = remainingUnsyncedGap(s.unsyncedAfterTurnId, historicalTurns, s.turns, fetched),
                    turnsNextCursor = s.turnsNextCursor.takeUnless {
                        historicalTurns.isNotEmpty() && it == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR
                    }
                )
            }
            Log.i("AhpClient", "Post-reconnect cloud history backfill completed: merged ${historicalTurns.size} turns")
            val after = _state.value.turns
            if (historicalTurns.isNotEmpty() && _state.value.chatUri == chatUri) {
                // With the gap still open the merged list holds live turns from past the hole; saved, the next open
                // would read the first of them back as history and take the hole for filled.
                val keep = if (_state.value.unsyncedAfterTurnId != null) historicalTurns else after
                persistCloudHistory(chatUri, keep.takeLast(CLOUD_HISTORY_DISK_TURNS))
            }
            onDiagEvent?.invoke(
                "ChatPerf",
                "backfill merged chat=$chatUri source=${if (fetched) "cloud" else "disk"} hist=${historicalTurns.size} live=${before.size} -> turns=${after.size} " +
                    "histTail=${historicalTurns.takeLast(2).map { it.id.take(13) }} liveTail=${before.takeLast(2).map { it.id.take(21) }} tail=${after.takeLast(3).map { it.id.take(21) }}"
            )
        } finally {
            if (historyBackfillGen.get() == gen) {
                activeHistoryBackfillJob = null
                activeHistoryBackfillChatUri = null
                _state.update { s ->
                    if (s.sessionUri == sessionUri && s.chatUri == chatUri && s.isLoadingOlderTurns) {
                        s.copy(isLoadingOlderTurns = false)
                    } else s
                }
            }
        }
    }
}

/**
 * Switches the active subscription cleanly to a live session (`ahp-session:/<uuid>`).
 * When reconnecting to the same session, attempts AWPS fast reconnect first and falls back to full handshake.
 */
fun AhpSessionClient.prepareSessionTransition(
    sessionUri: String?,
    fallbackTitle: String
) {
    val current = _state.value
    val isSameSession = !sessionUri.isNullOrBlank() && current.sessionUri == sessionUri
    if (!isSameSession) {
        cacheCurrentSessionSnapshot()
        cancelHistoryBackfill()
        cancelCloudHistoryDownload()
    }
    val cached = if (!isSameSession) getCachedSessionSnapshot(sessionUri) else null
    _state.update { prev ->
        val stillSame = !sessionUri.isNullOrBlank() && prev.sessionUri == sessionUri
        val backfillInFlight = activeHistoryBackfillJob?.isActive == true &&
            !prev.chatUri.isNullOrBlank() &&
            activeHistoryBackfillChatUri == prev.chatUri
        if (stillSame && prev.turns.isNotEmpty()) {
            prev
        } else if (stillSame) {
            prev.copy(
                phase = ConnectionPhase.CONNECTING,
                sessionTitle = fallbackTitle,
                connectionProgress = buildFullAttachProgress(prev.environmentName.ifBlank { "宿主机" }),
                isLoadingOlderTurns = backfillInFlight,
                errorMessage = null
            )
        } else if (cached != null && cached.turns.isNotEmpty()) {
            val canHot = webSocket != null && connectedEnvId != null && connectedEnvId == cached.envId
            val hostLabel = cached.environmentName.ifBlank { prev.environmentName.ifBlank { "宿主机" } }
            val progress = if (canHot) buildHotSwitchProgress(hostLabel) else buildFullAttachProgress(hostLabel)
            prev.withRestoredSnapshot(
                cached = cached,
                phase = ConnectionPhase.CONNECTING,
                connectionProgress = progress
            )
        } else {
            prev.resetForSession(
                phase = ConnectionPhase.CONNECTING,
                sessionUri = sessionUri,
                sessionTitle = fallbackTitle,
                connectionProgress = buildFullAttachProgress(prev.environmentName.ifBlank { "宿主机" })
            )
        }
    }
}

fun AhpSessionClient.failSessionTransition(message: String) {
    _state.update { prev ->
        prev.copy(
            phase = ConnectionPhase.ERROR,
            connectionProgress = ConnectionProgress(),
            isLoadingOlderTurns = false,
            errorMessage = message
        )
    }
}

suspend fun AhpSessionClient.attachToSession(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String,
    fallbackTitle: String,
    forceReconnect: Boolean = false,
    historyTaskId: String? = null,
    preserveProgress: Boolean = false,
    // Skip AWPS/fast resume and the delta-replay shortcut so a live-only chat gets its full transcript
    reloadFullHistory: Boolean = false
) {
    try {
        attachToSessionImpl(token, env, sessionUri, fallbackTitle, forceReconnect, historyTaskId, preserveProgress, reloadFullHistory)
    } finally {
        // Prewarms of it wait only while it is being opened (cancelPrewarmProbe).
        notePrewarmOpenEnded(sessionUri)
    }
}

private suspend fun AhpSessionClient.attachToSessionImpl(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String,
    fallbackTitle: String,
    forceReconnect: Boolean,
    historyTaskId: String?,
    preserveProgress: Boolean,
    // Skip AWPS/fast resume and the delta-replay shortcut so a live-only chat gets its full transcript
    reloadFullHistory: Boolean
) {
    val attachStartMs = System.currentTimeMillis()
    if (cloudHistoryDownload?.let { it.sessionUri != sessionUri } == true) cancelCloudHistoryDownload()
    val previous = lastSubscription
    cancelPrewarmProbe(sessionUri)
    // Before choosing a path: without a live socket this host can still be resumed with a fast reconnect.
    connectMutex.withLock { dropSocketIfAuthLost() }
    val cachedBeforeUnsub = loadCachedSessionSnapshot(sessionUri)
    onDiagEvent?.invoke(
        "AhpPerf",
        "attach start session=$sessionUri force=$forceReconnect reloadFull=$reloadFullHistory " +
            "cachedTurns=${cachedBeforeUnsub?.turns?.size ?: 0} cachedSeq=${cachedBeforeUnsub?.lastServerSeq ?: 0L}"
    )
    val resumeChatUri = when {
        previous?.envId == env.id && previous.sessionUri == sessionUri -> previous.chatUri
        cachedBeforeUnsub?.canIncrementalReplayFor(env.id) == true -> cachedBeforeUnsub.chatUri
        else -> null
    }
    // Any host with a remembered client id can resume, not only the last one (see reconnectTickets).
    val hasMatchingResumeTarget = reconnectClientIdFor(env.id) != null && !resumeChatUri.isNullOrBlank()
    // A parked socket for this host is restored further down; a fast resume here would open a second
    // connection with the same client id while the parked one is still alive.
    val hasParkedForHost = hasParkedConnection(env.id) && connectedEnvId != env.id
    if (!hasParkedForHost && shouldAttemptFastResume(
            forceReconnect = forceReconnect,
            // Another host's authenticated socket (e.g. a session-list prewarm) does not serve this host. A socket
            // still in its handshake (no host yet) may be a prewarm of this very host: wait for it further down.
            hasLiveSocket = webSocket != null && (connectedEnvId == null || connectedEnvId == env.id),
            reloadFullHistory = reloadFullHistory,
            hasMatchingTarget = hasMatchingResumeTarget
        ) && resumeChatUri != null
    ) {
        // Keep that other host's socket for a quick switch back. Parking it first also stores its seq, which the
        // resume below replaces with this session's.
        if (webSocket != null && connectedEnvId != env.id) {
            connectMutex.withLock {
                val otherHost = connectedEnvId
                if (webSocket != null && otherHost != null && otherHost != env.id && !parkCurrentSocket()) closeSocketInternal()
            }
        }
        val sameAsPrevious = previous?.envId == env.id && previous.sessionUri == sessionUri
        // Restore cached turns first if the UI currently has no turns for this session,
        // so L1/L2 delta replay actions apply cleanly on top of the cached transcript. A resume from the cache's seq
        // (not the previous subscription's) needs exactly the cached turns as its base: the screen may show newer
        // ones (the cache kept an older trusted copy), and replaying onto them applied actions twice.
        // The cache holds only the last turns (MAX_CACHED_TURNS_PER_SESSION): compared whole, a long chat always
        // differed, and every resume cut the screen to them.
        val screenAheadOfCache = !sameAsPrevious && cachedBeforeUnsub != null &&
            _state.value.turns.takeLast(cachedBeforeUnsub.turns.size) != cachedBeforeUnsub.turns
        if (cachedBeforeUnsub != null && cachedBeforeUnsub.turns.isNotEmpty() &&
            (_state.value.sessionUri != sessionUri || _state.value.turns.isEmpty() || screenAheadOfCache)
        ) {
            _state.update { prev ->
                val restored = prev.withRestoredSnapshot(
                    cached = cachedBeforeUnsub,
                    phase = ConnectionPhase.CONNECTING,
                    environmentName = env.name.ifBlank { env.hostname ?: env.id },
                    connectionProgress = buildFastReconnectProgress(env.shortHostName)
                )
                // Older turns of this chat on screen (before the cached window) stay, with their paging cursor.
                val firstCached = cachedBeforeUnsub.turns.first().id
                val older = if (prev.sessionUri == sessionUri) {
                    prev.turns.indexOfFirst { it.id == firstCached }.takeIf { it > 0 }?.let { prev.turns.subList(0, it) }
                } else null
                if (older.isNullOrEmpty()) restored
                else restored.copy(turns = older + restored.turns, turnsNextCursor = prev.turnsNextCursor)
            }
        }
        // The old connection (and lastSeenServerSeq) belong to the previous subscription. For another cached
        // session AWPS resume would stay subscribed to the old channels, and resuming from the old session's seq
        // would skip this session's actions since its snapshot.
        if (sameAsPrevious && tryAwpsNativeResume(env, sessionUri, resumeChatUri)) {
            onDiagEvent?.invoke(
                "AhpPerf",
                "attach done session=$sessionUri path=awpsNativeResume totalMs=${System.currentTimeMillis() - attachStartMs} turns=${_state.value.turns.size}"
            )
            ensureOversizedHistoryBackfill(token, sessionUri, resumeChatUri, historyTaskId)
            return
        }
        val cachedSeq = cachedBeforeUnsub?.lastServerSeq ?: 0L
        val resumeSeq = resumeSeqBelowDropped(
            resumeChatUri,
            if (sameAsPrevious) maxOf(lastSeenServerSeq.get(), cachedSeq) else cachedSeq
        )
        if (resumeSeq > 0L) {
            lastSeenServerSeq.set(resumeSeq)
            if (tryFastReconnect(token, env, sessionUri, resumeChatUri, fallbackTitle)) {
                onDiagEvent?.invoke(
                    "AhpPerf",
                    "attach done session=$sessionUri path=fastReconnect totalMs=${System.currentTimeMillis() - attachStartMs} turns=${_state.value.turns.size}"
                )
                ensureOversizedHistoryBackfill(token, sessionUri, resumeChatUri, historyTaskId)
                return
            }
        }
    }

    unsubscribeCurrent()
    // Switching back to the host we just left: reuse its parked socket so the hot paths below apply.
    if (!forceReconnect && connectedEnvId != env.id && hasParkedConnection(env.id)) {
        connectMutex.withLock { restoreParkedConnection(env.id) }
    }
    // An attach left just before this one may only now have given up on its reconnect.
    connectMutex.withLock { dropSocketIfAuthLost() }
    val canHotSwitch = !forceReconnect && webSocket != null && connectedEnvId == env.id
    val cachedTarget = loadCachedSessionSnapshot(sessionUri)
    val skipReplay = hotReplayRecentlyFailed(sessionUri, cachedTarget?.lastServerSeq ?: 0L)
    if (skipReplay && cachedTarget?.canIncrementalReplayFor(env.id) == true) {
        onDiagEvent?.invoke("AhpPerf", "skip incremental replay for $sessionUri: it failed recently")
    }
    val canTryHotIncremental = canHotSwitch && !reloadFullHistory && !skipReplay && cachedTarget?.canIncrementalReplayFor(env.id) == true
    _state.update { prev ->
        val isSameSession = prev.sessionUri == sessionUri && prev.turns.isNotEmpty()
        val progress = if (preserveProgress && prev.connectionProgress.steps.isNotEmpty()) {
            prev.connectionProgress
        } else if (canTryHotIncremental) {
            buildFastReconnectProgress(env.shortHostName)
        } else if (canHotSwitch) {
            buildHotSwitchProgress(env.shortHostName)
        } else {
            buildFullAttachProgress(env.shortHostName)
        }
        val envLabel = env.name.ifBlank { env.hostname ?: env.id }
        if (isSameSession) {
            prev.copy(
                phase = ConnectionPhase.CONNECTING,
                environmentName = envLabel,
                connectionProgress = progress,
                errorMessage = null
            )
        } else if (cachedTarget != null && cachedTarget.turns.isNotEmpty()) {
            prev.withRestoredSnapshot(
                cached = cachedTarget,
                phase = ConnectionPhase.CONNECTING,
                environmentName = envLabel,
                connectionProgress = progress
            )
        } else {
            prev.resetForSession(
                phase = ConnectionPhase.CONNECTING,
                environmentName = envLabel,
                sessionUri = sessionUri,
                sessionTitle = fallbackTitle,
                connectionProgress = progress
            )
        }
    }

    val passiveWarningEarly = if (isPassiveConnection) {
        "当前连接为只读模式（passive），无法发送回复。请退出后粘贴电脑端 gh auth token 登录。"
    } else null
    if (canTryHotIncremental && cachedTarget != null) {
        if (tryHotIncrementalReplay(token, env, cachedTarget, passiveWarningEarly)) {
            noteReplayWentThrough(sessionUri, lastReplayBacklog)
            onDiagEvent?.invoke(
                "AhpPerf",
                "attach done session=$sessionUri path=hotIncremental totalMs=${System.currentTimeMillis() - attachStartMs} turns=${_state.value.turns.size} kb=${lastReplayChars / 1024}"
            )
            saveAfterLargeCatchUp(lastReplayChars)
            ensureOversizedHistoryBackfill(token, sessionUri, cachedTarget.chatUri!!, historyTaskId)
            return
        }
        // The subscribe that follows on this socket is not among the fast-reconnect steps: the card kept showing
        // "申请快速重连" (device: 4 s) or "补齐增量状态" (5 s) while it ran. A closed socket gets the full-connect steps.
        if (webSocket != null && connectedEnvId == env.id) {
            _state.update { s ->
                if (s.connectionProgress.steps.any { it.label == "订阅会话状态" }) s
                else s.copy(connectionProgress = buildHotSwitchProgress(env.shortHostName).copy(startedAtMs = s.connectionProgress.startedAtMs))
            }
        }
    }

    val connectStartMs = System.currentTimeMillis()
    ensureConnected(token, env, forceReconnect = forceReconnect, keepConnectingPhase = true)
    val connectMs = System.currentTimeMillis() - connectStartMs
    onDiagEvent?.invoke("AhpPerf", "ensureConnected session=$sessionUri ms=$connectMs hotSwitch=$canHotSwitch")

    val passiveWarning = if (isPassiveConnection) {
        "当前连接为只读模式（passive），无法发送回复。请退出后粘贴电脑端 gh auth token 登录。"
    } else null

    // The AWPS fast resume above only remembers the last host's client id. Switching back to a host we
    // left earlier lands here with a brand-new socket; host serverSeq survives reconnects, so replay just
    // the missed actions on top of the cached transcript before falling back to a full chat snapshot.
    // The authenticate inside ensureConnected cannot be skipped even though reconnect drops it again:
    // on an unauthenticated connection reconnect reports the session and chat channels as missing.
    // Read again: the handshake may just have found the host restarted and dropped the cached seq.
    val coldTarget = if (cachedTarget != null) loadCachedSessionSnapshot(sessionUri) else null
    if (!canTryHotIncremental && !reloadFullHistory && !skipReplay && coldTarget?.canIncrementalReplayFor(env.id) == true) {
        // The full-connect card has no catch-up step: the replay and its slow-host hints showed as the HPKE step
        // throughout (device: a cold replay still read "完成端到端加密认证" after authenticate had returned).
        insertStepBefore("订阅会话状态", ConnectStepItem("补齐增量状态", "同步断线期间的新消息"))
        val replayed = tryHotIncrementalReplay(token, env, coldTarget, passiveWarning)
        Log.i("AhpClient", "Cold-socket incremental replay for $sessionUri from seq=${coldTarget.lastServerSeq}: $replayed")
        if (replayed) {
            noteReplayWentThrough(sessionUri, lastReplayBacklog)
            onDiagEvent?.invoke(
                "AhpPerf",
                "attach done session=$sessionUri path=coldIncremental connectMs=$connectMs totalMs=${System.currentTimeMillis() - attachStartMs} turns=${_state.value.turns.size} kb=${lastReplayChars / 1024}"
            )
            saveAfterLargeCatchUp(lastReplayChars)
            ensureOversizedHistoryBackfill(token, sessionUri, coldTarget.chatUri!!, historyTaskId)
            return
        }
        // If tryHotIncrementalReplay closed a poisoned socket (e.g. reconnect timed out after bumping
        // host auth generation), establish a clean authenticated socket before falling back to subscribe.
        if (webSocket == null || connectedEnvId != env.id) {
            ensureConnected(token, env, forceReconnect = true, keepConnectingPhase = true)
        }
    }

    advanceStep("订阅会话状态")

    // Live actions arriving while the chat snapshot is fetched and parsed are held here; applied early they
    // were dropped (chat not current yet) or overwritten by the snapshot, while their serverSeq was recorded.
    var subscribeGate: Long? = null
    try {
        val sessionSnapResp = try {
            rpcCall("subscribe", buildJsonObject { put("channel", sessionUri) }, timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS, maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS).jsonObject
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!isSessionNotFoundRpcError(t.message)) throw t
            Log.w("AhpClient", "subscribe($sessionUri) returned not-found (${t.message}); hydrating via listSessions and retrying once")
            advanceStep("订阅会话状态", "同步宿主机活跃会话列表...")
            val hostSessions = runCatchingActive {
                rpcCall("listSessions", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 10_000).jsonObject
            }.getOrNull()
            val listedUris = AhpParser.parseActiveSessionUris(hostSessions?.get("items") as? JsonArray)
            if (hostSessions != null) {
                _state.update { s ->
                    s.copy(hostActiveSessionUris = s.hostActiveSessionUris + (env.id to listedUris))
                }
            }
            Log.d("AhpClient", "listSessions returned ${listedUris.size} item(s): $listedUris")
            // listSessions covers the whole host catalog (dormant sessions included). A session missing from it
            // cannot be resumed (host log: "resumeSession declined: no catalog entry"); the retry only cost ~2s.
            if (hostSessions != null && sessionUri !in listedUris) {
                throw SessionNotFoundOnHostException("宿主机上未找到该活跃会话 ($sessionUri)")
            }
            try {
                rpcCall("subscribe", buildJsonObject { put("channel", sessionUri) }, timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS, maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS).jsonObject
            } catch (ce2: kotlinx.coroutines.CancellationException) {
                throw ce2
            } catch (t2: Throwable) {
                if (isSessionNotFoundRpcError(t2.message)) {
                    throw SessionNotFoundOnHostException("宿主机上未找到该活跃会话 ($sessionUri)")
                }
                throw t2
            }
        }
        val sessionSnapObj = sessionSnapResp["snapshot"] as? JsonObject
        updateServerSeq(sessionSnapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull)
        var sessionState = sessionSnapObj?.get("state") as? JsonObject
            ?: throw IllegalStateException("订阅会话未返回快照")

        val sessionMetaKeys = (sessionState["_meta"] as? JsonObject)?.keys?.joinToString(",").orEmpty()
        Log.d("AhpClient", "sessionSnap keys=${sessionState.keys} _meta=[$sessionMetaKeys] activity=${sessionState["activity"]}")

        currentSessionUri = sessionUri
        fun titleOf(state: JsonObject) = io.github.rinceyuan.pilot.data.resolveBestSessionTitle(
            state["title"]?.jsonPrimitive?.contentOrNull,
            fallbackTitle
        )
        fun cwdOf(state: JsonObject) = AhpParser.normalizeRemoteDirectoryPath(
            ((state["_meta"] as? JsonObject)?.get("copilot.context") as? JsonObject)
                ?.get("cwd")?.jsonPrimitive?.contentOrNull
                ?: (state["workingDirectories"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
        ).orEmpty()
        var title = titleOf(sessionState)
        var cwd = cwdOf(sessionState)
        var parsedMeta = AhpParser.parseSessionMeta(sessionState)
        var initialChangesets = AhpParser.parseChangesetDescriptors(sessionState["changesets"] as? JsonArray)
        var initialActiveClients = AhpParser.parseActiveClients(sessionState["activeClients"] as? JsonArray)
        Log.d("AhpClient", "sessionSnap changesets=${sessionState["changesets"]?.toString()?.take(400)}")

        val chats = sessionState["chats"] as? JsonArray
        val chatUri = (chats?.firstOrNull() as? JsonObject)?.get("resource")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("会话中没有可用的 chat 通道")

        advanceStep("同步对话记录", "拉取最近对话快照...")
        var sessionFromSeq = sessionSnapObj["fromSeq"]?.jsonPrimitive?.longOrNull ?: lastSeenServerSeq.get()
        val proactivelyHeavy = isProactivelyHeavySession(
            usageInfo = parsedMeta.usageInfo,
            checkpointCount = parsedMeta.checkpoints.size,
            historyTaskId = historyTaskId
        )
        val hostChatModifiedAt = ((chats.firstOrNull() as? JsonObject)?.get("modifiedAt") as? JsonPrimitive)
            ?.contentOrNull?.let(::parseIsoInstantOrNull)
        val cloudHistoryIncomplete = chatUri in cloudHistoryIncompleteChatUris && chatUri !in definitiveOversizedChatUris
        // Its last replay was big and this is mobile data: open it light (cached turns, live ones, a marked gap).
        val bigReplayGap = bigReplayDeferred(sessionUri) && _state.value.let { it.sessionUri == sessionUri && it.turns.isNotEmpty() }
        val lightweightChat = shouldUseLightweightAttach(chatUri) || proactivelyHeavy
        if (!reloadFullHistory && !cloudHistoryIncomplete && (lightweightChat || bigReplayGap)) {
            Log.d(
                "AhpClient",
                "Using 0-byte delta-replay fast path for chat ($chatUri; cached=${shouldUseLightweightAttach(chatUri)}, proactivelyHeavy=$proactivelyHeavy, tokens=${parsedMeta.usageInfo?.currentTokens}, checkpoints=${parsedMeta.checkpoints.size})"
            )
            advanceStep("同步对话记录", "切换轻量实时通道...")
            val bypassed = tryDeltaBypassForLargeChat(
                token = token,
                env = env,
                sessionUri = sessionUri,
                chatUri = chatUri,
                title = title,
                cwd = cwd,
                parsedMeta = parsedMeta,
                initialChangesets = initialChangesets,
                initialActiveClients = initialActiveClients,
                prevSeq = sessionFromSeq,
                passiveWarning = passiveWarning,
                historyTaskId = historyTaskId,
                reuseExistingConnection = true,
                // Transient history failures never clear the marks (historyFetchFailed). A genuinely empty or 404
                // answer clears marks set by slow subscribes only, so those chats can recover, while a chat measured
                // over the relay limit keeps its mark instead of retrying a subscribe that must fail.
                isConfirmedOversized = chatUri in definitiveOversizedChatUris,
                hostChatModifiedAt = hostChatModifiedAt
            )
            if (bypassed) {
                // Only for this open on mobile data: on Wi-Fi the chat replays (or subscribes) as before.
                if (lightweightChat) proactiveBypassChatUris += chatUri
                return
            }
            // If direct delta bypass closed the socket (e.g. non-replay after host restart),
            // restore an authenticated socket before trying chat/subscribe.
            if (webSocket == null || connectedEnvId != env.id) {
                ensureConnected(
                    token = token,
                    env = env,
                    forceReconnect = true,
                    keepConnectingPhase = true,
                    preserveProgressStep = true
                )
            }
            // Re-subscribed either way, and its state used: the bypass's reconnect moved the seq past session actions
            // it then discarded (kept socket), and the first snapshot predates them (a rename meanwhile was lost).
            // Not swallowed: the chat subscribe below would still end CONNECTED with the session channel
            // unsubscribed and currentSessionUri null (title, pending messages, active clients all dropped).
            val resnap = rpcCall("subscribe", buildJsonObject { put("channel", sessionUri) }, timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS, maxWhileStreamingMs = CHAT_SUBSCRIBE_MAX_STREAMING_MS).jsonObject
            val resnapObj = resnap["snapshot"] as? JsonObject
            updateServerSeq(resnapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull)
            resnapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull?.let { sessionFromSeq = it }
            (resnapObj?.get("state") as? JsonObject)?.let { fresh ->
                sessionState = fresh
                title = titleOf(fresh)
                cwd = cwdOf(fresh)
                parsedMeta = AhpParser.parseSessionMeta(fresh)
                initialChangesets = AhpParser.parseChangesetDescriptors(fresh["changesets"] as? JsonArray)
                initialActiveClients = AhpParser.parseActiveClients(fresh["activeClients"] as? JsonArray)
            }
            currentSessionUri = sessionUri
        }
        subscribeGate = openReplayGate(setOf(sessionUri, chatUri))
        val chatSnapResp: JsonObject = try {
            val chatSubscribeSentAtMs = System.currentTimeMillis()
            val resp = rpcCall(
                "subscribe",
                buildChatSubscribeParams(chatUri, maxTurns = INITIAL_CHAT_MAX_TURNS),
                // An explicit "reload history" tap is worth a longer wait than an automatic attach.
                timeoutMs = if (reloadFullHistory) RELOAD_CHAT_SUBSCRIBE_TIMEOUT_MS else CHAT_SUBSCRIBE_TIMEOUT_MS,
                maxWhileStreamingMs = if (reloadFullHistory) RELOAD_CHAT_SUBSCRIBE_MAX_STREAMING_MS else CHAT_SUBSCRIBE_MAX_STREAMING_MS
            ).jsonObject
            val receivedChunks = if (lastAssembledAtMs >= chatSubscribeSentAtMs) lastAssembledChunkTotal else 1
            if (receivedChunks >= CLOUD_GAP_MAX_SNAPSHOT_CHUNKS && chatUri in cloudHistoryIncompleteChatUris) {
                // Too large to download on every open: accept the cloud history's gap (a manual reload still
                // reads the host) rather than pull ~10 MB+ each time.
                unmarkCloudHistoryIncomplete(chatUri)
                cloudGapTooLargeChatUris += chatUri
            }
            if (receivedChunks >= LARGE_CHAT_SNAPSHOT_CHUNKS && chatUri !in historyUnavailableChatUris) {
                // The host ignored view.turns and sent the whole transcript (compaction shrinks context
                // tokens, not the transcript). Prefer delta-replay + cloud history next time.
                Log.i("AhpClient", "chat/subscribe for $chatUri returned $receivedChunks chunks; marking as oversized")
                // A measured multi-MB transcript only grows; persist the mark at once so an app restart does not
                // pay for another full download (only a successful small subscribe clears it again).
                recordSlowSnapshotBypass(chatUri, definitiveRelayDrop = true, relayDropped = false)
            } else {
                // If a previously heavy/oversized session was compacted back to normal size, clear sticky marks
                clearSnapshotBypassMarks(chatUri)
            }
            resp
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failureKind = classifySubscribeFailure(t)
            if (failureKind == SubscribeFailureKind.OTHER) throw t
            // The bypass replays from the session snapshot's seq itself.
            subscribeGate?.let { discardReplayGate(it) }
            subscribeGate = null

            // Copilot CLI <=1.0.129 ignores SubscribeParams.view.turns on chat/subscribe and sends the full
            // ChatState snapshot (or closes the relay above 32 MiB). Switch directly to 0-byte delta-replay
            // reconnect using the just-received session fromSeq + cloud history backfill without a redundant
            // second subscribe wait.
            val definitiveRelayDrop = failureKind == SubscribeFailureKind.RELAY_DROP
            val msg = t.message.orEmpty()
            Log.w("AhpClient", "chat/subscribe failed ($msg, definitive=$definitiveRelayDrop); attempting delta-replay bypass from seq=$sessionFromSeq")
            advanceStep(
                "同步对话记录",
                if (definitiveRelayDrop) "会话快照超 32MB，切换轻量实时通道..." else "上下文较长，切换轻量实时通道..."
            )
            val bypassed = tryDeltaBypassForLargeChat(
                token = token,
                env = env,
                sessionUri = sessionUri,
                chatUri = chatUri,
                title = title,
                cwd = cwd,
                parsedMeta = parsedMeta,
                initialChangesets = initialChangesets,
                initialActiveClients = initialActiveClients,
                prevSeq = sessionFromSeq,
                passiveWarning = passiveWarning,
                historyTaskId = historyTaskId,
                // A host that answered (frame limit) keeps this socket authenticated: no new handshake (~3 s).
                reuseExistingConnection = t is AhpRpcException,
                isConfirmedOversized = definitiveRelayDrop,
                acceptEmptyHistory = true,
                hostChatModifiedAt = hostChatModifiedAt
            )
            if (bypassed) {
                recordSlowSnapshotBypass(chatUri, definitiveRelayDrop)
                return
            }
            // An oversized snapshot drops the relay while the host stays up, so the bypass reconnect succeeds.
            // When the bypass fails too, the host itself went away (restart, crash, network): that says nothing
            // about the chat's size, and marking it oversized (plus "too large", which stops auto-reconnect)
            // turned a small chat into a history-only one. Rethrow as a transient failure instead.
            Log.w("AhpClient", "Delta-replay bypass unavailable (relayDrop=$definitiveRelayDrop); rethrowing for transient reconnect")
            throw t
        }
        val chatSnapObj = chatSnapResp["snapshot"] as? JsonObject
        updateServerSeq(chatSnapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull)
        val chatState = chatSnapObj?.get("state") as? JsonObject
            ?: throw IllegalStateException("订阅聊天未返回快照")
        // A bypass that gave up may have started a cloud history download; the full transcript makes it moot
        // (the merge job that awaited it was already invalidated by unsubscribeCurrent).
        cancelCloudHistoryDownload()
        val turnsNextCursor = chatState["turnsNextCursor"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
        Log.d("AhpClient", "chatSnap keys=${chatState.keys} turnsNextCursor=${turnsNextCursor != null} activity=${chatState["activity"]}")

        currentChatUri = chatUri
        val chatTitle = chatState["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val resolvedTitle = if (
            io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(title) &&
            !io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(chatTitle)
        ) chatTitle else title
        val turns = AhpParser.parseChatSnapshot(chatState)
        historySettledChatUris += chatUri
        noteHostSeenIds(turns.map { it.id } + AhpParser.parsePendingMessages(chatState).map { it.id })
        reconcileInteractionsWithSnapshot(turns)
        val chatChangesets = AhpParser.parseChangesetDescriptors(chatState["changesets"] as? JsonArray)
        sessionChangesetDescriptors = initialChangesets
        chatChangesetDescriptors = chatChangesets
        val mergedChangesets = AhpParser.mergeChangesetDescriptors(initialChangesets, chatChangesets)
        Log.d("AhpClient", "chatSnap changesets=${chatState["changesets"]?.toString()?.take(500)} merged=${mergedChangesets.size}")
        val pendingMessages = AhpParser.parsePendingMessages(chatState)
        val (chatActivityLabel, chatActivityCompacting) = AhpParser.parseActivitySignal(chatState["activity"])
        val resolvedCompaction = if (chatActivityCompacting == true && !parsedMeta.compaction.isCompacting) {
            parsedMeta.compaction.copy(
                isCompacting = true,
                detail = chatActivityLabel.ifBlank { parsedMeta.compaction.detail }
            )
        } else {
            parsedMeta.compaction
        }
        val resolvedActivity = chatActivityLabel.ifBlank { parsedMeta.activityLabel }
        // A session created moments ago may still be provisioning, or may already have failed (its
        // session/creationFailed can precede this subscription, so only the snapshot carries it).
        val lifecycle = (sessionState["lifecycle"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        val creationError = ((sessionState["creationError"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
        val creationFailed = creationError != null || lifecycle?.contains("fail") == true
        lastSubscription = Subscription(env.id, sessionUri, chatUri)
        _state.update { s ->
            val resolved = resolveModelSelectionFromTurns(
                turns = turns,
                availableModels = s.availableModels,
                fallbackModelId = s.selectedModelId,
                fallbackEffort = s.selectedReasoningEffort,
                fallbackContextTier = s.selectedContextTier,
                fallbackProviderId = s.selectedProviderId,
                preferFallback = s.modelSelectionPinnedByUser
            )
            // A full chat snapshot is authoritative: if the host no longer reports the previously stuck
            // turn as active (e.g. recovered locally via `ping` or host restart), clear stale zombie markers.
            val activeSnapshotTurnId = turns.lastOrNull { it.isActive }?.id
            val knownUnrecoverable = resolveUnrecoverableTurnFromSnapshot(sessionUri, turns)
            s.copy(
                phase = ConnectionPhase.CONNECTED,
                sessionUri = sessionUri,
                chatUri = chatUri,
                sessionTitle = resolvedTitle,
                workingDirectory = cwd,
                turns = turns,
                turnsNextCursor = turnsNextCursor,
                isLoadingOlderTurns = false,
                historyBackfillMissing = false,
                cloudHistoryOnDemand = false,
                isSyncingLatestTurns = false,
                unsyncedAfterTurnId = null,
                pendingMessages = pendingMessages,
                stuckTurnId = knownUnrecoverable ?: s.stuckTurnId?.takeIf { it == activeSnapshotTurnId },
                unrecoverableStuckTurnId = knownUnrecoverable,
                selectedModelId = resolved.modelId,
                selectedReasoningEffort = resolved.reasoningEffort,
                selectedContextTier = resolved.contextTier,
                selectedProviderId = resolved.providerId,
                sessionMode = parsedMeta.mode,
                approvalMode = parsedMeta.approvalMode,
                effectiveApprovalMode = parsedMeta.effectiveApprovalMode,
                effectiveAutoTier = parsedMeta.effectiveAutoTier,
                usageInfo = parsedMeta.usageInfo,
                autoModeResolution = parsedMeta.autoModeResolution,
                autoTierFailure = parsedMeta.autoTierFailure,
                checkpoints = parsedMeta.checkpoints,
                githubReferences = parsedMeta.githubReferences,
                steeringConsumedNotice = null,
                remoteDraftText = null,
                changes = parsedMeta.changes,
                changesets = mergedChangesets,
                mcpServers = parsedMeta.mcpServers,
                compaction = resolvedCompaction,
                activityStatus = resolvedActivity.ifBlank { if (lifecycle == "creating") SESSION_PREPARING_LABEL else "" },
                backgroundWork = emptyList(),
                backgroundTaskHintCount = parsedMeta.backgroundTaskHintCount,
                autopilotObjective = null,
                inputNeededAlerts = parsedMeta.inputNeeded,
                connectionProgress = ConnectionProgress(),
                projectionStoppedReason = parsedMeta.projectionStoppedReason,
                modelCallFailure = parsedMeta.modelCallFailure,
                activeClients = initialActiveClients,
                errorMessage = if (creationFailed) "宿主机创建会话失败：${creationError ?: "未知原因"}" else passiveWarning
            )
        }
        subscribeGate?.let { gate ->
            subscribeGate = null
            val chatFromSeq = chatSnapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull ?: 0L
            releaseReplayGate(gate) { held ->
                val seq = held["serverSeq"]?.jsonPrimitive?.longOrNull ?: return@releaseReplayGate true
                val heldChannel = held["channel"]?.jsonPrimitive?.contentOrNull
                seq > if (heldChannel == chatUri) chatFromSeq else sessionFromSeq
            }
        }
        announceActiveClient(sessionUri)
        onDiagEvent?.invoke(
            "AhpPerf",
            "attach done session=$sessionUri path=chatSubscribe connectMs=$connectMs totalMs=${System.currentTimeMillis() - attachStartMs} turns=${_state.value.turns.size}"
        )
        // A full transcript is the costliest download there is (device: 226 turns, 16 s).
        saveAfterLargeCatchUp(Long.MAX_VALUE)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        subscribeGate?.let { discardReplayGate(it) }
        throw ce
    } catch (t: Throwable) {
        subscribeGate?.let { discardReplayGate(it) }
        if (t.message.orEmpty().contains("-32007")) {
            clearStaleResumeAuthState("attach_32007")
        }
        onDiagEvent?.invoke(
            "AhpPerf",
            "attach error session=$sessionUri connectMs=$connectMs totalMs=${System.currentTimeMillis() - attachStartMs} err=${t.message}"
        )
        _state.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                connectionProgress = ConnectionProgress(),
                errorMessage = if (t is SessionNotFoundOnHostException) {
                    t.message
                } else {
                    "订阅会话失败: ${t.message ?: "网络异常"}"
                }
            )
        }
        throw t
    }
}

/**
 * Opens a historical / offline session in read-only mode via REST `/tasks/{taskId}/events`.
 */
suspend fun AhpSessionClient.loadHistoricalSession(
    token: String,
    taskId: String,
    title: String,
    noticeMessage: String? = null
) {
    unsubscribeCurrent()
    val historyProgress = ConnectionProgress(
        title = if (noticeMessage != null) "实时快照超限，切换云端记录" else "正在加载历史会话",
        steps = listOf(
            ConnectStepItem("拉取云端事件流", "流式解析最近对话与工具记录...", ConnectStepState.ACTIVE)
        ),
        startedAtMs = System.currentTimeMillis()
    )
    _state.update {
        it.resetForSession(
            phase = ConnectionPhase.CONNECTING,
            sessionUri = null,
            sessionTitle = title,
            connectionProgress = historyProgress
        )
    }
    try {
        val turns = api.fetchHistoricalTaskTurns(token, taskId)
        val detectedModelId = turns.lastOrNull { !it.modelId.isNullOrBlank() }?.modelId
        _state.update {
            it.copy(
                phase = ConnectionPhase.READ_ONLY_HISTORY,
                turns = turns,
                selectedModelId = detectedModelId,
                connectionProgress = ConnectionProgress(),
                errorMessage = noticeMessage
            )
        }
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        _state.update {
            it.copy(
                phase = ConnectionPhase.ERROR,
                connectionProgress = ConnectionProgress(),
                errorMessage = "加载历史会话失败: ${t.message ?: "网络异常"}"
            )
        }
        throw t
    }
}

/**
 * Loads older turns from the host via AHP `fetchTurns` using `turnsNextCursor`.
 */
suspend fun AhpSessionClient.loadOlderTurns(): Int {
    val subscription = lastSubscription ?: return 0
    val sessionUri = subscription.sessionUri
    val chatUri = subscription.chatUri
    val cursor = _state.value.turnsNextCursor?.takeIf { it.isNotBlank() } ?: return 0
    if (cursor == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR) return 0
    if (_state.value.isLoadingOlderTurns) return 0
    val turnsCountBefore = _state.value.turns.size
    _state.update { it.copy(isLoadingOlderTurns = true) }
    return try {
        val result = rpcCall(
            "fetchTurns",
            buildJsonObject {
                put("channel", chatUri)
                put("cursor", cursor)
            },
            timeoutMs = 25_000
        ).jsonObject
        val directOlderTurns = AhpParser.parseChatSnapshot(result)
        var addedCount = (_state.value.turns.size - turnsCountBefore).coerceAtLeast(0)
        if (directOlderTurns.isNotEmpty()) {
            val rawNextCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                ?: result["turnsNextCursor"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
            val nextCursor = rawNextCursor?.takeIf { it != cursor }
            _state.update { s ->
                if (s.sessionUri != sessionUri || s.chatUri != chatUri) return@update s
                val existingIds = s.turns.mapTo(HashSet()) { it.id }
                val freshOlder = directOlderTurns.filter { it.id !in existingIds }
                addedCount += freshOlder.size
                s.copy(
                    turns = freshOlder + s.turns,
                    turnsNextCursor = nextCursor,
                    isLoadingOlderTurns = false
                )
            }
        }
        Log.d("AhpClient", "fetchTurns loaded $addedCount older turns, hasMore=${_state.value.turnsNextCursor != null}")
        addedCount
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        val cur = _state.value
        if (cur.sessionUri != sessionUri || cur.chatUri != chatUri) return 0
        throw t
    } finally {
        _state.update { s ->
            if (s.sessionUri == sessionUri && s.chatUri == chatUri && s.isLoadingOlderTurns) {
                s.copy(isLoadingOlderTurns = false)
            } else s
        }
    }
}

/**
 * Creates a brand-new remote Copilot CLI session on the online Windows host and attaches to it.
 */
suspend fun AhpSessionClient.createAndAttachSession(
    token: String,
    env: EnvironmentInfo,
    workingDirectory: String? = null,
    mode: String? = "interactive",
    modelId: String? = null,
    reasoningEffort: String? = null,
    contextTier: String? = null,
    extras: io.github.rinceyuan.pilot.data.CreateSessionExtras = io.github.rinceyuan.pilot.data.CreateSessionExtras(),
    initialTitle: String = "新远程会话",
    onWorkspaceGrantRequired: suspend (uri: String, write: Boolean) -> Boolean = { _, _ -> false }
): String {
    unsubscribeCurrent()
    val canHotSwitch = webSocket != null && connectedEnvId == env.id
    val progress = if (canHotSwitch) {
        buildHotSwitchProgress(env.shortHostName, includeCreate = true)
    } else {
        buildFullAttachProgress(env.shortHostName, includeCreate = true)
    }
    val displayTitle = initialTitle.trim().ifBlank { "新远程会话" }
    _state.update {
        it.resetForSession(
            phase = ConnectionPhase.CONNECTING,
            environmentName = env.name.ifBlank { env.hostname ?: env.id },
            sessionUri = null,
            sessionTitle = displayTitle,
            workingDirectory = workingDirectory.orEmpty(),
            connectionProgress = progress
        )
    }
    ensureConnected(token, env, keepConnectingPhase = true)
    advanceStep("创建远程会话")
    val newId = UUID.randomUUID().toString()
    val sessionUri = "ahp-session:/$newId"
    val normalizedUri = workingDirectory?.trim()?.takeIf { it.isNotEmpty() }?.let { dir ->
        val clean = dir.removePrefix("\\\\?\\").removePrefix("//?/")
        if (clean.startsWith("file://")) clean
        else "file:///" + clean.replace('\\', '/').trimStart('/')
    }
    val params = buildJsonObject {
        put("channel", sessionUri)
        put("provider", "copilot")
        if (normalizedUri != null) {
            put("workingDirectories", buildJsonArray { add(JsonPrimitive(normalizedUri)) })
        }
        put("config", buildCreateSessionConfig(mode, extras))
    }
    try {
        rpcCall("createSession", params)
    } catch (e: AhpRpcException) {
        // Untrusted working directory: the host names the grant to request, ask the user, then retry once.
        val grant = e.permissionRequest() ?: throw e
        if (!onWorkspaceGrantRequired(grant.uri, grant.write)) throw e
        advanceStep("创建远程会话", "已授权目录，正在重试")
        requestResourceAccess(grant)
        rpcCall("createSession", params)
    }
    try {
        attachToSession(token, env, sessionUri, displayTitle, preserveProgress = true)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        // The host session already exists; reporting a create failure made users create duplicates.
        throw SessionCreatedAttachFailedException(sessionUri, t)
    }
    // Auto is pinned as well: a first message without a model runs the host CLI's default model, and a host started
    // with a providers.json model (`--model M365/...`) cannot serve it to a phone-created session ("is not available").
    val cleanModelId = modelId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanModelId != null) {
        selectModel(cleanModelId)
    }
    val cleanEffort = reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanEffort != null) {
        selectReasoningEffort(cleanEffort)
    }
    val cleanTier = contextTier?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanTier != null) {
        selectContextTier(cleanTier)
    }
    // A host that ignores approvalMode in createSession config: switch approve-all on as the chip in the chat does.
    if (mode?.trim() == "autopilot" && currentSessionUri == sessionUri && !_state.value.isApproveAllEnabled) {
        val ok = runCatchingActive { setSessionApproveAll(true) }.getOrDefault(false)
        onDiagEvent?.invoke("AhpPerf", "autopilot session $sessionUri: approve-all after create ok=$ok")
    }
    return sessionUri
}

internal const val AUTOPILOT_APPROVAL_MODE = "allow-all"

internal fun buildCreateSessionConfig(
    mode: String?,
    extras: io.github.rinceyuan.pilot.data.CreateSessionExtras = io.github.rinceyuan.pilot.data.CreateSessionExtras()
): JsonObject = buildJsonObject {
    put("remoteSession", "on")
    val cleanMode = mode?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanMode != null) {
        put("mode", cleanMode)
        // Ensure plan mode defaults to manual confirmation rather than auto-proceeding.
        if (cleanMode == "plan") {
            put("approvalMode", "manual")
        }
        // Autopilot runs unattended: with the host's default (manual) approval every tool call still stopped for
        // the user, though the session was created as 自动模式.
        if (cleanMode == "autopilot") {
            put("approvalMode", AUTOPILOT_APPROVAL_MODE)
        }
    }
    if (extras.target == "worktree") put("target", "worktree")
    // checkoutBranch switches the existing checkout's HEAD; it must not ride along with a fresh worktree.
    if (extras.target != "worktree") {
        extras.checkoutBranch?.trim()?.takeIf { it.isNotEmpty() }?.let { put("checkoutBranch", it) }
    }
    if (extras.imageGeneration) put("imageGeneration", true)
}

/**
 * Queries live sessions directly from an online host via AHP `listSessions`.
 * Reuses the active authenticated socket when already connected to [env] (0 extra HPKE handshakes),
 * otherwise uses an isolated short-lived probe client so it never disturbs an active chat session.
 */
suspend fun AhpSessionClient.discoverHostSessions(token: String, env: EnvironmentInfo): List<SessionSummary> {
    if (webSocket != null && connectedEnvId == env.id) {
        val reused = runCatchingActive {
            val res = listSessionsShared(env.id, timeoutMs = 8_000)
            AhpParser.parseHostListSessions(res, env)
        }.getOrNull()
        if (reused != null) {
            val activeUris = reused.mapNotNull { it.ahpResourceUri }.toSet()
            _state.update { s ->
                s.copy(hostActiveSessionUris = s.hostActiveSessionUris + (env.id to activeUris))
            }
            return reused
        }
    }
    val probe = AhpSessionClient(wsHttp, api, json)
    return try {
        probe.ensureConnected(token, env, subscribeRoot = false)
        suspend fun listOnProbe() = probe.rpcCall(
            "listSessions",
            buildJsonObject { put("channel", "ahp-root://") },
            timeoutMs = 10_000
        ).jsonObject
        val res = try {
            listOnProbe()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // Fallback should a host ever require the root subscription before listing sessions.
            if (probe.webSocket == null) throw t
            Log.w("AhpClient", "listSessions without root subscription failed (${t.message}); subscribing root and retrying")
            probe.rpcCall("subscribe", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 10_000)
            listOnProbe()
        }
        val sessions = AhpParser.parseHostListSessions(res, env)
        val activeUris = sessions.mapNotNull { it.ahpResourceUri }.toSet()
        _state.update { s ->
            s.copy(hostActiveSessionUris = s.hostActiveSessionUris + (env.id to activeUris))
        }
        sessions
    } finally {
        runCatching { probe.disconnect() }
    }
}

internal const val INITIAL_CHAT_MAX_TURNS = 20
internal const val FAST_RECONNECT_CHAT_MAX_TURNS = 10
internal const val CHAT_SUBSCRIBE_TIMEOUT_MS = 12_000L
internal const val RELOAD_CHAT_SUBSCRIBE_TIMEOUT_MS = 45_000L
internal const val RELOAD_CHAT_SUBSCRIBE_MAX_STREAMING_MS = 180_000L
/**
 * The session snapshot (~200 KB, one frame) is mandatory for every attach path, including delta replay;
 * on a ~13 KB/s link it took 17 s, so the generic 20 s RPC timeout left almost no margin.
 */
internal const val SESSION_SUBSCRIBE_TIMEOUT_MS = 45_000L
/** Upper bound for a chat snapshot that is actively streaming chunks on a slow link. */
internal const val CHAT_SUBSCRIBE_MAX_STREAMING_MS = 90_000L
/** Host chunks are roughly 0.7 MB each; 5+ chunks means a multi-MB full transcript. */
internal const val LARGE_CHAT_SNAPSHOT_CHUNKS = 5
/** ~10 MB: above this a chat with a cloud history gap goes back to the cloud path instead of full snapshots. */
internal const val CLOUD_GAP_MAX_SNAPSHOT_CHUNKS = 15
internal const val HEAVY_CONTEXT_TOKEN_THRESHOLD = 100_000L
internal const val HEAVY_CONTEXT_CHECKPOINT_THRESHOLD = 15
internal const val REPEATED_TIMEOUT_PROMOTION_THRESHOLD = 2

/**
 * The cloud history ends before the host's chat last changed: a turn on the host is missing from it. The host time is
 * when its last turn ended, so it is compared with the end of the last cloud turn, with slack for clock skew and for
 * cloud turns that carry no duration.
 */
internal fun cloudHistoryMissesHostTurns(history: List<ChatTurn>, hostChatModifiedAt: java.time.Instant?): Boolean {
    if (hostChatModifiedAt == null || history.isEmpty()) return false
    // A host clock set ahead (seen: a PC at 2027) would flag every chat it touched.
    if (hostChatModifiedAt.isAfter(java.time.Instant.now().plus(java.time.Duration.ofMinutes(10)))) return false
    val lastEnd = history.mapNotNull { t ->
        parseIsoInstantOrNull(t.startedAt)?.plusMillis(t.durationMs ?: 0L)
    }.maxOrNull() ?: return false
    return hostChatModifiedAt.isAfter(lastEnd.plus(java.time.Duration.ofMinutes(10)))
}

internal fun isProactivelyHeavySession(
    usageInfo: SessionUsageInfo?,
    checkpointCount: Int,
    historyTaskId: String?
): Boolean {
    if (historyTaskId.isNullOrBlank()) return false
    val tokens = usageInfo?.conversationTokens ?: usageInfo?.currentTokens ?: 0L
    return tokens >= HEAVY_CONTEXT_TOKEN_THRESHOLD || checkpointCount >= HEAVY_CONTEXT_CHECKPOINT_THRESHOLD
}

internal enum class SubscribeFailureKind {
    RELAY_DROP,
    TIMEOUT,
    OTHER
}

internal fun classifySubscribeFailure(t: Throwable): SubscribeFailureKind {
    if (t is RelayClosedException) return SubscribeFailureKind.RELAY_DROP
    val msg = t.message.orEmpty()
    return when {
        msg.contains("宿主机主动断开") -> SubscribeFailureKind.RELAY_DROP
        // A newer host answers instead of closing the relay (device, after a host restart): "RPC -32603: the response
        // to 'subscribe' is 34455511 bytes, over this connection's 33554432-byte frame limit; the channel is not
        // subscribed". Taken as any other error, the open failed and retried after 1.2 s.
        t is AhpRpcException && t.rpcMessage.contains("frame limit") -> SubscribeFailureKind.RELAY_DROP
        msg.contains("宿主机响应超时") || msg.contains("WebSocket 已关闭") -> SubscribeFailureKind.TIMEOUT
        else -> SubscribeFailureKind.OTHER
    }
}

internal fun shouldAttemptFastResume(
    forceReconnect: Boolean,
    hasLiveSocket: Boolean,
    reloadFullHistory: Boolean,
    hasMatchingTarget: Boolean
): Boolean = !reloadFullHistory && hasMatchingTarget && (forceReconnect || !hasLiveSocket)

/**
 * Re-attaches to a previously loaded session over the already-open host WebSocket using a single
 * incremental `reconnect(lastSeenServerSeq = cached.lastServerSeq)` RPC, replaying only missed
 * delta actions on top of the restored cached turns instead of re-downloading the full chat snapshot.
 */
internal suspend fun AhpSessionClient.tryHotIncrementalReplay(
    token: String,
    env: EnvironmentInfo,
    cached: CachedSessionSnapshot,
    passiveWarning: String?
): Boolean {
    val chatUri = cached.chatUri?.takeIf { it.isNotBlank() } ?: return false
    val activeClientId = lastReconnectClientId?.takeIf { it.isNotBlank() } ?: return false
    if (webSocket == null || connectedEnvId != env.id || cached.lastServerSeq <= 0L) return false
    // Host-wide seqs since the cached one: a rough size of the backlog this replay would carry.
    val backlog = (lastSeenServerSeq.get() - cached.lastServerSeq).coerceAtLeast(0L)
    lastReplayBacklog = backlog
    if (cached.turns.isNotEmpty() && bigReplayDeferred(cached.sessionUri)) {
        onDiagEvent?.invoke(
            "AhpPerf",
            "skip incremental replay for ${cached.sessionUri}: its last replay was ${(bigReplays[cached.sessionUri]?.first ?: 0L) / 1024} KB, on mobile data"
        )
        return false
    }
    val charsAtStart = receivedFrameChars.get()
    if (replayCutOffRepeatedly(cached.sessionUri)) {
        onDiagEvent?.invoke("AhpPerf", "skip incremental replay for ${cached.sessionUri}: the host cut off its last replays")
        return false
    }
    replayDropBacklog(cached.sessionUri)?.let { dropped ->
        if (backlog >= dropped / 2) {
            onDiagEvent?.invoke(
                "AhpPerf",
                "skip incremental replay for ${cached.sessionUri}: backlog $backlog, the host dropped one of $dropped"
            )
            return false
        }
    }

    // Held from here: a live action applied after the check below but before the gate opened was replayed again
    // (fuzzed: streamed deltas shown twice when re-opening the chat mid-reply).
    val heldFromHere = openReplayGate(setOf(cached.sessionUri, chatUri))
    var gateToken: Long? = heldFromHere
    // Replay starts at the cached seq, so the base turns must be exactly the cached ones.
    _state.update { prev ->
        if (prev.sessionUri == cached.sessionUri && prev.turns == cached.turns) prev
        else prev.withRestoredSnapshot(
            cached = cached,
            phase = ConnectionPhase.CONNECTING,
            connectionProgress = prev.connectionProgress
        )
    }

    return try {
        advanceStep("补齐增量状态", "增量同步离线期间变更...")
        val reconnectParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("clientId", activeClientId)
            put("lastSeenServerSeq", cached.lastServerSeq)
            put("subscriptions", buildJsonArray {
                add(JsonPrimitive("ahp-root://"))
                add(JsonPrimitive(cached.sessionUri))
                add(JsonPrimitive(chatUri))
            })
        }
        // A session the host has not loaded answers only after its runtime starts (device logs: 14-20 s);
        // timing out earlier resets the socket and redoes the whole handshake on top of that wait. Unless the
        // host's active list (unknown right after app start) confirms it is loaded, allow for that start.
        val confirmedLoaded = _state.value.hostActiveSessionUris[env.id]?.let { cached.sessionUri in it } == true
        // A loaded session's slow answer is a large backlog the host packs first (device: 5-9 s, then 3 chunks).
        // The backlog counts host-wide seqs up to the last one seen, so it is at least this large.
        val largeBacklog = backlog >= CATCH_UP_HINT_MIN_BACKLOG
        if (largeBacklog) advanceStep("补齐增量状态", "离开期间有较多更新（至少 $backlog 条），正在追赶...")
        val hint = if (confirmedLoaded && largeBacklog) {
            "离开期间有较多更新（至少 $backlog 条），宿主机正在打包补发，可先输入消息"
        } else "宿主机响应较慢，可能在唤醒休眠的会话（通常 10–20 秒），可先输入消息"
        val result = withDormantSessionHint(hint) {
            rpcCall(
                "reconnect",
                reconnectParams,
                timeoutMs = if (confirmedLoaded) 12_000 else 30_000,
                maxWhileStreamingMs = RECONNECT_MAX_STREAMING_MS
            ).jsonObject
        }
        val resultType = result["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val missing = (result["missing"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        Log.d("AhpClient", "Hot incremental replay: type=$resultType, missing=$missing, seq=${cached.lastServerSeq}")

        // `reconnect` ALWAYS bumps the host connection generation and clears the previous generation's
        // auth token — even when it returns `full_resync` or `missing` channels — so re-authenticate in every case.
        reauthenticateAfterReconnect(token, env, result, "hotIncremental")

        val hostRestarted = adoptHostSeqAfterReconnect(result, cached.lastServerSeq, env.id)
        // A seq the host can no longer replay from returns both channels' full snapshots instead. They were already
        // downloaded (device: 6 chunks), and dropping them cost a second subscribe, bypass reconnect and cloud fetch.
        val appliedSnapshot = resultType == "snapshot" &&
            applyReconnectSnapshots(result, cached.sessionUri, chatUri, _state.value.sessionTitle)
        if (!appliedSnapshot && (resultType != "replay" || cached.sessionUri in missing || chatUri in missing || hostRestarted)) {
            // The caller reloads full snapshots on this still-open socket; held live actions predate them.
            discardReplayGate(gateToken)
            // Channels the host no longer knows (the session was unloaded) fail the same way on the next open: device,
            // the same seq failed twice within 20 s, each time ~1 s before the full subscribe it ends in anyway.
            if (cached.sessionUri in missing || chatUri in missing) {
                markHotReplayFailed(cached.sessionUri, cached.lastServerSeq)
            }
            onDiagEvent?.invoke(
                "AhpPerf",
                "hotIncremental fallback type=$resultType missing=${missing.size} seq=${cached.lastServerSeq}"
            )
            return false
        }

        connectedEnvId = env.id
        lastReconnectEnvId = env.id
        lastReconnectClientId = activeClientId
        currentSessionUri = cached.sessionUri
        currentChatUri = chatUri

        val actions = if (appliedSnapshot) null else result["actions"] as? JsonArray
        releaseReplayGate(
            heldFromHere,
            actions?.mapNotNull { it as? JsonObject }.orEmpty(),
            keepHeld = if (appliedSnapshot) heldAfterReconnectSnapshots(result) else { _ -> true }
        )
        // The snapshot is the full transcript; a cloud backfill on top would only re-merge the same turns.
        if (appliedSnapshot) markHistorySettled(chatUri)

        lastSubscription = Subscription(env.id, cached.sessionUri, chatUri)
        _state.update {
            val knownUnrecoverable = if (appliedSnapshot) {
                resolveUnrecoverableTurnFromSnapshot(cached.sessionUri, it.turns)
            } else {
                unrecoverableStuckTurnBySession[cached.sessionUri]
                    ?: it.turns.lastOrNull { t -> t.isActive }?.id?.takeIf { id -> id in unrecoverableStuckTurnIds }
            }
            it.copy(
                phase = ConnectionPhase.CONNECTED,
                sessionUri = cached.sessionUri,
                chatUri = chatUri,
                // The base was the cached pair: a send refused while it was taken is gone from the cache by now.
                turns = if (rolledBackOptimisticIds.isEmpty()) it.turns else it.turns.filterNot { t -> t.id in rolledBackOptimisticIds },
                pendingMessages = if (rolledBackOptimisticIds.isEmpty()) it.pendingMessages
                else it.pendingMessages.filterNot { p -> p.id in rolledBackOptimisticIds },
                localClientId = activeClientId,
                stuckTurnId = knownUnrecoverable ?: it.stuckTurnId,
                unrecoverableStuckTurnId = knownUnrecoverable,
                connectionProgress = ConnectionProgress(),
                errorMessage = passiveWarning
            )
        }
        announceActiveClient(cached.sessionUri)
        noteReplaySize(cached.sessionUri, receivedFrameChars.get() - charsAtStart)
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.w("AhpClient", "Hot incremental replay unavailable (${t.message}), falling back to subscribe")
        val failedBefore = markHotReplayFailed(cached.sessionUri, cached.lastServerSeq)
        onDiagEvent?.invoke("AhpPerf", "hotIncremental error (${t.message}); resetting socket for clean subscribe")
        // The host closing the relay mid-replay means the backlog since this seq is too large, and the seq is not
        // replaced while later attaches stay untrusted (history still loading): device, a firmware chat replayed from
        // the same seq on every open, lost the socket each time and took 13-23 s instead of ~5 s.
        if (failedBefore || t.message?.contains("宿主机主动断开") == true) dropCachedReplaySeq(cached)
        if (t.message?.contains("宿主机主动断开") == true && backlog > 0L) recordReplayDrop(cached.sessionUri, backlog)
        if (t.message?.contains("宿主机主动断开") == true) noteReplayCutOff(cached.sessionUri)
        // `reconnect` may have reached the host and wiped auth generation before timing out locally.
        // Close the poisoned socket so the caller re-establishes a clean authenticated connection.
        closeSocketInternal()
        false
    } finally {
        // Also covers cancellation (leaving the chat mid-replay), which keeps the socket open.
        gateToken?.let { discardReplayGate(it) }
    }
}

/**
 * Prewarms through the host's remembered client id: REST reconnect + `reconnect` (root channel only) + authenticate
 * instead of `initialize` (device: full handshake ~4 s, fastReconnect ~2.3 s), so the socket is ready sooner after
 * a screen-off sleep. Needs the host's profile (models, default directory) and a cached seq of one of its sessions;
 * false lets the caller do the full handshake.
 */
internal suspend fun AhpSessionClient.tryFastPrewarm(
    token: String,
    env: EnvironmentInfo,
    // Screen-off keep-alive: true at the end closes the socket again, and only the renewed client id is kept. The
    // chat on screen (maybe another host's) keeps its models, client id and auth; nothing reads the host's sessions.
    closeAfterIf: (() -> Boolean)? = null
): Boolean = connectMutex.withLock {
    if (webSocket != null && connectedEnvId == env.id) return@withLock true
    val clientId = reconnectClientIdFor(env.id) ?: return@withLock false
    val idleMs = hostIdleMs(env.id, reconnectTickets[env.id]?.atMs ?: 0L)
    val idleMin = idleMs / 60_000
    val profile = hostProfiles[env.id] ?: return@withLock false
    val hpkeKey = env.findAuthHpkeKey() ?: return@withLock false
    val resumeSeq = synchronized(sessionSnapshotCacheLock) {
        sessionSnapshotCache.values.filter { it.envId == env.id }.maxOfOrNull { it.lastServerSeq }
    } ?: 0L
    if (resumeSeq <= 0L) return@withLock false

    val startedAt = System.currentTimeMillis()
    lastSubscription = null
    if (connectedEnvId != null && connectedEnvId != env.id) parkCurrentSocket()
    closeSocketInternal()
    lastSeenServerSeq.set(0L)
    var ws: WebSocket? = null
    try {
        val conn = api.reconnectEnvironment(token, env.id, clientId)
        ws = openSocketAndJoinGroups(conn)
        val result = rpcCall(
            "reconnect",
            buildJsonObject {
                put("channel", "ahp-root://")
                put("clientId", conn.clientId)
                put("lastSeenServerSeq", resumeSeq)
                put("subscriptions", buildJsonArray { add(JsonPrimitive("ahp-root://")) })
            },
            timeoutMs = 15_000,
            maxWhileStreamingMs = RECONNECT_MAX_STREAMING_MS
        ).jsonObject
        // A host restart is noticed here too; it resets this host's cached seqs so the next open reloads.
        adoptHostSeqAfterReconnect(result, resumeSeq, env.id)
        val meta = result["_meta"] as? JsonObject
        val challenge = ((meta?.get("copilot.authChallenge") as? JsonObject)?.get("challenge") as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalStateException("reconnect 未返回 authChallenge")
        // Awaited, unlike after a session reconnect: nothing else holds this socket, and an open session's own
        // `reconnect` must not overtake it.
        rpcCall(
            "authenticate",
            buildJsonObject {
                put("channel", "ahp-root://")
                put("resource", "https://api.github.com")
                put(
                    "token",
                    HpkeSealer.sealAuthToken(
                        keyId = hpkeKey.keyId,
                        publicKeyBase64Url = hpkeKey.publicKey,
                        challenge = challenge,
                        oauthToken = token
                    )
                )
            },
            timeoutMs = 12_000
        )
        startAhpKeepAliveTimer(
            (meta?.get("copilot.keepAliveTimeoutMs") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: lastKeepAliveTimeoutMs
        )
        connectedEnvId = env.id
        lastReconnectEnvId = env.id
        lastReconnectClientId = conn.clientId
        if (closeAfterIf?.invoke() == true) {
            closeSocketInternal()
            return@withLock true
        }
        lastAuthToken = token
        lastAuthEnv = env
        lastAuthChallenge = challenge
        _state.update {
            it.copy(
                availableModels = profile.availableModels.ifEmpty { it.availableModels },
                defaultDirectory = profile.defaultDirectory.ifBlank { it.defaultDirectory },
                localClientId = conn.clientId
            )
        }
        refreshHostActiveSessionsInBackground(env.id)
        onDiagEvent?.invoke("AhpPerf", "prewarm via fastReconnect env=${env.id} ms=${System.currentTimeMillis() - startedAt}")
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        runCatching { ws?.close(1000, "prewarm cancelled") }
        closeSocketInternal()
        throw ce
    } catch (t: Throwable) {
        onDiagEvent?.invoke("AhpPerf", "prewarm fastReconnect fallback env=${env.id} idle=${idleMin}min (${t.message?.take(80)})")
        reconnectTickets.remove(env.id)
        noteResumeRefused(env.id, idleMs, t.message)
        runCatching { ws?.close(1000, "prewarm fast reconnect fallback") }
        closeSocketInternal()
        false
    }
}

/**
 * Silently warms the host WebSocket + HPKE handshake while the user is on the foreground session list,
 * so opening any session hits `canHotSwitch = true` and skips steps 1-3.
 */
suspend fun AhpSessionClient.prewarmHostConnection(
    token: String,
    env: EnvironmentInfo,
    // The session list keeps the chat just left subscribed for a quick reopen; it may be parked for the prewarm.
    parkSubscribedSession: Boolean = false
) {
    if (isConnectedToHost(env.id) || (currentSessionUri != null && !parkSubscribedSession)) return
    if (runCatchingActive { tryFastPrewarm(token, env) }.getOrDefault(false)) return
    runCatchingActive {
        ensureConnected(
            token = token,
            env = env,
            forceReconnect = false,
            keepConnectingPhase = false,
            preserveProgressStep = true
        )
    }.onFailure { err ->
        Log.d("AhpClient", "Host prewarm skipped/failed for ${env.id}: ${err.message}")
    }
}

/** createSession succeeded but attaching to the new session failed; [sessionUri] is live on the host. */
class SessionCreatedAttachFailedException(val sessionUri: String, cause: Throwable) :
    IllegalStateException(cause.message ?: "连接新会话失败", cause)
