package io.github.rinceyuan.pilot.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitHubUser(
    val login: String,
    val name: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null
)

@Serializable
data class DeviceCodeResponse(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("expires_in") val expiresIn: Int = 900,
    val interval: Int = 5
)

@Serializable
data class AccessTokenResponse(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("token_type") val tokenType: String? = null,
    val scope: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
    val interval: Int? = null
)

@Serializable
data class EncryptionKeyInfo(
    @SerialName("key_id") val keyId: String,
    val algorithm: String,
    @SerialName("public_key") val publicKey: String,
    val use: String? = null
)

@Serializable
data class EnvironmentInfo(
    val id: String,
    val name: String = "",
    val kind: String = "",
    val status: String = "",
    val hostname: String? = null,
    val platform: String? = null,
    @SerialName("encryption_keys") val encryptionKeys: List<EncryptionKeyInfo> = emptyList(),
    @SerialName("last_heartbeat_at") val lastHeartbeatAt: String? = null
) {
    val shortHostName: String
        get() {
            val raw = name.ifBlank { hostname ?: id }.trim()
            return raw.removePrefix("Copilot CLI on ").ifBlank { raw }
        }

    fun findAuthHpkeKey(): EncryptionKeyInfo? =
        encryptionKeys.firstOrNull {
            it.use == "auth-token" && it.algorithm == "hpke-x25519-hkdf-sha256-aes256gcm"
        } ?: encryptionKeys.firstOrNull {
            it.algorithm == "hpke-x25519-hkdf-sha256-aes256gcm"
        }
}

@Serializable
data class EnvironmentsEnvelope(
    val environments: List<EnvironmentInfo> = emptyList()
)

@Serializable
data class SessionSummary(
    val id: String,
    val name: String = "",
    val state: String = "unknown",
    @SerialName("task_id") val taskId: String? = null,
    @SerialName("agent_task_id") val agentTaskId: String? = null,
    @SerialName("environment_id") val environmentId: String? = null,
    @SerialName("environment_kind") val environmentKind: String? = null,
    @SerialName("ahp_resource_uri") val ahpResourceUri: String? = null,
    @SerialName("last_updated_at") val lastUpdatedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("agent_slug") val agentSlug: String? = null,
    @SerialName("working_directory") val workingDirectory: String? = null,
    /** Cloud coding-agent sessions the user can steer / abort through REST `tasks/{id}/steer`. */
    @SerialName("remote_steerable") val remoteSteerable: Boolean? = null,
    /** Host `listSessions` read bit (status & 32); null when the host did not report it. */
    @kotlinx.serialization.Transient val hostIsRead: Boolean? = null
) {
    val displayTitle: String
        get() = name.trim().takeIf { it.isNotEmpty() && !UUID_SESSION_TITLE_REGEX.matches(it) }
            ?: "未命名会话 (${id.take(8)})"

    val displayState: String
        get() = when (state.lowercase()) {
            "in_progress" -> "Running"
            "idle" -> "Idle"
            "completed" -> "Completed"
            "cancelled", "canceled" -> "Cancelled"
            "failed" -> "Failed"
            "disposed" -> "Closed"
            "queued" -> "Queued"
            else -> state.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
        }

    val isLiveCapable: Boolean
        get() = !ahpResourceUri.isNullOrBlank() && !environmentId.isNullOrBlank()
}

private val UUID_SESSION_TITLE_REGEX = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)

fun isPlaceholderSessionTitle(title: String?): Boolean {
    val trimmed = title?.trim().orEmpty()
    return trimmed.isEmpty() ||
        trimmed.equals("New task", ignoreCase = true) ||
        trimmed.equals("New session", ignoreCase = true) ||
        trimmed == "新远程会话" ||
        UUID_SESSION_TITLE_REGEX.matches(trimmed) ||
        trimmed.startsWith("宿主机活跃会话 (") ||
        trimmed.startsWith("未命名会话 (")
}

