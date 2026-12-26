package io.github.rinceyuan.pilot.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import io.github.rinceyuan.pilot.crypto.TinkAeadTokenCipher
import io.github.rinceyuan.pilot.crypto.TokenCipher

class TokenStore internal constructor(
    private val prefs: SharedPreferences,
    private val cipher: TokenCipher?
) {
    constructor(context: Context) : this(
        prefs = context.getSharedPreferences("pilot_auth", Context.MODE_PRIVATE),
        cipher = TinkAeadTokenCipher.createAndroidKeystoreCipher(context)
    )

    private val snapshotJson = Json { ignoreUnknownKeys = true }

    var token: String?
        get() {
            memoryOnlyToken?.let { return it }
            val encrypted = prefs.getString(KEY_OAUTH_TOKEN_ENC, null)
            if (!encrypted.isNullOrBlank()) {
                val decrypted = cipher?.decrypt(encrypted)
                if (!decrypted.isNullOrBlank()) return decrypted
            }
            val legacyPlaintext = prefs.getString(KEY_OAUTH_TOKEN_LEGACY, null)
            if (!legacyPlaintext.isNullOrBlank()) {
                // Transparently migrate existing plaintext token to Tink Keystore encryption
                val reEncrypted = cipher?.encrypt(legacyPlaintext)
                if (!reEncrypted.isNullOrBlank()) {
                    prefs.edit {
                        putString(KEY_OAUTH_TOKEN_ENC, reEncrypted)
                        remove(KEY_OAUTH_TOKEN_LEGACY)
                    }
                }
                return legacyPlaintext
            }
            return null
        }
        set(value) {
            prefs.edit {
                writeTokenLocked(this, value)
            }
        }

    var login: String?
        get() = prefs.getString("user_login", null)
        set(value) {
            prefs.edit { putString("user_login", value) }
        }

    var displayName: String?
        get() = prefs.getString("user_name", null)
        set(value) {
            prefs.edit { putString("user_name", value) }
        }

    var clientId: String?
        get() = prefs.getString("auth_client_id", null)
        set(value) {
            prefs.edit { putString("auth_client_id", value) }
        }

    fun saveSession(token: String, user: GitHubUser, clientId: String) {
        prefs.edit {
            writeTokenLocked(this, token)
            putString("user_login", user.login)
            putString("user_name", user.name)
            putString("auth_client_id", clientId)
        }
    }

    private fun writeTokenLocked(editor: SharedPreferences.Editor, value: String?) {
        if (value.isNullOrBlank()) {
            memoryOnlyToken = null
            editor.remove(KEY_OAUTH_TOKEN_ENC)
            editor.remove(KEY_OAUTH_TOKEN_LEGACY)
            return
        }
        val encrypted = cipher?.encrypt(value)
        if (!encrypted.isNullOrBlank()) {
            memoryOnlyToken = null
            editor.putString(KEY_OAUTH_TOKEN_ENC, encrypted)
            editor.remove(KEY_OAUTH_TOKEN_LEGACY)
        } else {
            // Without a working Keystore the token used to be written in plaintext, silently and for good.
            // Keep it for this session only (the next start asks to log in again, or decrypts once Keystore works),
            // and drop the stored one so a previous account does not come back on the next start.
            memoryOnlyToken = value
            editor.remove(KEY_OAUTH_TOKEN_ENC)
            editor.remove(KEY_OAUTH_TOKEN_LEGACY)
        }
    }

    fun loadDashboardSnapshot(): DashboardSnapshot? {
        val raw = prefs.getString(KEY_DASHBOARD_SNAPSHOT, null) ?: return null
        if (raw.isBlank()) return null
        return runCatching { snapshotJson.decodeFromString<DashboardSnapshot>(raw) }.getOrNull()
    }

    fun saveDashboardSnapshot(
        environments: List<EnvironmentInfo>,
        sessions: List<SessionSummary>,
        pinnedTaskIds: Set<String>
    ) {
        // Strip HPKE public keys from cold-start cache so live attach always uses fresh keys
        val compactEnvs = environments.map { it.copy(encryptionKeys = emptyList()) }
        val content = DashboardSnapshot(
            environments = compactEnvs,
            sessions = sessions.take(60),
            pinnedTaskIds = pinnedTaskIds,
            savedAtEpochMs = 0L
        )
        runCatching {
            // Skip the disk write when nothing visible changed since the last save
            val fingerprint = snapshotJson.encodeToString(content).hashCode()
            if (fingerprint == lastDashboardSnapshotFingerprint) return@runCatching
            val encoded = snapshotJson.encodeToString(content.copy(savedAtEpochMs = System.currentTimeMillis()))
            prefs.edit { putString(KEY_DASHBOARD_SNAPSHOT, encoded) }
            lastDashboardSnapshotFingerprint = fingerprint
        }
    }

    @Volatile
    private var lastDashboardSnapshotFingerprint: Int? = null

    fun getDisposedSessions(): Map<String, String> {
        val raw = prefs.getString("disposed_sessions", null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val tab = line.indexOf('\t')
            if (tab > 0) {
                result[line.substring(0, tab)] = line.substring(tab + 1)
            } else {
                result[line] = ""
            }
        }
        return result
    }

    fun markSessionDisposed(sessionId: String, lastUpdatedAt: String?) {
        if (sessionId.isBlank()) return
        val map = getDisposedSessions().toMutableMap()
        map[sessionId] = lastUpdatedAt?.trim().orEmpty()
        // Keep bounded to the most recent 100 disposed sessions
        val trimmed = if (map.size > 100) {
            map.entries.toList().takeLast(100).associate { it.key to it.value }
        } else {
            map
        }
        saveDisposedSessions(trimmed)
    }

    fun unmarkDisposedSessions(sessionIds: Collection<String>) {
        if (sessionIds.isEmpty()) return
        val map = getDisposedSessions().toMutableMap()
        var changed = false
        for (id in sessionIds) {
            if (map.remove(id) != null) changed = true
        }
        if (changed) saveDisposedSessions(map)
    }

    private fun saveDisposedSessions(map: Map<String, String>) {
        val serialized = map.entries.joinToString("\n") { (id, ts) -> "$id\t$ts" }
        prefs.edit { putString("disposed_sessions", serialized) }
    }

    fun getQuickPhrases(): List<String> {
        val raw = prefs.getString("custom_quick_phrases", null)
        if (raw == null) return DEFAULT_QUICK_PHRASES
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
    }

    fun saveQuickPhrases(phrases: List<String>) {
        val cleaned = phrases
            .map { it.replace('\r', ' ').replace('\n', ' ').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(20)
        prefs.edit { putString("custom_quick_phrases", cleaned.joinToString("\n")) }
    }

    fun resetQuickPhrases(): List<String> {
        prefs.edit { remove("custom_quick_phrases") }
        return DEFAULT_QUICK_PHRASES
    }

    fun getLocalPinnedSessionIds(): Set<String> {
        return prefs.getStringSet("local_pinned_sessions", emptySet())?.toSet().orEmpty()
    }

    fun toggleLocalPinnedSession(sessionId: String): Set<String> {
        if (sessionId.isBlank()) return getLocalPinnedSessionIds()
        val next = getLocalPinnedSessionIds().toMutableSet()
        if (!next.add(sessionId)) {
            next.remove(sessionId)
        }
        prefs.edit { putStringSet("local_pinned_sessions", next) }
        return next
    }

    /** How many authenticated host sockets are kept for quick switching back (0 disables it). */
    fun getParkedConnectionLimit(): Int =
        prefs.getInt(KEY_PARKED_CONNECTION_LIMIT, DEFAULT_PARKED_CONNECTION_LIMIT).coerceIn(0, MAX_PARKED_CONNECTION_LIMIT)

    /** How long, in minutes, a parked host socket is kept before it is closed. */
    fun getParkedConnectionMinutes(): Int =
        prefs.getInt(KEY_PARKED_CONNECTION_MINUTES, DEFAULT_PARKED_CONNECTION_MINUTES).coerceIn(1, MAX_PARKED_CONNECTION_MINUTES)

    fun setParkedConnectionConfig(limit: Int, minutes: Int) {
        prefs.edit {
            putInt(KEY_PARKED_CONNECTION_LIMIT, limit.coerceIn(0, MAX_PARKED_CONNECTION_LIMIT))
            putInt(KEY_PARKED_CONNECTION_MINUTES, minutes.coerceIn(1, MAX_PARKED_CONNECTION_MINUTES))
        }
    }

    /** Whether a message sent while Copilot is running steers the current turn (default) or waits in the queue. */
    fun isSteerByDefault(): Boolean = prefs.getBoolean(KEY_STEER_BY_DEFAULT, true)

    fun setSteerByDefault(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_STEER_BY_DEFAULT, enabled) }
    }

    /** Last mode chosen in the "New remote session" dialog (`interactive`, `plan`, or `autopilot`). */
    fun getLastCreateSessionMode(): String {
        val saved = prefs.getString(KEY_LAST_CREATE_SESSION_MODE, null)
        return if (saved in VALID_CREATE_SESSION_MODES) saved!! else "interactive"
    }

    fun setLastCreateSessionMode(mode: String) {
        if (mode in VALID_CREATE_SESSION_MODES) {
            prefs.edit { putString(KEY_LAST_CREATE_SESSION_MODE, mode) }
        }
    }

    fun isBatteryPromptDismissed(): Boolean {
        return prefs.getBoolean("battery_prompt_dismissed", false)
    }

    fun dismissBatteryPrompt() {
        prefs.edit { putBoolean("battery_prompt_dismissed", true) }
    }

    fun getOversizedChatUris(): Set<String> {
        return prefs.getStringSet(KEY_OVERSIZED_CHAT_URIS, emptySet())?.toSet().orEmpty()
    }

    /** Chats whose snapshot provably exceeds the relay limit (a measured relay drop), not just slow ones. */
    fun getDefinitiveOversizedChatUris(): Set<String> =
        prefs.getStringSet(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS, emptySet())?.toSet().orEmpty()

    fun markOversizedChatUri(chatUri: String, definitive: Boolean = false) {
        val clean = chatUri.trim()
        if (clean.isBlank()) return
        val next = LinkedHashSet<String>()
        next.add(clean)
        next.addAll(getOversizedChatUris())
        val capped = next.take(50).toSet()
        prefs.edit {
            putStringSet(KEY_OVERSIZED_CHAT_URIS, capped)
            if (definitive) {
                val defNext = (listOf(clean) + getDefinitiveOversizedChatUris()).distinct().take(50).toSet()
                putStringSet(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS, defNext)
            }
        }
    }

    fun unmarkOversizedChatUri(chatUri: String) {
        val clean = chatUri.trim()
        if (clean.isBlank()) return
        val current = getOversizedChatUris()
        val definitive = getDefinitiveOversizedChatUris()
        if (clean !in current && clean !in definitive) return
        val next = current - clean
        val defNext = definitive - clean
        prefs.edit {
            if (next.isEmpty()) remove(KEY_OVERSIZED_CHAT_URIS)
            else putStringSet(KEY_OVERSIZED_CHAT_URIS, next)
            if (defNext.isEmpty()) remove(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS)
            else putStringSet(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS, defNext)
        }
    }

    /**
     * Session / task IDs hidden locally after delete or archive. Delete tombstones are permanent;
     * archive tombstones expire after [ARCHIVE_TOMBSTONE_TTL_MS] so a task unarchived elsewhere
     * (web / CLI) reappears once the server-side task list reflects it.
     */
    fun getDeletedSessionKeys(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val result = HashSet<String>()
        // Legacy v1 entries (plain IDs) were only ever written by delete
        prefs.getStringSet(KEY_DELETED_SESSION_KEYS, emptySet())?.let { result.addAll(it) }
        val entries = prefs.getStringSet(KEY_REMOVED_SESSION_ENTRIES, emptySet()).orEmpty()
        for (raw in entries) {
            val entry = parseRemovedSessionEntry(raw) ?: continue
            if (isRemovedEntryActive(entry, nowMs)) result += entry.key
        }
        return result
    }

    fun markSessionDeleted(sessionId: String, taskId: String?) {
        markSessionRemoved(sessionId, taskId, REMOVED_KIND_DELETE)
    }

    fun markSessionArchived(sessionId: String, taskId: String?) {
        markSessionRemoved(sessionId, taskId, REMOVED_KIND_ARCHIVE)
    }

    private fun markSessionRemoved(sessionId: String, taskId: String?, kind: String) {
        val nowMs = System.currentTimeMillis()
        val keys = listOfNotNull(
            sessionId.trim().takeIf { it.isNotEmpty() },
            taskId?.trim()?.takeIf { it.isNotEmpty() }
        )
        if (keys.isEmpty()) return
        val existing = prefs.getStringSet(KEY_REMOVED_SESSION_ENTRIES, emptySet()).orEmpty()
            .mapNotNull { parseRemovedSessionEntry(it) }
            .filter { isRemovedEntryActive(it, nowMs) && it.key !in keys }
        val fresh = keys.map { RemovedSessionEntry(kind = kind, atMs = nowMs, key = it) }
        // Separate caps: a burst of archives must not evict "permanent" delete tombstones.
        val (deletes, archives) = (fresh + existing).sortedByDescending { it.atMs }
            .partition { it.kind == REMOVED_KIND_DELETE }
        val next = (deletes.take(MAX_DELETE_TOMBSTONES) + archives.take(MAX_DELETED_SESSION_KEYS))
            .map { formatRemovedSessionEntry(it) }
            .toSet()
        prefs.edit { putStringSet(KEY_REMOVED_SESSION_ENTRIES, next) }
    }

    /** Session ids the cloud API answered 404 for, mapped to the epoch ms until which lookups are skipped. */
    fun getCloudLookupBackoff(nowMs: Long = System.currentTimeMillis()): Map<String, Long> =
        prefs.getStringSet(KEY_CLOUD_LOOKUP_BACKOFF, emptySet()).orEmpty().mapNotNull { entry ->
            val id = entry.substringBefore('|')
            val until = entry.substringAfter('|', "").toLongOrNull() ?: return@mapNotNull null
            if (id.isNotBlank() && until > nowMs) id to until else null
        }.toMap()

    fun setCloudLookupBackoff(entries: Map<String, Long>, nowMs: Long = System.currentTimeMillis()) {
        val live = entries.filter { (id, until) -> id.isNotBlank() && until > nowMs }
            .entries.sortedByDescending { it.value }.take(100)
            .mapTo(LinkedHashSet()) { "${it.key}|${it.value}" }
        prefs.edit {
            if (live.isEmpty()) remove(KEY_CLOUD_LOOKUP_BACKOFF) else putStringSet(KEY_CLOUD_LOOKUP_BACKOFF, live)
        }
    }

    fun clearCacheOnly() {
        lastDashboardSnapshotFingerprint = null
        prefs.edit {
            remove(KEY_DASHBOARD_SNAPSHOT)
            remove(KEY_OVERSIZED_CHAT_URIS)
            remove(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS)
            remove(KEY_CLOUD_LOOKUP_BACKOFF)
            remove("disposed_sessions")
        }
    }

    fun getRecentDirectories(): Map<String, List<String>> {
        val raw = prefs.getString(KEY_RECENT_DIRECTORIES, null) ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            snapshotJson.decodeFromString<Map<String, List<String>>>(raw)
        }.getOrDefault(emptyMap())
    }

    fun recordRecentDirectory(envId: String, directory: String): Map<String, List<String>> {
        return recordRecentDirectories(envId, listOf(directory))
    }

    fun recordRecentDirectories(envId: String, directories: Collection<String>): Map<String, List<String>> {
        val cleanEnvId = envId.trim()
        if (cleanEnvId.isBlank() || directories.isEmpty()) return getRecentDirectories()
        val cleanedInputs = directories.mapNotNull { normalizeDirectoryForStorage(it) }
        if (cleanedInputs.isEmpty()) return getRecentDirectories()

        val current = getRecentDirectories().toMutableMap()
        val existing = current[cleanEnvId].orEmpty()
        val merged = mergeUniqueDirectories(cleanedInputs + existing).take(MAX_RECENT_DIRS_PER_HOST)
        if (merged == existing) return current

        // Re-insert to keep recently updated hosts bounded
        current.remove(cleanEnvId)
        current[cleanEnvId] = merged
        val bounded = if (current.size > MAX_RECENT_DIR_HOSTS) {
            current.entries.toList().takeLast(MAX_RECENT_DIR_HOSTS).associate { it.key to it.value }
        } else {
            current
        }
        runCatching {
            prefs.edit { putString(KEY_RECENT_DIRECTORIES, snapshotJson.encodeToString(bounded)) }
        }
        return bounded
    }

    fun clear() {
        memoryOnlyToken = null
        lastDashboardSnapshotFingerprint = null
        prefs.edit { clear() }
    }

    companion object {
        /**
         * A token that could not be encrypted (Keystore unavailable) lives for this process only, never in plaintext.
         * Process-wide: a TokenStore belongs to one ViewModel, and a recreated activity must not ask to log in again.
         */
        @Volatile internal var memoryOnlyToken: String? = null

        internal const val KEY_OAUTH_TOKEN_ENC = "oauth_token_enc"
        internal const val KEY_OAUTH_TOKEN_LEGACY = "oauth_token"
        internal const val KEY_DASHBOARD_SNAPSHOT = "dashboard_snapshot_v1"
        internal const val KEY_OVERSIZED_CHAT_URIS = "oversized_chat_uris_v1"
        internal const val KEY_DEFINITIVE_OVERSIZED_CHAT_URIS = "oversized_chat_uris_definitive_v1"
        internal const val KEY_CLOUD_LOOKUP_BACKOFF = "cloud_lookup_backoff_v1"
        internal const val KEY_PARKED_CONNECTION_LIMIT = "parked_connection_limit_v1"
        internal const val KEY_STEER_BY_DEFAULT = "steer_by_default_v1"
        internal const val KEY_LAST_CREATE_SESSION_MODE = "last_create_session_mode_v1"
        private val VALID_CREATE_SESSION_MODES = setOf("interactive", "plan", "autopilot")
        internal const val KEY_PARKED_CONNECTION_MINUTES = "parked_connection_minutes_v1"
        /** Defaults chosen by replaying device usage logs (see AhpSessionClient.ParkedConnection). */
        const val DEFAULT_PARKED_CONNECTION_LIMIT = 2
        const val DEFAULT_PARKED_CONNECTION_MINUTES = 30
        const val MAX_PARKED_CONNECTION_LIMIT = 8
        const val MAX_PARKED_CONNECTION_MINUTES = 120
        internal const val KEY_DELETED_SESSION_KEYS = "deleted_session_keys_v1"
        internal const val KEY_REMOVED_SESSION_ENTRIES = "removed_session_entries_v2"
        internal const val KEY_RECENT_DIRECTORIES = "recent_working_directories_v1"
        private const val MAX_DELETED_SESSION_KEYS = 200
        private const val MAX_DELETE_TOMBSTONES = 2000
        internal const val REMOVED_KIND_DELETE = "delete"
        internal const val REMOVED_KIND_ARCHIVE = "archive"
        internal const val ARCHIVE_TOMBSTONE_TTL_MS = 30 * 60 * 1000L

        internal data class RemovedSessionEntry(val kind: String, val atMs: Long, val key: String)

        internal fun formatRemovedSessionEntry(entry: RemovedSessionEntry): String =
            "${entry.kind}|${entry.atMs}|${entry.key}"

        internal fun parseRemovedSessionEntry(raw: String): RemovedSessionEntry? {
            val parts = raw.split('|', limit = 3)
            if (parts.size != 3) return null
            val atMs = parts[1].toLongOrNull() ?: return null
            val key = parts[2].takeIf { it.isNotBlank() } ?: return null
            return RemovedSessionEntry(kind = parts[0], atMs = atMs, key = key)
        }

        internal fun isRemovedEntryActive(entry: RemovedSessionEntry, nowMs: Long): Boolean =
            entry.kind != REMOVED_KIND_ARCHIVE || nowMs - entry.atMs <= ARCHIVE_TOMBSTONE_TTL_MS
        private const val MAX_RECENT_DIRS_PER_HOST = 15
        private const val MAX_RECENT_DIR_HOSTS = 20
        val DEFAULT_QUICK_PHRASES = listOf("确认", "暂停", "继续", "排查下有没有bug")

        internal fun normalizeDirectoryForStorage(raw: String?): String? {
            val rawTrimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val trimmed = when {
                rawTrimmed.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> "\\\\" + rawTrimmed.substring(8)
                rawTrimmed.startsWith("//?/UNC/", ignoreCase = true) -> "\\\\" + rawTrimmed.substring(8)
                rawTrimmed.startsWith("\\\\?\\") -> rawTrimmed.substring(4)
                rawTrimmed.startsWith("//?/") -> rawTrimmed.substring(4)
                else -> rawTrimmed
            }.trim().ifBlank { return null }
            // Preserve root "/" and Windows drive root "C:\"
            if (trimmed == "/") return "/"
            if (trimmed.length == 3 && trimmed[0].isLetter() && trimmed[1] == ':' && (trimmed[2] == '\\' || trimmed[2] == '/')) {
                return "${trimmed[0].uppercaseChar()}:\\"
            }
            return trimmed.trimEnd('/', '\\').ifBlank { trimmed }
        }

        internal fun directoryDedupKey(path: String): String {
            val normalized = normalizeDirectoryForStorage(path) ?: return ""
            val isWindowsPath = normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':'
            return if (isWindowsPath) {
                normalized.replace('/', '\\').lowercase()
            } else {
                normalized
            }
        }

        internal fun mergeUniqueDirectories(paths: Iterable<String>): List<String> {
            val seen = HashSet<String>()
            val result = ArrayList<String>()
            for (raw in paths) {
                val normalized = normalizeDirectoryForStorage(raw) ?: continue
                if (seen.add(directoryDedupKey(normalized))) {
                    result.add(normalized)
                }
            }
            return result
        }
    }
}
