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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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



/** Upper bound for the reconnect-to-authenticate window; a path that never re-authenticates must not stall sends. */
internal const val AUTH_GAP_MAX_MS = 8_000L
/** Host refusal of a `chat/turnStarted` while another turn runs; group 1 is the running turn's id. */
internal val TURN_ALREADY_ACTIVE = Regex("""turn '([^']+)' is already active""")
/** Host refusal of a `chat/turnCancelled` for a turn that already ended; group 1 is the turn actually running, if any. */
internal val TURN_NOT_ACTIVE = Regex("""is not active(?:; the active turn is '([^']+)')?""")
/**
 * Quiet time after which a turn the phone only learned about from a refusal counts as possibly stuck. Seen on
 * CLI 1.0.129: a turn started from a queued message ended in the CLI, yet the host kept refusing new turns
 * because of it for 13 hours.
 */
internal const val STUCK_TURN_QUIET_MS = 20_000L
/**
 * A turn shown as running that has received nothing for this long may already have ended on the host: a message
 * is then sent as a new turn, which the host refuses (and the message is resent into the turn) if it still runs.
 * Seen: steering sent into a turn that had ended 5 minutes earlier was held by the host and never read.
 */
internal const val STALE_RUNNING_PROBE_MS = 15_000L
/** An unanswered stop of a turn younger or more recently active than this means the host is busy, not done. */
internal const val CANCEL_SETTLE_QUIET_MS = 90_000L
/**
 * After an incremental `reconnect` for a session failed (device log: 18 failures, all on large sessions, 12-30 s
 * without a byte or the host closing the socket, while the plain subscribe fallback then took 2-8 s), attaching
 * to it skips that replay for this long.
 */
internal const val HOT_REPLAY_FAILURE_BACKOFF_MS = 20 * 60_000L
/**
 * Quiet time after a turn's successful `task_complete` after which the host still holding that turn as running is
 * taken as the CLI 1.0.129 bug (an autopilot turn started from a queued message ended in the CLI, but the host never
 * logged it finished): the phone ends it and sends the new message as a new turn.
 */
internal const val FINISHED_TURN_QUIET_MS = 10_000L

/** Marks [turnId] as the running turn, adding a placeholder when the transcript does not have it. */
internal fun markTurnRunning(
    turns: List<io.github.rinceyuan.pilot.data.ChatTurn>,
    turnId: String
): List<io.github.rinceyuan.pilot.data.ChatTurn> {
    val idx = turns.indexOfFirst { it.id == turnId }
    if (idx < 0) return turns + io.github.rinceyuan.pilot.data.ChatTurn(id = turnId, isActive = true)
    return turns.toMutableList().also { it[idx] = it[idx].copy(isActive = true, state = null) }
}

internal val RESYNC_AFTER_REJECTION_TYPES =
    setOf("chat/toolCallConfirmed", "chat/toolCallResultConfirmed", "chat/inputCompleted", "chat/turnResume")
/**
 * A `reconnect` whose replay streams in as chunks keeps waiting while they flow, up to this long: a fixed 12 s
 * gave up on multi-MB replays mid-download (device log: chunk 3/12 at 30 s) and then downloaded everything
 * again through a full subscribe. Before the first chunk the call's own timeout still applies.
 */
internal const val RECONNECT_MAX_STREAMING_MS = 60_000L
/** Upper bound while reconnect itself is still pending (it may stream for up to [RECONNECT_MAX_STREAMING_MS]). */
internal const val AUTH_GAP_RECONNECT_MAX_MS = RECONNECT_MAX_STREAMING_MS + 5_000L

/**
 * Real-time Azure Web PubSub + Agent Host Protocol v1.1.0 client.
 * Handles HPKE authentication, chunk reassembly, hot session switching, and streaming replies.
 */