fun resolveBestSessionTitle(primary: String?, fallback: String): String {
    val cleanPrimary = primary?.trim().orEmpty()
    val cleanFallback = fallback.trim()
    return when {
        !isPlaceholderSessionTitle(cleanPrimary) -> cleanPrimary
        !isPlaceholderSessionTitle(cleanFallback) -> cleanFallback
        cleanPrimary.isNotEmpty() && !UUID_SESSION_TITLE_REGEX.matches(cleanPrimary) -> cleanPrimary
        cleanFallback.isNotEmpty() -> cleanFallback
        else -> cleanPrimary
    }
}

/**
 * Resolves placeholder CMC session titles (such as `"New task"`) using:
 * 1. Fresh non-placeholder titles observed over live AHP (`sessionSnap` / `session/titleChanged`), and
 * 2. Companion CLI session records whose `agent_task_id` matches the live session's `id`.
 */
fun enrichSessionTitles(
    sessions: List<SessionSummary>,
    liveTitlesById: Map<String, String> = emptyMap()
): List<SessionSummary> {
    if (sessions.isEmpty()) return sessions

    val companionByTargetId = mutableMapOf<String, SessionSummary>()
    for (candidate in sessions) {
        val targetId = candidate.agentTaskId?.takeIf { it.isNotBlank() && it != candidate.id } ?: continue
        if (isPlaceholderSessionTitle(candidate.name)) continue
        val existing = companionByTargetId[targetId]
        val candUpdated = candidate.lastUpdatedAt.orEmpty()
        val existUpdated = existing?.lastUpdatedAt.orEmpty()
        if (existing == null || candUpdated > existUpdated) {
            companionByTargetId[targetId] = candidate
        }
    }

    val byId = sessions.associateBy { it.id }

    return sessions.map { session ->
        val liveTitle = liveTitlesById[session.id]?.takeIf { !isPlaceholderSessionTitle(it) }
        val resolvedName = when {
            liveTitle != null -> liveTitle
            !isPlaceholderSessionTitle(session.name) -> session.name
            else -> {
                val fromCompanion = companionByTargetId[session.id]?.name
                val fromTarget = session.agentTaskId?.let { byId[it]?.name }?.takeIf { !isPlaceholderSessionTitle(it) }
                fromCompanion ?: fromTarget ?: session.name
            }
        }
        if (resolvedName != session.name) session.copy(name = resolvedName) else session
    }
}

/**
 * Applies locally recorded `disposeSession` tombstones to cloud CMC sessions.
 *
 * CMC `/agents/sessions` often keeps returning `state = "idle"` after an AHP `disposeSession` RPC.
 * Sessions still at the same (or older) `lastUpdatedAt` are normalized to `state = "disposed"` so they
 * leave the "实时在线" tab while remaining viewable as read-only history. If a session is later resumed
 * on the host and its `lastUpdatedAt` advances past the tombstone, it is returned in `second` (revivedIds)
 * so the caller can clear the stale tombstone.
 */
fun applyDisposedSessionState(
    sessions: List<SessionSummary>,
    disposedAtById: Map<String, String>
): Pair<List<SessionSummary>, Set<String>> {
    if (sessions.isEmpty() || disposedAtById.isEmpty()) return sessions to emptySet()
    val revived = mutableSetOf<String>()
    val normalized = sessions.map { session ->
        val disposedMarker = disposedAtById[session.id] ?: return@map session
        val currentUpdated = session.lastUpdatedAt.orEmpty()
        if (disposedMarker.isNotEmpty() && currentUpdated.isNotEmpty() && currentUpdated > disposedMarker) {
            revived += session.id
            session
        } else if (session.state == "idle" || session.state == "in_progress") {
            session.copy(state = "disposed")
        } else {
            session
        }
    }
    return normalized to revived
}

@Serializable
data class SessionsEnvelope(
    val sessions: List<SessionSummary> = emptyList()
)

@Serializable
data class DashboardSnapshot(
    val environments: List<EnvironmentInfo> = emptyList(),
    val sessions: List<SessionSummary> = emptyList(),
    val pinnedTaskIds: Set<String> = emptySet(),
    val savedAtEpochMs: Long = 0L
)

