package io.github.rinceyuan.pilot.network

import kotlinx.coroutines.launch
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
import kotlinx.coroutines.awaitAll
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


fun AhpSessionClient.selectModel(modelId: String?) {
    _state.update { s ->
        val modelInfo = s.availableModels.firstOrNull { it.id == modelId }
        val effort = s.selectedReasoningEffort?.takeIf { modelInfo?.reasoningEfforts?.contains(it) == true }
        val tier = if (modelId == null) {
            null
        } else {
            val allowedTiers = modelInfo?.contextTiers.orEmpty()
            when {
                allowedTiers.isEmpty() -> s.selectedContextTier?.takeIf { modelId == s.selectedModelId }
                s.selectedContextTier != null && s.selectedContextTier in allowedTiers -> s.selectedContextTier
                else -> null
            }
        }
        // providerId must be an exact provider for *this* model ("a named unavailable provider fails rather
        // than falling back"); the one remembered from the previous model's turn may not serve the new one.
        val provider = if (modelId != null && modelId == s.selectedModelId) s.selectedProviderId else null
        s.copy(
            selectedModelId = modelId,
            selectedReasoningEffort = effort,
            selectedContextTier = tier,
            selectedProviderId = provider,
            modelSelectionPinnedByUser = true
        )
    }
}

fun AhpSessionClient.selectReasoningEffort(effort: String?) {
    _state.update { it.copy(selectedReasoningEffort = effort, modelSelectionPinnedByUser = true) }
}

fun AhpSessionClient.selectContextTier(contextTier: String?) {
    _state.update {
        it.copy(
            selectedContextTier = contextTier?.takeIf { t -> t.isNotBlank() },
            modelSelectionPinnedByUser = true
        )
    }
}

fun AhpSessionClient.dismissError() {
    _state.update { it.copy(errorMessage = null) }
}

fun AhpSessionClient.dismissCompactionNotice() {
    _state.update { s ->
        if (s.compaction.summaryNotice != null) {
            s.copy(compaction = s.compaction.copy(summaryNotice = null))
        } else s
    }
}

/**
 * Sends a user prompt into the currently attached live `ahp-chat:/...` channel.
 * If a turn is already active on the host, dispatches `chat/pendingMessageSet`:
 * - `sendAsSteering = true` -> `kind = "steering"` with `_meta["copilot.mobile.sendType"] = "steering"`
 * - `sendAsSteering = false` -> `kind = "queued"`
 */
fun AhpSessionClient.sendUserMessage(
    text: String,
    sendAsSteering: Boolean = false,
    attachments: List<PendingImageAttachment> = emptyList(),
    // Marks the automatic resend after a credential-binding failure; a second failure is not retried.
    autoRetry: Boolean = false,
    // Sends the model without an exact providerId so the host resolves the provider itself.
    omitProviderId: Boolean = false,
    // Model of the original message, for automatic resends (the pin was cleared after the first send).
    modelOverride: io.github.rinceyuan.pilot.data.SentModelChoice? = null,
    // The caller knows the active turn is still open on the host, so it is not probed with a new turn.
    knownRunning: Boolean = false
): SendUserMessageResult {
    val subscription = lastSubscription
        ?: throw IllegalStateException("尚未连接到实时会话")
    val chatUri = subscription.chatUri
    val snapshotState = _state.value
    check(snapshotState.phase == ConnectionPhase.CONNECTED &&
        connectedEnvId == subscription.envId && currentSessionUri == subscription.sessionUri &&
        snapshotState.sessionUri == subscription.sessionUri && currentChatUri == chatUri && snapshotState.chatUri == chatUri
    ) { "会话正在切换，请连接成功后重试" }
    val trimmed = text.trim().ifEmpty { if (attachments.isNotEmpty()) "请查看附带的图片" else "" }
    if (trimmed.isEmpty()) return SendUserMessageResult(SendMessageOutcome.STARTED, null)

    val msgId = UUID.randomUUID().toString()
    val nowIso = Instant.now().toString()
    val modelId = snapshotState.selectedModelId?.takeIf { it.isNotBlank() }
    val reasoningEffort = snapshotState.selectedReasoningEffort?.takeIf { it.isNotBlank() }
    val contextTier = snapshotState.selectedContextTier?.takeIf { it.isNotBlank() }
    val providerId = snapshotState.selectedProviderId?.takeIf { it.isNotBlank() && !omitProviderId }
    // Omitting autoTier keeps the session's committed tier, so only an explicit pick is sent.
    val autoTier = snapshotState.selectedAutoTier?.takeIf { it.isNotBlank() && modelId == "auto" }
    // Only a selection the user changed on this phone is sent. A per-message model makes the host run
    // session.model.switchTo while it opens a dormant session's runtime, before that runtime has registered
    // every provider (BYOK models from providers.json fail as "not registered", CAPI pairs as "unavailable
    // from the requested provider"); without it the session simply keeps its current model.
    val sentModel = modelOverride ?: modelId?.takeIf { snapshotState.modelSelectionPinnedByUser }?.let { id ->
        io.github.rinceyuan.pilot.data.SentModelChoice(
            modelId = id,
            reasoningEffort = reasoningEffort,
            contextTier = contextTier,
            providerId = snapshotState.selectedProviderId?.takeIf { it.isNotBlank() },
            autoTier = autoTier
        )
    }
    val modelJson = sentModel?.let { choice ->
        val pid = choice.providerId?.takeIf { !omitProviderId }
        buildJsonObject {
            put("id", choice.modelId)
            if (choice.reasoningEffort != null || choice.contextTier != null || pid != null || choice.autoTier != null) {
                putJsonObject("config") {
                    choice.reasoningEffort?.let { put("reasoningEffort", it) }
                    choice.contextTier?.let { put("contextTier", it) }
                    if (pid != null) put("providerId", pid)
                    choice.autoTier?.let { put("autoTier", it) }
                }
            }
        }
    }
    val runningTurnId = snapshotState.activeTurnId
    // A quiet "running" turn may have ended on the host without the phone noticing; let the host decide.
    // Automatic resends never probe: a refused probe resends, and that resend probing again looped (device log:
    // a refusal every second).
    val probeRunningTurn = !autoRetry && !knownRunning && runningTurnId != null && (
        lastTurnActionId != runningTurnId || System.currentTimeMillis() - lastTurnActionAtMs > STALE_RUNNING_PROBE_MS
        )
    val shouldPending = runningTurnId != null && !probeRunningTurn
    val pendingKind = if (sendAsSteering) "steering" else "queued"
    val attachmentJsonArray = if (attachments.isNotEmpty()) {
        buildJsonArray {
            attachments.forEach { img ->
                add(
                    buildJsonObject {
                        put("type", "embeddedResource")
                        put("label", img.label)
                        put("displayKind", "image")
                        put("data", img.base64Data)
                        put("contentType", img.contentType)
                    }
                )
            }
        }
    } else null

    val seq = nextTrackedClientSeq()
    var replacedSteering: PendingChatMessage? = null
    val params = if (shouldPending) {
        _state.update { state ->
            val displayText = if (attachments.isNotEmpty()) "$trimmed [图片×${attachments.size}]" else trimmed
            val newItem = PendingChatMessage(id = msgId, kind = pendingKind, text = displayText)
            val updatedPending = if (sendAsSteering) {
                replacedSteering = state.pendingMessages.firstOrNull { it.kind == "steering" }
                listOf(newItem) + state.pendingMessages.filterNot { it.kind == "steering" }
            } else {
                state.pendingMessages + newItem
            }
            state.copy(
                errorMessage = null,
                pendingMessages = updatedPending
            )
        }
        buildJsonObject {
            put("channel", chatUri)
            put("clientSeq", seq)
            putJsonObject("action") {
                put("type", "chat/pendingMessageSet")
                put("id", msgId)
                put("kind", pendingKind)
                putJsonObject("message") {
                    put("text", trimmed)
                    putJsonObject("origin") {
                        put("kind", "user")
                    }
                    if (attachmentJsonArray != null) {
                        put("attachments", attachmentJsonArray)
                    }
                    if (sendAsSteering) {
                        putJsonObject("_meta") {
                            put("copilot.mobile.sendType", "steering")
                        }
                    }
                    if (modelJson != null) {
                        put("model", modelJson)
                    }
                }
            }
        }
    } else {
        // Optimistically add turn so UI feels instant
        optimisticTurnIds += msgId
        if (optimisticTurnIds.size > 64) optimisticTurnIds.clear()
        _state.update { state ->
            state.copy(
                errorMessage = null,
                // A probe stops showing the quiet turn as running: a refusal marks it running again, and so does
                // any action it still sends.
                turns = (if (probeRunningTurn) state.turns.map { if (it.isActive && it.state == null) it.copy(isActive = false) else it } else state.turns) + ChatTurn(
                    id = msgId,
                    startedAt = nowIso,
                    userText = trimmed,
                    modelId = modelId,
                    modelReasoningEffort = reasoningEffort,
                    modelContextTier = contextTier,
                    modelProviderId = providerId,
                    isActive = true,
                    attachmentLabels = attachments.map { it.label }
                )
            )
        }
        buildJsonObject {
            put("channel", chatUri)
            put("clientSeq", seq)
            putJsonObject("action") {
                put("type", "chat/turnStarted")
                put("turnId", msgId)
                put("startedAt", nowIso)
                putJsonObject("message") {
                    put("text", trimmed)
                    putJsonObject("origin") {
                        put("kind", "user")
                    }
                    if (attachmentJsonArray != null) {
                        put("attachments", attachmentJsonArray)
                    }
                    if (modelJson != null) {
                        put("model", modelJson)
                    }
                }
            }
        }
    }

    // Bounded: entries are removed by awaitUserMessageAck, which every caller runs.
    if (awaitingSendIds.size > 32) {
        awaitingSendIds.clear()
        hostConfirmedSendIds.clear()
    }
    awaitingSendIds += msgId
    lastSend = AhpSessionClient.LastSend(chatUri, msgId, System.currentTimeMillis())
    val ackEntries = rpcNotifyWithAck("dispatchAction", params)
    if (ackEntries == null) {
        dispatchedSeqs.remove(seq)
        awaitingSendIds.remove(msgId)
        _state.update { s ->
            val rolledBackPending = if (shouldPending) {
                val withoutThis = s.pendingMessages.filterNot { it.id == msgId }
                val prevSteering = replacedSteering
                if (prevSteering != null && withoutThis.none { it.kind == "steering" }) {
                    listOf(prevSteering) + withoutThis
                } else {
                    withoutThis
                }
            } else {
                s.pendingMessages
            }
            val rolledBackTurns = if (shouldPending) {
                s.turns
            } else {
                val withoutThis = s.turns.filterNot { it.id == msgId }
                // The probe never left the socket, so restore the quiet turn's local running flag we cleared above.
                if (probeRunningTurn && runningTurnId != null) markTurnRunning(withoutThis, runningTurnId) else withoutThis
            }
            s.copy(
                turns = rolledBackTurns,
                pendingMessages = rolledBackPending,
                phase = ConnectionPhase.ERROR,
                errorMessage = "实时连接已中断，消息未发出，请点击右上角重连"
            )
        }
        throw IllegalStateException("实时连接已中断，请先重连")
    }
    if (!shouldPending) {
        retryableSends[msgId] = io.github.rinceyuan.pilot.data.RetryableSend(
            sessionUri = subscription.sessionUri,
            turnId = msgId,
            text = trimmed,
            attachments = attachments,
            sentAtMs = System.currentTimeMillis(),
            isRetry = autoRetry,
            sentModel = sentModel,
            asSteering = if (probeRunningTurn) sendAsSteering else null
        )
        // Keep only the latest few: each entry may hold image payloads.
        while (retryableSends.size > 3) {
            retryableSends.values.minByOrNull { it.sentAtMs }?.let { retryableSends.remove(it.turnId) } ?: break
        }
    }
    // The manual selection has now been sent with this message; later remote turns may update it again.
    _state.update { s -> if (s.modelSelectionPinnedByUser) s.copy(modelSelectionPinnedByUser = false) else s }
    val tracked = PendingSendAck(
        acks = ackEntries,
        chatUri = chatUri,
        msgId = msgId,
        wasPending = shouldPending,
        replacedSteering = replacedSteering,
        clientSeq = seq,
        socket = webSocket,
        carriedPinnedModel = sentModel != null && modelOverride == null,
        probedTurnId = runningTurnId?.takeIf { probeRunningTurn }
    )
    val outcome = when {
        !shouldPending -> SendMessageOutcome.STARTED
        sendAsSteering -> SendMessageOutcome.STEERING
        else -> SendMessageOutcome.QUEUED
    }
    return SendUserMessageResult(outcome, tracked)
}


