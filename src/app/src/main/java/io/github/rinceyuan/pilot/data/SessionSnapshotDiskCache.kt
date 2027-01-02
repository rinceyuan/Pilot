package io.github.rinceyuan.pilot.data

import android.content.Context
import android.util.Log
import io.github.rinceyuan.pilot.crypto.TinkAeadTokenCipher
import io.github.rinceyuan.pilot.crypto.TokenCipher
import io.github.rinceyuan.pilot.network.CachedSessionSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Encrypted, strictly bounded disk cache for recent session snapshots (`noBackupFilesDir`).
 *
 * Security & size guarantees:
 * - Fail-closed: if [cipher] is unavailable, nothing is written to disk (never stores plaintext).
 * - Uses domain-separated AAD (`session_snapshot_cache:v1`) backed by Android Keystore Tink AES-256-GCM.
 * - Stores files under `noBackupFilesDir` with SHA-256 hashed filenames so URIs do not leak on disk.
 * - Truncates turns (max [maxTurnsPerSession]), markdown/reasoning text, and tool call payloads before
 *   encryption, and enforces both [maxSessions] LRU and [maxTotalDiskBytes] hard caps.
 */
class SessionSnapshotDiskCache internal constructor(
    private val cacheDir: File,
    private val cipher: TokenCipher?,
    private val maxSessions: Int = MAX_DISK_SESSIONS,
    private val maxTurnsPerSession: Int = MAX_DISK_TURNS_PER_SESSION,
    private val maxToolFieldChars: Int = MAX_TOOL_FIELD_CHARS,
    private val maxMarkdownChars: Int = MAX_MARKDOWN_CHARS,
    private val maxTotalDiskBytes: Long = MAX_TOTAL_DISK_BYTES,
    private val maxSingleFileBytes: Long = MAX_SINGLE_FILE_BYTES
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    // Encoding and encrypting run outside [lock]; a save that started before clearAll() / evict() must not
    // write the transcript back afterwards (logout wiped it, then the in-flight save restored it).
    private var clearGeneration = 0L
    private val evictGeneration = HashMap<String, Long>()
    // Saves run concurrently on a pool: a big save requested first can finish last. Each request gets a ticket;
    // the file keeps the newest request's copy (e.g. a dropped replay seq must not be written back by an older save).
    private var nextTicket = 0L
    private val writtenTicket = HashMap<String, Long>()

    internal data class WriteGeneration(val clear: Long, val evict: Long, val ticket: Long)

    /** Capture synchronously when the save is requested; the save itself runs later on a pool thread. */
    internal fun writeGeneration(sessionUri: String): WriteGeneration = synchronized(lock) {
        WriteGeneration(clearGeneration, evictGeneration[sessionUri] ?: 0L, ++nextTicket)
    }

    internal fun save(
        snapshot: CachedSessionSnapshot,
        generation: WriteGeneration = writeGeneration(snapshot.sessionUri)
    ) {
        val activeCipher = cipher ?: return // Fail-closed: never persist plaintext transcripts
        if (snapshot.sessionUri.isBlank() || snapshot.turns.isEmpty()) return
        val startClearGen = generation.clear
        val startEvictGen = generation.evict

        // Agentic chats with many large tool calls overflow the file cap at full fidelity; shrink tool payloads
        // and the turn count instead of dropping the snapshot (a missing one forces a full multi-MB resubscribe).
        // Replay applies only new actions on top of the cached turns, so the text the user reads (markdown) keeps
        // its normal limit; the last resort also cuts it and is therefore stored as a display-only preview.
        val levels = listOf(
            Triple(maxTurnsPerSession, maxToolFieldChars, maxMarkdownChars),
            Triple(maxTurnsPerSession, minOf(maxToolFieldChars, 1_024), maxMarkdownChars),
            Triple(minOf(maxTurnsPerSession, 12), minOf(maxToolFieldChars, 256), maxMarkdownChars),
            // Fewer turns still keep the seq: replay only needs the latest ones (cloud history brings the rest).
            // Device: two long chats fell through to the preview, lost their seq and re-downloaded in full (~5.5 s)
            // on every open.
            Triple(minOf(maxTurnsPerSession, 6), minOf(maxToolFieldChars, 256), maxMarkdownChars),
            Triple(minOf(maxTurnsPerSession, 3), minOf(maxToolFieldChars, 128), maxMarkdownChars),
            Triple(minOf(maxTurnsPerSession, 4), minOf(maxToolFieldChars, 128), minOf(maxMarkdownChars, 2_048))
        ).distinct()
        var bytes: ByteArray? = null
        for ((index, level) in levels.withIndex()) {
            val (turns, toolChars, mdChars) = level
            val previewOnly = index == levels.lastIndex && index > 0
            val dto = toDiskDto(snapshot, turns, toolChars, mdChars)
                // Marked trimmed too: with few turns nothing else showed the cut, and a saved cloud history (no seq to
                // drop) was reused as the chat's full history with its answers cut off.
                .let { if (previewOnly) it.copy(lastServerSeq = 0L, completeAtMs = 0L, turnsNextCursor = TRIMMED_HISTORY_CURSOR) else it }
            val plaintext = runCatching { json.encodeToString(dto) }
                .getOrNull() ?: return
            val encrypted = activeCipher.encrypt(plaintext) ?: return
            val candidate = encrypted.toByteArray(Charsets.UTF_8)
            if (candidate.size.toLong() <= maxSingleFileBytes) {
                bytes = candidate
                break
            }
        }
        if (bytes == null) return

        synchronized(lock) {
            if (clearGeneration != startClearGen || (evictGeneration[snapshot.sessionUri] ?: 0L) != startEvictGen) return
            if ((writtenTicket[snapshot.sessionUri] ?: 0L) > generation.ticket) return
            writtenTicket[snapshot.sessionUri] = generation.ticket
            runCatching {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val target = fileForSession(snapshot.sessionUri)
                val tmp = File(cacheDir, "${target.name}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                    tmp.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                enforceDiskBudgetLocked(keep = target)
            }.onFailure { err ->
                runCatching { Log.w(TAG, "Failed to persist session snapshot: ${err.message}") }
            }
        }
    }

    internal fun load(sessionUri: String?): CachedSessionSnapshot? {
        val activeCipher = cipher ?: return null
        val cleanUri = sessionUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val encrypted = synchronized(lock) {
            val file = fileForSession(cleanUri)
            if (!file.isFile) return@synchronized null
            val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            if (content.isNullOrBlank()) {
                runCatching { file.delete() }
                return@synchronized null
            }
            file.setLastModified(System.currentTimeMillis())
            content
        } ?: return null

        val plaintext = activeCipher.decrypt(encrypted)
        if (plaintext.isNullOrBlank()) {
            // Corrupt or key-rotated entry: delete cleanly so it self-heals on next save.
            evict(cleanUri)
            return null
        }
        val dto = runCatching { json.decodeFromString<PersistedSessionSnapshotDto>(plaintext) }
            .getOrNull()
        if (dto == null || dto.sessionUri != cleanUri) {
            evict(cleanUri)
            return null
        }
        return fromDiskDto(dto)
    }

    fun evict(sessionUri: String?) {
        val cleanUri = sessionUri?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            evictGeneration[cleanUri] = (evictGeneration[cleanUri] ?: 0L) + 1
            runCatching {
                val target = fileForSession(cleanUri)
                if (target.exists()) target.delete()
                val tmp = File(cacheDir, "${target.name}.tmp")
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            clearGeneration++
            evictGeneration.clear()
            runCatching {
                cacheDir.listFiles()?.forEach { file ->
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun enforceDiskBudgetLocked(keep: File) {
        // The file just written goes last whatever its time: saved within the same millisecond as an older one (a
        // burst of saves), it could sort first and be deleted in place of the older.
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(FILE_EXT) }
            ?.sortedWith(compareBy<File> { it == keep }.thenBy { it.lastModified() })
            ?.toMutableList()
            ?: return

        while (files.size > maxSessions) {
            val oldest = files.removeAt(0)
            runCatching { oldest.delete() }
        }
        var totalBytes = files.sumOf { it.length() }
        while (totalBytes > maxTotalDiskBytes && files.isNotEmpty()) {
            val oldest = files.removeAt(0)
            totalBytes -= oldest.length()
            runCatching { oldest.delete() }
        }
    }

    private fun fileForSession(sessionUri: String): File =
        File(cacheDir, "${sha256Hex(sessionUri)}$FILE_EXT")

    private fun toDiskDto(
        snapshot: CachedSessionSnapshot,
        maxTurns: Int,
        maxToolChars: Int,
        maxMdChars: Int
    ): PersistedSessionSnapshotDto {
        val trimmedTurns = snapshot.turns.takeLast(maxTurns).map { turn ->
            PersistedChatTurnDto(
                id = turn.id,
                startedAt = turn.startedAt,
                userText = truncateText(turn.userText, maxMdChars),
                modelId = turn.modelId,
                modelReasoningEffort = turn.modelReasoningEffort,
                modelContextTier = turn.modelContextTier,
                modelProviderId = turn.modelProviderId,
                parts = turn.parts.mapNotNull { part -> toDiskPartDto(part, maxToolChars, maxMdChars) },
                state = turn.state,
                durationMs = turn.durationMs,
                isInternal = turn.isInternal,
                attachmentLabels = turn.attachmentLabels.take(10),
                isActive = turn.isActive,
                isResumable = turn.isResumable
            )
        }
        return PersistedSessionSnapshotDto(
            version = SCHEMA_VERSION,
            sessionUri = snapshot.sessionUri,
            chatUri = snapshot.chatUri,
            envId = snapshot.envId,
            environmentName = snapshot.environmentName,
            sessionTitle = snapshot.sessionTitle,
            workingDirectory = snapshot.workingDirectory,
            turns = trimmedTurns,
            pendingMessages = snapshot.pendingMessages,
            // Dropped turns cannot come back through replay, and the host cursor points before the original
            // oldest turn; mark the history as trimmed so "load older" reloads it in full instead.
            turnsNextCursor = if (snapshot.turns.size > maxTurns) TRIMMED_HISTORY_CURSOR else snapshot.turnsNextCursor,
            selectedModelId = snapshot.selectedModelId,
            selectedReasoningEffort = snapshot.selectedReasoningEffort,
            selectedContextTier = snapshot.selectedContextTier,
            selectedProviderId = snapshot.selectedProviderId,
            sessionMode = snapshot.sessionMode,
            approvalMode = snapshot.approvalMode,
            effectiveApprovalMode = snapshot.effectiveApprovalMode,
            isOversizedWithoutHistory = snapshot.isOversizedWithoutHistory,
            lastServerSeq = snapshot.lastServerSeq,
            cachedAtMs = snapshot.cachedAtMs,
            completeAtMs = snapshot.completeAtMs
        )
    }

    private fun toDiskPartDto(part: ChatPart, maxToolChars: Int, maxMdChars: Int): PersistedChatPartDto? = when (part) {
        is ChatPart.Markdown -> PersistedChatPartDto(
            kind = "markdown",
            id = part.id,
            content = truncateText(part.content, maxMdChars)
        )
        is ChatPart.Reasoning -> PersistedChatPartDto(
            kind = "reasoning",
            id = part.id,
            content = truncateText(part.content, maxMdChars)
        )
        is ChatPart.ToolCall -> PersistedChatPartDto(
            kind = "tool",
            id = part.id,
            toolName = part.toolName,
            displayName = part.displayName,
            intention = truncateText(part.intention, 512),
            input = truncateText(part.input, maxToolChars),
            output = truncateText(part.output, maxToolChars),
            // The output is cut here; its resource link is what still loads it in full ("加载完整输出").
            outputResourceUri = part.outputResourceUri,
            outputSizeHint = part.outputSizeHint,
            inlineDiff = truncateText(part.inlineDiff, maxToolChars),
            subagentSummary = truncateText(part.subagentSummary, maxToolChars),
            status = part.status.name,
            confirmationTitle = part.confirmationTitle,
            confirmationOptions = part.confirmationOptions,
            authDescription = part.authDescription,
            resultFailed = part.resultFailed
        )
        // A hot replay after a restart only brings actions after the cached seq: a question asked before it
        // (and its answer state) comes from here or not at all.
        is ChatPart.InputRequest -> PersistedChatPartDto(kind = "input", id = part.id, request = part.request)
    }

    private fun fromDiskDto(dto: PersistedSessionSnapshotDto): CachedSessionSnapshot {
        val turns = dto.turns.map { t ->
            ChatTurn(
                id = t.id,
                startedAt = t.startedAt,
                userText = t.userText,
                modelId = t.modelId,
                modelReasoningEffort = t.modelReasoningEffort,
                modelContextTier = t.modelContextTier,
                modelProviderId = t.modelProviderId,
                parts = t.parts.mapNotNull { p -> fromDiskPartDto(p) },
                // A turn running when the snapshot was taken is still running as far as replay from its seq knows:
                // restoring it as finished made the next message a turnStarted the host refused ("already active").
                // Preview-only snapshots (seq 0) are replaced by a full snapshot, which carries the truth.
                isActive = t.isActive && dto.lastServerSeq > 0L,
                state = t.state,
                durationMs = t.durationMs,
                isInternal = t.isInternal,
                attachmentLabels = t.attachmentLabels,
                isResumable = t.isResumable
            )
        }
        return CachedSessionSnapshot(
            sessionUri = dto.sessionUri,
            chatUri = dto.chatUri,
            envId = dto.envId,
            environmentName = dto.environmentName,
            sessionTitle = dto.sessionTitle,
            workingDirectory = dto.workingDirectory,
            turns = turns,
            turnsNextCursor = dto.turnsNextCursor,
            pendingMessages = dto.pendingMessages,
            selectedModelId = dto.selectedModelId,
            selectedReasoningEffort = dto.selectedReasoningEffort,
            selectedContextTier = dto.selectedContextTier,
            selectedProviderId = dto.selectedProviderId,
            sessionMode = dto.sessionMode,
            approvalMode = dto.approvalMode,
            effectiveApprovalMode = dto.effectiveApprovalMode,
            usageInfo = null,
            autoModeResolution = null,
            checkpoints = emptyList(),
            githubReferences = emptyList(),
            changes = null,
            changesets = emptyList(),
            mcpServers = emptyList(),
            isOversizedWithoutHistory = dto.isOversizedWithoutHistory,
            lastServerSeq = dto.lastServerSeq,
            cachedAtMs = dto.cachedAtMs,
            completeAtMs = dto.completeAtMs.takeIf { it > 0L }
                ?: if (dto.lastServerSeq > 0L && dto.turns.none { it.isActive }) dto.cachedAtMs else 0L
        )
    }

    private fun fromDiskPartDto(p: PersistedChatPartDto): ChatPart? = when (p.kind) {
        "markdown" -> ChatPart.Markdown(id = p.id, content = p.content)
        "reasoning" -> ChatPart.Reasoning(id = p.id, content = p.content)
        "tool" -> {
            val status = runCatching { ToolCallStatus.valueOf(p.status) }.getOrDefault(ToolCallStatus.COMPLETED)
            ChatPart.ToolCall(
                id = p.id,
                toolName = p.toolName,
                displayName = p.displayName.ifBlank { p.toolName },
                intention = p.intention,
                input = p.input,
                output = p.output,
                outputResourceUri = p.outputResourceUri,
                outputSizeHint = p.outputSizeHint,
                inlineDiff = p.inlineDiff,
                subagentSummary = p.subagentSummary,
                status = status,
                confirmationTitle = p.confirmationTitle,
                confirmationOptions = p.confirmationOptions,
                authDescription = p.authDescription,
                resultFailed = p.resultFailed
            )
        }
        "input" -> p.request?.let { ChatPart.InputRequest(id = p.id, request = it) }
        else -> null
    }

    companion object {
        private const val TAG = "SessionDiskCache"
        private const val DIR_NAME = "session_snapshots_v1"
        private const val FILE_EXT = ".enc"
        private const val SCHEMA_VERSION = 1
        // A snapshot file is 0.7-1 MB for a busy agentic chat: 5 MB / 8 kept only ~6 of the ~20 live sessions, and
        // reopening an evicted long chat meant a full 39-chunk download (device: 20-23 s instead of ~2 s).
        internal const val MAX_DISK_SESSIONS = 32
        internal const val MAX_DISK_TURNS_PER_SESSION = 25
        internal const val MAX_TOOL_FIELD_CHARS = 4_096
        internal const val MAX_MARKDOWN_CHARS = 16_384
        internal const val MAX_TOTAL_DISK_BYTES = 32L * 1024L * 1024L
        internal const val MAX_SINGLE_FILE_BYTES = 1024L * 1024L
        private const val TRUNCATION_SUFFIX = "\n… (cached preview truncated)"
        internal val CACHE_AAD: ByteArray =
            "io.github.rinceyuan.pilot:session_snapshot_cache:v1".toByteArray(Charsets.UTF_8)

        /** Saved cloud histories (newest 80 turns) of lightweight chats; a separate store and key domain. */
        fun createCloudHistory(context: Context): SessionSnapshotDiskCache {
            val appCtx = context.applicationContext
            val dir = File(appCtx.noBackupFilesDir, "cloud_history_v1")
            val cipher = TinkAeadTokenCipher.createAndroidKeystoreCipher(
                appCtx, "io.github.rinceyuan.pilot:cloud_history_cache:v1".toByteArray(Charsets.UTF_8)
            )
            return SessionSnapshotDiskCache(
                cacheDir = dir,
                cipher = cipher,
                maxSessions = 12,
                maxTurnsPerSession = 80,
                maxTotalDiskBytes = 24L * 1024L * 1024L,
                maxSingleFileBytes = 3L * 1024L * 1024L
            )
        }

        fun create(context: Context): SessionSnapshotDiskCache {
            val appCtx = context.applicationContext
            val dir = File(appCtx.noBackupFilesDir, DIR_NAME)
            val cipher = TinkAeadTokenCipher.createAndroidKeystoreCipher(appCtx, CACHE_AAD)
            return SessionSnapshotDiskCache(cacheDir = dir, cipher = cipher)
        }

        internal fun truncateText(text: String, maxChars: Int): String {
            if (text.length <= maxChars) return text
            var keep = (maxChars - TRUNCATION_SUFFIX.length).coerceAtLeast(0)
            // Never between the two halves of an emoji: the lone half was saved as "?" (UTF-8 has no code for it).
            if (keep > 0 && text[keep - 1].isHighSurrogate() && text[keep].isLowSurrogate()) keep--
            return text.substring(0, keep) + TRUNCATION_SUFFIX
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

@Serializable
internal data class PersistedSessionSnapshotDto(
    val version: Int = 1,
    val sessionUri: String,
    val chatUri: String? = null,
    val envId: String? = null,
    val environmentName: String = "",
    val sessionTitle: String = "",
    val workingDirectory: String = "",
    val turns: List<PersistedChatTurnDto> = emptyList(),
    val pendingMessages: List<PendingChatMessage> = emptyList(),
    val turnsNextCursor: String? = null,
    val selectedModelId: String? = null,
    val selectedReasoningEffort: String? = null,
    val selectedContextTier: String? = null,
    val selectedProviderId: String? = null,
    val sessionMode: String = "",
    val approvalMode: String = "",
    val effectiveApprovalMode: String = "",
    val isOversizedWithoutHistory: Boolean = false,
    val lastServerSeq: Long = 0L,
    val cachedAtMs: Long = 0L,
    val completeAtMs: Long = 0L
)

@Serializable
internal data class PersistedChatTurnDto(
    val id: String,
    val startedAt: String? = null,
    val userText: String = "",
    val modelId: String? = null,
    val modelReasoningEffort: String? = null,
    val modelContextTier: String? = null,
    val modelProviderId: String? = null,
    val parts: List<PersistedChatPartDto> = emptyList(),
    val state: String? = null,
    val durationMs: Long? = null,
    val isInternal: Boolean = false,
    val attachmentLabels: List<String> = emptyList(),
    val isActive: Boolean = false,
    val isResumable: Boolean = false
)

@Serializable
internal data class PersistedChatPartDto(
    val kind: String,
    val id: String,
    val content: String = "",
    val toolName: String = "",
    val displayName: String = "",
    val intention: String = "",
    val input: String = "",
    val output: String = "",
    val outputResourceUri: String? = null,
    val outputSizeHint: Long? = null,
    val inlineDiff: String = "",
    val subagentSummary: String = "",
    val status: String = "",
    val confirmationTitle: String = "",
    val confirmationOptions: List<ToolConfirmationOption> = emptyList(),
    val authDescription: String = "",
    val resultFailed: Boolean = false,
    val request: ChatInputRequest? = null
)

/** turnsNextCursor of a cached snapshot whose oldest turns were trimmed; never sent to the host. */
const val TRIMMED_HISTORY_CURSOR = "pilot:trimmed-history"