enum class SessionAttention {
    COMPLETED,
    NEEDS_ATTENTION
}

/**
 * Detects cross-host/background session state transitions that warrant a subtle attention badge
 * on the quick session switcher or session list.
 *
 * - `in_progress` -> `idle` / `completed` marks [SessionAttention.COMPLETED]
 * - entering a waiting/attention state marks [SessionAttention.NEEDS_ATTENTION]
 * - the currently open active chat session is never badged
 */
fun computeSessionAttentionUpdates(
    previousStates: Map<String, String>,
    updatedSessions: List<SessionSummary>,
    activeChatSessionId: String?,
    currentAttention: Map<String, SessionAttention>,
    /** A chat just left after its turn was seen ending there: that completion is not news (see SEEN_FINISHED_GRACE_MS). */
    seenFinishedSessionId: String? = null
): Map<String, SessionAttention> {
    if (updatedSessions.isEmpty()) return currentAttention
    // A session missing from one refresh keeps its badge: host-only sessions drop out whenever that host's
    // discovery cache is cold or its heartbeat flickers, which used to erase unread marks within seconds.
    val next = currentAttention.filterKeys { it != activeChatSessionId }.toMutableMap()
    for (s in updatedSessions) {
        if (s.id == activeChatSessionId) continue
        val prev = previousStates[s.id]?.lowercase()
        val cur = s.state.lowercase()
        if (prev == null || prev == cur) continue
        when {
            isWaitingForUserState(cur) -> next[s.id] = SessionAttention.NEEDS_ATTENTION
            // Waiting straight to idle: the question was answered or cancelled on the PC (a refresh may miss the brief
            // in_progress between). Kept, the 待处理 badge and its alert stayed until the session was opened.
            isWaitingForUserState(prev) && (cur == "idle" || cur == "completed") ->
                if (next[s.id] == SessionAttention.NEEDS_ATTENTION) next.remove(s.id)
            // Not when the host lists it as read along with that state (a host-only session is only seen finished
            // through a host probe, often after the user already read the turn in its chat, here or on the PC), nor
            // for the chat just left after the user saw that turn end in it.
            prev == "in_progress" && (cur == "idle" || cur == "completed") ->
                if (next[s.id] != SessionAttention.NEEDS_ATTENTION && s.hostIsRead != true && s.id != seenFinishedSessionId) {
                    next[s.id] = SessionAttention.COMPLETED
                }
            cur == "in_progress" ->
                next.remove(s.id)
        }
    }
    return next
}

/** A session state that waits for the user (approval, an answer, input). */
fun isWaitingForUserState(state: String): Boolean = state.lowercase().let {
    it.contains("wait") || it.contains("attention") || it.contains("approval") || it.contains("input")
}

class SessionAttentionReading(
    val next: Map<String, SessionAttention>,
    /** Badges this reading took away (their alerts are withdrawn). */
    val cancelIds: List<String>,
    val newlyTriggered: List<Pair<String, SessionAttention>>,
    val flips: List<String>,
    /**
     * The seen-finished grace covers one completion only: spent once it absorbed it, or once that session started a
     * new turn (its end is news). Kept for 20 s regardless, a turn run from the band or the PC right after leaving
     * the chat ended without a badge, notification or buzz (review).
     */
    val seenFinishedSpent: Boolean = false
)

/**
 * Applies one reading of the session list to the badges. [observedStates] (what the next reading is compared with) and
 * [changedAtMs] (when each badge last changed, see [COMPLETED_ALERT_SETTLE_MS]) are updated in place.
 */