/**
 * Verifies AWPS broker `ack` for all frame(s) of a specific [PendingSendAck]
 * (including multi-part `kind: "chunk"` sends when payload exceeds 900 KiB).
 * Returns `null` when delivered cleanly, or an error message (after rolling back only this send's optimistic UI).
 */
suspend fun AhpSessionClient.awaitUserMessageAck(
    tracked: PendingSendAck?,
    timeoutMs: Long = 5_000L
): String? {
    if (tracked == null) return null
    val effectiveTimeout = when {
        // Queued behind a reconnect's auth gap (placeholder ack id -1): allow the gap plus delivery time.
        tracked.acks.any { it.first < 0 } -> maxOf(timeoutMs, AUTH_GAP_RECONNECT_MAX_MS + 5_000L)
        tracked.acks.size > 1 -> maxOf(timeoutMs, 10_000L)
        else -> timeoutMs
    }
    val waitStartedAtMs = System.currentTimeMillis()
    return try {
        // The relay ack can lag behind the host itself; the host echoing our clientSeq proves it got the message,
        // and rolling back then made the user resend a prompt that was already running.
        fun hostEchoed() = tracked.msgId in hostConfirmedSendIds || (
            tracked.clientSeq != null && tracked.socket != null &&
                webSocket === tracked.socket && tracked.clientSeq !in dispatchedSeqs
            )
        var ok = withTimeoutOrNull(effectiveTimeout) {
            for ((_, def) in tracked.acks) {
                def.await()
            }
            true
        } == true
        // Frames still arriving on the same socket (a running turn streaming) prove the link is up and the ack is only
        // late. Device: a steering send with an image was rolled back after 5 s while the turn kept streaming, so the
        // user resent a message the host already had.
        if (!ok && !hostEchoed() && tracked.socket != null && webSocket === tracked.socket &&
            lastInboundFrameAtMs > waitStartedAtMs
        ) {
            ok = withTimeoutOrNull(SEND_ACK_GRACE_MS) {
                while (!hostEchoed() && !tracked.acks.all { it.second.isCompleted }) kotlinx.coroutines.delay(250L)
                for ((_, def) in tracked.acks) if (def.isCompleted) def.await()
                true
            } == true
        }
        if (ok || hostEchoed()) {
            // The relay forwarded it; the host can still refuse it (a turn already running, expired credentials).
            // Its rollback alone left the typed text lost, since the caller restores the composer only on error.
            awaitHostVerdict(tracked)
        } else {
            // Settle a still-queued placeholder so the gated send is dropped instead of delivered after rollback.
            tracked.acks.forEach { (id, def) -> if (id < 0) def.completeExceptionally(IllegalStateException("send timed out")) }
            // The host handles one connection's messages in order: once it answers a ping, an accepted send has
            // been echoed (allow a moment for the echo, which travels through the relay separately).
            val hostAnswered = runCatchingActive {
                rpcCall("ping", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 3_000L)
            }.isSuccess
            if (hostAnswered) {
                kotlinx.coroutines.delay(400L)
                if (hostEchoed()) return awaitHostVerdict(tracked)
            }
            rollbackUnackedUserMessage(tracked, "消息送达确认超时（${effectiveTimeout / 1000}s），正在检测连接…")
            if (!hostAnswered && !verifyConnectionAlive(timeoutMs = 2_000L)) {
                closeSocketInternal(preserveAwpsResume = true)
                _state.update { s ->
                    if (s.phase == ConnectionPhase.READ_ONLY_HISTORY) s
                    else s.copy(
                        phase = ConnectionPhase.ERROR,
                        connectionProgress = ConnectionProgress(),
                        errorMessage = "实时通道无响应（消息未送达），正在自动重连"
                    )
                }
            }
            "消息送达确认超时，已恢复输入框内容"
        }
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (t is RelayAckRejectedException) {
            val reason = t.message?.takeIf { it.isNotBlank() } ?: "AWPS 拒绝转发"
            rollbackUnackedUserMessage(tracked, "消息未被中继确认: $reason")
            return "消息送达失败（$reason），已恢复输入框内容"
        }
        // The connection dropped before the ack: the host may well have the message already. Rolling back at once
        // restored it into the composer while the reconnect then showed the turn running, inviting a duplicate.
        // Wait for the reconnect to show (echo or snapshot) whether the host got it.
        if (awaitHostConfirmationAfterDrop(tracked)) return null
        // Rejected after the reconnect: its rollback already ran; report the host's reason instead of "unsure".
        if (hostRejectedSends.containsKey(tracked.msgId)) return awaitHostVerdict(tracked)
        // The pending list now comes from the host's post-reconnect state; a replaced steering message missing
        // from it was consumed meanwhile, and restoring it would show a steering entry the host never runs.
        rollbackUnackedUserMessage(tracked, "连接中断，未能确认消息是否送达", restoreReplacedSteering = false)
        "连接中断，未能确认消息已送达，已恢复输入框内容（若对话中已出现该消息，无需重发）"
    } finally {
        for ((ackId, _) in tracked.acks) {
            pendingAcks.remove(ackId)
        }
        awaitingSendIds.remove(tracked.msgId)
        hostConfirmedSendIds.remove(tracked.msgId)
        hostRejectedSends.remove(tracked.msgId)
    }
}

