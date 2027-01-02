package io.github.rinceyuan.pilot.network

import android.util.Log
import io.github.rinceyuan.pilot.crypto.HpkeSealer
import io.github.rinceyuan.pilot.data.ActiveClientInfo
import io.github.rinceyuan.pilot.data.AutoModeResolution
import io.github.rinceyuan.pilot.data.AutoTiersInfo
import io.github.rinceyuan.pilot.data.AutomationsState
import io.github.rinceyuan.pilot.data.TerminalInfo
import io.github.rinceyuan.pilot.data.TerminalViewState
import io.github.rinceyuan.pilot.data.SessionCreditsUsage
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


enum class SendMessageOutcome {
    STARTED,
    QUEUED,
    STEERING
}

class RelayClosedException(message: String) : IllegalStateException(message)

class SessionNotFoundOnHostException(message: String) : IllegalStateException(message)

/**
 * The frame definitely did not reach the host: the relay answered `success: false`, or a send held during a
 * reconnect's auth gap was dropped before being written to any socket.
 */
class RelayAckRejectedException(message: String) : IllegalStateException(message)

internal fun isSessionNotFoundRpcError(message: String?): Boolean {
    val msg = message.orEmpty()
    return msg.contains("-32008") ||
        msg.contains("-32001") ||
        msg.contains("not found", ignoreCase = true) ||
        msg.contains("session removed", ignoreCase = true)
}

