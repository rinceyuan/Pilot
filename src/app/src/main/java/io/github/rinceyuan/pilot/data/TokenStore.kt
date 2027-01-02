package io.github.rinceyuan.pilot.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import io.github.rinceyuan.pilot.crypto.TinkAeadTokenCipher
import io.github.rinceyuan.pilot.crypto.TokenCipher
import io.github.rinceyuan.pilot.ui.EyeComfortConfig
import io.github.rinceyuan.pilot.ui.EyeComfortLevel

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
            // Skip the disk write when nothing visible changed since the last save, and that save is still the one
            // stored: the background worker's store (another instance) writes its own snapshot in between, and a
            // skipped save left the worker's version there for the next cold start.
            val fingerprint = snapshotJson.encodeToString(content).hashCode()
            val last = lastDashboardSnapshot
            if (last != null && fingerprint == last.first && prefs.getString(KEY_DASHBOARD_SNAPSHOT, null) == last.second) {
                return@runCatching
            }
            val encoded = snapshotJson.encodeToString(content.copy(savedAtEpochMs = System.currentTimeMillis()))
            prefs.edit { putString(KEY_DASHBOARD_SNAPSHOT, encoded) }
            lastDashboardSnapshot = fingerprint to encoded
        }
    }

    /** Fingerprint of the last saved content and the exact string written for it. */
    @Volatile
    private var lastDashboardSnapshot: Pair<Int, String>? = null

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

    /** Phrases (lowercase) the user removed from the learned ones: never suggested again. */
    var hiddenLearnedPhrases: Set<String>
        get() = prefs.getString("hidden_learned_phrases_v1", null)
            ?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        // The newest 200: callers append the one just hidden, which take(200) dropped once 200 were kept.
        set(value) = prefs.edit { putString("hidden_learned_phrases_v1", value.toList().takeLast(200).joinToString("\n")) }

    fun resetQuickPhrases(): List<String> {
        prefs.edit { remove("custom_quick_phrases") }
        return DEFAULT_QUICK_PHRASES
    }

    fun getAllSessionQuickPhrases(): Map<String, List<String>> {
        val raw = prefs.getString("session_quick_phrases_v1", null) ?: return emptyMap()
        return runCatching {
            val decoded = snapshotJson.decodeFromString<Map<String, List<String>>>(raw)
            val out = LinkedHashMap<String, List<String>>()
            for ((k, v) in decoded) {
                val list = v.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)
                if (k.isNotBlank() && list.isNotEmpty()) out[k] = list
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun saveSessionQuickPhrases(sessionKey: String, phrases: List<String>): Map<String, List<String>> {
        val key = sessionKey.trim()
        if (key.isEmpty()) return getAllSessionQuickPhrases()
        val cleaned = phrases
            .map { it.replace('\r', ' ').replace('\n', ' ').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(10)
        val current = LinkedHashMap(getAllSessionQuickPhrases())
        current.remove(key)
        if (cleaned.isNotEmpty()) {
            current[key] = cleaned
        }
        // Bounded 50-session LRU
        while (current.size > 50) {
            val oldestKey = current.keys.firstOrNull() ?: break
            current.remove(oldestKey)
        }
        val encoded = snapshotJson.encodeToString<Map<String, List<String>>>(current)
        prefs.edit { putString("session_quick_phrases_v1", encoded) }
        return current
    }

    fun removeSessionQuickPhrases(sessionKey: String): Map<String, List<String>> =
        saveSessionQuickPhrases(sessionKey, emptyList())

    /**
     * Session URIs whose last turn failed because a providers.json model was unavailable: the session was woken by the
     * host for the phone and is not open in a terminal on the PC. Entries expire after [PC_NOT_OPEN_TTL_MS].
     */
    /** Session URI -> when it was found not open; expired entries are dropped. */
    fun getPcNotOpenMarks(nowMs: Long = System.currentTimeMillis()): Map<String, Long> =
        prefs.getStringSet(KEY_PC_NOT_OPEN, emptySet()).orEmpty().mapNotNull { entry ->
            val uri = entry.substringBeforeLast('|')
            val at = entry.substringAfterLast('|').toLongOrNull() ?: return@mapNotNull null
            (uri to at).takeIf { nowMs - at < PC_NOT_OPEN_TTL_MS }
        }.toMap()

    fun setPcNotOpenSession(sessionUri: String, notOpen: Boolean, nowMs: Long = System.currentTimeMillis()): Map<String, Long> {
        val kept = prefs.getStringSet(KEY_PC_NOT_OPEN, emptySet()).orEmpty().filter { entry ->
            val at = entry.substringAfterLast('|').toLongOrNull() ?: return@filter false
            entry.substringBeforeLast('|') != sessionUri && nowMs - at < PC_NOT_OPEN_TTL_MS
        }.toMutableSet()
        if (notOpen) kept += "$sessionUri|$nowMs"
        prefs.edit().putStringSet(KEY_PC_NOT_OPEN, kept).apply()
        return getPcNotOpenMarks(nowMs)
    }

    /** Chats whose cloud history missed host turns; they attach from the host's own snapshot from then on. */
    fun getCloudHistoryIncompleteChatUris(): Set<String> =
        prefs.getStringSet(KEY_CLOUD_HISTORY_INCOMPLETE, emptySet())?.toSet().orEmpty()

    fun unmarkCloudHistoryIncomplete(chatUri: String) {
        val next = getCloudHistoryIncompleteChatUris() - chatUri.trim()
        prefs.edit().putStringSet(KEY_CLOUD_HISTORY_INCOMPLETE, next).apply()
    }

    fun markCloudHistoryIncomplete(chatUri: String) {
        val clean = chatUri.trim().takeIf { it.isNotBlank() } ?: return
        val next = (listOf(clean) + getCloudHistoryIncompleteChatUris()).distinct().take(50).toSet()
        prefs.edit().putStringSet(KEY_CLOUD_HISTORY_INCOMPLETE, next).apply()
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

    fun addLocalPinnedSession(sessionId: String): Set<String> {
        if (sessionId.isBlank()) return getLocalPinnedSessionIds()
        val current = getLocalPinnedSessionIds()
        if (sessionId in current) return current
        val next = current + sessionId
        prefs.edit { putStringSet("local_pinned_sessions", next) }
        return next
    }

    fun removeLocalPinnedSession(sessionId: String): Set<String> {
        if (sessionId.isBlank()) return getLocalPinnedSessionIds()
        val current = getLocalPinnedSessionIds()
        if (sessionId !in current) return current
        val next = current - sessionId
        prefs.edit { putStringSet("local_pinned_sessions", next) }
        return next
    }

    /** How many authenticated host sockets are kept for quick switching back (an older "off" or 1 reads as 2). */
    fun getParkedConnectionLimit(): Int =
        prefs.getInt(KEY_PARKED_CONNECTION_LIMIT, DEFAULT_PARKED_CONNECTION_LIMIT).coerceIn(MIN_PARKED_CONNECTION_LIMIT, MAX_PARKED_CONNECTION_LIMIT)

    /** How long, in minutes, a parked host socket is kept before it is closed. */
    fun getParkedConnectionMinutes(): Int =
        prefs.getInt(KEY_PARKED_CONNECTION_MINUTES, DEFAULT_PARKED_CONNECTION_MINUTES).coerceIn(1, MAX_PARKED_CONNECTION_MINUTES)

    fun setParkedConnectionConfig(limit: Int, minutes: Int) {
        prefs.edit {
            putInt(KEY_PARKED_CONNECTION_LIMIT, limit.coerceIn(MIN_PARKED_CONNECTION_LIMIT, MAX_PARKED_CONNECTION_LIMIT))
            putInt(KEY_PARKED_CONNECTION_MINUTES, minutes.coerceIn(1, MAX_PARKED_CONNECTION_MINUTES))
        }
    }

    /** Blue-light filter settings; off by default. */
    fun getEyeComfortConfig(): EyeComfortConfig = EyeComfortConfig(
        enabled = prefs.getBoolean(KEY_EYE_COMFORT_ENABLED, false),
        level = EyeComfortLevel.fromKey(prefs.getString(KEY_EYE_COMFORT_LEVEL, null)),
        scheduled = prefs.getBoolean(KEY_EYE_COMFORT_SCHEDULED, false),
        startMinute = prefs.getInt(KEY_EYE_COMFORT_START_MINUTE, EyeComfortConfig.DEFAULT_START_MINUTE).coerceIn(0, 24 * 60 - 1),
        endMinute = prefs.getInt(KEY_EYE_COMFORT_END_MINUTE, EyeComfortConfig.DEFAULT_END_MINUTE).coerceIn(0, 24 * 60 - 1)
    )

    fun setEyeComfortConfig(config: EyeComfortConfig) {
        prefs.edit {
            putBoolean(KEY_EYE_COMFORT_ENABLED, config.enabled)
            putString(KEY_EYE_COMFORT_LEVEL, config.level.key)
            putBoolean(KEY_EYE_COMFORT_SCHEDULED, config.scheduled)
            putInt(KEY_EYE_COMFORT_START_MINUTE, config.startMinute.coerceIn(0, 24 * 60 - 1))
            putInt(KEY_EYE_COMFORT_END_MINUTE, config.endMinute.coerceIn(0, 24 * 60 - 1))
        }
    }

    /** Option A: whether WorkManager periodically checks pinned sessions in the background. */
    fun isPinnedBgRefreshEnabled(): Boolean =
        prefs.getBoolean(KEY_PINNED_BG_REFRESH_ENABLED, DEFAULT_PINNED_BG_REFRESH_ENABLED)

    /** Option A: WorkManager periodic interval in minutes (minimum 15 per Android WorkManager). */
    fun getPinnedBgRefreshIntervalMinutes(): Int =
        prefs.getInt(KEY_PINNED_BG_REFRESH_INTERVAL_MINUTES, DEFAULT_PINNED_BG_REFRESH_INTERVAL_MINUTES)
            .coerceIn(MIN_PINNED_BG_REFRESH_INTERVAL_MINUTES, MAX_PINNED_BG_REFRESH_INTERVAL_MINUTES)

    /** Option B: whether TaskFeed/dashboard changes trigger silent incremental snapshot prewarm for pinned sessions. */
    fun isPinnedPrewarmEnabled(): Boolean =
        prefs.getBoolean(KEY_PINNED_PREWARM_ENABLED, DEFAULT_PINNED_PREWARM_ENABLED)

    /** Option B: restrict silent pinned snapshot prewarm to unmetered (Wi-Fi/Ethernet) networks. */
    fun isPinnedPrewarmWifiOnly(): Boolean =
        prefs.getBoolean(KEY_PINNED_PREWARM_WIFI_ONLY, DEFAULT_PINNED_PREWARM_WIFI_ONLY)

    fun setPinnedAutoRefreshConfig(
        bgRefreshEnabled: Boolean,
        intervalMinutes: Int,
        prewarmEnabled: Boolean,
        prewarmWifiOnly: Boolean
    ) {
        prefs.edit {
            putBoolean(KEY_PINNED_BG_REFRESH_ENABLED, bgRefreshEnabled)
            putInt(
                KEY_PINNED_BG_REFRESH_INTERVAL_MINUTES,
                intervalMinutes.coerceIn(MIN_PINNED_BG_REFRESH_INTERVAL_MINUTES, MAX_PINNED_BG_REFRESH_INTERVAL_MINUTES)
            )
            putBoolean(KEY_PINNED_PREWARM_ENABLED, prewarmEnabled)
            putBoolean(KEY_PINNED_PREWARM_WIFI_ONLY, prewarmWifiOnly)
        }
    }

    fun getLastPinnedBgRefreshAtMs(): Long = prefs.getLong(KEY_LAST_PINNED_BG_REFRESH_AT_MS, 0L)

    fun setLastPinnedBgRefreshAtMs(epochMs: Long) {
        prefs.edit { putLong(KEY_LAST_PINNED_BG_REFRESH_AT_MS, epochMs) }
    }

    /**
     * Last observed `sessionId -> state` for pinned sessions, shared across foreground [MainViewModel]
     * and background [PinnedSessionRefreshWorker] so transitions are detected across process kills
     * without duplicate OS notifications.
     */
    fun getPinnedObservedStates(): Map<String, String> {
        val raw = prefs.getString(KEY_PINNED_OBSERVED_STATES, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab > 0 && tab < line.length - 1) {
                result[line.substring(0, tab)] = line.substring(tab + 1)
            }
        }
        return result
    }

    fun savePinnedObservedStates(states: Map<String, String>) {
        val serialized = states.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .take(MAX_PINNED_OBSERVED_STATES)
            .joinToString("\n") { (id, state) ->
                "${id.replace('\t', ' ').replace('\n', ' ')}\t${state.replace('\t', ' ').replace('\n', ' ')}"
            }
        prefs.edit {
            if (serialized.isBlank()) remove(KEY_PINNED_OBSERVED_STATES)
            else putString(KEY_PINNED_OBSERVED_STATES, serialized)
        }
    }

    /** Unread attention badges detected by background refresh for pinned sessions, merged when the app opens. */
    fun getPendingPinnedAttention(): Map<String, SessionAttention> {
        val raw = prefs.getString(KEY_PENDING_PINNED_ATTENTION, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, SessionAttention>()
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab > 0 && tab < line.length - 1) {
                val id = line.substring(0, tab)
                val level = runCatching { SessionAttention.valueOf(line.substring(tab + 1)) }.getOrNull()
                if (id.isNotBlank() && level != null) result[id] = level
            }
        }
        return result
    }

    fun savePendingPinnedAttention(attention: Map<String, SessionAttention>) {
        val serialized = attention.entries
            .filter { it.key.isNotBlank() }
            .take(MAX_PINNED_OBSERVED_STATES)
            .joinToString("\n") { (id, level) ->
                "${id.replace('\t', ' ').replace('\n', ' ')}\t${level.name}"
            }
        prefs.edit {
            if (serialized.isBlank()) remove(KEY_PENDING_PINNED_ATTENTION)
            else putString(KEY_PENDING_PINNED_ATTENTION, serialized)
        }
    }

    /**
     * Every session's last observed state and attention, as the app last knew them. The dashboard snapshot only
     * changes on a REST refresh: after a restart, states the task feed had moved since looked unchanged-but-old, and
     * a completion already alerted was taken for a new one and alerted again (device: after an app update).
     */
    fun getObservedSessionStates(): Map<String, String> = readTabMap(KEY_OBSERVED_SESSION_STATES) { it }

    fun saveObservedSessionStates(states: Map<String, String>) =
        writeTabMap(KEY_OBSERVED_SESSION_STATES, states.entries.take(MAX_SAVED_SESSION_ENTRIES).associate { it.key to it.value })

    fun getAttentionSnapshot(): Map<String, SessionAttention> =
        readTabMap(KEY_ATTENTION_SNAPSHOT) { runCatching { SessionAttention.valueOf(it) }.getOrNull() }

    fun saveAttentionSnapshot(attention: Map<String, SessionAttention>) =
        writeTabMap(KEY_ATTENTION_SNAPSHOT, attention.entries.take(MAX_SAVED_SESSION_ENTRIES).associate { it.key to it.value.name })

    private fun <T : Any> readTabMap(key: String, parse: (String) -> T?): Map<String, T> {
        val raw = prefs.getString(key, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, T>()
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab > 0 && tab < line.length - 1) parse(line.substring(tab + 1))?.let { result[line.substring(0, tab)] = it }
        }
        return result
    }

    private fun writeTabMap(key: String, values: Map<String, String>) {
        val serialized = values.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .joinToString("\n") { (k, v) -> "${k.replace('\t', ' ').replace('\n', ' ')}\t${v.replace('\t', ' ').replace('\n', ' ')}" }
        prefs.edit {
            if (serialized.isBlank()) remove(key) else putString(key, serialized)
        }
    }

    fun clearPendingPinnedAttentionFor(sessionId: String) {
        if (sessionId.isBlank()) return
        val current = getPendingPinnedAttention()
        if (sessionId !in current) return
        savePendingPinnedAttention(current - sessionId)
    }

    /** Whether a message sent while Copilot is running steers the current turn (default) or waits in the queue. */
    fun isSteerByDefault(): Boolean = prefs.getBoolean(KEY_STEER_BY_DEFAULT, true)

    fun setSteerByDefault(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_STEER_BY_DEFAULT, enabled) }
    }

    /** Download cloud history on mobile data as on Wi-Fi; off: only on a tap there (a long chat is ~10 MB). */
    /** While the screen is off, renew the recently used hosts' memory of this client (on by default). */
    var screenOffHostKeepAlive: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_OFF_HOST_KEEP_ALIVE, true)
        set(value) = prefs.edit { putBoolean(KEY_SCREEN_OFF_HOST_KEEP_ALIVE, value) }

    var autoDownloadHistoryOnMobile: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DOWNLOAD_HISTORY_ON_MOBILE, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_DOWNLOAD_HISTORY_ON_MOBILE, value) }

    /** Band link (Xiaomi band app through Mi Fitness); idle without Mi Fitness or its permission. */
    var wearBridgeEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEAR_BRIDGE_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_WEAR_BRIDGE_ENABLED, value) }

    /** Also send short band notifications; off by default, Mi Fitness usually mirrors Pilot's own already. */
    var wearNotifyEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEAR_NOTIFY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_WEAR_NOTIFY_ENABLED, value) }

    /** Version the band app last reported (in its `hello`); null until a band app new enough to report it. */
    var wearBandAppVersion: String?
        get() = prefs.getString(KEY_WEAR_BAND_APP_VERSION, null)
        set(value) = prefs.edit { putString(KEY_WEAR_BAND_APP_VERSION, value) }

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

    /** Drops the delete / archive tombstones of [keys] (session and task ids) so a restored session shows again. */
    fun unmarkSessionRemoved(keys: Collection<String>) {
        val clean = keys.mapNotNullTo(HashSet()) { it.trim().takeIf { k -> k.isNotEmpty() } }
        if (clean.isEmpty()) return
        val entries = prefs.getStringSet(KEY_REMOVED_SESSION_ENTRIES, emptySet()).orEmpty()
        val keptEntries = entries.filterTo(HashSet()) { raw ->
            val key = parseRemovedSessionEntry(raw)?.key
            key == null || key !in clean
        }
        val legacy = prefs.getStringSet(KEY_DELETED_SESSION_KEYS, emptySet()).orEmpty()
        val keptLegacy = legacy.filterTo(HashSet()) { it !in clean }
        if (keptEntries.size == entries.size && keptLegacy.size == legacy.size) return
        prefs.edit {
            if (keptEntries.isEmpty()) remove(KEY_REMOVED_SESSION_ENTRIES)
            else putStringSet(KEY_REMOVED_SESSION_ENTRIES, keptEntries)
            if (keptLegacy.isEmpty()) remove(KEY_DELETED_SESSION_KEYS)
            else putStringSet(KEY_DELETED_SESSION_KEYS, keptLegacy)
        }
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

    /** Chats whose cloud history came back empty (chat URI to until when), so a restart does not ask again. */
    fun getHistoryUnavailableChats(nowMs: Long = System.currentTimeMillis()): Set<String> =
        prefs.getStringSet(KEY_HISTORY_UNAVAILABLE_CHATS, emptySet()).orEmpty().mapNotNullTo(HashSet()) { entry ->
            val uri = entry.substringBeforeLast('|')
            val until = entry.substringAfterLast('|', "").toLongOrNull() ?: return@mapNotNullTo null
            uri.takeIf { it.isNotBlank() && until > nowMs }
        }

    fun addHistoryUnavailableChat(chatUri: String, ttlMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val kept = prefs.getStringSet(KEY_HISTORY_UNAVAILABLE_CHATS, emptySet()).orEmpty().filter { entry ->
            entry.substringBeforeLast('|') != chatUri && (entry.substringAfterLast('|', "").toLongOrNull() ?: 0L) > nowMs
        }.takeLast(99)
        prefs.edit { putStringSet(KEY_HISTORY_UNAVAILABLE_CHATS, (kept + "$chatUri|${nowMs + ttlMs}").toSet()) }
    }

    /** Sessions whose background tasks / autopilot objective were running when last read; re-read on every attach. */
    fun getSessionsWithBackgroundWork(): Set<String> =
        prefs.getStringSet(KEY_SESSIONS_WITH_BG_WORK, emptySet()).orEmpty().filterTo(HashSet()) { it.isNotBlank() }

    fun setSessionsWithBackgroundWork(uris: Set<String>) {
        val set = uris.filter { it.isNotBlank() }.take(50).toSet()
        prefs.edit { if (set.isEmpty()) remove(KEY_SESSIONS_WITH_BG_WORK) else putStringSet(KEY_SESSIONS_WITH_BG_WORK, set) }
    }

    /** Per host, the prewarm probe's last client id (host id to client id), resumed by the next probe. */
    fun getPrewarmProbeClientIds(): Map<String, Pair<String, Long>> =
        prefs.getStringSet(KEY_PREWARM_PROBE_CLIENT_IDS, emptySet()).orEmpty().mapNotNull { entry ->
            val parts = entry.split('|')
            val env = parts.getOrNull(0).orEmpty()
            val id = parts.getOrNull(1).orEmpty()
            val at = parts.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
            if (env.isNotBlank() && id.isNotBlank()) env to (id to at) else null
        }.toMap()

    fun setPrewarmProbeClientIds(ids: Map<String, Pair<String, Long>>) {
        val set = ids.entries.filter { it.key.isNotBlank() && it.value.first.isNotBlank() }.take(16)
            .mapTo(LinkedHashSet()) { "${it.key}|${it.value.first}|${it.value.second}" }
        prefs.edit { if (set.isEmpty()) remove(KEY_PREWARM_PROBE_CLIENT_IDS) else putStringSet(KEY_PREWARM_PROBE_CLIENT_IDS, set) }
    }

    /** Host id to when it refused a fresh probe resume; see AhpSessionClient.noteProbeResumeRefused. */
    fun getProbeResumeUnsupported(): Map<String, Long> =
        prefs.getStringSet(KEY_PROBE_RESUME_UNSUPPORTED, emptySet()).orEmpty().mapNotNull { entry ->
            val env = entry.substringBefore('|')
            val at = entry.substringAfter('|', "").toLongOrNull() ?: return@mapNotNull null
            if (env.isNotBlank()) env to at else null
        }.toMap()

    fun setProbeResumeUnsupported(marks: Map<String, Long>) {
        val set = marks.entries.take(16).mapTo(LinkedHashSet()) { "${it.key}|${it.value}" }
        prefs.edit { if (set.isEmpty()) remove(KEY_PROBE_RESUME_UNSUPPORTED) else putStringSet(KEY_PROBE_RESUME_UNSUPPORTED, set) }
    }

    /** Host id to when it refused getAutopilotObjectiveState; see AhpSessionClient.autopilotObjectiveUnsupportedAtMs. */
    fun getAutopilotObjectiveUnsupported(): Map<String, Long> =
        prefs.getStringSet(KEY_AUTOPILOT_OBJECTIVE_UNSUPPORTED, emptySet()).orEmpty().mapNotNull { entry ->
            val env = entry.substringBefore('|')
            val at = entry.substringAfter('|', "").toLongOrNull() ?: return@mapNotNull null
            if (env.isNotBlank()) env to at else null
        }.toMap()

    fun setAutopilotObjectiveUnsupported(marks: Map<String, Long>) {
        val set = marks.entries.take(16).mapTo(LinkedHashSet()) { "${it.key}|${it.value}" }
        prefs.edit { if (set.isEmpty()) remove(KEY_AUTOPILOT_OBJECTIVE_UNSUPPORTED) else putStringSet(KEY_AUTOPILOT_OBJECTIVE_UNSUPPORTED, set) }
    }

    /** Session URI to (replays the host cut off, when); see AhpSessionClient.replayDropCounts. */
    fun getReplayDropCounts(): Map<String, Pair<Int, Long>> = getCountedStrings(KEY_REPLAY_DROP_COUNTS).mapValues { it.value.first.toInt() to it.value.second }

    fun setReplayDropCounts(counts: Map<String, Pair<Int, Long>>) =
        setCountedStrings(KEY_REPLAY_DROP_COUNTS, counts.mapValues { it.value.first.toLong() to it.value.second })

    /** Session URI to (size of its last big hot replay, when); see AhpSessionClient.bigReplays. */
    fun getBigReplays(): Map<String, Pair<Long, Long>> = getCountedStrings(KEY_BIG_REPLAYS)

    fun setBigReplays(values: Map<String, Pair<Long, Long>>) = setCountedStrings(KEY_BIG_REPLAYS, values)

    /** Host id to (when a host restart was noticed, same); see AhpSessionClient.hostSeqResetAtMs. */
    fun getHostSeqResets(): Map<String, Pair<Long, Long>> = getCountedStrings(KEY_HOST_SEQ_RESETS)

    fun setHostSeqResets(values: Map<String, Pair<Long, Long>>) = setCountedStrings(KEY_HOST_SEQ_RESETS, values)

    /** Chat URI to (turns its last cloud history had, when); see AhpSessionClient.staleCloudHistories. */
    fun getStaleCloudHistories(): Map<String, Pair<Long, Long>> = getCountedStrings(KEY_STALE_CLOUD_HISTORIES)

    fun setStaleCloudHistories(values: Map<String, Pair<Long, Long>>) = setCountedStrings(KEY_STALE_CLOUD_HISTORIES, values)

    /** Host id to (idle ms after which it refused a resume, when); see AhpSessionClient.resumeIdleLimits. */
    fun getResumeIdleLimits(): Map<String, Pair<Long, Long>> = getCountedStrings(KEY_RESUME_IDLE_LIMITS)

    fun setResumeIdleLimits(limits: Map<String, Pair<Long, Long>>) = setCountedStrings(KEY_RESUME_IDLE_LIMITS, limits)

    private fun getCountedStrings(key: String): Map<String, Pair<Long, Long>> =
        prefs.getStringSet(key, emptySet()).orEmpty().mapNotNull { entry ->
            val parts = entry.split('|')
            val id = parts.getOrNull(0).orEmpty()
            val v = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            val at = parts.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
            if (id.isNotBlank()) id to (v to at) else null
        }.toMap()

    private fun setCountedStrings(key: String, values: Map<String, Pair<Long, Long>>) {
        val set = values.entries.sortedByDescending { it.value.second }.take(50)
            .mapTo(LinkedHashSet()) { "${it.key}|${it.value.first}|${it.value.second}" }
        prefs.edit { if (set.isEmpty()) remove(key) else putStringSet(key, set) }
    }

    /** Session URI to (replay backlog the host dropped, when); see AhpSessionClient.replayDrops. */
    fun getReplayDrops(): Map<String, Pair<Long, Long>> =
        prefs.getStringSet(KEY_REPLAY_DROPS, emptySet()).orEmpty().mapNotNull { entry ->
            val parts = entry.split('|')
            val uri = parts.getOrNull(0).orEmpty()
            val backlog = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            val at = parts.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
            if (uri.isNotBlank()) uri to (backlog to at) else null
        }.toMap()

    fun setReplayDrops(drops: Map<String, Pair<Long, Long>>) {
        val set = drops.entries.sortedByDescending { it.value.second }.take(50)
            .mapTo(LinkedHashSet()) { "${it.key}|${it.value.first}|${it.value.second}" }
        prefs.edit { if (set.isEmpty()) remove(KEY_REPLAY_DROPS) else putStringSet(KEY_REPLAY_DROPS, set) }
    }

    /** Per-host resume tickets and host profiles (AhpSessionClient.exportReconnectState), kept across restarts. */
    fun getReconnectState(): String? = prefs.getString(KEY_RECONNECT_STATE, null)

    fun setReconnectState(json: String) {
        prefs.edit { if (json.isBlank() || json == "{}") remove(KEY_RECONNECT_STATE) else putString(KEY_RECONNECT_STATE, json) }
    }

    /** The sessions opened last (id to when), kept across restarts so their prewarming resumes at once. */
    fun getRecentlyOpenedSessions(): Map<String, Long> =
        prefs.getStringSet(KEY_RECENT_OPENED_SESSIONS, emptySet()).orEmpty().mapNotNull { entry ->
            val id = entry.substringBefore('|')
            val at = entry.substringAfter('|', "").toLongOrNull() ?: return@mapNotNull null
            if (id.isNotBlank()) id to at else null
        }.toMap()

    fun setRecentlyOpenedSessions(entries: Map<String, Long>) {
        val set = entries.filterKeys { it.isNotBlank() }.mapTo(LinkedHashSet()) { "${it.key}|${it.value}" }
        prefs.edit {
            if (set.isEmpty()) remove(KEY_RECENT_OPENED_SESSIONS) else putStringSet(KEY_RECENT_OPENED_SESSIONS, set)
        }
    }

    fun clearCacheOnly() {
        lastDashboardSnapshot = null
        prefs.edit {
            remove(KEY_DASHBOARD_SNAPSHOT)
            remove(KEY_OVERSIZED_CHAT_URIS)
            remove(KEY_DEFINITIVE_OVERSIZED_CHAT_URIS)
            remove(KEY_CLOUD_LOOKUP_BACKOFF)
            remove(KEY_RECENT_OPENED_SESSIONS)
            remove(KEY_HISTORY_UNAVAILABLE_CHATS)
            remove(KEY_SESSIONS_WITH_BG_WORK)
            remove(KEY_PREWARM_PROBE_CLIENT_IDS)
            remove(KEY_RECONNECT_STATE)
            remove(KEY_REPLAY_DROPS)
            remove(KEY_PROBE_RESUME_UNSUPPORTED)
            remove(KEY_AUTOPILOT_OBJECTIVE_UNSUPPORTED)
            remove(KEY_REPLAY_DROP_COUNTS)
            remove(KEY_RESUME_IDLE_LIMITS)
            remove(KEY_BIG_REPLAYS)
            remove(KEY_STALE_CLOUD_HISTORIES)
            remove(KEY_HOST_SEQ_RESETS)
            remove("disposed_sessions")
            remove(KEY_PINNED_OBSERVED_STATES)
            remove(KEY_PENDING_PINNED_ATTENTION)
            remove(KEY_OBSERVED_SESSION_STATES)
            remove(KEY_ATTENTION_SNAPSHOT)
            remove(KEY_LAST_PINNED_BG_REFRESH_AT_MS)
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
        lastDashboardSnapshot = null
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
        internal const val KEY_RECENT_OPENED_SESSIONS = "recent_opened_sessions_v1"
        internal const val KEY_HISTORY_UNAVAILABLE_CHATS = "history_unavailable_chats_v1"
        internal const val KEY_SESSIONS_WITH_BG_WORK = "sessions_with_bg_work_v1"
        internal const val KEY_PREWARM_PROBE_CLIENT_IDS = "prewarm_probe_client_ids_v1"
        internal const val KEY_RECONNECT_STATE = "reconnect_state_v1"
        internal const val KEY_REPLAY_DROPS = "replay_drops_v1"
        internal const val KEY_PROBE_RESUME_UNSUPPORTED = "probe_resume_unsupported_v1"
        internal const val KEY_AUTOPILOT_OBJECTIVE_UNSUPPORTED = "autopilot_objective_unsupported_v1"
        internal const val KEY_REPLAY_DROP_COUNTS = "replay_drop_counts_v1"
        internal const val KEY_RESUME_IDLE_LIMITS = "resume_idle_limits_v1"
        internal const val KEY_BIG_REPLAYS = "big_replays_v1"
        internal const val KEY_STALE_CLOUD_HISTORIES = "stale_cloud_histories_v1"
        internal const val KEY_HOST_SEQ_RESETS = "host_seq_resets_v1"
        internal const val KEY_PARKED_CONNECTION_LIMIT = "parked_connection_limit_v1"
        internal const val KEY_STEER_BY_DEFAULT = "steer_by_default_v1"
        internal const val KEY_AUTO_DOWNLOAD_HISTORY_ON_MOBILE = "auto_download_history_on_mobile_v1"
        internal const val KEY_SCREEN_OFF_HOST_KEEP_ALIVE = "screen_off_host_keep_alive_v1"
        internal const val KEY_LAST_CREATE_SESSION_MODE = "last_create_session_mode_v1"
        private val VALID_CREATE_SESSION_MODES = setOf("interactive", "plan", "autopilot")
        internal const val KEY_PARKED_CONNECTION_MINUTES = "parked_connection_minutes_v1"
        /** Defaults chosen by replaying device usage logs (see AhpSessionClient.ParkedConnection). */
        const val DEFAULT_PARKED_CONNECTION_LIMIT = 2
        const val DEFAULT_PARKED_CONNECTION_MINUTES = 30
        const val MIN_PARKED_CONNECTION_LIMIT = 2
        const val MAX_PARKED_CONNECTION_LIMIT = 8
        const val MAX_PARKED_CONNECTION_MINUTES = 60
        internal const val KEY_WEAR_BRIDGE_ENABLED = "wear_bridge_enabled_v1"
        internal const val KEY_WEAR_NOTIFY_ENABLED = "wear_notify_enabled_v1"
        internal const val KEY_WEAR_BAND_APP_VERSION = "wear_band_app_version_v1"
        internal const val KEY_EYE_COMFORT_ENABLED = "eye_comfort_enabled_v1"
        internal const val KEY_EYE_COMFORT_LEVEL = "eye_comfort_level_v1"
        internal const val KEY_EYE_COMFORT_SCHEDULED = "eye_comfort_scheduled_v1"
        internal const val KEY_EYE_COMFORT_START_MINUTE = "eye_comfort_start_minute_v1"
        internal const val KEY_EYE_COMFORT_END_MINUTE = "eye_comfort_end_minute_v1"
        internal const val KEY_PINNED_BG_REFRESH_ENABLED = "pinned_bg_refresh_enabled_v1"
        internal const val KEY_PINNED_BG_REFRESH_INTERVAL_MINUTES = "pinned_bg_refresh_interval_minutes_v1"
        internal const val KEY_PINNED_PREWARM_ENABLED = "pinned_prewarm_enabled_v1"
        internal const val KEY_PC_NOT_OPEN = "pc_not_open_sessions_v1"
        internal const val KEY_CLOUD_HISTORY_INCOMPLETE = "cloud_history_incomplete_chats_v1"
        /** The user may open the session on the PC meanwhile; an old mark is no longer trustworthy. */
        internal const val PC_NOT_OPEN_TTL_MS = 12 * 60 * 60_000L
        internal const val KEY_PINNED_PREWARM_WIFI_ONLY = "pinned_prewarm_wifi_only_v1"
        internal const val KEY_LAST_PINNED_BG_REFRESH_AT_MS = "last_pinned_bg_refresh_at_ms_v1"
        internal const val KEY_PINNED_OBSERVED_STATES = "pinned_observed_states_v1"
        internal const val KEY_PENDING_PINNED_ATTENTION = "pending_pinned_attention_v1"
        internal const val KEY_OBSERVED_SESSION_STATES = "observed_session_states_v1"
        internal const val KEY_ATTENTION_SNAPSHOT = "attention_snapshot_v1"
        private const val MAX_SAVED_SESSION_ENTRIES = 300
        const val DEFAULT_PINNED_BG_REFRESH_ENABLED = true
        const val DEFAULT_PINNED_BG_REFRESH_INTERVAL_MINUTES = 15
        const val MIN_PINNED_BG_REFRESH_INTERVAL_MINUTES = 15
        const val MAX_PINNED_BG_REFRESH_INTERVAL_MINUTES = 120
        const val DEFAULT_PINNED_PREWARM_ENABLED = true
        const val DEFAULT_PINNED_PREWARM_WIFI_ONLY = true
        const val MAX_PINNED_BG_SESSIONS = 8
        private const val MAX_PINNED_OBSERVED_STATES = 32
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