/** Extra wait for a late relay ack while the same socket keeps receiving frames. */
internal const val SEND_ACK_GRACE_MS = 10_000L

/**
 * After the relay ack: null once the host echoes [tracked] (or nothing is heard within [HOST_VERDICT_WAIT_MS]),
 * an error message when the host rejected it (its optimistic turn / pending entry is already rolled back).
 */
private suspend fun AhpSessionClient.awaitHostVerdict(tracked: PendingSendAck): String? {
    val deadline = System.currentTimeMillis() + HOST_VERDICT_WAIT_MS
    while (true) {
        hostRejectedSends[tracked.msgId]?.let { reason ->
            return if (reason.contains("重新认证")) {
                "宿主机认证已过期并已自动重新认证，消息未执行，已放回输入框，请重发"
            } else {
                "$reason，消息已放回输入框"
            }
        }
        if (tracked.msgId in hostConfirmedSendIds || System.currentTimeMillis() >= deadline) return null
        // The socket that carried it went (screen off, network loss, a switch) before the host's verdict, which died
        // with it: a refused send was reported as delivered and stayed a running ghost turn (fuzz). Let the reconnect
        // tell; with another chat shown that is not known, and the send is reported as unconfirmed.
        if (tracked.socket != null && webSocket !== tracked.socket) {
            if (awaitHostConfirmationAfterDrop(tracked)) return null
            if (hostRejectedSends.containsKey(tracked.msgId)) continue
            rollbackUnackedUserMessage(tracked, "连接中断，未能确认消息是否送达", restoreReplacedSteering = false)
            return "连接中断，未能确认消息已送达，已恢复输入框内容（若对话中已出现该消息，无需重发）"
        }
        kotlinx.coroutines.delay(100L)
    }
}

internal const val HOST_VERDICT_WAIT_MS = 3_000L

/** Waits for a reconnect to show the host's copy of [tracked]; false when it never appears or the chat changed. */
private suspend fun AhpSessionClient.awaitHostConfirmationAfterDrop(tracked: PendingSendAck): Boolean {
    val deadline = System.currentTimeMillis() + SEND_CONFIRM_AFTER_DROP_MS
    var connectedSinceMs = 0L
    while (System.currentTimeMillis() < deadline) {
        if (tracked.msgId in hostConfirmedSendIds) return true
        if (hostRejectedSends.containsKey(tracked.msgId)) return false
        val s = _state.value
        if (s.chatUri != null && s.chatUri != tracked.chatUri) return false
        if (s.phase == ConnectionPhase.CONNECTED && s.chatUri == tracked.chatUri) {
            if (connectedSinceMs == 0L) connectedSinceMs = System.currentTimeMillis()
            // Reconnected and caught up (replay or snapshot) without the message: the host never got it.
            if (System.currentTimeMillis() - connectedSinceMs > 2_000L) return false
        } else {
            connectedSinceMs = 0L
        }
        kotlinx.coroutines.delay(200L)
    }
    return tracked.msgId in hostConfirmedSendIds
}

internal const val SEND_CONFIRM_AFTER_DROP_MS = 25_000L

internal fun AhpSessionClient.rollbackUnackedUserMessage(
    tracked: PendingSendAck,
    errorBanner: String,
    restoreReplacedSteering: Boolean = true
) {
    // Also when the user already left the chat (its cached snapshot), see rollBackInChat.
    rollBackInChat(
        tracked.chatUri,
        turns = { turns ->
            if (tracked.wasPending) turns else {
                val withoutThis = turns.filterNot { it.id == tracked.msgId }
                // The probe cleared the quiet turn's running flag and no refusal came to set it again: a turn waiting
                // for the user's approval sends nothing that would, and the chat looked idle (fuzz).
                val probed = tracked.probedTurnId
                if (probed != null && withoutThis.any { it.id == probed && !it.isActive && it.state == null }) {
                    markTurnRunning(withoutThis, probed)
                } else withoutThis
            }
        },
        pending = { pending ->
            if (!tracked.wasPending) pending else {
                val withoutThis = pending.filterNot { it.id == tracked.msgId }
                val prevSteering = tracked.replacedSteering?.takeIf { restoreReplacedSteering }
                if (prevSteering != null && withoutThis.none { it.kind == "steering" }) {
                    listOf(prevSteering) + withoutThis
                } else {
                    withoutThis
                }
            }
        },
        onScreen = { s ->
            s.copy(
                // The message did not go out, so neither did the picked model; keep it for the manual resend.
                modelSelectionPinnedByUser = s.modelSelectionPinnedByUser || tracked.carriedPinnedModel,
                errorMessage = errorBanner
            )
        }
    )
}

/** Key under which an interaction (approval, result approval, input answer) awaits the host's echo. */
internal fun interactionKey(action: JsonObject): String? {
    val type = action["type"]?.jsonPrimitive?.contentOrNull ?: return null
    val toolCallId = action["toolCallId"]?.jsonPrimitive?.contentOrNull
    return when (type) {
        "chat/toolCallConfirmed" -> toolCallId?.let { "confirm:$it" }
        "chat/toolCallResultConfirmed" -> toolCallId?.let { "result:$it" }
        "chat/inputCompleted" -> action["requestId"]?.jsonPrimitive?.contentOrNull?.let { "input:$it" }
        else -> null
    }
}

/**
 * Approvals and input answers are shown as done at once. A frame lost with a dying socket left the phone showing
 * "running" / "answered" while the host still waited, with no button left to retry. Until the host echoes it,
 * resend it once a new connection to the same chat is up (a duplicate the host already had is rejected, which
 * triggers the usual resync).
 */
internal fun AhpSessionClient.trackUnconfirmedInteraction(chatUri: String, action: JsonObject) {
    val key = interactionKey(action) ?: return
    val requestId = action["requestId"]?.jsonPrimitive?.contentOrNull
    val turnId = action["turnId"]?.jsonPrimitive?.contentOrNull
        ?: _state.value.turns.firstOrNull { t -> t.parts.any { it is ChatPart.InputRequest && it.id == requestId } }?.id
    val token = AhpSessionClient.UnconfirmedInteraction(turnId)
    unconfirmedInteractions[key] = token
    val sentOn = webSocket
    backfillScope.launch {
        var socket = sentOn
        var resends = 0
        val deadline = System.currentTimeMillis() + INTERACTION_CONFIRM_MS
        try {
            while (System.currentTimeMillis() < deadline && unconfirmedInteractions[key] === token) {
                val s = _state.value
                val ws = webSocket
                // A held replay may still carry the echo: wait until it is applied. While another chat is shown this
                // keeps waiting for the user's return: giving up left the approval shown as applied in the chat's
                // cached snapshot while the host still waited for it (fuzz).
                if (ws != null && ws !== socket && s.phase == ConnectionPhase.CONNECTED &&
                    s.chatUri == chatUri && currentChatUri == chatUri && !isReplayGated(chatUri)
                ) {
                    if (resends >= 2) return@launch
                    resends++
                    socket = ws
                    val seq = nextTrackedClientSeq()
                    val sent = rpcNotify("dispatchAction", buildJsonObject {
                        put("channel", chatUri)
                        put("clientSeq", seq)
                        put("action", action)
                    })
                    if (!sent) dispatchedSeqs.remove(seq)
                    onDiagEvent?.invoke("AhpPerf", "resent unconfirmed $key after reconnect (sent=$sent)")
                }
                kotlinx.coroutines.delay(250L)
            }
        } finally {
            unconfirmedInteractions.remove(key, token)
        }
    }
}

internal const val INTERACTION_CONFIRM_MS = 90_000L

/**
 * Reorders queued pending messages via `chat/queuedMessagesReordered`.
 */
fun AhpSessionClient.reorderQueuedMessages(orderedQueuedIds: List<String>): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    if (orderedQueuedIds.size < 2) return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/queuedMessagesReordered")
            put("order", buildJsonArray { orderedQueuedIds.forEach { add(JsonPrimitive(it)) } })
        }
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) {
        dispatchedSeqs.remove(seq)
        return false
    }
    _state.update { s ->
        val steering = s.pendingMessages.filter { it.kind == "steering" }
        val queued = s.pendingMessages.filter { it.kind != "steering" }
        val byId = queued.associateBy { it.id }
        val reordered = orderedQueuedIds.mapNotNull { byId[it] }
        val remaining = queued.filterNot { it.id in orderedQueuedIds }
        s.copy(pendingMessages = steering + reordered + remaining)
    }
    return true
}

/**
 * Approves or denies a pending tool call confirmation (`chat/toolCallConfirmed`),
 * optionally sending `editedToolInput` on approval or `userSuggestion` + `reasonMessage` on denial.
 */