class AhpSessionClient(
    internal val wsHttp: OkHttpClient,
    internal val api: CmcApiClient,
    internal val json: Json = Json { ignoreUnknownKeys = true }
) {
    internal val _hostStatusEvents = MutableSharedFlow<HostStatusEvent>(extraBufferCapacity = 8)
    val hostStatusEvents: SharedFlow<HostStatusEvent> = _hostStatusEvents.asSharedFlow()

    internal val connectMutex = Mutex()
    internal val reAuthMutex = Mutex()
    internal val reassembler = ChunkReassembler(json)

    internal val rpcIdGen = AtomicInteger(1)
    internal val ackIdGen = AtomicInteger(1)
    internal val clientSeqGen = AtomicLong(1)
    internal val lastSeenServerSeq = AtomicLong(0L)

    internal val pendingRpcs = ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>()
    internal val pendingAcks = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    internal val dispatchedSeqs = ConcurrentHashMap.newKeySet<Long>()

    /**
     * Sends whose delivery is not confirmed yet, and the ones the host has since shown back (its echo or a chat
     * snapshot containing them). Unlike [dispatchedSeqs] this survives a reconnect, where the echo may arrive late.
     */
    internal val awaitingSendIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    internal val hostConfirmedSendIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The latest message sent; [started] once the host began a turn for it (see [unsubscribeCurrent]). */
    internal class LastSend(val chatUri: String, val id: String, val atMs: Long) {
        @Volatile var started = false
    }
    @Volatile internal var lastSend: LastSend? = null

    /**
     * A chat left while our message may still wait in its host queue. The host runs a queued message with the
     * credentials of the client that sent it (its "sponsor") and drops it once that client is no longer attached
     * ("The queued message's sponsor is no longer available"), so such a chat stays subscribed, with us as an
     * active client, on its socket (current or parked) until the host starts the message or [LINGER_MAX_MS].
     */
    private class Lingering(
        val sessionUri: String,
        val chatUri: String,
        val ws: WebSocket,
        val toHostGroup: String,
        val clientId: String?,
        /** Queued messages still waiting there (ours, possibly others'): kept until the last one started or left. */
        val waitingIds: MutableSet<String>
    )
    private val lingering = ConcurrentHashMap<String, Lingering>()
    private val lingerTimer by lazy { java.util.Timer("ahp-linger", true) }
    /** An optimistic session/configChanged (by clientSeq) and the value it replaced, to undo a rejection. */
    internal class ConfigRollback(
        val key: String,
        val value: String,
        val previous: String,
        val previousEffective: String,
        /** The session it was changed on: rollbacks outlive a switch to another chat on the same socket. */
        val sessionUri: String? = null
    )
    internal val configRollbacks = LinkedHashMap<Long, ConfigRollback>()
    /** Rejected config values (key to value to the value it had replaced), to skip them when undoing a later one. */
    private val rejectedConfigValues = HashMap<String, LinkedHashMap<String, String>>()

    internal fun undoRejectedConfig(rb: ConfigRollback, recordRejection: Boolean = true) {
        synchronized(configRollbacks) {
            val target = if (recordRejection) {
                val rejected = rejectedConfigValues.getOrPut(rb.key) { LinkedHashMap() }
                rejected[rb.value] = rb.previous
                while (rejected.size > 16) rejected.remove(rejected.keys.first())
                // m0 -> m1 -> m2 with both rejected: undoing m2 must not land on the rejected m1.
                var prev = rb.previous
                val seen = HashSet<String>()
                while (prev in rejected && seen.add(prev)) prev = rejected.getValue(prev)
                prev
            } else {
                rb.previous
            }
            _state.update { s ->
                // Refused after a switch: undone on the chat now open, it showed the other chat's previous value.
                if (rb.sessionUri != null && s.sessionUri != rb.sessionUri) return@update s
                when (rb.key) {
                    // Only while this request's value is still shown: a later change (ours or another client's) stays.
                    "mode" -> if (s.sessionMode == rb.value) s.copy(sessionMode = target) else s
                    "approvalMode" -> if (s.approvalMode == rb.value) {
                        s.copy(approvalMode = target, effectiveApprovalMode = if (target == rb.previous) rb.previousEffective else target)
                    } else s
                    else -> s
                }
            }
        }
    }

    /**
     * Optimistic session-channel changes other than config (title, MCP server start/stop) by clientSeq: the session
     * they were made in and how to undo them if the host refuses the action.
     */
    internal val sessionActionRollbacks = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, (LiveSessionState) -> LiveSessionState>>()

    /** Open changeset viewer (session, changeset uri, label) to subscribe again after a reconnect dropped it. */
    @Volatile internal var changesetWanted: Triple<String, String, String>? = null

    internal fun clearConfigRollbacks() {
        sessionActionRollbacks.clear()
        synchronized(configRollbacks) {
            configRollbacks.clear()
            rejectedConfigValues.clear()
        }
    }

    /** Interactions (see trackUnconfirmedInteraction) still waiting for the host's echo, by interactionKey. */
    internal val unconfirmedInteractions = ConcurrentHashMap<String, UnconfirmedInteraction>()

    internal class UnconfirmedInteraction(val turnId: String?)

    /**
     * A chat snapshot is the host's truth: an interaction it no longer shows as waiting was applied (or settled by
     * someone else); resending it would only be rejected, with an error banner and a full reload.
     */
    internal fun reconcileInteractionsWithSnapshot(turns: List<ChatTurn>) {
        if (unconfirmedInteractions.isEmpty()) return
        val parts = turns.flatMap { it.parts }
        for (key in unconfirmedInteractions.keys.toList()) {
            val id = key.substringAfter(':')
            val stillWaiting = when (key.substringBefore(':')) {
                "confirm" -> parts.any { it is ChatPart.ToolCall && it.id == id && it.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION }
                "result" -> parts.any { it is ChatPart.ToolCall && it.id == id && it.status == io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_RESULT_CONFIRMATION }
                "input" -> parts.any { it is ChatPart.InputRequest && it.id == id && it.request.isPending }
                else -> false
            }
            if (!stillWaiting) unconfirmedInteractions.remove(key)
        }
    }

    /** Awaited sends the host rejected, with the reason shown to the user. */
    internal val hostRejectedSends = ConcurrentHashMap<String, String>()

    internal fun noteHostSeenIds(ids: Iterable<String>) {
        if (awaitingSendIds.isEmpty()) return
        for (id in ids) if (id in awaitingSendIds) hostConfirmedSendIds += id
    }

    /** Terminal/automation actions received while their subscribe snapshot is still in flight (serverSeq to action). */
    internal val pendingExtraActions = ConcurrentHashMap<String, MutableList<Pair<Long?, JsonObject>>>()
    /** Silent one-shot terminal action sinks (e.g. host restart helper) that bypass the interactive terminal sheet. */
    internal val internalTerminalActionSinks = ConcurrentHashMap<String, (JsonObject) -> Unit>()

    /** Terminal (uri to title) / automation catalogue the open UI sheet wants; re-subscribed after a reconnect. */
    @Volatile internal var wantedTerminal: Pair<String, String>? = null
    /** Bumped by closeTerminal(); a createTerminal that finishes after the sheet closed must not open it. */
    @Volatile internal var terminalOpenGeneration = 0L
    @Volatile internal var automationsWanted = false
    /** Terminal uri and its claim (kind, clientId) before our optimistic takeover; restored if the host refuses it. */
    @Volatile internal var claimBeforeTakeover: Triple<String, String?, String?>? = null
    /** Bumped by closeAutomations(); an open that started before the sheet closed must not subscribe. */
    @Volatile internal var automationsOpenGeneration = 0L
    internal val lastCursorReplyMs = ConcurrentHashMap<String, Long>()

    /** Last size the terminal view fitted (cols to rows); new client shells start with it. */
    @Volatile internal var lastTerminalSize: Pair<Int, Int>? = null

    /** Turns this client started directly, by turnId, so a credential-binding failure can be resent once. */
    internal val retryableSends = ConcurrentHashMap<String, io.github.rinceyuan.pilot.data.RetryableSend>()

    /** Invoked (on the socket thread) when the host rejected one of [retryableSends] for unbound credentials. */
    @Volatile var onCredentialPinFailure: ((io.github.rinceyuan.pilot.data.RetryableSend) -> Unit)? = null

    /**
     * Hosts that refused `extensions/getAutopilotObjectiveState` (any RPC error: the relay emits it, the CLI host does
     * not implement it and "degrades"), and when. Only -32601 counted and only in memory: on device it never once
     * succeeded, yet every open of an autopilot chat asked again, and its background-status check with it (51
     * getBackgroundTasks in 3 h, all hint=0). Kept across restarts for [AUTOPILOT_OBJECTIVE_UNSUPPORTED_MS].
     */
    internal val autopilotObjectiveUnsupportedAtMs = ConcurrentHashMap<String, Long>()

    @Volatile var onAutopilotObjectiveUnsupportedChanged: ((Map<String, Long>) -> Unit)? = null

    fun seedAutopilotObjectiveUnsupported(marks: Map<String, Long>) {
        val now = System.currentTimeMillis()
        marks.forEach { (env, at) -> if (env.isNotBlank() && now - at < AUTOPILOT_OBJECTIVE_UNSUPPORTED_MS) autopilotObjectiveUnsupportedAtMs[env] = at }
    }

    internal fun autopilotObjectiveUnsupported(envId: String?): Boolean {
        val at = envId?.let { autopilotObjectiveUnsupportedAtMs[it] } ?: return false
        return System.currentTimeMillis() - at < AUTOPILOT_OBJECTIVE_UNSUPPORTED_MS
    }

    internal fun noteAutopilotObjectiveSupport(envId: String, refusal: AhpRpcException?) {
        val changed = if (refusal != null) {
            val first = autopilotObjectiveUnsupportedAtMs.put(envId, System.currentTimeMillis()) == null
            if (first) onDiagEvent?.invoke("AhpPerf", "autopilot objective refused env=$envId: ${refusal.code} ${refusal.rpcMessage.take(80)}")
            true
        } else {
            autopilotObjectiveUnsupportedAtMs.remove(envId) != null
        }
        if (changed) onAutopilotObjectiveUnsupportedChanged?.invoke(autopilotObjectiveUnsupportedAtMs.toMap())
    }

    /** Invoked (on the socket thread) when withdrawing a pending message failed because the runtime already has it. */
    @Volatile var onPendingMessageHandedOff: ((String) -> Unit)? = null

    /**
     * The host refused one of our messages after its sender stopped waiting ([HOST_VERDICT_WAIT_MS]): the rollback
     * took the message off screen while the composer stayed empty. (sessionUri, text, reason) to put it back.
     */
    @Volatile var onLateSendRejected: ((String?, String, String) -> Unit)? = null

    /**
     * Invoked (on the socket thread) when the host rejected one of this client's optimistic actions whose local
     * effect cannot be undone from the action alone (tool approval, input answer, turn resume, steering); the
     * host's state is authoritative, so the chat is resynced.
     */
    @Volatile var onOptimisticActionRejected: (() -> Unit)? = null

    /** Invoked (on the socket thread) when the host's model catalog lacked the requested provider/model pair. */
    @Volatile var onModelCatalogMiss: ((io.github.rinceyuan.pilot.data.RetryableSend) -> Unit)? = null

    /**
     * A message sent as a new turn was refused because the host still runs another turn (the local state thought
     * it had ended). The turn is marked running again; the callback resends the message as a pending message.
     */
    @Volatile var onTurnAlreadyActive: ((io.github.rinceyuan.pilot.data.RetryableSend) -> Unit)? = null

    /**
     * A message was refused because the host still holds a turn that already ended with `task_complete`; the phone
     * has asked the host to end that turn. The callback sends the message again as a new turn.
     */
    @Volatile var onFinishedTurnStillActive: ((io.github.rinceyuan.pilot.data.RetryableSend) -> Unit)? = null

    /**
     * A stuck turn refused even after a cancel/retry attempt: the host projector is wedged and will not release it
     * without a host restart. Stop retrying and offer same-host new-session handoff while preserving the draft.
     */
    @Volatile var onHostTurnUnrecoverable: ((io.github.rinceyuan.pilot.data.RetryableSend?, String) -> Unit)? = null

    /** Turns this phone ended only because the host failed to; their cancellation is shown as a completion. */
    internal val silentlyEndedTurnIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Turns the host explicitly confirmed as active by rejecting a `chat/turnStarted` action. */
    internal val hostRefusedActiveTurnIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Turns for which we have already dispatched `chat/turnCancelled` in this process. */
    internal val cancelAttemptedTurnIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Turns proven unrecoverable on the host (still active after `chat/turnCancelled` or retry refusal). */
    internal val unrecoverableStuckTurnIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Per-session lookup of the known unrecoverable zombie turn so large-chat delta-bypass reconnects restore it. */
    internal val unrecoverableStuckTurnBySession = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Sessions whose incremental `reconnect` replay recently failed, with the time of the failure. */
    internal val hotReplayFailedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The cached seq each [hotReplayFailedAtMs] entry failed from (see [hotReplayRecentlyFailed]). */
    internal val hotReplayFailedFromSeq = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Marks [sessionUri]'s replay from [fromSeq] as failed; true if it had failed before. */
    internal fun markHotReplayFailed(sessionUri: String, fromSeq: Long): Boolean {
        hotReplayFailedFromSeq[sessionUri] = fromSeq
        return hotReplayFailedAtMs.put(sessionUri, System.currentTimeMillis()) != null
    }

    internal fun clearHotReplayFailed(sessionUri: String) {
        hotReplayFailedAtMs.remove(sessionUri)
        hotReplayFailedFromSeq.remove(sessionUri)
    }

    /**
     * Sessions whose incremental replay made the host close the relay, with the backlog (host-wide seqs since the
     * cached one) it had and when. A replay at least half that size goes straight to the subscribe path: device, one
     * chat lost the socket on every open after a long absence (~5 s, then a full handshake), while a prewarm replaying
     * a much smaller backlog of the same chat went through. Kept across restarts, for [REPLAY_DROP_MEMORY_MS].
     */
    internal val replayDrops = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    @Volatile var onReplayDropsChanged: ((Map<String, Pair<Long, Long>>) -> Unit)? = null

    fun seedReplayDrops(drops: Map<String, Pair<Long, Long>>) {
        val now = System.currentTimeMillis()
        drops.forEach { (uri, v) -> if (now - v.second < REPLAY_DROP_MEMORY_MS) replayDrops[uri] = v }
    }

    internal fun replayDropBacklog(sessionUri: String): Long? {
        val (backlog, at) = replayDrops[sessionUri] ?: return null
        return backlog.takeIf { System.currentTimeMillis() - at < REPLAY_DROP_MEMORY_MS }
    }

    /**
     * The relay also closes for other reasons (host offline or restarting, same message): only a drop with a backlog
     * this large is put down to its size. Recorded small, it would keep every later replay of the chat off for a week.
     */
    @Volatile internal var replayDropMinBacklog = 1_000L

    internal fun recordReplayDrop(sessionUri: String, backlog: Long) {
        if (backlog < replayDropMinBacklog) return
        // The smallest backlog seen dropped is the one to stay under.
        val prev = replayDropBacklog(sessionUri)
        replayDrops[sessionUri] = (if (prev != null) minOf(prev, backlog) else backlog) to System.currentTimeMillis()
        onReplayDropsChanged?.invoke(replayDrops.toMap())
    }

    /**
     * Per session, how many replays the host cut off (any backlog) and when the last was. Some chats carry such large
     * events that the host drops even a small backlog (device: 72a7c998, ~6 s lost on every open, 3 prewarms cut
     * off too); from [REPLAY_DROPS_TO_SKIP] on their replay is skipped until one goes through.
     */
    internal val replayDropCounts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    @Volatile var onReplayDropCountsChanged: ((Map<String, Pair<Int, Long>>) -> Unit)? = null

    fun seedReplayDropCounts(counts: Map<String, Pair<Int, Long>>) {
        val now = System.currentTimeMillis()
        counts.forEach { (uri, v) -> if (now - v.second < REPLAY_DROP_MEMORY_MS) replayDropCounts[uri] = v }
    }

    internal fun noteReplayCutOff(sessionUri: String) {
        val prev = replayDropCounts[sessionUri]?.takeIf { System.currentTimeMillis() - it.second < REPLAY_DROP_MEMORY_MS }?.first ?: 0
        replayDropCounts[sessionUri] = (prev + 1) to System.currentTimeMillis()
        onReplayDropCountsChanged?.invoke(replayDropCounts.toMap())
    }

    /**
     * A replay of [sessionUri] carrying [backlog] went through. The recorded drop is no firm size limit then: kept, it
     * turned away every later replay half its size for a week (device: one drop at 3550, then prewarms of 5241-18976
     * went through while each open skipped a 3985 replay and showed the chat with its latest turns missing).
     */
    internal fun noteReplayWentThrough(sessionUri: String, backlog: Long = 0L) {
        if (replayDropCounts.remove(sessionUri) != null) onReplayDropCountsChanged?.invoke(replayDropCounts.toMap())
        val (dropped, at) = replayDrops[sessionUri] ?: return
        if (backlog < dropped / 2) return
        if (backlog >= dropped) replayDrops.remove(sessionUri) else replayDrops[sessionUri] = (backlog * 2 + 2) to at
        onReplayDropsChanged?.invoke(replayDrops.toMap())
    }

    /** Host-wide seqs the last incremental replay started behind (see [tryHotIncrementalReplay]). */
    @Volatile internal var lastReplayBacklog = 0L

    internal fun replayCutOffRepeatedly(sessionUri: String): Boolean =
        replayDropCounts[sessionUri]?.let { (n, at) -> n >= REPLAY_DROPS_TO_SKIP && System.currentTimeMillis() - at < REPLAY_DROP_MEMORY_MS } == true

    /**
     * Sessions whose last hot replay received at least [BIG_REPLAY_CHARS], with its size and when. On mobile data,
     * while cloud history waits for a tap, they open like a lightweight chat (cached turns, live ones, a marked gap)
     * instead of replaying again (device: 27 chunks, 15.9 s over mobile data for a chat left alone for a while).
     */
    internal val bigReplays = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    @Volatile var onBigReplaysChanged: ((Map<String, Pair<Long, Long>>) -> Unit)? = null

    /** Size of the last hot replay, for the attach log. */
    @Volatile internal var lastReplayChars = 0L

    fun seedBigReplays(values: Map<String, Pair<Long, Long>>) {
        val now = System.currentTimeMillis()
        values.forEach { (uri, v) -> if (now - v.second < REPLAY_DROP_MEMORY_MS) bigReplays[uri] = v }
    }

    internal fun noteReplaySize(sessionUri: String, chars: Long) {
        lastReplayChars = chars
        val changed = if (chars >= BIG_REPLAY_CHARS) {
            bigReplays[sessionUri] = chars to System.currentTimeMillis()
            true
        } else bigReplays.remove(sessionUri) != null
        if (changed) onBigReplaysChanged?.invoke(bigReplays.toMap())
    }

    /** On mobile data (history waiting for a tap), [sessionUri] skips its replay: the last one was big. */
    internal fun bigReplayDeferred(sessionUri: String): Boolean = historyDownloadsDeferred() &&
        bigReplays[sessionUri]?.let { System.currentTimeMillis() - it.second < REPLAY_DROP_MEMORY_MS } == true

    /**
     * Chats whose last cloud history download brought no turn that was not on screen already, with how many turns it
     * had and when (device: a chat's cloud export stuck at 1 turn while the host had 8; 64 MB, then 107 MB, 17 s, for
     * nothing). Their lightweight open waits for a tap, as on mobile data; a download that adds turns clears it.
     */
    internal val staleCloudHistories = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
    /** Decoded size of those useless downloads, for the gap card (this process only). */
    private val staleCloudHistoryBytes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile var onStaleCloudHistoriesChanged: ((Map<String, Pair<Long, Long>>) -> Unit)? = null

    fun seedStaleCloudHistories(values: Map<String, Pair<Long, Long>>) {
        val now = System.currentTimeMillis()
        values.forEach { (uri, v) -> if (now - v.second < REPLAY_DROP_MEMORY_MS) staleCloudHistories[uri] = v }
    }

    /**
     * A cloud history download of [chatUri] finished with [history]. What was shown of the chat: [shown] (taken
     * before the merge), its turns on screen and its cached snapshot.
     */
    internal fun noteCloudHistoryDownloaded(
        chatUri: String,
        sessionUri: String,
        history: List<io.github.rinceyuan.pilot.data.ChatTurn>,
        shown: Set<String> = emptySet()
    ) {
        if (history.isEmpty()) return
        val onScreen = HashSet(shown)
        _state.value.takeIf { it.chatUri == chatUri }?.turns?.mapTo(onScreen) { it.id }
        getCachedSessionSnapshot(sessionUri)?.takeIf { it.chatUri == chatUri }?.turns?.mapTo(onScreen) { it.id }
        val bytes = _state.value.takeIf { it.chatUri == chatUri }?.historyBackfillBytes ?: 0L
        val changed = if (onScreen.isNotEmpty() && history.all { it.id in onScreen }) {
            staleCloudHistories[chatUri] = history.size.toLong() to System.currentTimeMillis()
            if (bytes > 0L) staleCloudHistoryBytes[chatUri] = bytes
            onDiagEvent?.invoke("ChatPerf", "cloud history of $chatUri added nothing (${history.size} turns, all on screen): next opens wait for a tap")
            true
        } else {
            staleCloudHistoryBytes.remove(chatUri)
            staleCloudHistories.remove(chatUri) != null
        }
        if (changed) onStaleCloudHistoriesChanged?.invoke(staleCloudHistories.toMap())
        val lag = cloudHistoryLag(chatUri)
        _state.update { s -> if (s.chatUri == chatUri && s.cloudHistoryLag != lag) s.copy(cloudHistoryLag = lag) else s }
    }

    internal fun cloudHistoryLag(chatUri: String): CloudHistoryLag? =
        staleCloudHistories[chatUri]?.takeIf { cloudHistoryStale(chatUri) }
            ?.let { CloudHistoryLag(chatUri, it.second, staleCloudHistoryBytes[chatUri] ?: 0L) }

    internal fun cloudHistoryStale(chatUri: String): Boolean =
        staleCloudHistories[chatUri]?.let { System.currentTimeMillis() - it.second < REPLAY_DROP_MEMORY_MS } == true

    /**
     * Per host, when a restart was noticed (its serverSeq went back). Snapshots cached before then carry the old
     * process's seq; only the ones in memory were reset, so a disk copy (another session of the host, or after a
     * process restart) resumed from it in the new numbering and skipped what the new process had sent.
     */
    internal val hostSeqResetAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile var onHostSeqResetsChanged: ((Map<String, Pair<Long, Long>>) -> Unit)? = null

    fun seedHostSeqResets(values: Map<String, Pair<Long, Long>>) {
        val now = System.currentTimeMillis()
        values.forEach { (env, v) -> if (now - v.second < REPLAY_DROP_MEMORY_MS) hostSeqResetAtMs[env] = v.second }
    }

    /** The host's serverSeq when this client's current connection to it completed `initialize` (env id to seq). */
    @Volatile internal var hostSeqAtInitialize: Pair<String, Long>? = null

    /**
     * A new connection's [hostSeq] below a cached snapshot's seq of the same host: the host process restarted since and
     * counts from scratch. Its `reconnect` answers carry no serverSeq (device: no restart was ever detected from them),
     * so a replay from the old seq came back empty and the turns since the restart were silently missing.
     */
    internal fun noteHostSeqAtConnect(envId: String, hostSeq: Long?) {
        if (hostSeq == null || hostSeq <= 0L) return
        hostSeqAtInitialize = envId to hostSeq
        val stale = synchronized(sessionSnapshotCacheLock) {
            sessionSnapshotCache.values.filter { it.envId == envId && it.lastServerSeq > hostSeq }.maxOfOrNull { it.lastServerSeq }
        } ?: return
        onDiagEvent?.invoke("AhpPerf", "host restart detected at connect env=$envId seq $stale -> $hostSeq")
        invalidateHostSeqs(envId)
    }

    /** [envId] restarted: no snapshot of it may resume from its old seq, in memory, on disk or loaded later. */
    internal fun invalidateHostSeqs(envId: String) {
        hostSeqResetAtMs[envId] = System.currentTimeMillis()
        onHostSeqResetsChanged?.invoke(hostSeqResetAtMs.mapValues { it.value to it.value })
        val cleared = synchronized(sessionSnapshotCacheLock) {
            sessionSnapshotCache.entries.filter { it.value.envId == envId && it.value.lastServerSeq > 0L }.map { entry ->
                entry.value.copy(lastServerSeq = 0L).also { entry.setValue(it) }
            }
        }
        val disk = snapshotDiskCache ?: return
        cleared.filter { it.turns.isNotEmpty() }.forEach { c ->
            val generation = disk.writeGeneration(c.sessionUri)
            backfillScope.launch { disk.save(c, generation) }
        }
    }

    /**
     * A replay of [sessionUri] failed lately from a seq at or after [cachedSeq]. A full load since then moved the cache
     * past that seq: a replay from there is a different, small one (device: a chat cut off while 15k seqs behind still
     * skipped its replay 7 min later, after an open had brought it up to date, for a full subscribe on every open).
     */
    internal fun hotReplayRecentlyFailed(sessionUri: String, cachedSeq: Long = 0L): Boolean {
        val at = hotReplayFailedAtMs[sessionUri] ?: return false
        if (System.currentTimeMillis() - at >= HOT_REPLAY_FAILURE_BACKOFF_MS) return false
        val failedFrom = hotReplayFailedFromSeq[sessionUri] ?: return true
        return cachedSeq <= failedFrom
    }

    /** Last turn of the current chat that received an action, and when. */
    @Volatile internal var lastTurnActionId: String? = null
    @Volatile internal var lastTurnActionAtMs = 0L
    @Volatile private var lastTurnActionBeforeRefusalAtMs = 0L

    /** Turn the phone learned was running only from a refusal, and when it last showed any progress. */
    @Volatile private var watchedTurnId: String? = null
    @Volatile private var watchedTurnActivityAtMs = 0L

    /** Host whose projects `remoteProjects` holds, and the host of the latest listProjects request. */
    @Volatile internal var remoteProjectsEnvId: String? = null
    @Volatile internal var remoteProjectsRequestEnvId: String? = null

    @Volatile
    internal var webSocket: WebSocket? = null

    @Volatile
    internal var lastInboundFrameAtMs: Long = 0L
    @Volatile
    internal var connectedEnvId: String? = null
    val activeEnvironmentId: String?
        get() = lastSubscription?.envId

    @Volatile
    internal var currentClientId: String? = null
    @Volatile
    internal var toHostGroup: String? = null
    @Volatile
    internal var currentSessionUri: String? = null
    @Volatile
    internal var currentChatUri: String? = null
    @Volatile
    internal var lastKeepAliveTimeoutMs: Long = 60_000L
    @Volatile
    private var firstChunkAtMs: Long = 0L
    @Volatile
    private var lastChunkAtMs: Long = 0L
    @Volatile
    internal var lastAssembledChunkTotal: Int = 0
    @Volatile
    internal var lastAssembledAtMs: Long = 0L
    // session/metaChanged repeats the full checkpoint / reference lists on every tool call
    private val checkpointsParseMemo = LastValueMemo<JsonElement?, List<CheckpointSummary>>()
    private val githubRefsParseMemo = LastValueMemo<JsonElement?, List<GitHubReferenceItem>>()
    @Volatile
    internal var currentChangesetUri: String? = null
    /** Bumped by every openChangeset / closeChangeset; an older open's late result is discarded. */
    internal val changesetRequestGen = AtomicLong(0L)
    @Volatile
    internal var sessionChangesetDescriptors: List<ChangesetDescriptor> = emptyList()
    @Volatile
    internal var chatChangesetDescriptors: List<ChangesetDescriptor> = emptyList()
    @Volatile
    internal var isPassiveConnection: Boolean = false

    // Retained across socket drops for AWPS native reliable resume + AHP `reconnect` RPC
    @Volatile
    internal var lastReconnectEnvId: String? = null
    /** Always assigned right after [lastReconnectEnvId]; also remembered per host in [reconnectTickets]. */
    @Volatile
    internal var lastReconnectClientId: String? = null
        set(value) {
            field = value
            val envId = lastReconnectEnvId
            if (envId != null && !value.isNullOrBlank()) reconnectTickets[envId] = ReconnectTicket(value, System.currentTimeMillis())
        }

    internal class ReconnectTicket(val clientId: String, val atMs: Long)

    /**
     * AHP client id of the last connection to each host. `reconnect` with it replays what that host sent since,
     * so a host left a while ago (screen-off sleep, network change, another host opened) resumes without
     * `initialize` + a blocking `authenticate`; only the last host could before (device: 26 of 120 opens did
     * the full handshake).
     */
    internal val reconnectTickets = ConcurrentHashMap<String, ReconnectTicket>()

    /** What `initialize` told about a host; a resume to another host restores it instead of initializing again. */
    internal class HostProfile(val availableModels: List<io.github.rinceyuan.pilot.data.ModelOption>, val defaultDirectory: String)

    internal val hostProfiles = ConcurrentHashMap<String, HostProfile>()

    /**
     * [reconnectTickets] and [hostProfiles] as JSON, so the first open of each host after a process restart (an app
     * update, a background kill) resumes too instead of the full handshake (device: 12 of 68 opens, ~5.4 s vs ~1.5 s).
     */
    fun exportReconnectState(): String = kotlinx.serialization.json.buildJsonObject {
        val now = System.currentTimeMillis()
        for ((envId, ticket) in reconnectTickets) {
            val idleMs = hostIdleMs(envId, ticket.atMs)
            if (idleMs > resumeIdleLimitMs(envId)) continue
            val profile = hostProfiles[envId] ?: continue
            put(envId, kotlinx.serialization.json.buildJsonObject {
                put("clientId", ticket.clientId)
                put("at", now - idleMs)
                put("dir", profile.defaultDirectory)
                put("models", kotlinx.serialization.json.buildJsonArray {
                    profile.availableModels.forEach { m ->
                        add(kotlinx.serialization.json.buildJsonObject {
                            put("id", m.id)
                            put("name", m.name)
                            put("vendor", m.vendor)
                            m.maxContextWindow?.let { put("ctx", it) }
                            put("efforts", kotlinx.serialization.json.JsonArray(m.reasoningEfforts.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                            put("tiers", kotlinx.serialization.json.JsonArray(m.contextTiers.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                        })
                    }
                })
            })
        }
    }.toString()

    fun importReconnectState(raw: String?) {
        if (raw.isNullOrBlank()) return
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        for ((envId, el) in root) {
            val o = el as? JsonObject ?: continue
            val clientId = o["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val at = o["at"]?.jsonPrimitive?.longOrNull ?: continue
            if (now - at > RECONNECT_TICKET_MAX_AGE_MS) continue
            fun strings(key: String, m: JsonObject) = (m[key] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val models = (o["models"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { me ->
                val m = me as? JsonObject ?: return@mapNotNull null
                val id = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                io.github.rinceyuan.pilot.data.ModelOption(
                    id = id,
                    name = m["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    vendor = m["vendor"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    maxContextWindow = m["ctx"]?.jsonPrimitive?.intOrNull,
                    reasoningEfforts = strings("efforts", m),
                    contextTiers = strings("tiers", m)
                )
            }.orEmpty()
            // A host without its model list would leave the chat's model picker empty after a resume.
            if (models.isEmpty()) continue
            reconnectTickets.putIfAbsent(envId, ReconnectTicket(clientId, at))
            hostProfiles.putIfAbsent(envId, HostProfile(models, o["dir"]?.jsonPrimitive?.contentOrNull.orEmpty()))
        }
    }

    internal fun reconnectClientIdFor(envId: String): String? {
        val ticket = reconnectTickets[envId]
        val id = (if (lastReconnectEnvId == envId) lastReconnectClientId else null) ?: ticket?.clientId ?: return null
        val idleMs = hostIdleMs(envId, ticket?.atMs ?: 0L)
        if (idleMs > resumeIdleLimitMs(envId)) {
            if (ticket != null && reconnectTickets.remove(envId, ticket)) {
                onDiagEvent?.invoke("AhpPerf", "resume skipped env=$envId: idle ${idleMs / 60_000} min, the host forgot the client")
            }
            return null
        }
        return id
    }

    /**
     * When each host's connection (current or parked) last showed life: a frame, or its socket closing. A host keeps
     * a closed client's state for a while only (device: resumes after <=6 min idle worked, all after >=72 min got
     * -32008, each costing ~2.5 s before the full handshake).
     */
    internal val hostAliveAtMs = ConcurrentHashMap<String, Long>()

    /**
     * Per host, the shortest idle time after which it refused a resume (-32008), and when that was learned: hosts
     * forget a client after different times (device: 21-24 min); a learned limit only shortens [RECONNECT_TICKET_MAX_AGE_MS].
     */
    internal val resumeIdleLimits = ConcurrentHashMap<String, Pair<Long, Long>>()

    @Volatile var onResumeIdleLimitsChanged: ((Map<String, Pair<Long, Long>>) -> Unit)? = null

    /** A resume fell back: the saved tickets must drop it at once, or a restart offers the dead id again (device). */
    @Volatile var onReconnectTicketsChanged: (() -> Unit)? = null

    fun seedResumeIdleLimits(limits: Map<String, Pair<Long, Long>>) {
        val now = System.currentTimeMillis()
        limits.forEach { (env, v) -> if (now - v.second < RESUME_IDLE_LIMIT_MEMORY_MS) resumeIdleLimits[env] = v }
    }

    internal fun resumeIdleLimitMs(envId: String): Long {
        val learned = resumeIdleLimits[envId]?.takeIf { System.currentTimeMillis() - it.second < RESUME_IDLE_LIMIT_MEMORY_MS }?.first
        return minOf(RECONNECT_TICKET_MAX_AGE_MS, learned ?: Long.MAX_VALUE)
    }

    /** [envId] refused a resume after [idleMs] idle; a short idle says nothing about forgetting (a host restart). */
    internal fun noteResumeRefused(envId: String, idleMs: Long, message: String?) {
        onReconnectTicketsChanged?.invoke()
        if (message?.contains("-32008") != true || idleMs < RESUME_IDLE_LIMIT_MIN_MS) return
        val prev = resumeIdleLimits[envId]?.first
        if (prev != null && prev <= idleMs) return
        resumeIdleLimits[envId] = idleMs to System.currentTimeMillis()
        onResumeIdleLimitsChanged?.invoke(resumeIdleLimits.toMap())
    }

    /**
     * How long [envId] has not heard from this client: since its socket closed, or for a parked one since the host
     * last answered it (its pings do not run while the CPU sleeps, so a parked socket may be silent for long); null
     * while it is the current socket or nothing is remembered.
     */
    internal fun hostClientSilentMs(envId: String): Long? {
        if (webSocket != null && connectedEnvId == envId) return null
        parkedPool[envId]?.let { p -> return (System.currentTimeMillis() - maxOf(p.parkedAtMs, hostAliveAtMs[envId] ?: 0L)).coerceAtLeast(0L) }
        val ticketAtMs = reconnectTickets[envId]?.atMs ?: 0L
        reconnectClientIdFor(envId) ?: return null
        return hostIdleMs(envId, ticketAtMs)
    }

    /**
     * Screen-off keep-alive: a host forgets a client ~20 min after its last connection, and the next open then pays
     * the whole handshake (device: 5-7 s after a longer screen-off, ~1 s on a resume). Resumes [env] with its
     * remembered client id, which renews it, and closes that socket again in the same step; woken meanwhile, the
     * socket stays as after a prewarm.
     */
    suspend fun refreshHostClient(token: String, env: EnvironmentInfo, stillAsleep: () -> Boolean): Boolean {
        // A parked socket the host has not answered for that long is no keep-alive: resume on a fresh one.
        parkedPool[env.id]?.let { closeParked(it, "silent, keep-alive") }
        val ok = runCatchingActive { tryFastPrewarm(token, env, closeAfterIf = stillAsleep) }.getOrDefault(false)
        // Saved at once: a process killed while asleep restored the ticket from screen-off and dropped it as too old.
        if (ok) onReconnectTicketsChanged?.invoke()
        return ok
    }

    /** How long [envId]'s connection has been gone; 0 while its socket is open. */
    internal fun hostIdleMs(envId: String, ticketAtMs: Long): Long {
        if ((webSocket != null && connectedEnvId == envId) || parkedPool.containsKey(envId)) return 0L
        return (System.currentTimeMillis() - maxOf(ticketAtMs, hostAliveAtMs[envId] ?: 0L)).coerceAtLeast(0L)
    }

    /**
     * When the current socket was lost with its AWPS reliable session kept (network drop, screen-off sleep); 0 while
     * connected. The service drops such a session after about a minute, and a resume attempted later only costs a
     * failed WebSocket handshake.
     */
    @Volatile
    internal var awpsSessionLostAtMs = 0L

    /** A background re-authentication after `reconnect` was rejected (the host's keys may have changed). */
    @Volatile
    var onReauthFailed: (() -> Unit)? = null

    internal fun awpsResumeWindowOpen(): Boolean =
        awpsSessionLostAtMs == 0L || System.currentTimeMillis() - awpsSessionLostAtMs <= AWPS_RESUME_WINDOW_MS

    @Volatile
    internal var lastAuthChallenge: String? = null
    @Volatile
    internal var lastAuthToken: String? = null
    @Volatile
    internal var lastAuthEnv: EnvironmentInfo? = null

    @Volatile
    internal var lastSubscription: Subscription? = null
        set(value) {
            field = value
            // Live and consistent again (snapshot, or a replay from below the dropped action).
            value?.chatUri?.let { droppedChatSeqFloor.remove(it) }
        }

    /**
     * Per chat, the lowest seq of a live action dropped before it reached the state (the chat left, the socket closing
     * as it came in). The seq is per connection: a later action of any channel moved it past the dropped one, and a
     * resume or cached pair from that seq never brought it back (fuzzed: the echo of an accepted send lost for good).
     */
    internal val droppedChatSeqFloor = java.util.concurrent.ConcurrentHashMap<String, Long>()

    internal fun noteDroppedChatAction(channel: String?, seq: Long?) {
        if (channel == null || !channel.startsWith("ahp-chat:") || seq == null || seq <= 0L) return
        droppedChatSeqFloor.merge(channel, seq) { a, b -> minOf(a, b) }
    }

    /** [seq] for resuming [chatUri], kept below an action of it that was dropped. */
    internal fun resumeSeqBelowDropped(chatUri: String?, seq: Long): Long =
        chatUri?.let { droppedChatSeqFloor[it] }?.let { minOf(seq, it - 1) } ?: seq
    @Volatile
    internal var awpsConnectionId: String? = null
    @Volatile
    internal var awpsReconnectionToken: String? = null
    @Volatile
    internal var lastWsBaseUrl: String? = null
    @Volatile
    internal var lastWsSubprotocol: String? = null
    @Volatile
    internal var lastToHostGroup: String? = null
    @Volatile
    internal var keepAliveTimer: java.util.Timer? = null
    internal val oversizedChatUris = ConcurrentHashMap.newKeySet<String>()
    internal val slowSnapshotChatUris = ConcurrentHashMap.newKeySet<String>()
    /** Chats whose lightweight attach found no cloud history; routing them to delta replay only adds latency. */
    internal val historyUnavailableChatUris = ConcurrentHashMap.newKeySet<String>()
    internal val snapshotTimeoutCounts = ConcurrentHashMap<String, Int>()
    internal val sessionSnapshotCacheLock = Any()
    internal val sessionSnapshotCache = object : LinkedHashMap<String, CachedSessionSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSessionSnapshot>?): Boolean =
            size > MAX_CACHED_SESSION_SNAPSHOTS
    }
    internal val snapshotCacheGeneration = AtomicLong(0L)
    internal val backfillScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /*
     * `reconnect` bumps the host connection generation and drops its credentials until the next `authenticate`.
     * Anything sent in that window is rejected (-32007) or, for a turn, fails with "could not pin session
     * credentials to the turn starter". While the gap is open, requests wait and notifications are queued.
     */
    private val authGap = kotlinx.coroutines.flow.MutableStateFlow(false)
    @Volatile private var authGapOpenedAtMs = 0L
    // The authenticate deadline starts when reconnect returns: a dormant session's reconnect alone takes 8-30 s,
    // and expiring the gap meanwhile released queued sends into the still unauthenticated generation.
    @Volatile private var reconnectInFlight = false
    private class GatedNotify(val send: () -> Unit, val fail: () -> Unit)
    private val gatedNotifies = mutableListOf<GatedNotify>()

    private val authGapGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * A socket whose last `reconnect` got no answer (the attach was left, or it timed out): the host may have processed
     * it, which drops the connection's authentication, and the answer carrying the new challenge is lost. Reused as it
     * is, every `reconnect` on it reports the session and chat channels missing (device: 1.6 s after such a left
     * attach, the reopen fell back to a full subscribe, 5.1 s). Never parked or reused; see [dropSocketIfAuthLost].
     */
    @Volatile internal var authLostSocket: WebSocket? = null

    /**
     * The AWPS connection of [authLostSocket]: a reliable-session resume (screen off, network drop, send timeout) brings
     * back that same unauthenticated host connection under a new socket, so it is not resumed either.
     */
    @Volatile internal var authLostAwpsConnectionId: String? = null

    /** Closes the current socket if [authLostSocket]; the caller then connects afresh (fast reconnect or handshake). */
    internal fun dropSocketIfAuthLost(): Boolean {
        val ws = webSocket ?: return false
        if (ws !== authLostSocket) return false
        onDiagEvent?.invoke("AhpPerf", "closing socket env=$connectedEnvId: an unanswered reconnect may have dropped its auth")
        closeSocketInternal()
        return true
    }

    private fun openAuthGap() {
        synchronized(gatedNotifies) {
            authGapOpenedAtMs = System.currentTimeMillis()
            reconnectInFlight = true
            authGap.value = true
            authGapGeneration.incrementAndGet()
        }
    }

    /** reconnect returned: a failed one opened no new generation; a successful one now awaits authenticate. */
    private fun onReconnectReturned(succeeded: Boolean) {
        if (!succeeded) {
            reconnectInFlight = false
            closeAuthGap(deliver = false)
            return
        }
        val gen = synchronized(gatedNotifies) {
            reconnectInFlight = false
            authGapOpenedAtMs = System.currentTimeMillis()
            authGapGeneration.incrementAndGet()
        }
        if (!authGap.value) return
        // Never rely on a later send to notice expiry: release (or fail) the queue on time.
        backfillScope.launch {
            kotlinx.coroutines.delay(AUTH_GAP_MAX_MS)
            if (authGapGeneration.get() == gen && authGap.value) {
                Log.w("AhpClient", "auth gap expired without authenticate; releasing queued notifications")
                closeAuthGap()
            }
        }
    }

    /** Closes the gap; queued notifications are sent ([deliver]) or failed (socket gone). */
    internal fun closeAuthGap(deliver: Boolean = true) {
        // Sent before the gap reads as closed: a reconnect waiting for it (rpcCallOnce) otherwise went out ahead of them.
        val count = synchronized(gatedNotifies) {
            if (!authGap.value && gatedNotifies.isEmpty()) return
            var sent = 0
            while (gatedNotifies.isNotEmpty()) {
                val queued = gatedNotifies.toList().also { gatedNotifies.clear() }
                sent += queued.size
                queued.forEach { if (deliver) it.send() else it.fail() }
            }
            authGap.value = false
            sent
        }
        if (count > 0) Log.i("AhpClient", "auth gap closed: ${if (deliver) "sent" else "dropped"} $count queued notification(s)")
    }

    private fun authGapExpired(): Boolean {
        val elapsed = System.currentTimeMillis() - authGapOpenedAtMs
        return if (reconnectInFlight) elapsed > AUTH_GAP_RECONNECT_MAX_MS else elapsed > AUTH_GAP_MAX_MS
    }

    /** Queues [item] when the gap is open; returns false when it may be sent right away. */
    private fun queueIfAuthGap(item: GatedNotify): Boolean {
        if (!authGap.value) return false
        if (authGapExpired()) {
            closeAuthGap()
            return false
        }
        synchronized(gatedNotifies) {
            if (!authGap.value) return false
            gatedNotifies += item
            return true
        }
    }

    private fun hasGatedNotifies(): Boolean = synchronized(gatedNotifies) { authGap.value && gatedNotifies.isNotEmpty() }

    private suspend fun awaitAuthGapClosed() {
        // The deadline moves when reconnect returns, so re-evaluate it instead of waiting once.
        while (authGap.value) {
            if (authGapExpired()) {
                closeAuthGap()
                return
            }
            kotlinx.coroutines.withTimeoutOrNull(250L) { authGap.first { open -> !open } }
        }
    }

    /*
     * A `reconnect` returns the missed actions in its response, but live actions for the same channels can
     * reach the socket before that response is applied (the caller still re-authenticates first). Applied
     * early they arrive out of order, or are dropped because the channel is not current yet while their
     * serverSeq is still recorded, so a later replay skips them for good (e.g. a lost chat/turnComplete
     * leaves the turn "running"). The gate holds such live actions until the replay has been applied.
     */
    private val replayGateLock = Any()
    @Volatile private var replayGateChannels: Set<String> = emptySet()

    /** True while live actions of [channel] are held behind a pending replay. */
    internal fun isReplayGated(channel: String): Boolean = channel in replayGateChannels
    private val replayGateQueue = ArrayList<JsonObject>()
    private var replayGateToken = 0L

    /** Returns the token that [releaseReplayGate] / [discardReplayGate] need, so a stale caller cannot end a newer gate. */
    internal fun openReplayGate(channels: Set<String>): Long = synchronized(seqStateLock) {
        // Under seqStateLock: a live batch checks the gate there right before applying (applyChatActionsBatch).
        synchronized(replayGateLock) {
            replayGateQueue.clear()
            replayGateChannels = channels
            ++replayGateToken
        }
    }

    /** Applies [replayed] first, then the live actions held since the gate opened, in arrival order. */
    internal fun releaseReplayGate(
        token: Long,
        replayed: List<JsonObject> = emptyList(),
        keepHeld: (JsonObject) -> Boolean = { true }
    ) {
        if (synchronized(replayGateLock) { token != replayGateToken || replayGateChannels.isEmpty() }) {
            replayed.forEach { handleActionParams(it) }
            return
        }
        replayed.forEach { handleActionParams(it, bypassReplayGate = true) }
        // Live actions that came in while the replay was pending and that it already holds (up to its last seq): the
        // live stream and the replay overlap, and applied again they duplicated streamed text (fuzzed).
        val replayedUpTo = replayed.maxOfOrNull { it["serverSeq"]?.jsonPrimitive?.longOrNull ?: 0L } ?: 0L
        while (true) {
            val batch = synchronized(replayGateLock) {
                if (token != replayGateToken) return
                if (replayGateQueue.isEmpty()) {
                    replayGateChannels = emptySet()
                    return
                }
                replayGateQueue.toList().also { replayGateQueue.clear() }
            }
            batch.forEach { held ->
                val seq = held["serverSeq"]?.jsonPrimitive?.longOrNull
                // A refusal is never in the replay (it is no state), and dropped, the refused send was reported as
                // delivered and stayed a running ghost turn (fuzz).
                if (held["rejectionReason"] != null || ((seq == null || seq > replayedUpTo) && keepHeld(held))) {
                    handleActionParams(held, bypassReplayGate = true)
                }
            }
        }
    }

    /**
     * Drops held actions when a replay is abandoned (the fallback reloads fresh snapshots). With a [token],
     * only that replay's gate is discarded; without one (socket closed, session left) any gate is.
     */
    internal fun discardReplayGate(token: Long? = null) {
        val refusals = synchronized(replayGateLock) {
            if (token != null && token != replayGateToken) return
            // Refusals are no state a fresh snapshot brings back: dropped, a refused send was reported as delivered.
            replayGateQueue.filter { it["rejectionReason"] != null }.also {
                replayGateQueue.clear()
                replayGateChannels = emptySet()
            }
        }
        refusals.forEach { handleActionParams(it, bypassReplayGate = true) }
    }

    @Volatile
    internal var activeHistoryBackfillJob: Job? = null

    @Volatile
    internal var activeHistoryBackfillChatUri: String? = null

    @Volatile
    internal var backfilledHistoryChatUri: String? = null

    /**
     * Chats whose transcript this process already got complete: a full host snapshot or a finished cloud backfill.
     * Switching back to them skipped nothing before, so every return re-downloaded the cloud history (device: 8 s
     * and several MB per switch for an 80-turn chat) only to re-merge the same turns.
     */
    internal val historySettledChatUris: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun markHistorySettled(chatUri: String) {
        backfilledHistoryChatUri = chatUri
        historySettledChatUris += chatUri
    }

    /** Persisted (with a TTL) by the owner so a restart does not download an empty history again. */
    @Volatile var onHistoryUnavailable: ((chatUri: String) -> Unit)? = null

    internal fun markHistoryUnavailable(chatUri: String) {
        if (historyUnavailableChatUris.add(chatUri)) onHistoryUnavailable?.invoke(chatUri)
    }

    fun seedHistoryUnavailableChatUris(uris: Collection<String>) {
        uris.forEach { if (it.isNotBlank()) historyUnavailableChatUris.add(it) }
    }

    /**
     * Cloud history (newest ~80 turns) of lightweight chats, keyed by chat URI. Opening such a chat used to download
     * the whole cloud event stream every time (device: ~10 MB per open, 3.7 GB in 26 h, 512 MB of it on mobile data).
     */
    @Volatile internal var cloudHistoryDiskCache: io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache? = null

    internal val hostActiveSessionsReadAtMs = ConcurrentHashMap<String, Long>()

    private val recentListSessions = ConcurrentHashMap<String, Pair<Long, JsonObject>>()

    /** After a change to [envId]'s session list (e.g. an archive flag) the shared reply is stale. */
    internal fun forgetSharedListSessions(envId: String) {
        recentListSessions.remove(envId)
    }

    /**
     * `listSessions` on the current socket ([envId]'s), answered from a reply under [LIST_SESSIONS_SHARE_MS] old:
     * a restored socket's refresh and the session list's discovery asked the same host 3 s apart (device).
     */
    internal suspend fun listSessionsShared(envId: String, timeoutMs: Long): JsonObject {
        recentListSessions[envId]?.let { (at, resp) ->
            if (System.currentTimeMillis() - at < LIST_SESSIONS_SHARE_MS) return resp
        }
        // Two callers at the same moment (a fast prewarm's refresh and the list's discovery, device) share one call.
        val mine = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        val running = inFlightListSessions.putIfAbsent(envId, mine)
        if (running != null) return running.await()
        try {
            val resp = rpcCall("listSessions", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = timeoutMs).jsonObject
            if (connectedEnvId == envId) {
                recentListSessions[envId] = System.currentTimeMillis() to resp
                hostActiveSessionsReadAtMs[envId] = System.currentTimeMillis()
            }
            mine.complete(resp)
            return resp
        } catch (t: Throwable) {
            // A waiter must not read the first caller's cancellation as its own.
            mine.completeExceptionally(
                if (t is kotlinx.coroutines.CancellationException) IllegalStateException("listSessions cancelled") else t
            )
            throw t
        } finally {
            inFlightListSessions.remove(envId, mine)
        }
    }

    private val inFlightListSessions = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<JsonObject>>()

    /**
     * Per host, the client id of the last prewarm probe and when it was re-authenticated; the next probe resumes it
     * instead of a full handshake. Older than [RECONNECT_TICKET_MAX_AGE_MS] it is not offered, like the main client's.
     */
    internal val prewarmProbeClientIds = ConcurrentHashMap<String, Pair<String, Long>>()

    /** Persists [prewarmProbeClientIds] so the first prewarm after a restart can resume too. */
    @Volatile var onPrewarmProbeClientIdsChanged: ((Map<String, Pair<String, Long>>) -> Unit)? = null

    fun seedPrewarmProbeClientIds(ids: Map<String, Pair<String, Long>>) {
        prewarmProbeClientIds.putAll(ids.filter { it.key.isNotBlank() && it.value.first.isNotBlank() })
    }

    /**
     * Hosts that answered a probe resume with -32008 ("this connection has not completed `initialize`"): they keep
     * no state for a closed client, so every resume only cost a failed round trip before the full handshake (device:
     * 3 of 3 on one host, while another host resumed fine). Not resumed for [PROBE_RESUME_UNSUPPORTED_MS].
     */
    internal val probeResumeUnsupportedAtMs = ConcurrentHashMap<String, Long>()

    internal fun probeResumeSupported(envId: String): Boolean =
        System.currentTimeMillis() - (probeResumeUnsupportedAtMs[envId] ?: 0L) > PROBE_RESUME_UNSUPPORTED_MS

    /** Takes the host's probe client id and its age if still fresh enough to resume. */
    internal fun takePrewarmProbeClientId(envId: String): Pair<String, Long>? {
        val (id, at) = prewarmProbeClientIds.remove(envId) ?: return null
        // The saved copy goes too: after a restart it would offer this id again even if this resume fails.
        onPrewarmProbeClientIdsChanged?.invoke(prewarmProbeClientIds.toMap())
        val ageMs = System.currentTimeMillis() - at
        return (id to ageMs).takeIf { ageMs < resumeIdleLimitMs(envId) }
    }

    /** Persists [probeResumeUnsupportedAtMs]: lost on a restart, the next probe tried the host again (device). */
    @Volatile var onProbeResumeUnsupportedChanged: ((Map<String, Long>) -> Unit)? = null

    fun seedProbeResumeUnsupported(marks: Map<String, Long>) {
        val now = System.currentTimeMillis()
        marks.forEach { (env, at) -> if (env.isNotBlank() && now - at < PROBE_RESUME_UNSUPPORTED_MS) probeResumeUnsupportedAtMs[env] = at }
    }

    /**
     * A probe resume of [envId] answered -32008. Only a fresh id says the host keeps no probe state: an old one was
     * merely forgotten (device: a host resumed probes fine, then refused one idle for an hour and was off for 24 h).
     */
    internal fun noteProbeResumeRefused(envId: String, idAgeMs: Long) {
        // An old id was forgotten: that age is the host's limit for the main client's ids too (device: 55 min).
        if (idAgeMs >= PROBE_RESUME_FRESH_MS) return noteResumeRefused(envId, idAgeMs, "-32008")
        probeResumeUnsupportedAtMs[envId] = System.currentTimeMillis()
        onProbeResumeUnsupportedChanged?.invoke(probeResumeUnsupportedAtMs.toMap())
    }

    /**
     * Sessions whose prewarm replay the host cut off (closed the relay), and when: each retry cost 10-23 s (device: 3
     * of 3 on one chat). Not prewarmed again until the session is opened, which caches it anew.
     */
    internal val prewarmReplayDroppedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Logout / cache clear: nothing of the old login may be resumed. */
    fun forgetPrewarmProbeClients() {
        prewarmProbeClientIds.clear()
        onPrewarmProbeClientIdsChanged?.invoke(emptyMap())
        probeResumeUnsupportedAtMs.clear()
        replayDropCounts.clear()
        resumeIdleLimits.clear()
        bigReplays.clear()
        staleCloudHistories.clear()
        hostSeqResetAtMs.clear()
        // Also cleared from disk (TokenStore.clearCacheOnly); kept here, the next drop saved them all back.
        replayDrops.clear()
        onReplayDropsChanged?.invoke(emptyMap())
        heavyPrewarmChars.clear()
        onProbeResumeUnsupportedChanged?.invoke(emptyMap())
        prewarmReplayDroppedAtMs.clear()
    }

    /** True on a metered (mobile) network: the cloud history is then only downloaded when the user asks for it. */
    @Volatile var isMeteredNetwork: () -> Boolean = { false }

    /** The user's choice to download cloud history on mobile data as on Wi-Fi (off by default). */
    @Volatile var autoDownloadHistoryOnMetered: Boolean = false

    /** Cloud history downloads wait for a tap: on mobile data, unless the user allowed them there. */
    internal fun historyDownloadsDeferred(): Boolean = !autoDownloadHistoryOnMetered && isMeteredNetwork()

    /** Characters received on this client's sockets (~bytes: frames are JSON, mostly ASCII); sizes a prewarm. */
    internal val receivedFrameChars = java.util.concurrent.atomic.AtomicLong()

    /** Sessions whose last prewarm received at least [PREWARM_HEAVY_CHARS]: not prewarmed on mobile data. */
    internal val heavyPrewarmChars = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Catching [sessionUri] up only for an alert's text costs more than the text is worth: its last prewarm brought
     * [ALERT_TEXT_MAX_PREWARM_CHARS] or more (device: 20 MB, 21 s, for a band notification that still went out generic,
     * and the next session's alert waited behind it). A chat too big for the relay is no reason by itself: that is its
     * full snapshot, while its catch-ups are usually small (device: 83 KB, skipped by that rule). Nor is a catch-up the
     * host cuts off again and again (kept across restarts): each alert of one chat waited 7-10 s for that cut, then
     * went out generic anyway.
     */
    internal fun alertTextTooCostly(sessionUri: String): Boolean =
        (heavyPrewarmChars[sessionUri] ?: 0L) >= ALERT_TEXT_MAX_PREWARM_CHARS || replayCutOffRepeatedly(sessionUri)

    internal val historyBackfillGen = AtomicLong(0L)

    /** The cloud history download of the chat in view, shared by every attach of that chat. */
    @Volatile
    internal var cloudHistoryDownload: CloudHistoryDownload? = null
    internal val cloudHistoryLock = Any()

    /** Stops the shared cloud history download: the user left the chat (another session, the list, logout). */
    fun cancelCloudHistoryDownload() {
        val running = synchronized(cloudHistoryLock) { cloudHistoryDownload.also { cloudHistoryDownload = null } }
        running?.result?.cancel()
    }

    @Volatile
    var onOversizedChatDetected: ((chatUri: String, definitive: Boolean) -> Unit)? = null

    @Volatile
    var onOversizedChatCleared: ((String) -> Unit)? = null

    @Volatile
    var onDiagEvent: ((tag: String, message: String) -> Unit)? = null

    @Volatile
    internal var snapshotDiskCache: io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache? = null

    fun seedOversizedChatUris(uris: Collection<String>, definitive: Collection<String> = emptyList()) {
        uris.forEach { uri ->
            if (uri.isNotBlank()) oversizedChatUris.add(uri)
        }
        definitive.forEach { uri ->
            if (uri.isNotBlank()) {
                oversizedChatUris.add(uri)
                definitiveOversizedChatUris.add(uri)
            }
        }
    }

    /**
     * Subset of [oversizedChatUris] measured by a relay drop. Only these keep their mark when the cloud history is
     * empty; chats promoted by slow subscribes alone must be able to fall back to chat/subscribe again.
     */
    internal val definitiveOversizedChatUris: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun clearOversizedChatUris() {
        oversizedChatUris.clear()
        definitiveOversizedChatUris.clear()
        slowSnapshotChatUris.clear()
        historyUnavailableChatUris.clear()
        snapshotTimeoutCounts.clear()
    }

    fun isConnectedToHost(envId: String): Boolean =
        webSocket != null && connectedEnvId == envId

    fun clearTrimmedHistoryMarker() {
        _state.update {
            if (it.turnsNextCursor == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR) it.copy(turnsNextCursor = null) else it
        }
    }

    /** Chats attached via the delta-bypass path because they looked heavy (tokens / checkpoints), not measured. */
    internal val proactiveBypassChatUris: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun shouldUseLightweightAttach(chatUri: String): Boolean =
        chatUri in oversizedChatUris || chatUri in slowSnapshotChatUris

    /**
     * Chats whose cloud history stops before the host's last turn (the CLI resumed the session and later turns
     * were never exported): the lightweight attach would hide those turns, so they use chat/subscribe.
     */
    internal val cloudHistoryIncompleteChatUris: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Invoked when a background cloud history backfill turned out to miss turns the host has. */
    @Volatile var onCloudHistoryIncomplete: ((String) -> Unit)? = null

    /** Invoked when a chat is added to [cloudHistoryIncompleteChatUris], to persist it. */
    @Volatile var onCloudHistoryIncompleteMarked: ((String) -> Unit)? = null

    internal fun markCloudHistoryIncomplete(chatUri: String) {
        if (cloudHistoryIncompleteChatUris.add(chatUri)) onCloudHistoryIncompleteMarked?.invoke(chatUri)
    }

    @Volatile var onCloudHistoryIncompleteUnmarked: ((String) -> Unit)? = null

    /**
     * Chats whose host snapshot proved too large to read on every open: the automatic gap check leaves them on the
     * cloud path, or a tail gap would flip them between a full download and the cloud path on each attach.
     */
    internal val cloudGapTooLargeChatUris: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun unmarkCloudHistoryIncomplete(chatUri: String) {
        if (cloudHistoryIncompleteChatUris.remove(chatUri)) onCloudHistoryIncompleteUnmarked?.invoke(chatUri)
    }

    /**
     * [definitiveRelayDrop] marks the chat oversized at once; [relayDropped] says the relay really dropped it
     * (a multi-chunk download that succeeded is large, but a chat/subscribe still works for it).
     */
    internal fun recordSlowSnapshotBypass(chatUri: String, definitiveRelayDrop: Boolean, relayDropped: Boolean = definitiveRelayDrop) {
        if (chatUri.isBlank()) return
        slowSnapshotChatUris.add(chatUri)
        if (definitiveRelayDrop) {
            oversizedChatUris.add(chatUri)
            if (relayDropped) definitiveOversizedChatUris.add(chatUri)
            onOversizedChatDetected?.invoke(chatUri, relayDropped)
            return
        }
        val count = (snapshotTimeoutCounts[chatUri] ?: 0) + 1
        snapshotTimeoutCounts[chatUri] = count
        if (count >= REPEATED_TIMEOUT_PROMOTION_THRESHOLD) {
            oversizedChatUris.add(chatUri)
            onOversizedChatDetected?.invoke(chatUri, false)
        }
    }

    internal fun clearSnapshotBypassMarks(chatUri: String) {
        slowSnapshotChatUris.remove(chatUri)
        snapshotTimeoutCounts.remove(chatUri)
        definitiveOversizedChatUris.remove(chatUri)
        proactiveBypassChatUris.remove(chatUri)
        if (oversizedChatUris.remove(chatUri)) {
            onOversizedChatCleared?.invoke(chatUri)
        }
    }

    /** Drops every local running flag; the host's next action marks a turn that really runs as running again. */
    fun clearLocalRunningTurns() {
        _state.update { s ->
            if (s.turns.none { it.isActive }) s
            else s.copy(turns = s.turns.map { if (it.isActive) it.copy(isActive = false) else it })
        }
    }

    /** True if the host previously confirmed [turnId] as active by refusing a new turn. */
    fun wasTurnConfirmedActiveByHost(turnId: String): Boolean = turnId in hostRefusedActiveTurnIds

    /**
     * Marks [turnId] as an unrecoverable host zombie turn after `chat/turnCancelled` received no response on a turn
     * the host had confirmed active. Unlike [settleUnansweredCancel], keeps the turn marked active so we never trick
     * the user into sending again and hitting another refusal loop; returns held steering messages to restore.
     */
    fun markTurnUnrecoverableStuck(chatUri: String, turnId: String): List<io.github.rinceyuan.pilot.data.PendingChatMessage>? {
        var held: List<io.github.rinceyuan.pilot.data.PendingChatMessage>? = null
        var matchedSessionUri: String? = null
        _state.update { s ->
            val turn = s.turns.firstOrNull { it.id == turnId }
            if (s.chatUri != chatUri || turn == null || !turn.isActive) {
                s
            } else {
                held = s.pendingMessages.filter { it.kind == "steering" }
                matchedSessionUri = s.sessionUri
                s.copy(
                    stuckTurnId = turnId,
                    unrecoverableStuckTurnId = turnId
                )
            }
        }
        if (held != null) {
            unrecoverableStuckTurnIds += turnId
            matchedSessionUri?.let { unrecoverableStuckTurnBySession[it] = turnId }
            onDiagEvent?.invoke("AhpPerf", "cancel of host-active turn $turnId got no answer -> marked unrecoverable")
        }
        return held
    }

    /**
     * Reconciles cached zombie-turn markers against an authoritative full chat snapshot from the host:
     * if the host no longer reports the previously recorded zombie turn as active (e.g. recovered locally
     * via `ping` or a host restart), clears the stale markers so no phantom yellow banner lingers.
     */
    internal fun resolveUnrecoverableTurnFromSnapshot(
        sessionUri: String,
        turns: List<io.github.rinceyuan.pilot.data.ChatTurn>
    ): String? {
        val activeTurnId = turns.lastOrNull { it.isActive }?.id
        val recordedZombie = unrecoverableStuckTurnBySession[sessionUri]
        return when {
            activeTurnId == null -> {
                if (recordedZombie != null) {
                    unrecoverableStuckTurnBySession.remove(sessionUri)
                    unrecoverableStuckTurnIds.remove(recordedZombie)
                    hostRefusedActiveTurnIds.remove(recordedZombie)
                    cancelAttemptedTurnIds.remove(recordedZombie)
                }
                null
            }
            activeTurnId == recordedZombie || activeTurnId in unrecoverableStuckTurnIds -> activeTurnId
            else -> {
                if (recordedZombie != null) {
                    unrecoverableStuckTurnBySession.remove(sessionUri)
                    unrecoverableStuckTurnIds.remove(recordedZombie)
                }
                null
            }
        }
    }

    /**
     * Tears down the stale socket and clears zombie-turn tracking before reconnecting to a freshly restarted host,
     * while preserving the rendered chat transcript on screen during the transition.
     */
    fun prepareForHostRestart(sessionUri: String? = currentSessionUri, hostEnvId: String? = null) {
        // Only the restarting host's sockets: the other hosts' parked ones were closed too (device: three hosts,
        // each next open a full handshake).
        val restartingEnvId = hostEnvId ?: connectedEnvId ?: lastReconnectEnvId
        if (restartingEnvId == null) closeAllParkedConnections("host restart")
        else parkedPool.values.filter { it.env.id == restartingEnvId }.forEach { closeParked(it, "host restart") }
        closeSocketInternal()
        lastReconnectEnvId?.let { reconnectTickets.remove(it) }
        lastReconnectEnvId = null
        lastReconnectClientId = null
        awpsConnectionId = null
        awpsReconnectionToken = null
        lastSeenServerSeq.set(0L)
        unrecoverableStuckTurnIds.clear()
        cancelAttemptedTurnIds.clear()
        hostRefusedActiveTurnIds.clear()
        if (sessionUri != null) {
            unrecoverableStuckTurnBySession.remove(sessionUri)
        } else {
            unrecoverableStuckTurnBySession.clear()
        }
        _state.update { s ->
            s.copy(
                phase = ConnectionPhase.DISCONNECTED,
                connectionProgress = ConnectionProgress(),
                stuckTurnId = null,
                unrecoverableStuckTurnId = null,
                errorMessage = null
            )
        }
    }

    /**
     * A cancel of [turnId] the host neither echoed nor refused: the turn was not running there (seen: a turn that
     * ended on the host stayed "running" on the phone; 16 stop taps did nothing). Drops its local running flag;
     * its state stays unset, so any real action of that turn marks it running again. Returns the steering messages
     * the host still holds (with no turn running they are never read), or null when nothing was cleared.
     *
     * A turn that started or showed activity recently is left alone: the CLI only stops after the current tool
     * call (or MCP startup) returns, so silence there means "busy", not "ended" (device log: a turn 6 s old was
     * cleared as finished, then ran on for 20 s on the host).
     */
    fun settleUnansweredCancel(chatUri: String, turnId: String): List<io.github.rinceyuan.pilot.data.PendingChatMessage>? {
        var held: List<io.github.rinceyuan.pilot.data.PendingChatMessage>? = null
        val now = System.currentTimeMillis()
        val recentlyActive = lastTurnActionId == turnId && now - lastTurnActionAtMs < CANCEL_SETTLE_QUIET_MS
        _state.update { s ->
            val turn = s.turns.firstOrNull { it.id == turnId }
            val young = turn != null && (AhpParser.turnAgeMs(turn, now)?.let { it < CANCEL_SETTLE_QUIET_MS } ?: false)
            if (s.chatUri != chatUri || turn == null || !turn.isActive || turn.state != null || recentlyActive || young) {
                s
            } else {
                held = s.pendingMessages.filter { it.kind == "steering" }
                s.copy(
                    turns = s.turns.map { if (it.id == turnId) it.copy(isActive = false) else it },
                    stuckTurnId = s.stuckTurnId?.takeIf { it != turnId }
                )
            }
        }
        if (held != null) onDiagEvent?.invoke("AhpPerf", "cancel of $turnId got no answer; cleared its local running flag")
        return held
    }

    /** True when [turnId]'s last part is a successful `task_complete` and the turn has been quiet since. */
    private fun turnEndedWithTaskComplete(turnId: String): Boolean {
        val turns = _state.value.turns
        val turn = turns.firstOrNull { it.id == turnId }
            // On large-chat delta-bypass attach, cloud history uses synthetic turn IDs rather than the host's
            // `copilot-turn-*` ID: if we saw zero live activity for [turnId] and the latest historical turn
            // already completed with `task_complete`, treat it as the same stuck post-completion turn.
            ?: turns.lastOrNull { it.parts.isNotEmpty() }?.takeIf { lastTurnActionBeforeRefusalAtMs == 0L }
            ?: return false
        if (!AhpParser.endsWithCompletedTaskComplete(turn)) return false
        // The refusal itself was just recorded as activity; judge by what happened before it.
        return lastTurnActionBeforeRefusalAtMs.let { it == 0L || System.currentTimeMillis() - it >= FINISHED_TURN_QUIET_MS }
    }

    /** The cancellation of a turn the phone ended for the host is shown as the completion it really was. */
    private fun asCompletionIfSilentlyEnded(action: JsonObject): JsonObject {
        if (action["type"]?.jsonPrimitive?.contentOrNull != "chat/turnCancelled") return action
        val id = action["turnId"]?.jsonPrimitive?.contentOrNull ?: return action
        if (!silentlyEndedTurnIds.remove(id)) return action
        return JsonObject(action + ("type" to JsonPrimitive("chat/turnComplete")))
    }

    /**
     * The host refused a new turn because of [turnId], which the phone did not know was running. If it then shows
     * no progress for [STUCK_TURN_QUIET_MS], flag it so the user can end it (a real long tool call also goes quiet,
     * so it is never cancelled automatically).
     */
    private fun watchForStuckTurn(chatUri: String, turnId: String) {
        watchedTurnId = turnId
        val startedAt = System.currentTimeMillis()
        watchedTurnActivityAtMs = startedAt
        backfillScope.launch {
            kotlinx.coroutines.delay(STUCK_TURN_QUIET_MS)
            if (watchedTurnId != turnId || watchedTurnActivityAtMs != startedAt || currentChatUri != chatUri) return@launch
            var flagged = false
            _state.update { s ->
                if (s.chatUri != chatUri || s.activeTurnId != turnId) s
                else s.copy(stuckTurnId = turnId).also { flagged = true }
            }
            if (flagged) onDiagEvent?.invoke("AhpPerf", "turn $turnId refused new turns but showed no progress for ${STUCK_TURN_QUIET_MS / 1000}s")
        }
    }

    internal fun cancelHistoryBackfill(clearBackfilled: Boolean = true) {
        historyBackfillGen.incrementAndGet()
        // The cancelled job's finally skips clearing the spinner (its generation is stale); left on, a later
        // re-attach through a replay path kept "loading older turns" forever and blocked loading more.
        val cancelledChat = activeHistoryBackfillChatUri?.takeIf { activeHistoryBackfillJob?.isActive == true }
        if (cancelledChat != null) {
            _state.update { s ->
                if (s.chatUri == cancelledChat && s.isLoadingOlderTurns) {
                    s.copy(isLoadingOlderTurns = false, isSyncingLatestTurns = false, historyBackfillMissing = true)
                } else s
            }
        }
        activeHistoryBackfillJob?.cancel()
        activeHistoryBackfillJob = null
        activeHistoryBackfillChatUri = null
        if (clearBackfilled) {
            backfilledHistoryChatUri = null
        }
    }

    internal fun startAhpKeepAliveTimer(keepAliveTimeoutMs: Long) {
        stopAhpKeepAliveTimer()
        val effectiveTimeoutMs = keepAliveTimeoutMs.takeIf { it > 0L } ?: 60_000L
        lastKeepAliveTimeoutMs = effectiveTimeoutMs
        // OkHttp's 45s WebSocket ping already keeps NAT/relay paths alive and detects dead sockets;
        // this app-level ping only has to beat the host's session timeout (typically 15 min).
        val intervalMs = (effectiveTimeoutMs / 3L).coerceIn(15_000L, AHP_KEEPALIVE_MAX_INTERVAL_MS)
        val timer = java.util.Timer("ahp-keepalive", true)
        // Use fixed-delay schedule() instead of scheduleAtFixedRate() to avoid burst catch-up pings after Android Doze/cache wakeups
        timer.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (webSocket != null && toHostGroup != null) {
                    rpcNotify("ping", buildJsonObject { put("channel", "ahp-root://") })
                }
            }
        }, intervalMs, intervalMs)
        keepAliveTimer = timer
        Log.d("AhpClient", "Started AHP ping keepalive timer every ${intervalMs}ms (server timeout=${effectiveTimeoutMs}ms)")
    }

    internal fun stopAhpKeepAliveTimer() {
        runCatching { keepAliveTimer?.cancel() }
        keepAliveTimer = null
    }

    internal fun sendCapabilitiesBatch(ws: WebSocket, hostGroup: String) {
        val frame = buildJsonObject {
            put("type", "sendToGroup")
            put("group", hostGroup)
            put("ackId", ackIdGen.getAndIncrement())
            put("dataType", "json")
            put("noEcho", true)
            putJsonObject("data") {
                put("kind", "capabilities")
                put("accepts", buildJsonArray { add(JsonPrimitive("batch")) })
            }
        }.toString()
        ws.send(frame)
    }

    /** Guards applying chat actions together with the seq that counts them (see applyChatActionsBatch). */
    private val seqStateLock = Any()

    internal fun updateServerSeq(seq: Long?) {
        if (seq != null && seq > 0L) {
            lastSeenServerSeq.accumulateAndGet(seq) { prev, next -> maxOf(prev, next) }
        }
    }

    internal suspend fun openSocketAndJoinGroups(conn: ConnectResponse): WebSocket {
        val hostGroup = conn.groups["to_host"]
            ?: conn.groups.entries.firstOrNull { it.key.contains("host") }?.value
            ?: throw IllegalStateException("未获取到 AWPS to_host 分组")

        val opened = CompletableDeferred<Unit>()
        val wsUrl = if (conn.wpsEndpoint.contains("access_token=")) {
            conn.wpsEndpoint
        } else {
            val sep = if (conn.wpsEndpoint.contains("?")) "&" else "?"
            "${conn.wpsEndpoint}${sep}access_token=${URLEncoder.encode(conn.accessToken, "UTF-8")}"
        }
        lastWsBaseUrl = wsUrl
        lastWsSubprotocol = conn.subprotocol
        lastToHostGroup = hostGroup
        awpsConnectionId = null
        awpsReconnectionToken = null
        lastAwpsSequenceId = 0L
        // A partial kept for a resume (screen off mid-snapshot) can't be finished on a new connection.
        reassembler.clear()

        val request = Request.Builder()
            .url(wsUrl)
            .header("Sec-WebSocket-Protocol", conn.subprotocol)
            .build()

        // 0 = connecting, 1 = opened, 2 = abandoned (timed out / failed / cancelled before the handshake finished)
        val openState = java.util.concurrent.atomic.AtomicInteger(0)
        val ws = wsHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!openState.compareAndSet(0, 1)) {
                    webSocket.cancel()
                    return
                }
                this@AhpSessionClient.webSocket = webSocket
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@AhpSessionClient.webSocket === webSocket) {
                    handleIncomingFrameSafely(webSocket, text)
                } else if (isParkedSocket(webSocket)) {
                    ackParkedFrame(webSocket, text)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val isCurrent = this@AhpSessionClient.webSocket === webSocket
                val msg = "ws failure (current=$isCurrent, http=${response?.code}): ${t.javaClass.simpleName}: ${t.message}"
                Log.w("AhpClient", msg)
                onDiagEvent?.invoke("WsDiag", msg)
                if (!opened.isCompleted) opened.completeExceptionally(t)
                if (isParkedSocket(webSocket)) dropParkedConnection(webSocket, "failure")
                if (this@AhpSessionClient.webSocket === webSocket) {
                    if (awpsSessionLostAtMs == 0L) awpsSessionLostAtMs = System.currentTimeMillis()
                    stopAhpKeepAliveTimer()
                    cacheBeforeLosingSocket()
                    failAllPending(t)
                    this@AhpSessionClient.webSocket = null
                    connectedEnvId = null
                    _state.update {
                        if (it.phase == ConnectionPhase.READ_ONLY_HISTORY) it
                        else it.copy(
                            phase = ConnectionPhase.ERROR,
                            connectionProgress = ConnectionProgress(),
                            errorMessage = "连接断开: ${t.message ?: "网络异常"}"
                        )
                    }
                }
            }

            // OkHttp reports a server close only here and waits for ours before onClosed: answer it so the drop is seen.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = this@AhpSessionClient.webSocket === webSocket
                val msg = "ws closed (current=$isCurrent): code=$code reason=$reason"
                Log.w("AhpClient", msg)
                onDiagEvent?.invoke("WsDiag", msg)
                if (isParkedSocket(webSocket)) dropParkedConnection(webSocket, "closed $code")
                if (this@AhpSessionClient.webSocket === webSocket) {
                    stopAhpKeepAliveTimer()
                    if (code == 1008 || code in 4000..4999) {
                        awpsConnectionId = null
                        awpsReconnectionToken = null
                    }
                    cacheBeforeLosingSocket()
                    failAllPending(IllegalStateException("WebSocket 已关闭 ($code)"))
                    this@AhpSessionClient.webSocket = null
                    connectedEnvId = null
                    _state.update {
                        if (it.phase == ConnectionPhase.READ_ONLY_HISTORY) it
                        else it.copy(
                            phase = ConnectionPhase.DISCONNECTED,
                            connectionProgress = ConnectionProgress()
                        )
                    }
                }
            }
        })

        try {
            withTimeoutOrNull(15_000) { opened.await() }
                ?: run { if (openState.compareAndSet(0, 2)) throw IllegalStateException("建立实时 WebSocket 通道超时 (15s)") }
            webSocket = ws
            currentClientId = conn.clientId
            toHostGroup = hostGroup
            isPassiveConnection = conn.passive

            val joinAckIds = mutableListOf<Int>()
            val joinAckDeferreds = mutableListOf<CompletableDeferred<Unit>>()
            for ((k, group) in conn.groups) {
                if (k != "to_host" && !k.contains("host")) {
                    val ackId = ackIdGen.getAndIncrement()
                    val ackDeferred = CompletableDeferred<Unit>()
                    pendingAcks[ackId] = ackDeferred
                    joinAckIds.add(ackId)
                    joinAckDeferreds.add(ackDeferred)
                    val joinMsg = buildJsonObject {
                        put("type", "joinGroup")
                        put("group", group)
                        put("ackId", ackId)
                    }.toString()
                    ws.send(joinMsg)
                }
            }
            if (joinAckDeferreds.isNotEmpty()) {
                // Not awaited: the service handles one connection's frames in order, so the group is joined before
                // the host sees the first request sent below (waiting cost a round trip to the relay per connect).
                // A rejected join fails the socket at once instead of leaving that request to time out.
                backfillScope.launch {
                    try {
                        val rejected = withTimeoutOrNull(4_000) {
                            runCatching { joinAckDeferreds.awaitAll() }.exceptionOrNull()
                        }
                        if (rejected != null) failCurrentSocket(ws, "加入中继分组失败", "joinGroup rejected (${rejected.message})")
                    } finally {
                        joinAckIds.forEach(pendingAcks::remove)
                    }
                }
            }
            // Negotiate batch envelope support with the host so streaming deltas coalesce per tick
            sendCapabilitiesBatch(ws, hostGroup)
            return ws
        } catch (t: Throwable) {
            openState.compareAndSet(0, 2)
            runCatching { ws.close(1000, "socket open failed") }
            throw t
        }
    }

    /** Open state of the current AWPS resume attempt (see openState in openSocketAndJoinGroups). */
    /** Highest AWPS reliable-protocol sequence id processed on the current connection (dedups redelivery). */
    @Volatile internal var lastAwpsSequenceId = 0L

    @Volatile private var resumeOpenState = java.util.concurrent.atomic.AtomicInteger(2)

    fun canAttemptAwpsNativeResume(envId: String): Boolean =
        lastReconnectEnvId == envId &&
            !awpsConnectionId.isNullOrBlank() &&
            !awpsReconnectionToken.isNullOrBlank() &&
            !lastWsBaseUrl.isNullOrBlank() &&
            !lastWsSubprotocol.isNullOrBlank() &&
            !lastToHostGroup.isNullOrBlank() &&
            awpsConnectionId != authLostAwpsConnectionId &&
            awpsResumeWindowOpen()

    /**
     * Attempts native Azure Web PubSub reliable WebSocket session recovery using
     * `awps_connection_id` + `awps_reconnection_token` before falling back to REST `/reconnect` + HPKE.
     */
    internal suspend fun tryAwpsNativeResume(
        env: EnvironmentInfo,
        sessionUri: String,
        chatUri: String
    ): Boolean = connectMutex.withLock {
        val connId = awpsConnectionId ?: return@withLock false
        val reconnToken = awpsReconnectionToken ?: return@withLock false
        val baseUrl = lastWsBaseUrl ?: return@withLock false
        val subprotocol = lastWsSubprotocol ?: return@withLock false
        val hostGroup = lastToHostGroup ?: return@withLock false
        if (lastReconnectEnvId != env.id) return@withLock false
        if (!awpsResumeWindowOpen()) {
            onDiagEvent?.invoke("AhpPerf", "awps resume skipped: session lost ${(System.currentTimeMillis() - awpsSessionLostAtMs) / 1000}s ago")
            awpsConnectionId = null
            awpsReconnectionToken = null
            return@withLock false
        }
        if (connId == authLostAwpsConnectionId) {
            onDiagEvent?.invoke("AhpPerf", "awps resume skipped: an unanswered reconnect may have dropped its auth")
            awpsConnectionId = null
            awpsReconnectionToken = null
            authLostAwpsConnectionId = null
            return@withLock false
        }

        val wasPassive = isPassiveConnection
        var ws: WebSocket? = null
        var socketOpened = false
        try {
            closeSocketInternal(preserveAwpsResume = true)
            _state.update {
                it.copy(
                    phase = ConnectionPhase.CONNECTING,
                    environmentName = env.name.ifBlank { env.hostname ?: env.id },
                    connectionProgress = buildFastReconnectProgress(env.shortHostName),
                    errorMessage = null
                )
            }
            // AWPS redelivers unacknowledged messages right after the handshake, on the socket thread, before this
            // coroutine resumes. With these still null those frames were acked, advanced serverSeq and were then
            // dropped as "not the current chat", i.e. lost for good.
            toHostGroup = hostGroup
            currentClientId = lastReconnectClientId
            connectedEnvId = env.id
            currentSessionUri = sessionUri
            currentChatUri = chatUri
            isPassiveConnection = wasPassive
            val sep = if (baseUrl.contains("?")) "&" else "?"
            val resumeUrl = "$baseUrl${sep}awps_connection_id=${URLEncoder.encode(connId, "UTF-8")}" +
                "&awps_reconnection_token=${URLEncoder.encode(reconnToken, "UTF-8")}"
            val opened = CompletableDeferred<Unit>()
            resumeOpenState = java.util.concurrent.atomic.AtomicInteger(0)
            val req = Request.Builder()
                .url(resumeUrl)
                .header("Sec-WebSocket-Protocol", subprotocol)
                .build()
            val attemptState = resumeOpenState
            ws = wsHttp.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!attemptState.compareAndSet(0, 1)) {
                        webSocket.cancel()
                        return
                    }
                    this@AhpSessionClient.webSocket = webSocket
                    opened.complete(Unit)
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (this@AhpSessionClient.webSocket === webSocket) {
                        handleIncomingFrameSafely(webSocket, text)
                    } else if (isParkedSocket(webSocket)) {
                        ackParkedFrame(webSocket, text)
                    }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val isCurrent = this@AhpSessionClient.webSocket === webSocket
                    val msg = "ws failure (current=$isCurrent, http=${response?.code}): ${t.javaClass.simpleName}: ${t.message}"
                    Log.w("AhpClient", msg)
                    onDiagEvent?.invoke("WsDiag", msg)
                    if (!opened.isCompleted) opened.completeExceptionally(t)
                    if (isParkedSocket(webSocket)) dropParkedConnection(webSocket, "failure")
                    if (this@AhpSessionClient.webSocket === webSocket) {
                        if (awpsSessionLostAtMs == 0L) awpsSessionLostAtMs = System.currentTimeMillis()
                        stopAhpKeepAliveTimer()
                        cacheBeforeLosingSocket()
                        failAllPending(t)
                        this@AhpSessionClient.webSocket = null
                        connectedEnvId = null
                        _state.update {
                            if (it.phase == ConnectionPhase.READ_ONLY_HISTORY) it
                            else it.copy(
                                phase = ConnectionPhase.ERROR,
                                connectionProgress = ConnectionProgress(),
                                errorMessage = "连接断开: ${t.message ?: "网络异常"}"
                            )
                        }
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val isCurrent = this@AhpSessionClient.webSocket === webSocket
                    val msg = "ws closed (current=$isCurrent): code=$code reason=$reason"
                    Log.w("AhpClient", msg)
                    onDiagEvent?.invoke("WsDiag", msg)
                    if (isParkedSocket(webSocket)) dropParkedConnection(webSocket, "closed $code")
                    if (this@AhpSessionClient.webSocket === webSocket) {
                        stopAhpKeepAliveTimer()
                        if (code == 1008 || code in 4000..4999) {
                            awpsConnectionId = null
                            awpsReconnectionToken = null
                        }
                        cacheBeforeLosingSocket()
                        failAllPending(IllegalStateException("WebSocket 已关闭 ($code)"))
                        this@AhpSessionClient.webSocket = null
                        connectedEnvId = null
                        _state.update {
                            if (it.phase == ConnectionPhase.READ_ONLY_HISTORY) it
                            else it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                connectionProgress = ConnectionProgress()
                            )
                        }
                    }
                }
            })
            withTimeoutOrNull(8_000) { opened.await() }
                ?: run { if (attemptState.compareAndSet(0, 2)) throw IllegalStateException("AWPS 原生恢复超时") }
            socketOpened = true
            webSocket = ws
            toHostGroup = hostGroup
            currentClientId = lastReconnectClientId
            connectedEnvId = env.id
            currentSessionUri = sessionUri
            currentChatUri = chatUri
            isPassiveConnection = wasPassive
            lastSubscription = Subscription(env.id, sessionUri, chatUri)

            // Verify end-to-end host liveness with a quick AHP `ping` RPC
            pingWhileReceiving()
            startAhpKeepAliveTimer(lastKeepAliveTimeoutMs)
            val passiveWarning = if (wasPassive) {
                "当前连接为只读模式（passive），无法发送回复。请退出后粘贴电脑端 gh auth token 登录。"
            } else null
            _state.update {
                it.copy(
                    phase = ConnectionPhase.CONNECTED,
                    sessionUri = sessionUri,
                    chatUri = chatUri,
                    localClientId = lastReconnectClientId,
                    connectionProgress = ConnectionProgress(),
                    errorMessage = passiveWarning
                )
            }
            announceActiveClient(sessionUri)
            Log.i("AhpClient", "AWPS native reliable resume SUCCEEDED without HPKE round-trip!")
            true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            resumeOpenState.compareAndSet(0, 2)
            runCatching { ws?.cancel() }
            closeSocketInternal(preserveAwpsResume = true)
            throw ce
        } catch (t: Throwable) {
            resumeOpenState.compareAndSet(0, 2)
            val preserveToken = !socketOpened && (t is java.io.IOException)
            Log.w(
                "AhpClient",
                "AWPS native resume unavailable (${t.message}, preserveToken=$preserveToken), falling back to AHP reconnect"
            )
            if (preserveToken) {
                runCatching { ws?.cancel() }
                closeSocketInternal(preserveAwpsResume = true)
            } else {
                awpsConnectionId = null
                awpsReconnectionToken = null
                runCatching { ws?.close(1000, "resume fallback") }
                closeSocketInternal()
            }
            false
        }
    }

    internal val _state = MutableStateFlow(LiveSessionState())
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    internal fun nextTrackedClientSeq(): Long {
        val seq = clientSeqGen.getAndIncrement()
        dispatchedSeqs.add(seq)
        if (dispatchedSeqs.size > 512) {
            val cutoff = seq - 500
            dispatchedSeqs.removeIf { it < cutoff }
        }
        return seq
    }


    fun cacheCurrentSessionSnapshot() {
        // Turns and seq as one pair (see applyChatActionsBatch).
        val (s, seenSeq) = synchronized(seqStateLock) { _state.value to lastSeenServerSeq.get() }
        val uri = s.sessionUri?.takeIf { it.isNotBlank() } ?: return
        if (s.phase == ConnectionPhase.READ_ONLY_HISTORY) return
        if (s.turns.isEmpty() && s.phase != ConnectionPhase.CONNECTED) return
        // lastSeenServerSeq is per socket, and the socket may already belong to another host (session-list
        // prewarm, a re-attach in progress). Only trust it while this exact session is the live subscription.
        val sub = lastSubscription
        val liveSubscription = s.phase == ConnectionPhase.CONNECTED && !s.isOversizedWithoutHistory &&
            sub != null && sub.sessionUri == uri && sub.envId == connectedEnvId
        val existing = synchronized(sessionSnapshotCacheLock) { sessionSnapshotCache[uri] }
        // A live-only chat whose history is still downloading (or failed to) shows a partial transcript; with a
        // trusted seq the next start would replay onto it and never fetch the history again. A replay on top of
        // the cached snapshot is as complete as that snapshot, though: keeping its old seq made every short visit
        // (left before the history download ended) replay from further back (device: 26 of 103 reopenings, hot
        // replay p50 5.5 s against 2.2 s).
        // While the latest turns still come with the cloud history (a bypass attach), the cached turns plus the live
        // ones miss what happened in between: trusted, that gap would never be filled.
        val seqTrusted = liveSubscription && !s.isSyncingLatestTurns && s.unsyncedAfterTurnId == null &&
            ((!s.isLoadingOlderTurns && !s.historyBackfillMissing) || extendsReplayableSnapshot(s.turns, existing))
        // Never replace a replayable (turns, seq) pair with an untrusted one; that forces a full snapshot.
        if (!seqTrusted && existing != null && existing.lastServerSeq > 0L) return
        val cacheEnvId = if (seqTrusted) sub!!.envId else connectedEnvId ?: lastReconnectEnvId
        val built = CachedSessionSnapshot(
            sessionUri = uri,
            chatUri = s.chatUri ?: currentChatUri,
            envId = cacheEnvId,
            environmentName = s.environmentName,
            sessionTitle = s.sessionTitle,
            workingDirectory = s.workingDirectory,
            turns = s.turns.takeLast(MAX_CACHED_TURNS_PER_SESSION),
            turnsNextCursor = if (s.turns.size > MAX_CACHED_TURNS_PER_SESSION) {
                io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR
            } else s.turnsNextCursor,
            pendingMessages = s.pendingMessages,
            selectedModelId = s.selectedModelId,
            selectedReasoningEffort = s.selectedReasoningEffort,
            selectedContextTier = s.selectedContextTier,
            selectedProviderId = s.selectedProviderId,
            sessionMode = s.sessionMode,
            approvalMode = s.approvalMode,
            effectiveApprovalMode = s.effectiveApprovalMode,
            usageInfo = s.usageInfo,
            autoModeResolution = s.autoModeResolution,
            checkpoints = s.checkpoints,
            githubReferences = s.githubReferences,
            changes = s.changes,
            changesets = s.changesets,
            mcpServers = s.mcpServers,
            isOversizedWithoutHistory = s.isOversizedWithoutHistory,
            lastServerSeq = if (seqTrusted) resumeSeqBelowDropped(s.chatUri ?: currentChatUri, seenSeq) else 0L
        )
        val snapshot = synchronized(sessionSnapshotCacheLock) {
            // Filtered under the lock: a rollback that already went through the cache has recorded its ids.
            val snapshot = built.withoutRolledBack()
            sessionSnapshotCache[uri] = snapshot
            enforceSnapshotCacheByteBudget(sessionSnapshotCache, MAX_CACHED_SNAPSHOT_TOTAL_BYTES)
            snapshot
        }
        val disk = snapshotDiskCache
        if (disk != null && snapshot.turns.isNotEmpty()) {
            // Taken now so a clear / evict requested right after (logout, dispose) wins even if it runs first.
            val generation = disk.writeGeneration(snapshot.sessionUri)
            backfillScope.launch {
                disk.save(snapshot, generation)
            }
        }
    }

    /**
     * Saves the live chat (turns and seq) before its socket is lost. Saved later, in ERROR, the seq is no longer
     * trusted and the older snapshot is kept: the retry then replayed everything again (device: a 22 MB snapshot
     * replay, its re-authentication timed out, and the next two retries fetched the same 22 MB from the old seq).
     */
    private fun cacheBeforeLosingSocket() {
        runCatching { cacheCurrentSessionSnapshot() }
    }

    /** Keeps [failed]'s turns for display but never replays from its seq again (see the hot-replay failure path). */
    internal fun dropCachedReplaySeq(failed: CachedSessionSnapshot) {
        if (failed.lastServerSeq <= 0L) return
        val cleared = synchronized(sessionSnapshotCacheLock) {
            val cur = sessionSnapshotCache[failed.sessionUri] ?: failed
            if (cur.lastServerSeq != failed.lastServerSeq) return@synchronized null
            cur.copy(lastServerSeq = 0L).also { sessionSnapshotCache[failed.sessionUri] = it }
        } ?: return
        onDiagEvent?.invoke("AhpPerf", "dropped replay seq ${failed.lastServerSeq} of ${failed.sessionUri}")
        val disk = snapshotDiskCache ?: return
        if (cleared.turns.isEmpty()) return
        val generation = disk.writeGeneration(cleared.sessionUri)
        backfillScope.launch { disk.save(cleared, generation) }
    }

    /**
     * Rolls back an optimistic change in chat [chatUri]: on screen while it is shown, and in its cached snapshot.
     * Applied on screen only, a refusal or failed delivery arriving just after the user left the chat (or while the
     * switch had cached it but not yet replaced the screen) stayed in the cache, and the chat came back with a
     * running turn of a message the host never ran (fuzz).
     */
    internal fun rollBackInChat(
        chatUri: String,
        turns: (List<ChatTurn>) -> List<ChatTurn>,
        pending: (List<PendingChatMessage>) -> List<PendingChatMessage> = { it },
        onScreen: (LiveSessionState) -> LiveSessionState = { it }
    ) {
        _state.update { s ->
            if (s.chatUri != chatUri) s else {
                val nextTurns = turns(s.turns)
                val nextPending = pending(s.pendingMessages)
                noteRolledBack(s.turns, nextTurns, s.pendingMessages, nextPending)
                onScreen(s.copy(turns = nextTurns, pendingMessages = nextPending))
            }
        }
        val updated = synchronized(sessionSnapshotCacheLock) {
            val (uri, cur) = sessionSnapshotCache.entries.firstOrNull { it.value.chatUri == chatUri }?.toPair() ?: return
            // Never adds a turn there (markTurnRunning would): the cache's turns must stay what its seq says.
            val known = cur.turns.mapTo(HashSet()) { it.id }
            val nextTurns = turns(cur.turns).filter { it.id in known }
            val nextPending = pending(cur.pendingMessages)
            noteRolledBack(cur.turns, nextTurns, cur.pendingMessages, nextPending)
            val next = cur.copy(turns = nextTurns, pendingMessages = nextPending)
            if (next.turns == cur.turns && next.pendingMessages == cur.pendingMessages) return
            sessionSnapshotCache[uri] = next
            next
        }
        val disk = snapshotDiskCache ?: return
        if (updated.turns.isEmpty()) return
        val generation = disk.writeGeneration(updated.sessionUri)
        backfillScope.launch { disk.save(updated, generation) }
    }

    /**
     * Ids of optimistic turns / queued messages rolled back after the host refused or never got them. A snapshot of
     * the chat taken just before the rollback (leaving or re-opening it as the refusal came in) still held them, and
     * a replay on top never removes them (refusals are not in the host's log): fuzzed, a refused send came back as a
     * turn for good. Cached and restored turns drop these ids; the host accepting one later takes it off the list.
     */
    internal val rolledBackOptimisticIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun noteRolledBack(
        turns: List<ChatTurn>,
        nextTurns: List<ChatTurn>,
        pending: List<PendingChatMessage>,
        nextPending: List<PendingChatMessage>
    ) {
        if (nextTurns.size >= turns.size && nextPending.size >= pending.size) return
        val keptTurns = nextTurns.mapTo(HashSet()) { it.id }
        val keptPending = nextPending.mapTo(HashSet()) { it.id }
        turns.forEach { if (it.id !in keptTurns) rolledBackOptimisticIds += it.id }
        pending.forEach { if (it.id !in keptPending) rolledBackOptimisticIds += it.id }
        if (rolledBackOptimisticIds.size > 256) rolledBackOptimisticIds.clear()
    }

    internal fun CachedSessionSnapshot.withoutRolledBack(): CachedSessionSnapshot {
        if (rolledBackOptimisticIds.isEmpty()) return this
        val t = turns.filterNot { it.id in rolledBackOptimisticIds }
        val p = pendingMessages.filterNot { it.id in rolledBackOptimisticIds }
        return if (t.size == turns.size && p.size == pendingMessages.size) this else copy(turns = t, pendingMessages = p)
    }

    internal fun getCachedSessionSnapshot(sessionUri: String?): CachedSessionSnapshot? {
        if (sessionUri.isNullOrBlank()) return null
        return synchronized(sessionSnapshotCacheLock) {
            sessionSnapshotCache[sessionUri]
        }
    }

    /** Like [loadCachedSessionSnapshot] but never adds a disk snapshot to the memory cache (a quick look only). */
    internal suspend fun peekCachedSessionSnapshot(sessionUri: String?): CachedSessionSnapshot? {
        if (sessionUri.isNullOrBlank()) return null
        getCachedSessionSnapshot(sessionUri)?.let { return it }
        val disk = snapshotDiskCache ?: return null
        return kotlinx.coroutines.withContext(Dispatchers.IO) { disk.load(sessionUri) }
    }

    internal suspend fun loadCachedSessionSnapshot(sessionUri: String?): CachedSessionSnapshot? {
        if (sessionUri.isNullOrBlank()) return null
        getCachedSessionSnapshot(sessionUri)?.let { return it }
        val disk = snapshotDiskCache ?: return null
        // A forget / clear while the file was being decrypted must not put the snapshot back (memory, then disk).
        val genAtStart = snapshotCacheGeneration.get()
        val loaded = kotlinx.coroutines.withContext(Dispatchers.IO) {
            disk.load(sessionUri)
        }?.let { s ->
            // Cached before its host restarted: the seq counts in the old process's numbering (invalidateHostSeqs).
            val resetAt = hostSeqResetAtMs[s.envId]
            if (resetAt != null && s.lastServerSeq > 0L && s.cachedAtMs < resetAt) s.copy(lastServerSeq = 0L) else s
        } ?: return null
        synchronized(sessionSnapshotCacheLock) {
            if (snapshotCacheGeneration.get() != genAtStart) return null
            sessionSnapshotCache[sessionUri] = loaded
            enforceSnapshotCacheByteBudget(sessionSnapshotCache, MAX_CACHED_SNAPSHOT_TOTAL_BYTES)
        }
        return loaded
    }

    /**
     * Loads the encrypted disk snapshot (if any) and restores its turns into [_state] immediately,
     * before any network I/O (such as `listEnvironments`), eliminating the cold-start blank-frame flash.
     */
    internal suspend fun restoreCachedSnapshotIfPresent(sessionUri: String?): Boolean {
        val cached = loadCachedSessionSnapshot(sessionUri) ?: return false
        if (cached.turns.isEmpty()) return false
        _state.update { prev ->
            if (prev.sessionUri != null && prev.sessionUri != sessionUri) return@update prev
            if (prev.turns.isNotEmpty() && prev.sessionUri == sessionUri) return@update prev
            prev.withRestoredSnapshot(
                cached = cached,
                phase = prev.phase,
                environmentName = prev.environmentName.ifBlank { cached.environmentName },
                connectionProgress = prev.connectionProgress
            )
        }
        return true
    }

    fun evictSessionSnapshot(sessionUri: String?) {
        if (sessionUri.isNullOrBlank()) return
        synchronized(sessionSnapshotCacheLock) {
            snapshotCacheGeneration.incrementAndGet()
            sessionSnapshotCache.remove(sessionUri)
        }
        val disk = snapshotDiskCache
        if (disk != null) {
            backfillScope.launch {
                disk.evict(sessionUri)
            }
        }
    }

    /**
     * Forgets everything kept for [sessionUri] (memory and disk snapshot, the transcript on screen, the cloud
     * history download) so the next attach rebuilds it from the host and cloud.
     */
    suspend fun forgetSessionTranscript(sessionUri: String) {
        cancelCloudHistoryDownload()
        evictSessionSnapshot(sessionUri)
        // evictSessionSnapshot deletes the disk copy in the background; the re-open restores from disk first,
        // so wait for the deletion or the old transcript comes back.
        snapshotDiskCache?.let { disk ->
            kotlinx.coroutines.withContext(Dispatchers.IO) { disk.evict(sessionUri) }
        }
        _state.value.takeIf { it.sessionUri == sessionUri }?.chatUri?.let { chat ->
            cloudHistoryDiskCache?.let { kotlinx.coroutines.withContext(Dispatchers.IO) { it.evict(cloudHistoryCacheKey(chat)) } }
        }
        backfilledHistoryChatUri = null
        _state.value.takeIf { it.sessionUri == sessionUri }?.chatUri?.let { historySettledChatUris -= it }
        // Kept turns would survive the re-attach (same session) and be merged back into the reloaded history.
        _state.update { s -> if (s.sessionUri != sessionUri) s else s.copy(turns = emptyList(), turnsNextCursor = null) }
    }

    fun clearSessionSnapshotCache(clearDisk: Boolean = true) {
        synchronized(sessionSnapshotCacheLock) {
            snapshotCacheGeneration.incrementAndGet()
            sessionSnapshotCache.clear()
        }
        if (clearDisk) {
            val disk = snapshotDiskCache
            if (disk != null) {
                backfillScope.launch {
                    disk.clearAll()
                }
            }
            cloudHistoryDiskCache?.let { history -> backfillScope.launch { history.clearAll() } }
        }
    }

    /** [keepQueuedSends] = false detaches at once even while a send may wait in the host queue (dispose, logout). */
    fun unsubscribeCurrent(keepQueuedSends: Boolean = true, keepHistoryBackfill: Boolean = false) {
        val kept = keepQueuedSends && lingerIfSendQueued()
        discardReplayGate()
        cacheCurrentSessionSnapshot()
        if (!keepHistoryBackfill) cancelHistoryBackfill()
        lastSubscription = null
        closeChangeset()
        if (!kept) {
            // An older keep of this chat is settled by this detach.
            currentChatUri?.let { lingering.remove(it) }
            currentChatUri?.let { uri ->
                runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
            }
            currentSessionUri?.let { uri ->
                runCatching { withdrawActiveClient(uri) }
                runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
            }
        }
        currentChatUri = null
        currentSessionUri = null
    }

    /**
     * The subscribed chat, for an action the user takes on what the screen shows; null while the screen shows another
     * chat. An attach shows the target's cached snapshot (its pending approvals, questions and queued messages) at
     * once, while this uri stays the previous chat's until the subscription is made: an approval sent then went to
     * the previous chat (a no-op there), and its optimistic update showed the tool running while the host waited.
     */
    internal fun chatUriForUserAction(): String? {
        val chatUri = currentChatUri ?: return null
        val shown = _state.value.chatUri
        return chatUri.takeIf { shown == null || shown == it }
    }

    /** Our pending messages or our latest send in the current chat may still wait in the host queue. */
    private fun currentChatMayHoldQueuedSend(): Boolean {
        val chatUri = currentChatUri ?: return false
        val s = _state.value
        if (s.chatUri == chatUri && s.pendingMessages.any { !it.handedOff }) return true
        val send = lastSend?.takeIf { it.chatUri == chatUri && !it.started } ?: return false
        if (System.currentTimeMillis() - send.atMs >= LINGER_MAX_MS) return false
        // Started and finished, e.g. seen only in a snapshot after a reconnect.
        return s.chatUri != chatUri || s.turns.none { it.id == send.id && !it.isActive }
    }

    /**
     * A send of ours may still wait in a host queue (a kept chat, or the current one): closing the sockets now
     * (screen-off sleep) would make the host drop it, like leaving the chat did.
     */
    fun holdsQueuedSend(): Boolean = lingering.isNotEmpty() || currentChatMayHoldQueuedSend()

    /** Keeps the current chat attached (see [Lingering]) when our latest send there may still be queued. */
    private fun lingerIfSendQueued(): Boolean {
        val chatUri = currentChatUri ?: return false
        val sessionUri = currentSessionUri ?: return false
        val ws = webSocket ?: return false
        val group = toHostGroup ?: return false
        if (!currentChatMayHoldQueuedSend()) return false
        val s = _state.value
        val waiting = ConcurrentHashMap.newKeySet<String>()
        if (s.chatUri == chatUri) s.pendingMessages.filterNot { it.handedOff }.mapTo(waiting) { it.id }
        lastSend?.takeIf { it.chatUri == chatUri && !it.started }?.let { waiting += it.id }
        val entry = Lingering(sessionUri, chatUri, ws, group, currentClientId, waiting)
        lingering[chatUri] = entry
        lingerTimer.schedule(object : java.util.TimerTask() {
            override fun run() = releaseLingering(entry, "timeout")
        }, LINGER_MAX_MS)
        onDiagEvent?.invoke("AhpPerf", "keeping $sessionUri attached until its queued send starts")
        return true
    }

    /**
     * Follows actions of the current chat (marks [lastSend] started) and of kept chats (releases them once the
     * host started, dropped or failed the queued message).
     */
    internal fun observeChatAction(channel: String, action: JsonObject) {
        val type = action["type"]?.jsonPrimitive?.contentOrNull ?: return
        if (type == "chat/turnStarted") {
            val send = lastSend
            if (send != null && send.chatUri == channel && listOf("turnId", "queuedMessageId", "steeringMessageId")
                    .any { action[it]?.jsonPrimitive?.contentOrNull == send.id }
            ) {
                send.started = true
            }
        }
        if (lingering.isEmpty() || channel == currentChatUri) return
        val entry = lingering[channel] ?: return
        if (type !in LINGER_RELEASE_ACTIONS) return
        val ids = when (type) {
            "chat/turnStarted" -> listOf("turnId", "queuedMessageId", "steeringMessageId")
            "chat/pendingMessageRemoved" -> listOf("id")
            else -> null
        }?.mapNotNull { action[it]?.jsonPrimitive?.contentOrNull }
        if (ids == null || lingerWaitOver(entry, ids::contains)) releaseLingering(entry, type)
    }

    /**
     * Takes the messages [matches] picks out of [entry]'s waiting ones; true when none is left to wait for. With two
     * queued, the first one starting released the chat and the host dropped the second ("sponsor no longer available").
     */
    private fun lingerWaitOver(entry: Lingering, matches: (String) -> Boolean): Boolean {
        if (entry.waitingIds.isEmpty()) return true
        entry.waitingIds.removeAll { matches(it) }
        return entry.waitingIds.isEmpty()
    }

    /** Parked sockets are not parsed; a kept chat on one is released when a frame names it with such an action. */
    private fun observeParkedFrame(ws: WebSocket, raw: String) {
        if (lingering.isEmpty()) return
        for (entry in lingering.values) {
            if (entry.ws !== ws || !raw.contains(entry.chatUri)) continue
            // The relay may carry the RPC as a JSON string (escaped quotes): match the bare names.
            val type = LINGER_RELEASE_ACTIONS.firstOrNull { raw.contains(it) } ?: continue
            val idAction = type == "chat/turnStarted" || type == "chat/pendingMessageRemoved"
            if (!idAction || lingerWaitOver(entry) { raw.contains(it) }) releaseLingering(entry, "$type (parked)")
        }
    }

    /**
     * Queues [text] into the running turn of kept chat [sessionUri] through the socket it is kept on: the host refused
     * it as a new turn just as the user switched away (device: the message went back to the composer and had to be
     * resent by hand). The kept chat stays until the host starts or drops it. False when no socket keeps that chat.
     */
    fun queueIntoKeptChat(
        sessionUri: String,
        text: String,
        steering: Boolean,
        attachments: List<PendingImageAttachment>
    ): Boolean {
        val entry = lingering.values.firstOrNull { it.sessionUri == sessionUri } ?: return false
        if (entry.chatUri == currentChatUri || !(entry.ws === webSocket || isParkedSocket(entry.ws))) return false
        val trimmed = text.trim().ifEmpty { if (attachments.isNotEmpty()) "请查看附带的图片" else return false }
        val messageId = UUID.randomUUID().toString()
        val rpc = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "dispatchAction")
            putJsonObject("params") {
                put("channel", entry.chatUri)
                put("clientSeq", nextTrackedClientSeq())
                putJsonObject("action") {
                    put("type", "chat/pendingMessageSet")
                    put("id", messageId)
                    put("kind", if (steering) "steering" else "queued")
                    putJsonObject("message") {
                        put("text", trimmed)
                        putJsonObject("origin") { put("kind", "user") }
                        if (attachments.isNotEmpty()) {
                            put("attachments", buildJsonArray {
                                attachments.forEach { img ->
                                    add(buildJsonObject {
                                        put("type", "embeddedResource")
                                        put("label", img.label)
                                        put("displayKind", "image")
                                        put("data", img.base64Data)
                                        put("contentType", img.contentType)
                                    })
                                }
                            })
                        }
                        if (steering) putJsonObject("_meta") { put("copilot.mobile.sendType", "steering") }
                    }
                }
            }
        }
        val sent = runCatching { sendRpcEnvelopes(entry.ws, entry.toHostGroup, rpc, trackAcks = false) }.isSuccess
        if (sent) entry.waitingIds += messageId
        return sent
    }

    private fun releaseLingering(entry: Lingering, reason: String) {
        if (!lingering.remove(entry.chatUri, entry)) return
        // Reopened meanwhile: it is the live subscription again.
        if (currentChatUri == entry.chatUri) return
        if (entry.ws === webSocket || isParkedSocket(entry.ws)) {
            fun notify(method: String, params: JsonObject) {
                val rpc = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", method)
                    put("params", params)
                }
                runCatching { sendRpcEnvelopes(entry.ws, entry.toHostGroup, rpc, trackAcks = false) }
            }
            notify("unsubscribe", buildJsonObject { put("channel", entry.chatUri) })
            entry.clientId?.takeIf { it.isNotBlank() }?.let { cid ->
                notify("dispatchAction", buildJsonObject {
                    put("channel", entry.sessionUri)
                    put("clientSeq", nextTrackedClientSeq())
                    putJsonObject("action") {
                        put("type", "session/activeClientRemoved")
                        put("clientId", cid)
                    }
                })
            }
            notify("unsubscribe", buildJsonObject { put("channel", entry.sessionUri) })
        }
        onDiagEvent?.invoke("AhpPerf", "released kept session ${entry.sessionUri}: $reason")
    }

    /** [clearDiskCache] = false keeps the encrypted snapshots for the next app start (only logout wipes them). */
    fun disconnect(clearDiskCache: Boolean = true) {
        closeAllParkedConnections("disconnect")
        unsubscribeCurrent(keepQueuedSends = false)
        lingering.clear()
        cancelCloudHistoryDownload()
        clearSessionSnapshotCache(clearDisk = clearDiskCache)
        closeSocketInternal()
        lastReconnectEnvId = null
        lastReconnectClientId = null
        reconnectTickets.clear()
        hostProfiles.clear()
        lastAuthToken = null
        lastAuthEnv = null
        awpsConnectionId = null
        awpsReconnectionToken = null
        lastWsBaseUrl = null
        lastWsSubprotocol = null
        lastToHostGroup = null
        lastSeenServerSeq.set(0L)
        _state.value = LiveSessionState()
    }

    /**
     * Suspends the active WebSocket cleanly while the device screen is off so remote streaming
     * deltas and keepalive timers do not continuously wake the Wi-Fi radio (`WIFI_WAKE_SUMMARY`).
     * Preserves rendered turns and AHP reconnect metadata (`lastReconnectClientId` + `lastSeenServerSeq`)
     * for fast delta replay when the user returns to the app.
     */
    fun suspendForScreenOff() {
        cacheCurrentSessionSnapshot()
        // Closing every socket made the first open of each host after unlocking a full handshake (device: 16 of 104
        // attaches, 6 s median, up to 23 s, against ~2 s on a reused socket). Park the current host's socket and keep
        // the most recently used ones: parked sockets carry no chat stream, only their keep-alive, which does not
        // run while the CPU sleeps (device: kept sockets were reused 7-14 min later in ~2.5 s). The parking time
        // limit still closes them.
        // The chat stays on screen: its cloud history download (a one-shot REST transfer) keeps going.
        // The same chat (and its open terminal) stays on screen: keep the sheets' channels for the resume.
        if (webSocket != null && connectedEnvId != null) parkCurrentSocket(keepHistoryBackfill = true, releaseExtraChannels = false)
        // A copy (toArray): Kotlin's toList reads size first and then next(), which threw NoSuchElementException when
        // a parked socket closed meanwhile (fuzz: screen off while another thread ended a parked connection).
        ArrayList(parkedPool.values).sortedByDescending { it.parkedAtMs }.drop(SCREEN_OFF_PARKED_KEEP)
            .forEach { closeParked(it, "screen off") }
        stopAhpKeepAliveTimer()
        // The cloud history download is a one-shot REST request, not part of the live stream: cancelling it here
        // threw away a long chat's 10+ MB transfer at every screen lock and left the chat without its history.
        val ws = webSocket
        // Dropping the socket without a close frame keeps its AWPS reliable session: unlocking within the next
        // minute resumes it (device: ~2.2 s) instead of reconnecting (~4.5 s). A close frame ends that session.
        val keepAwpsSession = ws != null && !awpsConnectionId.isNullOrBlank() && !awpsReconnectionToken.isNullOrBlank()
        webSocket = null
        connectedEnvId = null
        currentClientId = null
        toHostGroup = null
        if (!keepAwpsSession) {
            awpsConnectionId = null
            awpsReconnectionToken = null
            // Acknowledged chunks are not redelivered after a resume, so the partial message is kept for one.
            reassembler.clear()
        }
        dispatchedSeqs.clear()
        clearConfigRollbacks()
        failAllPending(IllegalStateException("息屏休眠暂停实时通道"))
        if (keepAwpsSession) {
            awpsSessionLostAtMs = System.currentTimeMillis()
            runCatching { ws?.cancel() }
        } else {
            runCatching { ws?.close(1000, "screen off sleep") }
        }
        _state.update { s ->
            if (s.phase == ConnectionPhase.CONNECTED || s.phase == ConnectionPhase.CONNECTING) {
                s.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    connectionProgress = ConnectionProgress(),
                    errorMessage = null
                )
            } else s
        }
    }

    /**
     * Sends an AWPS keepalive ping and awaits any inbound frame (e.g., `pong`) within [timeoutMs].
     * Detects both EPIPE (`Broken pipe`) and silent NAT/mobile-carrier zombie half-open sockets.
     */
    suspend fun verifyConnectionAlive(timeoutMs: Long = 3_000L): Boolean {
        val ws = webSocket ?: return false
        val before = lastInboundFrameAtMs
        val sent = runCatching { ws.send("""{"type":"ping"}""") }.getOrDefault(false)
        if (!sent) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (webSocket !== ws) return false
            if (lastInboundFrameAtMs > before) return true
            kotlinx.coroutines.delay(150L)
        }
        return false
    }

    /**
     * Liveness ping that only fails when nothing at all arrives for [quietTimeoutMs]: after a resume the service
     * first redelivers its backlog, which can delay the pong far beyond 4 s on a healthy connection.
     */
    internal suspend fun pingWhileReceiving(quietTimeoutMs: Long = 4_000L, maxMs: Long = 30_000L) {
        kotlinx.coroutines.coroutineScope {
            val started = System.currentTimeMillis()
            val ping = async {
                rpcCall("ping", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = maxMs)
            }
            while (ping.isActive) {
                kotlinx.coroutines.delay(250L)
                if (!ping.isActive) break
                val lastActivity = maxOf(started, lastInboundFrameAtMs)
                if (System.currentTimeMillis() - lastActivity > quietTimeoutMs) {
                    ping.cancel()
                    throw IllegalStateException("ping timed out (no traffic for ${quietTimeoutMs / 1000}s)")
                }
            }
            ping.await()
        }
    }

    /**
     * Held while a frame is handled and while the socket is closed. A frame acked and then dropped half-way because
     * the socket closed meanwhile (current chat cleared) was never redelivered: fuzzed, the echo of an accepted
     * steering message lost for good, and the send rolled back as unconfirmed.
     */
    private val frameLock = Any()

    internal fun closeSocketInternal(preserveAwpsResume: Boolean = false): Unit = synchronized(frameLock) {
        closeSocketLocked(preserveAwpsResume)
    }

    private fun closeSocketLocked(preserveAwpsResume: Boolean) {
        val ws = webSocket
        if (ws != null) connectedEnvId?.let { hostAliveAtMs[it] = System.currentTimeMillis() }
        if (ws != null && authLostSocket === ws) authLostSocket = null
        // The socket goes first: a frame arriving while the gate is discarded is then dropped (onMessage checks it)
        // instead of reaching the reducers ungated (a prewarm probe reduces its replay right after closing).
        webSocket = null
        discardReplayGate()
        stopAhpKeepAliveTimer()
        closeAuthGap(deliver = false)
        connectedEnvId = null
        currentClientId = null
        toHostGroup = null
        currentSessionUri = null
        currentChatUri = null
        currentChangesetUri = null
        sessionChangesetDescriptors = emptyList()
        chatChangesetDescriptors = emptyList()
        isPassiveConnection = false
        if (!preserveAwpsResume) {
            awpsConnectionId = null
            awpsReconnectionToken = null
        } else if (ws != null && awpsSessionLostAtMs == 0L) {
            // The kept AWPS session expires like after a network drop (e.g. a socket found dead on a send timeout).
            awpsSessionLostAtMs = System.currentTimeMillis()
        }
        dispatchedSeqs.clear()
        clearConfigRollbacks()
        // Chunks already acknowledged are not redelivered after a reliable resume; dropping them here made the
        // rest of a chunked message impossible to reassemble.
        if (!preserveAwpsResume) reassembler.clear()
        failAllPending(IllegalStateException("连接已重置"))
        if (preserveAwpsResume) {
            // Cancel local socket without sending WebSocket close(1000), which would instruct
            // Azure Web PubSub to terminate the reliable session and invalidate reconnectionToken.
            runCatching { ws?.cancel() }
        } else {
            runCatching { ws?.close(1000, "client reset") }
        }
    }

    /**
     * Authenticated socket of a recently used host. Switching hosts used to close it, so switching back cost
     * connect + WebSocket + HPKE again (device logs: ~2.4 s); it is now parked with its own keepalive and restored
     * when that host is opened again. Replaying 4 h of device logs (a hub host plus several others visited in
     * turn), 2 sockets parked for up to 30 min avoided nearly as many reconnects as an unbounded pool. Like the
     * main socket they are closed on screen-off sleep and disconnect.
     */
    internal class ParkedConnection(
        val ws: WebSocket,
        val env: EnvironmentInfo,
        val clientId: String?,
        val toHostGroup: String,
        val isPassive: Boolean,
        val reconnectClientId: String?,
        val authChallenge: String?,
        val awpsConnectionId: String?,
        val awpsReconnectionToken: String?,
        val wsBaseUrl: String?,
        val wsSubprotocol: String?,
        val keepAliveTimeoutMs: Long,
        val lastSeenServerSeq: Long,
        val availableModels: List<io.github.rinceyuan.pilot.data.ModelOption>,
        val defaultDirectory: String,
        val parkedAtMs: Long,
        val pingTimer: java.util.Timer,
        /** Highest AWPS sequence id acknowledged on this socket (continues counting while parked). */
        val lastSequenceId: java.util.concurrent.atomic.AtomicLong,
        /** When this socket last received a frame; the parked keepalive is a request, so a live one hears back. */
        val lastInboundAtMs: java.util.concurrent.atomic.AtomicLong
    )

    /** Parked sockets by host id; at most [maxParkedConnections]. */
    internal val parkedPool = ConcurrentHashMap<String, ParkedConnection>()

    /** Hosts of pinned sessions: when the pool is full, other hosts' parked sockets are evicted first. */
    @Volatile
    var preferredParkHostIds: Set<String> = emptySet()

    @Volatile
    internal var maxParkedConnections: Int = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_LIMIT
    @Volatile
    internal var parkedConnectionMaxMs: Long =
        io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_MINUTES * 60_000L

    /** Applies the user's parking settings; lowering the limit closes the oldest parked sockets at once. */
    fun configureParking(maxConnections: Int, maxMinutes: Int) {
        maxParkedConnections = maxConnections.coerceAtLeast(0)
        parkedConnectionMaxMs = maxMinutes.coerceAtLeast(1) * 60_000L
        while (parkedPool.size > maxParkedConnections) {
            val oldest = parkedPool.values.minByOrNull { it.parkedAtMs } ?: break
            closeParked(oldest, "limit")
        }
    }

    internal fun isParkedSocket(ws: WebSocket): Boolean = parkedPool.values.any { it.ws === ws }

    internal fun hasParkedConnection(envId: String): Boolean = parkedPool.containsKey(envId)

    /** Drops what is remembered about a host removed from the account. */
    fun forgetHost(envId: String) {
        reconnectTickets.remove(envId)
        hostProfiles.remove(envId)
        parkedPool[envId]?.let { closeParked(it, "host removed") }
        _state.update { it.copy(hostActiveSessionUris = it.hostActiveSessionUris - envId) }
    }

    /**
     * Detaches the current authenticated socket into [parkedPool] instead of closing it. [releaseExtraChannels]:
     * the open terminal / automations belong to this host and go when another host takes over.
     */
    internal fun parkCurrentSocket(keepHistoryBackfill: Boolean = false, releaseExtraChannels: Boolean = true): Boolean {
        val ws = webSocket ?: return false
        val envId = connectedEnvId ?: return false
        val group = toHostGroup ?: return false
        val env = lastAuthEnv?.takeIf { it.id == envId } ?: return false
        if (authGap.value || maxParkedConnections <= 0 || ws === authLostSocket) return false
        if (currentSessionUri != null) unsubscribeCurrent(keepHistoryBackfill = keepHistoryBackfill)
        if (releaseExtraChannels) releaseExtraChannelsForPark()
        parkedPool[envId]?.let { closeParked(it, "replaced") }
        discardReplayGate()
        stopAhpKeepAliveTimer()
        val intervalMs = (lastKeepAliveTimeoutMs / 3L).coerceIn(15_000L, AHP_KEEPALIVE_MAX_INTERVAL_MS)
        val timer = java.util.Timer("ahp-parked-keepalive", true)
        val s = _state.value
        val conn = ParkedConnection(
            ws = ws,
            env = env,
            clientId = currentClientId,
            toHostGroup = group,
            isPassive = isPassiveConnection,
            reconnectClientId = lastReconnectClientId,
            authChallenge = lastAuthChallenge,
            awpsConnectionId = awpsConnectionId,
            awpsReconnectionToken = awpsReconnectionToken,
            wsBaseUrl = lastWsBaseUrl,
            wsSubprotocol = lastWsSubprotocol,
            keepAliveTimeoutMs = lastKeepAliveTimeoutMs,
            lastSeenServerSeq = lastSeenServerSeq.get(),
            availableModels = s.availableModels,
            defaultDirectory = s.defaultDirectory,
            parkedAtMs = System.currentTimeMillis(),
            pingTimer = timer,
            lastSequenceId = java.util.concurrent.atomic.AtomicLong(lastAwpsSequenceId),
            lastInboundAtMs = java.util.concurrent.atomic.AtomicLong(lastInboundFrameAtMs)
        )
        parkedPool[envId] = conn
        hostProfiles[envId] = HostProfile(s.availableModels, s.defaultDirectory)
        while (parkedPool.size > maxParkedConnections) {
            val others = parkedPool.values.filter { it !== conn }
            val oldest = others.filter { it.env.id !in preferredParkHostIds }.ifEmpty { others }
                .minByOrNull { it.parkedAtMs } ?: break
            closeParked(oldest, "evicted")
        }
        timer.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (parkedPool[envId] !== conn) {
                    cancel()
                    return
                }
                if (System.currentTimeMillis() - conn.parkedAtMs > parkedConnectionMaxMs) {
                    closeParked(conn, "idle")
                    return
                }
                val ping = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", rpcIdGen.getAndIncrement())
                    put("method", "ping")
                    put("params", buildJsonObject { put("channel", "ahp-root://") })
                }
                sendRpcEnvelopes(conn.ws, conn.toHostGroup, ping, trackAcks = false)
            }
        }, intervalMs, intervalMs)

        webSocket = null
        connectedEnvId = null
        currentClientId = null
        toHostGroup = null
        currentSessionUri = null
        currentChatUri = null
        currentChangesetUri = null
        sessionChangesetDescriptors = emptyList()
        chatChangesetDescriptors = emptyList()
        isPassiveConnection = false
        awpsConnectionId = null
        awpsReconnectionToken = null
        dispatchedSeqs.clear()
        clearConfigRollbacks()
        reassembler.clear()
        failAllPending(IllegalStateException("连接已切换到其他宿主机"))
        onDiagEvent?.invoke("AhpPerf", "parked socket env=$envId")
        return true
    }

    /**
     * Makes the parked socket for [envId] current again (parking the current one in its place). Verified with a
     * ping first; a dead or stale parked socket is closed and false is returned so the caller connects afresh.
     */
    internal suspend fun restoreParkedConnection(envId: String): Boolean {
        val p = parkedPool.remove(envId) ?: return false
        runCatching { p.pingTimer.cancel() }
        val idleMs = System.currentTimeMillis() - p.parkedAtMs
        if (idleMs > parkedConnectionMaxMs) {
            runCatching { p.ws.close(1000, "parked socket expired") }
            return false
        }
        if (webSocket != null && !parkCurrentSocket()) closeSocketInternal()
        webSocket = p.ws
        connectedEnvId = p.env.id
        currentClientId = p.clientId
        toHostGroup = p.toHostGroup
        isPassiveConnection = p.isPassive
        lastReconnectEnvId = p.env.id
        lastReconnectClientId = p.reconnectClientId
        lastAuthChallenge = p.authChallenge
        lastAuthEnv = p.env
        awpsConnectionId = p.awpsConnectionId
        awpsReconnectionToken = p.awpsReconnectionToken
        // This socket is live: an earlier socket's loss must not age its resume window.
        awpsSessionLostAtMs = 0L
        lastWsBaseUrl = p.wsBaseUrl
        lastWsSubprotocol = p.wsSubprotocol
        lastToHostGroup = p.toHostGroup
        lastSeenServerSeq.set(p.lastSeenServerSeq)
        lastAwpsSequenceId = p.lastSequenceId.get()
        lastSubscription = null
        val startedAt = System.currentTimeMillis()
        val quietMs = startedAt - p.lastInboundAtMs.get()
        // The host answered within the last keepalive round: use the socket at once (the awaited ping cost ~0.5 s
        // per restore and never failed on device) and verify it alongside the caller's first RPCs instead.
        val heardRecently = quietMs in 0..PARKED_RECENTLY_HEARD_MS
        val alive = heardRecently || try {
            runCatchingActive { pingWhileReceiving() }.isSuccess
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Never leave an unverified socket current without its keepalive.
            closeSocketInternal()
            throw ce
        }
        if (heardRecently) verifyRestoredSocketInBackground(p.ws, envId)
        if (!alive) {
            onDiagEvent?.invoke("AhpPerf", "parked socket env=$envId failed ping after idleMs=$idleMs; reconnecting")
            closeSocketInternal()
            return false
        }
        startAhpKeepAliveTimer(p.keepAliveTimeoutMs)
        _state.update {
            it.copy(
                availableModels = p.availableModels.ifEmpty { it.availableModels },
                defaultDirectory = p.defaultDirectory.ifBlank { it.defaultDirectory },
                localClientId = p.reconnectClientId ?: p.clientId ?: it.localClientId
            )
        }
        onDiagEvent?.invoke(
            "AhpPerf",
            "restored parked socket env=$envId idleMs=$idleMs " +
                if (heardRecently) "quietMs=$quietMs (verified in background)" else "pingMs=${System.currentTimeMillis() - startedAt}"
        )
        // A parked socket only acks frames, so root/activeSessionsChanged was missed.
        refreshHostActiveSessionsInBackground(envId)
        return true
    }

    /**
     * The host's loaded-session list (it decides the hot-replay timeout and the list's running state) is stale after
     * a socket missed root/activeSessionsChanged (parked, or resumed without `initialize`): drop it and re-read.
     */
    internal fun refreshHostActiveSessionsInBackground(envId: String) {
        // Switching back and forth between a few chats restored a parked socket of the same host every few seconds,
        // each followed by its own listSessions (device: 78 of 132, ~0.8 s each). A list this fresh is still good.
        val now = System.currentTimeMillis()
        if (envId in _state.value.hostActiveSessionUris &&
            now - (hostActiveSessionsReadAtMs[envId] ?: 0L) < HOST_ACTIVE_SESSIONS_FRESH_MS
        ) return
        _state.update { it.copy(hostActiveSessionUris = it.hostActiveSessionUris - envId) }
        backfillScope.launch {
            // Sent alongside the catch-up of the chat being opened on this socket, it slowed that catch-up (device:
            // reconnect p50 1.31 s with it, 0.96 s without). The attach does not use the list, so it waits.
            kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                _state.first { it.phase != ConnectionPhase.CONNECTING }
            }
            if (connectedEnvId != envId) return@launch
            val resp = runCatchingActive { listSessionsShared(envId, timeoutMs = 10_000) }.getOrNull() ?: return@launch
            if (connectedEnvId != envId) return@launch
            hostActiveSessionsReadAtMs[envId] = System.currentTimeMillis()
            val uris = AhpParser.parseActiveSessionUris(resp["items"] as? kotlinx.serialization.json.JsonArray)
            _state.update { it.copy(hostActiveSessionUris = it.hostActiveSessionUris + (envId to uris)) }
        }
    }

    /**
     * A restored socket that was not pinged first: a ping is sent with a relay ack requested. Without that ack the
     * socket died since the host last answered, so it is closed and the caller's pending RPCs fail over to a fresh
     * connection. Only the relay is asked: the caller's `reconnect` may make the host wake a dormant session
     * (10-20 s) during which it may answer nothing, and a dead host is left to that request's own timeout.
     */
    private fun verifyRestoredSocketInBackground(ws: WebSocket, envId: String) {
        backfillScope.launch {
            if (!relayAcksPing(ws, RESTORED_SOCKET_ACK_TIMEOUT_MS)) {
                failCurrentSocket(ws, "中继连接已失效", "restored parked socket env=$envId: no relay ack")
            }
        }
    }

    /**
     * Sends a ping on [ws] asking the relay for an ack: true once the relay acknowledged it, i.e. the socket still
     * carries traffic. Says nothing about the host, which may be busy (see [verifyRestoredSocketInBackground]).
     */
    private suspend fun relayAcksPing(ws: WebSocket, timeoutMs: Long): Boolean {
        val group = toHostGroup?.takeIf { webSocket === ws } ?: return false
        val ping = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", rpcIdGen.getAndIncrement())
            put("method", "ping")
            put("params", buildJsonObject { put("channel", "ahp-root://") })
        }
        val acks = sendRpcEnvelopes(ws, group, ping, trackAcks = true) ?: return false
        try {
            return withTimeoutOrNull(timeoutMs) {
                runCatching { acks.map { it.second }.awaitAll() }.isSuccess
            } == true
        } finally {
            acks.forEach { pendingAcks.remove(it.first) }
        }
    }

    /**
     * Whether the live socket survived a default-network change. A socket stays on the network it was opened on, so
     * when Wi-Fi is merely outranked by mobile data (device: a weak Wi-Fi brought up a new mobile network every
     * ~30 s and dropped it again) it keeps working; reconnecting moved it onto the short-lived network instead.
     */
    suspend fun currentSocketStillCarriesTraffic(timeoutMs: Long = NETWORK_SWITCH_PROBE_TIMEOUT_MS): Boolean {
        val ws = webSocket ?: return false
        if (connectedEnvId == null) return false
        return relayAcksPing(ws, timeoutMs)
    }

    /**
     * Treats [ws], if still current, like a lost connection: closed, pending requests failed and the phase set to
     * ERROR so auto-reconnect rebuilds it (an attach still running falls back on its own).
     */
    internal fun failCurrentSocket(ws: WebSocket, reason: String, diag: String) {
        if (webSocket !== ws) return
        onDiagEvent?.invoke("AhpPerf", "$diag; dropping socket")
        cacheBeforeLosingSocket()
        closeSocketInternal()
        _state.update {
            if (it.phase == ConnectionPhase.READ_ONLY_HISTORY) it
            else it.copy(phase = ConnectionPhase.ERROR, connectionProgress = ConnectionProgress(), errorMessage = "连接断开: $reason")
        }
    }

    private fun closeParked(p: ParkedConnection, reason: String) {
        if (!parkedPool.remove(p.env.id, p)) return
        hostAliveAtMs[p.env.id] = System.currentTimeMillis()
        runCatching { p.pingTimer.cancel() }
        runCatching { p.ws.close(1000, "parked socket $reason") }
        onDiagEvent?.invoke("AhpPerf", "closed parked socket env=${p.env.id} reason=$reason")
    }

    fun closeAllParkedConnections(reason: String) {
        ArrayList(parkedPool.values).forEach { closeParked(it, reason) }
    }

    private fun dropParkedConnection(ws: WebSocket, reason: String) {
        val p = parkedPool.values.firstOrNull { it.ws === ws } ?: return
        if (!parkedPool.remove(p.env.id, p)) return
        runCatching { p.pingTimer.cancel() }
        onDiagEvent?.invoke("AhpPerf", "parked socket env=${p.env.id} lost ($reason)")
    }

    /** Parked sockets only acknowledge reliable-protocol sequence ids; their messages are not processed. */
    private fun ackParkedFrame(ws: WebSocket, raw: String) {
        observeParkedFrame(ws, raw)
        val seqId = runCatching {
            json.parseToJsonElement(raw).jsonObject["sequenceId"]?.jsonPrimitive?.longOrNull
        }.getOrNull() ?: return
        // Only sequenced group messages come from the host; relay acks prove nothing about it.
        val conn = parkedPool.values.firstOrNull { it.ws === ws }
        conn?.lastInboundAtMs?.set(System.currentTimeMillis())
        conn?.let { hostAliveAtMs[it.env.id] = System.currentTimeMillis() }
        conn?.lastSequenceId?.accumulateAndGet(seqId) { a, b -> maxOf(a, b) }
        ws.send(buildJsonObject {
            put("type", "sequenceAck")
            put("sequenceId", seqId)
        }.toString())
    }

    internal fun failAllPending(t: Throwable) {
        for ((_, deferred) in pendingRpcs) {
            deferred.completeExceptionally(t)
        }
        pendingRpcs.clear()
        for ((_, ack) in pendingAcks) {
            ack.completeExceptionally(t)
        }
        pendingAcks.clear()
    }

    internal fun clearStaleResumeAuthState(reason: String) {
        lastReconnectEnvId?.let { reconnectTickets.remove(it) }
        lastReconnectClientId = null
        lastReconnectEnvId = null
        awpsConnectionId = null
        awpsReconnectionToken = null
        lastAuthChallenge = null
        onDiagEvent?.invoke("AhpPerf", "cleared stale resume/auth state reason=$reason")
    }

    internal suspend fun tryReAuthenticateOn32007(): Boolean = reAuthMutex.withLock {
        val token = lastAuthToken?.takeIf { it.isNotBlank() } ?: run {
            clearStaleResumeAuthState("32007_no_token")
            return@withLock false
        }
        val env = lastAuthEnv ?: run {
            clearStaleResumeAuthState("32007_no_env")
            return@withLock false
        }
        val hpkeKey = env.findAuthHpkeKey() ?: run {
            clearStaleResumeAuthState("32007_no_hpke_key")
            return@withLock false
        }

        suspend fun submitAuthenticate(challenge: String) {
            val sealedToken = HpkeSealer.sealAuthToken(
                keyId = hpkeKey.keyId,
                publicKeyBase64Url = hpkeKey.publicKey,
                challenge = challenge,
                oauthToken = token
            )
            rpcCallOnce(
                "authenticate",
                buildJsonObject {
                    put("channel", "ahp-root://")
                    put("resource", "https://api.github.com")
                    put("token", sealedToken)
                },
                timeoutMs = 12_000
            )
        }

        // Fast path: re-seal with the cached challenge when still valid.
        val cachedChallenge = lastAuthChallenge?.takeIf { it.isNotBlank() }
        if (cachedChallenge != null) {
            val cachedOk = runCatchingActive {
                submitAuthenticate(cachedChallenge)
                true
            }.getOrDefault(false)
            if (cachedOk) {
                Log.i("AhpClient", "Transparently re-authenticated after RPC -32007 (cached challenge)")
                onDiagEvent?.invoke("AhpPerf", "reauth -32007 ok via cached challenge")
                return@withLock true
            }
        }

        // Fallback: fetch a fresh copilot.authChallenge via initialize and retry authenticate.
        val freshOk = runCatchingActive {
            // Must match the primary handshake shape; initialSubscriptions is omitted because the
            // root channel is already subscribed on this connection.
            val initParams = buildJsonObject {
                put("channel", "ahp-root://")
                put("protocolVersions", buildJsonArray {
                    add(JsonPrimitive("1.1.0"))
                    add(JsonPrimitive("1.0.0"))
                })
                currentClientId?.let { put("clientId", it) }
                putJsonObject("clientInfo") {
                    put("name", "copilot-android")
                    put("version", "1.0.1")
                    put("title", "Copilot Android")
                }
                put("locale", "zh-CN")
            }
            val initResult = rpcCallOnce("initialize", initParams, timeoutMs = 12_000).jsonObject
            updateServerSeq(initResult["serverSeq"]?.jsonPrimitive?.longOrNull)
            val freshChallenge = ((initResult["_meta"] as? JsonObject)
                ?.get("copilot.authChallenge") as? JsonObject)
                ?.get("challenge")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: return@runCatchingActive false
            lastAuthChallenge = freshChallenge
            submitAuthenticate(freshChallenge)
            Log.i("AhpClient", "Transparently re-authenticated after RPC -32007 (fresh initialize challenge)")
            onDiagEvent?.invoke("AhpPerf", "reauth -32007 ok via fresh initialize challenge")
            true
        }.getOrDefault(false)

        if (!freshOk) {
            // Drop stale L1/L2 resume tokens so the next auto-reconnect performs a clean L3 handshake.
            clearStaleResumeAuthState("32007_reauth_failed")
        }
        return@withLock freshOk
    }

    /**
     * @param timeoutMs fails if no response (and, with [maxWhileStreamingMs], no snapshot chunk) arrives in time.
     * @param maxWhileStreamingMs when greater than [timeoutMs], a chunked response that keeps streaming
     *   (gaps between chunks below [timeoutMs]) may take up to this long instead of being aborted mid-transfer.
     */
    internal suspend fun rpcCall(
        method: String,
        params: JsonObject,
        timeoutMs: Long = 20_000,
        maxWhileStreamingMs: Long = 0L
    ): JsonElement {
        return try {
            rpcCallOnce(method, params, timeoutMs, maxWhileStreamingMs)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val isAuthExpired = t.message.orEmpty().contains("-32007") &&
                method != "authenticate" &&
                method != "initialize"
            if (isAuthExpired && tryReAuthenticateOn32007()) {
                rpcCallOnce(method, params, timeoutMs, maxWhileStreamingMs)
            } else {
                throw t
            }
        }
    }

    internal fun sendRpcEnvelopes(
        ws: WebSocket,
        group: String,
        rpcPayload: JsonObject,
        trackAcks: Boolean
    ): List<Pair<Int, CompletableDeferred<Unit>>>? {
        val envelopes = runCatching { ChunkEncoder.encode(rpcPayload) }.getOrElse { err ->
            Log.e("AhpClient", "Failed to encode outbound payload: ${err.message}")
            return null
        }
        if (envelopes.size > 1) {
            Log.d("AhpClient", "Chunking large outbound RPC into ${envelopes.size} AWPS frames")
        }
        val tracked = mutableListOf<Pair<Int, CompletableDeferred<Unit>>>()
        for (env in envelopes) {
            val ackId = ackIdGen.getAndIncrement()
            val deferred = if (trackAcks) {
                CompletableDeferred<Unit>().also { pendingAcks[ackId] = it }
            } else null
            val frame = buildJsonObject {
                put("type", "sendToGroup")
                put("group", group)
                put("ackId", ackId)
                put("dataType", "json")
                put("noEcho", true)
                put("data", env)
            }.toString()
            if (!ws.send(frame)) {
                if (deferred != null) pendingAcks.remove(ackId)
                for ((prevAckId, _) in tracked) pendingAcks.remove(prevAckId)
                return null
            }
            if (deferred != null) {
                tracked.add(ackId to deferred)
            }
        }
        return tracked
    }

    private suspend fun awaitRpcWithChunkProgress(
        deferred: CompletableDeferred<JsonElement>,
        sentAtMs: Long,
        idleTimeoutMs: Long,
        maxWhileStreamingMs: Long
    ): JsonElement? {
        var deadline = sentAtMs + idleTimeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) {
                withTimeoutOrNull(remaining) { deferred.await() }?.let { return it }
            }
            deadline = nextChunkAwareDeadline(
                sentAtMs = sentAtMs,
                lastChunkAtMs = lastChunkAtMs,
                idleTimeoutMs = idleTimeoutMs,
                maxWhileStreamingMs = maxWhileStreamingMs,
                currentDeadline = deadline,
                chunkGapMs = maxOf(idleTimeoutMs, STREAMING_CHUNK_GAP_MS)
            ) ?: return null
        }
    }

    internal suspend fun rpcCallOnce(
        method: String,
        params: JsonObject,
        timeoutMs: Long = 20_000,
        maxWhileStreamingMs: Long = 0L
    ): JsonElement {
        when (method) {
            "reconnect" -> {
                // Notifications still queued from an earlier gap were issued before this reconnect. Released only by
                // its authenticate, they reached the host after it: a re-open's stale unsubscribe undid the channels
                // this reconnect subscribes, and the chat on screen got no live action again (fuzzed). The earlier
                // authenticate's answer delivers them first, still authenticated.
                if (hasGatedNotifies()) awaitAuthGapClosed()
                openAuthGap()
            }
            "authenticate", "initialize", "ping" -> Unit
            else -> awaitAuthGapClosed()
        }
        // An authenticate still on its way when the next reconnect (a quick switch on the same host) opened a new gap
        // answers for the generation before it: closing that gap let queued sends out unauthenticated.
        val authGapGenAtSend = authGapGeneration.get()
        val ws = webSocket ?: run {
            if (method == "reconnect") closeAuthGap(deliver = false)
            throw IllegalStateException("WebSocket 未连接")
        }
        val group = toHostGroup ?: throw IllegalStateException("缺少 to_host 分组")
        val id = rpcIdGen.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pendingRpcs[id] = deferred

        val rpcObj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }

        if (sendRpcEnvelopes(ws, group, rpcObj, trackAcks = false) == null) {
            pendingRpcs.remove(id)
            if (method == "reconnect") closeAuthGap(deliver = false)
            throw IllegalStateException("发送 RPC 请求失败: $method")
        }

        val sentAtMs = System.currentTimeMillis()
        var succeeded = false
        return try {
            val result = awaitRpcWithChunkProgress(deferred, sentAtMs, timeoutMs, maxWhileStreamingMs)
                ?: throw IllegalStateException("宿主机响应超时 ($method, ${timeoutMs / 1000}s)")
            val elapsedMs = System.currentTimeMillis() - sentAtMs
            if (method != "ping") {
                val firstChunkAfter = firstChunkAtMs.takeIf { it >= sentAtMs }?.let { it - sentAtMs } ?: -1L
                val perfMsg = "rpc $method ms=$elapsedMs firstChunkAfter=${firstChunkAfter}ms"
                onDiagEvent?.invoke("AhpPerf", perfMsg)
                if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS) {
                    Log.d("AhpTiming", perfMsg)
                }
            }
            succeeded = true
            result
        } finally {
            pendingRpcs.remove(id)
            // The gap ends once credentials are re-bound; a failed reconnect never opened a new generation.
            // Queued sends go out only once credentials are re-bound. A failed authenticate, or a reconnect that may
            // still have reached the host (local timeout), leaves the generation unauthenticated: callers then
            // close the socket, so the queue is failed rather than delivered.
            if (method == "authenticate") {
                if (succeeded && authLostSocket === ws && authGapGeneration.get() == authGapGenAtSend) {
                    authLostSocket = null
                    authLostAwpsConnectionId = null
                }
                if (authGapGeneration.get() == authGapGenAtSend) closeAuthGap(deliver = succeeded)
            } else if (method == "reconnect") {
                if (!deferred.isCompleted) {
                    authLostSocket = ws
                    authLostAwpsConnectionId = awpsConnectionId
                }
                onReconnectReturned(succeeded)
            }
        }
    }

    internal fun rpcNotify(method: String, params: JsonObject): Boolean {
        if (method != "ping" && webSocket != null &&
            queueIfAuthGap(GatedNotify(send = { sendNotifyNow(method, params) }, fail = {}))
        ) {
            return true
        }
        return sendNotifyNow(method, params)
    }

    private fun sendNotifyNow(method: String, params: JsonObject): Boolean {
        val ws = webSocket ?: return false
        val group = toHostGroup ?: return false
        val rpcObj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }
        return sendRpcEnvelopes(ws, group, rpcObj, trackAcks = false) != null
    }

    internal fun rpcNotifyWithAck(
        method: String,
        params: JsonObject
    ): List<Pair<Int, CompletableDeferred<Unit>>>? {
        if (webSocket != null) {
            // Queued sends report one placeholder ack that settles with the real frames' acks once delivered.
            val placeholder = CompletableDeferred<Unit>()
            val queued = queueIfAuthGap(
                GatedNotify(
                    send = send@{
                        // The sender already gave up on this message (ack timeout rollback): do not deliver it late.
                        if (placeholder.isCompleted) return@send
                        val real = sendNotifyWithAckNow(method, params)
                        if (real == null) {
                            placeholder.completeExceptionally(RelayAckRejectedException("实时连接已中断"))
                        } else {
                            backfillScope.launch {
                                runCatching { real.forEach { it.second.await() } }
                                    .onSuccess { placeholder.complete(Unit) }
                                    .onFailure { placeholder.completeExceptionally(it) }
                            }
                        }
                    },
                    fail = { placeholder.completeExceptionally(RelayAckRejectedException("重连失败，消息未发出")) }
                )
            )
            if (queued) return listOf(-1 to placeholder)
        }
        return sendNotifyWithAckNow(method, params)
    }

    private fun sendNotifyWithAckNow(
        method: String,
        params: JsonObject
    ): List<Pair<Int, CompletableDeferred<Unit>>>? {
        val ws = webSocket ?: return null
        val group = toHostGroup ?: return null
        val rpcObj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }
        return sendRpcEnvelopes(ws, group, rpcObj, trackAcks = true)?.takeIf { it.isNotEmpty() }
    }

    /** An exception escaping OkHttp's onMessage tears the socket down; one unexpected frame must not do that. */
    private fun handleIncomingFrameSafely(ws: WebSocket, raw: String): Unit = synchronized(frameLock) {
        // Closed while this frame waited: left unacked, the relay redelivers it after a resume.
        if (webSocket !== ws) return@synchronized
        receivedFrameChars.addAndGet(raw.length.toLong())
        connectedEnvId?.let { hostAliveAtMs[it] = System.currentTimeMillis() }
        try {
            handleIncomingFrame(ws, raw)
        } catch (e: Exception) {
            android.util.Log.w("AhpSessionClient", "dropping frame that failed to apply: ${e.message}")
            // Class and code location only: the message may quote transcript content. The frame was already acked
            // and its serverSeq recorded, so nothing replays it; a manual refresh reloads the chat state.
            val at = e.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" } ?: "?"
            onDiagEvent?.invoke("AhpPerf", "frame apply failed: ${e.javaClass.simpleName} at $at")
        }
    }

    private fun handleIncomingFrame(ws: WebSocket, raw: String) {
        lastInboundFrameAtMs = System.currentTimeMillis()
        val frame = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return

        // Reliable Web PubSub sequence acknowledgment. After a reliable resume the service redelivers every
        // message whose ack it had not received; processing those again appended streamed text twice.
        val seqId = frame["sequenceId"]?.jsonPrimitive?.longOrNull
        if (seqId != null) {
            val duplicate = seqId <= lastAwpsSequenceId
            if (!duplicate) lastAwpsSequenceId = seqId
            val ack = buildJsonObject {
                put("type", "sequenceAck")
                put("sequenceId", maxOf(seqId, lastAwpsSequenceId))
            }.toString()
            ws.send(ack)
            if (duplicate) return
        }

        when (frame["type"]?.jsonPrimitive?.contentOrNull) {
            "ack" -> {
                val ackId = frame["ackId"]?.jsonPrimitive?.intOrNull
                if (ackId != null) {
                    val deferred = pendingAcks.remove(ackId)
                    if (deferred != null) {
                        val ok = frame["success"]?.jsonPrimitive?.booleanOrNull != false
                        if (ok) {
                            deferred.complete(Unit)
                        } else {
                            val errMsg = (frame["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: "AWPS 分组订阅被拒绝"
                            deferred.completeExceptionally(RelayAckRejectedException(errMsg))
                        }
                    }
                }
            }
            "message" -> {
                val data = frame["data"] as? JsonObject ?: return
                runCatching { handleEnvelope(data) }.onFailure { err ->
                    Log.e("AhpClient", "Unhandled error processing AWPS message frame", err)
                }
            }
            "system" -> {
                val event = frame["event"]?.jsonPrimitive?.contentOrNull
                if (event == "connected") {
                    val connId = frame["connectionId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val reconnTok = frame["reconnectionToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (connId != null && reconnTok != null) {
                        // Sequence ids are per AWPS connection; only a resumed connection keeps counting.
                        if (connId != awpsConnectionId) lastAwpsSequenceId = 0L
                        awpsConnectionId = connId
                        awpsReconnectionToken = reconnTok
                        awpsSessionLostAtMs = 0L
                        Log.d("AhpClient", "Captured AWPS reliable resume token (connectionId=$connId)")
                    }
                }
            }
            "disconnected", "closed", "close" -> {
                val msg = frame["message"]?.jsonPrimitive?.contentOrNull
                    ?: frame["reason"]?.jsonPrimitive?.contentOrNull
                    ?: "宿主机主动断开中继连接"
                handleHostRelayClosed(msg)
            }
            else -> {
                val frameType = frame["type"]?.jsonPrimitive?.contentOrNull
                if (frameType != "pong") {
                    Log.w("AhpClient", "Unhandled AWPS frame type=$frameType keys=${frame.keys}")
                }
            }
        }
    }

    private fun handleHostRelayClosed(reason: String) {
        Log.w("AhpClient", "Host relay closed: $reason")
        stopAhpKeepAliveTimer()
        connectedEnvId = null
        failAllPending(RelayClosedException("宿主机主动断开实时通道: $reason"))
        if (_state.value.phase == ConnectionPhase.CONNECTED) {
            _state.update {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    errorMessage = "宿主机主动断开实时通道: $reason"
                )
            }
        }
    }

    private fun handleEnvelope(envelope: JsonObject) {
        when (val kind = envelope["kind"]?.jsonPrimitive?.contentOrNull) {
            "message" -> {
                (envelope["data"] as? JsonObject)?.let(::handleJsonRpc)
            }
            "batch" -> {
                val list = (envelope["items"] as? JsonArray)
                    ?: (envelope["messages"] as? JsonArray)
                    ?: return
                // Coalesce consecutive live chat actions in the same batch into a single atomic StateFlow update
                val pendingChatBatch = mutableListOf<Pair<JsonObject, JsonObject>>()
                fun flushChatBatch() {
                    if (pendingChatBatch.isEmpty()) return
                    applyChatActionsBatch(pendingChatBatch)
                    pendingChatBatch.clear()
                }
                for (item in list) {
                    val obj = item as? JsonObject ?: continue
                    val rpc = if (obj["kind"]?.jsonPrimitive?.contentOrNull == "message") {
                        obj["data"] as? JsonObject
                    } else if (!obj.containsKey("kind")) {
                        obj
                    } else null

                    val method = rpc?.get("method")?.jsonPrimitive?.contentOrNull
                    val params = rpc?.get("params") as? JsonObject
                    val channel = params?.get("channel")?.jsonPrimitive?.contentOrNull
                    val action = params?.get("action") as? JsonObject
                    val rejectionReason = params?.get("rejectionReason")?.jsonPrimitive?.contentOrNull
                    if ((method == "dispatchAction" || method == "action") &&
                        params != null &&
                        action != null &&
                        rejectionReason.isNullOrBlank() &&
                        channel != null &&
                        channel == currentChatUri &&
                        // While a reconnect replay is pending, live actions must queue behind it (handleActionParams);
                        // applied first, a batched turnComplete was undone by the replayed deltas, leaving the turn
                        // "running" forever.
                        channel !in replayGateChannels
                    ) {
                        AhpParser.releaseAcceptedClientSeq(
                            params = params,
                            localClientId = currentClientId,
                            trackedClientSeqs = dispatchedSeqs
                        )
                        observeChatAction(channel, action)
                        pendingChatBatch.add(params to action)
                    } else {
                        flushChatBatch()
                        if (obj.containsKey("kind")) handleEnvelope(obj)
                        else handleJsonRpc(obj)
                    }
                }
                flushChatBatch()
            }
            "chunk" -> {
                val seq = envelope["seq"]?.jsonPrimitive?.intOrNull
                    ?: envelope["index"]?.jsonPrimitive?.intOrNull
                val total = envelope["total"]?.jsonPrimitive?.intOrNull
                if (seq != null && total != null && total > 1 && _state.value.phase == ConnectionPhase.CONNECTING) {
                    _state.update { s ->
                        s.copy(
                            connectionProgress = s.connectionProgress.updateActiveDetail(
                                "接收数据分片 ${seq + 1}/$total"
                            )
                        )
                    }
                }
                val chunkAtMs = System.currentTimeMillis()
                lastChunkAtMs = chunkAtMs
                if (seq == 0) firstChunkAtMs = chunkAtMs
                val assembled = reassembler.acceptChunk(envelope) as? JsonObject ?: return
                lastAssembledChunkTotal = total ?: 1
                lastAssembledAtMs = System.currentTimeMillis()
                val chunkSpanMs = System.currentTimeMillis() - firstChunkAtMs
                val chunkMsg = "chunked total=$total span=${chunkSpanMs}ms"
                onDiagEvent?.invoke("AhpPerf", chunkMsg)
                if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS) {
                    Log.d("AhpTiming", chunkMsg)
                }
                if (assembled.containsKey("kind")) handleEnvelope(assembled)
                else handleJsonRpc(assembled)
            }
            "host_offline" -> {
                val envId = envelope["environment_id"]?.jsonPrimitive?.contentOrNull
                    ?: connectedEnvId.orEmpty()
                Log.w("AhpClient", "Host went offline: envId=$envId status=${envelope["status"]}")
                if (envId.isNotBlank()) {
                    _hostStatusEvents.tryEmit(HostStatusEvent(envId, isOnline = false))
                }
                handleHostRelayClosed("宿主机已离线")
                closeSocketInternal()
            }
            "host_online" -> {
                val envId = envelope["environment_id"]?.jsonPrimitive?.contentOrNull
                    ?: connectedEnvId.orEmpty()
                Log.i("AhpClient", "Host came online: envId=$envId")
                if (envId.isNotBlank()) {
                    _hostStatusEvents.tryEmit(HostStatusEvent(envId, isOnline = true))
                }
            }
            "closed", "close", "relay_closed", "host_closed", "disconnect", "disconnected" -> {
                val reason = envelope["reason"]?.jsonPrimitive?.contentOrNull
                    ?: envelope["message"]?.jsonPrimitive?.contentOrNull
                    ?: "连接已由宿主机关闭"
                handleHostRelayClosed(reason)
            }
            else -> {
                Log.w("AhpClient", "Unhandled envelope kind=$kind keys=${envelope.keys}")
            }
        }
    }

    private fun handleJsonRpc(msg: JsonObject) {
        val id = msg["id"]?.jsonPrimitive?.intOrNull
        // A request from the host carries a method (and its own id, which may equal one of ours).
        if (id != null && msg["method"] == null) {
            val deferred = pendingRpcs.remove(id) ?: return
            val err = msg["error"] as? JsonObject
            if (err != null) {
                val code = err["code"]?.jsonPrimitive?.intOrNull ?: -1
                val errMsg = err["message"]?.jsonPrimitive?.contentOrNull ?: "RPC Error"
                deferred.completeExceptionally(AhpRpcException(code, errMsg, err["data"]))
            } else {
                deferred.complete(msg["result"] ?: buildJsonObject {})
            }
            return
        }

        val method = msg["method"]?.jsonPrimitive?.contentOrNull ?: return
        if (method == "dispatchAction" || method == "action") {
            val params = msg["params"] as? JsonObject ?: return
            handleActionParams(params)
        }
    }

    /**
     * Hosts send `chat/turnsLoaded` before actions that refer to the loaded (older) turns, so it has to be
     * merged at its position in the batch; merged afterwards, those actions missed their turn (a truncation was
     * ignored, or an empty placeholder turn was created and the real loaded turn then dropped as a duplicate).
     */
    private fun reduceTurnsInOrder(turns: List<ChatTurn>, actions: List<JsonObject>): List<ChatTurn> {
        fun isTurnsLoaded(a: JsonObject) = a["type"]?.jsonPrimitive?.contentOrNull == "chat/turnsLoaded"
        if (actions.none(::isTurnsLoaded)) return AhpParser.reduceActionsBatch(turns, actions)
        var current = turns
        var segment = ArrayList<JsonObject>()
        for (a in actions) {
            if (!isTurnsLoaded(a)) {
                segment += a
                continue
            }
            current = AhpParser.reduceActionsBatch(current, segment)
            segment = ArrayList()
            val loaded = runCatching { AhpParser.parseChatSnapshot(a) }.getOrDefault(emptyList())
            val existingIds = current.mapTo(HashSet()) { it.id }
            val freshOlder = loaded.filter { it.id !in existingIds }
            if (freshOlder.isNotEmpty()) current = freshOlder + current
        }
        return AhpParser.reduceActionsBatch(current, segment)
    }

    /** Turns this phone added optimistically on sending, until the host's start of each is applied. */
    internal val optimisticTurnIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun applyChatActionsBatch(batch: List<Pair<JsonObject, JsonObject>>, fromReplayGate: Boolean = false) {
        if (batch.isEmpty()) return
        val echoed = HashSet<String>()
        val actions = batch.map { (_, a) ->
            val id = if (optimisticTurnIds.isEmpty() || a["type"]?.jsonPrimitive?.contentOrNull != "chat/turnStarted") null
            else a["turnId"]?.jsonPrimitive?.contentOrNull?.takeIf { it in optimisticTurnIds }
            if (id == null) a else {
                echoed += id
                JsonObject(a + (OPTIMISTIC_ECHO_MARK to JsonPrimitive(true)))
            }
        }
        if (awaitingSendIds.isNotEmpty()) {
            noteHostSeenIds(actions.mapNotNull { a ->
                when (a["type"]?.jsonPrimitive?.contentOrNull) {
                    // A turn started from a queued / steering message names it; consumed pending sends never
                    // show up as their own turn or pending entry afterwards.
                    "chat/turnStarted" -> listOfNotNull(
                        a["turnId"]?.jsonPrimitive?.contentOrNull,
                        a["queuedMessageId"]?.jsonPrimitive?.contentOrNull,
                        a["steeringMessageId"]?.jsonPrimitive?.contentOrNull
                    )
                    "chat/pendingMessageSet" -> listOfNotNull(a["id"]?.jsonPrimitive?.contentOrNull)
                    else -> emptyList()
                }
            }.flatten())
        }
        if (retryableSends.isNotEmpty()) actions.forEach(::detectCredentialPinFailure)
        if (unconfirmedInteractions.isNotEmpty()) {
            for (a in actions) {
                interactionKey(a)?.let { unconfirmedInteractions.remove(it) }
                when (a["type"]?.jsonPrimitive?.contentOrNull) {
                    // A tool that completed was evidently approved.
                    "chat/toolCallComplete" -> {
                        val id = ((a["toolCall"] as? JsonObject) ?: a)["toolCallId"]?.jsonPrimitive?.contentOrNull
                            ?: a["toolCallId"]?.jsonPrimitive?.contentOrNull
                        if (id != null) unconfirmedInteractions.remove("confirm:$id")
                    }
                    // An ended turn settled whatever it was waiting for.
                    "chat/turnComplete", "chat/turnCancelled", "chat/turnError", "chat/error" -> {
                        val turnId = a["turnId"]?.jsonPrimitive?.contentOrNull
                        if (turnId != null) unconfirmedInteractions.entries.removeIf { it.value.turnId == turnId }
                    }
                }
            }
        }
        val channel = batch.first().first["channel"]?.jsonPrimitive?.contentOrNull
        // The seq counts an action as seen only once it is in the state, under the lock cacheCurrentSessionSnapshot
        // reads both with: recorded first (or for an action then dropped), a snapshot or reconnect taken in between
        // skipped it for good (fuzzed: one streamed chunk lost on leaving or re-opening the chat mid-reply).
        var applied = false
        synchronized(seqStateLock) {
            // A live action that passed the gate check just before a replay opened it: applied now, it lands on the
            // turns the replay restores and is replayed again (fuzzed: a streamed chunk shown twice when re-opening
            // the chat mid-reply). Held instead, the replay drops it as one it carries.
            if (!fromReplayGate && channel != null && channel in replayGateChannels) {
                val held = synchronized(replayGateLock) {
                    (channel in replayGateChannels).also { gated -> if (gated) batch.forEach { replayGateQueue += it.first } }
                }
                if (held) return
            }
            _state.update { s ->
                // Callers check currentChatUri on the socket thread; a session switch can restore another chat's turns
                // before this update runs, and the action then landed in that chat. The state's own chat decides.
                if (channel != null && s.chatUri != null && s.chatUri != channel) return@update s.also { applied = false }
                applied = true
                var nextTurns = reduceTurnsInOrder(s.turns, if (silentlyEndedTurnIds.isEmpty()) actions else actions.map(::asCompletionIfSilentlyEnded))
                    .stampMissingModel(
                        turnIds = actions.mapNotNullTo(HashSet()) { a ->
                            a["turnId"]?.jsonPrimitive?.contentOrNull?.takeIf {
                                a["type"]?.jsonPrimitive?.contentOrNull in TURN_BOUNDARY_ACTIONS
                            }
                        },
                        modelId = s.selectedModelId,
                        effort = s.selectedReasoningEffort,
                        contextTier = s.selectedContextTier,
                        providerId = s.selectedProviderId
                    )
                var nextStuckTurnId = s.stuckTurnId
                var nextUnrecoverableStuckTurnId = s.unrecoverableStuckTurnId
                var nextPending = s.pendingMessages
                var shouldClearStaleError = false
                var nextActivity = s.activityStatus
                var nextCompaction = s.compaction
                var nextUsage = s.usageInfo
                var nextBgWork = s.backgroundWork
                var nextTitle = s.sessionTitle
                var nextRemoteDraft = s.remoteDraftText
                var nextTurnsNextCursor = s.turnsNextCursor
                var nextLoadingOlderTurns = s.isLoadingOlderTurns
                var nextChangesets = s.changesets
                var nextModelId = s.selectedModelId
                var nextEffort = s.selectedReasoningEffort
                var nextContextTier = s.selectedContextTier
                var nextProviderId = s.selectedProviderId
                var nextAutoTier = s.selectedAutoTier

                for ((params, action) in batch) {
                    val actionType = action["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    nextPending = AhpParser.reducePendingMessages(nextPending, action)
                    if (!isPassiveConnection &&
                        s.phase == ConnectionPhase.CONNECTED &&
                        actionType in STALE_ERROR_CLEARING_ACTIONS
                    ) {
                        shouldClearStaleError = true
                    }
                    when (actionType) {
                        "chat/turnComplete", "chat/turnCancelled", "chat/turnError", "chat/error" -> {
                            val endedId = action["turnId"]?.jsonPrimitive?.contentOrNull
                            if (endedId != null) {
                                hostRefusedActiveTurnIds.remove(endedId)
                                cancelAttemptedTurnIds.remove(endedId)
                                unrecoverableStuckTurnIds.remove(endedId)
                                s.sessionUri?.let { uri -> unrecoverableStuckTurnBySession.remove(uri, endedId) }
                                if (nextStuckTurnId == endedId) nextStuckTurnId = null
                                if (nextUnrecoverableStuckTurnId == endedId) nextUnrecoverableStuckTurnId = null
                            }
                        }
                        "chat/turnStarted" -> {
                            // A brand-new turn started cleanly on this session: any previous zombie turn has settled.
                            val startedId = action["turnId"]?.jsonPrimitive?.contentOrNull
                            if (startedId != null && startedId != nextUnrecoverableStuckTurnId) {
                                val prevZombie = nextUnrecoverableStuckTurnId
                                    ?: s.sessionUri?.let { unrecoverableStuckTurnBySession[it] }
                                if (prevZombie != null && prevZombie != startedId) {
                                    unrecoverableStuckTurnIds.remove(prevZombie)
                                    hostRefusedActiveTurnIds.remove(prevZombie)
                                    cancelAttemptedTurnIds.remove(prevZombie)
                                }
                                s.sessionUri?.let { unrecoverableStuckTurnBySession.remove(it) }
                                nextUnrecoverableStuckTurnId = null
                                if (nextStuckTurnId != startedId) nextStuckTurnId = null
                            }
                            val modelObj = (action["message"] as? JsonObject)?.get("model") as? JsonObject
                            val turnModelId = modelObj?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            if (turnModelId != null && !s.modelSelectionPinnedByUser) {
                                val cfg = modelObj["config"] as? JsonObject
                                nextModelId = turnModelId
                                nextEffort = cfg?.get("reasoningEffort")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                nextContextTier = cfg?.get("contextTier")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                nextProviderId = cfg?.get("providerId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                nextAutoTier = cfg?.get("autoTier")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            }
                        }
                        "chat/turnsLoaded" -> {
                            // The loaded turns themselves were merged in order by reduceTurnsInOrder.
                            nextTurnsNextCursor = action["turnsNextCursor"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                            nextLoadingOlderTurns = false
                        }
                        "chat/changesetsChanged" -> {
                            val chatDescs = AhpParser.parseChangesetDescriptors(action["changesets"] as? JsonArray)
                            chatChangesetDescriptors = chatDescs
                            nextChangesets = AhpParser.mergeChangesetDescriptors(sessionChangesetDescriptors, chatDescs)
                        }
                        "chat/usage" -> {
                            val uObj = (action["usage"] as? JsonObject) ?: (action["usageInfo"] as? JsonObject) ?: action
                            AhpParser.parseUsageInfo(uObj)?.let { nextUsage = it }
                        }
                        "chat/backgroundWorkSet" -> {
                            val workObj = (action["work"] as? JsonObject) ?: action
                            AhpParser.parseBackgroundWorkItem(workObj)?.let { item ->
                                nextBgWork = nextBgWork.filterNot { it.id == item.id } + item
                            }
                        }
                        "chat/backgroundWorkRemoved" -> {
                            val removeId = action["workId"]?.jsonPrimitive?.contentOrNull
                                ?: action["id"]?.jsonPrimitive?.contentOrNull
                                ?: (action["work"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                            if (!removeId.isNullOrBlank()) {
                                nextBgWork = nextBgWork.filterNot { it.id == removeId }
                            }
                        }
                        "chat/activityChanged" -> {
                            val (label, compactingSignal) = AhpParser.parseActivitySignal(action["activity"])
                            nextActivity = label
                            nextCompaction = when (compactingSignal) {
                                true -> nextCompaction.copy(
                                    isCompacting = true,
                                    detail = label.ifBlank { nextCompaction.detail },
                                    summaryNotice = null
                                )
                                false -> if (nextCompaction.isCompacting) {
                                    nextCompaction.copy(
                                        isCompacting = false,
                                        detail = "",
                                        summaryNotice = nextCompaction.summaryNotice ?: "已完成对话压缩"
                                    )
                                } else nextCompaction
                                null -> nextCompaction
                            }
                        }
                        "chat/draftChanged" -> {
                            val originClientId = (params["origin"] as? JsonObject)?.get("clientId")?.jsonPrimitive?.contentOrNull
                            if (originClientId.isNullOrBlank() || originClientId != currentClientId) {
                                val draftText = AhpParser.parseChatDraftText(action)
                                nextRemoteDraft = draftText?.takeIf { it.isNotBlank() }
                            }
                        }
                        "chat/titleChanged" -> {
                            val chatTitle = action["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            if (
                                io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(nextTitle) &&
                                !io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(chatTitle)
                            ) {
                                nextTitle = chatTitle
                            }
                        }
                    }
                }
                s.copy(
                    sessionTitle = nextTitle,
                    turns = nextTurns,
                    turnsNextCursor = nextTurnsNextCursor,
                    isLoadingOlderTurns = nextLoadingOlderTurns,
                    pendingMessages = nextPending,
                    activityStatus = nextActivity,
                    compaction = nextCompaction,
                    usageInfo = nextUsage,
                    backgroundWork = nextBgWork,
                    remoteDraftText = nextRemoteDraft,
                    changesets = nextChangesets,
                    selectedModelId = nextModelId,
                    selectedReasoningEffort = nextEffort,
                    selectedContextTier = nextContextTier,
                    selectedProviderId = nextProviderId,
                    selectedAutoTier = nextAutoTier,
                    stuckTurnId = nextStuckTurnId,
                    unrecoverableStuckTurnId = nextUnrecoverableStuckTurnId,
                    errorMessage = if (shouldClearStaleError) null else s.errorMessage
                )
            }
            batch.forEach { (params, _) ->
                val seq = params["serverSeq"]?.jsonPrimitive?.longOrNull
                if (applied) updateServerSeq(seq) else noteDroppedChatAction(params["channel"]?.jsonPrimitive?.contentOrNull, seq)
            }
            if (applied && echoed.isNotEmpty()) optimisticTurnIds.removeAll(echoed)
        }
    }

    private fun detectCredentialPinFailure(action: JsonObject) {
        val type = action["type"]?.jsonPrimitive?.contentOrNull
        if (type != "chat/turnError" && type != "chat/error") return
        val message = AhpExtrasParser.turnErrorMessage(action)
        val credentialPin = AhpExtrasParser.isCredentialPinFailure(message)
        if (!credentialPin && !AhpExtrasParser.isModelCatalogMiss(message)) return
        val turnId = action["turnId"]?.jsonPrimitive?.contentOrNull ?: _state.value.turns.lastOrNull()?.id ?: return
        val send = retryableSends.remove(turnId) ?: return
        if (System.currentTimeMillis() - send.sentAtMs > 3 * 60_000L) return
        if (credentialPin) {
            Log.w("AhpClient", "turn $turnId rejected: host could not bind this client's credentials; requesting re-auth + resend")
            onCredentialPinFailure?.invoke(send)
        } else {
            Log.w("AhpClient", "turn $turnId rejected: provider/model pair missing from host model catalog; resending")
            onModelCatalogMiss?.invoke(send)
        }
    }

    internal fun handleActionParams(params: JsonObject, bypassReplayGate: Boolean = false) {
        if (!bypassReplayGate && replayGateChannels.isNotEmpty()) {
            val gated = params["channel"]?.jsonPrimitive?.contentOrNull
            if (gated != null && gated in replayGateChannels) {
                synchronized(replayGateLock) {
                    if (gated in replayGateChannels) {
                        replayGateQueue += params
                        return
                    }
                }
            }
        }
        val channel = params["channel"]?.jsonPrimitive?.contentOrNull
        val rejectionReason = params["rejectionReason"]?.jsonPrimitive?.contentOrNull
        // A chat action counts once applied (applyChatActionsBatch); one dropped (another chat, or the socket closing
        // as it came in) must not move the seq past it.
        if (!rejectionReason.isNullOrBlank() || channel == null || !channel.startsWith("ahp-chat:")) {
            updateServerSeq(params["serverSeq"]?.jsonPrimitive?.longOrNull)
        } else if (channel != currentChatUri) {
            noteDroppedChatAction(channel, params["serverSeq"]?.jsonPrimitive?.longOrNull)
        }
        channel ?: return
        val action = params["action"] as? JsonObject ?: return
        if (rejectionReason.isNullOrBlank()) {
            observeChatAction(channel, action)
            if (rolledBackOptimisticIds.isNotEmpty()) {
                listOf("turnId", "id").forEach { k -> action[k]?.jsonPrimitive?.contentOrNull?.let { rolledBackOptimisticIds.remove(it) } }
            }
        }

        if (!rejectionReason.isNullOrBlank()) {
            val refusedSendId = when (action["type"]?.jsonPrimitive?.contentOrNull) {
                "chat/turnStarted" -> action["turnId"]?.jsonPrimitive?.contentOrNull
                "chat/pendingMessageSet" -> action["id"]?.jsonPrimitive?.contentOrNull
                else -> null
            }
            val isOurs = AhpParser.isRejectionFromClient(
                params = params,
                localClientId = currentClientId,
                trackedClientSeqs = dispatchedSeqs
            ) || (refusedSendId != null && refusedSendId in awaitingSendIds)
            // The id of a send still awaited is ours: a refusal arriving after a re-attach cleared dispatchedSeqs was
            // dropped, and the send reported as delivered (fuzz).
            if (!isOurs) return

            val isAuthRequiredRejection =
                rejectionReason.contains("not authorized", ignoreCase = true) ||
                    rejectionReason.contains("authenticate with a valid credential", ignoreCase = true)
            val friendlyReason = when {
                rejectionReason.contains("passive", ignoreCase = true) ->
                    "当前 Token 被企业远程控制策略限制为只读（passive），无法发送回复。请退出后改用电脑浏览器授权，或粘贴电脑端 gh auth token 登录。"
                isAuthRequiredRejection ->
                    "宿主机认证已过期，正在自动重新认证，完成后请重发…"
                else ->
                    "宿主机拒绝了该操作: $rejectionReason"
            }
            val busyTurnId = if (action["type"]?.jsonPrimitive?.contentOrNull == "chat/turnStarted" && channel == currentChatUri) {
                TURN_ALREADY_ACTIVE.find(rejectionReason)?.groupValues?.get(1)
            } else null
            if (busyTurnId != null) {
                hostRefusedActiveTurnIds += busyTurnId
                lastTurnActionBeforeRefusalAtMs = if (lastTurnActionId == busyTurnId) lastTurnActionAtMs else 0L
                // The host just confirmed the turn runs: count that as its latest sign of life.
                lastTurnActionId = busyTurnId
                lastTurnActionAtMs = System.currentTimeMillis()
                val send = action["turnId"]?.jsonPrimitive?.contentOrNull?.let { retryableSends.remove(it) }
                // If this turn already survived a cancel/retry (or this send was already a retry), the host's AHP
                // projector is wedged on a zombie turn: stop all automatic retries / steering and offer handoff.
                if (busyTurnId in unrecoverableStuckTurnIds || busyTurnId in cancelAttemptedTurnIds || send?.isRetry == true) {
                    unrecoverableStuckTurnIds += busyTurnId
                    currentSessionUri?.let { unrecoverableStuckTurnBySession[it] = busyTurnId }
                    val rejectedTurnId = action["turnId"]?.jsonPrimitive?.contentOrNull
                    if (rejectedTurnId != null && rejectedTurnId in awaitingSendIds) {
                        hostRejectedSends[rejectedTurnId] = "宿主机卡死在上一轮且无法取消"
                    }
                    rollBackInChat(
                        channel,
                        turns = { markTurnRunning(AhpParser.rollbackRejectedAction(it, action), busyTurnId) },
                        onScreen = { it.copy(stuckTurnId = busyTurnId, unrecoverableStuckTurnId = busyTurnId, errorMessage = null) }
                    )
                    onDiagEvent?.invoke(
                        "AhpPerf",
                        "turnStarted refused: host turn $busyTurnId unrecoverable (retry=${send?.isRetry}, cancelTried=${busyTurnId in cancelAttemptedTurnIds}) -> stop retry & offer handoff"
                    )
                    onHostTurnUnrecoverable?.invoke(send, busyTurnId)
                    return
                }
                // A probe of a turn already shown as running (it was just quiet) is not a sign of a stuck host.
                val wasProbe = send?.asSteering != null
                val busyTurn = _state.value.turns.firstOrNull { it.id == busyTurnId }
                if (busyTurn != null && AhpParser.isEmptyLongAfterStart(busyTurn) && lastTurnActionBeforeRefusalAtMs == 0L) {
                    // Nothing ever came from this turn: offer to end it right away instead of after the quiet wait.
                    _state.update { if (it.chatUri == channel) it.copy(stuckTurnId = busyTurnId) else it }
                    onDiagEvent?.invoke("AhpPerf", "host holds empty turn $busyTurnId started long ago -> offer to end it")
                } else if (!wasProbe && _state.value.activeTurnId != busyTurnId) {
                    watchForStuckTurn(channel, busyTurnId)
                }
                val restart = onFinishedTurnStillActive?.takeIf { send != null && !send.isRetry && turnEndedWithTaskComplete(busyTurnId) }
                if (restart != null) {
                    silentlyEndedTurnIds += busyTurnId
                    rollBackInChat(channel, turns = { AhpParser.rollbackRejectedAction(it, action) })
                    onDiagEvent?.invoke("AhpPerf", "host still holds $busyTurnId, which ended with task_complete -> end it and resend as a new turn")
                    cancelTurn(busyTurnId)
                    restart(send!!)
                    return
                }
                val resend = onTurnAlreadyActive?.takeIf { send != null }
                // The user may have switched chats since the check above: markTurnRunning on whatever was shown added
                // this chat's busy turn to the other chat (fuzz).
                rollBackInChat(
                    channel,
                    turns = { markTurnRunning(AhpParser.rollbackRejectedAction(it, action), busyTurnId) },
                    onScreen = { s -> if (resend != null) s else s.copy(errorMessage = friendlyReason) }
                )
                onDiagEvent?.invoke(
                    "AhpPerf",
                    "turnStarted refused: host turn $busyTurnId still active -> ${if (resend != null) "resend as pending" else "report"}"
                )
                if (resend != null) {
                    // Not recorded as rejected: the message goes out again, so the composer must stay empty.
                    resend(send!!)
                    return
                }
            }
            if (action["type"]?.jsonPrimitive?.contentOrNull == "chat/turnCancelled" && channel == currentChatUri) {
                val endedTurnMatch = TURN_NOT_ACTIVE.find(rejectionReason)
                val endedId = action["turnId"]?.jsonPrimitive?.contentOrNull
                if (endedTurnMatch != null) {
                    // The turn the phone showed as running had already ended on the host: stop showing it as running.
                    val runningId = endedTurnMatch.groupValues[1].takeIf { it.isNotBlank() }
                    if (endedId != null) {
                        hostRefusedActiveTurnIds.remove(endedId)
                        cancelAttemptedTurnIds.remove(endedId)
                        unrecoverableStuckTurnIds.remove(endedId)
                        currentSessionUri?.let { uri -> unrecoverableStuckTurnBySession.remove(uri, endedId) }
                    }
                    _state.update { s ->
                        val ended = s.turns.map { if (it.id == endedId && it.isActive) it.copy(isActive = false) else it }
                        s.copy(
                            turns = if (runningId != null) markTurnRunning(ended, runningId) else ended,
                            stuckTurnId = s.stuckTurnId?.takeIf { it != endedId },
                            unrecoverableStuckTurnId = s.unrecoverableStuckTurnId?.takeIf { it != endedId }
                        )
                    }
                    onDiagEvent?.invoke("AhpPerf", "turnCancelled refused: $endedId already ended on host (running=$runningId)")
                    return
                }
                // Any other turnCancelled rejection (e.g. duration exceeding host max) proves the turn cannot be cancelled.
                onDiagEvent?.invoke("AhpPerf", "turnCancelled rejected: turn=$endedId reason=$rejectionReason")
                if (endedId != null && (endedId in hostRefusedActiveTurnIds || endedId in cancelAttemptedTurnIds)) {
                    unrecoverableStuckTurnIds += endedId
                    currentSessionUri?.let { unrecoverableStuckTurnBySession[it] = endedId }
                    _state.update { s -> s.copy(stuckTurnId = endedId, unrecoverableStuckTurnId = endedId, errorMessage = null) }
                    onHostTurnUnrecoverable?.invoke(null, endedId)
                    return
                }
            }
            // The host saw it and refused: resending would only be refused again.
            interactionKey(action)?.let { unconfirmedInteractions.remove(it) }
            if (action["type"]?.jsonPrimitive?.contentOrNull == "chat/pendingMessageRemoved" &&
                rejectionReason.contains("handed", ignoreCase = true)
            ) {
                // PendingMessageHandedOff: the runtime already owns it. The bare rejection read as "nothing happened",
                // and the user tapped ✕ again and again (NAS log: four rejections in three seconds).
                val handedOffId = action["id"]?.jsonPrimitive?.contentOrNull
                if (handedOffId != null && channel == currentChatUri) {
                    _state.update { s ->
                        s.copy(pendingMessages = s.pendingMessages.map { if (it.id == handedOffId) it.copy(handedOff = true) else it })
                    }
                    onPendingMessageHandedOff?.invoke(handedOffId)
                }
                return
            }
            ((params["origin"] as? JsonObject)?.get("clientSeq") ?: params["clientSeq"])?.jsonPrimitive?.longOrNull
                ?.let { sessionActionRollbacks.remove(it) }
                ?.let { (uri, undo) -> _state.update { s -> if (s.sessionUri == uri) undo(s) else s } }
            if (action["type"]?.jsonPrimitive?.contentOrNull == "session/configChanged") {
                val origin = params["origin"] as? JsonObject
                val seq = (origin?.get("clientSeq") ?: params["clientSeq"])?.jsonPrimitive?.longOrNull
                val rollback = seq?.let { synchronized(configRollbacks) { configRollbacks.remove(it) } }
                if (rollback != null) undoRejectedConfig(rollback)
            }
            if (action["type"]?.jsonPrimitive?.contentOrNull == "terminal/claimed") {
                // A refused takeover left the terminal looking writable; typed input would be dropped silently.
                claimBeforeTakeover?.takeIf { it.first == channel }?.let { (uri, kind, clientId) ->
                    claimBeforeTakeover = null
                    _state.update { s ->
                        if (s.terminalView.uri != uri) s
                        else s.copy(terminalView = s.terminalView.copy(claimKind = kind, claimClientId = clientId))
                    }
                }
            }
            val rejectedSendId = when (action["type"]?.jsonPrimitive?.contentOrNull) {
                "chat/turnStarted" -> action["turnId"]?.jsonPrimitive?.contentOrNull
                "chat/pendingMessageSet" -> action["id"]?.jsonPrimitive?.contentOrNull
                else -> null
            }
            if (rejectedSendId != null) {
                if (rejectedSendId in awaitingSendIds) {
                    hostRejectedSends[rejectedSendId] = friendlyReason
                } else if (channel == currentChatUri) {
                    (action["message"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?.let { onLateSendRejected?.invoke(currentSessionUri, it, friendlyReason) }
                }
            }
            // Also in a chat the user just left (its cached snapshot); a refused probe names the turn it had shown idle.
            val stillRunning = if (action["type"]?.jsonPrimitive?.contentOrNull == "chat/turnStarted") {
                TURN_ALREADY_ACTIVE.find(rejectionReason)?.groupValues?.get(1)
            } else null
            rollBackInChat(
                channel,
                turns = { t ->
                    AhpParser.rollbackRejectedAction(t, action)
                        .let { r -> if (stillRunning != null && r.any { it.id == stillRunning }) markTurnRunning(r, stillRunning) else r }
                },
                pending = { AhpParser.rollbackRejectedPendingMessage(it, action) }
            )
            _state.update { it.copy(errorMessage = friendlyReason) }
            val rejectedType = action["type"]?.jsonPrimitive?.contentOrNull
            val needsResync = channel == currentChatUri && (
                rejectedType in RESYNC_AFTER_REJECTION_TYPES ||
                    (rejectedType == "chat/pendingMessageSet" && action["kind"]?.jsonPrimitive?.contentOrNull == "steering")
                )
            val resync = if (needsResync) onOptimisticActionRejected else null
            if (resync != null && !isAuthRequiredRejection) {
                onDiagEvent?.invoke("AhpPerf", "optimistic $rejectedType rejected ($rejectionReason) -> resync chat")
                resync()
                return
            }
            if (isAuthRequiredRejection) {
                onDiagEvent?.invoke("AhpPerf", "action rejected (auth required): $rejectionReason -> auto re-auth")
                backfillScope.launch {
                    val ok = tryReAuthenticateOn32007()
                    if (ok) {
                        _state.update { s ->
                            if (s.errorMessage == friendlyReason) s.copy(errorMessage = null) else s
                        }
                        // Fast resume skips authenticate, so resync only once the credential is restored.
                        resync?.invoke()
                    } else {
                        _state.update { s ->
                            if (s.errorMessage == friendlyReason) {
                                s.copy(errorMessage = "宿主机认证已失效，请点击「重连」恢复。")
                            } else s
                        }
                    }
                }
            }
            return
        }

        AhpParser.releaseAcceptedClientSeq(
            params = params,
            localClientId = currentClientId,
            trackedClientSeqs = dispatchedSeqs
        )

        val actionTurnId = action["turnId"]?.jsonPrimitive?.contentOrNull
        if (actionTurnId != null && channel == currentChatUri) {
            lastTurnActionId = actionTurnId
            lastTurnActionAtMs = System.currentTimeMillis()
        }
        val watched = watchedTurnId
        if (watched != null && actionTurnId == watched) {
            watchedTurnActivityAtMs = System.currentTimeMillis()
            if (_state.value.stuckTurnId == watched) _state.update { it.copy(stuckTurnId = null) }
        }

        if (handleExtraChannelAction(channel, action, params["serverSeq"]?.jsonPrimitive?.longOrNull)) return

        val actionType = action["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS && actionType in LOGGED_ACTION_TYPES) {
            // metaChanged re-sends the whole checkpoint list each time; its key names are enough to follow it.
            val detail = if (actionType == "session/metaChanged") {
                "_meta=${(action["_meta"] as? JsonObject)?.keys}"
            } else {
                "payload=${action.toString().take(360)}"
            }
            Log.d("AhpClient", "action[$actionType] keys=${action.keys} $detail")
        }

        if (channel == currentChatUri) {
            applyChatActionsBatch(listOf(params to action), fromReplayGate = bypassReplayGate)
        } else if (channel == currentSessionUri) {
            when (actionType) {
                "session/titleChanged" -> {
                    val newTitle = action["title"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (!newTitle.isNullOrBlank()) {
                        _state.update { s ->
                            val resolved = io.github.rinceyuan.pilot.data.resolveBestSessionTitle(newTitle, s.sessionTitle)
                            s.copy(sessionTitle = resolved)
                        }
                    }
                }
                "session/configChanged" -> {
                    val cfgObj = action["config"] as? JsonObject
                    if (cfgObj != null) {
                        val mode = cfgObj["mode"]?.jsonPrimitive?.contentOrNull
                        val approval = cfgObj["approvalMode"]?.jsonPrimitive?.contentOrNull
                        val effApproval = cfgObj["effectiveApprovalMode"]?.jsonPrimitive?.contentOrNull
                        val effTier = cfgObj["effectiveAutoTier"]?.jsonPrimitive?.contentOrNull
                        synchronized(configRollbacks) {
                            if (mode != null) rejectedConfigValues["mode"]?.remove(mode)
                            if (approval != null) rejectedConfigValues["approvalMode"]?.remove(approval)
                        }
                        _state.update { s ->
                            s.copy(
                                sessionMode = mode ?: s.sessionMode,
                                approvalMode = approval ?: s.approvalMode,
                                effectiveApprovalMode = effApproval ?: s.effectiveApprovalMode,
                                effectiveAutoTier = effTier ?: s.effectiveAutoTier
                            )
                        }
                    } else {
                        val key = action["key"]?.jsonPrimitive?.contentOrNull
                        val value = action["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (key != null) {
                            synchronized(configRollbacks) {
                                rejectedConfigValues[key]?.remove(value)
                            }
                            _state.update { s ->
                                when (key) {
                                    "mode" -> s.copy(sessionMode = value)
                                    "approvalMode" -> s.copy(approvalMode = value)
                                    "effectiveApprovalMode" -> s.copy(effectiveApprovalMode = value)
                                    "effectiveAutoTier" -> s.copy(effectiveAutoTier = value.ifBlank { null })
                                    else -> s
                                }
                            }
                        }
                    }
                }
                "session/activityChanged" -> {
                    val (label, compactingSignal) = AhpParser.parseActivitySignal(action["activity"])
                    _state.update { s ->
                        val nextCompaction = when (compactingSignal) {
                            true -> s.compaction.copy(
                                isCompacting = true,
                                detail = label.ifBlank { s.compaction.detail },
                                summaryNotice = null
                            )
                            false -> if (s.compaction.isCompacting) {
                                s.compaction.copy(
                                    isCompacting = false,
                                    detail = "",
                                    summaryNotice = s.compaction.summaryNotice ?: "已完成对话压缩"
                                )
                            } else s.compaction
                            null -> s.compaction
                        }
                        s.copy(activityStatus = label, compaction = nextCompaction)
                    }
                }
                "session/metaChanged", "session/usageChanged" -> {
                    val (hasUsage, usageEl) = AhpParser.extractMetaValue(action, "copilot.usageInfo")
                    val usageObj = (usageEl as? JsonObject) ?: (action["usageInfo"] as? JsonObject)
                    val (hasCompaction, compactionEl) = AhpParser.extractMetaValue(action, "copilot.compaction")
                    val (hasProjStopped, projStoppedEl) = AhpParser.extractMetaValue(action, "copilot.projectionStopped")
                    val (hasModelFailure, modelFailureEl) = AhpParser.extractMetaValue(action, "copilot.modelCallFailure")
                    val (hasAutoRes, autoResEl) = AhpParser.extractMetaValue(action, "copilot.autoModeResolution")
                    val (hasAutoTierFail, autoTierFailEl) = AhpParser.extractMetaValue(action, "copilot.autoTierSwitchFailure")
                    val (hasCheckpoints, checkpointsEl) = AhpParser.extractMetaValue(action, "copilot.checkpoints")
                    val (hasGithubRefs, githubRefsEl) = AhpParser.extractMetaValue(action, "copilot.githubReferences")
                    val (hasConsumedSteering, consumedSteeringEl) = AhpParser.extractMetaValue(action, "copilot.consumedSteeringId")
                    if (hasConsumedSteering) {
                        (consumedSteeringEl as? JsonPrimitive)?.contentOrNull?.let { noteHostSeenIds(listOf(it)) }
                    }
                    val (hasBgHint, bgHintEl) = AhpParser.extractMetaValue(action, "copilot.backgroundTasksHint")
                    _state.update { s ->
                        var nextUsage = s.usageInfo
                        var nextCompaction = s.compaction
                        val nextProjStopped = if (hasProjStopped) AhpParser.parseProjectionStopped(projStoppedEl) else s.projectionStoppedReason
                        val nextModelFailure = if (hasModelFailure) AhpParser.parseModelCallFailure(modelFailureEl) else s.modelCallFailure
                        val nextAutoRes = if (hasAutoRes) AhpParser.parseAutoModeResolution(autoResEl) else s.autoModeResolution
                        val nextAutoTierFail = if (hasAutoTierFail) AhpParser.parseAutoTierSwitchFailure(autoTierFailEl) else s.autoTierFailure
                        val nextCheckpoints = if (hasCheckpoints) {
                            val parsed = checkpointsParseMemo.getOrParse(checkpointsEl) { AhpParser.parseCheckpoints(it) }
                            val byNum = s.checkpoints.associateBy { it.number }
                            parsed.map { cp -> byNum[cp.number]?.content?.let { cp.copy(content = it) } ?: cp }
                        } else s.checkpoints
                        val nextGithubRefs = if (hasGithubRefs) {
                            githubRefsParseMemo.getOrParse(githubRefsEl) { AhpParser.parseGitHubReferences(it) }
                        } else s.githubReferences
                        val consumedId = if (hasConsumedSteering) (consumedSteeringEl as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } else null
                        val nextPending = if (consumedId != null) s.pendingMessages.filterNot { it.id == consumedId } else s.pendingMessages
                        val nextSteeringNotice = if (consumedId != null) "插队消息已被模型读取" else s.steeringConsumedNotice
                        val nextBgHintCount = if (hasBgHint) AhpParser.parseBackgroundTasksHintCount(bgHintEl) else s.backgroundTaskHintCount

                        if (hasCompaction) {
                            nextCompaction = AhpParser.parseCompactionStatus(compactionEl, prev = nextCompaction)
                        }

                        if (hasUsage || usageObj != null) {
                            val parsedUsage = AhpParser.parseUsageInfo(usageObj)
                            if (parsedUsage != null && parsedUsage.tokenLimit > 0L) {
                                val prevTokens = s.usageInfo?.currentTokens ?: 0L
                                val current = parsedUsage.currentTokens
                                if (prevTokens >= 25_000L && current > 0L && prevTokens - current >= 15_000L && current <= (prevTokens * 72L) / 100L) {
                                    val notice = "已完成对话压缩（${AhpParser.formatCompactTokens(prevTokens)} → ${AhpParser.formatCompactTokens(current)} tokens）"
                                    nextCompaction = nextCompaction.copy(
                                        isCompacting = false,
                                        detail = "",
                                        preTokens = prevTokens,
                                        postTokens = current,
                                        summaryNotice = notice
                                    )
                                }
                                nextUsage = parsedUsage
                            }
                        }
                        s.copy(
                            usageInfo = nextUsage,
                            autoModeResolution = nextAutoRes,
                            autoTierFailure = nextAutoTierFail,
                            checkpoints = nextCheckpoints,
                            githubReferences = nextGithubRefs,
                            pendingMessages = nextPending,
                            steeringConsumedNotice = nextSteeringNotice,
                            backgroundTaskHintCount = nextBgHintCount,
                            compaction = nextCompaction,
                            projectionStoppedReason = nextProjStopped,
                            modelCallFailure = nextModelFailure
                        )
                    }
                }
                "session/inputNeededSet" -> {
                    val reqObj = (action["request"] as? JsonObject) ?: action
                    val alert = AhpParser.parseInputNeededAlert(reqObj)
                    if (alert != null) {
                        _state.update { s ->
                            val next = s.inputNeededAlerts.filterNot { it.id == alert.id } + alert
                            s.copy(inputNeededAlerts = next)
                        }
                    }
                }
                "session/inputNeededRemoved" -> {
                    val id = action["id"]?.jsonPrimitive?.contentOrNull
                        ?: action["requestId"]?.jsonPrimitive?.contentOrNull
                        ?: (action["request"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                    if (!id.isNullOrBlank()) {
                        _state.update { s ->
                            s.copy(inputNeededAlerts = s.inputNeededAlerts.filterNot { it.id == id })
                        }
                    }
                }
                "session/mcpServerStateChanged" -> {
                    _state.update { s ->
                        s.copy(mcpServers = AhpParser.applyMcpServerStateChanged(s.mcpServers, action))
                    }
                }
                "session/creationFailed" -> {
                    val msg = (action["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    _state.update { s ->
                        s.copy(errorMessage = "宿主机创建会话失败：${msg?.takeIf { it.isNotBlank() } ?: "未知原因"}", activityStatus = "")
                    }
                }
                "session/ready" -> {
                    _state.update { s ->
                        if (s.activityStatus == SESSION_PREPARING_LABEL) s.copy(activityStatus = "") else s
                    }
                }
                "session/workingDirectoryReplaced" -> {
                    val replacement = action["replacement"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val cleaned = AhpParser.normalizeRemoteDirectoryPath(replacement)
                    if (!cleaned.isNullOrBlank()) {
                        _state.update { s -> s.copy(workingDirectory = cleaned) }
                    }
                }
                "session/changesChanged", "session/chatChangesChanged" -> {
                    val ch = (action["changes"] as? JsonObject) ?: action
                    val add = ch["additions"]?.jsonPrimitive?.intOrNull
                    val del = ch["deletions"]?.jsonPrimitive?.intOrNull
                    val files = ch["files"]?.jsonPrimitive?.intOrNull
                    if (add != null || del != null || files != null) {
                        _state.update {
                            it.copy(
                                changes = SessionChangesSummary(
                                    additions = add ?: 0,
                                    deletions = del ?: 0,
                                    files = files ?: 0
                                )
                            )
                        }
                    }
                }
                "session/changesetsChanged" -> {
                    val list = AhpParser.parseChangesetDescriptors(action["changesets"] as? JsonArray)
                    sessionChangesetDescriptors = list
                    _state.update {
                        it.copy(changesets = AhpParser.mergeChangesetDescriptors(list, chatChangesetDescriptors))
                    }
                }
                "session/activeClientSet" -> {
                    val clientObj = (action["activeClient"] as? JsonObject) ?: return
                    val id = clientObj["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
                    val displayName = clientObj["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val info = ActiveClientInfo(clientId = id, displayName = displayName)
                    _state.update { s ->
                        val next = s.activeClients.filterNot { it.clientId == id } + info
                        s.copy(activeClients = next)
                    }
                }
                "session/activeClientRemoved" -> {
                    val id = action["clientId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
                    _state.update { s ->
                        s.copy(activeClients = s.activeClients.filterNot { it.clientId == id })
                    }
                }
            }
        } else if (channel == "ahp-root://") {
            if (actionType == "root/activeSessionsChanged") {
                val envId = connectedEnvId ?: lastReconnectEnvId
                if (!envId.isNullOrBlank()) {
                    val uris = AhpParser.parseActiveSessionUris(action["activeSessions"] as? JsonArray)
                    _state.update { s ->
                        s.copy(hostActiveSessionUris = s.hostActiveSessionUris + (envId to uris))
                    }
                }
            }
        } else if (channel.startsWith("ahp-changeset:") && actionType.startsWith("changeset/") &&
            bufferWhileSubscribing(channel, params["serverSeq"]?.jsonPrimitive?.longOrNull, action)
        ) {
            // Held until openChangeset applies the snapshot this subscribe returns.
        } else if (channel == currentChangesetUri && actionType.startsWith("changeset/")) {
            _state.update { s ->
                s.copy(changesetViewer = AhpParser.reduceChangesetAction(s.changesetViewer, action))
            }
        }
    }

    companion object {
        internal const val MAX_CACHED_SESSION_SNAPSHOTS = 8
        internal const val MAX_CACHED_TURNS_PER_SESSION = 80
        internal const val MAX_CACHED_SNAPSHOT_TOTAL_BYTES = 8L * 1024 * 1024
        internal const val AHP_KEEPALIVE_MAX_INTERVAL_MS = 240_000L
        /** How long a left chat stays attached for a send that may still be queued (see Lingering). */
        internal const val LINGER_MAX_MS = 10 * 60_000L
        /** Actions after which a kept chat's queued send no longer needs us: started, removed or failed. */
        internal val LINGER_RELEASE_ACTIONS = listOf(
            "chat/turnStarted", "chat/pendingMessageRemoved", "chat/turnCancelled", "chat/turnError", "chat/error"
        )
        /** A parked socket that heard from its host this recently is restored without an awaited ping. */
        /**
 * A parked socket heard from this recently is restored at once and verified in the background. Device: 31 restores
 * still awaited a ping (~0.57 s each) and none failed; the one dead socket was caught by the background check. Longer
 * quiet (e.g. after screen-off sleep) still pings first.
 */
internal const val PARKED_RECENTLY_HEARD_MS = 120_000L
/** Parked sockets kept through screen-off sleep (device: with 2, the first chat opened after unlocking was on the third). */
internal const val SCREEN_OFF_PARKED_KEEP = 3
        /** A relay ack takes one round trip to the relay (well under a second on device); allow for a weak network. */
        internal const val RESTORED_SOCKET_ACK_TIMEOUT_MS = 6_000L
        internal const val HOST_ACTIVE_SESSIONS_FRESH_MS = 2 * 60_000L
        internal const val LIST_SESSIONS_SHARE_MS = 10_000L
        /** Actions whose payload a dev build logs (built once: this runs for every incoming action). */
        private val LOGGED_ACTION_TYPES = setOf(
            "session/metaChanged",
            "session/activityChanged",
            "chat/activityChanged",
            "chat/pendingMessageSet",
            "chat/pendingMessageRemoved",
            "chat/toolCallReady",
            "chat/toolCallConfirmed",
            "chat/toolCallResultConfirmed",
            "chat/toolCallAuthRequired",
            "chat/toolCallAuthResolved",
            "chat/inputRequested",
            "chat/inputAnswerChanged",
            "chat/inputCompleted",
            "chat/truncated",
            "chat/backgroundWorkSet",
            "chat/backgroundWorkRemoved",
            "session/mcpServerStateChanged",
            "session/workingDirectoryReplaced"
        )
        private val STALE_ERROR_CLEARING_ACTIONS = setOf("chat/turnStarted", "chat/turnComplete", "chat/pendingMessageSet")
        internal const val PROBE_RESUME_UNSUPPORTED_MS = 24 * 60 * 60_000L
        internal const val REPLAY_DROP_MEMORY_MS = 7 * 24 * 60 * 60_000L
        /** A socket left on a network that is still up acks within a round trip; a stalled one costs this wait. */
        internal const val NETWORK_SWITCH_PROBE_TIMEOUT_MS = 3_000L
        /**
         * A host's client id idle longer than this is not offered to `reconnect` (see [hostAliveAtMs]); a host's learned
         * limit can only be shorter. Device: resumes after <=6 min idle worked, every host refused after 21-24 min.
         */
        internal const val RECONNECT_TICKET_MAX_AGE_MS = 20 * 60_000L
        /** A probe id rejected with -32008 younger than this means the host does not resume probes at all. */
        internal const val PROBE_RESUME_FRESH_MS = 15 * 60_000L
        /** A refusal after less idle than this is not learned as the host's limit (it restarted, or similar). */
        internal const val RESUME_IDLE_LIMIT_MIN_MS = 8 * 60_000L
        internal const val RESUME_IDLE_LIMIT_MEMORY_MS = 7 * 24 * 60 * 60_000L
        internal const val REPLAY_DROPS_TO_SKIP = 2
        internal const val AUTOPILOT_OBJECTIVE_UNSUPPORTED_MS = 24 * 60 * 60_000L
        /** ~2 MB received by one hot replay (JSON characters, ~bytes). */
        internal const val BIG_REPLAY_CHARS = 2L * 1024 * 1024
        /** Azure Web PubSub keeps a dropped reliable connection's session for about a minute. */
        internal const val AWPS_RESUME_WINDOW_MS = 55_000L
        internal const val STREAMING_CHUNK_GAP_MS = 20_000L
    }
}

/**
 * True when [turns] are the replayable [existing] snapshot plus what was replayed on top of it: they reach back at
 * least to its first turn, so caching them with the current seq loses nothing even while the older history is
 * still downloading.
 */
internal fun extendsReplayableSnapshot(turns: List<ChatTurn>, existing: CachedSessionSnapshot?): Boolean {
    if (existing == null || existing.lastServerSeq <= 0L) return false
    val firstCachedId = existing.turns.firstOrNull()?.id ?: return false
    return turns.any { it.id == firstCachedId }
}