fun applySessionAttentionReading(
    observedStates: MutableMap<String, String>,
    changedAtMs: MutableMap<String, Long>,
    updatedSessions: List<SessionSummary>,
    activeChatSessionId: String?,
    currentAttention: Map<String, SessionAttention>,
    nowMs: Long,
    seenFinishedSessionId: String? = null
): SessionAttentionReading {
    val statesBefore = HashMap(observedStates)
    val next = computeSessionAttentionUpdates(observedStates, updatedSessions, activeChatSessionId, currentAttention, seenFinishedSessionId)
    val seenFinishedSpent = seenFinishedSessionId != null && updatedSessions.any { s ->
        val prev = statesBefore[s.id]?.lowercase()
        val cur = s.state.lowercase()
        s.id == seenFinishedSessionId && prev != null && prev != cur && (cur == "in_progress" || prev == "in_progress")
    }
    for (s in updatedSessions) observedStates[s.id] = s.state
    val flips = mutableListOf<String>()
    for (sid in currentAttention.keys + next.keys) {
        if (currentAttention[sid] == next[sid]) continue
        changedAtMs[sid] = nowMs
        flips += "${sid.take(8)} ${currentAttention[sid]}->${next[sid]} (state ${statesBefore[sid]}->${observedStates[sid]})"
    }
    return SessionAttentionReading(
        next = next,
        cancelIds = currentAttention.keys.filter { it !in next },
        newlyTriggered = newlyTriggeredAttention(currentAttention, next),
        flips = flips,
        seenFinishedSpent = seenFinishedSpent
    )
}

/**
 * A turn ending with the next one already queued leaves its session idle for under a second (device: idle, then
 * in_progress 0.5 s later), and alerting that buzzed the band, notified and caught the session up for nothing. A
 * completed alert therefore waits until the session has stayed finished this long.
 */
const val COMPLETED_ALERT_SETTLE_MS = 5_000L

/**
 * How long after leaving a chat whose turn was seen ending there a completion of it counts as that seen one: the task
 * feed reports it a second or two late, and a refresh or host probe asked before it later still.
 */
const val SEEN_FINISHED_GRACE_MS = 20_000L

/** Longest a settled completion waits for the live turn of the subscribed session to end (the feed said idle early). */
const val COMPLETED_ALERT_LIVE_HOLD_MS = 60_000L

/** [attention] without the completions that changed less than [settleMs] ago (their alerts wait); others pass at once. */
fun settledAttention(
    attention: Map<String, SessionAttention>,
    changedAtMs: Map<String, Long>,
    nowMs: Long,
    settleMs: Long = COMPLETED_ALERT_SETTLE_MS
): Map<String, SessionAttention> = attention.filter { (sid, level) ->
    level != SessionAttention.COMPLETED || nowMs - (changedAtMs[sid] ?: 0L) >= settleMs
}

/**
 * Returns sessions whose attention level newly appeared or escalated (e.g. `null -> COMPLETED`,
 * `null -> NEEDS_ATTENTION`, or `COMPLETED -> NEEDS_ATTENTION`), used to trigger OS notifications
 * exactly once per transition.
 */
fun newlyTriggeredAttention(
    previousAttention: Map<String, SessionAttention>,
    nextAttention: Map<String, SessionAttention>
): List<Pair<String, SessionAttention>> {
    val result = mutableListOf<Pair<String, SessionAttention>>()
    for ((sessionId, nextLevel) in nextAttention) {
        val prevLevel = previousAttention[sessionId]
        val isNewOrEscalated = prevLevel == null ||
            (prevLevel == SessionAttention.COMPLETED && nextLevel == SessionAttention.NEEDS_ATTENTION)
        if (isNewOrEscalated) {
            result.add(sessionId to nextLevel)
        }
    }
    return result
}

@Serializable
data class ConnectResponse(
    @SerialName("wps_endpoint") val wpsEndpoint: String,
    @SerialName("access_token") val accessToken: String,
    val subprotocol: String = "json.reliable.webpubsub.azure.v1",
    @SerialName("client_id") val clientId: String,
    val groups: Map<String, String> = emptyMap(),
    val passive: Boolean = false
)

// --- Chat UI domain models ---

enum class ToolCallStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    PENDING_CONFIRMATION,
    PENDING_RESULT_CONFIRMATION,
    AUTH_REQUIRED,
    CANCELLED
}