fun AhpSessionClient.confirmToolCall(
    turnId: String,
    toolCallId: String,
    approved: Boolean,
    selectedOptionId: String? = null,
    editedToolInput: String? = null,
    userSuggestion: String? = null
): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val trimmedSuggestion = userSuggestion?.trim().orEmpty()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/toolCallConfirmed")
            put("turnId", turnId)
            put("toolCallId", toolCallId)
            put("approved", approved)
            if (approved) {
                put("confirmed", "user-action")
            } else {
                put("reason", "denied")
                if (trimmedSuggestion.isNotEmpty()) {
                    put("reasonMessage", trimmedSuggestion)
                    putJsonObject("userSuggestion") {
                        put("text", trimmedSuggestion)
                        putJsonObject("origin") {
                            put("kind", "user")
                        }
                    }
                }
            }
            if (!selectedOptionId.isNullOrBlank()) {
                put("selectedOptionId", selectedOptionId)
            }
            if (approved && !editedToolInput.isNullOrBlank()) {
                put("editedToolInput", editedToolInput)
            }
        }
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) {
        dispatchedSeqs.remove(seq)
        return false
    }
    trackUnconfirmedInteraction(chatUri, params["action"] as JsonObject)
    val optimisticAction = buildJsonObject {
        put("type", "chat/toolCallConfirmed")
        put("turnId", turnId)
        put("toolCallId", toolCallId)
        put("approved", approved)
        if (approved && !editedToolInput.isNullOrBlank()) {
            put("editedToolInput", editedToolInput)
        }
    }
    _state.update { s -> s.copy(turns = AhpParser.reduceAction(s.turns, optimisticAction)) }
    return true
}

/**
 * Loads full externalized tool output from a `ToolResultResourceContent` (`ahp-content:` URI)
 * via `resourceRead`, keeping the head + tail error stack when very large.
 */
suspend fun AhpSessionClient.loadFullToolOutput(turnId: String, toolCallId: String, resourceUri: String) {
    val chatUri = currentChatUri ?: return
    fun updateTool(transform: (ChatPart.ToolCall) -> ChatPart.ToolCall) {
        _state.update { s ->
            if (currentChatUri != chatUri || s.chatUri != chatUri) return@update s
            s.copy(
                turns = s.turns.map { t ->
                    if (t.id != turnId) t
                    else t.copy(
                        parts = t.parts.map { p ->
                            if (p is ChatPart.ToolCall && p.id == toolCallId) transform(p) else p
                        }
                    )
                }
            )
        }
    }
    updateTool { it.copy(isLoadingFullOutput = true) }
    val result = runCatchingActive {
        val res = rpcCall(
            "resourceRead",
            buildJsonObject {
                put("channel", "ahp-root://")
                put("uri", resourceUri)
            },
            timeoutMs = 15_000
        ).jsonObject
        val data = res["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val encoding = res["encoding"]?.jsonPrimitive?.contentOrNull?.lowercase()
        val decoded = if (encoding == "base64") {
            String(Base64.getDecoder().decode(data.replace("\r", "").replace("\n", "")), Charsets.UTF_8)
        } else {
            data
        }
        if (decoded.length > 24_000) {
            decoded.take(8_000) + "\n\n... [中间省略 ${decoded.length - 24_000} 字] ...\n\n" + decoded.takeLast(16_000)
        } else {
            decoded
        }
    }
    result.onSuccess { text ->
        updateTool {
            it.copy(
                output = text.ifBlank { it.output },
                outputResourceUri = null,
                isLoadingFullOutput = false
            )
        }
    }.onFailure { err ->
        Log.w("AhpClient", "loadFullToolOutput failed for $resourceUri: ${err.message}")
        updateTool { it.copy(isLoadingFullOutput = false) }
    }
}

/**
 * Approves or denies a pending tool call result confirmation (`chat/toolCallResultConfirmed`).
 */
fun AhpSessionClient.confirmToolCallResult(
    turnId: String,
    toolCallId: String,
    approved: Boolean
): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/toolCallResultConfirmed")
            put("turnId", turnId)
            put("toolCallId", toolCallId)
            put("approved", approved)
        }
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) {
        dispatchedSeqs.remove(seq)
        return false
    }
    trackUnconfirmedInteraction(chatUri, params["action"] as JsonObject)
    val optimisticAction = buildJsonObject {
        put("type", "chat/toolCallResultConfirmed")
        put("turnId", turnId)
        put("toolCallId", toolCallId)
        put("approved", approved)
    }
    _state.update { s -> s.copy(turns = AhpParser.reduceAction(s.turns, optimisticAction)) }
    return true
}

/**
 * Completes an interactive `ask_user` / `chat/inputRequested` prompt (`chat/inputCompleted`).
 * `response` is one of `"accept"`, `"decline"`, `"cancel"`.
 */
fun AhpSessionClient.completeInputRequest(
    requestId: String,
    response: String,
    answers: Map<String, ChatInputAnswerPayload> = emptyMap()
): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val answersJson = if (response != "cancel" && answers.isNotEmpty()) {
        buildJsonObject {
            for ((questionId, payload) in answers) {
                putJsonObject(questionId) {
                    put("state", "submitted")
                    putJsonObject("value") {
                        when (payload) {
                            is ChatInputAnswerPayload.Text -> {
                                put("kind", "text")
                                put("value", payload.value)
                            }
                            is ChatInputAnswerPayload.BooleanVal -> {
                                put("kind", "boolean")
                                put("value", payload.value)
                            }
                            is ChatInputAnswerPayload.NumberVal -> {
                                put("kind", "number")
                                if (payload.isInteger) {
                                    put("value", payload.value.toLong())
                                } else {
                                    put("value", payload.value)
                                }
                            }
                            is ChatInputAnswerPayload.Selected -> {
                                put("kind", "selected")
                                if (payload.optionId != null) {
                                    put("value", payload.optionId)
                                } else {
                                    put("value", kotlinx.serialization.json.JsonNull)
                                }
                                val ff = payload.freeform?.trim()
                                if (!ff.isNullOrEmpty()) {
                                    put("freeformValues", buildJsonArray { add(JsonPrimitive(ff)) })
                                }
                            }
                            is ChatInputAnswerPayload.SelectedMany -> {
                                put("kind", "selected-many")
                                put("value", buildJsonArray { payload.optionIds.forEach { add(JsonPrimitive(it)) } })
                                val ff = payload.freeform.map { it.trim() }.filter { it.isNotEmpty() }
                                if (ff.isNotEmpty()) {
                                    put("freeformValues", buildJsonArray { ff.forEach { add(JsonPrimitive(it)) } })
                                }
                            }
                        }
                    }
                }
            }
        }
    } else null

    val actionObj = buildJsonObject {
        put("type", "chat/inputCompleted")
        put("requestId", requestId)
        put("response", response)
        if (answersJson != null) {
            put("answers", answersJson)
        }
    }
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        put("action", actionObj)
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) {
        dispatchedSeqs.remove(seq)
        return false
    }
    trackUnconfirmedInteraction(chatUri, params["action"] as JsonObject)
    _state.update { s -> s.copy(turns = AhpParser.reduceAction(s.turns, actionObj)) }
    return true
}

/**
 * Fetches session plan & TODO list via AHP `extensions/getPlan` RPC.
 */
suspend fun AhpSessionClient.fetchSessionPlan(): SessionPlanState {
    val sessionUri = currentSessionUri ?: return SessionPlanState(loaded = true, exists = false)
    _state.update { s ->
        if (s.sessionUri != sessionUri) s
        else s.copy(planState = s.planState.copy(isLoading = true, errorMessage = null))
    }
    return try {
        val res = rpcCall(
            "extensions/getPlan",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 12_000
        ).jsonObject
        val parsed = AhpParser.parseGetPlanResult(res)
        if (currentSessionUri == sessionUri) {
            _state.update { s -> if (s.sessionUri == sessionUri) s.copy(planState = parsed) else s }
        }
        parsed
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        val msg = t.message.orEmpty()
        val next = if (msg.contains("-32601") || msg.contains("Method not found", ignoreCase = true)) {
            SessionPlanState(isLoading = false, loaded = true, exists = false)
        } else {
            _state.value.planState.copy(isLoading = false, loaded = true, errorMessage = msg.ifBlank { "读取计划失败" })
        }
        if (currentSessionUri == sessionUri) {
            _state.update { s -> if (s.sessionUri == sessionUri) s.copy(planState = next) else s }
        }
        next
    }
}

/**
 * Updates the remote session's `plan.md` directly via `extensions/updatePlan`.
 */