internal suspend fun ChangesetFileDiff.loadDiff(read: suspend (String) -> JsonObject): ChangesetFileDiff {
    suspend fun resolve(side: ChangesetContent?): String? = when (side) {
        null -> null
        ChangesetContent.Unavailable -> error("缺少文件内容")
        is ChangesetContent.Inline -> side.text
        is ChangesetContent.Reference -> {
            val response = read(side.uri)
            val data = response["data"]?.jsonPrimitive?.contentOrNull ?: error("未返回文件内容")
            when (response["encoding"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
                null, "utf-8", "utf8" -> data
                "base64" -> String(Base64.getDecoder().decode(data.replace("\r", "").replace("\n", "")), Charsets.UTF_8)
                else -> error("不支持的文件编码")
            }
        }
    }

    return runCatchingActive {
        val text = AhpParser.computeSimpleUnifiedDiff(resolve(beforeContent), resolve(afterContent), path)
        copy(diff = text.ifBlank { "(暂无可展示的文本差异)" }, diffError = null)
    }.getOrElse { copy(diff = "", diffError = "无法读取文件差异，请重试") }
}

/**
 * [chatUri]'s last cloud history download ([atMs], [bytes] decoded) brought nothing the chat did not show: its cloud
 * export lags the host, so downloading it again to fill the gap most likely brings nothing either.
 */
data class CloudHistoryLag(val chatUri: String, val atMs: Long, val bytes: Long)

data class LiveSessionState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val environmentName: String = "",
    val defaultDirectory: String = "",
    val sessionUri: String? = null,
    val chatUri: String? = null,
    val sessionTitle: String = "",
    val workingDirectory: String = "",
    val turns: List<ChatTurn> = emptyList(),
    val pendingMessages: List<PendingChatMessage> = emptyList(),
    val availableModels: List<ModelOption> = emptyList(),
    val selectedModelId: String? = null,
    val selectedReasoningEffort: String? = null,
    val selectedContextTier: String? = null,
    val selectedProviderId: String? = null,
    /** True once the user changed model / effort / tier locally and has not sent a message yet. */
    val modelSelectionPinnedByUser: Boolean = false,
    val sessionMode: String = "",
    val approvalMode: String = "",
    val effectiveApprovalMode: String = "",
    val usageInfo: SessionUsageInfo? = null,
    val sessionCredits: SessionCreditsUsage? = null,
    val autoTiers: AutoTiersInfo? = null,
    val premiumQuota: io.github.rinceyuan.pilot.data.PremiumQuota? = null,
    /** Tier requested for the `auto` model; null = host default. */
    val selectedAutoTier: String? = null,
    /** Tier the runtime committed (`config.values.effectiveAutoTier`). */
    val effectiveAutoTier: String? = null,
    val hostTerminals: List<TerminalInfo> = emptyList(),
    val terminalView: TerminalViewState = TerminalViewState(),
    val automations: AutomationsState = AutomationsState(),
    val autoModeResolution: AutoModeResolution? = null,
    val autoTierFailure: AutoTierFailureNotice? = null,
    val checkpoints: List<CheckpointSummary> = emptyList(),
    val githubReferences: List<GitHubReferenceItem> = emptyList(),
    val steeringConsumedNotice: String? = null,
    val remoteDraftText: String? = null,
    val changes: SessionChangesSummary? = null,
    val changesets: List<ChangesetDescriptor> = emptyList(),
    val changesetViewer: ChangesetViewerState = ChangesetViewerState(),
    val remoteFilePreview: RemoteFileContent? = null,
    val remoteProjects: List<RemoteProjectInfo> = emptyList(),
    val mcpServers: List<McpServerInfo> = emptyList(),
    val compaction: CompactionStatus = CompactionStatus(),
    val activityStatus: String = "",
    val planState: SessionPlanState = SessionPlanState(),
    val backgroundWork: List<BackgroundWorkItem> = emptyList(),
    val backgroundTaskHintCount: Int = 0,
    val autopilotObjective: AutopilotObjectiveInfo? = null,
    val inputNeededAlerts: List<SessionInputNeededAlert> = emptyList(),
    val connectionProgress: ConnectionProgress = ConnectionProgress(),
    val turnsNextCursor: String? = null,
    val isLoadingOlderTurns: Boolean = false,
    /** Decoded bytes of cloud history received by the running backfill (shown while no turn is visible yet). */
    val historyBackfillBytes: Long = 0L,
    /** Retry number of the running cloud history download (0 = first try); a retry starts again from 0 bytes. */
    val historyBackfillRetry: Int = 0,
    /** Set when the open chat's cloud history is known to lag the host (see [CloudHistoryLag]). */
    val cloudHistoryLag: CloudHistoryLag? = null,
    /** A live-only (lightweight) chat whose cloud history download failed or was interrupted; can be retried. */
    val historyBackfillMissing: Boolean = false,
    /** A lightweight chat showing only its cached / live turns; the older ones are in the cloud, loaded on request. */
    val cloudHistoryOnDemand: Boolean = false,
    /**
     * The chat shows its cached turns while the turns since then still come with the cloud history (a lightweight
     * attach after the host unloaded the chat). Shown at the bottom: the user waited seconds for new turns, unaware.
     */
    val isSyncingLatestTurns: Boolean = false,
    /**
     * The turns after this (cached) one up to the live ones were not loaded: on mobile data a lightweight attach no
     * longer downloads the whole cloud history (~10 MB) just to fill them. The chat marks the gap; a tap loads it.
     */
    val unsyncedAfterTurnId: String? = null,
    val isOversizedWithoutHistory: Boolean = false,
    val projectionStoppedReason: String? = null,
    val modelCallFailure: String? = null,
    val activeClients: List<ActiveClientInfo> = emptyList(),
    val localClientId: String? = null,
    val hostActiveSessionUris: Map<String, Set<String>> = emptyMap(),
    /**
     * A turn the host still reports as running (it refused a new turn because of it) that has shown no progress
     * for [io.github.rinceyuan.pilot.network.STUCK_TURN_QUIET_MS]: the host may have lost track of its end.
     */
    val stuckTurnId: String? = null,
    /**
     * A stuck turn that the host failed to release even after `chat/turnCancelled` (CLI 1.0.129 host projector
     * wedged on an idle CLI). Retrying or steering into it cannot succeed; offer same-host new-session handoff.
     */
    val unrecoverableStuckTurnId: String? = null,
    val errorMessage: String? = null
) {
    val activeTurnId: String?
        get() = turns.lastOrNull { it.isActive }?.id

    val otherActiveClients: List<ActiveClientInfo>
        get() = activeClients.filter { it.clientId != localClientId }

    val hasPendingApproval: Boolean
        get() = AhpParser.findPendingApprovalTool(turns) != null ||
            inputNeededAlerts.any { it.kind.contains("approval", ignoreCase = true) || it.kind.contains("tool", ignoreCase = true) }

    val hasPendingInput: Boolean
        get() = AhpParser.findPendingInputRequest(turns) != null ||
            inputNeededAlerts.any { !it.kind.contains("approval", ignoreCase = true) && !it.kind.contains("tool", ignoreCase = true) }

    val totalBackgroundTasksCount: Int
        get() = maxOf(runningBackgroundWork.size, backgroundTaskHintCount)

    val runningBackgroundWork: List<io.github.rinceyuan.pilot.data.BackgroundWorkItem>
        get() = backgroundWork.filter { it.status == "running" || it.status == "in_progress" }

    val isApproveAllEnabled: Boolean
        get() {
            val eff = effectiveApprovalMode.ifBlank { approvalMode }.lowercase()
            return eff == "auto" || eff == "all" || eff == "allow-all" || eff == "approve-all"
        }

    /**
     * Resets all per-session state while preserving host/connection-level metadata
     * (`environmentName`, `defaultDirectory`, `availableModels`, `remoteProjects`,
     * `localClientId`, `hostActiveSessionUris`) so switching sessions or entering
     * historical read-only mode never leaks stale diffs, alerts, checkpoints, or turns.
     */
    fun resetForSession(
        phase: ConnectionPhase,
        sessionUri: String?,
        sessionTitle: String,
        environmentName: String = this.environmentName,
        workingDirectory: String = "",
        connectionProgress: ConnectionProgress = ConnectionProgress(),
        errorMessage: String? = null
    ): LiveSessionState = LiveSessionState(
        phase = phase,
        environmentName = environmentName,
        defaultDirectory = defaultDirectory,
        sessionUri = sessionUri,
        sessionTitle = sessionTitle,
        workingDirectory = workingDirectory,
        availableModels = availableModels,
        remoteProjects = remoteProjects,
        connectionProgress = connectionProgress,
        localClientId = localClientId,
        hostActiveSessionUris = hostActiveSessionUris,
        errorMessage = errorMessage
    )

    internal fun withRestoredSnapshot(
        cached: CachedSessionSnapshot,
        phase: ConnectionPhase = ConnectionPhase.CONNECTING,
        environmentName: String = cached.environmentName.ifBlank { this.environmentName },
        connectionProgress: ConnectionProgress = ConnectionProgress()
    ): LiveSessionState = LiveSessionState(
        phase = phase,
        environmentName = environmentName,
        defaultDirectory = defaultDirectory,
        sessionUri = cached.sessionUri,
        chatUri = cached.chatUri,
        sessionTitle = cached.sessionTitle,
        workingDirectory = cached.workingDirectory,
        turns = cached.turns,
        pendingMessages = cached.pendingMessages,
        availableModels = availableModels,
        selectedModelId = cached.selectedModelId,
        selectedReasoningEffort = cached.selectedReasoningEffort,
        selectedContextTier = cached.selectedContextTier,
        selectedProviderId = cached.selectedProviderId,
        sessionMode = cached.sessionMode,
        approvalMode = cached.approvalMode,
        effectiveApprovalMode = cached.effectiveApprovalMode,
        usageInfo = cached.usageInfo,
        autoModeResolution = cached.autoModeResolution,
        checkpoints = cached.checkpoints,
        githubReferences = cached.githubReferences,
        changes = cached.changes,
        changesets = cached.changesets,
        remoteProjects = remoteProjects,
        mcpServers = cached.mcpServers,
        turnsNextCursor = cached.turnsNextCursor,
        isOversizedWithoutHistory = cached.isOversizedWithoutHistory,
        connectionProgress = connectionProgress,
        localClientId = localClientId,
        hostActiveSessionUris = hostActiveSessionUris,
        errorMessage = null
    )
}