@Serializable
data class ToolConfirmationOption(
    val id: String,
    val label: String,
    val kind: String = "",
    val group: Long? = null
) {
    /**
     * The protocol's `kind` ("approve" | "deny") decides. Guessing from id/label treated the host's "skip" /
     * "not-now" deny options as approvals, so tapping "Skip" let the tool run.
     */
    val isDeny: Boolean
        get() = when (kind.lowercase()) {
            "deny" -> true
            "approve" -> false
            else -> listOf("deny", "reject", "cancel", "skip", "not-now", "not_now").any { id.contains(it, ignoreCase = true) } ||
                listOf("拒绝", "跳过", "暂不", "Deny", "Skip", "Not now").any { label.contains(it, ignoreCase = true) }
        }
}

@Serializable
data class ChatInputOption(
    val id: String,
    val label: String,
    val description: String = "",
    val recommended: Boolean = false
)

@Serializable
data class ChatInputQuestion(
    val id: String,
    val title: String = "",
    val message: String = "",
    val required: Boolean = false,
    val kind: String = "text", // single-select, multi-select, boolean, number, integer, text
    val options: List<ChatInputOption> = emptyList(),
    val allowFreeformInput: Boolean = false,
    val defaultText: String? = null,
    val defaultBool: Boolean? = null,
    val defaultNumber: String? = null,
    val min: Long? = null,
    val max: Long? = null
)

sealed interface ChatInputAnswerPayload {
    data class Text(val value: String) : ChatInputAnswerPayload
    data class BooleanVal(val value: Boolean) : ChatInputAnswerPayload
    data class NumberVal(val value: Double, val isInteger: Boolean = false) : ChatInputAnswerPayload
    data class Selected(val optionId: String?, val freeform: String? = null) : ChatInputAnswerPayload
    data class SelectedMany(val optionIds: List<String>, val freeform: List<String> = emptyList()) : ChatInputAnswerPayload
}

/**
 * Maps a notification quick-reply to answers for [request], or returns null when the text cannot answer it
 * (several questions, or a choice / number the text does not match). Choices match an option label, else its
 * 1-based number; multi-select accepts one whole label or a comma/、-separated list.
 */
fun answerInputRequestFromText(request: ChatInputRequest, text: String): Map<String, ChatInputAnswerPayload>? {
    val reply = text.trim()
    if (reply.isEmpty()) return null
    if (request.questions.isEmpty()) return emptyMap()
    val q = request.questions.singleOrNull() ?: return null
    fun matchOption(token: String): ChatInputOption? {
        val t = token.trim()
        // A label first: with options "2", "4", "8" the band's (or a typed) "2" picked the second one by number.
        q.options.firstOrNull { it.label.trim().equals(t, ignoreCase = true) || it.id.equals(t, ignoreCase = true) }?.let { return it }
        return t.toIntOrNull()?.let { n -> q.options.getOrNull(n - 1) }
    }
    val answer: ChatInputAnswerPayload = when (q.kind) {
        "text" -> ChatInputAnswerPayload.Text(reply)
        "single-select" -> {
            val option = matchOption(reply)
            when {
                option != null -> ChatInputAnswerPayload.Selected(optionId = option.id)
                q.allowFreeformInput -> ChatInputAnswerPayload.Selected(optionId = null, freeform = reply)
                else -> return null
            }
        }
        "multi-select" -> {
            // One whole label ("Tests, lint", as a band button sends it) is that option, not a list of two.
            val whole = q.options.firstOrNull { it.label.trim().equals(reply, ignoreCase = true) }
            if (whole != null) return mapOf(q.id to ChatInputAnswerPayload.SelectedMany(optionIds = listOf(whole.id)))
            val tokens = reply.split(',', '，', '、', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }
            val matched = tokens.map { matchOption(it) }
            if (matched.any { it == null } && !q.allowFreeformInput) return null
            ChatInputAnswerPayload.SelectedMany(
                optionIds = matched.filterNotNull().map { it.id }.distinct(),
                freeform = tokens.filterIndexed { i, _ -> matched[i] == null }
            )
        }
        "boolean" -> when (reply.lowercase().trimEnd('.', '。', '!', '！')) {
            "y", "yes", "true", "ok", "1", "是", "是的", "好", "好的", "对", "可以", "同意", "确认" -> ChatInputAnswerPayload.BooleanVal(true)
            "n", "no", "false", "0", "否", "不", "不是", "不要", "不行", "不同意", "取消" -> ChatInputAnswerPayload.BooleanVal(false)
            else -> return null
        }
        "number", "integer" -> {
            val v = reply.toDoubleOrNull() ?: return null
            val isInt = q.kind == "integer"
            if (isInt && v != Math.floor(v)) return null
            if (q.min != null && v < q.min) return null
            if (q.max != null && v > q.max) return null
            ChatInputAnswerPayload.NumberVal(v, isInteger = isInt)
        }
        else -> return null
    }
    return mapOf(q.id to answer)
}