suspend fun AhpSessionClient.updateSessionPlan(content: String): Boolean {
    val sessionUri = currentSessionUri ?: run {
        _state.update { s ->
            s.copy(
                planState = s.planState.copy(
                    isLoading = false,
                    errorMessage = "保存计划失败: 连接已断开，请重连后再保存"
                )
            )
        }
        return false
    }
    _state.update { s ->
        if (s.sessionUri != sessionUri) s
        else s.copy(planState = s.planState.copy(isLoading = true, errorMessage = null))
    }
    return try {
        rpcCall(
            "extensions/updatePlan",
            buildJsonObject {
                put("channel", sessionUri)
                put("content", content)
            },
            timeoutMs = 12_000
        )
        if (currentSessionUri == sessionUri) {
            _state.update { s ->
                if (s.sessionUri != sessionUri) s
                else s.copy(
                    planState = s.planState.copy(
                        isLoading = false,
                        loaded = true,
                        exists = content.isNotBlank(),
                        content = content,
                        errorMessage = null
                    )
                )
            }
        }
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (currentSessionUri == sessionUri) {
            _state.update { s ->
                if (s.sessionUri != sessionUri) s
                else s.copy(
                    planState = s.planState.copy(
                        isLoading = false,
                        errorMessage = "保存计划失败: ${t.message ?: "未知错误"}"
                    )
                )
            }
        }
        false
    }
}

/**
 * Deletes / clears the remote session's `plan.md` via `extensions/deletePlan`.
 */
suspend fun AhpSessionClient.deleteSessionPlan(): Boolean {
    val sessionUri = currentSessionUri ?: return false
    _state.update { s ->
        if (s.sessionUri != sessionUri) s
        else s.copy(planState = s.planState.copy(isLoading = true, errorMessage = null))
    }
    return try {
        rpcCall(
            "extensions/deletePlan",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 12_000
        )
        if (currentSessionUri == sessionUri) {
            _state.update { s ->
                if (s.sessionUri != sessionUri) s
                else s.copy(
                    planState = s.planState.copy(
                        isLoading = false,
                        loaded = true,
                        exists = false,
                        content = "",
                        errorMessage = null
                    )
                )
            }
        }
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (currentSessionUri == sessionUri) {
            _state.update { s ->
                if (s.sessionUri != sessionUri) s
                else s.copy(
                    planState = s.planState.copy(
                        isLoading = false,
                        errorMessage = "清空计划失败: ${t.message ?: "未知错误"}"
                    )
                )
            }
        }
        false
    }
}

fun AhpSessionClient.dismissSteeringConsumedNotice() {
    _state.update { it.copy(steeringConsumedNotice = null) }
}

/**
 * Removes a queued/steering pending message before it is dispatched on the host.
 */
fun AhpSessionClient.cancelPendingMessage(id: String, kind: String = "queued"): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/pendingMessageRemoved")
            put("id", id)
            put("kind", kind)
        }
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) {
        dispatchedSeqs.remove(seq)
    }
    return sent
}

/**
 * Cancels / aborts the currently active streaming turn on the host.
 */
fun AhpSessionClient.cancelActiveTurn(): Boolean {
    val state = _state.value
    val activeId = state.activeTurnId ?: return false
    // Ending a turn whose work already finished (the host failed to end it) is shown as the completion it was.
    if (state.turns.firstOrNull { it.id == activeId }?.let(AhpParser::endsWithCompletedTaskComplete) == true) {
        silentlyEndedTurnIds += activeId
    }
    return cancelTurn(activeId)
}

internal fun turnElapsedMs(startedAt: String?, nowMs: Long = System.currentTimeMillis()): Long {
    val raw = startedAt?.trim().orEmpty()
    val startMs = raw.toLongOrNull() ?: runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull() ?: return 0L
    return (nowMs - startMs).coerceAtLeast(0L)
}

/** Dispatches `chat/turnCancelled` for [activeId] in the current chat. */
fun AhpSessionClient.cancelTurn(activeId: String): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/turnCancelled")
            put("turnId", activeId)
            // Required by the spec (the producer's own elapsed time); unknown start counts as 0.
            put("duration", turnElapsedMs(_state.value.turns.firstOrNull { it.id == activeId }?.startedAt))
        }
    }
    val sent = rpcNotify("dispatchAction", params)
    if (!sent) dispatchedSeqs.remove(seq) else cancelAttemptedTurnIds += activeId
    onDiagEvent?.invoke("AhpPerf", "cancelTurn dispatched turn=$activeId sent=$sent")
    return sent
}

/**
 * Resumes a previously interrupted/cancelled turn via `chat/turnResume`.
 */
fun AhpSessionClient.resumeTurn(turnId: String): Boolean {
    val chatUri = chatUriForUserAction() ?: return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/turnResume")
            put("turnId", turnId)
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
        return false
    }
    val optimistic = buildJsonObject {
        put("type", "chat/turnResume")
        put("turnId", turnId)
    }
    _state.update { s -> s.copy(turns = AhpParser.reduceAction(s.turns, optimistic), errorMessage = null) }
    return true
}

/**
 * One-tap toggle for session-level approve-all. Tries `extensions/setSessionApproveAll`
 * first (Copilot CLI 1.0.129 native RPC) and falls back to `session/configChanged` (`approvalMode`).
 */
suspend fun AhpSessionClient.setSessionApproveAll(enabled: Boolean): Boolean {
    val sessionUri = currentSessionUri ?: return false
    val targetMode = if (enabled) "allow-all" else "manual"
    val rpcOk = runCatchingActive {
        rpcCall(
            "extensions/setSessionApproveAll",
            buildJsonObject {
                put("channel", sessionUri)
                put("enabled", enabled)
            },
            timeoutMs = 8_000
        )
        true
    }.getOrDefault(false)
    if (rpcOk) {
        if (currentSessionUri == sessionUri) {
            _state.update { s ->
                if (s.sessionUri == sessionUri) s.copy(approvalMode = targetMode, effectiveApprovalMode = targetMode)
                else s
            }
        }
        return true
    }
    if (currentSessionUri != sessionUri) return false
    return updateSessionConfig("approvalMode", targetMode)
}

/**
 * Fetches running background tasks (`extensions/getBackgroundTasks`) and Autopilot objective
 * (`extensions/getAutopilotObjectiveState`) for the active live session.
 */
suspend fun AhpSessionClient.fetchBackgroundAndAutopilotStatus(askObjectiveAnyway: Boolean = false) {
    val sessionUri = currentSessionUri ?: return
    val bgRes = runCatchingActive {
        rpcCall(
            "extensions/getBackgroundTasks",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 8_000
        ).jsonObject
    }.getOrNull()
    val envId = connectedEnvId
    val objRes = if (!askObjectiveAnyway && autopilotObjectiveUnsupported(envId)) null else runCatchingActive {
        rpcCall(
            "extensions/getAutopilotObjectiveState",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 8_000
        ).jsonObject
    }.onSuccess {
        if (envId != null) noteAutopilotObjectiveSupport(envId, refusal = null)
    }.onFailure { e ->
        // The host's own answer, not a lost connection or a timeout; and about the method, not this session or
        // connection (auth gap, session unloaded or gone, permission), which a host implementing it answers too.
        if (envId != null && e is AhpRpcException && e.code !in OBJECTIVE_REFUSAL_NOT_ABOUT_SUPPORT) {
            noteAutopilotObjectiveSupport(envId, refusal = e)
        }
    }.getOrNull()
    if (currentSessionUri != sessionUri) return
    _state.update { s ->
        if (s.sessionUri != sessionUri) return@update s
        val tasks = bgRes?.let(AhpParser::parseBackgroundTasksResult) ?: s.backgroundWork
        val obj = objRes?.let(AhpParser::parseAutopilotObjectiveResult) ?: s.autopilotObjective
        s.copy(backgroundWork = tasks, autopilotObjective = obj)
    }
}

/** RPC errors about the session or connection (not found, not initialized, auth, permission, ...), not the method. */
private val OBJECTIVE_REFUSAL_NOT_ABOUT_SUPPORT = setOf(-32001, -32007, -32008, AhpRpcException.AHP_PERMISSION_DENIED, -32011)

/**
 * Renames the active remote session via `session/titleChanged`.
 */
fun AhpSessionClient.renameSession(newTitle: String): Boolean {
    // A passive (read-only) connection has every dispatch refused.
    if (isPassiveConnection) return false
    val sessionUri = currentSessionUri ?: return false
    val clean = newTitle.trim()
    if (clean.isEmpty()) return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", sessionUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "session/titleChanged")
            put("title", clean)
        }
    }
    val previous = _state.value.sessionTitle
    val undo: (LiveSessionState) -> LiveSessionState = { s -> if (s.sessionTitle == clean) s.copy(sessionTitle = previous) else s }
    // Registered before sending: a quick refusal could arrive before the send returned and left the new title shown.
    sessionActionRollbacks[seq] = sessionUri to undo
    _state.update { it.copy(sessionTitle = clean) }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
        sessionActionRollbacks.remove(seq)
        _state.update(undo)
        return false
    }
    return true
}