internal data class CachedSessionSnapshot(
    val sessionUri: String,
    val chatUri: String?,
    val envId: String?,
    val environmentName: String,
    val sessionTitle: String,
    val workingDirectory: String,
    val turns: List<ChatTurn>,
    val turnsNextCursor: String?,
    val pendingMessages: List<PendingChatMessage>,
    val selectedModelId: String?,
    val selectedReasoningEffort: String?,
    val selectedContextTier: String?,
    val selectedProviderId: String?,
    val sessionMode: String,
    val approvalMode: String,
    val effectiveApprovalMode: String,
    val usageInfo: SessionUsageInfo?,
    val autoModeResolution: AutoModeResolution?,
    val checkpoints: List<CheckpointSummary>,
    val githubReferences: List<GitHubReferenceItem>,
    val changes: SessionChangesSummary?,
    val changesets: List<ChangesetDescriptor>,
    val mcpServers: List<McpServerInfo>,
    val isOversizedWithoutHistory: Boolean,
    val lastServerSeq: Long = 0L,
    val cachedAtMs: Long = System.currentTimeMillis(),
    val estimatedBytes: Long = estimateTurnsBytes(turns),
    /**
     * When these turns were known to be the chat's complete tail (taken from a live subscription, seq trusted).
     * Kept when a failed replay drops the seq; 0 for a preview whose completeness is unknown, and while a turn
     * runs: the host's chat modifiedAt does not move during a turn, so a cut-off turn would pass as complete.
     */
    val completeAtMs: Long = if (lastServerSeq > 0L && turns.none { it.isActive }) cachedAtMs else 0L
) {
    fun canIncrementalReplayFor(targetEnvId: String): Boolean =
        envId == targetEnvId &&
            !chatUri.isNullOrBlank() &&
            turns.isNotEmpty() &&
            !isOversizedWithoutHistory &&
            lastServerSeq > 0L
}