/** Hint for the notification reply box, or null when only the app can answer [request]. */
fun inputRequestReplyHint(request: ChatInputRequest): String? {
    if (request.questions.isEmpty()) return "直接回答 Copilot…"
    val q = request.questions.singleOrNull() ?: return null
    return when (q.kind) {
        "text" -> "直接回答 Copilot…"
        "single-select", "multi-select" -> if (q.options.isEmpty()) {
            if (q.allowFreeformInput) "直接回答 Copilot…" else null
        } else {
            val list = q.options.take(4).mapIndexed { i, o -> "${i + 1}.${o.label}" }.joinToString(" ")
            val more = if (q.options.size > 4) " …" else ""
            (if (q.kind == "multi-select") "回复编号，逗号分隔：" else "回复编号或选项：") + list + more
        }
        "boolean" -> "回复 是 / 否"
        "number", "integer" -> "回复数字"
        else -> null
    }
}

@Serializable
data class ChatInputRequest(
    val id: String,
    val message: String = "",
    val url: String? = null,
    val questions: List<ChatInputQuestion> = emptyList(),
    val response: String? = null, // null = pending; "accept", "decline", "cancel"
    val submittedSummary: String? = null,
    val allowsPlanRejectionFeedback: Boolean = false,
    val draftAnswers: Map<String, String> = emptyMap()
) {
    val isPending: Boolean get() = response.isNullOrBlank()
}

sealed interface ChatPart {
    val id: String

    data class Markdown(
        override val id: String,
        val content: String
    ) : ChatPart

    data class Reasoning(
        override val id: String,
        val content: String
    ) : ChatPart

    data class ToolCall(
        override val id: String,
        val toolName: String,
        val displayName: String,
        val intention: String = "",
        val input: String = "",
        val output: String = "",
        val outputResourceUri: String? = null,
        val outputSizeHint: Long? = null,
        val inlineDiff: String = "",
        val subagentSummary: String = "",
        val isLoadingFullOutput: Boolean = false,
        val status: ToolCallStatus = ToolCallStatus.RUNNING,
        val confirmationTitle: String = "",
        val confirmationOptions: List<ToolConfirmationOption> = emptyList(),
        val authDescription: String = "",
        /** The result awaiting confirmation (PENDING_RESULT_CONFIRMATION) reports failure: approved, it is FAILED. */
        val resultFailed: Boolean = false
    ) : ChatPart

    data class InputRequest(
        override val id: String,
        val request: ChatInputRequest
    ) : ChatPart
}

data class ChatTurn(
    val id: String,
    val startedAt: String? = null,
    val userText: String = "",
    val modelId: String? = null,
    val modelReasoningEffort: String? = null,
    val modelContextTier: String? = null,
    val modelProviderId: String? = null,
    val parts: List<ChatPart> = emptyList(),
    val isActive: Boolean = false,
    val state: String? = null,
    val durationMs: Long? = null,
    val isInternal: Boolean = false,
    val attachmentLabels: List<String> = emptyList(),
    /** AHP 0.9+: the turn stopped at an error part the host marked `resumable` (chat/turnResume allowed). */
    val isResumable: Boolean = false
)

enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    READ_ONLY_HISTORY,
    ERROR
}

data class PlanTodoItem(
    val id: String,
    val title: String,
    val status: String = "pending", // pending, in_progress, done, blocked
    val description: String = "",
    val dependsOn: List<String> = emptyList()
)