/**
 * Refreshes the list of compaction checkpoints via `extensions/listCheckpoints`.
 */
suspend fun AhpSessionClient.refreshCheckpoints() {
    val sessionUri = currentSessionUri ?: return
    val res = runCatchingActive {
        rpcCall(
            "extensions/listCheckpoints",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 8_000
        )
    }.getOrNull() ?: return
    val fresh = AhpParser.parseCheckpoints(res)
    if (fresh.isNotEmpty() && currentSessionUri == sessionUri) {
        _state.update { s ->
            if (s.sessionUri != sessionUri) return@update s
            val byNum = s.checkpoints.associateBy { it.number }
            val merged = fresh.map { cp ->
                val prev = byNum[cp.number]
                if (prev?.content != null) cp.copy(content = prev.content) else cp
            }
            s.copy(checkpoints = merged)
        }
    }
}

/**
 * Reads full markdown content of a compaction checkpoint via `extensions/readCheckpoint`.
 */
suspend fun AhpSessionClient.readCheckpoint(checkpointNumber: Int) {
    val sessionUri = currentSessionUri ?: return
    _state.update { s ->
        if (s.sessionUri != sessionUri) s
        else s.copy(checkpoints = s.checkpoints.map { if (it.number == checkpointNumber) it.copy(isLoading = true, loadError = null) else it })
    }
    var loadError: String? = null
    val content = runCatchingActive {
        val res = rpcCall(
            "extensions/readCheckpoint",
            buildJsonObject {
                put("channel", sessionUri)
                put("checkpointNumber", checkpointNumber)
            },
            timeoutMs = 10_000
        ).jsonObject
        res["content"]?.jsonPrimitive?.contentOrNull
            ?: res["markdown"]?.jsonPrimitive?.contentOrNull
            ?: res["text"]?.jsonPrimitive?.contentOrNull
            ?: "(检查点暂无正文内容)"
    }.getOrElse { err ->
        loadError = "读取检查点失败: ${err.message ?: "未知错误"}"
        null
    }
    if (currentSessionUri != sessionUri) return
    _state.update { s ->
        if (s.sessionUri != sessionUri) return@update s
        s.copy(
            checkpoints = s.checkpoints.map {
                if (it.number == checkpointNumber) it.copy(content = content ?: it.content, isLoading = false, loadError = loadError) else it
            }
        )
    }
}

/**
 * Broadcasts the local draft text across connected clients via `chat/draftChanged`.
 */
fun AhpSessionClient.syncDraftToHost(text: String) {
    val chatUri = chatUriForUserAction() ?: return
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", chatUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", "chat/draftChanged")
            // No draft clears it (the spec's `undefined`; null is not a message).
            if (text.isNotBlank()) {
                putJsonObject("draft") {
                    put("text", text)
                    putJsonObject("origin") {
                        put("kind", "user")
                    }
                }
            }
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
    }
}

fun AhpSessionClient.dismissAutoTierFailure() {
    _state.update { it.copy(autoTierFailure = null) }
}

fun AhpSessionClient.consumeRemoteDraft() {
    _state.update { it.copy(remoteDraftText = null) }
}

/**
 * Updates a session-mutable config key (e.g. `mode` or `approvalMode`) on the live session.
 */
fun AhpSessionClient.updateSessionConfig(key: String, value: String): Boolean {
    val sessionUri = currentSessionUri ?: return false
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", sessionUri)
        put("clientSeq", seq)
        putJsonObject("action") {
            // SessionConfigChangedAction carries `config` (merged into the session's values); a key/value pair was
            // ignored by the host while the UI showed the new mode as applied.
            put("type", "session/configChanged")
            putJsonObject("config") { put(key, value) }
        }
    }
    // Recorded and applied optimistically before sending so a fast rejection on the WS thread
    // cannot run undoRejectedConfig before the optimistic value is written and then get overwritten.
    synchronized(configRollbacks) {
        val before = _state.value
        configRollbacks[seq] = AhpSessionClient.ConfigRollback(
            key = key,
            value = value,
            previous = if (key == "mode") before.sessionMode else before.approvalMode,
            previousEffective = before.effectiveApprovalMode,
            sessionUri = before.sessionUri
        )
        while (configRollbacks.size > 8) configRollbacks.remove(configRollbacks.keys.first())
        _state.update { s ->
            when (key) {
                "mode" -> s.copy(sessionMode = value)
                "approvalMode" -> s.copy(approvalMode = value, effectiveApprovalMode = value)
                else -> s
            }
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
        val removed = synchronized(configRollbacks) { configRollbacks.remove(seq) }
        if (removed != null) undoRejectedConfig(removed, recordRejection = false)
        return false
    }
    return true
}


/**
 * Invokes `extensions/repairSandbox` on the host to verify/repair sandbox requirements.
 */
suspend fun AhpSessionClient.repairSandbox(): Result<String> {
    val sessionUri = currentSessionUri
        ?: return Result.failure(IllegalStateException("未连接到远程会话"))
    return runCatchingActive {
        val res = rpcCall(
            "extensions/repairSandbox",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = 20_000
        )
        val obj = res as? JsonObject
        val status = obj?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
        val restartRequired = obj?.get("restartRequired")?.jsonPrimitive?.booleanOrNull == true
        val msg = obj?.get("message")?.jsonPrimitive?.contentOrNull
            ?: obj?.get("detail")?.jsonPrimitive?.contentOrNull
        when {
            !msg.isNullOrBlank() -> msg
            restartRequired -> "沙箱已修复（状态: ${status.ifBlank { "restartRequired" }}），宿主机需要重启会话以生效"
            status.isNotBlank() -> "沙箱修复完成（状态: $status）"
            else -> "沙箱修复请求已执行"
        }
    }
}

/**
 * Force-disposes a stuck host shell/terminal via `extensions/forceDisposeTerminal`
 * with audited `force = true` and a sanitized single-line `reason` (no control characters).
 */
suspend fun AhpSessionClient.forceDisposeTerminal(item: BackgroundWorkItem): Result<String> {
    val sessionUri = currentSessionUri
    val targetChannel = item.resourceUri?.takeIf { it.isNotBlank() }
        ?: if (item.id.startsWith("ahp-")) item.id else "ahp-terminal:/${item.id}"
    return runCatchingActive {
        rpcCall(
            "extensions/forceDisposeTerminal",
            buildJsonObject {
                put("channel", targetChannel)
                put("force", true)
                put("reason", "Remote operator forced disposal from mobile client")
            },
            timeoutMs = 15_000
        )
        if (sessionUri == null || currentSessionUri == sessionUri) {
            _state.update { s ->
                if (sessionUri != null && s.sessionUri != sessionUri) s
                else s.copy(backgroundWork = s.backgroundWork.filterNot { it.id == item.id })
            }
        }
        "已强杀终端任务: ${item.label.take(40)}"
    }
}

/**
 * Disposes / closes the currently attached remote session on the Windows host.
 */
suspend fun AhpSessionClient.disposeCurrentSession(expectedSessionUri: String? = null) {
    // Returning quietly here made the caller report success (and hide the session) for a no-op.
    val sessionUri = currentSessionUri ?: throw IllegalStateException("实时连接已断开，请重连后再销毁")
    if (expectedSessionUri != null && expectedSessionUri != sessionUri) {
        throw IllegalStateException("当前连接的会话已切换，未执行销毁")
    }
    // Dispose first: unsubscribing before a failed RPC left a chat that looked live but was detached.
    rpcCall("disposeSession", buildJsonObject { put("channel", sessionUri) })
    // Another session opened meanwhile: detaching now would tear that one down.
    if (currentSessionUri != sessionUri) return
    unsubscribeCurrent(keepQueuedSends = false)
    _state.update {
        it.copy(
            sessionUri = null,
            chatUri = null,
            turns = emptyList(),
            pendingMessages = emptyList(),
            compaction = CompactionStatus(),
            activityStatus = "",
            usageInfo = null,
            changes = null,
            mcpServers = emptyList(),
            planState = SessionPlanState(),
            errorMessage = null,
            phase = ConnectionPhase.DISCONNECTED
        )
    }
}

// --- Live Changeset Diff Viewer & Operations ---

internal fun AhpSessionClient.toFileUri(pathOrUri: String): String {
    val trimmed = pathOrUri.trim()
    if (trimmed.startsWith("file://") || trimmed.startsWith("ahp-")) return trimmed
    // Only what a URI parser would misread is escaped: `#` starts a fragment, `?` a query and `%` an escape
    // (C:\Projects\C#\App reached the host as C:\Projects\C). The host's parser copes with the rest.
    val normalized = trimmed.replace('\\', '/')
        .replace("%", "%25").replace("#", "%23").replace("?", "%3F")
    return if (normalized.startsWith("/")) "file://$normalized" else "file:///$normalized"
}