/** Rough UTF-16 heap footprint of the text carried by [turns]; used to bound the snapshot cache. */
internal fun estimateTurnsBytes(turns: List<ChatTurn>): Long {
    var chars = 0L
    for (turn in turns) {
        chars += turn.userText.length
        for (part in turn.parts) {
            chars += when (part) {
                is ChatPart.Markdown -> part.content.length
                is ChatPart.Reasoning -> part.content.length
                is ChatPart.ToolCall -> part.input.length + part.output.length +
                    part.inlineDiff.length + part.subagentSummary.length
                is ChatPart.InputRequest -> 256
            }.toLong()
        }
    }
    return chars * 2
}

/**
 * Evicts least-recently-used snapshots (iteration order of an access-ordered map) until the total
 * estimated size fits [maxBytes]. The most recent entry is always kept.
 */
internal fun enforceSnapshotCacheByteBudget(cache: LinkedHashMap<String, CachedSessionSnapshot>, maxBytes: Long) {
    var total = cache.values.sumOf { it.estimatedBytes }
    val it = cache.entries.iterator()
    while (total > maxBytes && cache.size > 1 && it.hasNext()) {
        total -= it.next().value.estimatedBytes
        it.remove()
    }
}

/**
 * Deadline extension for a chunked RPC response. Returns the new deadline when chunks arrived after the
 * request and the last one is recent enough, or null when the wait should end with a timeout.
 * Before any chunk arrives the plain [idleTimeoutMs] applies, so slow snapshot generation still fails fast.
 * Once chunks flow, each new chunk allows [chunkGapMs] more (device trace: ~10 s gaps at ~85 KB/s).
 */
internal fun nextChunkAwareDeadline(
    sentAtMs: Long,
    lastChunkAtMs: Long,
    idleTimeoutMs: Long,
    maxWhileStreamingMs: Long,
    currentDeadline: Long,
    chunkGapMs: Long = idleTimeoutMs
): Long? {
    if (maxWhileStreamingMs <= idleTimeoutMs) return null
    if (lastChunkAtMs <= sentAtMs) return null
    val extended = minOf(lastChunkAtMs + chunkGapMs, sentAtMs + maxWhileStreamingMs)
    return extended.takeIf { it > currentDeadline }
}

/**
 * Single-entry memo for a pure parse function: returns the previous result when the input is
 * structurally equal to the previous input, otherwise parses and remembers the new pair.
 */
internal class LastValueMemo<K, V> {
    private var cached: Pair<K, V>? = null

    @Synchronized
    fun getOrParse(input: K, parse: (K) -> V): V {
        cached?.let { (k, v) -> if (k == input) return v }
        return parse(input).also { cached = input to it }
    }
}

data class HostStatusEvent(
    val environmentId: String,
    val isOnline: Boolean
)

internal data class Subscription(
    val envId: String,
    val sessionUri: String,
    val chatUri: String
)

data class PendingSendAck(
    internal val acks: List<Pair<Int, CompletableDeferred<Unit>>>,
    internal val chatUri: String,
    internal val msgId: String,
    internal val wasPending: Boolean,
    internal val replacedSteering: PendingChatMessage? = null,
    /** clientSeq of the dispatch and the socket it went out on; the host's echo of it proves delivery. */
    internal val clientSeq: Long? = null,
    internal val socket: Any? = null,
    /** The send carried the user's pinned model; a rollback pins it again for the manual resend. */
    internal val carriedPinnedModel: Boolean = false,
    /** Quiet turn this send probed (its running flag was cleared); a rollback shows it running again. */
    internal val probedTurnId: String? = null
)

data class SendUserMessageResult(
    val outcome: SendMessageOutcome,
    val pendingAck: PendingSendAck?
)