data class SessionPlanState(
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    val exists: Boolean = false,
    val content: String = "",
    val todos: List<PlanTodoItem> = emptyList(),
    val errorMessage: String? = null
) {
    val doneCount: Int get() = todos.count { it.status == "done" }
    val hasAnyContent: Boolean get() = (exists && content.isNotBlank()) || todos.isNotEmpty()
}

data class ModelOption(
    val id: String,
    val name: String,
    val vendor: String = "",
    val maxContextWindow: Int? = null,
    val reasoningEfforts: List<String> = emptyList(),
    val contextTiers: List<String> = emptyList()
)

data class SessionUsageInfo(
    val currentTokens: Long = 0L,
    val tokenLimit: Long = 0L,
    val systemTokens: Long? = null,
    val toolDefinitionsTokens: Long? = null,
    val conversationTokens: Long? = null
) {
    val usagePercent: Int
        get() = if (tokenLimit > 0L) ((currentTokens * 100L) / tokenLimit).toInt().coerceIn(0, 100) else 0

    val hasBreakdown: Boolean
        get() = (systemTokens ?: 0L) > 0L || (toolDefinitionsTokens ?: 0L) > 0L || (conversationTokens ?: 0L) > 0L
}

data class AutoModeResolution(
    val chosenModel: String,
    val selectionReason: String = ""
)

data class AutoTierFailureNotice(
    val requestedTier: String,
    val effectiveTier: String,
    val reason: String = "",
    val eventId: String = ""
)

data class CheckpointSummary(
    val number: Int,
    val title: String,
    val filename: String = "",
    val tokensRemoved: Long = 0L,
    val messagesRemoved: Int = 0,
    val content: String? = null,
    val isLoading: Boolean = false,
    /** Set when the last read failed; content stays null so opening it again retries. */
    val loadError: String? = null
)

data class GitHubReferenceItem(
    val referenceType: String, // "pr" or "issue"
    val repository: String = "",
    val number: Long? = null,
    val url: String,
    val title: String = ""
)

data class BackgroundWorkItem(
    val id: String,
    val kind: String = "shell",
    val label: String,
    val status: String = "running",
    val detail: String = "",
    val resourceUri: String? = null
)

data class AutopilotObjectiveInfo(
    val objective: String = "",
    val status: String = "",
    val stepSummary: String = ""
)

data class SessionInputNeededAlert(
    val id: String,
    val kind: String = "",
    val title: String = "",
    val message: String = ""
)

data class PendingImageAttachment(
    val id: String,
    val label: String,
    val contentType: String,
    val base64Data: String,
    val sizeBytes: Int
)

data class SessionChangesSummary(
    val additions: Int = 0,
    val deletions: Int = 0,
    val files: Int = 0
)

data class McpServerInfo(
    val id: String,
    val name: String,
    val status: String
)

@Serializable
data class PendingChatMessage(
    val id: String,
    val kind: String = "queued",
    val text: String,
    /** The host already gave it to the runtime: it can no longer be withdrawn and will run as its own turn. */
    val handedOff: Boolean = false
)

data class CompactionStatus(
    val isCompacting: Boolean = false,
    val detail: String = "",
    val preTokens: Long? = null,
    val postTokens: Long? = null,
    val summaryNotice: String? = null
)

enum class ConnectStepState {
    PENDING,
    ACTIVE,
    DONE
}

data class ConnectStepItem(
    val label: String,
    val detail: String = "",
    val state: ConnectStepState = ConnectStepState.PENDING
)