internal fun AhpSessionClient.resolveChangesetUri(sessionUri: String, rawTemplate: String): String {
    val raw = rawTemplate.trim()
    return when {
        raw.startsWith("/") -> sessionUri.trimEnd('/') + raw
        !raw.substringBefore('/').contains(':') -> sessionUri.trimEnd('/') + "/" + raw
        else -> raw
    }
}

suspend fun AhpSessionClient.openChangeset(uriOverride: String? = null, labelOverride: String? = null) {
    val sessionUri = currentSessionUri ?: return
    val sessionId = sessionUri.removePrefix("ahp-session:/").trim()
    val concreteDescs = _state.value.changesets.filter { !it.uriTemplate.contains("{") }
    var requestGen = 0L
    // Changeset actions that arrive between the subscribe reply (socket thread) and the snapshot landing in the
    // state were dropped (channel not current yet) or overwritten by it; they are held and replayed instead.
    val buffers = HashMap<String, MutableList<Pair<Long?, JsonObject>>>()
    val fromSeqs = HashMap<String, Long?>()
    fun dropBuffer(uri: String) {
        buffers.remove(uri)?.let { pendingExtraActions.remove(uri, it) }
    }

    suspend fun subscribeOne(targetUri: String, label: String): ChangesetViewerState {
        val buffer = mutableListOf<Pair<Long?, JsonObject>>()
        buffers[targetUri] = buffer
        pendingExtraActions[targetUri] = buffer
        val snapResp = try {
            rpcCall("subscribe", buildJsonObject { put("channel", targetUri) }, timeoutMs = 15_000).jsonObject
        } catch (ce: kotlinx.coroutines.CancellationException) {
            dropBuffer(targetUri)
            // The host may still complete the subscription; drop it so it does not keep streaming.
            runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", targetUri) }) }
            throw ce
        } catch (t: Throwable) {
            dropBuffer(targetUri)
            throw t
        }
        if (currentSessionUri != sessionUri || changesetRequestGen.get() != requestGen) {
            dropBuffer(targetUri)
            runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", targetUri) }) }
            throw kotlinx.coroutines.CancellationException("Session switched while subscribing changeset")
        }
        val snapObj = snapResp["snapshot"] as? JsonObject
        fromSeqs[targetUri] = snapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull
        updateServerSeq(snapObj?.get("fromSeq")?.jsonPrimitive?.longOrNull)
        val stateObj = snapObj?.get("state") as? JsonObject ?: buildJsonObject {}
        currentChangesetUri = targetUri
        val parsed = AhpParser.parseChangesetSnapshot(targetUri, label, stateObj)
        Log.d("AhpClient", "openChangeset($targetUri) status=${parsed.status} files=${parsed.files.size}")
        return parsed
    }

    val candidates: List<Pair<String, String>> = if (!uriOverride.isNullOrBlank()) {
        val matchedLabel = labelOverride?.takeIf { it.isNotBlank() }
            ?: concreteDescs.firstOrNull { resolveChangesetUri(sessionUri, it.uriTemplate) == uriOverride }?.label
            ?: "会话文件变更"
        listOf(resolveChangesetUri(sessionUri, uriOverride) to matchedLabel)
    } else if (concreteDescs.isNotEmpty()) {
        val kindPriority = listOf("session", "uncommitted", "branch", "all")
        val ordered = concreteDescs.sortedBy { desc ->
            val idx = kindPriority.indexOf(desc.changeKind.lowercase())
            if (idx >= 0) idx else kindPriority.size
        }
        ordered.map { resolveChangesetUri(sessionUri, it.uriTemplate) to it.label.ifBlank { "会话文件变更" } }
    } else {
        listOf("ahp-changeset:/$sessionId/session" to (labelOverride?.takeIf { it.isNotBlank() } ?: "会话文件变更"))
    }

    val firstCandidate = candidates.first()
    closeChangeset()
    requestGen = changesetRequestGen.incrementAndGet()
    _state.update {
        it.copy(
            changesetViewer = ChangesetViewerState(
                isLoading = true,
                loaded = false,
                uri = firstCandidate.first,
                label = firstCandidate.second
            )
        )
    }
    try {
        var parsed = subscribeOne(firstCandidate.first, firstCandidate.second)
        // If user opened the sheet via default chip and the preferred changeset is ready but empty
        // while the session has other concrete changesets (e.g. Uncommitted/Branch Changes), probe them.
        if (uriOverride.isNullOrBlank() && parsed.files.isEmpty() && parsed.status != "computing" && candidates.size > 1) {
            for (alt in candidates.drop(1)) {
                val prevUri = currentChangesetUri
                val switched = runCatchingActive {
                    val altParsed = subscribeOne(alt.first, alt.second)
                    if (altParsed.files.isNotEmpty() || altParsed.status == "computing") {
                        if (!prevUri.isNullOrBlank() && prevUri != alt.first) {
                            dropBuffer(prevUri)
                            runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", prevUri) }) }
                        }
                        parsed = altParsed
                        true
                    } else {
                        dropBuffer(alt.first)
                        runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", alt.first) }) }
                        currentChangesetUri = prevUri
                        false
                    }
                }.getOrDefault(false)
                if (switched) break
            }
        }
        _state.update { s ->
            if (s.sessionUri != sessionUri || changesetRequestGen.get() != requestGen) return@update s
            val cur = s.changesetViewer
            val merged = if (cur.uri == parsed.uri && cur.files.isNotEmpty() && parsed.files.isEmpty()) {
                parsed.copy(isLoading = false, files = cur.files, operations = cur.operations.ifEmpty { parsed.operations })
            } else {
                parsed
            }
            s.copy(changesetViewer = merged)
        }
        val shownUri = parsed.uri
        changesetWanted = Triple(sessionUri, shownUri, parsed.label)
        buffers[shownUri]?.let { buffer ->
            flushBufferedActions(shownUri, buffer, fromSeqs[shownUri]) { action ->
                _state.update { s ->
                    if (s.changesetViewer.uri != shownUri || currentChangesetUri != shownUri) s
                    else s.copy(changesetViewer = AhpParser.reduceChangesetAction(s.changesetViewer, action))
                }
            }
        }
        buffers.keys.toList().forEach(::dropBuffer)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        buffers.keys.toList().forEach(::dropBuffer)
        throw ce
    } catch (t: Throwable) {
        buffers.keys.toList().forEach(::dropBuffer)
        if (currentSessionUri != sessionUri) return
        val rawMsg = t.message.orEmpty()
        val friendlyMsg = if (rawMsg.contains("-32008") || rawMsg.contains("not found", ignoreCase = true)) {
            "当前工作目录未提供实时变更集通道（非 Git 仓库或宿主机未暴露变更集：${firstCandidate.first}）"
        } else {
            rawMsg.ifBlank { "读取变更集失败" }
        }
        _state.update { s ->
            if (s.sessionUri != sessionUri) s
            else s.copy(
                changesetViewer = s.changesetViewer.copy(
                    isLoading = false,
                    loaded = true,
                    errorMessage = friendlyMsg
                )
            )
        }
    }
}

suspend fun AhpSessionClient.loadChangesetFileDiff(fileId: String) {
    val viewer = _state.value.changesetViewer
    val file = viewer.files.firstOrNull { it.id == fileId } ?: return
    if (file.diff.isNotBlank()) return

    if (file.diffError != null) {
        _state.update { s ->
            s.copy(changesetViewer = s.changesetViewer.copy(files = s.changesetViewer.files.map {
                if (it === file) it.copy(diffError = null) else it
            }))
        }
    }
    val loaded = file.loadDiff { uri ->
        rpcCall(
            "resourceRead",
            buildJsonObject {
                put("channel", "ahp-root://")
                put("uri", uri)
            },
            timeoutMs = 12_000
        ).jsonObject
    }
    _state.update { s ->
        // Not tied to the subscription: a reconnect drops currentChangesetUri, and the spinner then never stopped.
        if (s.changesetViewer.uri != viewer.uri) return@update s
        val files = s.changesetViewer.files.map { f ->
            if (f.id == fileId && f.beforeContent == file.beforeContent && f.afterContent == file.afterContent &&
                f.diff.isBlank()
            ) f.copy(diff = loaded.diff, diffError = loaded.diffError) else f
        }
        s.copy(changesetViewer = s.changesetViewer.copy(files = files))
    }
}

suspend fun AhpSessionClient.invokeChangesetOperation(
    operationId: String,
    selectionId: String? = null,
    affirmativeConsent: Boolean = true
): Boolean {
    val uri = currentChangesetUri ?: _state.value.changesetViewer.uri.takeIf { it.isNotBlank() } ?: return false
    _state.update { it.copy(changesetViewer = it.changesetViewer.copy(busyOperationId = operationId, errorMessage = null)) }
    return try {
        val params = buildJsonObject {
            put("channel", uri)
            put("operationId", operationId)
            if (!selectionId.isNullOrBlank()) {
                put("selectionId", selectionId)
            }
            if (affirmativeConsent) {
                put("affirmativeConsent", true)
            }
        }
        rpcCall("invokeChangesetOperation", params, timeoutMs = 20_000)
        _state.update { s ->
            if (s.changesetViewer.uri != uri) s
            else s.copy(changesetViewer = s.changesetViewer.copy(busyOperationId = null))
        }
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        _state.update { s ->
            if (s.changesetViewer.uri != uri) s
            else s.copy(
                changesetViewer = s.changesetViewer.copy(
                    busyOperationId = null,
                    errorMessage = "操作失败: ${t.message ?: "未知错误"}"
                )
            )
        }
        false
    }
}

fun AhpSessionClient.closeChangeset() {
    changesetWanted = null
    changesetRequestGen.incrementAndGet()
    currentChangesetUri?.let { uri ->
        runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
    }
    currentChangesetUri = null
}

// --- Remote Projects, Resource Directory/File Browser & Completions ---

/**
 * Archives / unarchives a host session (`session/isArchivedChanged`) so every client of that host,
 * including the PC, hides it. Sessions not attached here are subscribed just long enough to dispatch.
 */
suspend fun AhpSessionClient.setHostSessionArchived(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String,
    archived: Boolean
) {
    if (webSocket != null && connectedEnvId == env.id) {
        dispatchSessionArchived(sessionUri, archived, attached = currentSessionUri == sessionUri)
        forgetSharedListSessions(env.id)
        return
    }
    // Another host owns the main socket (live chat / prewarm): use a throwaway connection instead.
    val probe = AhpSessionClient(wsHttp, api, json)
    try {
        probe.ensureConnected(token, env)
        probe.dispatchSessionArchived(sessionUri, archived, attached = false)
        forgetSharedListSessions(env.id)
    } finally {
        runCatching { probe.disconnect() }
    }
}

/** Lists every session of [env]'s host, archived ones included (state = "archived"), for the archived browser. */
suspend fun AhpSessionClient.listHostSessionsIncludingArchived(
    token: String,
    env: EnvironmentInfo
): List<SessionSummary> {
    suspend fun AhpSessionClient.listAll(): List<SessionSummary> {
        val res = rpcCall("listSessions", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 10_000).jsonObject
        return AhpParser.parseHostListSessions(res, env, includeArchived = true)
    }
    if (webSocket != null && connectedEnvId == env.id) return listAll()
    val probe = AhpSessionClient(wsHttp, api, json)
    try {
        probe.ensureConnected(token, env)
        return probe.listAll()
    } finally {
        runCatching { probe.disconnect() }
    }
}

private suspend fun AhpSessionClient.dispatchSessionArchived(sessionUri: String, archived: Boolean, attached: Boolean) {
    if (!attached) {
        rpcCall(
            "subscribe",
            buildJsonObject { put("channel", sessionUri) },
            timeoutMs = SESSION_SUBSCRIBE_TIMEOUT_MS
        )
    }
    try {
        val sent = dispatchClientAction(sessionUri, "session/isArchivedChanged") { put("isArchived", archived) }
        check(sent) { "实时连接已中断" }
        // The host handles one connection's messages in order: a ping reply means the dispatch was consumed.
        rpcCall("ping", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 8_000)
    } finally {
        if (!attached) runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", sessionUri) }) }
    }
}

suspend fun AhpSessionClient.fetchRemoteProjects(token: String, env: EnvironmentInfo): List<RemoteProjectInfo> {
    // The list is host-specific: never show (or let the user pick) another machine's project paths.
    remoteProjectsRequestEnvId = env.id
    if (remoteProjectsEnvId != env.id) {
        remoteProjectsEnvId = env.id
        _state.update { it.copy(remoteProjects = emptyList()) }
    }
    ensureConnected(token, env)
    return try {
        val res = rpcCall(
            "extensions/listProjects",
            buildJsonObject { put("channel", "ahp-root://") },
            timeoutMs = 10_000
        )
        val projects = AhpParser.parseListProjectsResult(res)
        // A slower reply for a host the user already switched away from must not overwrite the newer list.
        if (remoteProjectsRequestEnvId == env.id) _state.update { it.copy(remoteProjects = projects) }
        projects
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.w("AhpClient", "extensions/listProjects unavailable: ${t.message}")
        emptyList()
    }
}

suspend fun AhpSessionClient.listRemoteDirectory(token: String, env: EnvironmentInfo, path: String): List<RemoteResourceEntry> {
    ensureConnected(token, env)
    val uri = toFileUri(path)
    val res = rpcCall(
        "resourceList",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("uri", uri)
        },
        timeoutMs = 10_000
    ).jsonObject
    return AhpParser.parseResourceListResult(res)
}

suspend fun AhpSessionClient.openRemoteFile(uriOrPath: String) {
    val sessionUri = currentSessionUri
    val uri = toFileUri(uriOrPath)
    val displayName = uriOrPath.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { uri }
    _state.update {
        it.copy(
            remoteFilePreview = RemoteFileContent(
                uri = uri,
                displayName = displayName,
                isLoading = true
            )
        )
    }
    try {
        val res = rpcCall(
            "resourceRead",
            buildJsonObject {
                put("channel", "ahp-root://")
                put("uri", uri)
            },
            timeoutMs = 12_000
        ).jsonObject
        if (sessionUri != null && currentSessionUri != sessionUri) return
        val data = res["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val encoding = res["encoding"]?.jsonPrimitive?.contentOrNull ?: "utf-8"
        val contentType = res["contentType"]?.jsonPrimitive?.contentOrNull
        val mimeLower = contentType?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        val isKnownBinary = mimeLower.startsWith("image/") ||
            mimeLower.startsWith("audio/") ||
            mimeLower.startsWith("video/") ||
            mimeLower == "application/pdf" ||
            mimeLower == "application/zip" ||
            mimeLower == "application/gzip" ||
            mimeLower == "application/octet-stream"
        val displayText = if (encoding.equals("base64", ignoreCase = true)) {
            if (isKnownBinary) {
                "(二进制文件：${contentType ?: "binary"}，暂不支持文本预览)"
            } else {
                runCatching {
                    // Only the first 40 000 characters are shown: decoding a whole large file (up to the 32 MB frame)
                    // into bytes and then a String first risked running out of memory.
                    val head = if (data.length > REMOTE_FILE_BASE64_HEAD) {
                        data.substring(0, REMOTE_FILE_BASE64_HEAD).filterNot(Char::isWhitespace).let { it.substring(0, it.length - it.length % 4) }
                    } else data
                    val decodedBytes = android.util.Base64.decode(head, android.util.Base64.DEFAULT)
                    val sampleLen = minOf(decodedBytes.size, 4096)
                    val hasNullByte = (0 until sampleLen).any { decodedBytes[it] == 0.toByte() }
                    if (hasNullByte) "(二进制文件，暂不支持文本预览)"
                    else String(decodedBytes, Charsets.UTF_8)
                }.getOrDefault(data)
            }
        } else {
            data
        }
        _state.update { s ->
            if (s.remoteFilePreview?.uri != uri) return@update s
            s.copy(
                remoteFilePreview = RemoteFileContent(
                    uri = uri,
                    displayName = displayName,
                    text = displayText.take(40_000),
                    encoding = encoding,
                    contentType = contentType,
                    isLoading = false
                )
            )
        }
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (sessionUri != null && currentSessionUri != sessionUri) return
        _state.update { s ->
            if (s.remoteFilePreview?.uri != uri) return@update s
            s.copy(
                remoteFilePreview = RemoteFileContent(
                    uri = uri,
                    displayName = displayName,
                    isLoading = false,
                    errorMessage = "读取文件失败: ${t.message ?: "无法访问"}"
                )
            )
        }
    }
}

/** Base64 characters decoded for a preview: ~120 KB, enough for its 40 000 characters even in 3-byte UTF-8. */
private const val REMOTE_FILE_BASE64_HEAD = 160_000

fun AhpSessionClient.dismissRemoteFile() {
    _state.update { it.copy(remoteFilePreview = null) }
}

suspend fun AhpSessionClient.fetchCompletions(text: String, offset: Int = text.length): List<ChatCompletionItem> {
    val chatUri = currentChatUri ?: return emptyList()
    if (webSocket == null) return emptyList()
    val clampedOffset = offset.coerceIn(0, text.length)
    return try {
        val res = rpcCall(
            "completions",
            buildJsonObject {
                put("channel", chatUri)
                put("kind", "userMessage")
                put("text", text)
                put("offset", clampedOffset)
            },
            timeoutMs = 4_000
        ).jsonObject
        AhpParser.parseCompletionsResult(res)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        // The draft itself stays out of logs (lite builds copy logcat to files).
        Log.d("AhpClient", "completions(len=${text.length}) unavailable: ${t.message}")
        emptyList()
    }
}