data class ConnectionProgress(
    val title: String = "",
    val steps: List<ConnectStepItem> = emptyList(),
    val startedAtMs: Long = 0L
) {
    val activeStepIndex: Int
        get() = steps.indexOfFirst { it.state == ConnectStepState.ACTIVE }

    val activeStep: ConnectStepItem?
        get() = steps.firstOrNull { it.state == ConnectStepState.ACTIVE }

    val completedCount: Int
        get() = steps.count { it.state == ConnectStepState.DONE }

    val fraction: Float
        get() {
            if (steps.isEmpty()) return 0f
            val base = completedCount.toFloat()
            val activeBonus = if (activeStepIndex >= 0) 0.35f else 0f
            return ((base + activeBonus) / steps.size.toFloat()).coerceIn(0.08f, 1f)
        }

    val summaryText: String
        get() {
            val active = activeStep ?: return title.ifBlank { "连接中..." }
            val idx = activeStepIndex + 1
            val suffix = if (active.detail.isNotBlank()) " · ${active.detail}" else ""
            return "($idx/${steps.size}) ${active.label}$suffix"
        }

    fun activateStep(index: Int, detail: String? = null): ConnectionProgress {
        if (steps.isEmpty()) return this
        val clamped = index.coerceIn(0, steps.lastIndex)
        val updated = steps.mapIndexed { i, item ->
            when {
                i < clamped -> item.copy(state = ConnectStepState.DONE, detail = "")
                i == clamped -> item.copy(
                    state = ConnectStepState.ACTIVE,
                    detail = detail ?: item.detail
                )
                else -> item.copy(state = ConnectStepState.PENDING)
            }
        }
        return copy(steps = updated)
    }

    fun updateActiveDetail(detail: String): ConnectionProgress {
        val idx = activeStepIndex
        if (idx < 0) return this
        val updated = steps.toMutableList()
        updated[idx] = updated[idx].copy(detail = detail)
        return copy(steps = updated)
    }
}

// --- P2: Mission Control Task Feed & Pins ---

@Serializable
data class TaskFeedConnectResponse(
    val url: String? = null,
    @SerialName("wps_endpoint") val wpsEndpoint: String? = null,
    @SerialName("access_token") val accessToken: String? = null,
    val subprotocol: String = "json.webpubsub.azure.v1",
    val group: String? = null,
    @SerialName("reconnect_in") val reconnectInMs: Long? = null
)

data class TaskFeedChangeEvent(
    val taskId: String,
    val state: String? = null,
    val updatedAt: String? = null,
    val archivedAt: String? = null,
    val latestSessionId: String? = null,
    val environmentId: String? = null
)

// --- P2: Remote Projects, Resources & Completions ---

data class RemoteProjectInfo(
    val id: String,
    val name: String,
    val path: String,
    val defaultBranch: String = "",
    val status: String = ""
)

data class RemoteResourceEntry(
    val name: String,
    val isDirectory: Boolean
)

data class RemoteFileContent(
    val uri: String,
    val displayName: String,
    val text: String? = null,
    val encoding: String = "utf-8",
    val contentType: String? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

data class ActiveClientInfo(
    val clientId: String,
    val displayName: String = ""
)

data class ChatCompletionItem(
    val insertText: String,
    val label: String,
    val detail: String = "",
    val displayKind: String = "",
    val rangeStart: Int? = null,
    val rangeEnd: Int? = null
)

// --- P2: Live Changeset Diff Viewer & Operations ---

data class ChangesetDescriptor(
    val label: String,
    val uriTemplate: String,
    val description: String = "",
    val changeKind: String = ""
)

sealed interface ChangesetContent {
    data class Reference(val uri: String, val nonce: String? = null) : ChangesetContent
    data class Inline(val text: String) : ChangesetContent
    data object Unavailable : ChangesetContent
}

data class ChangesetFileDiff(
    val id: String,
    val path: String,
    val diff: String = "",
    val diffError: String? = null,
    val beforeContent: ChangesetContent? = null,
    val afterContent: ChangesetContent? = null,
    val additions: Int = 0,
    val deletions: Int = 0,
    val reviewed: Boolean = false
)

data class ChangesetOperationInfo(
    val id: String,
    val label: String,
    val description: String = "",
    val status: String = "",
    val destructive: Boolean = false
)

data class ChangesetViewerState(
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    val uri: String = "",
    val label: String = "",
    val status: String = "",
    val files: List<ChangesetFileDiff> = emptyList(),
    val operations: List<ChangesetOperationInfo> = emptyList(),
    val busyOperationId: String? = null,
    val errorMessage: String? = null
)

