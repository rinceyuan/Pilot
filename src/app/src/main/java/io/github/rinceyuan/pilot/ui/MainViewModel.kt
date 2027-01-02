package io.github.rinceyuan.pilot.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.rinceyuan.pilot.auth.GitHubDeviceAuth
import io.github.rinceyuan.pilot.data.BackgroundWorkItem
import io.github.rinceyuan.pilot.data.ChatCompletionItem
import io.github.rinceyuan.pilot.data.ChatInputAnswerPayload
import io.github.rinceyuan.pilot.data.ChatInputRequest
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ConnectStepState
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.DeviceCodeResponse
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.PendingImageAttachment
import io.github.rinceyuan.pilot.data.RemoteResourceEntry
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.data.answerInputRequestFromText
import io.github.rinceyuan.pilot.data.applyDisposedSessionState
import io.github.rinceyuan.pilot.data.inputRequestReplyHint
import io.github.rinceyuan.pilot.data.applySessionAttentionReading
import io.github.rinceyuan.pilot.data.COMPLETED_ALERT_SETTLE_MS
import io.github.rinceyuan.pilot.data.COMPLETED_ALERT_LIVE_HOLD_MS
import io.github.rinceyuan.pilot.data.SEEN_FINISHED_GRACE_MS
import io.github.rinceyuan.pilot.data.settledAttention
import io.github.rinceyuan.pilot.data.enrichSessionTitles
import io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle
import io.github.rinceyuan.pilot.data.resolveBestSessionTitle
import io.github.rinceyuan.pilot.network.*
import io.github.rinceyuan.pilot.service.CopilotIslandService
import io.github.rinceyuan.pilot.service.IslandStatusSnapshot
import io.github.rinceyuan.pilot.service.PinnedSessionRefreshScheduler
import io.github.rinceyuan.pilot.service.PinnedSessionRefreshWorker
import io.github.rinceyuan.pilot.service.selectPinnedSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

enum class AppScreen { LOGIN, SESSIONS, CHAT, IMAGE_STUDIO }

/** [sessionKey] is the draft key of the chat it was typed in (session id). */
data class DeferredSend(
    val sessionKey: String,
    val sessionUri: String?,
    val text: String,
    val steer: Boolean,
    /** The composer's images at the time; the flush sends these, not whatever the composer holds by then. */
    val attachments: List<PendingImageAttachment> = emptyList()
)
enum class SessionFilter { ALL, LIVE, HISTORY }

/**
 * One restorable entry of the archived-sessions browser: an archived cloud task, a host session archived on the
 * host or hidden only here, or both when the host session belongs to that task.
 */
data class ArchivedSessionItem(
    val key: String,
    val title: String,
    /** Where it lives, e.g. "云端任务", "NAS", "NAS · 云端任务", "NAS · 仅本机隐藏". */
    val source: String,
    val updatedAt: String?,
    val archivedAt: String? = null,
    val taskId: String? = null,
    val sessionIds: Set<String> = emptySet(),
    val cloudArchived: Boolean = false,
    val hostEnvId: String? = null,
    val hostSession: SessionSummary? = null,
    val archivedOnHost: Boolean = false
) {
    /** Listed by its online host as a usable session (not archived there): restoring it gives a live chat at once. */
    val live: Boolean get() = hostSession != null && !archivedOnHost &&
        (hostSession.state == "idle" || hostSession.state == "in_progress")
    val running: Boolean get() = live && hostSession?.state == "in_progress"
}

data class ArchivedBrowserState(
    val loading: Boolean = true,
    val items: List<ArchivedSessionItem> = emptyList(),
    /** Per-source load failures ("云端：…", "NAS：…"). */
    val errors: List<String> = emptyList(),
    /** Sources that could not be asked at all (offline hosts). */
    val notes: List<String> = emptyList(),
    val restoringKeys: Set<String> = emptySet()
)

data class MainUiState(
    val screen: AppScreen = AppScreen.LOGIN,
    val userLogin: String = "",
    val deviceCode: DeviceCodeResponse? = null,
    val isAuthLoading: Boolean = false,
    val authError: String? = null,
    val isLoadingSessions: Boolean = false,
    val sessionsError: String? = null,
    val environments: List<EnvironmentInfo> = emptyList(),
    val sessions: List<SessionSummary> = emptyList(),
    val attentionSessions: Map<String, SessionAttention> = emptyMap(),
    val pinnedTaskIds: Set<String> = emptySet(),
    val localPinnedSessionIds: Set<String> = emptySet(),
    /** AHP session URI -> when it was found not open on the PC (a providers.json model was unavailable). */
    val pcNotOpenMarks: Map<String, Long> = emptyMap(),
    val isNetworkOffline: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = true,
    val batteryPromptDismissed: Boolean = false,
    val taskFeedConnected: Boolean = false,
    val filter: SessionFilter = SessionFilter.LIVE,
    val selectedHostFilterId: String? = null,
    val activeSessionSummary: SessionSummary? = null,
    val draftMessages: Map<String, String> = emptyMap(),
    val pendingImages: List<PendingImageAttachment> = emptyList(),
    val quickPhrases: List<String> = TokenStore.DEFAULT_QUICK_PHRASES,
    val sessionQuickPhrases: Map<String, List<String>> = emptyMap(),
    /** The last sentence of each listed session's last reply (by id), shown on its card. */
    val sessionLastLines: Map<String, String> = emptyMap(),
    /** Learned quick phrases the user removed (lowercase). */
    val hiddenLearnedPhrases: Set<String> = emptySet(),
    val aiLearnedQuickPhrases: Map<String, List<String>> = emptyMap(),
    val imageStudio: io.github.rinceyuan.pilot.ui.image.ImageStudioState = io.github.rinceyuan.pilot.ui.image.ImageStudioState(),
    val imageStudioReturnScreen: AppScreen = AppScreen.SESSIONS,
    val parkedConnectionLimit: Int = TokenStore.DEFAULT_PARKED_CONNECTION_LIMIT,
    val parkedConnectionMinutes: Int = TokenStore.DEFAULT_PARKED_CONNECTION_MINUTES,
    /** A reply sent while the chat was still connecting; it goes out as soon as the chat is connected. */
    val deferredSend: DeferredSend? = null,
    /** Band link (Xiaomi band app through Mi Fitness). */
    val wearState: io.github.rinceyuan.pilot.wear.WearBridgeState = io.github.rinceyuan.pilot.wear.WearBridgeState(),
    val wearBridgeEnabled: Boolean = true,
    val wearNotifyEnabled: Boolean = true,
    /** Band app version the band last reported, and the one bundled in this APK (null = none bundled). */
    val bandAppVersion: String? = null,
    val bundledBandAppVersion: String? = null,
    val eyeComfort: EyeComfortConfig = EyeComfortConfig(),
    /** Unsaved settings shown while the eye-comfort dialog is open. */
    val eyeComfortPreview: EyeComfortConfig? = null,
    val pinnedBgRefreshEnabled: Boolean = TokenStore.DEFAULT_PINNED_BG_REFRESH_ENABLED,
    val pinnedBgRefreshIntervalMinutes: Int = TokenStore.DEFAULT_PINNED_BG_REFRESH_INTERVAL_MINUTES,
    val pinnedPrewarmEnabled: Boolean = TokenStore.DEFAULT_PINNED_PREWARM_ENABLED,
    val pinnedPrewarmWifiOnly: Boolean = TokenStore.DEFAULT_PINNED_PREWARM_WIFI_ONLY,
    val lastPinnedBgRefreshAtMs: Long = 0L,
    /** A message sent while Copilot is running steers the turn instead of queueing (toggle per message in chat). */
    val steerByDefault: Boolean = true,
    /** Cloud history downloads on mobile data as on Wi-Fi (off: only on a tap there). */
    val autoDownloadHistoryOnMobile: Boolean = false,
    val screenOffHostKeepAlive: Boolean = true,
    /** Remembered mode selection for the "New remote session" dialog (`interactive`, `plan`, `autopilot`). */
    val lastCreateSessionMode: String = "interactive",
    val completions: List<ChatCompletionItem> = emptyList(),
    val directoryEntries: List<RemoteResourceEntry> = emptyList(),
    val directoryError: String? = null,
    val isLoadingDirectory: Boolean = false,
    val recentDirectoriesByHost: Map<String, List<String>> = emptyMap(),
    /** Host asked for a workspace grant while creating a session; the user must allow or deny. */
    val workspaceGrantPrompt: io.github.rinceyuan.pilot.network.ResourceGrant? = null,
    /** What the grant in [workspaceGrantPrompt] is for, completing "…权限后才能…". */
    val workspaceGrantPurpose: String = "",
    val branchOptions: List<io.github.rinceyuan.pilot.data.ConfigCompletionItem> = emptyList(),
    val isLoadingBranches: Boolean = false,
    /** Non-null while a project add/clone/remove is running (label for the progress text). */
    val projectOperation: String? = null,
    /** Non-null while a user-initiated host restart & original-session recovery is in progress. */
    val hostRestartStatus: String? = null,
    /** Non-null while the 「已归档的会话」 browser is open. */
    val archivedBrowser: ArchivedBrowserState? = null,
    val toastMessage: String? = null
) {
    fun recentDirectoriesForHost(envId: String?): List<String> {
        val persisted = if (!envId.isNullOrBlank()) {
            recentDirectoriesByHost[envId].orEmpty()
        } else {
            recentDirectoriesByHost.values.flatten()
        }
        val fromSessions = sessions
            .filter { envId.isNullOrBlank() || it.environmentId == envId }
            .mapNotNull { it.workingDirectory }
        return TokenStore.mergeUniqueDirectories(persisted + fromSessions)
    }

    fun draftFor(key: String): String = draftMessages[key].orEmpty()

    fun isPinned(session: SessionSummary): Boolean {
        val tid = session.taskId
        if (!tid.isNullOrBlank() && tid in pinnedTaskIds) return true
        return session.id in localPinnedSessionIds
    }

    /** Marks younger than the TTL; evaluated on read so an old mark disappears without an app restart. */
    val pcNotOpenSessionUris: Set<String>
        get() {
            val now = System.currentTimeMillis()
            return pcNotOpenMarks.filterValues { now - it < io.github.rinceyuan.pilot.data.TokenStore.PC_NOT_OPEN_TTL_MS }.keys
        }

    val onlineHosts: List<EnvironmentInfo>
        get() = environments.filter { it.kind == "user-local" && it.status == "online" }

    val onlineHost: EnvironmentInfo?
        get() = onlineHosts.firstOrNull()

    /** Hosts that dropped off recently (e.g. `/remote off` or a stopped CLI); long-gone ones stay hidden. */
    val recentlyOfflineHosts: List<EnvironmentInfo>
        get() = recentlyOfflineHosts(environments, System.currentTimeMillis())

    companion object {
        private const val OFFLINE_HOST_VISIBLE_MS = 7L * 24 * 60 * 60 * 1000

        internal fun recentlyOfflineHosts(environments: List<EnvironmentInfo>, nowMs: Long): List<EnvironmentInfo> =
            environments.filter { env ->
                env.kind == "user-local" && env.status != "online" &&
                    parseIsoInstantOrNull(env.lastHeartbeatAt)?.toEpochMilli()
                        ?.let { nowMs - it in 0..OFFLINE_HOST_VISIBLE_MS } == true
            }
    }

    fun hostShortNameFor(envId: String?): String? {
        if (envId.isNullOrBlank()) return null
        return environments.firstOrNull { it.id == envId }?.shortHostName
    }

    /**
     * Live (the 实时在线 tab and its counts): a session that can be driven now. A cloud session keeps its host id and
     * last state after the host went offline (`/remote off`, PC shut down); it is read-only then and belongs to history.
     * Before the host list is known nothing is excluded.
     */
    fun isLiveSession(s: SessionSummary): Boolean {
        if (!s.isLiveCapable || (s.state != "in_progress" && s.state != "idle")) return false
        if (environments.isEmpty()) return true
        return environments.any { it.id == s.environmentId && it.status == "online" }
    }

    val filteredSessions: List<SessionSummary>
        get() {
            val byHost = if (selectedHostFilterId.isNullOrBlank()) {
                sessions
            } else {
                sessions.filter { it.environmentId == selectedHostFilterId }
            }
            val filtered = when (filter) {
                SessionFilter.ALL -> byHost
                SessionFilter.LIVE -> byHost.filter(::isLiveSession)
                SessionFilter.HISTORY -> byHost.filterNot(::isLiveSession)
            }
            if (attentionSessions.isEmpty() && pinnedTaskIds.isEmpty() && localPinnedSessionIds.isEmpty()) return filtered
            // Stable sort: pinned always first; within each part needs-action, then unread completions, then server order.
            return filtered.sortedWith(compareBy({ !isPinned(it) }, { session ->
                when (attentionSessions[session.id]) {
                    SessionAttention.NEEDS_ATTENTION -> 0
                    SessionAttention.COMPLETED -> 1
                    else -> 2
                }
            }))
        }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val diagnosticsLog = io.github.rinceyuan.pilot.data.ConnectionDiagnosticsLog.create(application)

    private val resilientDns = ResilientDns(
        cacheFile = java.io.File(application.noBackupFilesDir, "diag/dns_cache.txt"),
        onDiagEvent = { tag, msg -> diagnosticsLog.record(tag, msg) }
    )

    private val attachPerfTracker = io.github.rinceyuan.pilot.data.SessionAttachPerfTracker()

    private val restHttp = OkHttpClient.Builder()
        .dns(resilientDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val wsHttp = OkHttpClient.Builder()
        .dns(resilientDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(45, TimeUnit.SECONDS)
        .build()

    private val tokenStore = TokenStore(application)
    private val deviceAuth = GitHubDeviceAuth(restHttp)
    private val api = CmcApiClient(restHttp, onDiagEvent = { tag, msg -> diagnosticsLog.record(tag, msg) })
    private val quickPhraseAiRefiner = io.github.rinceyuan.pilot.network.QuickPhraseAiRefiner(restHttp)
    private val imageHttp = restHttp.newBuilder()
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val imageClient = io.github.rinceyuan.pilot.network.CopilotImageClient(
        imageHttp,
        onDiagEvent = { tag, msg -> diagnosticsLog.record(tag, msg) }
    )
    private val imageStudioStore = io.github.rinceyuan.pilot.data.ImageStudioStore(application)
    private var imageStudioLoaded = false
    private var imageStudioPersistReady = false
    private val imageStudioSaveVersion = java.util.concurrent.atomic.AtomicLong()
    private var imageStudioJob: Job? = null
    private val aiRefinedQuickPhraseMeta = mutableMapOf<String, Pair<Int, Long>>() // sessionKey -> (turnCount, timestampMs)
    private var aiQuickPhraseJob: Job? = null
    private val ahpClient = AhpSessionClient(wsHttp, api)
    private val taskFeedClient = TaskFeedClient(wsHttp, api)

    private val pinnedPrewarmer = PinnedSessionPrewarmer(
        scope = viewModelScope,
        isEnabled = { _uiState.value.pinnedPrewarmEnabled && !ahpSuspendedForScreenOff },
        isNetworkAllowed = {
            !_uiState.value.isNetworkOffline &&
                (!_uiState.value.pinnedPrewarmWifiOnly || isUnmeteredNetwork())
        },
        isUserAttachBusy = { attachJob?.isActive == true || creatingRemoteSession },
        activeChatSessionId = {
            val st = _uiState.value
            if (st.screen == AppScreen.CHAT) st.activeSessionSummary?.id else null
        },
        resolveToken = { tokenStore.token },
        resolveHost = { envId -> _uiState.value.environments.firstOrNull { it.id == envId && it.status == "online" } },
        isPinned = { session -> isPrewarmTarget(session) },
        loadCachedSnapshot = { uri -> ahpClient.loadCachedSessionSnapshot(uri) },
        runPrewarm = { token, env, uri -> ahpClient.prewarmPinnedSessionSnapshot(token, env, uri) },
        onPrewarmed = { sessionId, snapshot ->
            refreshSessionLastLine(sessionId)
            val cleanTitle = snapshot.sessionTitle.trim()
            if (!isPlaceholderSessionTitle(cleanTitle) && liveTitleCache[sessionId] != cleanTitle) {
                liveTitleCache[sessionId] = cleanTitle
                _uiState.update { st ->
                    st.copy(
                        sessions = st.sessions.map { s ->
                            if (s.id == sessionId && s.name != cleanTitle) s.copy(name = cleanTitle) else s
                        }
                    )
                }
            }
        }
    )

    /** Pinned sessions, those waiting for the user (待办 / 未读) and the ones opened last: the ones opened next. */
    private fun isPrewarmTarget(session: SessionSummary): Boolean {
        val st = _uiState.value
        return st.isPinned(session) || st.attentionSessions[session.id] != null ||
            recentlyOpenedSessions.contains(session.id, System.currentTimeMillis())
    }

    private fun isUnmeteredNetwork(): Boolean {
        val cm = connectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Volatile
    private var lastSyncedBgRefreshAtMs: Long = 0L

    private fun syncPinnedBackgroundSchedule(force: Boolean = false) {
        val st = _uiState.value
        // Option A checks Mission Control REST, which only tracks cloud tasks; host-only local pins
        // have no cloud record and are handled by Option B AHP prewarm instead.
        val hasCloudPinned = st.pinnedTaskIds.isNotEmpty()
        PinnedSessionRefreshScheduler.syncSchedule(
            context = getApplication(),
            enabled = st.pinnedBgRefreshEnabled,
            intervalMinutes = st.pinnedBgRefreshIntervalMinutes,
            hasToken = !tokenStore.token.isNullOrBlank(),
            hasPinnedSessions = hasCloudPinned,
            force = force
        )
    }

    private fun persistPinnedBaselineAndAttention(
        sessions: List<SessionSummary>,
        attention: Map<String, SessionAttention>
    ) {
        val st = _uiState.value
        if (st.pinnedTaskIds.isEmpty() && st.localPinnedSessionIds.isEmpty()) {
            tokenStore.savePinnedObservedStates(emptyMap())
            tokenStore.savePendingPinnedAttention(emptyMap())
            return
        }
        if (sessions.isEmpty()) return
        val pinned = selectPinnedSessions(sessions, st.pinnedTaskIds, st.localPinnedSessionIds)
        val observed = LinkedHashMap<String, String>(pinned.size)
        val pinnedIds = HashSet<String>(pinned.size)
        for (s in pinned) {
            observed[s.id] = s.state
            pinnedIds += s.id
        }
        tokenStore.savePinnedObservedStates(observed)
        tokenStore.savePendingPinnedAttention(attention.filterKeys { it in pinnedIds })
    }

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()
    val liveState: StateFlow<LiveSessionState> = ahpClient.state

    /**
     * Label of the background work the active turn waits on, or null. The CLI keeps a turn whose reply is written out
     * open while attached background work runs (a robocopy held one for hours); 15 s of quiet keeps the pause
     * between two steps, or a long reply still streaming, from flashing it. Shared by the chat and the island.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val backgroundWaitLabel: StateFlow<String?> = ahpClient.state
        .map { backgroundWaitCandidate(it) }
        .distinctUntilChanged()
        .transformLatest { candidate ->
            // Only the background-work label changed (one of two tasks ended): the turn stayed quiet, so the wait is
            // still settled. Restarting the 15 s showed "执行中" again and re-enabled the useless stop path.
            if (candidate != null && candidate.replyKey == settledWaitReplyKey) {
                emit(candidate.label)
                return@transformLatest
            }
            settledWaitReplyKey = null
            emit(null)
            if (candidate != null) {
                delay(BACKGROUND_WAIT_SETTLE_MS)
                settledWaitReplyKey = candidate.replyKey
                emit(candidate.label)
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    @Volatile private var settledWaitReplyKey: Triple<String, Int, Int>? = null

    private data class BackgroundWaitCandidate(val replyKey: Triple<String, Int, Int>, val label: String)

    /** The active turn's reply is written out and only attached background work keeps it open (no settle delay). */
    private fun backgroundWaitCandidate(s: io.github.rinceyuan.pilot.network.LiveSessionState): BackgroundWaitCandidate? {
        val turn = s.turns.lastOrNull { it.isActive } ?: return null
        val running = s.runningBackgroundWork
        if (running.isEmpty() || !AhpParser.isReplyFinished(turn)) return null
        val first = running.first().label.replace('\n', ' ').take(48)
        val label = if (running.size > 1) "$first 等 ${running.size} 个" else first
        val lastText = (turn.parts.last() as ChatPart.Markdown).content.length
        return BackgroundWaitCandidate(Triple(turn.id, turn.parts.size, lastText), label)
    }

    private var authJob: Job? = null
    private var refreshJob: Job? = null
    private var feedDebounceJob: Job? = null
    private var draftSyncJob: Job? = null
    private var completionJob: Job? = null
    private var directoryJob: Job? = null
    private var prewarmJob: Job? = null
    @Volatile
    private var prewarmingHostId: String? = null
    private val lastPrewarmAtByHost = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Unsubscribes the session left for the list once [REOPEN_GRACE_MS] passed without reopening it. */
    private var deferredUnsubscribeJob: Job? = null
    @Volatile
    private var backToSessionsAtMs = 0L
    /** Prewarm postponed until a quick look at the list (and reopen of the chat just left) is unlikely. */
    private var prewarmRetryJob: Job? = null
    /** Hosts of the latest opened sessions, newest first: prewarmed after the pinned ones. */
    private val recentlyOpenedHostIds = ArrayDeque<String>()
    private val recentlyOpenedSessions = io.github.rinceyuan.pilot.network.RecentlyOpenedSessions()
    private val bandAlertCoalescer = io.github.rinceyuan.pilot.wear.BandAlertCoalescer()
    // Declared before init: applyBandAlertSink (run from the constructor) clears it when band alerts are off.
    private val pendingBandAlerts = java.util.concurrent.ConcurrentHashMap<String, PendingBandAlert>()
    private var observedStatesSaveJob: Job? = null
    /** When each session's last "已完成" band notification went out (before init: the band sink is set from it). */
    private val bandDoneNotifiedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val wearBridge = io.github.rinceyuan.pilot.wear.WearBridge(
        context = application,
        scope = viewModelScope,
        diag = { msg -> diagnosticsLog.record("Wear", msg) },
        onMessage = { msg -> handleWearMessage(msg) }
    )
    /** Session the band app shows (null = its list); updates are pushed for it. */
    @Volatile
    private var bandViewingSid: String? = null
    private var lastWearPush: String? = null
    @Volatile private var lastWearHelloAtMs = 0L
    @Volatile
    private var inFlightEnvsDeferred: kotlinx.coroutines.Deferred<List<EnvironmentInfo>>? = null
    /** A live attach failed since the host list was last read: the next forced reconnect re-reads it first. */
    @Volatile
    private var envKeysSuspect = false
    @Volatile
    private var pendingChatSendAtMs: Long = 0L
    @Volatile
    private var pendingChatSendSession: String? = null
    @Volatile
    private var chatFirstDeltaLogged: Boolean = false
    private var attachJob: Job? = null
    private var autoReconnectJob: Job? = null
    private var hostRestartJob: Job? = null
    /** The session [hostRestartJob] recovers; opening another one ends the restart (see openSession). */
    private var hostRestartSessionId: String? = null
    private var probeJob: Job? = null
    private var isOpeningSession = false
    private var lastMarkedReadKey: String? = null
    private val userCancelledPendingIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Pending messages copied into the composer while their withdrawal is in flight: id -> (draft key, text). */
    private val withdrawnPendingTexts = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private var networkChangeJob: Job? = null
    private var screenOffSuspendJob: Job? = null
    private var autoReconnectAttempts = 0
    /** Start of the current live connection (0 = none); a drop after a stable connection refreshes the retry budget. */
    private var liveConnectedSinceMs = 0L
    private var lastBackgroundedAtMs = 0L
    private var activeNetworkHandle: Long? = null
    private var networkCallbackRegistered = false
    private var screenReceiverRegistered = false
    @Volatile
    private var isScreenInteractive = true
    @Volatile
    private var ahpSuspendedForScreenOff = false
        set(value) {
            field = value
            if (!value) hostKeepAliveJob?.cancel()
        }

    private var hostKeepAliveJob: Job? = null

    /** When the screen-off keep-alive last failed for each host: it waits [HOST_KEEPALIVE_RETRY_MS] before the next try. */
    private val hostKeepAliveFailedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val powerManager =
        application.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenTurnedOff()
                Intent.ACTION_SCREEN_ON -> onScreenTurnedOn()
                Intent.ACTION_USER_PRESENT -> onUserUnlockedDevice()
            }
        }
    }
    private val connectivityManager =
        application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = network.networkHandle
            val prevHandle = activeNetworkHandle
            val wasOffline = _uiState.value.isNetworkOffline
            Log.i(CONN_LOG_TAG, "network available handle=$handle prev=$prevHandle wasOffline=$wasOffline")
            diagnosticsLog.record(CONN_LOG_TAG, "network available handle=$handle prev=$prevHandle wasOffline=$wasOffline")
            activeNetworkHandle = handle
            if (wasOffline) {
                _uiState.update { it.copy(isNetworkOffline = false) }
            }
            // Trigger immediate handoff recovery when network switches (Wi-Fi <-> 5G) or returns from offline
            if (wasOffline || (prevHandle != null && prevHandle != handle)) {
                handleNetworkTransition()
            }
        }

        override fun onLost(network: Network) {
            val currentActive = connectivityManager?.activeNetwork
            Log.i(CONN_LOG_TAG, "network lost handle=${network.networkHandle} active=${currentActive?.networkHandle}")
            diagnosticsLog.record(CONN_LOG_TAG, "network lost handle=${network.networkHandle} active=${currentActive?.networkHandle}")
            if (currentActive == null || currentActive.networkHandle == network.networkHandle) {
                if (connectivityManager?.activeNetwork == null) {
                    networkChangeJob?.cancel()
                    autoReconnectJob?.cancel()
                    _uiState.update { it.copy(isNetworkOffline = true) }
                }
            }
        }
    }
    private val memoryCallbacks = object : android.content.ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            // Cached session snapshots are only a fast-switch convenience; drop them when the system is
            // under memory pressure or the process is cached in the background.
            if (shouldDropSnapshotCacheOnTrim(level)) {
                ahpClient.clearSessionSnapshotCache(clearDisk = false)
            }
        }

        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {
            ahpClient.clearSessionSnapshotCache(clearDisk = false)
        }
    }
    private val liveTitleCache = mutableMapOf<String, String>()
    private val discoveredHostSessions = mutableMapOf<String, List<SessionSummary>>()
    /** When each host's session list was last read (phone clock), to weigh it against cloud updates. */
    private val hostListFetchedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val hydratedCloudSessionCache = mutableMapOf<String, SessionSummary>()
    private val hydratedCloudLookupAtMs = mutableMapOf<String, Long>()

    /** Session URI to (when its background tasks were last read, whether any were running). */
    private val backgroundStatusCheckedAt = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Boolean>>()
    private var lastCloudSessions: List<SessionSummary> = emptyList()
    private val lastHostDiscoveryAtMs = mutableMapOf<String, Long>()
    /**
     * Per host, what its last probe listed (ids, states, update times, titles, read bits) and the cooldown now in force.
     * An unchanged list doubles the cooldown up to [HOST_DISCOVERY_MAX_COOLDOWN_MS]; any change resets it: device, 7
     * online hosts were each probed every ~4.5 min (268 full handshakes in 2.8 h) while most of them listed nothing new.
     */
    private val hostDiscoveryBackoff = mutableMapOf<String, Pair<String, Long>>()
    /** In-flight discovery probe per host: a refresh landing mid-probe must not open a second handshake. */
    private val hostDiscoveryJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    @Volatile
    private var lastDashboardRefreshAtMs = 0L
    private val attentionLock = Any()
    private val lastObservedSessionStates = mutableMapOf<String, String>()
    @Volatile
    private var isAppInForeground = true
    private var pendingDeepLinkSessionId: String? = null

    private data class PendingCrossHostAlert(
        val sessionId: String,
        val hostName: String?,
        val sessionTitle: String,
        val attention: SessionAttention
    )

    /**
     * Computes session attention transitions outside [MutableStateFlow.update] CAS loops so
     * [lastObservedSessionStates] is never mutated multiple times on retry and OS notifications
     * are dispatched strictly once.
     */
    private fun reconcileSessionAttention(
        updatedSessions: List<SessionSummary>,
        environments: List<EnvironmentInfo>,
        source: String
    ) {
        val st = _uiState.value
        val foreground = isAppInForeground
        val activeChatSessionId = if (foreground && st.screen == AppScreen.CHAT) st.activeSessionSummary?.id else null
        val currentAttention = st.attentionSessions

        val nextAttention: Map<String, SessionAttention>
        val cancelIds: List<String>
        val toPost: List<PendingCrossHostAlert>
        val candidates: List<PendingCrossHostAlert>
        val newlyTriggered: List<Pair<String, SessionAttention>>
        val flips = mutableListOf<String>()

        synchronized(attentionLock) {
            val nowMs = System.currentTimeMillis()
            val reading = applySessionAttentionReading(
                observedStates = lastObservedSessionStates,
                changedAtMs = attentionChangedAtMs,
                updatedSessions = updatedSessions,
                activeChatSessionId = activeChatSessionId,
                currentAttention = currentAttention,
                nowMs = nowMs,
                seenFinishedSessionId = chatLeftSeenFinished?.takeIf { nowMs - it.second < SEEN_FINISHED_GRACE_MS }?.first
            )
            nextAttention = reading.next
            if (reading.seenFinishedSpent) chatLeftSeenFinished = null
            // Which source flipped which session (device: one session alerted 3 times in 12 s, cause unknown).
            flips += reading.flips
            cancelIds = reading.cancelIds
            newlyTriggered = reading.newlyTriggered
            // Built even when no notification is due now: a completion posts after settling, by the state then.
            run {
                val sessionsById = updatedSessions.associateBy { it.id }
                candidates = newlyTriggered.mapNotNull { (sid, level) ->
                    if (sid == activeChatSessionId && foreground) return@mapNotNull null
                    val session = sessionsById[sid] ?: return@mapNotNull null
                    val hostName = session.environmentId?.let { envId ->
                        environments.firstOrNull { it.id == envId }?.shortHostName
                    }
                    PendingCrossHostAlert(
                        sessionId = sid,
                        hostName = hostName,
                        sessionTitle = session.displayTitle,
                        attention = level
                    )
                }
            }
            toPost = candidates.filter { shouldPostSessionAlert(foreground, st.screen, st.activeSessionSummary?.id, it.sessionId) }
        }

        if (nextAttention != currentAttention) {
            _uiState.update { it.copy(attentionSessions = nextAttention) }
        }
        if (flips.isNotEmpty()) diagnosticsLog.record("Attention", "via $source: ${flips.joinToString("; ")}")
        persistPinnedBaselineAndAttention(updatedSessions, nextAttention)
        scheduleObservedStatesSave()

        val appCtx = getApplication<Application>()
        for (prevId in cancelIds) {
            forgetPendingAlert(prevId)
            CopilotIslandService.cancelCrossHostSessionAlert(appCtx, prevId)
        }
        toPost.filter { it.attention != SessionAttention.COMPLETED }.forEach(::postCrossHostAlert)
        // Completions alert (notification, band) only once they have settled; the band also needs this call-back when no
        // notification is due (app on screen), since nothing else may change in the meantime.
        val newlyCompleted = newlyTriggered.filter { it.second == SessionAttention.COMPLETED }.map { it.first }
        for (sid in newlyCompleted) {
            val osAlert = candidates.firstOrNull { it.sessionId == sid }
            val since = attentionChangedAtMs[sid]
            pendingCompletedAlerts.remove(sid)?.cancel()
            // Off screen the CPU may sleep through the wait (its clock stops): the alert then came only at the next wake.
            val wake = if (!foreground) {
                acquireAlertWakeLock("pilot:alertSettle", COMPLETED_ALERT_SETTLE_MS + COMPLETED_ALERT_LIVE_HOLD_MS + 3_000L)
            } else null
            pendingCompletedAlerts[sid] = viewModelScope.launch {
                try {
                    delay(COMPLETED_ALERT_SETTLE_MS)
                    // The task feed reports the subscribed session idle for seconds mid-turn (device: 已完成 posted, then
                    // withdrawn 1-2.5 s later, 3 of 26 completions); its live stream knows the turn still runs.
                    val holdUntil = System.currentTimeMillis() + COMPLETED_ALERT_LIVE_HOLD_MS
                    var held = false
                    while (liveTurnStillRunning(sid) && System.currentTimeMillis() < holdUntil &&
                        _uiState.value.attentionSessions[sid] == SessionAttention.COMPLETED && attentionChangedAtMs[sid] == since
                    ) {
                        if (!held) diagnosticsLog.record("Attention", "completed alert held ${sid.take(8)}: its live turn still runs")
                        held = true
                        delay(1_000L)
                    }
                    pendingCompletedAlerts.remove(sid)
                    if (_uiState.value.attentionSessions[sid] != SessionAttention.COMPLETED || attentionChangedAtMs[sid] != since) {
                        diagnosticsLog.record(
                            "Attention",
                            "completed alert dropped ${sid.take(8)}: now ${_uiState.value.attentionSessions[sid]} within ${COMPLETED_ALERT_SETTLE_MS / 1000}s (running again or read)"
                        )
                        return@launch
                    }
                    // Decided now: on the list when it finished and gone within the settle, it was never posted; in the
                    // background then and back in the app since, it was posted anyway.
                    osAlert?.takeIf { shouldPostOsAlertNow(sid) }?.let(::postCrossHostAlert)
                    if (wearBridge.bandActive()) sendWearAlerts()
                } finally {
                    runCatching { if (wake?.isHeld == true) wake.release() }
                }
            }
        }
    }

    /** Saves the states the next process starts its transitions from (see TokenStore.getObservedSessionStates). */
    private fun scheduleObservedStatesSave() {
        observedStatesSaveJob?.cancel()
        observedStatesSaveJob = viewModelScope.launch {
            delay(1_000L)
            val listed = _uiState.value.sessions.mapTo(HashSet()) { it.id }
            val states = synchronized(attentionLock) { lastObservedSessionStates.filterKeys { it in listed } }
            withContext(Dispatchers.IO) { tokenStore.saveObservedSessionStates(states) }
        }
    }

    /**
     * The chat on screen is about to leave it (list, another chat, image studio, background). A turn the user watched
     * end there is no news for the list: the feed reports it a second or two later, and then badged it 已完成 and
     * notified (the chat no longer counted as open), e.g. for pressing home right after the reply ended.
     */
    private fun noteChatLeftView() {
        val st = _uiState.value
        val session = st.activeSessionSummary ?: return
        if (!isAppInForeground || st.screen != AppScreen.CHAT) return
        val live = liveState.value
        val turnEnded = live.phase == ConnectionPhase.CONNECTED && live.sessionUri == session.ahpResourceUri &&
            live.activeTurnId == null && live.turns.isNotEmpty()
        chatLeftSeenFinished = if (turnEnded) session.id to System.currentTimeMillis() else null
    }

    /** The chat last left with its turn seen ended, and when; see [noteChatLeftView] and [SEEN_FINISHED_GRACE_MS]. */
    @Volatile
    private var chatLeftSeenFinished: Pair<String, Long>? = null

    private fun liveTurnStillRunning(sessionId: String): Boolean {
        if (ahpSuspendedForScreenOff) return false
        val live = liveState.value
        if (live.phase != ConnectionPhase.CONNECTED || live.activeTurnId == null) return false
        val session = _uiState.value.sessions.firstOrNull { it.id == sessionId } ?: return false
        return isWearSessionCurrent(session)
    }

    private fun shouldPostOsAlertNow(sessionId: String): Boolean {
        val st = _uiState.value
        return shouldPostSessionAlert(isAppInForeground, st.screen, st.activeSessionSummary?.id, sessionId)
    }

    /**
     * [sessionId]'s alert no longer applies (ran again, opened, read elsewhere, removed): nothing of it may still go
     * out, and its next alert needs its own text even within the dedup window. A band alert waiting for its text
     * buzzed for a request already handled on the PC; a fill skipped as a duplicate left the next one generic.
     */
    private fun forgetPendingAlert(sessionId: String) {
        pendingCompletedAlerts.remove(sessionId)?.cancel()
        pendingBandAlerts.remove(sessionId)?.job?.cancel()
        alertDetailStartedAt.keys.removeIf { it.startsWith("$sessionId:") }
    }

    private fun acquireAlertWakeLock(tag: String, timeoutMs: Long): android.os.PowerManager.WakeLock? = runCatching {
        val pm = getApplication<Application>().getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }.getOrNull()

    private fun postCrossHostAlert(alert: PendingCrossHostAlert) {
        CopilotIslandService.notifyCrossHostSessionAttention(
            context = getApplication<Application>(),
            sessionId = alert.sessionId,
            hostName = alert.hostName,
            sessionTitle = alert.sessionTitle,
            attention = alert.attention
        )
        fillCrossHostAlertDetail(alert)
    }

    /** When each session's attention last changed (see [COMPLETED_ALERT_SETTLE_MS]). */
    private val attentionChangedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Completed alerts waiting for their session to stay finished. */
    private val pendingCompletedAlerts = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** One small catch-up of a session at a time, for alert texts (they also run while the screen is off). */
    private val alertDetailMutex = kotlinx.coroutines.sync.Mutex()

    /** When each alert text (session:attention) was last filled in; reconciles run on several threads. */
    private val alertDetailStartedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Replaces the generic text of [alert] with what the session concluded or asks. The alert goes out at once;
     * the session's snapshot is usually older than the event, so it is caught up first (one incremental
     * reconnect, like a prewarm, also while the screen is off) and the alert is then updated silently.
     */
    private fun fillCrossHostAlertDetail(alert: PendingCrossHostAlert) {
        // Two reconciles can both see the same transition as new (device: the same 已完成 filled twice, plus a prewarm,
        // three catch-ups within 6 s); the alert itself is posted once anyway.
        val key = "${alert.sessionId}:${alert.attention}"
        val now = System.currentTimeMillis()
        if (now - (alertDetailStartedAt[key] ?: 0L) < ALERT_DETAIL_DEDUP_MS) return
        alertDetailStartedAt[key] = now
        val fillKey = "${alert.sessionId}:${alert.attention.name}"
        alertFillsInFlight += fillKey
        // The band alert waits for this text; off screen the CPU could sleep through the wait and the catch-up.
        val wake = if (!isAppInForeground) acquireAlertWakeLock("pilot:alertText", ALERT_DETAIL_WAKE_MS) else null
        viewModelScope.launch {
            var filled = false
            try {
                filled = fillCrossHostAlertDetailNow(alert, now)
            } finally {
                runCatching { if (wake?.isHeld == true) wake.release() }
                alertFillsInFlight -= fillKey
                if (!filled) releasePendingBandAlert(alert.sessionId, alert.attention.name)
            }
        }
    }

    /** True once the alert got its text. */
    private suspend fun fillCrossHostAlertDetailNow(alert: PendingCrossHostAlert, now: Long): Boolean {
        // Each give-up says why (device: alerts went out generic with nothing in the log to tell the cause).
        fun giveUp(reason: String): Boolean {
            diagnosticsLog.record("Attention", "alert text not filled ${alert.sessionId.take(8)} ${alert.attention}: $reason")
            return false
        }
        val live = liveState.value
        val session0 = _uiState.value.sessions.firstOrNull { it.id == alert.sessionId } ?: return giveUp("not in the list")
        val isLive = isWearSessionCurrent(session0) && live.turns.isNotEmpty() && !ahpSuspendedForScreenOff
        // The host still appends the turn's last events for a few seconds after the session turns idle (device: 20
        // more actions 5 s later); a catch-up right away could miss the conclusion.
        if (!isLive) {
            // No catch-up will run: the band need not wait for the settle delay either.
            _uiState.value.let { st ->
                if (st.isNetworkOffline) return giveUp("offline")
                if (st.pinnedPrewarmWifiOnly && !isUnmeteredNetwork()) return giveUp("prewarm is Wi-Fi only")
            }
            session0.ahpResourceUri?.takeIf { ahpClient.alertTextTooCostly(it) }?.let {
                diagnosticsLog.record("Attention", "alert text skipped ${alert.sessionId.take(8)}: catching it up is too heavy")
                return false
            }
            // A completion is posted only after staying idle COMPLETED_ALERT_SETTLE_MS: waiting again just delayed the
            // band alert (device: text 14-20 s after the session went idle, 8 s of it waiting).
            if (alert.attention != SessionAttention.COMPLETED) delay(ALERT_DETAIL_SETTLE_MS)
        }
        val st = _uiState.value
        val session = st.sessions.firstOrNull { it.id == alert.sessionId } ?: return giveUp("left the list")
        val turns = if (isLive) {
            liveState.value.turns
        } else {
            if (st.isNetworkOffline || (st.pinnedPrewarmWifiOnly && !isUnmeteredNetwork())) return giveUp("network changed")
            val token = tokenStore.token?.takeIf { it.isNotBlank() } ?: return false
            val env = session.environmentId
                ?.let { id -> st.environments.firstOrNull { it.id == id && it.status == "online" } } ?: return giveUp("host offline")
            val uri = session.ahpResourceUri?.takeIf { it.isNotBlank() } ?: return giveUp("no live uri")
            alertDetailMutex.withLock {
                // The prewarm triggered by the same event may have caught it up already (device: a prewarm, then
                // this 3 s later fetching just 2 more actions): use that snapshot.
                ahpClient.getCachedSessionSnapshot(uri)?.takeIf { it.cachedAtMs >= now - 2_000L }
                    ?: runCatching { ahpClient.prewarmPinnedSessionSnapshot(token, env, uri) }.getOrNull()
                        .also { if (it != null) pinnedPrewarmer.noteCaughtUp(session.id) }
            }?.turns ?: return giveUp("catch-up brought nothing")
        }
        val detail = attentionDetail(turns, alert.attention)
            ?: return giveUp("no text in ${turns.size} turns (last ${turns.lastOrNull()?.id?.take(8)}, live=$isLive)")
        diagnosticsLog.record("Attention", "alert text filled ${alert.sessionId.take(8)} ${alert.attention}")
        CopilotIslandService.notifyCrossHostSessionAttention(
            context = getApplication(),
            sessionId = alert.sessionId,
            hostName = alert.hostName,
            sessionTitle = alert.sessionTitle,
            attention = alert.attention,
            detail = detail,
            update = true
        )
        // The phone alert was gone (opened, dismissed), so the update passed nothing on: the band still gets the text.
        releasePendingBandAlert(alert.sessionId, alert.attention.name, detail)
        refreshSessionLastLine(alert.sessionId)
        return true
    }

    /** What a session waiting for the user asks (question, or the command to approve), else what it concluded. */
    private fun attentionDetail(turns: List<io.github.rinceyuan.pilot.data.ChatTurn>, attention: SessionAttention): String? {
        val p = io.github.rinceyuan.pilot.wear.WearProtocol
        if (attention == SessionAttention.NEEDS_ATTENTION) {
            AhpParser.findPendingInputRequest(turns)?.let { req ->
                val q = req.questions.singleOrNull()
                val text = q?.let { listOf(it.title, it.message).firstOrNull { s -> s.isNotBlank() } } ?: req.message
                if (text.isNotBlank()) return p.clip(text, 300)
            }
            AhpParser.findPendingApprovalTool(turns)?.second?.let { tool ->
                return "待批准：" + p.toolDetail(tool).ifBlank { tool.displayName }.let { p.clip(it, 280) }
            }
        }
        val reply = p.lastReplyText(turns)
        if (reply.isBlank() || reply.startsWith("你：")) return null
        return p.conclusion(reply).takeIf { it.isNotBlank() }
    }

    init {
        io.github.rinceyuan.pilot.data.DebugLogRecorder.startIfDebug(application)
        // Zero-cost "not open on the PC" mark: a turn that failed with "Model M365/... is not available" proves the
        // host woke the session for the phone; a later turn served by a providers.json model proves it is open again.
        viewModelScope.launch {
            // Only a turn seen running on this connection can clear the mark: history replayed after a host restart
            // may end with an old turn that a providers.json model served while the session was open on the PC.
            var seenRunningTurnId: String? = null
            liveState.map { s -> s.sessionUri to s.turns.lastOrNull() }
                .distinctUntilChanged()
                .collect { (uri, turn) ->
                    if (uri == null || turn == null) return@collect
                    if (turn.isActive) {
                        seenRunningTurnId = turn.id
                        return@collect
                    }
                    val finishedLive = turn.id == seenRunningTurnId
                    val notOpen = when {
                        turn.parts.any { p ->
                            (p as? ChatPart.Markdown)?.content?.let(AhpExtrasParser::byokUnavailableModel) != null
                        } -> true
                        finishedLive && turn.state != "error" && turn.modelId?.contains('/') == true -> false
                        else -> return@collect
                    }
                    if (notOpen == (uri in _uiState.value.pcNotOpenSessionUris)) return@collect
                    val next = tokenStore.setPcNotOpenSession(uri, notOpen)
                    _uiState.update { it.copy(pcNotOpenMarks = next) }
                }
        }
        // The chat snapshot does not carry running background shells, so a turn the CLI holds open for one looked
        // like it was still generating. Read them once per attach; live backgroundWork actions keep them current.
        viewModelScope.launch {
            liveState.map { it.phase to it.sessionUri }.distinctUntilChanged().collectLatest { (phase, uri) ->
                if (phase == ConnectionPhase.CONNECTED && uri != null) {
                    // Every attach asked (device: ~0.8 calls per open, ~1.2 s each); a 2-minute throttle skipped only
                    // 3 of 49 since chats are rarely reopened that soon. Asked only when something may be running:
                    // the session meta hints background tasks, a turn is running, autopilot, or it had some last time.
                    // The sheet's refresh still asks on demand.
                    val live = liveState.value
                    val hadSome = backgroundStatusCheckedAt[uri]?.second == true
                    // Autopilot asks for its objective, which a host without getAutopilotObjectiveState never has:
                    // with it every open asked (device: 132 of 132, all mode=autopilot hint=0 idle).
                    val objectiveReadable = !ahpClient.autopilotObjectiveUnsupported(ahpClient.connectedEnvId)
                    val mayHaveSome = live.backgroundTaskHintCount > 0 || live.activeTurnId != null ||
                        (live.sessionMode == "autopilot" && objectiveReadable) || hadSome
                    if (!mayHaveSome) {
                        diagnosticsLog.record("AhpPerf", "background status skipped session=$uri (no hint, idle)")
                    } else {
                        // Never skipped on device (0 of 132): which condition asks decides what to relax next.
                        diagnosticsLog.record(
                            "AhpPerf",
                            "background status asked session=$uri hint=${live.backgroundTaskHintCount} " +
                                "running=${live.activeTurnId != null} mode=${live.sessionMode} hadSome=$hadSome"
                        )
                        runCatchingActive { ahpClient.fetchBackgroundAndAutopilotStatus() }
                        val after = liveState.value
                        if (after.sessionUri == uri) {
                            val has = after.runningBackgroundWork.isNotEmpty() || !after.autopilotObjective?.objective.isNullOrBlank()
                            backgroundStatusCheckedAt[uri] = System.currentTimeMillis() to has
                            tokenStore.setSessionsWithBackgroundWork(backgroundStatusCheckedAt.filterValues { it.second }.keys)
                        }
                    }
                }
            }
        }
        ahpClient.snapshotDiskCache = io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache.create(application)
        ahpClient.cloudHistoryDiskCache = io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache.createCloudHistory(application)
        ahpClient.isMeteredNetwork = { !isUnmeteredNetwork() }
        ahpClient.autoDownloadHistoryOnMetered = tokenStore.autoDownloadHistoryOnMobile
        // Connection diagnostics: record every phase / error / history-state transition and every toast,
        // so a reported "it showed an error" can be traced afterwards.
        viewModelScope.launch {
            liveState
                .map { s ->
                    ConnectionDiagSnapshot(
                        phase = s.phase,
                        errorMessage = s.errorMessage,
                        sessionUri = s.sessionUri,
                        activeStep = s.connectionProgress.steps.firstOrNull { it.state == ConnectStepState.ACTIVE }
                            ?.let { "${it.label}: ${it.detail}" },
                        historyNotSynced = s.isOversizedWithoutHistory,
                        turnCount = s.turns.size
                    )
                }
                .distinctUntilChanged { old, new -> old.copy(turnCount = 0) == new.copy(turnCount = 0) }
                .collect { d ->
                    val line = "state phase=${d.phase} session=${d.sessionUri} step=${d.activeStep} " +
                        "historyNotSynced=${d.historyNotSynced} turns=${d.turnCount} error=${d.errorMessage}"
                    Log.i(CONN_LOG_TAG, line)
                    diagnosticsLog.record(CONN_LOG_TAG, line)
                    val perfLine = attachPerfTracker.onState(
                        phase = d.phase,
                        sessionUri = d.sessionUri,
                        activeStepLabel = d.activeStep,
                        turnCount = d.turnCount,
                        errorMessage = d.errorMessage
                    )
                    if (perfLine != null) {
                        Log.i(CONN_LOG_TAG, perfLine)
                        diagnosticsLog.record("PilotPerf", perfLine)
                    }
                }
        }
        viewModelScope.launch {
            uiState.map { it.toastMessage }.distinctUntilChanged().collect { msg ->
                if (!msg.isNullOrBlank()) {
                    Log.i(CONN_LOG_TAG, "toast: $msg")
                    diagnosticsLog.record(CONN_LOG_TAG, "toast: $msg")
                }
            }
        }
        viewModelScope.launch {
            uiState.map { it.sessionsError }.distinctUntilChanged().collect { err ->
                if (!err.isNullOrBlank()) {
                    Log.w(CONN_LOG_TAG, "sessionsError: $err")
                    diagnosticsLog.record(CONN_LOG_TAG, "sessionsError: $err")
                }
            }
        }
        viewModelScope.launch {
            liveState.collect { s ->
                val sentAt = pendingChatSendAtMs
                if (sentAt <= 0L) return@collect
                if (s.sessionUri != pendingChatSendSession) {
                    pendingChatSendAtMs = 0L
                    return@collect
                }
                val lastTurn = s.turns.lastOrNull() ?: return@collect
                val elapsedMs = System.currentTimeMillis() - sentAt
                if (!chatFirstDeltaLogged && lastTurn.parts.isNotEmpty()) {
                    chatFirstDeltaLogged = true
                    diagnosticsLog.record("ChatPerf", "firstDelta session=${s.sessionUri} ms=$elapsedMs")
                }
                if (s.activeTurnId == null && !lastTurn.isActive && (chatFirstDeltaLogged || elapsedMs > 500L)) {
                    diagnosticsLog.record("ChatPerf", "turnDone session=${s.sessionUri} totalMs=$elapsedMs parts=${lastTurn.parts.size}")
                    pendingChatSendAtMs = 0L
                }
            }
        }
        viewModelScope.launch {
            liveState.map { s -> Triple(s.sessionUri, s.turns.size, s.activeTurnId != null) }
                .distinctUntilChanged()
                .collect { (sessionUri, turnCount, isTurnActive) ->
                    if (sessionUri.isNullOrBlank() || turnCount < 2 || isTurnActive) return@collect
                    val sessionKey = _uiState.value.activeSessionSummary?.id
                        ?: sessionUri.removePrefix("ahp-session:/")
                    if (sessionKey.isBlank()) return@collect
                    // Both session slots pinned: no suggestion would be shown, so none is asked for.
                    val pinned = _uiState.value.sessionQuickPhrases[sessionKey].orEmpty().size
                    if (io.github.rinceyuan.pilot.ui.chat.SessionQuickPhrases.learnedSlots(pinned) == 0) return@collect
                    val prev = aiRefinedQuickPhraseMeta[sessionKey]
                    val nowMs = System.currentTimeMillis()
                    if (!io.github.rinceyuan.pilot.ui.chat.SessionQuickPhrases.shouldRefreshAiQuickPhrases(
                            turnCount = turnCount,
                            lastRefinedTurnCount = prev?.first,
                            lastRefinedAtMs = prev?.second,
                            nowMs = nowMs,
                            isTurnActive = isTurnActive
                        )
                    ) return@collect
                    val token = tokenStore.token?.takeIf { it.isNotBlank() } ?: return@collect
                    val userMsgs = liveState.value.turns.mapNotNull { t -> t.userText.trim().takeIf { it.isNotEmpty() } }
                    if (userMsgs.size < 2) return@collect
                    val title = liveState.value.sessionTitle
                    aiQuickPhraseJob?.cancel()
                    aiQuickPhraseJob = viewModelScope.launch {
                        delay(1500L)
                        if (liveState.value.activeTurnId != null) return@launch
                        val ui = _uiState.value
                        val exclude = (ui.quickPhrases + ui.sessionQuickPhrases[sessionKey].orEmpty() +
                            ui.hiddenLearnedPhrases).toSet()
                        val refined = quickPhraseAiRefiner.refine(
                            token = token,
                            sessionTitle = title,
                            recentUserMessages = userMsgs,
                            excludePhrases = exclude
                        )
                        if (refined != null) {
                            aiRefinedQuickPhraseMeta[sessionKey] = turnCount to System.currentTimeMillis()
                            _uiState.update { st ->
                                st.copy(aiLearnedQuickPhrases = st.aiLearnedQuickPhrases + (sessionKey to refined))
                            }
                        }
                    }
                }
        }
        ahpClient.seedOversizedChatUris(tokenStore.getOversizedChatUris(), tokenStore.getDefinitiveOversizedChatUris())
        ahpClient.cloudHistoryIncompleteChatUris += tokenStore.getCloudHistoryIncompleteChatUris()
        ahpClient.onCloudHistoryIncompleteMarked = { chatUri -> tokenStore.markCloudHistoryIncomplete(chatUri) }
        ahpClient.onCloudHistoryIncompleteUnmarked = { chatUri -> tokenStore.unmarkCloudHistoryIncomplete(chatUri) }
        hydratedCloudLookupAtMs.putAll(tokenStore.getCloudLookupBackoff())
        ahpClient.seedHistoryUnavailableChatUris(tokenStore.getHistoryUnavailableChats())
        tokenStore.getSessionsWithBackgroundWork().forEach { backgroundStatusCheckedAt[it] = 0L to true }
        ahpClient.seedPrewarmProbeClientIds(tokenStore.getPrewarmProbeClientIds())
        ahpClient.importReconnectState(tokenStore.getReconnectState())
        ahpClient.seedReplayDrops(tokenStore.getReplayDrops())
        ahpClient.onReplayDropsChanged = { drops -> tokenStore.setReplayDrops(drops) }
        ahpClient.onPrewarmProbeClientIdsChanged = { ids -> tokenStore.setPrewarmProbeClientIds(ids) }
        ahpClient.seedProbeResumeUnsupported(tokenStore.getProbeResumeUnsupported())
        ahpClient.seedAutopilotObjectiveUnsupported(tokenStore.getAutopilotObjectiveUnsupported())
        ahpClient.onAutopilotObjectiveUnsupportedChanged = { marks -> tokenStore.setAutopilotObjectiveUnsupported(marks) }
        ahpClient.seedReplayDropCounts(tokenStore.getReplayDropCounts())
        ahpClient.onReplayDropCountsChanged = { counts -> tokenStore.setReplayDropCounts(counts) }
        ahpClient.seedResumeIdleLimits(tokenStore.getResumeIdleLimits())
        ahpClient.onResumeIdleLimitsChanged = { limits -> tokenStore.setResumeIdleLimits(limits) }
        ahpClient.onReconnectTicketsChanged = { persistReconnectState() }
        ahpClient.seedBigReplays(tokenStore.getBigReplays())
        ahpClient.onBigReplaysChanged = { values -> tokenStore.setBigReplays(values) }
        ahpClient.seedStaleCloudHistories(tokenStore.getStaleCloudHistories())
        ahpClient.seedHostSeqResets(tokenStore.getHostSeqResets())
        ahpClient.onHostSeqResetsChanged = { values -> tokenStore.setHostSeqResets(values) }
        ahpClient.onStaleCloudHistoriesChanged = { values -> tokenStore.setStaleCloudHistories(values) }
        ahpClient.onProbeResumeUnsupportedChanged = { marks -> tokenStore.setProbeResumeUnsupported(marks) }
        // A chat whose cloud history was empty may still get one exported later; ask again after a day.
        ahpClient.onHistoryUnavailable = { chatUri -> tokenStore.addHistoryUnavailableChat(chatUri, 24 * 60 * 60_000L) }
        recentlyOpenedSessions.restore(tokenStore.getRecentlyOpenedSessions())
        ahpClient.configureParking(tokenStore.getParkedConnectionLimit(), tokenStore.getParkedConnectionMinutes())
        ahpClient.onOversizedChatDetected = { chatUri, definitive ->
            tokenStore.markOversizedChatUri(chatUri, definitive)
        }
        ahpClient.onOversizedChatCleared = { chatUri ->
            tokenStore.unmarkOversizedChatUri(chatUri)
        }
        ahpClient.onDiagEvent = { tag, msg ->
            diagnosticsLog.record(tag, msg)
            if (tag == "AhpPerf" && msg.startsWith("attach start ")) {
                ATTACH_START_REGEX.find(msg)?.let { m ->
                    attachPerfTracker.noteAttachStart(m.groupValues[1], m.groupValues[2].toInt())
                }
            }
        }
        ahpClient.onPendingMessageHandedOff = { id -> onPendingMessageHandedOff(id) }
        ahpClient.onLateSendRejected = { sessionUri, text, reason ->
            viewModelScope.launch {
                val key = sessionUri?.removePrefix("ahp-session:/") ?: return@launch
                _uiState.update { st ->
                    val existing = st.draftFor(key)
                    if (existing.contains(text)) return@update st
                    st.copy(
                        draftMessages = st.draftMessages + (key to if (existing.isBlank()) text else "$existing\n$text"),
                        toastMessage = "$reason，消息已放回输入框"
                    )
                }
            }
        }
        ahpClient.onReauthFailed = {
            envKeysSuspect = true
            diagnosticsLog.record("AhpPerf", "reauth failed: host keys re-read before the next reconnect")
        }
        ahpClient.onCredentialPinFailure = { send ->
            viewModelScope.launch { resendAfterCredentialPinFailure(send) }
        }
        ahpClient.onCloudHistoryIncomplete = { chatUri ->
            viewModelScope.launch {
                if (liveState.value.chatUri != chatUri || _uiState.value.screen != AppScreen.CHAT) return@launch
                val session = _uiState.value.activeSessionSummary ?: return@launch
                diagnosticsLog.record("ChatPerf", "cloud history misses host turns chat=$chatUri -> chat/subscribe")
                openSession(session, fromAutoReconnect = true, reloadFullHistory = true)
            }
        }
        ahpClient.onOptimisticActionRejected = {
            viewModelScope.launch {
                val now = System.currentTimeMillis()
                if (now - lastRejectionResyncAtMs < 5_000L || _uiState.value.screen != AppScreen.CHAT) return@launch
                lastRejectionResyncAtMs = now
                diagnosticsLog.record("ChatPerf", "resync after rejected action session=${liveState.value.sessionUri}")
                val session = _uiState.value.activeSessionSummary ?: return@launch
                // Re-read the chat snapshot on the current socket: a forced reconnect only resumes the transport
                // or replays newer actions (the stale local state stays) and fails in-flight sends. Oversized
                // chats keep their lightweight path instead of downloading the whole transcript.
                openSession(session, fromAutoReconnect = true, reloadFullHistory = !isCurrentChatHeavy())
            }
        }
        ahpClient.onModelCatalogMiss = { send ->
            viewModelScope.launch { resendAfterModelCatalogMiss(send) }
        }
        ahpClient.onTurnAlreadyActive = { send ->
            viewModelScope.launch { resendIntoRunningTurn(send) }
        }
        ahpClient.onFinishedTurnStillActive = { send ->
            viewModelScope.launch { resendAfterEndingFinishedTurn(send) }
        }
        ahpClient.onHostTurnUnrecoverable = { send, _ ->
            if (send != null) {
                restoreUnsentDraft(send, "宿主机卡死在上一轮且无法取消，消息已放回输入框，请点「重启宿主机」或「新会话接力」")
            } else {
                _uiState.update { it.copy(toastMessage = "宿主机卡死在上一轮且无法取消，请点「重启宿主机」或「新会话接力」") }
            }
        }
        val savedLastBgAt = tokenStore.getLastPinnedBgRefreshAtMs()
        lastSyncedBgRefreshAtMs = savedLastBgAt
        PinnedSessionRefreshWorker.isForegroundAppActive = true
        _uiState.update {
            it.copy(
                quickPhrases = tokenStore.getQuickPhrases(),
                sessionQuickPhrases = tokenStore.getAllSessionQuickPhrases(),
                hiddenLearnedPhrases = tokenStore.hiddenLearnedPhrases,
                parkedConnectionLimit = tokenStore.getParkedConnectionLimit(),
                parkedConnectionMinutes = tokenStore.getParkedConnectionMinutes(),
                eyeComfort = tokenStore.getEyeComfortConfig(),
                pinnedBgRefreshEnabled = tokenStore.isPinnedBgRefreshEnabled(),
                pinnedBgRefreshIntervalMinutes = tokenStore.getPinnedBgRefreshIntervalMinutes(),
                pinnedPrewarmEnabled = tokenStore.isPinnedPrewarmEnabled(),
                pinnedPrewarmWifiOnly = tokenStore.isPinnedPrewarmWifiOnly(),
                lastPinnedBgRefreshAtMs = savedLastBgAt,
                steerByDefault = tokenStore.isSteerByDefault(),
                autoDownloadHistoryOnMobile = tokenStore.autoDownloadHistoryOnMobile,
            screenOffHostKeepAlive = tokenStore.screenOffHostKeepAlive,
                lastCreateSessionMode = tokenStore.getLastCreateSessionMode(),
                localPinnedSessionIds = tokenStore.getLocalPinnedSessionIds(),
                pcNotOpenMarks = tokenStore.getPcNotOpenMarks(),
                recentDirectoriesByHost = tokenStore.getRecentDirectories(),
                batteryPromptDismissed = tokenStore.isBatteryPromptDismissed(),
                isBatteryOptimizationIgnored = checkBatteryOptimizationIgnored(),
                isNetworkOffline = connectivityManager?.activeNetwork == null
            )
        }
        isScreenInteractive = checkScreenInteractive()
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                application,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
        runCatching { io.github.rinceyuan.pilot.network.DebugRpcProbe.register(application, viewModelScope, ahpClient) { tokenStore.token } }
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(defaultNetworkCallback)
            networkCallbackRegistered = true
        }
        application.registerComponentCallbacks(memoryCallbacks)
        CopilotIslandService.approvalActionHandler = { turnId, toolCallId, approved ->
            viewModelScope.launch {
                try {
                    handleNotificationApproval(turnId, toolCallId, approved)
                } finally {
                    resleepAfterNotificationAction()
                }
            }
        }
        CopilotIslandService.directReplyHandler = { replyText, requestId ->
            viewModelScope.launch {
                try {
                    handleNotificationDirectReply(replyText, requestId)
                } finally {
                    resleepAfterNotificationAction()
                }
            }
        }
        startWearBridge()
        startSessionLastLines()
        viewModelScope.launch {
            _uiState.map { it.attentionSessions }.distinctUntilChanged().drop(1).collectLatest { attention ->
                delay(1_000L)
                withContext(Dispatchers.IO) { tokenStore.saveAttentionSnapshot(attention) }
            }
        }
        val savedToken = tokenStore.token
        val savedClientId = tokenStore.clientId
        if (!savedToken.isNullOrBlank()) {
            if (savedClientId == GitHubDeviceAuth.CLIENT_ID || savedClientId == "manual") {
                val cachedSnapshot = tokenStore.loadDashboardSnapshot()
                synchronized(attentionLock) {
                    cachedSnapshot?.sessions?.forEach { s -> lastObservedSessionStates[s.id] = s.state }
                    // Newer than the snapshot (task feed changes since its last refresh), then the worker's pinned ones.
                    lastObservedSessionStates.putAll(tokenStore.getObservedSessionStates())
                    lastObservedSessionStates.putAll(tokenStore.getPinnedObservedStates())
                }
                // Badges of sessions not pinned survived no restart. The worker's data decides for every session it
                // tracks: one it dropped (running again, archived) must not come back from this older snapshot, where a
                // stale 已完成 would also block that session's next completion alert.
                val workerTracked = tokenStore.getPinnedObservedStates().keys
                val pendingPinnedAttention = tokenStore.getAttentionSnapshot().filterKeys { it !in workerTracked } +
                    tokenStore.getPendingPinnedAttention()
                _uiState.update {
                    it.copy(
                        screen = AppScreen.SESSIONS,
                        userLogin = tokenStore.login.orEmpty(),
                        environments = cachedSnapshot?.environments.orEmpty(),
                        // Older snapshots may contain the same session twice.
                        sessions = cachedSnapshot?.sessions.orEmpty().distinctBy { it.id },
                        pinnedTaskIds = cachedSnapshot?.pinnedTaskIds.orEmpty(),
                        attentionSessions = pendingPinnedAttention
                    )
                }
                syncPinnedBackgroundSchedule()
                refreshDashboard()
                taskFeedClient.start(viewModelScope, savedToken)
            } else {
                // Legacy token minted by passive-only client_id; require a one-time re-login for active write access
                tokenStore.clear()
                _uiState.update {
                    it.copy(
                        screen = AppScreen.LOGIN,
                        authError = "已升级为可写控制授权模式，请重新登录一次以启用手机端发送回复"
                    )
                }
            }
        }

        // Observe Mission Control real-time TaskFeed WebSocket
        viewModelScope.launch {
            taskFeedClient.authFailed.collect { failed ->
                if (failed) {
                    _uiState.update { it.copy(sessionsError = "GitHub 登录凭据已失效 (HTTP 401)，请退出重新登录") }
                }
            }
        }
        viewModelScope.launch {
            taskFeedClient.isConnected.collect { connected ->
                PinnedSessionRefreshWorker.isTaskFeedLive = connected
                _uiState.update { it.copy(taskFeedConnected = connected) }
            }
        }
        viewModelScope.launch {
            taskFeedClient.events.collect { ev ->
                var latestSessions: List<SessionSummary> = emptyList()
                var latestEnvs: List<EnvironmentInfo> = emptyList()
                val newState = ev.state?.takeIf { it.isNotBlank() }
                val newUpdatedAt = ev.updatedAt?.takeIf { it.isNotBlank() }
                // A task can list several sessions; the event describes only its latest one. Patching all of
                // them flipped finished sessions to running and then badged / notified each one as completed.
                val targetId = ev.latestSessionId?.takeIf { it.isNotBlank() }
                fun patch(list: List<SessionSummary>): List<SessionSummary> = list.mapNotNull { s ->
                    when {
                        s.taskId != ev.taskId -> s
                        !ev.archivedAt.isNullOrBlank() -> null
                        targetId != null && s.id != targetId -> s
                        else -> s.copy(state = newState ?: s.state, lastUpdatedAt = newUpdatedAt ?: s.lastUpdatedAt)
                    }
                }
                val nowMs = System.currentTimeMillis()
                _uiState.update { st ->
                    val updated = sortByRecentActivity(patch(st.sessions))
                    latestSessions = updated
                    latestEnvs = st.environments
                    st.copy(sessions = updated)
                }
                val archivedIds = if (ev.archivedAt.isNullOrBlank()) emptyList() else
                    (_uiState.value.attentionSessions.keys.toList()).filter { sid ->
                        (lastCloudSessions + discoveredHostSessions.values.flatten()).any { it.id == sid && it.taskId == ev.taskId }
                    }
                lastCloudSessions = patch(lastCloudSessions)
                // Archived elsewhere (PC / web): the list drops it, but missing sessions keep their badge and alert.
                archivedIds.forEach(::dropSessionAttention)
                if (ev.archivedAt.isNullOrBlank() && (newState != null || newUpdatedAt != null)) {
                    latestSessions.filter { it.taskId == ev.taskId && (targetId == null || it.id == targetId) }
                        .forEach { feedSessionPatches[it.id] = FeedSessionPatch(newState, newUpdatedAt, nowMs) }
                    // Activity on a host: its list (read bits, live sessions) is worth reading again at the base cooldown.
                    latestSessions.filter { it.taskId == ev.taskId }.mapNotNull { it.environmentId }
                        .forEach { hostDiscoveryBackoff.remove(it) }
                    feedSessionPatches.entries.removeIf { nowMs - it.value.atMs > 10 * 60_000L }
                }
                reconcileSessionAttention(latestSessions, latestEnvs, "feed")
                // Running again: a prewarm queued for its finish would catch it mid-turn (it may no longer be a target).
                latestSessions.filter { it.taskId == ev.taskId && (targetId == null || it.id == targetId) }
                    .forEach { pinnedPrewarmer.noteSessionState(it.id, it.state) }
                // Screen off: still post attention notifications above, but skip REST dashboard refreshes
                if (!isScreenInteractive || !checkScreenInteractive()) return@collect
                if (ev.archivedAt.isNullOrBlank()) {
                    val affectedPinned = latestSessions.filter { s ->
                        s.taskId == ev.taskId &&
                            (targetId == null || s.id == targetId) &&
                            isPrewarmTarget(s)
                    }
                    if (affectedPinned.isNotEmpty()) {
                        pinnedPrewarmer.enqueue(affectedPinned, requireNewerThanCache = false)
                    }
                }
                feedDebounceJob?.cancel()
                feedDebounceJob = viewModelScope.launch {
                    delay(900L)
                    if (!checkScreenInteractive()) return@launch
                    // In chat the feed event above already patched the list state; only do a full REST
                    // refresh occasionally so a busy host does not trigger 4 requests per event.
                    val sinceLast = System.currentTimeMillis() - lastDashboardRefreshAtMs
                    if (_uiState.value.screen == AppScreen.CHAT && sinceLast < CHAT_FEED_REFRESH_MIN_INTERVAL_MS) {
                        return@launch
                    }
                    // The list too: a busy host sends an event every few seconds and each refresh is 4 requests
                    // (device: a refresh every 2-9 s). Wait out the interval instead of dropping the refresh, so
                    // the last event of a burst is still followed by one (a new event restarts this job).
                    if (sinceLast < LIST_FEED_REFRESH_MIN_INTERVAL_MS) delay(LIST_FEED_REFRESH_MIN_INTERVAL_MS - sinceLast)
                    if (!checkScreenInteractive()) return@launch
                    refreshDashboard()
                }
            }
        }

        // React promptly when WebPubSub broadcasts host_offline / host_online envelopes
        viewModelScope.launch {
            ahpClient.hostStatusEvents.collect { evt ->
                val newStatus = if (evt.isOnline) "online" else "offline"
                if (evt.isOnline) {
                    // A host that just came online must be re-probed on the next refresh despite the cooldown
                    lastHostDiscoveryAtMs.remove(evt.environmentId)
        hostDiscoveryBackoff.remove(evt.environmentId)
                }
                _uiState.update { st ->
                    val updatedEnvs = st.environments.map { env ->
                        if (env.id == evt.environmentId) env.copy(status = newStatus) else env
                    }
                    st.copy(environments = updatedEnvs)
                }
                if (evt.isOnline) leaveReadOnlyIfHostBack()
                delay(1_200L)
                // Screen off: the status chip is already updated; unlock / resume will refresh the list.
                if (checkScreenInteractive()) {
                    refreshDashboard()
                }
            }
        }

        // Copilot CLI drops the chat's pending (queued or steering) messages when a turn is cancelled; give them
        // back to the user. A steering message the turn consumed was removed while it still ran, so it is not here.
        viewModelScope.launch {
            var prevSessionUri: String? = null
            var prevQueued: List<PendingChatMessage> = emptyList()
            ahpClient.state.collect { live ->
                val queued = live.pendingMessages
                if (live.sessionUri == prevSessionUri && prevQueued.isNotEmpty()) {
                    val removed = prevQueued.filter { p -> queued.none { it.id == p.id } && p.id !in userCancelledPendingIds }
                    if (removed.isNotEmpty() && live.activeTurnId == null && live.turns.lastOrNull()?.state == "cancelled") {
                        restoreDroppedQueuedMessages(live.sessionUri, removed)
                    }
                }
                prevSessionUri = live.sessionUri
                prevQueued = queued
            }
        }

        // reconnect only restores root/session/chat; terminal and automation channels must be re-subscribed.
        viewModelScope.launch {
            ahpClient.state
                .map { it.phase == ConnectionPhase.CONNECTED }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) runCatching { ahpClient.resubscribeExtraChannels() }
                }
        }

        // Observe combined UI + live state for:
        // 1. Syncing real AHP session titles back into the session list cache
        // 2. Automatic backoff reconnect on transient Broken pipe / socket drops
        // 3. Keeping Xiaomi HyperOS Super Island / Android 16-17 Live Update notification in sync
        viewModelScope.launch {
            combine(ahpClient.state, _uiState, backgroundWaitLabel) { live, ui, wait -> Triple(live, ui, wait) }.collect { (live, ui, waitLabel) ->
                val liveSessionId = live.sessionUri
                    ?.removePrefix("ahp-session:/")
                    ?.takeIf { it.isNotBlank() }
                if (
                    live.phase == ConnectionPhase.CONNECTED &&
                    liveSessionId != null &&
                    !isPlaceholderSessionTitle(live.sessionTitle)
                ) {
                    val cleanTitle = live.sessionTitle.trim()
                    if (liveTitleCache[liveSessionId] != cleanTitle) {
                        liveTitleCache[liveSessionId] = cleanTitle
                        _uiState.update { st ->
                            val updatedSessions = st.sessions.map { s ->
                                if (s.id == liveSessionId && s.name != cleanTitle) s.copy(name = cleanTitle) else s
                            }
                            val updatedActive = st.activeSessionSummary?.let { cur ->
                                if (cur.id == liveSessionId && cur.name != cleanTitle) cur.copy(name = cleanTitle) else cur
                            }
                            st.copy(sessions = updatedSessions, activeSessionSummary = updatedActive)
                        }
                    }
                }
                if (live.phase == ConnectionPhase.CONNECTED && live.workingDirectory.isNotBlank()) {
                    val cleanDir = TokenStore.normalizeDirectoryForStorage(live.workingDirectory)
                    // openSession publishes the new activeSessionSummary before the live state is reset, so the
                    // previous session's directory must not be attributed to the newly opened session's host.
                    val active = ui.activeSessionSummary?.takeIf { it.id == liveSessionId }
                    val hostId = active?.let { it.environmentId?.takeIf { id -> id.isNotBlank() } ?: ui.onlineHost?.id }
                    if (cleanDir != null && !hostId.isNullOrBlank()) {
                        val topKey = ui.recentDirectoriesByHost[hostId]?.firstOrNull()
                            ?.let { TokenStore.directoryDedupKey(it) }
                        val newKey = TokenStore.directoryDedupKey(cleanDir)
                        val needsRecord = topKey != newKey
                        val needsSessionBackfill = liveSessionId != null &&
                            ui.sessions.any { it.id == liveSessionId && it.workingDirectory != cleanDir }
                        if (needsRecord || needsSessionBackfill) {
                            val updatedDirs = if (needsRecord) {
                                tokenStore.recordRecentDirectory(hostId, cleanDir)
                            } else {
                                ui.recentDirectoriesByHost
                            }
                            _uiState.update { st ->
                                val updatedSessions = if (liveSessionId != null) {
                                    st.sessions.map { s ->
                                        if (s.id == liveSessionId && s.workingDirectory != cleanDir) {
                                            s.copy(workingDirectory = cleanDir)
                                        } else s
                                    }
                                } else st.sessions
                                val updatedActive = st.activeSessionSummary?.let { cur ->
                                    if (liveSessionId != null && cur.id == liveSessionId && cur.workingDirectory != cleanDir) {
                                        cur.copy(workingDirectory = cleanDir)
                                    } else cur
                                }
                                st.copy(
                                    recentDirectoriesByHost = updatedDirs,
                                    sessions = updatedSessions,
                                    activeSessionSummary = updatedActive
                                )
                            }
                        }
                    }
                }

                val activeSession = ui.activeSessionSummary
                val inLiveChat = ui.screen == AppScreen.CHAT &&
                    activeSession != null &&
                    activeSession.isLiveCapable &&
                    live.phase != ConnectionPhase.READ_ONLY_HISTORY

                if (live.phase == ConnectionPhase.READ_ONLY_HISTORY) returnDeferredSendToDraft("会话已转为只读历史")
                if (!inLiveChat) {
                    autoReconnectJob?.cancel()
                    probeJob?.cancel()
                    autoReconnectAttempts = 0
                    liveConnectedSinceMs = 0L
                    CopilotIslandService.stop(getApplication())
                    return@collect
                }

                // While suspended for screen-off power saving, do not auto-reconnect or restart the FGS.
                if (ahpSuspendedForScreenOff) {
                    return@collect
                }

                when (live.phase) {
                    ConnectionPhase.CONNECTED -> {
                        // The retry budget is refreshed only once the connection proved stable (see
                        // maybeScheduleAutoReconnect); resetting here would let a socket that drops right after
                        // every attach retry at the shortest delay forever.
                        if (liveConnectedSinceMs == 0L) liveConnectedSinceMs = System.currentTimeMillis()
                        autoReconnectJob?.cancel()
                        ui.deferredSend?.takeIf { d ->
                            d.sessionKey == activeSession.id && (d.sessionUri == null || d.sessionUri == live.sessionUri)
                        }?.let { deferred -> flushDeferredSend(deferred) }
                        pendingNewSessionModel?.takeIf { it.sessionUri == live.sessionUri }?.let { pending ->
                            pendingNewSessionModel = null
                            // Auto too: see createAndAttachSession (the host default may be a providers.json model).
                            pending.modelId?.trim()?.takeIf { it.isNotEmpty() }
                                ?.let { ahpClient.selectModel(it) }
                            pending.effort?.trim()?.takeIf { it.isNotEmpty() }?.let { ahpClient.selectReasoningEffort(it) }
                            pending.tier?.trim()?.takeIf { it.isNotEmpty() }?.let { ahpClient.selectContextTier(it) }
                        }
                        // Sync "seen" back to the host so the PC / other clients stop flagging it unread. Only while that
                        // chat is on screen: after going back to the list the socket stays subscribed to the last session,
                        // and marking its next finished turn read made the host's read bit wipe the phone's own unread badge.
                        val lastTurn = live.turns.lastOrNull()
                        val ui = _uiState.value
                        val viewingThisChat = ui.screen == AppScreen.CHAT &&
                            ui.activeSessionSummary?.id == live.sessionUri?.removePrefix("ahp-session:/")
                        if (isAppInForeground && isScreenInteractive && viewingThisChat && lastTurn != null && !lastTurn.isActive) {
                            val readKey = "${live.sessionUri}|${lastTurn.id}"
                            if (readKey != lastMarkedReadKey && runCatching { ahpClient.markCurrentSessionRead() }.getOrDefault(false)) {
                                lastMarkedReadKey = readKey
                                diagnosticsLog.record("Attention", "marked read on host session=${live.sessionUri} turn=${lastTurn.id}")
                            }
                        }
                    }
                    ConnectionPhase.ERROR, ConnectionPhase.DISCONNECTED -> {
                        if (liveConnectedSinceMs > 0L) {
                            if (System.currentTimeMillis() - liveConnectedSinceMs >= STABLE_CONNECTION_MS) autoReconnectAttempts = 0
                            liveConnectedSinceMs = 0L
                        }
                        // openSession switches to CHAT before launching its attach job; the stale phase seen in
                        // that window belongs to the previous connection and must not burn a retry.
                        if (!isOpeningSession && attachJob?.isActive != true) {
                            maybeScheduleAutoReconnect(activeSession, live.errorMessage)
                        }
                    }
                    else -> liveConnectedSinceMs = 0L
                }

                val activeTool = live.turns.lastOrNull()?.parts
                    ?.filterIsInstance<ChatPart.ToolCall>()
                    ?.lastOrNull { it.status == ToolCallStatus.RUNNING }
                    ?.displayName

                CopilotIslandService.update(
                    getApplication(),
                    IslandStatusSnapshot(
                        sessionTitle = live.sessionTitle.ifBlank { activeSession.displayTitle },
                        phase = live.phase,
                        isGenerating = live.activeTurnId != null && waitLabel == null,
                        waitingOnBackground = waitLabel,
                        isCompacting = live.compaction.isCompacting,
                        isWaitingForApproval = live.hasPendingApproval,
                        isWaitingForInput = live.hasPendingInput,
                        hasTurns = live.turns.isNotEmpty(),
                        activeToolName = activeTool,
                        usagePercent = live.usageInfo?.usagePercent,
                        isReconnecting = autoReconnectJob?.isActive == true
                    )
                )

                // High-priority attention alert when Copilot pauses for tool approval, auth, or user input
                val pendingApprovalPair = AhpParser.findPendingApprovalTool(live.turns)
                val authRequiredPair = AhpParser.findAuthRequiredTool(live.turns)
                val pendingInputReq = AhpParser.findPendingInputRequest(live.turns)
                val sessionAlert = live.inputNeededAlerts.firstOrNull()
                val titleForAlert = live.sessionTitle.ifBlank { activeSession.displayTitle }
                // The chat it is about is on screen: posted without popping up or sounding (the user asked).
                val alertOnScreen = isAppInForeground && _uiState.value.screen == AppScreen.CHAT
                when {
                    pendingApprovalPair != null -> {
                        val (turnIdForAlert, pendingTool) = pendingApprovalPair
                        val isResultConfirm = pendingTool.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION
                        CopilotIslandService.notifyAttentionNeeded(
                            context = getApplication(),
                            sessionId = activeSession.id,
                            quiet = alertOnScreen,
                            alertKey = "tool:${pendingTool.id}:${pendingTool.status}",
                            title = "需要远程审批 · $titleForAlert",
                            body = pendingTool.confirmationTitle.ifBlank { pendingTool.displayName },
                            approvalTurnId = if (!isResultConfirm) turnIdForAlert else null,
                            approvalToolCallId = if (!isResultConfirm) pendingTool.id else null
                        )
                    }
                    authRequiredPair != null -> {
                        val (_, authTool) = authRequiredPair
                        CopilotIslandService.notifyAttentionNeeded(
                            context = getApplication(),
                            sessionId = activeSession.id,
                            quiet = alertOnScreen,
                            alertKey = "auth:${authTool.id}",
                            title = "需要完成工具授权 · $titleForAlert",
                            body = authTool.authDescription.ifBlank { "${authTool.displayName} 需要二次授权认证" }
                        )
                    }
                    pendingInputReq != null -> {
                        val replyHint = inputRequestReplyHint(pendingInputReq)
                        CopilotIslandService.notifyAttentionNeeded(
                            context = getApplication(),
                            sessionId = activeSession.id,
                            quiet = alertOnScreen,
                            alertKey = "input:${pendingInputReq.id}",
                            title = "Copilot 正在等你回答 · $titleForAlert",
                            body = pendingInputReq.message.ifBlank {
                                if (replyHint != null) "下拉可直接回复，或打开 App 查看选项" else "打开 App 回答"
                            },
                            allowDirectReply = replyHint != null,
                            replyPlaceholder = replyHint ?: "直接回答 Copilot…",
                            replyRequestId = pendingInputReq.id
                        )
                    }
                    sessionAlert != null -> {
                        CopilotIslandService.notifyAttentionNeeded(
                            context = getApplication(),
                            sessionId = activeSession.id,
                            quiet = alertOnScreen,
                            alertKey = "alert:${sessionAlert.id}",
                            title = "需要远程介入 · $titleForAlert",
                            body = sessionAlert.message.ifBlank { sessionAlert.title.ifBlank { "电脑端 Copilot 正在等待你的确认" } },
                            allowDirectReply = true,
                            replyPlaceholder = "发送快捷指令…"
                        )
                    }
                    else -> CopilotIslandService.cancelAttentionAlert(getApplication())
                }
            }
        }
    }

    private fun maybeScheduleAutoReconnect(session: SessionSummary, errorMessage: String?) {
        // While the device has no active network or an orchestrated host restart is polling for recovery,
        // hold retry budget so background reconnect does not race with the restart flow.
        if (_uiState.value.isNetworkOffline || hostRestartJob?.isActive == true) return
        val err = errorMessage.orEmpty()
        val isNonRetryable = err.contains("HTTP 401") ||
            err.contains("HTTP 403") ||
            err.contains("passive") ||
            isSessionNotFoundRpcError(err) ||
            err.contains("未找到该活跃会话")
        if (isNonRetryable || autoReconnectJob?.isActive == true || autoReconnectAttempts >= AUTO_RECONNECT_MAX_ATTEMPTS) {
            if (autoReconnectJob?.isActive != true) returnDeferredSendToDraft("连接未恢复")
            Log.i(
                CONN_LOG_TAG,
                "auto-reconnect not scheduled (nonRetryable=$isNonRetryable, pending=${autoReconnectJob?.isActive == true}, " +
                    "attempts=$autoReconnectAttempts): $err"
            )
            return
        }

        val attempt = autoReconnectAttempts
        Log.i(CONN_LOG_TAG, "auto-reconnect #${attempt + 1} scheduled for ${session.id}: $err")
        autoReconnectAttempts += 1
        val delayMs = when (attempt) {
            0 -> 1_200L
            1 -> 2_500L
            2 -> 5_000L
            3 -> 10_000L
            4 -> 18_000L
            else -> 25_000L
        }
        diagnosticsLog.record("Reconnect", "schedule attempt=#$autoReconnectAttempts delay=${delayMs}ms session=${session.id}")
        autoReconnectJob = viewModelScope.launch {
            delay(delayMs)
            val ui = _uiState.value
            if (ui.isNetworkOffline) return@launch
            if (ui.screen == AppScreen.CHAT && ui.activeSessionSummary?.id == session.id) {
                val phase = liveState.value.phase
                if (phase == ConnectionPhase.ERROR || phase == ConnectionPhase.DISCONNECTED) {
                    diagnosticsLog.record("Reconnect", "fire attempt=#$autoReconnectAttempts phase=$phase session=${session.id}")
                    openSession(session, forceReconnect = true, fromAutoReconnect = true)
                }
            }
        }
    }

    fun updateDraft(sessionKey: String, text: String) {
        if (sessionKey.isBlank()) return
        _uiState.update { st ->
            val updated = st.draftMessages.toMutableMap()
            if (text.isEmpty()) updated.remove(sessionKey) else updated[sessionKey] = text
            st.copy(draftMessages = updated)
        }
        val expectedSessionUri = liveState.value.sessionUri
        if (liveState.value.phase == ConnectionPhase.CONNECTED && !expectedSessionUri.isNullOrBlank()) {
            draftSyncJob?.cancel()
            draftSyncJob = viewModelScope.launch {
                delay(700L)
                if (liveState.value.phase == ConnectionPhase.CONNECTED &&
                    liveState.value.sessionUri == expectedSessionUri
                ) {
                    runCatching { ahpClient.syncDraftToHost(text) }
                }
            }
        }
    }

    fun applyRemoteDraft(sessionKey: String) {
        val remote = liveState.value.remoteDraftText?.takeIf { it.isNotBlank() } ?: return
        ahpClient.consumeRemoteDraft()
        if (sessionKey.isBlank()) return
        _uiState.update { st ->
            val updated = st.draftMessages.toMutableMap()
            updated[sessionKey] = remote
            st.copy(draftMessages = updated)
        }
    }

    fun dismissRemoteDraft() {
        ahpClient.consumeRemoteDraft()
    }

    fun dismissAutoTierFailure() {
        ahpClient.dismissAutoTierFailure()
    }

    fun renameCurrentSession(newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        val ok = runCatching { ahpClient.renameSession(clean) }.getOrDefault(false)
        if (!ok) {
            _uiState.update { it.copy(toastMessage = "连接已断开，重命名未发送") }
            return
        }
        val activeId = _uiState.value.activeSessionSummary?.id
            ?: liveState.value.sessionUri?.removePrefix("ahp-session:/")
        if (!activeId.isNullOrBlank()) {
            liveTitleCache[activeId] = clean
            _uiState.update { st ->
                st.copy(
                    sessions = st.sessions.map { if (it.id == activeId) it.copy(name = clean) else it },
                    activeSessionSummary = st.activeSessionSummary?.let { if (it.id == activeId) it.copy(name = clean) else it },
                    toastMessage = "会话已重命名为：$clean"
                )
            }
        }
    }

    fun refreshCheckpoints() {
        viewModelScope.launch {
            runCatchingActive { ahpClient.refreshCheckpoints() }
        }
    }

    fun readCheckpoint(checkpointNumber: Int) {
        viewModelScope.launch {
            runCatchingActive { ahpClient.readCheckpoint(checkpointNumber) }
        }
    }

    fun rejectPlanWithFeedback(requestId: String, feedback: String) {
        // Without the decline the plan question stays open and the feedback would queue behind it (again on
        // every retry).
        if (!completeInputRequest(requestId, "decline", emptyMap())) return
        val trimmed = feedback.trim()
        if (trimmed.isNotEmpty()) {
            val sessionUri = liveState.value.sessionUri
            viewModelScope.launch {
                delay(350L)
                // Switched chats meanwhile: the feedback belongs to the plan's session.
                if (liveState.value.sessionUri != sessionUri) return@launch
                // The composer's images belong to the message being written there, not to this feedback.
                sendReply("请按以下意见修改计划：\n$trimmed", sendAsSteering = false, attachmentsOverride = emptyList())
            }
        }
    }

    fun startDeviceLogin() {
        authJob?.cancel()
        authJob = viewModelScope.launch {
            _uiState.update { it.copy(isAuthLoading = true, authError = null, deviceCode = null) }
            try {
                val dc = deviceAuth.requestDeviceCode()
                _uiState.update { it.copy(deviceCode = dc, isAuthLoading = true) }
                val token = deviceAuth.pollForAccessToken(dc)
                completeLoginWithToken(token, GitHubDeviceAuth.CLIENT_ID)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The code is dead now (expired / denied / polling gave up): drop it so the login button comes back.
                _uiState.update {
                    it.copy(
                        isAuthLoading = false,
                        deviceCode = null,
                        authError = e.message ?: "登录失败"
                    )
                }
            }
        }
    }

    fun cancelDeviceLogin() {
        authJob?.cancel()
        _uiState.update { it.copy(isAuthLoading = false, deviceCode = null, authError = null) }
    }

    fun loginWithManualToken(rawToken: String) {
        val trimmed = rawToken.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(authError = "请输入有效的 GitHub OAuth Token") }
            return
        }
        authJob?.cancel()
        authJob = viewModelScope.launch {
            _uiState.update { it.copy(isAuthLoading = true, authError = null) }
            try {
                completeLoginWithToken(trimmed, "manual")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isAuthLoading = false,
                        authError = e.message ?: "Token 校验失败"
                    )
                }
            }
        }
    }

    private suspend fun completeLoginWithToken(token: String, clientId: String) {
        val user = api.getCurrentUser(token)
        if (!tokenStore.login.equals(user.login, ignoreCase = true)) {
            // Reaching the login screen without logout() (unreadable token, legacy client id) keeps the previous
            // owner's encrypted transcripts, image boards and prefs; none of it may carry over to another account.
            tokenStore.clear()
            ahpClient.clearSessionSnapshotCache()
            imageStudioJob?.cancel()
            imageStudioLoaded = false
            imageStudioPersistReady = false
            withContext(Dispatchers.IO) { imageStudioStore.clearAll() }
        }
        tokenStore.saveSession(token, user, clientId)
        _uiState.update {
            it.copy(
                screen = AppScreen.SESSIONS,
                userLogin = user.login,
                isAuthLoading = false,
                deviceCode = null,
                authError = null
            )
        }
        refreshDashboard()
        taskFeedClient.onTokenValidated(viewModelScope, token)
        taskFeedClient.start(viewModelScope, token)
    }

    fun exportDiagnosticLogsToUri(uri: Uri) {
        viewModelScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val content = diagnosticsLog.exportText()
                    val resolver = getApplication<Application>().contentResolver
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("无法打开目标文件")
                }
            }
            _uiState.update {
                it.copy(
                    toastMessage = result.fold(
                        onSuccess = { "诊断日志已导出（已自动脱敏）" },
                        onFailure = { err -> "导出诊断日志失败: ${err.message ?: "写入异常"}" }
                    )
                )
            }
        }
    }

    /**
     * Writes the (redacted) diagnostics log straight onto a host computer over the live connection, for users
     * who cannot move a file off the phone. It goes to `pilot-diagnostics` in the working directory of the host's
     * latest session (a directory the host already trusts), else the host's default directory.
     */
    fun sendDiagnosticLogsToHost() {
        val token = tokenStore.token ?: return
        val st = _uiState.value
        val host = resolveHost(st.selectedHostFilterId)
        if (host == null) {
            _uiState.update { it.copy(toastMessage = "没有在线的电脑，无法发送诊断日志") }
            return
        }
        val sessionDir = st.sessions
            .filter { it.environmentId == host.id && !it.workingDirectory.isNullOrBlank() }
            .maxByOrNull { it.lastUpdatedAt.orEmpty() }
            ?.workingDirectory
        val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.now())
        viewModelScope.launch {
            _uiState.update { it.copy(toastMessage = "正在发送诊断日志到 ${host.name.ifBlank { "电脑" }}…") }
            val result = try {
                val content = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { diagnosticsLog.exportText() }
                Result.success(
                    ahpClient.writeHostTextFile(token, host, sessionDir, "pilot-diagnostics", "pilot-diag-$stamp.log", content) { grant ->
                        askWorkspaceGrant(grant.uri, grant.write, purpose = "保存诊断日志")
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            _uiState.update {
                it.copy(
                    toastMessage = result.fold(
                        onSuccess = { path -> "诊断日志已发送到电脑（已脱敏）：$path" },
                        onFailure = { err -> "发送诊断日志失败: ${err.message ?: "写入异常"}" }
                    )
                )
            }
        }
    }

    fun clearLocalCache() {
        pinnedPrewarmer.cancelAll(clearCooldowns = true)
        lastSyncedBgRefreshAtMs = 0L
        tokenStore.clearCacheOnly()
        resilientDns.clearCache()
        diagnosticsLog.clear()
        ahpClient.clearOversizedChatUris()
        ahpClient.clearSessionSnapshotCache()
        liveTitleCache.clear()
        hydratedCloudSessionCache.clear()
        hydratedCloudLookupAtMs.clear()
        backgroundStatusCheckedAt.clear()
        ahpClient.forgetPrewarmProbeClients()
        lastHostDiscoveryAtMs.clear()
        hostDiscoveryBackoff.clear()
        _uiState.update {
            it.copy(
                lastPinnedBgRefreshAtMs = 0L,
                toastMessage = "已清理本地缓存，正在重新同步..."
            )
        }
        refreshDashboard(forceHostDiscovery = true)
    }

    fun logout() {
        pinnedPrewarmer.cancelAll(clearCooldowns = true)
        lastSyncedBgRefreshAtMs = 0L
        PinnedSessionRefreshScheduler.cancel(getApplication())
        PinnedSessionRefreshWorker.isTaskFeedLive = false
        authJob?.cancel()
        refreshJob?.cancel()
        feedDebounceJob?.cancel()
        networkChangeJob?.cancel()
        draftSyncJob?.cancel()
        completionJob?.cancel()
        imageStudioJob?.cancel()
        imageStudioLoaded = false
        imageStudioPersistReady = false
        imageStudioStore.clearAll()
        directoryJob?.cancel()
        attachJob?.cancel()
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        // An in-flight prewarm would otherwise open and authenticate a host socket with the old token
        // after disconnect() below.
        prewarmJob?.cancel()
        prewarmingHostId = null
        // A restart still polling would write the old account's host list into the login state.
        hostRestartJob?.cancel()
        hostRestartJob = null
        hostRestartSessionId = null
        screenOffSuspendJob?.cancel()
        ahpSuspendedForScreenOff = false
        autoReconnectAttempts = 0
        liveTitleCache.clear()
        discoveredHostSessions.clear()
        diagnosticsLog.clear()
        hydratedCloudSessionCache.clear()
        hydratedCloudLookupAtMs.clear()
        backgroundStatusCheckedAt.clear()
        ahpClient.forgetPrewarmProbeClients()
        // Set from the settings only: kept across a logout, the next login's client disagreed with its settings.
        ahpClient.autoDownloadHistoryOnMetered = false
        ahpClient.configureParking(TokenStore.DEFAULT_PARKED_CONNECTION_LIMIT, TokenStore.DEFAULT_PARKED_CONNECTION_MINUTES)
        lastCloudSessions = emptyList()
        lastActiveTasksSummary = null
        lastActiveTasksAtMs = 0L
        feedSessionPatches.clear()
        pendingPinChanges.clear()
        lastHostDiscoveryAtMs.clear()
        hostDiscoveryBackoff.clear()
        hostDiscoveryJobs.values.forEach { it.cancel() }
        hostDiscoveryJobs.clear()
        synchronized(attentionLock) {
            lastObservedSessionStates.clear()
        }
        pendingDeepLinkSessionId = null
        CopilotIslandService.cancelAllCrossHostAlerts(getApplication())
        // stop() only cancels an alert this process posted; one from before a restart would outlive the account.
        CopilotIslandService.cancelAttentionAlert(getApplication(), force = true)
        CopilotIslandService.stop(getApplication())
        taskFeedClient.stop()
        ahpClient.clearOversizedChatUris()
        ahpClient.disconnect()
        tokenStore.clear()
        _uiState.value = MainUiState(screen = AppScreen.LOGIN)
    }

    fun setFilter(filter: SessionFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun toggleHostFilter(hostId: String?) {
        _uiState.update { st ->
            val next = if (st.selectedHostFilterId == hostId) null else hostId
            st.copy(selectedHostFilterId = next)
        }
    }

    private fun applyHydratedCloudMetadata(live: SessionSummary, cloud: SessionSummary?): SessionSummary {
        if (cloud == null) return live
        return live.copy(
            name = resolveBestSessionTitle(live.name, cloud.name),
            taskId = live.taskId ?: cloud.taskId,
            agentTaskId = live.agentTaskId ?: cloud.agentTaskId,
            agentSlug = live.agentSlug ?: cloud.agentSlug,
            createdAt = live.createdAt ?: cloud.createdAt,
            lastUpdatedAt = live.lastUpdatedAt?.takeIf { it.isNotBlank() } ?: cloud.lastUpdatedAt
        )
    }

    private fun mergeSessionsWithHostCache(
        cloudSessions: List<SessionSummary>,
        onlineHostIds: Set<String>
    ): List<SessionSummary> {
        val removedKeys = tokenStore.getDeletedSessionKeys()
        val cachedHostList = discoveredHostSessions
            .filterKeys { it in onlineHostIds }
            .values
            .flatten()
            .map { applyHydratedCloudMetadata(it, hydratedCloudSessionCache[it.id]) }
            .filterNot { isSessionLocallyRemoved(it, removedKeys) }
            // The same session can be listed by two online hosts (re-registered host, shared session store);
            // duplicate ids crash the session list's LazyColumn keys.
            .groupBy { it.id }
            .values
            .map { copies -> copies.maxByOrNull { it.lastUpdatedAt.orEmpty() } ?: copies.first() }
        val uniqueCloud = cloudSessions.distinctBy { it.id }
        if (cachedHostList.isEmpty()) return sortByRecentActivity(uniqueCloud)
        val existingById = uniqueCloud.associateBy { it.id }
        val missingFromCloud = cachedHostList.filter { it.id !in existingById }
        val merged = missingFromCloud + uniqueCloud.map { cur ->
            val live = cachedHostList.firstOrNull { it.id == cur.id }
            if (live != null) {
                // The cloud flips a host session to idle when the agent's reply ends, even while the CLI keeps the
                // turn open for attached background work (device: cloud idle at 22:33 while the host listed the
                // turn as running hours later). The host's modifiedAt is the turn start, so compare the cloud update
                // with when we read the host list: a later host reading wins, a later cloud update still wins.
                val nextState = mergeHostSessionState(
                    cloudState = cur.state,
                    cloudUpdatedAt = cur.lastUpdatedAt,
                    hostState = live.state,
                    hostSeenAtMs = live.environmentId?.let { hostListFetchedAtMs[it] }
                )
                cur.copy(
                    // A rename on the PC (or from here) reaches the host's list at once; the cloud record keeps the
                    // old name (device: renamed for hours, cloud name unchanged), so the host's own title wins.
                    name = resolveBestSessionTitle(live.name, cur.name),
                    state = nextState,
                    lastUpdatedAt = listOfNotNull(cur.lastUpdatedAt, live.lastUpdatedAt)
                        .maxByOrNull { io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(it)?.toEpochMilli() ?: 0L }
                        ?: cur.lastUpdatedAt,
                    environmentId = cur.environmentId ?: live.environmentId,
                    ahpResourceUri = cur.ahpResourceUri ?: live.ahpResourceUri,
                    workingDirectory = cur.workingDirectory ?: live.workingDirectory
                )
            } else cur
        }
        // Host sessions the cloud page lacks (host-only, or too old for its first page) used to be prepended as a
        // block, so sessions idle for days sat above ones active a minute ago.
        return sortByRecentActivity(enrichSessionTitles(merged.distinctBy { it.id }, liveTitleCache))
    }

    private suspend fun hydrateHostSessionsFromCloud(
        token: String,
        hostSessions: List<SessionSummary>,
        cloudById: Map<String, SessionSummary>
    ): Boolean {
        val now = System.currentTimeMillis()
        val candidates = hostSessions.filter { hs ->
            val cloudEntry = cloudById[hs.id]
            val hydrated = applyHydratedCloudMetadata(hs, hydratedCloudSessionCache[hs.id])
            val needsTitle = isPlaceholderSessionTitle(hydrated.name) &&
                isPlaceholderSessionTitle(cloudEntry?.name) &&
                isPlaceholderSessionTitle(liveTitleCache[hs.id])
            val needsTaskId = hydrated.taskId == null && cloudEntry?.taskId == null
            val notRecentlyTried = now - (hydratedCloudLookupAtMs[hs.id] ?: 0L) >= 60_000L
            (needsTitle || needsTaskId) && notRecentlyTried
        }.take(12)
        if (candidates.isEmpty()) return false
        candidates.forEach { hydratedCloudLookupAtMs[it.id] = now }
        var updatedAny = false
        val fetched = coroutineScope {
            candidates.map { hs ->
                async {
                    hs.id to runCatchingActive { api.getSession(token, hs.id) }
                }
            }.awaitAll()
        }
        for ((sessionId, result) in fetched) {
            val detail = result.getOrNull()
            val definitelyMissing = result.isSuccess && detail == null ||
                result.exceptionOrNull()?.message?.contains("HTTP 404") == true
            if (definitelyMissing) {
                // No cloud record (never synced, or sync off): retrying every minute only repeats the miss.
                // Persisted so a recreated ViewModel (back out of the app, reopen) does not re-ask at once.
                // A session idle for a day will not sync later either (device: the same 6 host-only sessions
                // 404ed again every 6 h).
                val updatedAt = candidates.firstOrNull { it.id == sessionId }?.lastUpdatedAt
                    ?.let { io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(it)?.toEpochMilli() }
                val idle = updatedAt != null && now - updatedAt > 24 * 60 * 60_000L
                hydratedCloudLookupAtMs[sessionId] = now + if (idle) CLOUD_HYDRATE_IDLE_MISS_BACKOFF_MS else CLOUD_HYDRATE_MISS_BACKOFF_MS
                tokenStore.setCloudLookupBackoff(hydratedCloudLookupAtMs.filterValues { it > now })
            } else if (detail != null) {
                hydratedCloudSessionCache[sessionId] = detail
                if (!isPlaceholderSessionTitle(detail.name)) {
                    liveTitleCache[sessionId] = detail.name.trim()
                }
                updatedAny = true
            }
        }
        return updatedAny
    }

    fun refreshDashboard(forceHostDiscovery: Boolean = false) {
        val token = tokenStore.token ?: return
        if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS) {
            val caller = Throwable().stackTrace.drop(1)
                .firstOrNull { !it.methodName.startsWith("refreshDashboard") }
                ?.let { "${it.methodName}:${it.lineNumber}" }
            Log.d(CONN_LOG_TAG, "refreshDashboard(force=$forceHostDiscovery) from $caller screen=${_uiState.value.screen}")
        }
        lastDashboardRefreshAtMs = System.currentTimeMillis()
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val refreshStartedAtMs = System.currentTimeMillis()
            _uiState.update { it.copy(isLoadingSessions = true, sessionsError = null) }
            try {
                val (fetchedEnvs, sessions, fetchedPins, fetchedActiveTasks) = coroutineScope {
                    val envsDeferred = async { api.listEnvironments(token) }
                    inFlightEnvsDeferred = envsDeferred
                    val sessionsDeferred = async { api.listSessions(token, pageSize = 50) }
                    val pinsDeferred = async { runCatching { api.listPinnedTaskIds(token) }.getOrDefault(_uiState.value.pinnedTaskIds) }
                    val tasksDeferred = async { runCatchingActive { api.listActiveTasksSummary(token, pageSize = 100) }.getOrNull() }
                    try {
                        val resolvedEnvs = envsDeferred.await()
                        // Start pre-warming the host connection immediately once HPKE keys arrive,
                        // instead of waiting for sessions/tasks/pins REST calls to finish.
                        if (_uiState.value.screen == AppScreen.SESSIONS && checkScreenInteractive() && !ahpSuspendedForScreenOff) {
                            maybePrewarmHostConnection(
                                token,
                                resolvedEnvs.filter { it.kind == "user-local" && it.status == "online" }
                            )
                        }
                        DashboardFetchResult(
                            envs = resolvedEnvs,
                            sessions = sessionsDeferred.await(),
                            pins = pinsDeferred.await(),
                            activeTasks = tasksDeferred.await()
                        )
                    } finally {
                        if (inFlightEnvsDeferred === envsDeferred) {
                            inFlightEnvsDeferred = null
                        }
                    }
                }
                // A host removed while the other requests were still running must not come back with this list.
                val envs = api.dropRecentlyRemoved(fetchedEnvs)
                // Without the task list, sessions of archived / deleted tasks cannot be filtered out; a single
                // failed /tasks call made them all reappear (and persisted them into the snapshot).
                if (fetchedActiveTasks != null) {
                    lastActiveTasksSummary = fetchedActiveTasks
                    lastActiveTasksAtMs = refreshStartedAtMs
                }
                val activeTasks = fetchedActiveTasks ?: lastActiveTasksSummary
                // A pin toggled while this refresh was in flight must not be reverted by its older pin list.
                // Once a change was confirmed before this refresh started, the fetched list already includes it.
                pendingPinChanges.entries.removeIf { (_, c) -> c.confirmedAtMs in 1 until refreshStartedAtMs }
                val pins = pendingPinChanges.entries.fold(fetchedPins) { acc, (taskId, change) ->
                    if (change.pinned) acc + taskId else acc - taskId
                }
                val prevPins = _uiState.value.pinnedTaskIds
                if (pins != prevPins) {
                    // Device: a pin confirmed by the server vanished again on the next refresh; record why.
                    val dropped = (prevPins - pins).map { id ->
                        "${id.take(8)}(active=${activeTasks?.activeTaskIds?.contains(id)})"
                    }
                    diagnosticsLog.record(
                        "Pins",
                        "refresh server=${fetchedPins.map { it.take(8) }} overlay=${pendingPinChanges.keys.map { it.take(8) }} " +
                            "added=${(pins - prevPins).map { it.take(8) }} dropped=$dropped"
                    )
                }
                val login = tokenStore.login.orEmpty().ifBlank {
                    runCatching { api.getCurrentUser(token).login }.getOrDefault("")
                }
                val onlineLocalHosts = envs.filter { it.kind == "user-local" && it.status == "online" }
                val onlineHostIds = onlineLocalHosts.mapTo(HashSet()) { it.id }
                val visibleCloudSessions = filterRemovedOrArchivedSessions(
                    sessions = sessions,
                    activeTasks = activeTasks,
                    localDeletedKeys = tokenStore.getDeletedSessionKeys(),
                    onlineHostIds = onlineHostIds,
                    // A cached task list cannot know tasks that started after it was fetched.
                    keepUpdatedAfter = if (fetchedActiveTasks == null && activeTasks != null) {
                        java.time.Instant.ofEpochMilli(lastActiveTasksAtMs - 60_000L)
                    } else null
                )
                val enrichedSessions = enrichSessionTitles(visibleCloudSessions, liveTitleCache)
                val (disposedNormalized, revivedIds) = applyDisposedSessionState(
                    enrichedSessions,
                    tokenStore.getDisposedSessions()
                )
                // TaskFeed events that arrived after this refresh's REST calls started are newer than its data.
                val normalizedSessions = disposedNormalized.map { s ->
                    val p = feedSessionPatches[s.id]
                    if (p != null && p.atMs >= refreshStartedAtMs) {
                        s.copy(state = p.state ?: s.state, lastUpdatedAt = p.updatedAt ?: s.lastUpdatedAt)
                    } else s
                }
                if (revivedIds.isNotEmpty()) {
                    tokenStore.unmarkDisposedSessions(revivedIds)
                }
                lastCloudSessions = normalizedSessions
                discoveredHostSessions.keys.retainAll(onlineHostIds)
                hostListFetchedAtMs.keys.retainAll(onlineHostIds)
                val mergedInitial = mergeSessionsWithHostCache(normalizedSessions, onlineHostIds)
                tokenStore.saveDashboardSnapshot(envs, mergedInitial, pins)
                _uiState.update { st ->
                    val validHostFilter = st.selectedHostFilterId?.takeIf { id ->
                        id in onlineHostIds
                    }
                    val updatedActive = st.activeSessionSummary?.let { cur ->
                        mergedInitial.firstOrNull { it.id == cur.id } ?: cur
                    }
                    st.copy(
                        userLogin = login,
                        environments = envs,
                        sessions = mergedInitial,
                        pinnedTaskIds = pins,
                        lastPinnedBgRefreshAtMs = tokenStore.getLastPinnedBgRefreshAtMs(),
                        activeSessionSummary = updatedActive,
                        selectedHostFilterId = validHostFilter,
                        isLoadingSessions = false,
                        sessionsError = null
                    )
                }
                reconcileSessionAttention(mergedInitial, envs, "refresh")
                syncPinnedBackgroundSchedule()
                restoreLocallyPinnedTasksOnce(token)
                if (isAppInForeground && checkScreenInteractive() && !ahpSuspendedForScreenOff) {
                    val attention = _uiState.value.attentionSessions
                    // 待办 / 未读 first: the session the user opens next is usually one of them.
                    val recentIds = recentlyOpenedSessions.ids(System.currentTimeMillis())
                    val pinnedToCheck = (
                        mergedInitial.filter { attention[it.id] == SessionAttention.NEEDS_ATTENTION && it.isLiveCapable } +
                            mergedInitial.filter { attention[it.id] == SessionAttention.COMPLETED && it.isLiveCapable } +
                            selectPinnedSessions(mergedInitial, pins, _uiState.value.localPinnedSessionIds) +
                            recentIds.mapNotNull { id -> mergedInitial.firstOrNull { it.id == id && it.isLiveCapable } }
                        ).distinctBy { it.id }
                    if (pinnedToCheck.isNotEmpty()) {
                        pinnedPrewarmer.enqueue(
                            pinnedToCheck,
                            requireNewerThanCache = true,
                            debounceMs = 2_000L
                        )
                    }
                }
                // The REST calls just accepted this token, so a feed stopped by an earlier 401 may run again.
                taskFeedClient.onTokenValidated(viewModelScope, token)
                // The host of a read-only chat may be back without a host_online broadcast (e.g. missed while asleep).
                leaveReadOnlyIfHostBack()

                // Resolve any pending notification deep-link once sessions are loaded
                val targetDeepLinkId = pendingDeepLinkSessionId
                if (targetDeepLinkId != null) {
                    val found = mergedInitial.firstOrNull { it.id == targetDeepLinkId }
                    if (found != null) {
                        pendingDeepLinkSessionId = null
                        openSession(found)
                    }
                }

                // Throttle host `listSessions` probes (30s cooldown; skip silent TaskFeed refreshes while in chat)
                val now = System.currentTimeMillis()
                // Host discovery opens one AHP WebSocket per online host; never do that while the screen is off
                // or the app is in the background (TaskFeed events keep refreshing the list behind other apps).
                val allowDiscovery = (forceHostDiscovery || _uiState.value.screen == AppScreen.SESSIONS) &&
                    isAppInForeground && checkScreenInteractive()
                if (_uiState.value.screen == AppScreen.SESSIONS && isAppInForeground && checkScreenInteractive() && !ahpSuspendedForScreenOff) {
                    maybePrewarmHostConnection(token, onlineLocalHosts)
                }
                val discoveryJobs = mutableListOf<Job>()
                if (allowDiscovery) {
                    // Probe the host the user is most likely to open first (already-connected / filtered / prewarm
                    // target); stagger the rest so cold start does not run N tunnel+HPKE handshakes at once.
                    val preferredHostId = _uiState.value.selectedHostFilterId ?: onlineLocalHosts.firstOrNull()?.id
                    val orderedHosts = onlineLocalHosts.sortedByDescending {
                        ahpClient.isConnectedToHost(it.id) || it.id == preferredHostId
                    }
                    var probeIndex = 0
                    for (host in orderedHosts) {
                        hostDiscoveryJobs[host.id]?.takeIf { it.isActive }?.let { inFlight ->
                            Log.d(CONN_LOG_TAG, "host discovery skip ${host.id} (probe in flight)")
                            discoveryJobs += inFlight
                            continue
                        }
                        val lastAt = lastHostDiscoveryAtMs[host.id] ?: 0L
                        val hasCache = discoveredHostSessions.containsKey(host.id)
                        // Each probe is a full tunnel + WebSocket + HPKE handshake; host online events and
                        // pull-to-refresh bypass this cooldown, routine refreshes reuse the cached host list.
                        val cooldownMs = hostDiscoveryBackoff[host.id]?.second ?: HOST_DISCOVERY_COOLDOWN_MS
                        if (!forceHostDiscovery && hasCache && now - lastAt < cooldownMs) {
                            Log.d(CONN_LOG_TAG, "host discovery skip ${host.id} (cooldown ${(now - lastAt) / 1000}s ago of ${cooldownMs / 1000}s)")
                            continue
                        }
                        Log.d(
                            CONN_LOG_TAG,
                            "host discovery probe ${host.id} (force=$forceHostDiscovery, hasCache=$hasCache, lastAt=${if (lastAt > 0) "${(now - lastAt) / 1000}s ago" else "never"})"
                        )
                        lastHostDiscoveryAtMs[host.id] = now
                        val staggerIndex = probeIndex++
                        val hostProbe = viewModelScope.launch {
                            if (staggerIndex > 0 && !forceHostDiscovery) {
                                delay(staggerIndex * HOST_DISCOVERY_STAGGER_MS)
                                // A session the user just opened gets its handshake through first.
                                val waitStart = System.currentTimeMillis()
                                while (attachJob?.isActive == true && System.currentTimeMillis() - waitStart < 10_000L) {
                                    delay(250L)
                                }
                            }
                            // The prewarm is already handshaking with this host on the main client; wait for
                            // it so listSessions reuses that socket instead of a second tunnel + HPKE probe.
                            if (prewarmingHostId == host.id) {
                                prewarmJob?.takeIf { it.isActive }?.let { warm ->
                                    withTimeoutOrNull(PREWARM_DISCOVERY_WAIT_MS) { warm.join() }
                                }
                            }
                            val listAskedAtMs = System.currentTimeMillis()
                            val hostSessions = runCatchingActive {
                                ahpClient.discoverHostSessions(token, host)
                            }.getOrNull() ?: return@launch
                            val signature = hostSessions
                                .map { "${it.id}|${it.state}|${it.lastUpdatedAt}|${it.name}|${it.hostIsRead}" }
                                .sorted().joinToString("\n")
                            val previous = hostDiscoveryBackoff[host.id]
                            hostDiscoveryBackoff[host.id] = signature to if (previous?.first == signature) {
                                (previous.second * 2).coerceAtMost(HOST_DISCOVERY_MAX_COOLDOWN_MS)
                            } else HOST_DISCOVERY_COOLDOWN_MS
                            // This reading is newer than a title remembered from an earlier visit of the chat, which
                            // would otherwise keep showing the name the session had before a rename on the PC.
                            hostSessions.forEach { hs ->
                                if (!isPlaceholderSessionTitle(hs.name)) liveTitleCache[hs.id] = hs.name.trim()
                            }
                            val hydratedInitially = hostSessions.map {
                                applyHydratedCloudMetadata(it, hydratedCloudSessionCache[it.id])
                            }
                            discoveredHostSessions[host.id] = hydratedInitially
                            // When it was asked: a probe takes seconds, and its reading taken as of its answer beat a
                            // cloud update from meanwhile (a turn started then listed as idle, and badged 已完成).
                            hostListFetchedAtMs[host.id] = listAskedAtMs
                            val discoveredDirs = hydratedInitially.mapNotNull { it.workingDirectory }
                            val updatedRecentDirs = if (discoveredDirs.isNotEmpty()) {
                                tokenStore.recordRecentDirectories(host.id, discoveredDirs)
                            } else null
                            fun publishMergedHostSessions() {
                                val stNow = _uiState.value
                                val currentOnlineIds = stNow.onlineHosts.mapTo(HashSet()) { it.id }
                                val cloudBase = lastCloudSessions.ifEmpty { stNow.sessions }
                                val mergedNow = mergeSessionsWithHostCache(cloudBase, currentOnlineIds)
                                tokenStore.saveDashboardSnapshot(stNow.environments, mergedNow, stNow.pinnedTaskIds)
                                _uiState.update { st ->
                                    val updatedActive = st.activeSessionSummary?.let { cur ->
                                        mergedNow.firstOrNull { it.id == cur.id } ?: cur
                                    }
                                    st.copy(
                                        sessions = mergedNow,
                                        activeSessionSummary = updatedActive,
                                        recentDirectoriesByHost = updatedRecentDirs ?: st.recentDirectoriesByHost
                                    )
                                }
                                // What the host list changed is news now: left to the next refresh or feed event, a
                                // host-only session's finished turn was badged late, often after the user had opened
                                // and read it meanwhile.
                                reconcileSessionAttention(mergedNow, stNow.environments, "host")
                            }
                            publishMergedHostSessions()
                            clearAttentionReadElsewhere(hostSessions, listAskedAtMs)

                            val cloudById = lastCloudSessions.associateBy { it.id }
                            if (hydrateHostSessionsFromCloud(token, hostSessions, cloudById)) {
                                discoveredHostSessions[host.id] = hostSessions.map {
                                    applyHydratedCloudMetadata(it, hydratedCloudSessionCache[it.id])
                                }
                                publishMergedHostSessions()
                            }

                            val pendingId = pendingDeepLinkSessionId
                            if (pendingId != null) {
                                val hostFound = discoveredHostSessions[host.id]?.firstOrNull { it.id == pendingId }
                                if (hostFound != null) {
                                    pendingDeepLinkSessionId = null
                                    openSession(hostFound)
                                }
                            }
                        }
                        hostDiscoveryJobs[host.id] = hostProbe
                        hostProbe.invokeOnCompletion { hostDiscoveryJobs.remove(host.id, hostProbe) }
                        discoveryJobs += hostProbe
                    }
                }
                if (targetDeepLinkId != null && pendingDeepLinkSessionId == targetDeepLinkId) {
                    if (discoveryJobs.isEmpty()) {
                        pendingDeepLinkSessionId = null
                        _uiState.update { it.copy(toastMessage = "未找到目标会话，可能已结束或归档") }
                    } else {
                        viewModelScope.launch {
                            discoveryJobs.forEach { it.join() }
                            if (pendingDeepLinkSessionId == targetDeepLinkId) {
                                pendingDeepLinkSessionId = null
                                _uiState.update { it.copy(toastMessage = "未找到目标会话，可能已结束或归档") }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Cancelled by screen-off sleep (not replaced by a newer refresh): the spinner stayed and the refresh
                // button stayed disabled until some other path refreshed.
                if (refreshJob === coroutineContext[kotlinx.coroutines.Job]) {
                    _uiState.update { it.copy(isLoadingSessions = false) }
                }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingSessions = false,
                        sessionsError = e.message ?: "加载会话列表失败"
                    )
                }
            }
        }
    }

    /**
     * Deep-links directly into a specific session (e.g. from a cross-host OS notification).
     * If sessions haven't loaded yet on cold start, queues the target ID for [refreshDashboard].
     */
    fun openSessionById(sessionId: String) {
        if (sessionId.isBlank()) return
        tokenStore.clearPendingPinnedAttentionFor(sessionId)
        forgetPendingAlert(sessionId)
        CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), sessionId, force = true)
        if (tokenStore.token.isNullOrBlank()) return
        val st = _uiState.value
        if (st.screen == AppScreen.CHAT && st.activeSessionSummary?.id == sessionId) {
            _uiState.update { it.copy(attentionSessions = it.attentionSessions - sessionId) }
            return
        }
        val existing = st.sessions.firstOrNull { it.id == sessionId }
        if (existing != null) {
            pendingDeepLinkSessionId = null
            openSession(existing)
        } else {
            pendingDeepLinkSessionId = sessionId
            refreshDashboard(forceHostDiscovery = true)
        }
    }

    private fun clearTransientChatUi(keepComposer: Boolean = false) {
        draftSyncJob?.cancel()
        completionJob?.cancel()
        directoryJob?.cancel()
        _uiState.update {
            it.copy(
                // Reconnecting the same session (manual reconnect after a failed send) keeps the attached images.
                pendingImages = if (keepComposer) it.pendingImages else emptyList(),
                completions = emptyList()
            )
        }
    }

    fun openSession(
        session: SessionSummary,
        forceReconnect: Boolean = false,
        fromAutoReconnect: Boolean = false,
        reloadFullHistory: Boolean = false
    ) {
        val token = tokenStore.token ?: return
        deferredUnsubscribeJob?.cancel()
        prewarmRetryJob?.cancel()
        // A network switch's reconnect of the chat shown before must not replace the one the user opens now.
        if (!fromAutoReconnect) networkChangeJob?.cancel()
        // A reply held for another chat's connection would never go out: return it to that chat's draft.
        _uiState.value.deferredSend?.takeIf { it.sessionKey != session.id }?.let { returnDeferredSendToDraft("切换了会话") }
        session.environmentId?.takeIf { it.isNotBlank() }?.let { envId ->
            synchronized(recentlyOpenedHostIds) {
                recentlyOpenedHostIds.remove(envId)
                recentlyOpenedHostIds.addFirst(envId)
                while (recentlyOpenedHostIds.size > MAX_RECENT_PREWARM_HOSTS) recentlyOpenedHostIds.removeLast()
            }
        }
        // The window counts from leaving a chat, so the one left now is noted again.
        _uiState.value.activeSessionSummary?.takeIf { it.id != session.id }?.let {
            noteChatLeftView()
            recentlyOpenedSessions.note(it.id, System.currentTimeMillis())
        }
        recentlyOpenedSessions.note(session.id, System.currentTimeMillis())
        tokenStore.setRecentlyOpenedSessions(recentlyOpenedSessions.entries())
        pendingDeepLinkSessionId = null
        ahpSuspendedForScreenOff = false
        readOnlyAwaitingHostId = null
        pinnedPrewarmer.cancelForSession(session.id)
        tokenStore.clearPendingPinnedAttentionFor(session.id)
        // The create dialog's model only applies to retries of that new session, not to later opens of others.
        if (pendingNewSessionModel?.sessionUri != session.ahpResourceUri) pendingNewSessionModel = null
        forgetPendingAlert(session.id)
        CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), session.id, force = true)
        // Another chat opened during a host restart: the restart job would close its socket and hold back its
        // auto-reconnect (and keep its banner on it). The restart job reopens only its own session.
        if (hostRestartJob?.isActive == true && hostRestartSessionId != session.id) {
            hostRestartJob?.cancel()
            hostRestartJob = null
            _uiState.update { if (it.hostRestartStatus != null) it.copy(hostRestartStatus = null) else it }
        }
        if (!fromAutoReconnect) {
            autoReconnectJob?.cancel()
            autoReconnectAttempts = 0
            clearTransientChatUi(keepComposer = _uiState.value.activeSessionSummary?.id == session.id)
        }
        probeJob?.cancel()
        // Keep an in-flight pre-warm running when it targets the same host so attachToSession's
        // ensureConnected coalesces on connectMutex instead of restarting ticket/WS/HPKE from scratch.
        val targetEnvId = session.environmentId
        if (targetEnvId.isNullOrBlank() || prewarmingHostId != targetEnvId) {
            prewarmJob?.cancel()
            prewarmingHostId = null
        }
        isOpeningSession = true
        try {
            _uiState.update {
                it.copy(
                    screen = AppScreen.CHAT,
                    activeSessionSummary = session,
                    attentionSessions = it.attentionSessions - session.id
                )
            }
            if (!fromAutoReconnect) {
                ahpClient.prepareSessionTransition(session.ahpResourceUri, session.displayTitle)
            }
            attachJob?.cancel()
        } finally {
            isOpeningSession = false
        }
        // Back on the list the socket stays subscribed to this session and keeps its turns current, so reopening
        // it re-ran reconnect + authenticate for nothing (device: 2.9 s, and the reply that was streaming stalled).
        val live = liveState.value
        val envId = session.environmentId
        if (!forceReconnect && !fromAutoReconnect && !reloadFullHistory &&
            live.phase == ConnectionPhase.CONNECTED && live.sessionUri == session.ahpResourceUri &&
            live.turns.isNotEmpty() && !envId.isNullOrBlank() && ahpClient.isConnectedToHost(envId) &&
            ahpClient.currentSessionUri == session.ahpResourceUri
        ) {
            diagnosticsLog.record("AhpPerf", "reopen session=${session.ahpResourceUri}: still subscribed, attach skipped")
            probeJob = viewModelScope.launch {
                val alive = ahpClient.verifyConnectionAlive(timeoutMs = 3_000L)
                val cur = _uiState.value
                if (!alive && cur.screen == AppScreen.CHAT && cur.activeSessionSummary?.id == session.id) {
                    openSession(session, forceReconnect = true, fromAutoReconnect = true)
                    return@launch
                }
                // A turn that finished while on the list was never marked read: no attach re-emitted the state.
                val lastTurn = liveState.value.turns.lastOrNull()
                val readKey = "${session.ahpResourceUri}|${lastTurn?.id}"
                if (alive && lastTurn != null && !lastTurn.isActive && readKey != lastMarkedReadKey &&
                    runCatching { ahpClient.markCurrentSessionRead() }.getOrDefault(false)
                ) {
                    lastMarkedReadKey = readKey
                }
            }
            return
        }
        attachJob = viewModelScope.launch {
            // Restore encrypted disk snapshot before any network I/O so cold-start sessions render
            // cached turns immediately instead of flashing turns=0 during listEnvironments.
            if (!fromAutoReconnect && !reloadFullHistory) {
                ahpClient.restoreCachedSnapshotIfPresent(session.ahpResourceUri)
            }
            // Refresh environments when missing/offline/lacking HPKE keys, or on forceReconnect unless
            // we already have a cached online host + AWPS native resume token (avoids an extra REST RTT on handoff).
            var envs = _uiState.value.environments
            val cachedMatchingOnline = if (!session.environmentId.isNullOrBlank()) {
                envs.firstOrNull { it.id == session.environmentId && it.status == "online" }
            } else {
                envs.firstOrNull { it.kind == "user-local" && it.status == "online" }
            }
            val canFastNativeResume = cachedMatchingOnline != null &&
                cachedMatchingOnline.findAuthHpkeKey() != null &&
                ahpClient.canAttemptAwpsNativeResume(cachedMatchingOnline.id)
            // A forced reconnect re-read the host list before even starting the tunnel (device: 1.1-2.9 s, and no
            // host's keys ever changed). Only after an attach failed (host restarted with new keys, went offline;
            // also a rejected background re-authentication) is it read first; an old list is re-read alongside.
            val envsStale = System.currentTimeMillis() - api.environmentsFetchedAtMs >= ENV_KEYS_FRESH_MS
            val needsFreshEnvKeys = envs.isEmpty() ||
                cachedMatchingOnline == null ||
                cachedMatchingOnline.findAuthHpkeKey() == null ||
                (forceReconnect && !canFastNativeResume && envKeysSuspect)
            if (!needsFreshEnvKeys && forceReconnect && !canFastNativeResume && envsStale &&
                inFlightEnvsDeferred?.isActive != true
            ) {
                viewModelScope.launch {
                    val refreshed = runCatchingActive { api.listEnvironments(token) }.getOrNull() ?: return@launch
                    _uiState.update { it.copy(environments = refreshed) }
                }
            }
            if (needsFreshEnvKeys) {
                // Reuse the dashboard's in-flight listEnvironments call when available to save ~400ms on cold start.
                val pendingDashboardEnvs = inFlightEnvsDeferred?.takeIf { it.isActive }
                val refreshed = if (pendingDashboardEnvs != null) {
                    runCatchingActive { pendingDashboardEnvs.await() }.getOrNull()
                        ?: runCatchingActive { api.listEnvironments(token) }.getOrNull()
                } else {
                    runCatchingActive { api.listEnvironments(token) }.getOrNull()
                }
                if (refreshed != null) {
                    envs = refreshed
                    envKeysSuspect = false
                    _uiState.update { it.copy(environments = refreshed) }
                }
            }

            val matchingEnv = if (!session.environmentId.isNullOrBlank()) {
                envs.firstOrNull { it.id == session.environmentId && it.status == "online" }
            } else {
                envs.firstOrNull { it.kind == "user-local" && it.status == "online" }
            }

            val canAttachLive = session.isLiveCapable && matchingEnv != null &&
                (session.state == "in_progress" || session.state == "idle")
            Log.i(
                CONN_LOG_TAG,
                "openSession(${session.id} \"${session.displayTitle}\") force=$forceReconnect auto=$fromAutoReconnect " +
                    "reloadFull=$reloadFullHistory state=${session.state} env=${matchingEnv?.id ?: "none"} " +
                    "canAttachLive=$canAttachLive offline=${_uiState.value.isNetworkOffline}"
            )

            try {
                if (canAttachLive) {
                    withAttachStallWatchdog {
                        ahpClient.attachToSession(
                            token = token,
                            env = matchingEnv,
                            sessionUri = session.ahpResourceUri!!,
                            fallbackTitle = session.displayTitle,
                            forceReconnect = forceReconnect,
                            historyTaskId = session.taskId,
                            reloadFullHistory = reloadFullHistory
                        )
                    }
                } else if (!session.taskId.isNullOrBlank() && !fromAutoReconnect) {
                    ahpClient.loadHistoricalSession(
                        token = token,
                        taskId = session.taskId,
                        title = session.displayTitle
                    )
                    // Read-only only because its host is offline: go live once the host is back.
                    readOnlyAwaitingHostId = session.environmentId?.takeIf {
                        session.isLiveCapable && (session.state == "in_progress" || session.state == "idle")
                    }
                } else if (fromAutoReconnect) {
                    maybeScheduleAutoReconnect(session, "宿主机暂不可达")
                } else {
                    // Device: a host went offline and each tap on its chat said only this, six taps in 12 s; it came
                    // back a minute later and the chat reconnected by itself. Say that.
                    val offlineHost = session.environmentId?.takeIf { session.isLiveCapable }
                        ?.let { id -> envs.firstOrNull { it.id == id } }
                    val msg = if (offlineHost != null) {
                        "宿主机「${offlineHost.shortHostName}」已离线，上线后会自动重连（可先查看缓存的对话）"
                    } else "该会话既无在线宿主机也无历史任务 ID"
                    ahpClient.failSessionTransition(msg)
                    _uiState.update { it.copy(toastMessage = msg) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionNotFoundOnHostException) {
                Log.w(CONN_LOG_TAG, "openSession(${session.id}) session not found on host: ${e.message}", e)
                autoReconnectJob?.cancel()
                // Terminal: a fresh budget let the next state emission retry the same failing attach forever.
                autoReconnectAttempts = AUTO_RECONNECT_MAX_ATTEMPTS
                if (!session.taskId.isNullOrBlank()) {
                    try {
                        ahpClient.loadHistoricalSession(
                            token = token,
                            taskId = session.taskId,
                            title = session.displayTitle,
                            noticeMessage = "该会话已不在宿主机活跃列表中（宿主机可能已关闭或重启），已自动切换为云端历史回看。"
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (histErr: Exception) {
                        _uiState.update { it.copy(toastMessage = "云端记录加载失败: ${histErr.message}") }
                    }
                } else {
                    val msg = "宿主机上已找不到这个会话（可能已在电脑上删除或数据丢失）。可在会话卡片菜单里选「从列表移除」。"
                    ahpClient.failSessionTransition(msg)
                    _uiState.update { it.copy(toastMessage = msg) }
                }
            } catch (e: Exception) {
                Log.w(
                    CONN_LOG_TAG,
                    "openSession(${session.id}) failed: ${e.javaClass.simpleName}: ${e.message} " +
                        "(canAttachLive=$canAttachLive, auto=$fromAutoReconnect, attempts=$autoReconnectAttempts)",
                    e
                )
                if (canAttachLive) {
                    envKeysSuspect = true
                    // Clear stuck CONNECTING progress and surface ERROR/offline state before scheduling retry
                    ahpClient.failSessionTransition(e.message ?: "连接失败")
                    // The host restart loop retries on its own and shows its progress: no second retry schedule, and
                    // no toast per attempt (device: 7 「连接失败，正在自动重连」 in 2 min while the host came back up).
                    val restarting = hostRestartJob?.isActive == true
                    if (io.github.rinceyuan.pilot.network.isHostTimeout(e)) {
                        io.github.rinceyuan.pilot.network.noteHostSlow(session.environmentId)
                    }
                    // Transient reconnect failure on a live session: keep retrying instead of downgrading to read-only
                    if (!restarting) maybeScheduleAutoReconnect(session, e.message)
                    if (!fromAutoReconnect && !restarting && !_uiState.value.isNetworkOffline) {
                        // Device logs: a host busy with an active turn can leave `initialize` unanswered for
                        // ~45 s and then recover; say so instead of reporting a generic connection failure.
                        val toast = if (e.message.orEmpty().contains("宿主机响应超时")) {
                            "宿主机暂时没有响应（电脑端可能正忙），正在自动重试…"
                        } else {
                            "连接失败，正在自动重连: ${e.message}"
                        }
                        _uiState.update { it.copy(toastMessage = toast) }
                    }
                } else if (!session.taskId.isNullOrBlank()) {
                    try {
                        ahpClient.loadHistoricalSession(token, session.taskId, session.displayTitle)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        _uiState.update { it.copy(toastMessage = "连接失败: ${e.message}") }
                    }
                } else {
                    _uiState.update { it.copy(toastMessage = "连接失败: ${e.message}") }
                }
            }
        }
        // An attach left before it finished logged nothing (device: a chat opened, 12 s of silence, then another chat):
        // record how long it ran and the step it was stuck on.
        val attachStartedAtMs = System.currentTimeMillis()
        attachJob?.invokeOnCompletion { cause ->
            if (cause !is CancellationException) return@invokeOnCompletion
            // Leaving for another chat may already have switched the live state to it.
            val live = liveState.value.takeIf { it.sessionUri == session.ahpResourceUri }
            val step = live?.connectionProgress?.activeStep?.let { "${it.label}: ${it.detail}" } ?: "-"
            diagnosticsLog.record(
                "AhpPerf",
                "attach cancelled session=${session.ahpResourceUri} after ${System.currentTimeMillis() - attachStartedAtMs}ms step=$step"
            )
        }
    }

    /**
     * Fails [attach] when its connection progress stops changing for [ATTACH_STALL_MS] (device log: an attach sat
     * on "完成端到端加密认证" for a minute with no answer, timeout or error), so the usual retry path takes over.
     */
    private suspend fun withAttachStallWatchdog(attach: suspend () -> Unit) = coroutineScope {
        val watchdog = launch {
            liveState.map { it.phase to it.connectionProgress }.distinctUntilChanged().collectLatest { (phase, _) ->
                if (phase != ConnectionPhase.CONNECTING) return@collectLatest
                delay(ATTACH_STALL_MS)
                diagnosticsLog.record("PilotConn", "attach stalled ${ATTACH_STALL_MS / 1000}s without progress; retrying")
                throw java.io.IOException("连接宿主机无进展超时")
            }
        }
        try {
            attach()
        } finally {
            watchdog.cancel()
        }
    }

    fun createNewRemoteSession(
        targetEnvId: String? = null,
        workingDirectory: String? = null,
        mode: String? = "interactive",
        modelId: String? = null,
        reasoningEffort: String? = null,
        contextTier: String? = null,
        extras: io.github.rinceyuan.pilot.data.CreateSessionExtras = io.github.rinceyuan.pilot.data.CreateSessionExtras()
    ) {
        mode?.takeIf { it.isNotBlank() }?.let { chosen ->
            tokenStore.setLastCreateSessionMode(chosen)
            val saved = tokenStore.getLastCreateSessionMode()
            if (_uiState.value.lastCreateSessionMode != saved) {
                _uiState.update { it.copy(lastCreateSessionMode = saved) }
            }
        }
        createNewRemoteSessionInternal(
            targetEnvId = targetEnvId,
            workingDirectory = workingDirectory,
            mode = mode,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            contextTier = contextTier,
            extras = extras
        )
    }

    private fun createNewRemoteSessionInternal(
        targetEnvId: String? = null,
        workingDirectory: String? = null,
        mode: String? = "interactive",
        modelId: String? = null,
        reasoningEffort: String? = null,
        contextTier: String? = null,
        extras: io.github.rinceyuan.pilot.data.CreateSessionExtras = io.github.rinceyuan.pilot.data.CreateSessionExtras(),
        initialTitle: String? = null,
        initialPrompt: String? = null,
        initialAttachments: List<PendingImageAttachment> = emptyList(),
        clearSourceDraftKey: String? = null
    ) {
        val token = tokenStore.token ?: return
        val hosts = _uiState.value.onlineHosts
        val host = if (targetEnvId == null) hosts.firstOrNull() else hosts.firstOrNull { it.id == targetEnvId }
        if (host == null) {
            val message = if (targetEnvId == null) "未检测到在线的 Copilot CLI 宿主机" else "所选宿主机已离线，无法新建会话"
            _uiState.update { it.copy(toastMessage = message) }
            return
        }

        val displayTitle = initialTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "新远程会话"
        // Held for the chat being left: it would never be released (another session) and would block every later hold.
        returnDeferredSendToDraft("切换了会话")
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        ahpSuspendedForScreenOff = false
        autoReconnectAttempts = 0
        pendingNewSessionModel = null
        clearTransientChatUi()
        _uiState.update { it.copy(screen = AppScreen.CHAT, activeSessionSummary = null) }
        ahpClient.prepareSessionTransition(null, displayTitle)
        attachJob?.cancel()
        creatingRemoteSession = true
        attachJob = viewModelScope.launch {
            try {
                // Cold-start cached snapshot omits HPKE encryptionKeys; refresh live environments if missing
                var targetHost = host
                if (targetHost.findAuthHpkeKey() == null) {
                    val refreshed = runCatchingActive { api.listEnvironments(token) }.getOrNull()
                    if (refreshed != null) {
                        _uiState.update { it.copy(environments = refreshed) }
                        targetHost = refreshed.firstOrNull { it.id == host.id && it.status == "online" } ?: targetHost
                    }
                }
                val uri = ahpClient.createAndAttachSession(
                    token = token,
                    env = targetHost,
                    workingDirectory = workingDirectory,
                    mode = mode,
                    modelId = modelId,
                    reasoningEffort = reasoningEffort,
                    contextTier = contextTier,
                    extras = extras,
                    initialTitle = displayTitle,
                    onWorkspaceGrantRequired = ::askWorkspaceGrant
                )
                val cleanDir = TokenStore.normalizeDirectoryForStorage(workingDirectory)
                val updatedRecentDirs = if (cleanDir != null) {
                    tokenStore.recordRecentDirectory(targetHost.id, cleanDir)
                } else null
                val newId = uri.removePrefix("ahp-session:/")
                if (!initialTitle.isNullOrBlank()) {
                    liveTitleCache[newId] = displayTitle
                    runCatching { ahpClient.renameSession(displayTitle) }
                }
                _uiState.update {
                    it.copy(
                        activeSessionSummary = SessionSummary(
                            id = newId,
                            name = displayTitle,
                            state = "in_progress",
                            environmentId = targetHost.id,
                            ahpResourceUri = uri,
                            workingDirectory = cleanDir
                        ),
                        pendingImages = initialAttachments,
                        draftMessages = if (!clearSourceDraftKey.isNullOrBlank()) it.draftMessages - clearSourceDraftKey else it.draftMessages,
                        recentDirectoriesByHost = updatedRecentDirs ?: it.recentDirectoriesByHost
                    )
                }
                if (!initialPrompt.isNullOrBlank()) {
                    val sent = sendReply(initialPrompt, sendAsSteering = false)
                    if (!sent) {
                        _uiState.update { st -> st.copy(draftMessages = st.draftMessages + (newId to initialPrompt)) }
                    } else {
                        _uiState.update { st -> st.copy(toastMessage = "已在同一宿主机创建接力会话并发送上下文恢复提示") }
                        // Guard against initial handoff turn failing on the host (e.g. model unavailable): if the
                        // session ends up with only error turn(s) and no completed context turn, put the handoff
                        // prompt back in the composer so the user never sends a bare follow-up into a blank session.
                        viewModelScope.launch {
                            delay(6_000L)
                            val cur = liveState.value
                            if (cur.sessionUri != uri) return@launch
                            val hasHealthyTurn = cur.turns.any { it.isActive || (it.state != null && it.state != "error") }
                            val hasErrorTurn = cur.turns.any { it.state == "error" }
                            if (!hasHealthyTurn && hasErrorTurn) {
                                _uiState.update { st ->
                                    val updatedDrafts = if (st.draftFor(newId).isBlank()) {
                                        st.draftMessages + (newId to initialPrompt)
                                    } else st.draftMessages
                                    st.copy(
                                        draftMessages = updatedDrafts,
                                        toastMessage = "首条接力上下文发送失败，已放回输入框，请切换可用模型后直接重发"
                                    )
                                }
                            }
                        }
                    }
                }
                refreshDashboard()
            } catch (e: CancellationException) {
                throw e
            } catch (e: io.github.rinceyuan.pilot.network.SessionCreatedAttachFailedException) {
                // Stay on the new session in ERROR: auto-reconnect / the reconnect button attach it again.
                val newId = e.sessionUri.removePrefix("ahp-session:/")
                val newSession = SessionSummary(
                    id = newId,
                    name = displayTitle,
                    state = "in_progress",
                    environmentId = host.id,
                    ahpResourceUri = e.sessionUri,
                    workingDirectory = TokenStore.normalizeDirectoryForStorage(workingDirectory)
                )
                // The model picked in the create dialog is normally applied after the first attach.
                pendingNewSessionModel = PendingNewSessionModel(e.sessionUri, modelId, reasoningEffort, contextTier)
                _uiState.update {
                    val updatedDrafts = if (!initialPrompt.isNullOrBlank()) it.draftMessages + (newId to initialPrompt) else it.draftMessages
                    it.copy(
                        activeSessionSummary = newSession,
                        draftMessages = updatedDrafts,
                        pendingImages = initialAttachments,
                        toastMessage = "会话已在宿主机创建，但连接失败（${e.message}），正在重试连接"
                    )
                }
                // Some failures leave the phase in CONNECTING, which the collector never retries.
                ahpClient.failSessionTransition(e.message ?: "连接新会话失败")
                autoReconnectAttempts = 0
                maybeScheduleAutoReconnect(newSession, e.message)
                refreshDashboard()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        screen = AppScreen.SESSIONS,
                        activeSessionSummary = null,
                        toastMessage = "创建新会话失败: ${e.message}"
                    )
                }
            } finally {
                creatingRemoteSession = false
                // Screen-off sleep was deferred while the session was being created.
                if (!isScreenInteractive && !checkScreenInteractive()) onScreenTurnedOff()
            }
        }
    }

    fun setParkedConnectionConfig(limit: Int, minutes: Int) {
        tokenStore.setParkedConnectionConfig(limit, minutes)
        val savedLimit = tokenStore.getParkedConnectionLimit()
        val savedMinutes = tokenStore.getParkedConnectionMinutes()
        ahpClient.configureParking(savedLimit, savedMinutes)
        _uiState.update { it.copy(parkedConnectionLimit = savedLimit, parkedConnectionMinutes = savedMinutes) }
    }

    fun setEyeComfortConfig(config: EyeComfortConfig) {
        tokenStore.setEyeComfortConfig(config)
        _uiState.update { it.copy(eyeComfort = tokenStore.getEyeComfortConfig(), eyeComfortPreview = null) }
    }

    fun previewEyeComfort(config: EyeComfortConfig?) {
        _uiState.update { it.copy(eyeComfortPreview = config) }
    }

    fun setPinnedAutoRefreshConfig(
        bgRefreshEnabled: Boolean,
        intervalMinutes: Int,
        prewarmEnabled: Boolean,
        prewarmWifiOnly: Boolean
    ) {
        tokenStore.setPinnedAutoRefreshConfig(
            bgRefreshEnabled = bgRefreshEnabled,
            intervalMinutes = intervalMinutes,
            prewarmEnabled = prewarmEnabled,
            prewarmWifiOnly = prewarmWifiOnly
        )
        val savedBgEnabled = tokenStore.isPinnedBgRefreshEnabled()
        val savedInterval = tokenStore.getPinnedBgRefreshIntervalMinutes()
        val savedPrewarmEnabled = tokenStore.isPinnedPrewarmEnabled()
        val savedWifiOnly = tokenStore.isPinnedPrewarmWifiOnly()
        _uiState.update {
            it.copy(
                pinnedBgRefreshEnabled = savedBgEnabled,
                pinnedBgRefreshIntervalMinutes = savedInterval,
                pinnedPrewarmEnabled = savedPrewarmEnabled,
                pinnedPrewarmWifiOnly = savedWifiOnly
            )
        }
        if (!savedPrewarmEnabled) {
            pinnedPrewarmer.cancelAll()
        }
        syncPinnedBackgroundSchedule(force = true)
    }

    fun setSteerByDefault(enabled: Boolean) {
        tokenStore.setSteerByDefault(enabled)
        _uiState.update { it.copy(steerByDefault = enabled) }
    }

    fun setScreenOffHostKeepAlive(enabled: Boolean) {
        tokenStore.screenOffHostKeepAlive = enabled
        _uiState.update { it.copy(screenOffHostKeepAlive = enabled) }
        if (!enabled) hostKeepAliveJob?.cancel() else if (ahpSuspendedForScreenOff) startHostKeepAlive()
    }

    fun setAutoDownloadHistoryOnMobile(enabled: Boolean) {
        tokenStore.autoDownloadHistoryOnMobile = enabled
        ahpClient.autoDownloadHistoryOnMetered = enabled
        _uiState.update { it.copy(autoDownloadHistoryOnMobile = enabled) }
    }

    fun selectModel(modelId: String?) {
        ahpClient.selectModel(modelId)
    }

    fun selectReasoningEffort(effort: String?) {
        ahpClient.selectReasoningEffort(effort)
    }

    fun selectAutoTier(tierId: String?) {
        ahpClient.selectAutoTier(tierId)
    }

    fun selectContextTier(contextTier: String?) {
        ahpClient.selectContextTier(contextTier)
    }

    fun cancelActiveTurn() {
        val live = liveState.value
        val turnId = live.activeTurnId
        val chatUri = live.chatUri
        // The unsettled candidate, not the 15 s label: a stop in that window was sent, ignored, and the no-answer
        // fallback then reported the turn as ended or stuck.
        val waitingOn = backgroundWaitLabel.value ?: backgroundWaitCandidate(live)?.label
        if (waitingOn != null) {
            // Verified on a test host: the CLI ignores chat/turnCancelled while the turn waits on attached
            // background work, and the old "no answer" fallback then claimed the turn had ended.
            _uiState.update {
                it.copy(
                    toastMessage = "这一轮在等后台任务「$waitingOn」结束，宿主不会响应停止。" +
                        "任务结束后会自动收尾；要提前结束，请在会话面板的「后台任务」里停止该任务"
                )
            }
            return
        }
        val sent = runCatching { ahpClient.cancelActiveTurn() }.getOrDefault(false)
        _uiState.update {
            // Copilot CLI only stops the turn once the running tool call returns (a long build can take minutes).
            it.copy(toastMessage = if (sent) "已发送中断指令，宿主机会在当前命令结束后停止" else "当前没有正在执行的轮次")
        }
        if (!sent || turnId == null || chatUri == null) return
        val targetTurn = live.turns.firstOrNull { it.id == turnId }
        val looksLikeHostZombie = ahpClient.wasTurnConfirmedActiveByHost(turnId) ||
            live.stuckTurnId == turnId ||
            (targetTurn != null && (AhpParser.endsWithCompletedTaskComplete(targetTurn) || AhpParser.isEmptyLongAfterStart(targetTurn)))
        viewModelScope.launch {
            delay(UNANSWERED_CANCEL_MS)
            if (liveState.value.phase != ConnectionPhase.CONNECTED) return@launch
            val treatAsUnrecoverable = looksLikeHostZombie || ahpClient.wasTurnConfirmedActiveByHost(turnId)
            val held = if (treatAsUnrecoverable) {
                ahpClient.markTurnUnrecoverableStuck(chatUri, turnId)
            } else {
                ahpClient.settleUnansweredCancel(chatUri, turnId)
            } ?: return@launch
            diagnosticsLog.record(
                "ChatPerf",
                "stop got no answer for turn=$turnId treatAsUnrecoverable=$treatAsUnrecoverable heldSteering=${held.size}"
            )
            // Steering sent while the host projector is wedged or idle is never read by the model.
            val key = _uiState.value.activeSessionSummary?.id ?: liveState.value.sessionUri?.removePrefix("ahp-session:/")
            // Back in the composer only when it is really withdrawn (as withdrawPendingMessageToDraft): one the runtime
            // already took, or whose removal never went out, still runs, and the copy would be sent a second time.
            val withdrawn = held.filter { !it.handedOff }.filter { msg ->
                userCancelledPendingIds += msg.id
                if (!key.isNullOrBlank()) withdrawnPendingTexts[msg.id] = key to pendingTextForComposer(msg.text)
                val sent = runCatching { ahpClient.cancelPendingMessage(msg.id, kind = "steering") }.getOrDefault(false)
                if (sent) {
                    viewModelScope.launch { delay(60_000L); withdrawnPendingTexts.remove(msg.id) }
                } else {
                    withdrawnPendingTexts.remove(msg.id)
                }
                sent
            }
            _uiState.update { st ->
                val restored = withdrawn.joinToString("\n") { pendingTextForComposer(it.text) }.trim()
                val updatedDrafts = if (restored.isNotEmpty() && !key.isNullOrBlank()) {
                    val existing = st.draftFor(key)
                    st.draftMessages + (key to if (existing.isBlank()) restored else "$existing\n$restored")
                } else st.draftMessages
                val toast = if (treatAsUnrecoverable) {
                    if (restored.isNotEmpty()) {
                        "宿主机无法结束该僵尸轮次，未读消息已放回输入框，请点「重启宿主机」或「新会话接力」"
                    } else {
                        "宿主机无法结束该僵尸轮次，请点「重启宿主机」原地恢复原会话，或「新会话接力」"
                    }
                } else if (restored.isEmpty() || key.isNullOrBlank()) {
                    "宿主机上这一轮其实已经结束，已更新状态"
                } else {
                    "宿主机上这一轮其实已经结束，未被读取的插队消息已放回输入框（如有图片需重新添加）"
                }
                st.copy(draftMessages = updatedDrafts, toastMessage = toast)
            }
        }
    }

    private fun restoreDroppedQueuedMessages(sessionUri: String?, removed: List<PendingChatMessage>) {
        // Only turns started since (or the latest one): an earlier "继续" in the history matched a queued "继续" and
        // the dropped message was lost without a word.
        val turnsBefore = liveState.value.turns.mapTo(HashSet()) { it.id }
        viewModelScope.launch {
            // A host that consumes the queue after cancelling starts a turn with the same text; skip those.
            delay(2_000L)
            val now = liveState.value
            if (now.sessionUri != sessionUri) return@launch
            val candidates = now.turns.filter { it.id !in turnsBefore } + listOfNotNull(now.turns.lastOrNull())
            val dropped = removed.filter { r ->
                candidates.none { io.github.rinceyuan.pilot.ui.chat.splitSystemNotices(it.userText).text.trim() == r.text.trim() } &&
                    now.pendingMessages.none { it.id == r.id }
            }
            if (dropped.isEmpty()) return@launch
            val key = _uiState.value.activeSessionSummary?.id
                ?: sessionUri?.removePrefix("ahp-session:/").orEmpty()
            if (key.isBlank()) return@launch
            Log.i(CONN_LOG_TAG, "restoring ${dropped.size} queued message(s) dropped by host after cancel")
            val restored = dropped.joinToString("\n") { pendingTextForComposer(it.text) }
            _uiState.update { st ->
                val existing = st.draftFor(key)
                val merged = if (existing.isBlank()) restored else "$existing\n$restored"
                st.copy(
                    draftMessages = st.draftMessages + (key to merged),
                    toastMessage = "中断后宿主机丢弃了 ${dropped.size} 条待发送消息，已放回输入框"
                )
            }
        }
    }

    /** Resends a failed turn's prompt after switching to [modelId] (used when a providers.json model is unavailable). */
    fun retryTurnWithModel(turnId: String, modelId: String) {
        val turn = liveState.value.turns.firstOrNull { it.id == turnId }
        val text = turn?.userText?.let { io.github.rinceyuan.pilot.ui.chat.splitSystemNotices(it).text }?.takeIf { it.isNotBlank() }
        if (text == null) {
            _uiState.update { it.copy(toastMessage = "找不到这一轮的原始消息，请手动重发") }
            return
        }
        ahpClient.selectModel(modelId)
        try {
            val result = ahpClient.sendUserMessage(text)
            diagnosticsLog.record("ChatPerf", "byok fallback resend session=${liveState.value.sessionUri} model=$modelId")
            val lostImages = turn.attachmentLabels.isNotEmpty()
            _uiState.update {
                it.copy(toastMessage = "已改用 $modelId 重发" + if (lostImages) "（原消息的图片未附带）" else "")
            }
            viewModelScope.launch {
                ahpClient.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000L)?.let { err ->
                    _uiState.update { it.copy(toastMessage = err) }
                }
            }
        } catch (e: Exception) {
            _uiState.update { it.copy(toastMessage = "重发失败: ${e.message}") }
        }
    }

    fun resumeTurn(turnId: String) {
        val sent = runCatching { ahpClient.resumeTurn(turnId) }.getOrDefault(false)
        _uiState.update {
            it.copy(toastMessage = if (sent) "已发送恢复执行指令" else "连接已断开，无法恢复轮次")
        }
    }

    fun toggleApproveAll() {
        val enable = !liveState.value.isApproveAllEnabled
        viewModelScope.launch {
            val ok = runCatchingActive { ahpClient.setSessionApproveAll(enable) }.getOrDefault(false)
            _uiState.update {
                it.copy(
                    toastMessage = when {
                        !ok -> "连接已断开，免审批切换未发送"
                        enable -> "已开启本会话免审批（自动放行）"
                        else -> "已关闭免审批（恢复人工确认）"
                    }
                )
            }
        }
    }

    fun updateSessionMode(mode: String) {
        val ok = runCatching { ahpClient.updateSessionConfig("mode", mode) }.getOrDefault(false)
        _uiState.update {
            it.copy(toastMessage = if (ok) "已切换会话模式：$mode" else "连接已断开，模式切换未发送")
        }
    }

    fun updateApprovalMode(approvalMode: String) {
        val ok = runCatching { ahpClient.updateSessionConfig("approvalMode", approvalMode) }.getOrDefault(false)
        _uiState.update {
            it.copy(toastMessage = if (ok) "已切换审批策略：$approvalMode" else "连接已断开，审批策略未发送")
        }
    }

    fun disposeCurrentSession() {
        // Only an attached session can be disposed; checking first keeps a running (re)connect alive instead of
        // cancelling it and then failing, which left the chat stuck with no reconnect pending.
        // currentSessionUri alone is set early by an AWPS resume; require a connected, attached session.
        if (ahpClient.currentSessionUri == null || ahpClient.webSocket == null ||
            liveState.value.phase != ConnectionPhase.CONNECTED
        ) {
            _uiState.update { it.copy(toastMessage = "实时连接尚未就绪，请连接成功后再销毁会话") }
            return
        }
        attachJob?.cancel()
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        val activeSummary = _uiState.value.activeSessionSummary
        val targetId = activeSummary?.id
            ?: liveState.value.sessionUri?.removePrefix("ahp-session:/")?.takeIf { it.isNotBlank() }
        val targetUpdatedAt = activeSummary?.lastUpdatedAt
        viewModelScope.launch {
            try {
                ahpClient.disposeCurrentSession(activeSummary?.ahpResourceUri ?: liveState.value.sessionUri)
                ahpClient.evictSessionSnapshot(activeSummary?.ahpResourceUri ?: liveState.value.sessionUri)
                if (!targetId.isNullOrBlank()) {
                    tokenStore.markSessionDisposed(targetId, targetUpdatedAt)
                    dropSessionAttention(targetId)
                    // Drop the disposed session from host-discovery cache so refreshDashboard() during the
                    // discovery cooldown never resurrects it and triggers a failed resumeSession on tap.
                    discoveredHostSessions.replaceAll { _, list -> list.filterNot { it.id == targetId } }
                }
                _uiState.update { st ->
                    val (normalized, _) = applyDisposedSessionState(
                        st.sessions,
                        tokenStore.getDisposedSessions()
                    )
                    val withoutHostOnlyDisposed = if (!targetId.isNullOrBlank()) {
                        normalized.filterNot { it.id == targetId && it.taskId.isNullOrBlank() }
                    } else normalized
                    tokenStore.saveDashboardSnapshot(st.environments, withoutHostOnlyDisposed, st.pinnedTaskIds)
                    st.copy(
                        screen = AppScreen.SESSIONS,
                        sessions = withoutHostOnlyDisposed,
                        activeSessionSummary = null,
                        toastMessage = "已关闭并销毁该远程会话"
                    )
                }
                refreshDashboard()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = "销毁会话失败: ${e.message}") }
            }
        }
    }

    fun createNewSessionOnActiveHost() {
        val hostId = _uiState.value.activeSessionSummary?.environmentId?.takeIf { it.isNotBlank() }
            ?: ahpClient.activeEnvironmentId
        if (hostId == null) {
            _uiState.update { it.copy(toastMessage = "当前宿主机不可用，请从会话列表选择宿主机") }
            return
        }
        createNewRemoteSession(
            targetEnvId = hostId,
            workingDirectory = liveState.value.workingDirectory.takeIf { it.isNotBlank() }
        )
    }

    /**
     * Smooth one-tap recovery for a session whose host AHP projector is wedged on an unrecoverable zombie turn:
     * opens a fresh session on the **exact same host** (e.g. Mac stays on Mac, Windows stays on Windows) with the
     * same working directory, mode, and model, renames it `<title> (续)`, and sends a context-restoration prompt
     * carrying any unsent composer draft.
     */
    fun handoffStuckSessionToNewSession() {
        val st = _uiState.value
        val live = liveState.value
        val hostId = st.activeSessionSummary?.environmentId?.takeIf { it.isNotBlank() }
            ?: ahpClient.activeEnvironmentId
        if (hostId == null) {
            _uiState.update { it.copy(toastMessage = "当前宿主机不可用，请从会话列表选择对应宿主机新建会话") }
            return
        }
        val sourceSessionId = live.sessionUri?.removePrefix("ahp-session:/")?.takeIf { it.isNotBlank() }
            ?: st.activeSessionSummary?.id.orEmpty()
        val sourceTitle = st.activeSessionSummary?.name?.takeIf { it.isNotBlank() }
            ?: live.sessionTitle
        val cwd = live.workingDirectory.takeIf { it.isNotBlank() }
            ?: st.activeSessionSummary?.workingDirectory
        val mode = live.sessionMode.takeIf { it.isNotBlank() } ?: "interactive"
        val draftText = if (sourceSessionId.isNotBlank()) st.draftFor(sourceSessionId).trim() else ""
        val handoffTitle = AhpParser.buildHandoffSessionTitle(sourceTitle)
        val handoffPrompt = AhpParser.buildSessionHandoffPrompt(
            sourceSessionId = sourceSessionId,
            sourceTitle = sourceTitle,
            workingDirectory = cwd.orEmpty(),
            recentTurns = live.turns,
            pendingUserMessage = draftText
        )
        val (safeModelId, safeEffort, safeTier) = AhpParser.resolveHandoffModelSelection(
            selectedModelId = live.selectedModelId,
            selectedReasoningEffort = live.selectedReasoningEffort,
            selectedContextTier = live.selectedContextTier,
            availableModels = live.availableModels
        )
        diagnosticsLog.record(
            "ChatPerf",
            "handoff stuck session=$sourceSessionId host=$hostId cwd=${cwd.orEmpty()} model=${live.selectedModelId}->${safeModelId ?: "auto"} draftLen=${draftText.length}"
        )
        createNewRemoteSessionInternal(
            targetEnvId = hostId,
            workingDirectory = cwd,
            mode = mode,
            modelId = safeModelId,
            reasoningEffort = safeEffort,
            contextTier = safeTier,
            initialTitle = handoffTitle,
            initialPrompt = handoffPrompt,
            initialAttachments = st.pendingImages,
            clearSourceDraftKey = sourceSessionId.takeIf { it.isNotBlank() }
        )
    }

    /**
     * Restarts the active session's AHP host process via a detached shell command (`createTerminal`) and
     * automatically re-attaches the **original** session once the host comes back online, clearing any
     * in-memory zombie turn without creating a new cloned session.
     */
    fun restartCurrentHostToRecoverSession() {
        if (hostRestartJob?.isActive == true) {
            toast("宿主机正在重启中，请稍候…")
            return
        }
        val st = _uiState.value
        val live = liveState.value
        val session = st.activeSessionSummary
        val hostId = session?.environmentId?.takeIf { it.isNotBlank() }
            ?: ahpClient.activeEnvironmentId
        val token = tokenStore.token
        if (session == null || hostId == null || token.isNullOrBlank()) {
            toast("当前会话或宿主机不可用，无法执行重启")
            return
        }
        // The restart goes out through a terminal on the live socket: without one it fails, and cancelling the
        // scheduled auto-reconnect below left the chat dead until a manual refresh.
        if (!ahpClient.isConnectedToHost(hostId)) {
            toast("未连接到该宿主机，请先重连会话")
            return
        }
        val hostInfo = st.environments.firstOrNull { it.id == hostId }
        val hostName = hostInfo?.shortHostName ?: hostId.take(8)
        val sessionId = live.sessionUri?.removePrefix("ahp-session:/")?.takeIf { it.isNotBlank() }
            ?: session.id
        val cwd = live.workingDirectory.takeIf { it.isNotBlank() } ?: session.workingDirectory

        autoReconnectJob?.cancel()
        diagnosticsLog.record("ChatPerf", "hostRestart start host=$hostId ($hostName) session=$sessionId")
        _uiState.update { it.copy(hostRestartStatus = "正在通知宿主机「$hostName」重启…") }

        hostRestartSessionId = session.id
        hostRestartJob = viewModelScope.launch {
            // Switched away meanwhile: prepareForHostRestart would close the socket of the chat now open. Asleep (screen
            // off): its openSession cleared the sleep and kept the stream connected with the screen off until the next
            // screen cycle; unlocking reconnects the chat the usual way.
            fun stillOnRestartedSession() = !ahpSuspendedForScreenOff &&
                _uiState.value.screen == AppScreen.CHAT && _uiState.value.activeSessionSummary?.id == session.id
            try {
                val dispatchResult = ahpClient.triggerHostRestartViaTerminal(
                    targetSessionId = sessionId,
                    workingDirectory = cwd,
                    platformHint = hostInfo?.platform
                )
                if (dispatchResult.isFailure) {
                    val errMsg = dispatchResult.exceptionOrNull()?.message ?: "触发重启失败"
                    diagnosticsLog.record("ChatPerf", "hostRestart dispatch failed: $errMsg")
                    _uiState.update { it.copy(hostRestartStatus = null, toastMessage = "宿主机重启失败：$errMsg") }
                    return@launch
                }

                _uiState.update { it.copy(hostRestartStatus = "宿主机「$hostName」正在重启，等待原会话恢复…") }

                // Give the old host process a window to drop its WebSocket and release .attached-host.lock
                // so we never accidentally re-attach to the dying process.
                val dropDeadline = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < dropDeadline && liveState.value.phase == ConnectionPhase.CONNECTED) {
                    delay(300L)
                }
                if (!stillOnRestartedSession()) {
                    _uiState.update { it.copy(hostRestartStatus = null) }
                    return@launch
                }
                ahpClient.prepareForHostRestart(live.sessionUri ?: "ahp-session:/$sessionId", hostId)
                delay(3_000L)

                var recovered = false
                for (attempt in 1..14) {
                    if (!stillOnRestartedSession()) {
                        // Left in place, the restart banner stayed on the list or the next chat.
                        _uiState.update { it.copy(hostRestartStatus = null) }
                        return@launch
                    }
                    _uiState.update {
                        it.copy(hostRestartStatus = "等待宿主机「$hostName」重新上线（第 $attempt 次检测）…")
                    }
                    val freshEnvs = runCatchingActive { api.listEnvironments(token) }.getOrNull()
                    if (freshEnvs != null) {
                        _uiState.update { it.copy(environments = freshEnvs) }
                    }
                    val candidateEnvs = freshEnvs ?: _uiState.value.environments
                    // The old entry may linger offline while the restarted host registered under a new id.
                    val targetEnv = candidateEnvs.firstOrNull { it.id == hostId && it.status == "online" }
                        ?: candidateEnvs.firstOrNull {
                            it.kind == "user-local" && it.status == "online" && it.shortHostName == hostName
                        }
                    if (targetEnv != null) {
                        _uiState.update { it.copy(hostRestartStatus = "宿主机已上线，正在恢复原会话…") }
                        val heavy = isCurrentChatHeavy()
                        if (heavy) ahpClient.clearLocalRunningTurns()
                        openSession(
                            session = session.copy(environmentId = targetEnv.id),
                            forceReconnect = true,
                            reloadFullHistory = !heavy
                        )
                        val joinResult = withTimeoutOrNull(14_000L) { attachJob?.join() }
                        if (joinResult != null && liveState.value.phase == ConnectionPhase.CONNECTED) {
                            recovered = true
                            break
                        }
                        // Host may still be finishing startup or session catalog hydration; reset and retry.
                        if (stillOnRestartedSession()) ahpClient.prepareForHostRestart("ahp-session:/$sessionId", targetEnv.id)
                    }
                    delay(2_500L)
                }

                if (recovered) {
                    diagnosticsLog.record("ChatPerf", "hostRestart recovered original session=$sessionId")
                    _uiState.update {
                        it.copy(
                            hostRestartStatus = null,
                            toastMessage = "宿主机「$hostName」已重启，原会话已恢复"
                        )
                    }
                    refreshDashboard(forceHostDiscovery = false)
                } else {
                    diagnosticsLog.record("ChatPerf", "hostRestart timed out waiting for host=$hostId")
                    _uiState.update {
                        it.copy(
                            hostRestartStatus = null,
                            toastMessage = "宿主机重启指令已发送，请稍后点右上角刷新重连原会话"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnosticsLog.record("ChatPerf", "hostRestart error: ${e.message}")
                _uiState.update {
                    it.copy(
                        hostRestartStatus = null,
                        toastMessage = "宿主机重启异常：${e.message ?: e.javaClass.simpleName}"
                    )
                }
            } finally {
                // Always clear the progress banner, including when the user switches to another session mid-restart.
                _uiState.update { if (it.hostRestartStatus != null) it.copy(hostRestartStatus = null) else it }
            }
        }
    }

    fun reconnectActiveSession() {
        ahpSuspendedForScreenOff = false
        autoReconnectAttempts = 0
        autoReconnectJob?.cancel()
        if (hostRestartJob?.isActive == true) {
            hostRestartJob?.cancel()
            hostRestartJob = null
            _uiState.update { if (it.hostRestartStatus != null) it.copy(hostRestartStatus = null) else it }
        }
        val session = _uiState.value.activeSessionSummary ?: return
        // A manual refresh is how users repair a wrong local state (e.g. "Copilot 正在执行" after the reply
        // ended); fast resume and incremental replay only add to the local transcript and never correct it.
        // A normal chat reloads its full snapshot; a heavy one cannot, so its running flags are dropped and a
        // turn that really runs comes back with its next action.
        val heavy = isCurrentChatHeavy()
        if (heavy) ahpClient.clearLocalRunningTurns()
        openSession(
            session,
            forceReconnect = true,
            reloadFullHistory = liveState.value.isOversizedWithoutHistory || !heavy
        )
    }

    /** Drops this chat's cached transcript (e.g. wrong bubbles kept from an older version) and loads it again. */
    fun clearSessionCacheAndReload() {
        val session = _uiState.value.activeSessionSummary ?: return
        val sessionUri = liveState.value.sessionUri ?: return
        // Over the host's 32 MiB limit and without cloud history, the cached turns are the only copy: cleared, the
        // chat stayed empty and every reload ended empty again (device: 25 turns lost, then 6 reloads).
        val shownChat = liveState.value.chatUri
        if (shownChat != null && liveState.value.turns.isNotEmpty() && shownChat in ahpClient.definitiveOversizedChatUris &&
            shownChat in ahpClient.historyUnavailableChatUris
        ) {
            diagnosticsLog.record("ChatPerf", "cache clear refused session=$sessionUri: its cached turns are the only copy")
            _uiState.update {
                it.copy(toastMessage = "该会话超出宿主机 32MB 上限且云端没有记录，本机缓存是唯一的历史副本，已保留（清除后无法找回）")
            }
            return
        }
        viewModelScope.launch {
            ahpClient.forgetSessionTranscript(sessionUri)
            diagnosticsLog.record("ChatPerf", "cleared cached transcript session=$sessionUri")
            _uiState.update { it.copy(toastMessage = "已清除本会话缓存，正在重新拉取记录…") }
            // Reload from the host itself (its latest turns): the cloud history a heavy chat attaches with can miss
            // turns the host has (device: a NAS session resumed by the CLI lost two turns in the middle, and this
            // reload kept showing the same gap). Only a chat the relay cannot carry keeps the cloud path. A forced
            // reconnect would take the fast resume, which keeps the (now empty) transcript.
            val chatUri = liveState.value.chatUri
            val relayCannotCarry = chatUri != null && chatUri in ahpClient.definitiveOversizedChatUris
            // A reload is how users report a transcript that looks wrong: keep attaching this chat from the host.
            if (chatUri != null && !relayCannotCarry) ahpClient.markCloudHistoryIncomplete(chatUri)
            openSession(session, reloadFullHistory = !relayCannotCarry)
        }
    }

    fun loadCloudHistory() {
        val token = tokenStore.token ?: return
        // Downloads that added nothing came seconds after an open, with no record of what started them.
        diagnosticsLog.record("ChatPerf", "cloud history load tapped session=${liveState.value.sessionUri} lag=${liveState.value.cloudHistoryLag != null}")
        ahpClient.retryCloudHistoryBackfill(token, _uiState.value.activeSessionSummary?.taskId)
    }

    fun loadOlderTurns() {
        if (liveState.value.turnsNextCursor == io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR) {
            // Restored from a trimmed cache: the turns before it are only available from a full snapshot.
            val session = _uiState.value.activeSessionSummary ?: return
            if (isCurrentChatHeavy()) {
                ahpClient.clearTrimmedHistoryMarker()
                val token = tokenStore.token
                if (token == null || !ahpClient.requestCloudHistory(token, session.taskId)) {
                    _uiState.update { it.copy(toastMessage = "该会话过大，更早的记录请在电脑端查看") }
                }
            } else {
                openSession(session, fromAutoReconnect = true, reloadFullHistory = true)
            }
            return
        }
        viewModelScope.launch {
            try {
                ahpClient.loadOlderTurns()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = "加载更早对话失败: ${e.message}") }
            }
        }
    }

    /** Chats attached through the lightweight path; a full snapshot reload would download the whole transcript. */
    private fun isCurrentChatHeavy(): Boolean {
        val live = liveState.value
        if (live.chatUri?.let { ahpClient.shouldUseLightweightAttach(it) || it in ahpClient.proactiveBypassChatUris } == true) return true
        if (live.isOversizedWithoutHistory) return true
        // The marks above are in memory only; after a restart the incremental replay path never sets them, so
        // also apply the attach-time heuristic to what the live state knows (context tokens, checkpoints).
        // Same history id the attach uses: a session without a cloud task never takes the lightweight path.
        val historyId = _uiState.value.activeSessionSummary?.taskId
        return io.github.rinceyuan.pilot.network.isProactivelyHeavySession(live.usageInfo, live.checkpoints.size, historyId)
    }

    /** A process killed in the background otherwise forgot every host's resume ticket (see exportReconnectState). */
    private fun persistReconnectState() {
        val state = ahpClient.exportReconnectState()
        viewModelScope.launch(Dispatchers.IO) { tokenStore.setReconnectState(state) }
    }

    fun onAppBackgrounded() {
        Log.i(CONN_LOG_TAG, "app backgrounded")
        diagnosticsLog.record("Lifecycle", "app backgrounded phase=${liveState.value.phase}")
        noteChatLeftView()
        isAppInForeground = false
        PinnedSessionRefreshWorker.isForegroundAppActive = false
        lastBackgroundedAtMs = System.currentTimeMillis()
        // A host prewarm started during a brief visit (a notification tapped and left) went on handshaking in the
        // background, and the socket was suspended at screen-off soon after (device: 3 of 6 host prewarms unused).
        if (_uiState.value.screen == AppScreen.SESSIONS && prewarmJob?.isActive == true) {
            prewarmJob?.cancel()
            diagnosticsLog.record("AhpPerf", "host prewarm cancelled: app backgrounded")
        }
        prewarmRetryJob?.cancel()
        persistReconnectState()
        // The snapshot reached disk only on leaving the chat or screen-off. An app update or a background kill
        // right after switching apps lost it, and a long chat then reopened empty behind a 10+ MB history download.
        // Not while a history backfill runs: the visible turns are then a stale preview that must not be paired
        // with the current seq.
        val live = liveState.value
        if (_uiState.value.screen == AppScreen.CHAT && live.turns.isNotEmpty() && !live.isLoadingOlderTurns) {
            ahpClient.cacheCurrentSessionSnapshot()
        }
        if (!checkScreenInteractive() && !ahpSuspendedForScreenOff && screenOffSuspendJob?.isActive != true) {
            onScreenTurnedOff()
        }
    }

    /**
     * Called when the Activity returns to foreground:
     * - If the socket already failed/disconnected, immediately reconnect with fresh retry budget.
     * - If the app was backgrounded > 4s and still reports CONNECTED, probe with an AWPS ping
     *   so any OS-frozen half-open TCP socket surfaces Broken pipe immediately and auto-heals.
     */
    fun onAppResumed() {
        val resumeMsg = "app resumed (ahpSuspended=$ahpSuspendedForScreenOff, phase=${liveState.value.phase})"
        Log.i(CONN_LOG_TAG, resumeMsg)
        diagnosticsLog.record("Lifecycle", resumeMsg)
        isAppInForeground = true
        PinnedSessionRefreshWorker.isForegroundAppActive = true
        isScreenInteractive = checkScreenInteractive()
        screenOffSuspendJob?.cancel()
        val wasAhpSuspended = ahpSuspendedForScreenOff
        ahpSuspendedForScreenOff = false
        refreshBatteryOptimizationStatus()
        // Mi Fitness may have restarted (or the band reconnected) while Pilot was away.
        if (tokenStore.wearBridgeEnabled) {
            // In the foreground Pilot may (re)start its foreground service, e.g. after the user stopped it.
            io.github.rinceyuan.pilot.service.BandLinkService.start(getApplication())
            if (!wearBridge.state.value.listening) viewModelScope.launch { wearBridge.connect() }
        }
        // Merge any unread pinned-session badges and state baselines detected by WorkManager while away.
        val lastBgAt = tokenStore.getLastPinnedBgRefreshAtMs()
        val bgWorkerRanWhileAway = lastBgAt > lastSyncedBgRefreshAtMs
        if (bgWorkerRanWhileAway) {
            lastSyncedBgRefreshAtMs = lastBgAt
            val bgObserved = tokenStore.getPinnedObservedStates()
            if (bgObserved.isNotEmpty()) {
                synchronized(attentionLock) {
                    lastObservedSessionStates.putAll(bgObserved)
                }
            }
        }
        val bgAttention = if (bgWorkerRanWhileAway) tokenStore.getPendingPinnedAttention() else emptyMap()
        val bgTracked = if (bgWorkerRanWhileAway) tokenStore.getPinnedObservedStates().keys else emptySet()
        val activeChatId = if (_uiState.value.screen == AppScreen.CHAT) _uiState.value.activeSessionSummary?.id else null
        if (bgAttention.isNotEmpty() || lastBgAt != _uiState.value.lastPinnedBgRefreshAtMs) {
            _uiState.update { cur ->
                val merged = mergeWorkerPinnedAttention(cur.attentionSessions, bgAttention, bgTracked, activeChatId)
                cur.copy(attentionSessions = merged, lastPinnedBgRefreshAtMs = lastBgAt)
            }
        }
        val st = _uiState.value
        val bgDuration = if (lastBackgroundedAtMs > 0L) System.currentTimeMillis() - lastBackgroundedAtMs else 0L
        // ON_RESUME also follows a pause without a stop (notification shade, a system dialog): only the first resume
        // after a stop counts the time away, or each shade pull refreshed the list / probed the socket again.
        lastBackgroundedAtMs = 0L
        val savedToken = tokenStore.token
        if (!savedToken.isNullOrBlank() && !taskFeedClient.isConnected.value) {
            taskFeedClient.start(viewModelScope, savedToken)
            taskFeedClient.reconnectNow()
        }
        if (st.screen == AppScreen.SESSIONS) {
            if (!savedToken.isNullOrBlank() && (wasAhpSuspended || bgDuration >= 4_000L)) {
                refreshDashboard()
            }
            return
        }
        if (st.screen != AppScreen.CHAT) return
        val session = st.activeSessionSummary ?: return
        tokenStore.clearPendingPinnedAttentionFor(session.id)
        forgetPendingAlert(session.id)
        CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), session.id, force = true)
        if (session.id in st.attentionSessions) {
            _uiState.update { it.copy(attentionSessions = it.attentionSessions - session.id) }
        }
        if (!session.isLiveCapable) return
        // An unlock / auto-reconnect attach may already be running while the phase still reads DISCONNECTED;
        // restarting it here threw away its tunnel and handshake and roughly doubled the reconnect time.
        if (attachJob?.isActive == true) return

        autoReconnectAttempts = 0
        val phase = liveState.value.phase
        when (phase) {
            // CONNECTING with no attach running: the attach died without settling the phase (device log: stuck on
            // "完成端到端加密认证" until the user backed out), so nothing would ever move it on.
            ConnectionPhase.DISCONNECTED, ConnectionPhase.ERROR, ConnectionPhase.CONNECTING -> {
                autoReconnectJob?.cancel()
                // After a screen-off suspend the socket was closed on purpose and the host's one is parked: a forced
                // attach skipped both the parked socket and the fast resume (device: 5.2 s full handshake on unlock
                // while that host's parked socket was alive). Nothing is left to distrust then.
                val suspendedCleanly = wasAhpSuspended && phase == ConnectionPhase.DISCONNECTED
                openSession(session, forceReconnect = !suspendedCleanly)
            }
            ConnectionPhase.CONNECTED -> {
                if (wasAhpSuspended || bgDuration >= 4_000L) {
                    probeJob?.cancel()
                    probeJob = viewModelScope.launch {
                        val alive = ahpClient.verifyConnectionAlive(timeoutMs = 3_000L)
                        val curUi = _uiState.value
                        if (!alive && curUi.screen == AppScreen.CHAT && curUi.activeSessionSummary?.id == session.id) {
                            openSession(session, forceReconnect = true, fromAutoReconnect = true)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    private fun maybePrewarmHostConnection(token: String, onlineLocalHosts: List<EnvironmentInfo>) {
        if (_uiState.value.isNetworkOffline || ahpSuspendedForScreenOff || !isAppInForeground || !checkScreenInteractive()) return
        if (_uiState.value.screen != AppScreen.SESSIONS) return
        if (attachJob?.isActive == true || prewarmJob?.isActive == true) return
        val st = _uiState.value
        val usable = onlineLocalHosts.filter { it.findAuthHpkeKey() != null }
        // Pinned sessions are opened most: keep their hosts' sockets warm (connected or parked) so they open with a
        // hot switch (~2 s) instead of a full handshake (5-7 s on device, e.g. after a network change dropped them).
        val pinnedHostIds = st.sessions
            .filter { st.isPinned(it) && it.isLiveCapable && (it.state == "in_progress" || it.state == "idle") }
            .mapNotNull { it.environmentId }
            .distinct()
            .filter { id -> usable.any { it.id == id } }
        // Hosts of sessions waiting for the user (待办 first, then 未读) come before the pinned ones: those are
        // the sessions opened next (from the list, the chat badge, a notification or the band).
        val attentionHostIds = st.sessions
            .filter { it.isLiveCapable && st.attentionSessions[it.id] != null }
            .sortedBy { if (st.attentionSessions[it.id] == SessionAttention.NEEDS_ATTENTION) 0 else 1 }
            .mapNotNull { it.environmentId }
            .distinct()
            .filter { id -> usable.any { it.id == id } }
        ahpClient.preferredParkHostIds = (attentionHostIds + pinnedHostIds).toSet()
        // Then the hosts of the sessions opened last: after a screen-off sleep or a network change their sockets are
        // gone, and the next open of one of them otherwise pays the whole handshake (device: 26 of 120 opens).
        val recentHostIds = synchronized(recentlyOpenedHostIds) { recentlyOpenedHostIds.toList() }
            .filter { id -> id !in pinnedHostIds && id !in attentionHostIds && usable.any { it.id == id } }
        fun isWarm(id: String) = ahpClient.isConnectedToHost(id) || ahpClient.hasParkedConnection(id)
        val now = System.currentTimeMillis()
        fun coolingDown(id: String) = now - (lastPrewarmAtByHost[id] ?: 0L) < 20_000L
        // Warming another host parks the current socket; never push out more than the pool can keep.
        val candidateIds = (attentionHostIds + pinnedHostIds.filter { it !in attentionHostIds } + recentHostIds)
            .take(ahpClient.maxParkedConnections + 1)
        val warmTargetId = candidateIds.firstOrNull { !isWarm(it) && !coolingDown(it) }
        val targetHost = warmTargetId?.let { id -> usable.first { it.id == id } } ?: run {
            val preferred = st.selectedHostFilterId?.let { id -> usable.firstOrNull { it.id == id } } ?: usable.firstOrNull()
            preferred?.takeIf { !ahpClient.isConnectedToHost(it.id) && !coolingDown(it.id) && candidateIds.isEmpty() }
        } ?: return
        // The chat just left stays subscribed for a quick reopen (REOPEN_GRACE_MS); warming another host parks it,
        // so give a quick look at the list a moment first. The prewarm used to skip the whole grace silently.
        if (ahpClient.currentSessionUri != null && !ahpClient.isConnectedToHost(targetHost.id)) {
            val waitMs = backToSessionsAtMs + PREWARM_AFTER_BACK_MS - now
            if (waitMs > 0L) {
                if (prewarmRetryJob?.isActive != true) {
                    prewarmRetryJob = viewModelScope.launch {
                        delay(waitMs)
                        prewarmRetryJob = null
                        maybePrewarmHostConnection(token, onlineLocalHosts)
                    }
                }
                return
            }
        }
        val reason = when (targetHost.id) {
            in attentionHostIds -> "attention"
            in pinnedHostIds -> "pinned"
            in recentHostIds -> "recent"
            else -> "default"
        }
        lastPrewarmAtByHost[targetHost.id] = now
        prewarmingHostId = targetHost.id
        prewarmJob = viewModelScope.launch {
            try {
                ahpClient.prewarmHostConnection(token, targetHost, parkSubscribedSession = true)
            } finally {
                if (prewarmingHostId == targetHost.id) {
                    prewarmingHostId = null
                }
            }
            if (warmTargetId != null) {
                diagnosticsLog.record("AhpPerf", "prewarmed $reason host env=${targetHost.id} warm=${isWarm(targetHost.id)}")
                // Next candidate host, if any is still cold.
                maybePrewarmHostConnection(token, onlineLocalHosts)
            }
        }
    }

    fun backToSessions() {
        noteChatLeftView()
        _uiState.value.activeSessionSummary?.let {
            recentlyOpenedSessions.note(it.id, System.currentTimeMillis())
            tokenStore.setRecentlyOpenedSessions(recentlyOpenedSessions.entries())
        }
        // Sending and going straight back to the list is a normal habit (device: twice, 0.6 s after a reply held while
        // connecting); the held reply was put back in the input and never went out. The connection now goes on and
        // sends it; a picture held with it is lost on leaving, so that one still goes back to the input.
        val held = _uiState.value.deferredSend
        val keepSending = held != null && attachJob?.isActive == true && _uiState.value.pendingImages.isEmpty() &&
            held.sessionKey == _uiState.value.activeSessionSummary?.id &&
            (held.sessionUri == null || held.sessionUri == liveState.value.sessionUri)
        if (keepSending && held != null) sendHeldReplyAfterLeaving(held) else returnDeferredSendToDraft("还没连上就离开了会话")
        networkChangeJob?.cancel()
        pendingDeepLinkSessionId = null
        pendingNewSessionModel = null
        readOnlyAwaitingHostId = null
        ahpSuspendedForScreenOff = false
        if (!keepSending) attachJob?.cancel()
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        prewarmJob?.cancel()
        autoReconnectAttempts = 0
        clearTransientChatUi()
        CopilotIslandService.stop(getApplication())
        hostRestartJob?.cancel()
        hostRestartJob = null
        // Stay subscribed for a moment: reopening the same chat right away (a quick look at the list) then needs
        // no reconnect + authenticate (device: 2-3 s each time). Opening any other session unsubscribes at once.
        ahpClient.cacheCurrentSessionSnapshot()
        backToSessionsAtMs = System.currentTimeMillis()
        prewarmRetryJob?.cancel()
        deferredUnsubscribeJob?.cancel()
        deferredUnsubscribeJob = viewModelScope.launch {
            delay(REOPEN_GRACE_MS)
            if (_uiState.value.screen != AppScreen.SESSIONS || attachJob?.isActive == true) return@launch
            // Cancelled at once, a quick look at the list threw away a requested download (device: 85 MB 9 s in,
            // reopened 2 s later and tapped again, from scratch). Opening another chat still cancels it at once.
            ahpClient.cancelCloudHistoryDownload()
            ahpClient.unsubscribeCurrent()
            val token = tokenStore.token ?: return@launch
            maybePrewarmHostConnection(token, _uiState.value.environments.filter { it.kind == "user-local" && it.status == "online" })
        }
        _uiState.update { it.copy(screen = AppScreen.SESSIONS, hostRestartStatus = null) }
        refreshDashboard()
    }

    /** Cloud coding-agent session opened read-only that still accepts REST steering. */
    val isActiveCloudSteerable: Boolean
        get() {
            val s = _uiState.value.activeSessionSummary ?: return false
            return s.remoteSteerable == true && !s.taskId.isNullOrBlank() &&
                liveState.value.phase == ConnectionPhase.READ_ONLY_HISTORY
        }

    private fun steerCloudTask(message: String?): Boolean {
        val token = tokenStore.token ?: return false
        val session = _uiState.value.activeSessionSummary ?: return false
        val taskId = session.taskId ?: return false
        viewModelScope.launch {
            val result = runCatchingActive { api.steerTask(token, taskId, message) }
            _uiState.update { st ->
                // The input box was cleared on send; put a follow-up that did not go out back as the draft.
                val drafts = if (result.isFailure && message != null && st.draftFor(session.id).isBlank()) {
                    st.draftMessages + (session.id to message)
                } else st.draftMessages
                st.copy(
                    draftMessages = drafts,
                    toastMessage = result.fold(
                        onSuccess = { if (message == null) "已请求中止云端任务" else "已向云端任务追加指令" },
                        onFailure = { e ->
                            "云端任务操作失败: ${e.message}" + if (message != null) "，已恢复输入框内容" else ""
                        }
                    )
                )
            }
        }
        return true
    }

    fun abortCloudTask() {
        steerCloudTask(null)
    }

    fun createCloudTaskPullRequest() {
        val token = tokenStore.token ?: return
        val taskId = _uiState.value.activeSessionSummary?.taskId ?: return
        viewModelScope.launch {
            val result = runCatchingActive {
                val (owner, repo) = api.getTaskRepository(token, taskId)
                    ?: error("该任务没有关联仓库，无法创建 PR")
                api.createTaskPullRequest(token, owner, repo, taskId) to "$owner/$repo"
            }
            _uiState.update {
                it.copy(toastMessage = result.fold(
                    onSuccess = { (num, repo) -> if (num != null) "已创建 PR：$repo#$num" else "已提交创建 PR 请求" },
                    onFailure = { e -> "创建 PR 失败: ${e.message}" }
                ))
            }
        }
    }

    private fun flushDeferredSend(deferred: DeferredSend): Boolean {
        if (_uiState.value.deferredSend != deferred) return false
        _uiState.update { it.copy(deferredSend = null) }
        diagnosticsLog.record("ChatPerf", "deferred send released session=${deferred.sessionUri}")
        val sent = sendReply(deferred.text, deferred.steer, attachmentsOverride = deferred.attachments)
        if (!sent) restoreDeferredToDraft(deferred)
        return sent
    }

    /**
     * The chat was left with [held] waiting for its connection: the attach goes on, and once connected the reply is
     * sent from the session list. A failed or slow connection puts it back in that chat's input. Reopening the chat
     * leaves it to the chat's own release; opening another chat returns it to the draft (openSession).
     */
    private fun sendHeldReplyAfterLeaving(held: DeferredSend) {
        diagnosticsLog.record("ChatPerf", "deferred send kept after leaving session=${held.sessionUri}")
        _uiState.update { it.copy(toastMessage = "连上后会自动发出这条消息") }
        viewModelScope.launch {
            val uri = held.sessionUri ?: liveState.value.sessionUri
            val settled = withTimeoutOrNull(HELD_REPLY_AFTER_LEAVING_MS) {
                liveState.first { s ->
                    s.sessionUri == uri && (s.phase == ConnectionPhase.CONNECTED || s.phase == ConnectionPhase.ERROR ||
                        s.phase == ConnectionPhase.READ_ONLY_HISTORY)
                }
            }
            if (_uiState.value.deferredSend != held || _uiState.value.screen == AppScreen.CHAT) return@launch
            val sent = settled?.phase == ConnectionPhase.CONNECTED && flushDeferredSend(held)
            if (sent) {
                _uiState.update { if (it.toastMessage == null) it.copy(toastMessage = "离开前的消息已发出") else it }
                // As after leaving a connected chat (backToSessions), whose grace ran out while this one connected.
                // unsubscribeCurrent lingers by itself while the reply waits in the host's queue.
                delay(REOPEN_GRACE_MS)
            } else {
                if (_uiState.value.deferredSend == held) returnDeferredSendToDraft("没能连上会话")
                // Still connecting: nothing on the list watches that attach any more.
                if (_uiState.value.screen == AppScreen.SESSIONS) attachJob?.cancel()
            }
            if (_uiState.value.screen == AppScreen.SESSIONS && attachJob?.isActive != true &&
                liveState.value.sessionUri == uri
            ) ahpClient.unsubscribeCurrent()
        }
    }

    /** Takes back a reply held for the connection; its text returns to the input. */
    fun cancelDeferredSend() {
        val deferred = _uiState.value.deferredSend ?: return
        _uiState.update { it.copy(deferredSend = null) }
        restoreDeferredToDraft(deferred)
    }

    /** The chat will not connect again by itself, so a held reply would never go out: give it back to the input. */
    private fun returnDeferredSendToDraft(reason: String) {
        val deferred = _uiState.value.deferredSend ?: return
        _uiState.update { it.copy(deferredSend = null, toastMessage = "$reason，待发送的消息已放回输入框") }
        restoreDeferredToDraft(deferred)
        diagnosticsLog.record("ChatPerf", "deferred send returned to draft ($reason) session=${deferred.sessionUri}")
    }

    private fun restoreDeferredToDraft(deferred: DeferredSend) {
        if (deferred.text.isBlank() && deferred.attachments.isEmpty()) return
        _uiState.update { st ->
            st.copy(
                draftMessages = st.draftsWithRestored(deferred.sessionKey, deferred.text),
                pendingImages = if (st.pendingImages.isEmpty()) deferred.attachments else st.pendingImages
            )
        }
    }

    /**
     * Drafts with [text] (a message that did not go out) put back into [key]'s draft. What the user typed since is
     * kept after it: only an empty draft used to take it back, so a failed send was lost while the toast said it
     * was back in the input.
     */
    private fun MainUiState.draftsWithout(key: String, text: String): Map<String, String> {
        val current = draftFor(key)
        val cleaned = when {
            current.trim() == text.trim() -> ""
            current.endsWith("\n$text") -> current.removeSuffix("\n$text")
            else -> current
        }
        return if (cleaned.isBlank()) draftMessages - key else draftMessages + (key to cleaned)
    }

    private fun MainUiState.draftsWithRestored(key: String, text: String): Map<String, String> {
        if (key.isBlank() || text.isBlank()) return draftMessages
        val current = draftFor(key)
        val merged = when {
            current.isBlank() -> text
            current.contains(text) -> current
            else -> "$text\n$current"
        }
        return draftMessages + (key to merged)
    }

    fun sendReply(
        text: String,
        sendAsSteering: Boolean = false,
        attachmentsOverride: List<PendingImageAttachment>? = null
    ): Boolean {
        if (isActiveCloudSteerable) {
            if (text.isBlank()) return false
            if (!steerCloudTask(text.trim())) return false
            val key = _uiState.value.activeSessionSummary?.id.orEmpty()
            _uiState.update { it.copy(draftMessages = it.draftMessages - key) }
            return true
        }
        val attachments = attachmentsOverride ?: _uiState.value.pendingImages
        val draftKey = _uiState.value.activeSessionSummary?.id
            ?: liveState.value.sessionUri?.removePrefix("ahp-session:/").orEmpty()
        // Still connecting (e.g. the host is waking a dormant session, 10-20 s): hold the reply and send it once
        // connected instead of making the user wait with the text typed.
        val liveNow = liveState.value
        if (liveNow.phase == ConnectionPhase.CONNECTING) {
            if (text.isBlank() && attachments.isEmpty()) return false
            if (_uiState.value.deferredSend != null || _uiState.value.isNetworkOffline || draftKey.isBlank()) return false
            _uiState.update {
                it.copy(
                    deferredSend = DeferredSend(draftKey, liveNow.sessionUri, text, sendAsSteering, attachments),
                    // Only the held text leaves the draft: a band, notification or plan-feedback reply kept the
                    // message being typed in the composer, and only the held text comes back if it fails.
                    draftMessages = it.draftsWithout(draftKey, text),
                    pendingImages = if (attachmentsOverride == null) emptyList() else it.pendingImages
                )
            }
            diagnosticsLog.record("ChatPerf", "send deferred until connected session=${liveNow.sessionUri}")
            return true
        }
        val unrecoverableTurn = liveState.value.unrecoverableStuckTurnId
        if (!unrecoverableTurn.isNullOrBlank()) {
            _uiState.update { st ->
                st.copy(
                    draftMessages = st.draftsWithRestored(draftKey, text),
                    toastMessage = "宿主机卡死在上一轮，请点「重启宿主机」原地恢复原会话，或点「新会话接力」继续"
                )
            }
            return false
        }
        // The host keeps a single steering message: a second one replaced the first before the model read it.
        // Queue it instead, so steering by default never loses what was already sent.
        val steeringOccupied = sendAsSteering && liveState.value.pendingMessages.any { it.kind == "steering" }
        val steer = sendAsSteering && !steeringOccupied
        return try {
            val sendStartedAtMs = System.currentTimeMillis()
            val sendResult = ahpClient.sendUserMessage(
                text = text,
                sendAsSteering = steer,
                attachments = attachments,
                // The turn is known to be open (waiting on background work): probing it with a new turn is only
                // refused and resent, with a misleading "still running the previous turn" toast.
                knownRunning = backgroundWaitCandidate(liveState.value) != null
            )
            pendingChatSendAtMs = sendStartedAtMs
            pendingChatSendSession = liveState.value.sessionUri
            chatFirstDeltaLogged = false
            diagnosticsLog.record(
                "ChatPerf",
                "send session=${liveState.value.sessionUri} outcome=${sendResult.outcome} " +
                    "steering=$steer occupied=$steeringOccupied attachments=${attachments.size}"
            )
            if (attachments.isNotEmpty() && attachmentsOverride == null) {
                _uiState.update { it.copy(pendingImages = emptyList()) }
            }
            // Verify AWPS broker delivery ack asynchronously; restore draft & warn on timeout/rejection
            viewModelScope.launch {
                val ackErr = ahpClient.awaitUserMessageAck(sendResult.pendingAck, timeoutMs = 5_000L)
                if (ackErr != null) {
                    val isUnrecoverable = liveState.value.unrecoverableStuckTurnId != null &&
                        ackErr.contains("宿主机卡死在上一轮")
                    _uiState.update { st ->
                        val updatedDrafts = st.draftsWithRestored(draftKey, text)
                        val sameSession = st.screen == AppScreen.CHAT && (
                            st.activeSessionSummary?.id == draftKey ||
                                liveState.value.sessionUri?.removePrefix("ahp-session:/") == draftKey
                        )
                        st.copy(
                            draftMessages = updatedDrafts,
                            pendingImages = if (sameSession && st.pendingImages.isEmpty()) attachments else st.pendingImages,
                            toastMessage = if (isUnrecoverable) {
                                "宿主机卡死在上一轮且无法取消，消息已放回输入框，请点「重启宿主机」或「新会话接力」"
                            } else ackErr
                        )
                    }
                }
            }
            when (sendResult.outcome) {
                SendMessageOutcome.QUEUED ->
                    _uiState.update {
                        it.copy(
                            toastMessage = if (steeringOccupied) {
                                "上一条插队消息还没被读取，本条已加入队列（避免覆盖）"
                            } else "已加入队列，当前轮次完成后将自动发送"
                        )
                    }
                SendMessageOutcome.STEERING ->
                    _uiState.update { it.copy(toastMessage = "已插队发送，Copilot 将在下一工具节点读取") }
                SendMessageOutcome.STARTED -> Unit
            }
            true
        } catch (e: Exception) {
            _uiState.update { it.copy(toastMessage = "发送失败，已保留输入框内容: ${e.message}") }
            false
        }
    }

    /**
     * The host refused to start a turn because it could not bind this phone's credentials to it (typically
     * a message that landed while the connection was re-authenticating). Re-authenticate and resend once.
     */
    private suspend fun resendAfterCredentialPinFailure(send: io.github.rinceyuan.pilot.data.RetryableSend) {
        val draftKey = send.sessionUri.removePrefix("ahp-session:/")
        fun restoreDraft(message: String) {
            _uiState.update { st ->
                val drafts = st.draftsWithRestored(draftKey, send.text)
                // The composer was emptied on the first send; put its images back with the text.
                val sameSession = st.screen == AppScreen.CHAT && st.activeSessionSummary?.id == draftKey
                val images = if (sameSession && st.pendingImages.isEmpty()) send.attachments else st.pendingImages
                st.copy(draftMessages = drafts, pendingImages = images, toastMessage = message)
            }
        }
        if (send.isRetry) {
            diagnosticsLog.record("ChatPerf", "credential-pin resend rejected again session=${send.sessionUri}")
            restoreDraft("电脑上这个会话仍无法绑定凭证（重新认证无效），消息已放回输入框；请点「重启宿主机恢复」或「新会话接力」")
            return
        }
        _uiState.update { it.copy(toastMessage = "宿主机未能绑定本机凭证，正在重新认证并自动重发…") }
        val reauthed = runCatchingActive { ahpClient.tryReAuthenticateOn32007() }.getOrDefault(false)
        val live = liveState.value
        val canResend = reauthed && live.phase == ConnectionPhase.CONNECTED &&
            live.sessionUri == send.sessionUri && live.activeTurnId == null
        val failure = if (!canResend) {
            "自动重发未成功"
        } else {
            runCatchingActive {
                val result = ahpClient.sendUserMessage(send.text, attachments = send.attachments, autoRetry = true, modelOverride = send.sentModel)
                ahpClient.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000L)
            }.getOrElse { it.message ?: "自动重发未成功" }
        }
        diagnosticsLog.record("ChatPerf", "credential-pin resend session=${send.sessionUri} reauthed=$reauthed delivered=${failure == null}")
        // A delivered resend is tracked as isRetry; if the host rejects it again, the branch above reports it.
        if (failure != null) restoreDraft("$failure，消息已放回输入框，请稍后手动重发")
    }

    /**
     * The host reopened the session runtime but its model catalog lacked the requested provider/model pair
     * (seen right after a host wakes). Resend once after a short wait without the exact providerId.
     */
    /** Puts an automatically resent message that did not go out back into its session's composer. */
    private fun restoreUnsentDraft(send: io.github.rinceyuan.pilot.data.RetryableSend, rawMessage: String) {
        // A host refusal already says the message went back to the composer.
        val message = rawMessage.replace("，消息已放回输入框，消息已放回输入框", "，消息已放回输入框")
        val draftKey = send.sessionUri.removePrefix("ahp-session:/")
        _uiState.update { st ->
            val drafts = st.draftsWithRestored(draftKey, send.text)
            // The composer was emptied on the first send; put its images back with the text.
            val sameSession = st.screen == AppScreen.CHAT && st.activeSessionSummary?.id == draftKey
            val images = if (sameSession && st.pendingImages.isEmpty()) send.attachments else st.pendingImages
            st.copy(draftMessages = drafts, pendingImages = images, toastMessage = message)
        }
    }

    /**
     * The host refused a message as a new turn because its previous turn is still running (the phone thought it
     * had ended). Send it again into that turn, steering or queued as the user's default says.
     */
    private suspend fun resendIntoRunningTurn(send: io.github.rinceyuan.pilot.data.RetryableSend) {
        val live = liveState.value
        if (live.sessionUri != send.sessionUri) {
            // Switched away just as the host refused it: the chat is still kept on its socket, queue it there. Never as
            // steering: that chat's pending list is not known here, and a second steering message replaces the first.
            val steer = false
            val queued = runCatching {
                ahpClient.queueIntoKeptChat(send.sessionUri, send.text, steer, send.attachments)
            }.getOrDefault(false)
            diagnosticsLog.record("ChatPerf", "resend into kept chat session=${send.sessionUri} steering=$steer queued=$queued")
            if (queued) {
                _uiState.update { it.copy(toastMessage = "原会话仍在执行上一轮，消息已在后台" + if (steer) "插队发送" else "加入队列") }
            } else {
                restoreUnsentDraft(send, "Copilot 仍在执行上一轮，消息未能自动重发，已放回输入框")
            }
            return
        }
        if (live.phase != ConnectionPhase.CONNECTED || live.activeTurnId == null) {
            restoreUnsentDraft(send, "Copilot 仍在执行上一轮，消息未能自动重发，已放回输入框")
            return
        }
        val steer = (send.asSteering ?: _uiState.value.steerByDefault) && live.pendingMessages.none { it.kind == "steering" }
        val failure = runCatchingActive {
            val result = ahpClient.sendUserMessage(
                send.text,
                sendAsSteering = steer,
                attachments = send.attachments,
                autoRetry = true,
                modelOverride = send.sentModel
            )
            ahpClient.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000L)
        }.getOrElse { it.message ?: "自动重发未成功" }
        diagnosticsLog.record("ChatPerf", "resend into running turn session=${send.sessionUri} steering=$steer delivered=${failure == null}")
        if (failure != null) {
            restoreUnsentDraft(send, "$failure，消息已放回输入框，请稍后手动重发")
        } else {
            _uiState.update {
                it.copy(
                    toastMessage = if (steer) "Copilot 仍在执行上一轮，已改为插队发送" else "Copilot 仍在执行上一轮，消息已加入队列"
                )
            }
        }
    }

    /**
     * The host still held a turn that had already ended with task_complete (CLI host bug) and the phone asked it to
     * end that turn; once it has, send the message again as a new turn.
     */
    private suspend fun resendAfterEndingFinishedTurn(send: io.github.rinceyuan.pilot.data.RetryableSend) {
        delay(FINISHED_TURN_RESEND_DELAY_MS)
        val live = liveState.value
        if (live.phase != ConnectionPhase.CONNECTED || live.sessionUri != send.sessionUri) {
            restoreUnsentDraft(send, "上一轮在宿主机上没有正常结束，消息未能自动重发，已放回输入框")
            return
        }
        // Clear any leftover local running flag from the finished zombie turn so autoRetry=true actually sends
        // a fresh `chat/turnStarted` instead of silently downgrading to `steering` into the dead turn.
        ahpClient.clearLocalRunningTurns()
        val failure = runCatchingActive {
            val result = ahpClient.sendUserMessage(
                send.text,
                sendAsSteering = send.asSteering ?: _uiState.value.steerByDefault,
                attachments = send.attachments,
                autoRetry = true,
                modelOverride = send.sentModel
            )
            ahpClient.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000L)
        }.getOrElse { it.message ?: "自动重发未成功" }
        diagnosticsLog.record("ChatPerf", "resend after ending finished turn session=${send.sessionUri} delivered=${failure == null}")
        if (liveState.value.unrecoverableStuckTurnId != null) {
            // Already surfaced and draft restored by onHostTurnUnrecoverable; avoid a duplicate or misleading toast.
            return
        }
        if (failure != null) {
            restoreUnsentDraft(send, "$failure，消息已放回输入框，请稍后手动重发")
        } else {
            _uiState.update { it.copy(toastMessage = "宿主机没有结束已完成的上一轮，已帮它结束并重新发送") }
        }
    }

    private suspend fun resendAfterModelCatalogMiss(send: io.github.rinceyuan.pilot.data.RetryableSend) {
        fun restoreDraft(message: String) = restoreUnsentDraft(send, message)
        if (send.isRetry) {
            diagnosticsLog.record("ChatPerf", "model-catalog resend rejected again session=${send.sessionUri}")
            restoreDraft("宿主机仍找不到所选模型，消息已放回输入框；请在模型菜单换一个模型后重发")
            return
        }
        _uiState.update { it.copy(toastMessage = "宿主机模型列表尚未就绪，2 秒后自动重发…") }
        delay(MODEL_CATALOG_RETRY_DELAY_MS)
        val live = liveState.value
        val canResend = live.phase == ConnectionPhase.CONNECTED && live.sessionUri == send.sessionUri && live.activeTurnId == null
        val failure = if (!canResend) {
            "自动重发未成功"
        } else {
            runCatchingActive {
                val result = ahpClient.sendUserMessage(
                    send.text,
                    attachments = send.attachments,
                    autoRetry = true,
                    omitProviderId = true,
                    modelOverride = send.sentModel
                )
                ahpClient.awaitUserMessageAck(result.pendingAck, timeoutMs = 5_000L)
            }.getOrElse { it.message ?: "自动重发未成功" }
        }
        diagnosticsLog.record("ChatPerf", "model-catalog resend session=${send.sessionUri} delivered=${failure == null}")
        if (failure != null) restoreDraft("$failure，消息已放回输入框，请稍后手动重发")
    }

    fun addImageFromUri(uri: Uri) {
        if (_uiState.value.pendingImages.size >= 3) {
            _uiState.update { it.copy(toastMessage = "单条消息最多附带 3 张图片") }
            return
        }
        val targetSessionId = _uiState.value.activeSessionSummary?.id
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val encoded = runCatching {
                val resolver = getApplication<Application>().contentResolver
                val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }?.takeIf { it.isNotBlank() } ?: "image_${System.currentTimeMillis() % 10000}.jpg"

                val maxSide = 1280
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                // inJustDecodeBounds always returns null; success is reported through outWidth/outHeight.
                (resolver.openInputStream(uri) ?: error("无法读取所选图片")).use {
                    BitmapFactory.decodeStream(it, null, boundsOpts)
                }
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) error("图片格式不受支持")
                var sampleSize = 1
                while (boundsOpts.outWidth / (sampleSize * 2) >= maxSide ||
                    boundsOpts.outHeight / (sampleSize * 2) >= maxSide
                ) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                    ?: error("图片格式不受支持")
                var scaled: Bitmap? = null
                val jpegBytes = try {
                    scaled = if (decoded.width > maxSide || decoded.height > maxSide) {
                        val ratio = minOf(maxSide.toFloat() / decoded.width, maxSide.toFloat() / decoded.height)
                        decoded.scale(
                            (decoded.width * ratio).toInt().coerceAtLeast(1),
                            (decoded.height * ratio).toInt().coerceAtLeast(1),
                            filter = true
                        )
                    } else {
                        decoded
                    }
                    val out = java.io.ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    out.toByteArray()
                } finally {
                    if (scaled != null && scaled !== decoded && !scaled.isRecycled) scaled.recycle()
                    if (!decoded.isRecycled) decoded.recycle()
                }
                val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                PendingImageAttachment(
                    id = java.util.UUID.randomUUID().toString(),
                    label = if (label.endsWith(".jpg", true) || label.endsWith(".jpeg", true)) label else "$label.jpg",
                    contentType = "image/jpeg",
                    base64Data = b64,
                    sizeBytes = jpegBytes.size
                )
            }
            encoded.onSuccess { img ->
                _uiState.update { st ->
                    if (st.screen != AppScreen.CHAT || st.activeSessionSummary?.id != targetSessionId || st.pendingImages.size >= 3) {
                        st
                    } else {
                        st.copy(pendingImages = st.pendingImages + img)
                    }
                }
            }.onFailure { err ->
                _uiState.update { st -> st.copy(toastMessage = "添加图片失败: ${err.message}") }
            }
        }
    }

    fun removePendingImage(id: String) {
        _uiState.update { st -> st.copy(pendingImages = st.pendingImages.filterNot { it.id == id }) }
    }

    fun refreshBackgroundStatus() {
        viewModelScope.launch {
            // Asked by the user: a host once marked as refusing the objective is asked again (a success clears it).
            runCatchingActive { ahpClient.fetchBackgroundAndAutopilotStatus(askObjectiveAnyway = true) }
            val after = liveState.value
            after.sessionUri?.let { uri ->
                val has = after.runningBackgroundWork.isNotEmpty() || !after.autopilotObjective?.objective.isNullOrBlank()
                backgroundStatusCheckedAt[uri] = System.currentTimeMillis() to has
                tokenStore.setSessionsWithBackgroundWork(backgroundStatusCheckedAt.filterValues { it.second }.keys)
            }
        }
        viewModelScope.launch {
            runCatchingActive { ahpClient.refreshCreditsAndAutoTiers() }
        }
    }

    /** A session the host reports as read (seen on the PC or another client) no longer needs the 未读 badge. */
    private fun clearAttentionReadElsewhere(hostSessions: List<SessionSummary>, listAskedAtMs: Long) {
        val cleared = attentionReadOnHost(_uiState.value.attentionSessions, attentionChangedAtMs, hostSessions, listAskedAtMs)
        if (cleared.isEmpty()) return
        diagnosticsLog.record("Attention", "unread cleared by host read bit: ${cleared.joinToString { it.take(8) }}")
        _uiState.update { st -> st.copy(attentionSessions = st.attentionSessions - cleared) }
        cleared.forEach {
            tokenStore.clearPendingPinnedAttentionFor(it)
            forgetPendingAlert(it)
            CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), it, force = true)
        }
    }

    fun setMcpServerRunning(serverId: String, start: Boolean) {
        val ok = runCatching { ahpClient.requestMcpServerRunning(serverId, start) }.getOrDefault(false)
        _uiState.update {
            it.copy(toastMessage = if (!ok) "连接已断开，无法${if (start) "启动" else "停止"} MCP" else if (start) "已请求启动 MCP 服务" else "已请求停止 MCP 服务")
        }
    }

    // --- Host terminals (AHP ahp-terminal:) ---

    private fun toast(msg: String) = _uiState.update { it.copy(toastMessage = msg) }

    fun refreshHostTerminals() {
        viewModelScope.launch { runCatching { ahpClient.refreshHostTerminals() } }
    }

    fun openTerminal(uri: String, title: String) {
        viewModelScope.launch { ahpClient.openTerminal(uri, title) }
    }

    fun closeTerminal() = ahpClient.closeTerminal()

    fun takeOverTerminal() {
        if (!ahpClient.takeOverTerminal()) toast("连接已断开，无法接管终端")
    }

    fun sendTerminalInput(data: String) {
        if (!ahpClient.sendTerminalInput(data)) toast("连接已断开，终端输入未发送")
    }

    fun resizeTerminal(cols: Int, rows: Int) {
        ahpClient.resizeTerminal(cols, rows)
    }

    fun createTerminal() {
        viewModelScope.launch {
            runCatching { ahpClient.createClientTerminal(ahpClient.state.value.workingDirectory) }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    toast("新建终端失败：${e.message ?: e.javaClass.simpleName}")
                }
        }
    }

    fun disposeTerminal(uri: String) {
        viewModelScope.launch {
            runCatching { ahpClient.disposeTerminal(uri) }
                .onSuccess { toast("已关闭终端") }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    toast("关闭终端失败：${e.message ?: e.javaClass.simpleName}")
                }
            runCatching { ahpClient.refreshHostTerminals() }
        }
    }

    // --- Automations (AHP ahp-automations://) ---

    fun openAutomations(targetEnvId: String? = null) {
        // Closing the sheet while a host connects below must cancel this open.
        val openGeneration = ahpClient.automationsOpenGeneration
        viewModelScope.launch {
            val token = tokenStore.token
            val onlineHosts = _uiState.value.environments.filter { it.kind == "user-local" && it.status == "online" }
            // From a chat the sheet belongs to the chat's host: connecting the main client to another host
            // would detach the live session (and list / run that other machine's automations).
            val chatHostId = _uiState.value.takeIf { it.screen == AppScreen.CHAT }?.activeSessionSummary?.environmentId
            if (targetEnvId == null && chatHostId != null && onlineHosts.none { it.id == chatHostId }) {
                toast("当前会话的宿主机不在线，无法查看自动化")
                return@launch
            }
            val desiredHost = targetEnvId?.let { id -> onlineHosts.firstOrNull { it.id == id } }
                ?: chatHostId?.let { id -> onlineHosts.firstOrNull { it.id == id } }
                ?: _uiState.value.selectedHostFilterId?.let { id -> onlineHosts.firstOrNull { it.id == id } }
                ?: onlineHosts.firstOrNull()
            if (!token.isNullOrBlank() && desiredHost != null) {
                val hostWithKey = if (desiredHost.findAuthHpkeKey() != null) {
                    desiredHost
                } else {
                    val refreshed = runCatchingActive { api.listEnvironments(token) }.getOrNull()
                    if (refreshed != null) _uiState.update { it.copy(environments = refreshed) }
                    refreshed?.firstOrNull { it.id == desiredHost.id && it.status == "online" } ?: desiredHost
                }
                if (!ahpClient.isConnectedToHost(hostWithKey.id)) {
                    runCatchingActive {
                        ahpClient.ensureConnected(
                            token = token,
                            env = hostWithKey,
                            forceReconnect = false,
                            keepConnectingPhase = false
                        )
                    }.onFailure { e ->
                        toast("连接宿主机失败：${e.message ?: e.javaClass.simpleName}")
                        return@launch
                    }
                }
            }
            ahpClient.openAutomations(expectedGeneration = openGeneration)
        }
    }

    fun openSessionByUri(sessionUri: String, hostEnvId: String? = null) {
        val normalized = sessionUri.trim()
        if (normalized.isEmpty()) return
        val sessionId = normalized.removePrefix("ahp-session:/")
        val existing = _uiState.value.sessions.firstOrNull {
            it.ahpResourceUri == normalized || it.id == sessionId
        }
        if (existing != null) {
            openSession(existing)
            return
        }
        val envId = hostEnvId
            ?: _uiState.value.selectedHostFilterId
            ?: _uiState.value.environments.firstOrNull { it.kind == "user-local" && it.status == "online" }?.id
        openSession(
            SessionSummary(
                id = sessionId,
                name = "定时任务运行记录",
                state = "idle",
                environmentId = envId,
                ahpResourceUri = normalized
            )
        )
    }

    fun closeAutomations() = ahpClient.closeAutomations()

    fun runAutomationNow(uri: String) {
        viewModelScope.launch {
            runCatching { ahpClient.runAutomationNow(uri) }
                .onSuccess { toast("已触发运行") }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    toast("运行失败：${e.message ?: e.javaClass.simpleName}")
                }
        }
    }

    fun loadAutomationRuns(uri: String) {
        viewModelScope.launch { runCatching { ahpClient.fetchAutomationRuns(uri) } }
    }

    fun setAutomationEnabled(uri: String, enabled: Boolean) {
        if (!ahpClient.setAutomationEnabled(uri, enabled)) toast("连接已断开，未能更新自动化")
    }

    fun removeAutomation(uri: String) {
        toast(if (ahpClient.removeAutomation(uri)) "已请求删除自动化" else "连接已断开，未能删除")
    }

    fun createAutomation(title: String, prompt: String, cron: String, timeZone: String, workingDirectory: String) {
        val ok = ahpClient.createScheduledAutomation(title, prompt, cron, timeZone, workingDirectory)
        toast(if (ok) "已提交创建：$title" else "连接已断开，未能创建自动化")
    }

    fun reorderQueuedMessages(orderedQueuedIds: List<String>) {
        val ok = runCatching { ahpClient.reorderQueuedMessages(orderedQueuedIds) }.getOrDefault(false)
        if (!ok) {
            _uiState.update { it.copy(toastMessage = "连接已断开，队列排序未发送") }
        }
    }

    fun confirmToolCall(
        turnId: String,
        toolCallId: String,
        approved: Boolean,
        selectedOptionId: String? = null,
        editedToolInput: String? = null,
        userSuggestion: String? = null
    ): Boolean {
        val ok = runCatching {
            ahpClient.confirmToolCall(
                turnId = turnId,
                toolCallId = toolCallId,
                approved = approved,
                selectedOptionId = selectedOptionId,
                editedToolInput = editedToolInput,
                userSuggestion = userSuggestion
            )
        }.getOrDefault(false)
        if (!ok) {
            _uiState.update { it.copy(toastMessage = "连接已断开，审批指令未发送") }
        }
        return ok
    }

    fun loadFullToolOutput(turnId: String, toolCallId: String, resourceUri: String) {
        viewModelScope.launch {
            ahpClient.loadFullToolOutput(turnId, toolCallId, resourceUri)
        }
    }

    fun confirmToolCallResult(turnId: String, toolCallId: String, approved: Boolean) {
        val ok = runCatching {
            ahpClient.confirmToolCallResult(turnId, toolCallId, approved)
        }.getOrDefault(false)
        if (!ok) {
            _uiState.update { it.copy(toastMessage = "连接已断开，结果确认未发送") }
        }
    }

    fun completeInputRequest(
        requestId: String,
        response: String,
        answers: Map<String, ChatInputAnswerPayload> = emptyMap()
    ): Boolean {
        val ok = runCatching {
            ahpClient.completeInputRequest(requestId, response, answers)
        }.getOrDefault(false)
        if (!ok) {
            _uiState.update { it.copy(toastMessage = "连接已断开，回复未发送") }
        }
        return ok
    }

    fun refreshSessionPlan() {
        viewModelScope.launch {
            runCatching { ahpClient.fetchSessionPlan() }
        }
    }

    fun updateSessionPlan(content: String) {
        viewModelScope.launch {
            val ok = runCatchingActive { ahpClient.updateSessionPlan(content) }.getOrDefault(false)
            if (ok) {
                _uiState.update { it.copy(toastMessage = "任务计划已保存至宿主机") }
            }
        }
    }

    fun deleteSessionPlan() {
        viewModelScope.launch {
            val ok = runCatchingActive { ahpClient.deleteSessionPlan() }.getOrDefault(false)
            if (ok) {
                _uiState.update { it.copy(toastMessage = "任务计划已清空") }
            }
        }
    }

    fun dismissSteeringConsumedNotice() {
        ahpClient.dismissSteeringConsumedNotice()
    }

    /**
     * A pending message's text for the composer: before the host echoes it, it is the local display text whose
     * " [图片×N]" label would otherwise be sent as words. The images themselves are not kept with it.
     */
    private fun pendingTextForComposer(text: String): String = text.replace(PENDING_IMAGE_LABEL, "").trimEnd()

    /** Takes a pending message back into the composer (e.g. a steering message the host will not read yet). */
    fun withdrawPendingMessageToDraft(id: String, kind: String) {
        val msg = liveState.value.pendingMessages.firstOrNull { it.id == id } ?: return
        if (msg.handedOff) {
            _uiState.update { it.copy(toastMessage = PENDING_HANDED_OFF_TOAST) }
            return
        }
        val key = _uiState.value.activeSessionSummary?.id
            ?: liveState.value.sessionUri?.removePrefix("ahp-session:/")
            ?: return
        withdrawnPendingTexts[id] = key to pendingTextForComposer(msg.text)
        viewModelScope.launch {
            // A refusal arrives within seconds; after that the withdrawal went through and the entry is not needed.
            delay(60_000L)
            withdrawnPendingTexts.remove(id)
        }
        // Not withdrawn (disconnected): it still runs on the host, so a copy in the composer would be sent twice.
        if (!cancelPendingMessage(id, kind)) {
            withdrawnPendingTexts.remove(id)
            return
        }
        val text = pendingTextForComposer(msg.text)
        _uiState.update { st ->
            val existing = st.draftFor(key)
            st.copy(
                draftMessages = st.draftMessages + (key to if (existing.isBlank()) text else "$existing\n$text"),
                toastMessage = if (text != msg.text) "已撤回到输入框（图片需重新添加）" else "已撤回到输入框"
            )
        }
    }

    /** True when the withdrawal went out to the host. */
    fun cancelPendingMessage(id: String, kind: String = "queued"): Boolean {
        if (liveState.value.pendingMessages.any { it.id == id && it.handedOff }) {
            _uiState.update { it.copy(toastMessage = PENDING_HANDED_OFF_TOAST) }
            return false
        }
        userCancelledPendingIds += id
        val ok = runCatching { ahpClient.cancelPendingMessage(id, kind) }.getOrDefault(false)
        if (!ok) {
            userCancelledPendingIds -= id
            _uiState.update { it.copy(toastMessage = "连接已断开，取消排队未发送") }
        }
        return ok
    }

    /** The host refused to withdraw [id]: the runtime already has it, so take back the copy put in the composer. */
    private fun onPendingMessageHandedOff(id: String) {
        userCancelledPendingIds -= id
        val withdrawn = withdrawnPendingTexts.remove(id)
        _uiState.update { st ->
            val drafts = if (withdrawn == null) st.draftMessages else {
                val (key, text) = withdrawn
                st.draftsWithout(key, text)
            }
            st.copy(draftMessages = drafts, toastMessage = PENDING_HANDED_OFF_TOAST)
        }
    }

    private fun ensureStudioSession(st: io.github.rinceyuan.pilot.ui.image.ImageStudioState): Pair<io.github.rinceyuan.pilot.ui.image.ImageStudioState, io.github.rinceyuan.pilot.ui.image.ImageStudioSession> {
        val existing = st.activeSession
        if (existing != null) return st to existing
        val created = io.github.rinceyuan.pilot.ui.image.ImageStudioSession(
            id = java.util.UUID.randomUUID().toString(),
            title = "新画板",
            updatedAtMs = System.currentTimeMillis()
        )
        val nextState = st.copy(sessions = listOf(created) + st.sessions, activeSessionId = created.id)
        return nextState to created
    }

    private fun updateStudioActiveSession(
        persist: Boolean = true,
        transform: (io.github.rinceyuan.pilot.ui.image.ImageStudioSession) -> io.github.rinceyuan.pilot.ui.image.ImageStudioSession
    ) {
        var snapshotToSave: List<io.github.rinceyuan.pilot.ui.image.ImageStudioSession>? = null
        _uiState.update { st ->
            val (ensured, active) = ensureStudioSession(st.imageStudio)
            val updated = transform(active).copy(updatedAtMs = System.currentTimeMillis())
            val nextSessions = listOf(updated) + ensured.sessions.filterNot { it.id == updated.id }
            snapshotToSave = nextSessions
            st.copy(imageStudio = ensured.copy(sessions = nextSessions, activeSessionId = updated.id))
        }
        if (persist) snapshotToSave?.let(::persistImageStudio)
    }

    /**
     * Saves only after the stored history was read: a save replaces the whole index and deletes blobs it doesn't
     * list, so one made before the load finished (or after it failed) would wipe every other board.
     */
    private fun persistImageStudio(list: List<io.github.rinceyuan.pilot.ui.image.ImageStudioSession>) {
        if (!imageStudioPersistReady) return
        val version = imageStudioSaveVersion.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) { imageStudioStore.saveAll(list, version) }
    }

    fun openImageStudio(sessionId: String? = null) {
        noteChatLeftView()
        _uiState.update { st ->
            val ret = if (st.screen == AppScreen.CHAT) AppScreen.CHAT else AppScreen.SESSIONS
            st.copy(
                screen = AppScreen.IMAGE_STUDIO,
                imageStudioReturnScreen = ret,
                imageStudio = st.imageStudio.copy(
                    activeSessionId = sessionId ?: st.imageStudio.activeSessionId,
                    unreadCompletedSessionId = null,
                    unreadCompletedLabel = null,
                    unreadCompletedPreviewBytes = null
                )
            )
        }
        if (!imageStudioLoaded) {
            imageStudioLoaded = true
            viewModelScope.launch {
                val loaded = withContext(Dispatchers.IO) { imageStudioStore.loadAll() }
                if (loaded == null) {
                    _uiState.update { st ->
                        val (ensured, _) = ensureStudioSession(st.imageStudio)
                        st.copy(imageStudio = ensured, toastMessage = "生图历史读取失败；为免覆盖旧记录，本次改动不会保存")
                    }
                    return@launch
                }
                var mergedToSave: List<io.github.rinceyuan.pilot.ui.image.ImageStudioSession>? = null
                _uiState.update { st ->
                    // Boards touched while the history was loading stay; the loaded ones are added, not dropped.
                    val touched = st.imageStudio.sessions.filter { it.turns.isNotEmpty() || it.references.isNotEmpty() }
                    val touchedIds = touched.mapTo(HashSet()) { it.id }
                    val merged = touched + loaded.filterNot { it.id in touchedIds }
                    if (touched.isNotEmpty()) mergedToSave = merged
                    if (merged.isEmpty()) {
                        val (ensured, _) = ensureStudioSession(st.imageStudio)
                        st.copy(imageStudio = ensured)
                    } else {
                        val preferred = sessionId ?: st.imageStudio.activeSessionId
                        st.copy(
                            imageStudio = st.imageStudio.copy(
                                sessions = merged,
                                activeSessionId = preferred?.takeIf { id -> merged.any { it.id == id } } ?: merged.first().id
                            )
                        )
                    }
                }
                imageStudioPersistReady = true
                mergedToSave?.let(::persistImageStudio)
            }
        } else {
            _uiState.update { st ->
                val (ensured, _) = ensureStudioSession(st.imageStudio)
                st.copy(imageStudio = ensured)
            }
        }
    }

    fun dismissImageStudioUnreadBanner() {
        _uiState.update { st ->
            st.copy(
                imageStudio = st.imageStudio.copy(
                    unreadCompletedSessionId = null,
                    unreadCompletedLabel = null,
                    unreadCompletedPreviewBytes = null
                )
            )
        }
    }

    fun createNewImageStudioSession() {
        if (_uiState.value.imageStudio.isGenerating) return
        _uiState.update { st ->
            // Drop any other untouched empty placeholder sessions so the list stays clean
            val nonEmpty = st.imageStudio.sessions.filter { it.turns.isNotEmpty() || it.references.isNotEmpty() }
            val fresh = io.github.rinceyuan.pilot.ui.image.ImageStudioSession(
                id = java.util.UUID.randomUUID().toString(),
                title = "新画板",
                updatedAtMs = System.currentTimeMillis()
            )
            st.copy(
                imageStudio = st.imageStudio.copy(
                    sessions = listOf(fresh) + nonEmpty,
                    activeSessionId = fresh.id
                ),
                toastMessage = "已新建空白生图画板"
            )
        }
    }

    fun selectImageStudioSession(sessionId: String) {
        _uiState.update { st ->
            if (st.imageStudio.sessions.none { it.id == sessionId }) st
            else st.copy(imageStudio = st.imageStudio.copy(activeSessionId = sessionId))
        }
    }

    fun deleteImageStudioSession(sessionId: String) {
        var snapshotToSave: List<io.github.rinceyuan.pilot.ui.image.ImageStudioSession>? = null
        _uiState.update { st ->
            val remaining = st.imageStudio.sessions.filterNot { it.id == sessionId }
            val nextActive = if (st.imageStudio.activeSessionId == sessionId) {
                remaining.firstOrNull()?.id
            } else {
                st.imageStudio.activeSessionId
            }
            val nextStudio = if (remaining.isEmpty()) {
                val fresh = io.github.rinceyuan.pilot.ui.image.ImageStudioSession(
                    id = java.util.UUID.randomUUID().toString(),
                    title = "新画板",
                    updatedAtMs = System.currentTimeMillis()
                )
                st.imageStudio.copy(sessions = listOf(fresh), activeSessionId = fresh.id)
            } else {
                st.imageStudio.copy(sessions = remaining, activeSessionId = nextActive)
            }
            snapshotToSave = nextStudio.sessions
            st.copy(imageStudio = nextStudio)
        }
        snapshotToSave?.let(::persistImageStudio)
    }

    /** Host whose defaults (directory, models) the live state carries: the one the client is connected to. */
    fun liveHostId(): String? = ahpClient.connectedEnvId

    fun closeImageStudio() {
        _uiState.update { st ->
            val target = if (st.imageStudioReturnScreen == AppScreen.CHAT && st.activeSessionSummary != null) {
                AppScreen.CHAT
            } else {
                AppScreen.SESSIONS
            }
            st.copy(screen = target)
        }
        // Back in the chat left for the studio: what it got meanwhile is read now, as on opening it. Its 未读 badge (and
        // the notification) stayed after the user had read it, and a completion settling then still buzzed the band.
        val st = _uiState.value
        val session = st.activeSessionSummary?.takeIf { st.screen == AppScreen.CHAT } ?: return
        tokenStore.clearPendingPinnedAttentionFor(session.id)
        forgetPendingAlert(session.id)
        CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), session.id, force = true)
        if (session.id in st.attentionSessions) {
            _uiState.update { it.copy(attentionSessions = it.attentionSessions - session.id) }
        }
    }

    fun setStudioReferenceFromUri(uri: android.net.Uri) {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val cr = getApplication<Application>().contentResolver
                    val raw = cr.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选图片")
                    // Downscale to <= 1024px JPEG 88% so 4G upload stays ~150KB instead of multi-MB lossless PNG
                    val maxEdge = 1024
                    val bmp = decodeUprightPhoto(raw, maxEdge) ?: error("图片解码失败")
                    val scaled = if (bmp.width > maxEdge || bmp.height > maxEdge) {
                        val scale = maxEdge.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                        android.graphics.Bitmap.createScaledBitmap(
                            bmp,
                            (bmp.width * scale).toInt().coerceAtLeast(1),
                            (bmp.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } else bmp
                    val out = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                    out.toByteArray() to "image/jpeg"
                }
            }
            loaded.onSuccess { (bytes, mime) ->
                addStudioReferenceImage(bytes = bytes, label = "相册原图", mimeOverride = mime)
            }.onFailure { err ->
                _uiState.update { it.copy(toastMessage = err.message ?: "读取参考图失败") }
            }
        }
    }

    /**
     * Decodes a photo upright (camera photos often keep the rotation only in EXIF, which re-encoding drops) and
     * without first allocating its full resolution (a 50 MP photo is ~200 MB as a bitmap).
     */
    private fun decodeUprightPhoto(raw: ByteArray, maxEdge: Int): android.graphics.Bitmap? {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val source = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(raw))
            return android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > maxEdge) {
                    val scale = maxEdge.toFloat() / longest
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1)
                    )
                }
            }
        }
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val decoded = android.graphics.BitmapFactory.decodeByteArray(
            raw, 0, raw.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        val degrees = runCatching {
            when (android.media.ExifInterface(java.io.ByteArrayInputStream(raw)).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL
            )) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (degrees == 0f) return decoded
        val rotated = android.graphics.Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, android.graphics.Matrix().apply { postRotate(degrees) }, true
        )
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }

    private fun detectImageMime(bytes: ByteArray): String =
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) "image/jpeg" else "image/png"

    fun addStudioReferenceImage(bytes: ByteArray, label: String, mimeOverride: String? = null) {
        val currentRefs = _uiState.value.imageStudio.references
        if (currentRefs.size >= 4) {
            _uiState.update { it.copy(toastMessage = "最多同时添加 4 张参考图，请先点 × 移除不需要的图") }
            return
        }
        // Avoid adding exact duplicate reference bytes twice
        if (currentRefs.any { it.bytes.size == bytes.size && it.bytes.contentEquals(bytes) }) {
            _uiState.update { it.copy(toastMessage = "该图片已在参考栏中，请在下方输入修改要求") }
            return
        }
        val mime = mimeOverride ?: detectImageMime(bytes)
        val ref = io.github.rinceyuan.pilot.ui.image.StudioReferenceImage(
            bytes = bytes,
            mimeType = mime,
            label = label.ifBlank { "参考图" }
        )
        updateStudioActiveSession { s ->
            s.copy(references = (s.references + ref).take(4))
        }
        val newCount = (_uiState.value.imageStudio.references.size).coerceAtLeast(1)
        _uiState.update {
            it.copy(toastMessage = "已加入参考栏（图$newCount），可在指令中用「图1」「图2」指定改法")
        }
    }

    fun removeStudioReferenceImage(refId: String) {
        updateStudioActiveSession { s ->
            s.copy(references = s.references.filterNot { it.id == refId })
        }
    }

    fun clearStudioReference() {
        updateStudioActiveSession { s ->
            s.copy(references = emptyList())
        }
    }

    fun generateOrEditStudioImage(
        userPrompt: String,
        preset: io.github.rinceyuan.pilot.network.ImageStylePreset?,
        aspect: io.github.rinceyuan.pilot.network.ImageAspectOption
    ) {
        val token = tokenStore.token?.takeIf { it.isNotBlank() }
        if (token == null) {
            _uiState.update { it.copy(toastMessage = "请先登录 GitHub 账号") }
            return
        }
        val (ensuredState, activeSession) = ensureStudioSession(_uiState.value.imageStudio)
        val targetSessionId = activeSession.id
        val refs = activeSession.references
        val isEdit = refs.isNotEmpty()
        val effectivePrompt = io.github.rinceyuan.pilot.network.CopilotImageClient.buildEffectivePrompt(
            userPrompt = userPrompt,
            preset = preset,
            isEdit = isEdit
        )
        if (effectivePrompt.isBlank()) return

        val turnId = java.util.UUID.randomUUID().toString()
        val displayPrompt = userPrompt.trim().ifEmpty { preset?.label ?: effectivePrompt }
        val pendingTurn = io.github.rinceyuan.pilot.ui.image.ImageStudioTurn(
            id = turnId,
            prompt = displayPrompt,
            styleLabel = preset?.label,
            isEdit = isEdit,
            sizeLabel = aspect.label,
            sourceImages = refs,
            isLoading = true
        )
        _uiState.update { st ->
            val updatedActive = activeSession.copy(
                title = if (activeSession.turns.isEmpty()) displayPrompt.take(16) else activeSession.title,
                updatedAtMs = System.currentTimeMillis(),
                turns = activeSession.turns + pendingTurn
            )
            val nextSessions = listOf(updatedActive) + ensuredState.sessions.filterNot { it.id == targetSessionId }
            st.copy(
                imageStudio = ensuredState.copy(
                    sessions = nextSessions,
                    activeSessionId = targetSessionId,
                    isGenerating = true,
                    generatingLabel = displayPrompt.take(16),
                    unreadCompletedSessionId = null,
                    unreadCompletedLabel = null,
                    unreadCompletedPreviewBytes = null
                )
            )
        }
        imageStudioJob?.cancel()
        imageStudioJob = viewModelScope.launch {
            val result = try {
                runCatchingActive {
                    if (refs.isNotEmpty()) {
                        imageClient.editImages(
                            token = token,
                            prompt = effectivePrompt,
                            sourceImages = refs.map { it.bytes to it.mimeType },
                            size = aspect.apiSize
                        )
                    } else {
                        imageClient.generateImage(
                            token = token,
                            prompt = effectivePrompt,
                            size = aspect.apiSize
                        )
                    }
                }
            } catch (e: CancellationException) {
                // Only this turn stops; isGenerating belongs to whatever runs now (a newer generation, or none).
                _uiState.update { st ->
                    st.copy(imageStudio = st.imageStudio.copy(sessions = st.imageStudio.sessions.map { sess ->
                        if (sess.id != targetSessionId) sess
                        else sess.copy(turns = sess.turns.map { t ->
                            if (t.id == turnId && t.isLoading) t.copy(isLoading = false, errorMessage = "已取消") else t
                        })
                    }))
                }
                throw e
            }
            var snapshotToSave: List<io.github.rinceyuan.pilot.ui.image.ImageStudioSession>? = null
            _uiState.update { st ->
                val nextSessions = st.imageStudio.sessions.map { sess ->
                    if (sess.id != targetSessionId) sess
                    else {
                        val updatedTurns = sess.turns.map { t ->
                            if (t.id != turnId) t
                            else result.fold(
                                onSuccess = { bytes -> t.copy(resultBytes = bytes, isLoading = false, errorMessage = null) },
                                onFailure = { err -> t.copy(isLoading = false, errorMessage = err.message ?: "生成失败，请重试") }
                            )
                        }
                        val outBytes = result.getOrNull()
                        // If single-image edit succeeded, keep original photo as 图1 and append result as 图2
                        // (or replace the latest result if already >= 2) so comparing/refining against original is effortless!
                        val nextRefs = if (outBytes != null && isEdit) {
                            val newResultRef = io.github.rinceyuan.pilot.ui.image.StudioReferenceImage(
                                bytes = outBytes,
                                mimeType = detectImageMime(outBytes),
                                label = STUDIO_RESULT_LABEL
                            )
                            // Only a previous result is replaced; the user's own photos all stay.
                            val base = if (sess.references.size >= 2 && sess.references.last().label == STUDIO_RESULT_LABEL) {
                                sess.references.dropLast(1)
                            } else {
                                sess.references
                            }
                            (base + newResultRef).takeLast(4)
                        } else {
                            sess.references
                        }
                        sess.copy(
                            updatedAtMs = System.currentTimeMillis(),
                            turns = updatedTurns,
                            references = nextRefs
                        )
                    }
                }
                snapshotToSave = nextSessions
                val outBytes = result.getOrNull()
                val awayFromStudio = st.screen != AppScreen.IMAGE_STUDIO
                st.copy(
                    imageStudio = st.imageStudio.copy(
                        sessions = nextSessions,
                        isGenerating = false,
                        generatingLabel = null,
                        unreadCompletedSessionId = if (outBytes != null && awayFromStudio) targetSessionId else st.imageStudio.unreadCompletedSessionId,
                        unreadCompletedLabel = if (outBytes != null && awayFromStudio) displayPrompt.take(16) else st.imageStudio.unreadCompletedLabel,
                        unreadCompletedPreviewBytes = if (outBytes != null && awayFromStudio) outBytes else st.imageStudio.unreadCompletedPreviewBytes
                    )
                )
            }
            snapshotToSave?.let(::persistImageStudio)
            val outBytes = result.getOrNull()
            if (outBytes != null && (_uiState.value.screen != AppScreen.IMAGE_STUDIO || !PinnedSessionRefreshWorker.isForegroundAppActive)) {
                postImageStudioCompletedNotification(
                    sessionId = targetSessionId,
                    label = displayPrompt.take(24),
                    imageBytes = outBytes
                )
            }
        }
    }

    private fun postImageStudioCompletedNotification(sessionId: String, label: String, imageBytes: ByteArray) {
        val ctx = getApplication<Application>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
            val channelId = "pilot_image_studio"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                nm.getNotificationChannel(channelId) == null
            ) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        channelId,
                        "AI 生图完成提醒",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val intent = android.content.Intent(ctx, io.github.rinceyuan.pilot.MainActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(io.github.rinceyuan.pilot.MainActivity.EXTRA_OPEN_IMAGE_STUDIO_SESSION_ID, sessionId)
            }
            val pi = android.app.PendingIntent.getActivity(
                ctx,
                sessionId.hashCode(),
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val bmp = android.graphics.BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
            val builder = androidx.core.app.NotificationCompat.Builder(ctx, channelId)
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle("AI 生图已完成")
                .setContentText("「$label」已生成，点击查看")
                .setAutoCancel(true)
                .setContentIntent(pi)
            if (bmp != null) {
                builder.setLargeIcon(bmp)
                builder.setStyle(
                    androidx.core.app.NotificationCompat.BigPictureStyle()
                        .bigPicture(bmp)
                        .bigLargeIcon(null as android.graphics.Bitmap?)
                )
            }
            nm.notify(9401, builder.build())
        }
    }

    fun saveStudioImageToGallery(bytes: ByteArray) {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                io.github.rinceyuan.pilot.ui.image.savePngToGallery(getApplication(), bytes)
            }
            _uiState.update { st ->
                st.copy(
                    toastMessage = saved.fold(
                        onSuccess = { name -> "已保存到相册 Pictures/Pilot/$name" },
                        onFailure = { err -> "保存失败：${err.message}" }
                    )
                )
            }
        }
    }

    fun attachStudioImageToActiveChat(bytes: ByteArray) {
        val active = _uiState.value.activeSessionSummary ?: return
        viewModelScope.launch {
            val encoded = withContext(Dispatchers.IO) {
                runCatching {
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("图片解码失败")
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
                    bmp.recycle()
                    val jpegBytes = out.toByteArray()
                    val b64 = android.util.Base64.encodeToString(jpegBytes, android.util.Base64.NO_WRAP)
                    PendingImageAttachment(
                        id = java.util.UUID.randomUUID().toString(),
                        label = "ai-image-${System.currentTimeMillis() % 10000}.jpg",
                        contentType = "image/jpeg",
                        base64Data = b64,
                        sizeBytes = jpegBytes.size
                    )
                }
            }
            encoded.onSuccess { img ->
                _uiState.update { st ->
                    val nextImages = if (st.pendingImages.size >= 3) st.pendingImages else st.pendingImages + img
                    st.copy(
                        screen = AppScreen.CHAT,
                        pendingImages = nextImages,
                        toastMessage = "已添加到「${active.displayTitle.take(12)}」待发附件"
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(toastMessage = err.message ?: "附加图片失败") }
            }
        }
    }

    fun dismissError() {
        ahpClient.dismissError()
    }

    fun dismissCompactionNotice() {
        ahpClient.dismissCompactionNotice()
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    // --- Server-side Pin / Archive / Delete ---

    fun togglePinSession(session: SessionSummary) {
        val token = tokenStore.token ?: return
        val taskId = session.taskId
        if (taskId.isNullOrBlank()) {
            // Host-direct live sessions without a cloud taskId use persistent local pinning
            val wasLocalPinned = session.id in _uiState.value.localPinnedSessionIds
            val nextLocal = tokenStore.toggleLocalPinnedSession(session.id)
            _uiState.update {
                it.copy(
                    localPinnedSessionIds = nextLocal,
                    toastMessage = if (wasLocalPinned) "已取消置顶" else "已本地置顶该会话"
                )
            }
            val cur = _uiState.value
            persistPinnedBaselineAndAttention(cur.sessions, cur.attentionSessions)
            syncPinnedBackgroundSchedule()
            return
        }
        // A session whose cloud task is archived is pinned locally (see below); unpinning must clear that too, and
        // only then does it also need the server unpin.
        if (session.id in _uiState.value.localPinnedSessionIds) {
            val nextLocal = tokenStore.removeLocalPinnedSession(session.id)
            _uiState.update { it.copy(localPinnedSessionIds = nextLocal) }
            if (taskId !in _uiState.value.pinnedTaskIds) {
                _uiState.update { it.copy(toastMessage = "已取消置顶") }
                val cur = _uiState.value
                persistPinnedBaselineAndAttention(cur.sessions, cur.attentionSessions)
                syncPinnedBackgroundSchedule()
                return
            }
        }
        val wasPinned = taskId in _uiState.value.pinnedTaskIds
        _uiState.update { st ->
            val next = if (wasPinned) st.pinnedTaskIds - taskId else st.pinnedTaskIds + taskId
            st.copy(pinnedTaskIds = next)
        }
        val updatedState = _uiState.value
        persistPinnedBaselineAndAttention(updatedState.sessions, updatedState.attentionSessions)
        syncPinnedBackgroundSchedule()
        val pinChange = PinChange(pinned = !wasPinned)
        pendingPinChanges[taskId] = pinChange
        // A quick pin + unpin ran both requests at once: the pin's follow-up pinTask (archived task) could land after
        // the unpin, and the pin came back at the next refresh. One task's requests now go out in order.
        val taskLock = pinTaskLocks.getOrPut(taskId) { kotlinx.coroutines.sync.Mutex() }
        viewModelScope.launch {
            taskLock.withLock {
            fun superseded() = pendingPinChanges[taskId] !== pinChange
            try {
                if (wasPinned) {
                    api.unpinTask(token, taskId)
                } else {
                    val resp = api.pinTask(token, taskId)
                    diagnosticsLog.record("Pins", "pin task=$taskId session=${session.id.take(8)} resp=${resp.take(160)}")
                }
                // Keep overlaying until a refresh that started after this point has replaced the pin list. A pin is
                // confirmed only once keepPinnedTaskListed is done: a refresh started while it unarchives the task
                // would read the pin list without it and show the pin gone for a moment.
                if (wasPinned) pinChange.confirmedAtMs = System.currentTimeMillis()
                // Device: the pin call succeeded, yet the next refresh dropped it: the task was archived while its
                // session kept running on the host, and the pin list leaves archived tasks out. Pinning means the
                // user wants it, so restore the task; only a deleted one falls back to a local pin.
                if (superseded()) return@withLock
                val toast = if (wasPinned) "已取消置顶" else when (keepPinnedTaskListed(token, taskId, session.id)) {
                    PinKept.RESTORED -> "已置顶（云端任务原已归档，已恢复为正常）"
                    PinKept.LOCAL -> "已置顶（云端任务已删除，改为本机置顶）"
                    PinKept.SERVER -> "已置顶该会话"
                }
                if (!wasPinned) pinChange.confirmedAtMs = System.currentTimeMillis()
                _uiState.update { it.copy(toastMessage = toast) }
            } catch (e: CancellationException) {
                pendingPinChanges.remove(taskId, pinChange)
                throw e
            } catch (e: Exception) {
                // A newer toggle decides the state now: rolling this one back would undo it.
                if (superseded()) return@withLock
                pendingPinChanges.remove(taskId, pinChange)
                // Rollback on failure
                _uiState.update { st ->
                    val rollback = if (wasPinned) st.pinnedTaskIds + taskId else st.pinnedTaskIds - taskId
                    st.copy(pinnedTaskIds = rollback, toastMessage = "置顶操作失败: ${e.message}")
                }
                val rolledBack = _uiState.value
                persistPinnedBaselineAndAttention(rolledBack.sessions, rolledBack.attentionSessions)
                syncPinnedBackgroundSchedule()
            }
            }
        }
    }

    private val pinTaskLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    private enum class PinKept { SERVER, RESTORED, LOCAL }

    /** Makes a just-pinned task stay in the server pin list: unarchives it, or pins its session locally if deleted. */
    private suspend fun keepPinnedTaskListed(token: String, taskId: String, sessionId: String): PinKept {
        val state = runCatchingActive { api.taskArchiveState(token, taskId) }
            .getOrDefault(io.github.rinceyuan.pilot.network.CmcApiClient.TaskArchiveState.ACTIVE)
        val kept = when (state) {
            io.github.rinceyuan.pilot.network.CmcApiClient.TaskArchiveState.ACTIVE -> PinKept.SERVER
            io.github.rinceyuan.pilot.network.CmcApiClient.TaskArchiveState.ARCHIVED ->
                // The pin made while archived may not carry over; pin again once the task is listed.
                if (runCatchingActive { api.unarchiveTask(token, taskId); api.pinTask(token, taskId) }.isSuccess) {
                    PinKept.RESTORED
                } else PinKept.LOCAL
            io.github.rinceyuan.pilot.network.CmcApiClient.TaskArchiveState.DELETED -> PinKept.LOCAL
        }
        if (kept != PinKept.SERVER) diagnosticsLog.record("Pins", "task=$taskId $state -> $kept session=${sessionId.take(8)}")
        val nextLocal = if (kept == PinKept.LOCAL) {
            tokenStore.addLocalPinnedSession(sessionId)
        } else {
            tokenStore.removeLocalPinnedSession(sessionId)
        }
        if (nextLocal != _uiState.value.localPinnedSessionIds) {
            _uiState.update { it.copy(localPinnedSessionIds = nextLocal) }
            val cur = _uiState.value
            persistPinnedBaselineAndAttention(cur.sessions, cur.attentionSessions)
            syncPinnedBackgroundSchedule()
        }
        return kept
    }

    /**
     * Local pins on sessions that have a cloud task only come from the archived-task fallback of an older version.
     * Once per run, turn them back into server pins (unarchiving the task) unless the task is deleted.
     */
    private fun restoreLocallyPinnedTasksOnce(token: String) {
        if (restoredLocalTaskPins) return
        restoredLocalTaskPins = true
        val st = _uiState.value
        val targets = st.sessions.filter { !it.taskId.isNullOrBlank() && it.id in st.localPinnedSessionIds }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            for (s in targets) {
                val taskId = s.taskId ?: continue
                val kept = keepPinnedTaskListed(token, taskId, s.id)
                if (kept == PinKept.LOCAL) continue
                if (kept == PinKept.RESTORED || runCatchingActive { api.pinTask(token, taskId) }.isSuccess) {
                    pendingPinChanges[taskId] = PinChange(pinned = true).also { it.confirmedAtMs = System.currentTimeMillis() }
                    _uiState.update { it.copy(pinnedTaskIds = it.pinnedTaskIds + taskId) }
                    if (kept == PinKept.RESTORED) _uiState.update { it.copy(toastMessage = "已把置顶会话「${s.displayTitle}」的云端任务恢复为正常") }
                }
            }
        }
    }

    fun archiveSession(session: SessionSummary) {
        val token = tokenStore.token ?: return
        val hostEnv = session.environmentId?.let { id -> _uiState.value.onlineHosts.firstOrNull { it.id == id } }
        val hostUri = session.ahpResourceUri?.takeIf { it.startsWith("ahp-session:/") }
        val taskId = session.taskId
        if (taskId == null && (hostEnv == null || hostUri == null)) {
            _uiState.update { it.copy(toastMessage = "该会话无任务 ID 且宿主机不在线，暂不支持归档") }
            return
        }
        viewModelScope.launch {
            try {
                // Host-side archive hides it on the PC too; cloud-only sessions skip it, host-only ones rely on it.
                var goneOnHost = false
                if (hostEnv != null && hostUri != null) {
                    val hostResult = runCatchingActive { ahpClient.setHostSessionArchived(token, hostEnv, hostUri, archived = true) }
                    goneOnHost = hostResult.exceptionOrNull()?.let(::isSessionGoneOnHost) == true
                    if (taskId == null && !goneOnHost) hostResult.getOrThrow()
                }
                if (taskId != null) api.archiveTask(token, taskId)
                // The host keeps listing a session it can no longer open; an expiring archive tombstone would let
                // it reappear, so such host-only entries are hidden for good.
                if (goneOnHost && taskId == null) tokenStore.markSessionDeleted(session.id, null)
                else tokenStore.markSessionArchived(session.id, taskId)
                dropSessionAttention(session.id)
                pinnedPrewarmer.cancelForSession(session.id)
                ahpClient.evictSessionSnapshot(session.ahpResourceUri)
                fun SessionSummary.isTarget() = id == session.id || (taskId != null && this.taskId == taskId)
                lastCloudSessions = lastCloudSessions.filterNot { it.isTarget() }
                discoveredHostSessions.replaceAll { _, list -> list.filterNot { it.isTarget() } }
                val updatedSessions = _uiState.value.sessions.filterNot { it.isTarget() }
                val updatedPins = if (taskId != null) _uiState.value.pinnedTaskIds - taskId else _uiState.value.pinnedTaskIds
                val updatedLocalPins = tokenStore.removeLocalPinnedSession(session.id)
                tokenStore.saveDashboardSnapshot(_uiState.value.environments, updatedSessions, updatedPins)
                _uiState.update { st ->
                    st.copy(
                        sessions = updatedSessions,
                        pinnedTaskIds = updatedPins,
                        localPinnedSessionIds = updatedLocalPins,
                        toastMessage = if (goneOnHost && taskId == null) "宿主机上已不存在该会话，已从列表移除" else "已归档会话"
                    )
                }
                val afterArchive = _uiState.value
                persistPinnedBaselineAndAttention(afterArchive.sessions, afterArchive.attentionSessions)
                syncPinnedBackgroundSchedule()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = "归档失败: ${e.message}") }
            }
        }
    }

    /**
     * Host-only sessions (no cloud task) cannot be deleted through AHP; archive them on the host so the PC hides
     * them too, then hide them here for good. A session the host lists but can no longer open (its data is gone)
     * fails that archive with "not found" and is only removed from the list.
     */
    private fun removeHostOnlySession(session: SessionSummary) {
        val token = tokenStore.token ?: return
        val hostEnv = session.environmentId?.let { id -> _uiState.value.onlineHosts.firstOrNull { it.id == id } }
        val hostUri = session.ahpResourceUri?.takeIf { it.startsWith("ahp-session:/") }
        viewModelScope.launch {
            val message = if (hostEnv != null && hostUri != null) {
                val result = runCatchingActive { ahpClient.setHostSessionArchived(token, hostEnv, hostUri, archived = true) }
                val error = result.exceptionOrNull()
                when {
                    error == null -> "已在宿主机归档并从列表移除（宿主机会话不支持永久删除）"
                    isSessionGoneOnHost(error) -> "宿主机上已不存在该会话，已从列表移除"
                    else -> {
                        _uiState.update { it.copy(toastMessage = "移除失败: ${error.message}") }
                        return@launch
                    }
                }
            } else {
                "已从本机列表移除（宿主机离线，电脑上的会话未改动）"
            }
            tokenStore.markSessionDeleted(session.id, null)
            dropSessionAttention(session.id)
            pinnedPrewarmer.cancelForSession(session.id)
            ahpClient.evictSessionSnapshot(session.ahpResourceUri)
            lastCloudSessions = lastCloudSessions.filterNot { it.id == session.id }
            discoveredHostSessions.replaceAll { _, list -> list.filterNot { it.id == session.id } }
            val updatedSessions = _uiState.value.sessions.filterNot { it.id == session.id }
            val updatedLocalPins = tokenStore.removeLocalPinnedSession(session.id)
            tokenStore.saveDashboardSnapshot(_uiState.value.environments, updatedSessions, _uiState.value.pinnedTaskIds)
            _uiState.update {
                it.copy(
                    sessions = updatedSessions,
                    localPinnedSessionIds = updatedLocalPins,
                    toastMessage = message
                )
            }
            val afterRemove = _uiState.value
            persistPinnedBaselineAndAttention(afterRemove.sessions, afterRemove.attentionSessions)
            syncPinnedBackgroundSchedule()
        }
    }

    private var archivedBrowserJob: Job? = null

    /** Opens the 「已归档的会话」 browser and loads archived cloud tasks and every online host's hidden sessions. */
    fun openArchivedBrowser() {
        val token = tokenStore.token ?: return
        archivedBrowserJob?.cancel()
        val st = _uiState.value
        val hosts = st.onlineHosts
        val notes = buildList {
            if (hosts.isEmpty()) add("没有在线的宿主机，只能列出云端归档的任务")
            st.recentlyOfflineHosts.forEach { add("「${it.shortHostName}」已离线，无法列出它上面的会话") }
        }
        _uiState.update { it.copy(archivedBrowser = ArchivedBrowserState(loading = true, notes = notes)) }
        archivedBrowserJob = viewModelScope.launch {
            val removedKeys = tokenStore.getDeletedSessionKeys()
            val (tasksResult, cloudSessionsResult, hostResults) = coroutineScope {
                val tasks = async { runCatchingActive { api.listArchivedTasks(token) } }
                val cloud = async { runCatchingActive { api.listSessions(token, pageSize = 50) } }
                val perHost = hosts.map { host ->
                    async {
                        host to runCatchingActive {
                            check(host.findAuthHpkeKey() != null) { "宿主机缺少加密公钥" }
                            ahpClient.listHostSessionsIncludingArchived(token, host)
                        }
                    }
                }
                Triple(tasks.await(), cloud.await(), perHost.awaitAll())
            }
            val errors = buildList {
                tasksResult.exceptionOrNull()?.let { add("云端：${it.message ?: it.javaClass.simpleName}") }
                hostResults.forEach { (host, result) ->
                    result.exceptionOrNull()?.let { add("${host.shortHostName}：${it.message ?: it.javaClass.simpleName}") }
                }
            }
            val items = buildArchivedSessionItems(
                archivedTasks = tasksResult.getOrNull().orEmpty(),
                cloudSessions = cloudSessionsResult.getOrNull().orEmpty(),
                hostSessions = hostResults.mapNotNull { (host, result) ->
                    result.getOrNull()?.let { list ->
                        host to list.map { applyHydratedCloudMetadata(it, hydratedCloudSessionCache[it.id]) }
                    }
                },
                removedKeys = removedKeys,
                hostNameFor = { st.hostShortNameFor(it) }
            )
            _uiState.update { cur ->
                val browser = cur.archivedBrowser ?: return@update cur
                cur.copy(archivedBrowser = browser.copy(loading = false, items = items, errors = errors))
            }
        }
    }

    fun closeArchivedBrowser() {
        archivedBrowserJob?.cancel()
        archivedBrowserJob = null
        _uiState.update { it.copy(archivedBrowser = null) }
    }

    /** Unarchives [item] on its host and / or in the cloud, drops its local tombstones and refreshes the list. */
    fun restoreArchivedSession(item: ArchivedSessionItem) {
        val token = tokenStore.token ?: return
        val browser = _uiState.value.archivedBrowser ?: return
        if (item.key in browser.restoringKeys) return
        fun setRestoring(on: Boolean) = _uiState.update { st ->
            st.copy(archivedBrowser = st.archivedBrowser?.let { b ->
                b.copy(restoringKeys = if (on) b.restoringKeys + item.key else b.restoringKeys - item.key)
            })
        }
        setRestoring(true)
        viewModelScope.launch {
            try {
                val hostSession = item.hostSession
                val hostUri = hostSession?.ahpResourceUri
                if (item.archivedOnHost && hostSession != null && hostUri != null) {
                    val env = _uiState.value.onlineHosts.firstOrNull { it.id == item.hostEnvId }
                        ?: error("宿主机已离线")
                    ahpClient.setHostSessionArchived(token, env, hostUri, archived = false)
                }
                if (item.cloudArchived && item.taskId != null) {
                    try {
                        api.unarchiveTask(token, item.taskId)
                    } catch (e: IllegalStateException) {
                        // Unarchiving the host session can already unarchive its cloud task.
                        if (!item.archivedOnHost || e.message?.contains("HTTP 409") != true) throw e
                    }
                }
                tokenStore.unmarkSessionRemoved(item.sessionIds + listOfNotNull(item.taskId))
                tokenStore.unmarkDisposedSessions(item.sessionIds)
                // Shown at once from the host cache; the forced discovery below replaces it with the host's reading.
                val envId = item.hostEnvId
                if (hostSession != null && envId != null) {
                    val restored = if (hostSession.state == "archived") hostSession.copy(state = "idle") else hostSession
                    discoveredHostSessions[envId] = discoveredHostSessions[envId].orEmpty()
                        .filterNot { it.id == restored.id } + restored
                }
                _uiState.update { st ->
                    st.copy(
                        archivedBrowser = st.archivedBrowser?.let { b ->
                            b.copy(items = b.items.filterNot { it.key == item.key }, restoringKeys = b.restoringKeys - item.key)
                        },
                        toastMessage = "已恢复「${item.title}」"
                    )
                }
                refreshDashboard(forceHostDiscovery = true)
            } catch (e: CancellationException) {
                setRestoring(false)
                throw e
            } catch (e: Exception) {
                setRestoring(false)
                _uiState.update { it.copy(toastMessage = "恢复失败: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    /** A removed session's unread/to-do badge and its notification would otherwise outlive it. */
    private fun dropSessionAttention(sessionId: String) {
        tokenStore.clearPendingPinnedAttentionFor(sessionId)
        // The background worker may have posted its alert before the UI merged the badge: cancel it either way.
        forgetPendingAlert(sessionId)
        CopilotIslandService.cancelCrossHostSessionAlert(getApplication(), sessionId, force = true)
        if (sessionId !in _uiState.value.attentionSessions) return
        _uiState.update { it.copy(attentionSessions = it.attentionSessions - sessionId) }
    }

    private fun isSessionGoneOnHost(t: Throwable): Boolean =
        t is io.github.rinceyuan.pilot.network.SessionNotFoundOnHostException ||
            io.github.rinceyuan.pilot.network.isSessionNotFoundRpcError(t.message)

    // --- Band app (wear/miband8pro) ---

    private fun startWearBridge() {
        _uiState.update {
            it.copy(
                wearBridgeEnabled = tokenStore.wearBridgeEnabled,
                wearNotifyEnabled = tokenStore.wearNotifyEnabled,
                bandAppVersion = tokenStore.wearBandAppVersion
            )
        }
        applyBandAlertSink()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val bundled = io.github.rinceyuan.pilot.wear.BandAppInstaller.bundled(getApplication())?.versionName
            _uiState.update { it.copy(bundledBandAppVersion = bundled) }
        }
        // Dispatched (not immediate): this runs from the constructor, before later properties are initialized.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            launch { wearBridge.state.collect { s -> _uiState.update { it.copy(wearState = s) } } }
            launch {
                // Keep the open band app current (the list, or the session it shows), at most once per interval:
                // a streaming reply changes the state many times a second and identical payloads are not resent.
                var pending: Job? = null
                combine(_uiState, liveState) { _, _ -> Unit }.collect {
                    if (!wearBridge.bandActive()) wearAlertSeen = null
                    if (pending?.isActive == true || !wearBridge.bandActive()) return@collect
                    pending = launch {
                        delay(WEAR_PUSH_INTERVAL_MS)
                        if (wearBridge.bandActive()) {
                            sendWearAlerts()
                            pushWearUpdate()
                        }
                    }
                }
            }
            if (tokenStore.wearBridgeEnabled) {
                io.github.rinceyuan.pilot.service.BandLinkService.start(getApplication())
                wearBridge.connect()
            }
        }
    }


    /** The session of the last band notification and when it was sent; see [WearProtocol.listMessage]'s focus. */
    @Volatile private var bandAlertFocus: Pair<String, Long>? = null

    /**
     * Band notifications waiting for their text, by session. A background session's alert is posted with generic text
     * and filled in ~6 s later (fillCrossHostAlertDetail); the band only ever got the generic one (device: every 已完成
     * went out 5-6 s before its text was filled), so it waits for the text, or sends the generic one after a while.
     */

    /**
     * [kind] is the alert's SessionAttention name: a session can go from 待处理 to 已完成 while the first alert's text
     * is still being fetched, and that text (待批准：…) must not go out under the second alert's title.
     */
    private class PendingBandAlert(val kind: String, val title: String, val body: String, val job: Job)

    private fun bandAlertKind(completed: Boolean): String =
        if (completed) SessionAttention.COMPLETED.name else SessionAttention.NEEDS_ATTENTION.name

    /** "sessionId:kind" of alerts whose text is being fetched (catch-ups run one at a time, so later ones wait). */
    private val alertFillsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * No text is coming for [sessionId]'s alert (no catch-up: mobile data with prewarm on Wi-Fi only, host offline,
     * nothing concluded): its band notification goes out now instead of after the full wait (device: all 9 of an
     * hour waited 12 s for nothing on mobile data).
     */
    private fun releasePendingBandAlert(sessionId: String, kind: String, text: String? = null) {
        val pending = pendingBandAlerts[sessionId]?.takeIf { it.kind == kind } ?: return
        if (!pendingBandAlerts.remove(sessionId, pending)) return
        pending.job.cancel()
        if (text == null) diagnosticsLog.record("Wear", "notify text not coming: generic")
        sendBandAlert(pending.title, text ?: pending.body, sessionId, pending.kind == SessionAttention.COMPLETED.name)
    }

    private fun applyBandAlertSink() {
        CopilotIslandService.bandAlertSink = if (tokenStore.wearBridgeEnabled && tokenStore.wearNotifyEnabled) {
            { title, body, sessionId, text, completed ->
                when {
                    sessionId == null || text == CopilotIslandService.Companion.BandAlertText.FINAL -> {
                        sessionId?.let { pendingBandAlerts.remove(it)?.job?.cancel() }
                        sendBandAlert(title, body, sessionId, completed)
                    }
                    text == CopilotIslandService.Companion.BandAlertText.FILLED -> {
                        // Only a waiting one of this alert: the text of one already sent (or skipped) is not sent again.
                        val kind = bandAlertKind(completed)
                        val pending = pendingBandAlerts[sessionId]?.takeIf { it.kind == kind }
                        if (pending != null && pendingBandAlerts.remove(sessionId, pending)) {
                            pending.job.cancel()
                            sendBandAlert(title, body, sessionId, completed)
                        }
                    }
                    else -> {
                        // A newer alert of the session replaces a waiting one (待处理 then 已完成: only 已完成 goes out).
                        pendingBandAlerts.remove(sessionId)?.job?.cancel()
                        val kind = bandAlertKind(completed)
                        lateinit var entry: PendingBandAlert
                        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                            val waitStartedAt = System.currentTimeMillis()
                            delay(BAND_ALERT_TEXT_WAIT_MS)
                            // Four alerts at once: each catch-up took 4-6 s in turn, and the last text came 0.2 s after
                            // its band notification had gone out generic (device). A fill still on its way is waited for.
                            while ("$sessionId:$kind" in alertFillsInFlight &&
                                System.currentTimeMillis() - waitStartedAt < BAND_ALERT_TEXT_MAX_WAIT_MS
                            ) delay(500)
                            if (pendingBandAlerts.remove(sessionId, entry)) {
                                diagnosticsLog.record("Wear", "notify text not filled in ${BAND_ALERT_TEXT_WAIT_MS / 1000} s: generic")
                                sendBandAlert(title, body, sessionId, completed)
                            }
                        }
                        entry = PendingBandAlert(kind, title, body, job)
                        pendingBandAlerts[sessionId] = entry
                        job.start()
                    }
                }
            }
        } else {
            // Band alerts turned off: the ones still waiting for their text (12-30 s) must not go out anyway.
            pendingBandAlerts.values.forEach { it.job.cancel() }
            pendingBandAlerts.clear()
            bandAlertCoalescer.clear()
            null
        }
    }

    private fun sendBandAlert(title: String, body: String, sessionId: String?, completed: Boolean) {
        // While Pilot's band app is open it buzzes for these itself (sendWearAlerts): no second notification.
        val now = System.currentTimeMillis()
        // Pilot is on screen: the alert is in front of the user already (device: 23 of 64 band buzzes).
        val onScreen = isAppInForeground && isScreenInteractive
        // A session finishing turn after turn while the user works it buzzed each time (device: 11 in an hour,
        // some under a minute apart); a wait for the user always does.
        val recentDone = completed && sessionId != null &&
            bandDoneNotifiedAt[sessionId]?.let { now - it < BAND_DONE_REPEAT_MS } == true
        if (onScreen || recentDone) {
            diagnosticsLog.record("Wear", "notify \"${title.take(30)}\" skipped: ${if (onScreen) "Pilot on screen" else "done again within 2 min"}")
        } else if (!wearBridge.bandActive(WEAR_APP_OPEN_MS)) {
            if (completed && sessionId != null) bandDoneNotifiedAt[sessionId] = now
            val bandBody = io.github.rinceyuan.pilot.wear.WearProtocol.notifyBody(body, keepEnd = completed)
            when (bandAlertCoalescer.offer(title, bandBody, now, sessionId)) {
                io.github.rinceyuan.pilot.wear.BandAlertCoalescer.Offer.DUPLICATE ->
                    diagnosticsLog.record("Wear", "notify \"${title.take(30)}\" skipped: sent already")
                io.github.rinceyuan.pilot.wear.BandAlertCoalescer.Offer.QUEUED -> Unit
                io.github.rinceyuan.pilot.wear.BandAlertCoalescer.Offer.QUEUED_FIRST -> drainBandAlerts()
            }
        }
    }

    /** Sends the band alerts batched over [BAND_ALERT_BATCH_MS] as one notification. */
    private fun drainBandAlerts() {
        viewModelScope.launch {
            delay(BAND_ALERT_BATCH_MS)
            val drained = bandAlertCoalescer.drain() ?: return@launch
            // Turned off during the batch wait: nothing more goes to the band.
            if (!(tokenStore.wearBridgeEnabled && tokenStore.wearNotifyEnabled)) {
                bandAlertCoalescer.clear()
                return@launch
            }
            val t = drained.title
            val result = wearBridge.notify(t, drained.body)
            // A band notification cannot open the band app (Mi Fitness shows it, the app is not told):
            // opening Pilot on the band soon after goes straight to this session instead.
            if (result.isSuccess) {
                bandAlertCoalescer.sent(drained)
                bandAlertFocus = drained.sid?.let { it to System.currentTimeMillis() }
            } else if (bandAlertCoalescer.notSent(drained, System.currentTimeMillis())) {
                // The same alert came again while this one was failing: it goes out after all.
                drainBandAlerts()
            }
            diagnosticsLog.record("Wear", "notify \"${t.take(30)}\" -> ${result.exceptionOrNull()?.message ?: "ok"}")
        }
    }

    fun setWearBridgeEnabled(enabled: Boolean) {
        tokenStore.wearBridgeEnabled = enabled
        _uiState.update { it.copy(wearBridgeEnabled = enabled) }
        applyBandAlertSink()
        if (enabled) {
            io.github.rinceyuan.pilot.service.BandLinkService.start(getApplication())
            viewModelScope.launch { wearBridge.connect() }
        } else {
            wearBridge.stop()
            io.github.rinceyuan.pilot.service.BandLinkService.stop(getApplication())
        }
    }

    fun setWearNotifyEnabled(enabled: Boolean) {
        tokenStore.wearNotifyEnabled = enabled
        _uiState.update { it.copy(wearNotifyEnabled = enabled) }
        applyBandAlertSink()
    }

    /** Asks Mi Fitness for Pilot's band permission (it shows its own consent screen) and starts listening. */
    fun authorizeWear() {
        viewModelScope.launch {
            val ok = wearBridge.connect(requestPermission = true)
            _uiState.update { it.copy(toastMessage = if (ok) "手环已连接" else "手环未连接：${wearBridge.state.value.error ?: "未知原因"}") }
        }
    }

    fun launchBandApp() {
        viewModelScope.launch {
            if (!wearBridge.state.value.listening && !wearBridge.connect()) {
                _uiState.update { it.copy(toastMessage = "手环未连接：${wearBridge.state.value.error ?: "未知原因"}") }
                return@launch
            }
            val result = wearBridge.launchWearApp()
            diagnosticsLog.record("Wear", "launch band app -> ${result.exceptionOrNull()?.message ?: "ok"}")
            _uiState.update { it.copy(toastMessage = result.exceptionOrNull()?.let { e -> "打开失败：${e.message}" } ?: "已在手环上打开 Pilot") }
            if (result.isSuccess) pushToLaunchedBandApp()
        }
    }

    /**
     * The band drops what its app sends before the link is fully up, so its first hellos may never arrive, while
     * phone-to-band messages go through at once. After launching it, push the list for a while until it says hello.
     */
    private suspend fun pushToLaunchedBandApp() {
        val launchedAt = System.currentTimeMillis()
        bandViewingSid = null
        repeat(WEAR_LAUNCH_PUSH_TRIES) {
            if (lastWearHelloAtMs >= launchedAt) return
            wearBridge.markActive()
            pushWearUpdate(force = true)
            delay(WEAR_LAUNCH_PUSH_INTERVAL_MS)
        }
    }

    /** Hands the bundled band app to 表盘自定义工具, which installs it over Bluetooth. */
    fun installBandApp() {
        val result = io.github.rinceyuan.pilot.wear.BandAppInstaller.install(getApplication())
        diagnosticsLog.record("Wear", "install band app -> ${result.exceptionOrNull()?.message ?: "opened installer"}")
        _uiState.update {
            it.copy(
                toastMessage = result.exceptionOrNull()?.let { e -> "无法安装：${e.message}" }
                    ?: "已在表盘自定义工具中打开；连不上手环时先强行停止小米运动健康，装完再打开它"
            )
        }
    }

    fun testBandNotify() {
        viewModelScope.launch {
            if (!wearBridge.state.value.listening) wearBridge.connect()
            val result = wearBridge.notify("Pilot", "这是一条手环测试提醒")
            _uiState.update { it.copy(toastMessage = result.exceptionOrNull()?.let { e -> "发送失败：${e.message}" } ?: "已发送测试提醒") }
        }
    }

    private fun wearSession(sid: String): SessionSummary? {
        val st = _uiState.value
        return st.sessions.firstOrNull { it.id == sid } ?: st.activeSessionSummary?.takeIf { it.id == sid }
    }

    /**
     * The phone's chat is this session (it may still be connecting). A minute after leaving the chat for the list it
     * is unsubscribed while its state still reads connected: the band then neither reconnected it nor could send
     * (device: 尚未连接到实时会话 on every band send until the chat was opened on the phone).
     */
    private fun isWearSessionCurrent(session: SessionSummary): Boolean {
        val live = liveState.value
        return _uiState.value.activeSessionSummary?.id == session.id && live.sessionUri == session.ahpResourceUri &&
            (live.phase != ConnectionPhase.CONNECTED || ahpClient.currentSessionUri == session.ahpResourceUri)
    }

    /** Someone looking at another chat on the phone is not switched away from it by the band. */
    private fun wearBlockedReason(sid: String): String? {
        val st = _uiState.value
        return if (isAppInForeground && st.screen == AppScreen.CHAT && st.activeSessionSummary?.id != sid) {
            "手机正在查看其他会话"
        } else null
    }

    /** Each session's attention when the open band app was last told about it; null = not known yet (re-seed). */
    private var wearAlertSeen: Map<String, SessionAttention>? = null

    /**
     * Tells the open band app when another session finishes or starts waiting for you (it buzzes and shows a toast),
     * for changes since it opened only. The session shown on the band buzzes from its own detail updates.
     */
    private suspend fun sendWearAlerts() {
        val st = _uiState.value
        val all = st.attentionSessions
        val seen = wearAlertSeen
        val now = settledAttention(all, attentionChangedAtMs, System.currentTimeMillis())
            .filter { (sid, att) -> att != SessionAttention.COMPLETED || !pendingCompletedAlerts.containsKey(sid) }
        // A completion not settled yet (or held while its live turn still runs) stays as last told: it alerts once
        // settled (the settle job calls back), or never if the session runs again meanwhile.
        wearAlertSeen = now + all.keys.filter { it !in now }.mapNotNull { sid -> seen?.get(sid)?.let { sid to it } }
        if (seen == null) return
        val changed = now.filter { (sid, att) -> seen[sid] != att && sid != bandViewingSid }
        // A burst (e.g. after reconnecting) gives one buzz for the most urgent change, not one per session.
        val (sid, att) = changed.entries.minByOrNull { if (it.value == SessionAttention.NEEDS_ATTENTION) 0 else 1 } ?: return
        val session = st.sessions.firstOrNull { it.id == sid } ?: return
        val kind = if (att == SessionAttention.NEEDS_ATTENTION) io.github.rinceyuan.pilot.wear.WearProtocol.ALERT_WAIT
        else io.github.rinceyuan.pilot.wear.WearProtocol.ALERT_DONE
        diagnosticsLog.record("Wear", "alert $kind ${sid.take(8)}")
        wearBridge.send(io.github.rinceyuan.pilot.wear.WearProtocol.alertMessage(sid, session.displayTitle, kind))
    }

    /** Another session waiting for an answer or approval (the band's 下一个待办), pinned ones first. */
    private fun wearNextPending(exceptSid: String): SessionSummary? {
        val st = _uiState.value
        return st.sessions
            .filter { it.id != exceptSid && st.attentionSessions[it.id] == SessionAttention.NEEDS_ATTENTION && it.isLiveCapable }
            .sortedByDescending { st.isPinned(it) }
            .firstOrNull()
    }

    /** Same 待办 / 未读 as the session list on the phone (the band shows them in the same colours). */
    private fun wearAttention(session: SessionSummary): String? =
        when (_uiState.value.attentionSessions[session.id]) {
            SessionAttention.NEEDS_ATTENTION -> io.github.rinceyuan.pilot.wear.WearProtocol.ATTN_INPUT
            SessionAttention.COMPLETED -> io.github.rinceyuan.pilot.wear.WearProtocol.ATTN_DONE
            null -> null
        }

    /**
     * The question Copilot is waiting on in the live chat right now: only one in its last turn while that turn is
     * still running. An unanswered question left in an earlier or finished turn no longer blocks anything, so the
     * band's 继续 must go out as a normal message instead of being refused as an answer to it.
     */
    private fun wearPendingInput(): ChatInputRequest? {
        val last = liveState.value.turns.lastOrNull { !it.isInternal }?.takeIf { it.isActive } ?: return null
        return AhpParser.findPendingInputRequest(listOf(last))
    }

    private class SessionLastLine(val updatedAt: String?, val readAtMs: Long, val line: String)

    /** Last-sentence lines of sessions that are not the live chat, by id (main thread only). */
    private val sessionLastLineMemo = HashMap<String, SessionLastLine>()

    /**
     * The last sentence of [s]'s last reply (the phone list's and the band's second line): from the live chat,
     * else from its cached snapshot. A busy session's lastUpdatedAt changes all the time while its snapshot does
     * not, so that is re-read at most once a minute.
     */
    private suspend fun sessionLastLine(s: SessionSummary): String {
        val p = io.github.rinceyuan.pilot.wear.WearProtocol
        if (isWearSessionCurrent(s) && liveState.value.turns.isNotEmpty()) return p.lastSentence(p.lastReplyText(liveState.value.turns))
        val now = System.currentTimeMillis()
        sessionLastLineMemo[s.id]?.takeIf { it.updatedAt == s.lastUpdatedAt || now - it.readAtMs < WEAR_LAST_LINE_REREAD_MS }
            ?.let { return it.line }
        val turns = runCatching { ahpClient.peekCachedSessionSnapshot(s.ahpResourceUri)?.turns }.getOrNull().orEmpty()
        val line = p.lastSentence(p.lastReplyText(turns))
        sessionLastLineMemo[s.id] = SessionLastLine(s.lastUpdatedAt, now, line)
        return line
    }

    private suspend fun wearLastLine(s: SessionSummary): String = sessionLastLine(s)

    /** A fresher snapshot of [sessionId] arrived (prewarm): show its new last sentence now, not up to a minute later. */
    private fun refreshSessionLastLine(sessionId: String) {
        sessionLastLineMemo.remove(sessionId)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            val st = _uiState.value
            val session = st.sessions.take(SESSION_LAST_LINES_MAX).firstOrNull { it.id == sessionId } ?: return@launch
            val line = sessionLastLine(session)
            if (line.isNotBlank() && st.sessionLastLines[sessionId] != line) {
                _uiState.update { it.copy(sessionLastLines = it.sessionLastLines + (sessionId to line)) }
            }
        }
    }

    /** Keeps [MainUiState.sessionLastLines] current for the first sessions of the list while it is shown. */
    private fun startSessionLastLines() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            _uiState
                .map { st ->
                    if (st.screen != AppScreen.SESSIONS) null
                    else st.sessions.take(SESSION_LAST_LINES_MAX).map { it.id to it.lastUpdatedAt }
                }
                .distinctUntilChanged()
                .collectLatest { keys ->
                    if (keys == null) return@collectLatest
                    delay(600L)
                    val st = _uiState.value
                    val lines = LinkedHashMap<String, String>()
                    for (s in st.sessions.take(SESSION_LAST_LINES_MAX)) {
                        sessionLastLine(s).takeIf { it.isNotBlank() }?.let { lines[s.id] = it }
                    }
                    if (lines != _uiState.value.sessionLastLines) _uiState.update { it.copy(sessionLastLines = lines) }
                }
        }
    }

    /** The live chat's running turn, if [s] is the live chat and it runs. */
    private fun wearRunningTurn(s: SessionSummary): io.github.rinceyuan.pilot.data.ChatTurn? =
        if (isWearSessionCurrent(s)) liveState.value.turns.lastOrNull { it.isActive && !it.isInternal } else null

    private suspend fun wearListItems(): List<io.github.rinceyuan.pilot.wear.WearProtocol.ListItem> {
        val st = _uiState.value
        val now = System.currentTimeMillis()
        // Same order as the phone's list: pinned first, then 待办, then the rest (newest first within each).
        return st.sessions
            .filter { st.isPinned(it) || (it.isLiveCapable && (it.state == "in_progress" || it.state == "idle")) }
            .map { s ->
                val running = s.state == "in_progress" || (isWearSessionCurrent(s) && liveState.value.activeTurnId != null)
                val updatedMs = io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(s.lastUpdatedAt)?.toEpochMilli()
                io.github.rinceyuan.pilot.wear.WearProtocol.ListItem(
                    sid = s.id,
                    title = s.displayTitle,
                    host = st.hostShortNameFor(s.environmentId),
                    running = running,
                    attention = wearAttention(s),
                    updatedMinutesAgo = updatedMs?.let { ((now - it) / 60_000L).coerceAtLeast(0L) },
                    pinned = st.isPinned(s),
                    offline = !(s.isLiveCapable && (s.state == "in_progress" || s.state == "idle")),
                    step = wearRunningTurn(s)?.let { io.github.rinceyuan.pilot.wear.WearProtocol.currentStep(it) }
                ) to (updatedMs ?: 0L)
            }
            .sortedWith(compareBy<Pair<io.github.rinceyuan.pilot.wear.WearProtocol.ListItem, Long>> { (item, _) ->
                when {
                    item.pinned -> 0
                    item.attention == io.github.rinceyuan.pilot.wear.WearProtocol.ATTN_INPUT -> 1
                    else -> 2
                }
            }.thenByDescending { it.second })
            .map { it.first }
            .take(io.github.rinceyuan.pilot.wear.WearProtocol.MAX_LIST_ITEMS)
            // Only for the rows sent: a session's line may need reading its snapshot from disk.
            .map { item -> st.sessions.firstOrNull { it.id == item.sid }?.let { item.copy(lastLine = wearLastLine(it)) } ?: item }
    }

    /** The session's turns: the live chat's when it is the phone's current one, else its cached snapshot. */
    private suspend fun wearTurns(session: SessionSummary): List<io.github.rinceyuan.pilot.data.ChatTurn> {
        val live = liveState.value
        return if (isWearSessionCurrent(session) && live.turns.isNotEmpty()) live.turns
        else runCatching { ahpClient.loadCachedSessionSnapshot(session.ahpResourceUri)?.turns }.getOrNull().orEmpty()
    }

    private suspend fun wearDetail(sid: String): io.github.rinceyuan.pilot.wear.WearProtocol.Detail? {
        val session = wearSession(sid) ?: return null
        val live = liveState.value
        val current = isWearSessionCurrent(session)
        val turns = wearTurns(session)
        val reply = io.github.rinceyuan.pilot.wear.WearProtocol.lastReplyText(turns)
        val runningTurn = wearRunningTurn(session)
        val next = wearNextPending(sid)
        val defaultPhrases = wearDefaultPhrases()
        val input = if (current) wearPendingInput() else null
        val q = input?.questions?.singleOrNull()
        val choices = input?.let(::wearChoices)
        val question = input?.let {
            val text = q?.let { listOf(it.title, it.message).firstOrNull { s -> s.isNotBlank() } } ?: it.message
            when {
                choices.isNullOrEmpty() -> "请在手机上回答：" + text.ifBlank { "${it.questions.size} 个问题" }
                else -> text.ifBlank { "Copilot 在等你回答" }
            }
        }
        val snippet = io.github.rinceyuan.pilot.wear.WearProtocol.tailSnippet(reply)
        return io.github.rinceyuan.pilot.wear.WearProtocol.Detail(
            sid = sid,
            title = session.displayTitle,
            host = _uiState.value.hostShortNameFor(session.environmentId),
            live = current && live.phase == ConnectionPhase.CONNECTED,
            connecting = current && live.phase == ConnectionPhase.CONNECTING,
            running = if (current) live.activeTurnId != null else session.state == "in_progress",
            attention = wearAttention(session),
            snippet = snippet.text,
            more = !snippet.complete,
            approvalTool = if (current) AhpParser.findPendingApprovalTool(live.turns)?.second?.let { tc ->
                tc.displayName.ifBlank { tc.toolName }
            } else null,
            question = question,
            approvalDetail = if (current) AhpParser.findPendingApprovalTool(live.turns)?.second?.let {
                io.github.rinceyuan.pilot.wear.WearProtocol.toolDetail(it)
            } else null,
            approvalToolId = if (current) AhpParser.findPendingApprovalTool(live.turns)?.second?.id else null,
            questionId = input?.id,
            step = runningTurn?.let { io.github.rinceyuan.pilot.wear.WearProtocol.currentStep(it) },
            steps = runningTurn?.let { io.github.rinceyuan.pilot.wear.WearProtocol.recentSteps(it) }.orEmpty(),
            nextSid = next?.id,
            nextTitle = next?.displayTitle,
            runningSeconds = runningTurn?.startedAt?.let { io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(it) }
                ?.let { wearElapsedSeconds(System.currentTimeMillis() - it.toEpochMilli()) },
            phrases = choices ?: defaultPhrases,
            blockedReason = wearBlockedReason(sid) ?: if (!session.isLiveCapable) "会话不在线" else null
        )
    }

    /** The band's buttons when no question is waiting: 继续 and the quick phrases. */
    private fun wearDefaultPhrases(): List<String> =
        listOf("继续") + _uiState.value.quickPhrases.filter { it != "继续" && it != "暂停" }

    /**
     * A waiting question's answers as band buttons (wearSend maps them back); several questions or a choice without
     * options can only be answered on the phone (empty).
     */
    private fun wearChoices(input: ChatInputRequest): List<String> {
        val q = input.questions.singleOrNull()
        return when {
            q == null -> if (input.questions.isEmpty()) wearDefaultPhrases() else emptyList()
            q.kind == "boolean" -> listOf("是", "否")
            q.kind == "single-select" || q.kind == "multi-select" -> q.options.map { it.label }
            q.kind == "text" -> wearDefaultPhrases()
            else -> emptyList()
        }
    }

    /** Elapsed time in the steps the band shows (15 s, then whole minutes), so it does not defeat de-duplication. */
    private fun wearElapsedSeconds(ms: Long): Long {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return if (s < 60L) s / 15L * 15L else s / 60L * 60L
    }

    private suspend fun pushWearUpdate(force: Boolean = false, focus: String? = null) {
        val sid = bandViewingSid
        // A session the phone does not know (ended, deleted, or the list not loaded yet) is said so: answered with the
        // list instead, the band kept asking and then showed 手机未响应 although the phone had answered.
        val detail = sid?.let { wearDetail(it) } ?: sid?.let {
            io.github.rinceyuan.pilot.wear.WearProtocol.Detail(
                sid = it, title = "", host = null, live = false, connecting = false, running = false, attention = null,
                snippet = "", approvalTool = null, phrases = emptyList(),
                blockedReason = "手机上找不到这个会话（可能已结束），请右滑返回"
            )
        }
        val bytes = detail?.let { io.github.rinceyuan.pilot.wear.WearProtocol.detailMessage(it) }
        val payload = bytes ?: io.github.rinceyuan.pilot.wear.WearProtocol.listMessage(wearListItems(), focus)
        val key = payload.decodeToString()
        if (!force && key == lastWearPush) return
        lastWearPush = key
        if (force) {
            val what = detail?.let { "detail snippet=${it.snippet.length} current=${it.live || it.connecting}" } ?: "list"
            diagnosticsLog.record("Wear", "push $what ${payload.size} B")
        }
        wearBridge.send(payload)
    }

    /** Makes [session] the phone's live chat (resuming it after screen-off sleep) so band actions reach it. */
    private fun ensureWearSessionLive(session: SessionSummary) {
        val live = liveState.value
        val current = isWearSessionCurrent(session)
        if (current && !ahpSuspendedForScreenOff &&
            (live.phase == ConnectionPhase.CONNECTED || live.phase == ConnectionPhase.CONNECTING)
        ) return
        if (current) {
            ahpSuspendedForScreenOff = false
            autoReconnectAttempts = 0
            autoReconnectJob?.cancel()
            openSession(session, forceReconnect = true, fromAutoReconnect = true)
        } else {
            openSession(session)
        }
    }

    private fun handleWearMessage(msg: io.github.rinceyuan.pilot.wear.WearProtocol.Incoming) {
        val p = io.github.rinceyuan.pilot.wear.WearProtocol
        if (msg is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Ping) return
        if (msg is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Debug) {
            diagnosticsLog.record("WearRpk", msg.text)
            return
        }
        val hello = msg as? io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Hello
        val helloText = listOfNotNull(hello?.version, hello?.info).joinToString(" ").let { if (it.isEmpty()) "" else " $it" }
        diagnosticsLog.record("Wear", "band -> ${msg::class.simpleName}$helloText")
        fun reply(rid: String, ok: Boolean, text: String) = wearBridge.send(p.resultMessage(rid, ok, text))
        viewModelScope.launch {
            when (msg) {
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Ping,
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Debug -> Unit
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Bye -> {
                    wearBridge.markGone()
                    wearAlertSeen = null
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Hello -> {
                    lastWearHelloAtMs = System.currentTimeMillis()
                    wearAlertSeen = null
                    msg.version?.takeIf { it != tokenStore.wearBandAppVersion }?.let { v ->
                        tokenStore.wearBandAppVersion = v
                        _uiState.update { it.copy(bandAppVersion = v) }
                    }
                    bandViewingSid = null
                    // Kept until the band opens a session: a hello repeats until a list gets through.
                    val focus = bandAlertFocus?.takeIf { System.currentTimeMillis() - it.second < BAND_ALERT_FOCUS_MS }?.first
                        ?.takeIf { wearSession(it) != null }
                    if (focus != null) diagnosticsLog.record("Wear", "band opened after a notification: focus ${focus.take(8)}")
                    pushWearUpdate(force = true, focus = focus)
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Refresh -> {
                    bandViewingSid = null
                    pushWearUpdate(force = true)
                    // The reloaded sessions reach the band through the usual state-driven push.
                    refreshDashboard()
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.ListRequest -> {
                    bandViewingSid = null
                    pushWearUpdate(force = true)
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Open -> {
                    bandAlertFocus = null
                    bandViewingSid = msg.sid
                    val session = wearSession(msg.sid)
                    if (session != null && session.isLiveCapable && wearBlockedReason(msg.sid) == null) ensureWearSessionLive(session)
                    pushWearUpdate(force = true)
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Send -> {
                    val (ok, text) = wearSend(msg.sid, msg.text, msg.qid)
                    reply(msg.rid, ok, text)
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Approve -> {
                    val (ok, text) = wearApprove(msg.sid, msg.allow, msg.tid)
                    reply(msg.rid, ok, text)
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.Stop -> {
                    val session = wearSession(msg.sid)
                    val ok = session != null && wearBlockedReason(msg.sid) == null && isWearSessionCurrent(session) &&
                        liveState.value.phase == ConnectionPhase.CONNECTED && liveState.value.activeTurnId != null
                    if (ok) cancelActiveTurn()
                    reply(msg.rid, ok, if (ok) "已请求停止" else "没有正在运行的任务")
                }
                is io.github.rinceyuan.pilot.wear.WearProtocol.Incoming.ReplyPage -> {
                    val session = wearSession(msg.sid)
                    val text = session?.let { p.lastReplyText(wearTurns(it)) }.orEmpty()
                    val pages = p.replyPages(text)
                    wearBridge.send(p.pageMessage(msg.sid, msg.page.coerceAtMost((pages.size - 1).coerceAtLeast(0)), pages, msg.n))
                }
            }
        }
    }

    /**
     * [qid] (band 1.0.28+): the question the band showed, "" none. The band's view lags the phone by seconds (pushes are
     * throttled, Bluetooth adds more): a tap on 继续 then answered a question that had just come up, unseen.
     */
    private fun wearSend(sid: String, text: String, qid: String? = null): Pair<Boolean, String> {
        val session = wearSession(sid) ?: return false to "找不到会话"
        wearBlockedReason(sid)?.let { return false to it }
        if (!session.isLiveCapable) return false to "会话不在线"
        // A quick phrase longer than a band button went out clipped, ending in "…": send the whole phrase.
        val message = io.github.rinceyuan.pilot.wear.WearProtocol.phraseFor(wearDefaultPhrases(), text) ?: text
        val live = liveState.value
        if (isWearSessionCurrent(session) && live.phase == ConnectionPhase.CONNECTED && !ahpSuspendedForScreenOff) {
            val pending = wearPendingInput()
            if (qid != null && qid != pending?.id.orEmpty()) {
                return false to if (pending != null) "有新的问题，请先看一下" else "问题已在别处回答"
            }
            pending?.let { request ->
                // A question is waiting: answer it (a chat message would queue behind the blocked turn). The band's
                // buttons carry option labels clipped to MAX_PHRASE_CHARS: map them back to the full label.
                val label = io.github.rinceyuan.pilot.wear.WearProtocol.phraseFor(wearChoices(request), text) ?: text
                val answers = answerInputRequestFromText(request, label) ?: return false to "这个问题需要在手机上回答"
                return if (completeInputRequest(request.id, "accept", answers)) true to "已回答" else false to "发送失败"
            }
            // The composer's pending images belong to the phone's draft, not to this band reply.
            val attachments = _uiState.value.pendingImages
            if (attachments.isNotEmpty()) _uiState.update { it.copy(pendingImages = emptyList()) }
            val sent = sendReply(message, sendAsSteering = false)
            if (attachments.isNotEmpty()) _uiState.update { it.copy(pendingImages = attachments) }
            return if (sent) true to "已发送" else false to "发送失败"
        }
        // An answer to a question cannot wait for the connection: sent later it would be a chat message.
        if (!qid.isNullOrEmpty()) return false to "会话未连接，请稍候"
        if (_uiState.value.deferredSend != null) return false to "已有一条消息等待发送"
        ensureWearSessionLive(session)
        _uiState.update { it.copy(deferredSend = DeferredSend(session.id, session.ahpResourceUri, message, steer = false)) }
        diagnosticsLog.record("Wear", "band send deferred until connected session=${session.ahpResourceUri}")
        return true to "连接后自动发送"
    }

    /** [tid] (band 1.0.28+): the tool the band showed; another one now waiting is not approved unseen. */
    private fun wearApprove(sid: String, allow: Boolean, tid: String? = null): Pair<Boolean, String> {
        val session = wearSession(sid) ?: return false to "找不到会话"
        wearBlockedReason(sid)?.let { return false to it }
        val live = liveState.value
        if (!isWearSessionCurrent(session) || live.phase != ConnectionPhase.CONNECTED) return false to "会话未连接，请稍候"
        val (turnId, tool) = AhpParser.findPendingApprovalTool(live.turns) ?: return false to "没有待批准的操作"
        if (tid != null && tid != tool.id) return false to "待批准的操作已变化，请重看"
        if (tool.status != ToolCallStatus.PENDING_CONFIRMATION) return false to "请在手机上确认"
        return if (confirmToolCall(turnId, tool.id, allow)) true to (if (allow) "已批准" else "已拒绝") else false to "发送失败"
    }

    /**
     * Removes an offline host from the account's host list (CLI `/environments` > Outgoing connections cannot).
     * Its cloud-synced sessions stay as history; sessions known only from that host go with it. [onFinished] gets
     * whether the host left the offline list (removed, or found online again), i.e. its dialog no longer applies.
     */
    fun removeOfflineHost(envId: String, onFinished: (Boolean) -> Unit = {}) {
        val token = tokenStore.token
        val st = _uiState.value
        val host = st.environments.firstOrNull { it.id == envId }
        val refusal = when {
            token == null -> "未登录"
            st.isNetworkOffline -> "当前无网络"
            host?.status == "online" -> "这台宿主机已重新上线，不能移除"
            else -> null
        }
        if (refusal != null || token == null) {
            _uiState.update { it.copy(toastMessage = "移除失败：$refusal") }
            onFinished(host?.status == "online")
            return
        }
        val name = host?.shortHostName ?: envId
        viewModelScope.launch {
            try {
                // The list on screen may be minutes old: never remove a host that came back online meanwhile.
                val fresh = api.listEnvironments(token)
                if (fresh.any { it.id == envId && it.status == "online" }) {
                    _uiState.update { it.copy(environments = fresh, toastMessage = "$name 已重新上线，未移除") }
                    onFinished(true)
                    return@launch
                }
                api.deleteEnvironment(token, envId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnosticsLog.record(CONN_LOG_TAG, "host remove failed env=$envId: ${e.message}")
                _uiState.update { it.copy(toastMessage = "移除失败：${e.message}") }
                onFinished(false)
                return@launch
            }
            hostDiscoveryJobs.remove(envId)?.cancel()
            discoveredHostSessions.remove(envId)
            hostListFetchedAtMs.remove(envId)
            lastHostDiscoveryAtMs.remove(envId)
        hostDiscoveryBackoff.remove(envId)
            lastPrewarmAtByHost.remove(envId)
            synchronized(recentlyOpenedHostIds) { recentlyOpenedHostIds.remove(envId) }
            if (readOnlyAwaitingHostId == envId) readOnlyAwaitingHostId = null
            ahpClient.forgetHost(envId)
            _uiState.update { s ->
                s.copy(
                    environments = s.environments.filterNot { it.id == envId },
                    sessions = s.sessions.filterNot { it.environmentId == envId && it.taskId.isNullOrBlank() },
                    selectedHostFilterId = s.selectedHostFilterId?.takeIf { it != envId },
                    toastMessage = "已从账号移除 $name"
                )
            }
            val after = _uiState.value
            tokenStore.saveDashboardSnapshot(after.environments, after.sessions, after.pinnedTaskIds)
            diagnosticsLog.record(CONN_LOG_TAG, "host removed env=$envId name=$name")
            onFinished(true)
        }
    }

    fun deleteSession(session: SessionSummary) {
        val token = tokenStore.token ?: return
        val taskId = session.taskId ?: run {
            removeHostOnlySession(session)
            return
        }
        viewModelScope.launch {
            try {
                api.deleteTask(token, taskId)
                tokenStore.markSessionDeleted(session.id, taskId)
                dropSessionAttention(session.id)
                pinnedPrewarmer.cancelForSession(session.id)
                ahpClient.evictSessionSnapshot(session.ahpResourceUri)
                lastCloudSessions = lastCloudSessions.filterNot { it.id == session.id || it.taskId == taskId }
                discoveredHostSessions.replaceAll { _, list -> list.filterNot { it.id == session.id || it.taskId == taskId } }
                val updatedSessions = _uiState.value.sessions.filterNot { it.id == session.id || it.taskId == taskId }
                val updatedPins = _uiState.value.pinnedTaskIds - taskId
                val updatedLocalPins = tokenStore.removeLocalPinnedSession(session.id)
                tokenStore.saveDashboardSnapshot(_uiState.value.environments, updatedSessions, updatedPins)
                _uiState.update { st ->
                    st.copy(
                        sessions = updatedSessions,
                        pinnedTaskIds = updatedPins,
                        localPinnedSessionIds = updatedLocalPins,
                        toastMessage = "已永久删除会话"
                    )
                }
                val afterDelete = _uiState.value
                persistPinnedBaselineAndAttention(afterDelete.sessions, afterDelete.attentionSessions)
                syncPinnedBackgroundSchedule()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = "删除失败: ${e.message}") }
            }
        }
    }

    // --- Changeset Diff Viewer & Operations ---

    fun openChangeset(uriOverride: String? = null, labelOverride: String? = null) {
        changesetJob?.cancel()
        changesetJob = viewModelScope.launch {
            ahpClient.openChangeset(uriOverride, labelOverride)
        }
    }

    fun loadChangesetFileDiff(fileId: String) {
        viewModelScope.launch {
            ahpClient.loadChangesetFileDiff(fileId)
        }
    }

    fun invokeChangesetOperation(operationId: String, fileId: String? = null) {
        viewModelScope.launch {
            val ok = ahpClient.invokeChangesetOperation(operationId, selectionId = fileId, affirmativeConsent = true)
            if (ok) {
                _uiState.update { it.copy(toastMessage = "变更集操作已执行") }
            }
        }
    }

    fun closeChangeset() {
        changesetJob?.cancel()
        ahpClient.closeChangeset()
    }

    // --- Remote Projects, Directory Browser, File Preview & Completions ---

    fun loadRemoteProjects(targetEnvId: String? = null) {
        val token = tokenStore.token ?: return
        val hosts = _uiState.value.onlineHosts
        val host = targetEnvId?.let { id -> hosts.firstOrNull { it.id == id } } ?: hosts.firstOrNull() ?: return
        viewModelScope.launch {
            runCatching { ahpClient.fetchRemoteProjects(token, host) }
        }
    }

    private var workspaceGrantAnswer: CompletableDeferred<Boolean>? = null

    private suspend fun askWorkspaceGrant(uri: String, write: Boolean, purpose: String = "在此创建会话"): Boolean {
        workspaceGrantAnswer?.cancel()
        val answer = CompletableDeferred<Boolean>()
        workspaceGrantAnswer = answer
        _uiState.update {
            it.copy(
                workspaceGrantPrompt = io.github.rinceyuan.pilot.network.ResourceGrant(uri, read = true, write = write),
                workspaceGrantPurpose = purpose
            )
        }
        return try {
            answer.await()
        } finally {
            if (workspaceGrantAnswer === answer) workspaceGrantAnswer = null
            _uiState.update { it.copy(workspaceGrantPrompt = null) }
        }
    }

    fun answerWorkspaceGrant(allow: Boolean) {
        workspaceGrantAnswer?.complete(allow)
    }

    private fun resolveHost(targetEnvId: String?): EnvironmentInfo? {
        val hosts = _uiState.value.onlineHosts
        return targetEnvId?.let { id -> hosts.firstOrNull { it.id == id } } ?: hosts.firstOrNull()
    }

    private var branchJob: Job? = null

    fun loadCheckoutBranches(targetEnvId: String?, workingDirectory: String) {
        val token = tokenStore.token ?: return
        val host = resolveHost(targetEnvId) ?: return
        branchJob?.cancel()
        if (workingDirectory.isBlank()) {
            _uiState.update { it.copy(branchOptions = emptyList(), isLoadingBranches = false) }
            return
        }
        branchJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingBranches = true) }
            val items = runCatchingActive { ahpClient.fetchCheckoutBranches(token, host, workingDirectory) }
                .onFailure { android.util.Log.w("MainViewModel", "checkoutBranch completions failed: ${it.message}") }
                .getOrDefault(emptyList())
            _uiState.update { it.copy(branchOptions = items, isLoadingBranches = false) }
        }
    }

    private fun runProjectOperation(targetEnvId: String?, label: String, block: suspend (String, EnvironmentInfo) -> Unit) {
        val token = tokenStore.token ?: return
        val host = resolveHost(targetEnvId) ?: return
        if (_uiState.value.projectOperation != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(projectOperation = label) }
            val result = runCatchingActive { block(token, host) }
            runCatchingActive { ahpClient.fetchRemoteProjects(token, host) }
            _uiState.update {
                it.copy(
                    projectOperation = null,
                    toastMessage = result.fold(
                        onSuccess = { "$label：完成" },
                        onFailure = { e -> "$label 失败：${e.message ?: e.javaClass.simpleName}" }
                    )
                )
            }
        }
    }

    fun addRemoteProject(targetEnvId: String?, path: String) =
        runProjectOperation(targetEnvId, "添加项目") { token, host -> ahpClient.addRemoteProject(token, host, path.trim()) }

    fun cloneRemoteProject(targetEnvId: String?, url: String) =
        runProjectOperation(targetEnvId, "克隆仓库") { token, host -> ahpClient.cloneRemoteProject(token, host, url.trim()) }

    fun removeRemoteProject(targetEnvId: String?, projectId: String) =
        runProjectOperation(targetEnvId, "移除项目") { token, host -> ahpClient.removeRemoteProject(token, host, projectId) }

    fun browseRemoteDirectory(targetEnvId: String? = null, path: String) {
        val token = tokenStore.token ?: return
        val hosts = _uiState.value.onlineHosts
        val host = targetEnvId?.let { id -> hosts.firstOrNull { it.id == id } } ?: hosts.firstOrNull() ?: return
        if (path.isBlank()) return
        directoryJob?.cancel()
        directoryJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingDirectory = true, directoryError = null) }
            var errMsg: String? = null
            val entries = runCatchingActive { ahpClient.listRemoteDirectory(token, host, path) }
                .onFailure { err ->
                    android.util.Log.w("MainViewModel", "browseRemoteDirectory($path) failed: ${err.message}")
                    errMsg = err.message?.takeIf { it.isNotBlank() } ?: "无法读取该目录"
                }
                .getOrDefault(emptyList())
            _uiState.update {
                it.copy(
                    directoryEntries = entries,
                    directoryError = errMsg,
                    isLoadingDirectory = false
                )
            }
        }
    }

    fun clearDirectoryEntries() {
        directoryJob?.cancel()
        _uiState.update {
            it.copy(directoryEntries = emptyList(), directoryError = null, isLoadingDirectory = false)
        }
    }

    fun openRemoteFile(uriOrPath: String) {
        viewModelScope.launch {
            ahpClient.openRemoteFile(uriOrPath)
        }
    }

    fun dismissRemoteFile() {
        ahpClient.dismissRemoteFile()
    }

    fun updateCompletionsForInput(text: String) {
        val token = extractCompletionTriggerToken(text)
        if (token == null || liveState.value.phase != ConnectionPhase.CONNECTED) {
            completionJob?.cancel()
            if (_uiState.value.completions.isNotEmpty()) {
                _uiState.update { it.copy(completions = emptyList()) }
            }
            return
        }
        completionJob?.cancel()
        completionJob = viewModelScope.launch {
            delay(200L)
            val items = ahpClient.fetchCompletions(text = text, offset = text.length)
            completionsInput = text
            _uiState.update { it.copy(completions = items.take(12)) }
        }
    }

    /**
     * Completion ranges refer to the text they were computed for. While newer results are pending the user may
     * have typed more of the same token; then the token now ends at the end of the input. Otherwise the stale
     * item is ignored instead of splicing at old offsets.
     */
    fun applyCompletion(draftKey: String, item: ChatCompletionItem) {
        val current = _uiState.value.draftFor(draftKey)
        val basis = completionsInput
        val rangeEnd = when {
            basis == null || current == basis -> item.rangeEnd
            current.startsWith(basis) && current.substring(basis.length).none { it.isWhitespace() } -> current.length
            else -> {
                clearCompletions()
                return
            }
        }
        val next = applyCompletionInsert(
            input = current,
            insertText = item.insertText,
            rangeStart = item.rangeStart,
            rangeEnd = rangeEnd
        )
        updateDraft(draftKey, next)
        clearCompletions()
    }

    fun clearCompletions() {
        completionJob?.cancel()
        if (_uiState.value.completions.isNotEmpty()) {
            _uiState.update { it.copy(completions = emptyList()) }
        }
    }

    fun addQuickPhrase(phrase: String) {
        val trimmed = phrase.trim()
        if (trimmed.isEmpty()) return
        val next = (_uiState.value.quickPhrases + trimmed).distinct().take(20)
        tokenStore.saveQuickPhrases(next)
        _uiState.update { it.copy(quickPhrases = next) }
    }

    fun removeQuickPhrase(phrase: String) {
        val next = _uiState.value.quickPhrases.filterNot { it == phrase }
        tokenStore.saveQuickPhrases(next)
        _uiState.update { it.copy(quickPhrases = next) }
    }

    /** Moves [phrase] by [delta] places (-1 up, +1 down) in the quick-reply bar order. */
    fun moveQuickPhrase(phrase: String, delta: Int) {
        val current = _uiState.value.quickPhrases
        val from = current.indexOf(phrase)
        val to = from + delta
        if (from < 0 || to !in current.indices) return
        val next = current.toMutableList().apply { add(to, removeAt(from)) }
        tokenStore.saveQuickPhrases(next)
        _uiState.update { it.copy(quickPhrases = next) }
    }

    fun resetQuickPhrases() {
        val defaults = tokenStore.resetQuickPhrases()
        _uiState.update { it.copy(quickPhrases = defaults, toastMessage = "已恢复默认快捷指令") }
    }

    fun addSessionQuickPhrase(sessionKey: String, phrase: String) {
        val key = sessionKey.trim()
        val trimmed = phrase.replace('\r', ' ').replace('\n', ' ').trim()
        if (key.isEmpty() || trimmed.isEmpty()) return
        val existing = _uiState.value.sessionQuickPhrases[key].orEmpty()
        val next = (listOf(trimmed) + existing).distinct().take(10)
        val updated = tokenStore.saveSessionQuickPhrases(key, next)
        _uiState.update { it.copy(sessionQuickPhrases = updated, toastMessage = "已固定到当前会话快捷指令") }
    }

    /** Moves a session's pinned [phrase] by [delta] places (-1 up, +1 down). */
    fun moveSessionQuickPhrase(sessionKey: String, phrase: String, delta: Int) {
        val key = sessionKey.trim()
        val current = _uiState.value.sessionQuickPhrases[key].orEmpty()
        val from = current.indexOf(phrase)
        val to = from + delta
        if (key.isEmpty() || from < 0 || to !in current.indices) return
        val updated = tokenStore.saveSessionQuickPhrases(key, current.toMutableList().apply { add(to, removeAt(from)) })
        _uiState.update { it.copy(sessionQuickPhrases = updated) }
    }

    /** Stops suggesting [phrase] from session history (in every session). */
    fun hideLearnedPhrase(phrase: String) {
        val norm = phrase.trim().lowercase()
        if (norm.isEmpty()) return
        val next = _uiState.value.hiddenLearnedPhrases + norm
        tokenStore.hiddenLearnedPhrases = next
        _uiState.update { it.copy(hiddenLearnedPhrases = next) }
    }

    fun removeSessionQuickPhrase(sessionKey: String, phrase: String) {
        val key = sessionKey.trim()
        if (key.isEmpty()) return
        val existing = _uiState.value.sessionQuickPhrases[key].orEmpty()
        val next = existing.filterNot { it == phrase }
        val updated = tokenStore.saveSessionQuickPhrases(key, next)
        _uiState.update { it.copy(sessionQuickPhrases = updated) }
    }

    /**
     * Handles Android Notification RemoteInput direct reply from shade/lockscreen.
     * Completes a simple pending `ask_user` prompt if one matches, otherwise sends a chat reply.
     */
    private suspend fun handleNotificationDirectReply(replyText: String, requestId: String? = null) {
        val trimmed = replyText.trim()
        if (trimmed.isBlank()) return
        if (!awaitLiveForNotificationAction()) {
            notifyNotificationActionUndelivered("回复未送达", "实时连接未恢复，回复已放进输入框，请打开 Pilot 重发：$trimmed", trimmed)
            return
        }
        if (requestId != null) {
            // The alert was for this question; after a resume the snapshot may lag the connected phase.
            val stillPending = withTimeoutOrNull(5_000L) {
                liveState.first { s -> AhpParser.findPendingInputRequest(s.turns)?.id == requestId }
            } != null
            if (!stillPending) {
                notifyNotificationActionUndelivered(
                    "回复未送达",
                    "这个问题已在其他地方回答，回复没有发出（已放进输入框）：$trimmed",
                    trimmed
                )
                return
            }
        }
        val live = ahpClient.state.value
        val pendingInput = AhpParser.findPendingInputRequest(live.turns)
        if (pendingInput != null) {
            // Never fall back to a chat message here: it would be queued behind the blocked turn and sent
            // as a new prompt after the question is answered in the app.
            val answers = answerInputRequestFromText(pendingInput, trimmed)
            if (answers == null || !completeInputRequest(pendingInput.id, "accept", answers)) {
                notifyNotificationActionUndelivered(
                    "回复未送达",
                    if (answers == null) "无法用「$trimmed」回答这个问题，请打开 Pilot 选择" else "连接已断开，请打开 Pilot 重新回复：$trimmed"
                )
            }
            return
        }
        val attachments = _uiState.value.pendingImages
        if (attachments.isNotEmpty()) _uiState.update { it.copy(pendingImages = emptyList()) }
        val sent = sendReply(trimmed, sendAsSteering = _uiState.value.steerByDefault)
        if (attachments.isNotEmpty()) _uiState.update { it.copy(pendingImages = attachments) }
        if (!sent) notifyNotificationActionUndelivered("回复未送达", "回复已放进输入框，请打开 Pilot 重发：$trimmed", trimmed)
    }

    private suspend fun handleNotificationApproval(turnId: String, toolCallId: String, approved: Boolean) {
        if (!awaitLiveForNotificationAction()) {
            notifyNotificationActionUndelivered("审批未送达", "实时连接未恢复，请打开 Pilot 处理该审批")
            return
        }
        // The snapshot after a resume may lag the connected phase briefly; it also tells whether the call was
        // already answered elsewhere (CLI / another device).
        val stillPending = withTimeoutOrNull(5_000L) {
            liveState.first { s ->
                s.turns.any { t ->
                    t.id == turnId && t.parts.any { p ->
                        p is ChatPart.ToolCall && p.id == toolCallId && p.status == ToolCallStatus.PENDING_CONFIRMATION
                    }
                }
            }
        } != null
        if (!stillPending) {
            diagnosticsLog.record("Lifecycle", "notification approval skipped: tool $toolCallId no longer pending")
            return
        }
        if (!confirmToolCall(turnId, toolCallId, approved)) {
            notifyNotificationActionUndelivered("审批未送达", "连接已断开，请打开 Pilot 处理该审批")
        }
    }

    /**
     * Notification actions fire without unlocking, so they can arrive while the stream is paused for screen-off
     * or still reconnecting; resume and wait for the live connection instead of dropping the action.
     */
    private suspend fun awaitLiveForNotificationAction(): Boolean {
        if (!ahpSuspendedForScreenOff && liveState.value.phase == ConnectionPhase.CONNECTED) return true
        val st = _uiState.value
        val session = st.activeSessionSummary ?: return false
        if (st.screen != AppScreen.CHAT || !session.isLiveCapable) return false
        if (ahpSuspendedForScreenOff || attachJob?.isActive != true) {
            diagnosticsLog.record("Lifecycle", "notification action -> resume session (suspended=$ahpSuspendedForScreenOff)")
            ahpSuspendedForScreenOff = false
            autoReconnectAttempts = 0
            autoReconnectJob?.cancel()
            openSession(session, forceReconnect = true, fromAutoReconnect = true)
        }
        return withTimeoutOrNull(30_000L) {
            liveState.first { it.phase == ConnectionPhase.CONNECTED }
        } != null
    }

    /** A lock-screen action may have woken the paused stream; let the normal screen-off grace/sleep run again. */
    private fun resleepAfterNotificationAction() {
        if (!ahpSuspendedForScreenOff && !checkScreenInteractive()) {
            isScreenInteractive = false
            onScreenTurnedOff()
        }
    }

    private fun notifyNotificationActionUndelivered(title: String, body: String, replyText: String? = null) {
        if (!replyText.isNullOrBlank()) {
            // The reply only existed in the notification; keep it as the session's draft for a resend.
            val key = _uiState.value.activeSessionSummary?.id
                ?: liveState.value.sessionUri?.removePrefix("ahp-session:/")
            if (!key.isNullOrBlank()) {
                _uiState.update { st ->
                    if (st.draftFor(key).isBlank()) st.copy(draftMessages = st.draftMessages + (key to replyText)) else st
                }
            }
        }
        CopilotIslandService.notifyActionUndelivered(getApplication(), title, body)
    }

    /**
     * Triggers `extensions/repairSandbox` on the currently attached host session.
     */
    fun repairSandbox() {
        viewModelScope.launch {
            _uiState.update { it.copy(toastMessage = "正在向宿主机发起沙箱修复…") }
            val result = ahpClient.repairSandbox()
            val message = result.getOrElse { err ->
                "沙箱修复失败: ${err.message ?: "未知错误"}"
            }
            _uiState.update { it.copy(toastMessage = message) }
        }
    }

    /**
     * Force-disposes a stuck host terminal via `extensions/forceDisposeTerminal`.
     */
    fun forceDisposeTerminal(item: BackgroundWorkItem) {
        viewModelScope.launch {
            val result = ahpClient.forceDisposeTerminal(item)
            val message = result.getOrElse { err ->
                "强杀终端失败: ${err.message ?: "未知错误"}"
            }
            _uiState.update { it.copy(toastMessage = message) }
            ahpClient.fetchBackgroundAndAutopilotStatus()
        }
    }

    private fun checkBatteryOptimizationIgnored(): Boolean {
        val pm = getApplication<Application>().getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(getApplication<Application>().packageName) }
            .getOrDefault(true)
    }

    fun refreshBatteryOptimizationStatus() {
        val ignored = checkBatteryOptimizationIgnored()
        if (_uiState.value.isBatteryOptimizationIgnored != ignored) {
            _uiState.update { it.copy(isBatteryOptimizationIgnored = ignored) }
        }
    }

    fun dismissBatteryPrompt() {
        tokenStore.dismissBatteryPrompt()
        _uiState.update { it.copy(batteryPromptDismissed = true) }
    }

    private fun checkScreenInteractive(): Boolean {
        val pm = powerManager ?: return true
        return runCatching { pm.isInteractive }.getOrDefault(true)
    }

    private fun onScreenTurnedOff() {
        // onAppBackgrounded and ACTION_SCREEN_OFF usually arrive together; handle the pair once.
        if (!isScreenInteractive && (ahpSuspendedForScreenOff || screenOffSuspendJob?.isActive == true)) return
        Log.i(CONN_LOG_TAG, "screen off")
        diagnosticsLog.record("Lifecycle", "screen off phase=${liveState.value.phase}")
        persistReconnectState()
        isScreenInteractive = false
        screenOffSuspendJob?.cancel()
        screenOffSuspendJob = viewModelScope.launch {
            // Grace window: a short lock keeps the WebSockets (see SCREEN_OFF_SUSPEND_DELAY_MS)
            delay(SCREEN_OFF_SUSPEND_DELAY_MS)
            if (checkScreenInteractive()) {
                isScreenInteractive = true
                return@launch
            }
            enterScreenOffSleep()
        }
    }

    private fun onScreenTurnedOn() {
        val msg = "screen on (ahpSuspended=$ahpSuspendedForScreenOff)"
        Log.i(CONN_LOG_TAG, msg)
        diagnosticsLog.record("Lifecycle", msg)
        isScreenInteractive = true
        screenOffSuspendJob?.cancel()
        // Without a secure lock screen ACTION_USER_PRESENT may never fire; resume immediately in that case.
        val keyguard = getApplication<Application>().getSystemService(android.app.KeyguardManager::class.java)
        if (ahpSuspendedForScreenOff && keyguard != null && !keyguard.isKeyguardLocked) {
            onUserUnlockedDevice()
        }
    }

    private fun onUserUnlockedDevice() {
        val msg = "user unlocked (ahpSuspended=$ahpSuspendedForScreenOff)"
        Log.i(CONN_LOG_TAG, msg)
        diagnosticsLog.record("Lifecycle", msg)
        isScreenInteractive = true
        screenOffSuspendJob?.cancel()
        val token = tokenStore.token
        if (token.isNullOrBlank()) return
        if (!taskFeedClient.isConnected.value) {
            taskFeedClient.start(viewModelScope, token)
            taskFeedClient.reconnectNow()
        }
        if (!ahpSuspendedForScreenOff) return
        ahpSuspendedForScreenOff = false
        // App may still be in background: resume the live session so island / lock-screen approvals work again.
        // The foreground service was kept alive while paused, so this does not hit background FGS-start limits.
        val st = _uiState.value
        val session = st.activeSessionSummary
        if (st.screen == AppScreen.CHAT && session != null && session.isLiveCapable &&
            liveState.value.phase != ConnectionPhase.READ_ONLY_HISTORY
        ) {
            autoReconnectAttempts = 0
            autoReconnectJob?.cancel()
            // Its host's socket was parked at sleep: reuse it (a forced reconnect skips parked sockets).
            val parked = session.environmentId?.let { ahpClient.hasParkedConnection(it) } == true
            openSession(session, forceReconnect = !parked, fromAutoReconnect = true)
        }
        // On the session list nothing is visible while backgrounded and TaskFeed already delivers
        // completion/attention updates; onAppResumed refreshes once the user actually opens the app.
    }

    /**
     * Screen-off power saving: pauses only the high-frequency AHP session stream. TaskFeed stays online
     * (low-volume status changes) so completion / attention notifications still arrive, and the foreground
     * service stays alive in a "paused" state so the process is not frozen and can resume on unlock.
     */
    /** [force]: sleep even if a send may still be queued (that wait already ran out). */
    private fun enterScreenOffSleep(force: Boolean = false) {
        if (ahpSuspendedForScreenOff) return
        // Cancelling a create would strand the chat screen with no session to resume (and may orphan the new
        // host session); sleep once it finishes instead.
        if (creatingRemoteSession && attachJob?.isActive == true) {
            diagnosticsLog.record("Lifecycle", "screen-off sleep deferred: creating session")
            return
        }
        // Closing the sockets makes the host drop a message still queued for us ("The queued message's sponsor
        // is no longer available"): sleep once it started, for at most LINGER_MAX_MS.
        if (!force && ahpClient.holdsQueuedSend()) {
            diagnosticsLog.record("Lifecycle", "screen-off sleep deferred: a send may still be queued on the host")
            screenOffSuspendJob?.cancel()
            screenOffSuspendJob = viewModelScope.launch {
                val until = System.currentTimeMillis() + io.github.rinceyuan.pilot.network.AhpSessionClient.LINGER_MAX_MS
                while (ahpClient.holdsQueuedSend() && System.currentTimeMillis() < until) delay(15_000L)
                if (checkScreenInteractive()) return@launch
                // Not a second deferral: the queue had its time.
                if (ahpClient.holdsQueuedSend()) diagnosticsLog.record("Lifecycle", "screen-off sleep: queued send still waiting")
                enterScreenOffSleep(force = true)
            }
            return
        }
        ahpSuspendedForScreenOff = true
        pinnedPrewarmer.cancelAll()
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        feedDebounceJob?.cancel()
        networkChangeJob?.cancel()
        attachJob?.cancel()
        refreshJob?.cancel()
        autoReconnectAttempts = 0
        ahpClient.suspendForScreenOff()
        val st = _uiState.value
        val session = st.activeSessionSummary
        if (st.screen == AppScreen.CHAT && session != null && session.isLiveCapable) {
            val live = liveState.value
            CopilotIslandService.update(
                getApplication(),
                IslandStatusSnapshot(
                    sessionTitle = live.sessionTitle.ifBlank { session.displayTitle },
                    phase = live.phase,
                    isGenerating = false,
                    hasTurns = live.turns.isNotEmpty(),
                    activeToolName = null,
                    usagePercent = null,
                    isReconnecting = false,
                    isPausedForScreenOff = true
                )
            )
        }
        startHostKeepAlive()
        android.util.Log.i("MainViewModel", "Entered screen-off sleep mode (AHP stream paused, TaskFeed kept)")
    }

    /**
     * While asleep, renews the recently used hosts' memory of this client before they forget it (~20 min), so the
     * first opens after unlocking resume (~1 s) instead of a full handshake (5-7 s). Best effort: it runs when the
     * process is awake (TaskFeed traffic, alerts), for at most [HOST_KEEPALIVE_MAX_SLEEP_MS] of one sleep.
     */
    private fun startHostKeepAlive() {
        if (!tokenStore.screenOffHostKeepAlive) return
        hostKeepAliveJob?.cancel()
        val sleptAt = System.currentTimeMillis()
        hostKeepAliveJob = viewModelScope.launch {
            while (ahpSuspendedForScreenOff && System.currentTimeMillis() - sleptAt < HOST_KEEPALIVE_MAX_SLEEP_MS) {
                delay(HOST_KEEPALIVE_CHECK_MS)
                if (!ahpSuspendedForScreenOff || !tokenStore.screenOffHostKeepAlive) break
                val st = _uiState.value
                if (st.isNetworkOffline) continue
                val token = tokenStore.token?.takeIf { it.isNotBlank() } ?: break
                val recent = synchronized(recentlyOpenedHostIds) { recentlyOpenedHostIds.toList() }
                // A process started anew (background kill, update) knows no recent host, but its saved tickets do
                // (device: the host used most needed the full handshake after an overnight-style restart).
                val ticketed = ahpClient.reconnectTickets.entries.sortedByDescending { it.value.atMs }.map { it.key }
                val hosts = (recent + ahpClient.preferredParkHostIds + ticketed).distinct()
                    .mapNotNull { id -> st.environments.firstOrNull { it.id == id && it.status == "online" && it.findAuthHpkeKey() != null } }
                    .take(HOST_KEEPALIVE_MAX_HOSTS)
                for (env in hosts) {
                    if (!ahpSuspendedForScreenOff) break
                    val idleMs = ahpClient.hostClientSilentMs(env.id) ?: continue
                    // A host that learned to forget sooner (as soon as 8 min) is renewed sooner too.
                    val renewAfterMs = minOf(HOST_KEEPALIVE_AFTER_IDLE_MS, ahpClient.resumeIdleLimitMs(env.id) * 3 / 5)
                    if (idleMs < renewAfterMs) continue
                    // A failure (no cached seq, network) retried every minute logged and dialed every minute.
                    val startedAt = System.currentTimeMillis()
                    if (startedAt - (hostKeepAliveFailedAtMs[env.id] ?: 0L) < HOST_KEEPALIVE_RETRY_MS) continue
                    val ok = ahpClient.refreshHostClient(token, env) { ahpSuspendedForScreenOff }
                    if (ok) hostKeepAliveFailedAtMs.remove(env.id) else hostKeepAliveFailedAtMs[env.id] = System.currentTimeMillis()
                    diagnosticsLog.record(
                        "AhpPerf",
                        "screen-off keep-alive env=${env.id} idle=${idleMs / 60_000}min ok=$ok ms=${System.currentTimeMillis() - startedAt}"
                    )
                }
            }
        }
    }

    private fun handleNetworkTransition() {
        networkChangeJob?.cancel()
        networkChangeJob = viewModelScope.launch {
            delay(350L)
            if (_uiState.value.isNetworkOffline) return@launch
            // Evict idle keep-alive sockets on IO dispatcher (Conscrypt TLS close_notify does network I/O)
            // so subsequent REST / WebSocket reconnects never stall on zombie pooled connections.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { restHttp.connectionPool.evictAll() }
                runCatching { wsHttp.connectionPool.evictAll() }
            }
            val token = tokenStore.token
            if (token.isNullOrBlank()) return@launch
            taskFeedClient.start(viewModelScope, token)
            taskFeedClient.reconnectNow()
            if (ahpSuspendedForScreenOff) return@launch
            val st = _uiState.value
            when (st.screen) {
                AppScreen.CHAT -> {
                    val session = st.activeSessionSummary ?: return@launch
                    if (session.isLiveCapable && liveState.value.phase != ConnectionPhase.READ_ONLY_HISTORY) {
                        // The default network changing does not take the socket's own network down (device: a weak
                        // Wi-Fi handed over to a mobile network for ~30 s, again and again, and each forced reconnect
                        // moved the chat onto that short-lived network). Keep a socket that still gets through.
                        val live = liveState.value
                        if (live.phase == ConnectionPhase.CONNECTED && !live.isOversizedWithoutHistory) {
                            val probeStartedAt = System.currentTimeMillis()
                            if (ahpClient.currentSocketStillCarriesTraffic()) {
                                diagnosticsLog.record(
                                    CONN_LOG_TAG,
                                    "network switch: live socket kept (relay ack ${System.currentTimeMillis() - probeStartedAt}ms)"
                                )
                                return@launch
                            }
                            diagnosticsLog.record(CONN_LOG_TAG, "network switch: live socket not answering; reconnecting")
                        }
                        // The probe took up to 3 s: the user may have left this chat or opened another meanwhile.
                        _uiState.value.let { now ->
                            if (now.screen != AppScreen.CHAT || now.activeSessionSummary?.id != session.id) return@launch
                        }
                        autoReconnectAttempts = 0
                        autoReconnectJob?.cancel()
                        // A new network may be fast enough for the full transcript that timed out before
                        openSession(
                            session,
                            forceReconnect = true,
                            fromAutoReconnect = true,
                            reloadFullHistory = liveState.value.isOversizedWithoutHistory
                        )
                    }
                }
                AppScreen.SESSIONS -> {
                    refreshDashboard(forceHostDiscovery = false)
                }
                AppScreen.LOGIN, AppScreen.IMAGE_STUDIO -> Unit
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        PinnedSessionRefreshWorker.isForegroundAppActive = false
        PinnedSessionRefreshWorker.isTaskFeedLive = false
        pinnedPrewarmer.cancelAll()
        if (screenReceiverRegistered) {
            runCatching { getApplication<Application>().unregisterReceiver(screenStateReceiver) }
            screenReceiverRegistered = false
        }
        if (networkCallbackRegistered) {
            runCatching { connectivityManager?.unregisterNetworkCallback(defaultNetworkCallback) }
            networkCallbackRegistered = false
        }
        runCatching { getApplication<Application>().unregisterComponentCallbacks(memoryCallbacks) }
        screenOffSuspendJob?.cancel()
        networkChangeJob?.cancel()
        CopilotIslandService.approvalActionHandler = null
        CopilotIslandService.directReplyHandler = null
        CopilotIslandService.bandAlertSink = null
        wearBridge.stop()
        autoReconnectJob?.cancel()
        probeJob?.cancel()
        feedDebounceJob?.cancel()
        draftSyncJob?.cancel()
        completionJob?.cancel()
        directoryJob?.cancel()
        CopilotIslandService.stop(getApplication())
        taskFeedClient.stop()
        // The disk snapshots exist to survive exactly this (activity finished / ViewModel recreated).
        ahpClient.disconnect(clearDiskCache = false)
    }

    private var lastRejectionResyncAtMs = 0L
    /** Host whose return should turn the read-only chat on screen back into a live one (it was only offline). */
    @Volatile private var readOnlyAwaitingHostId: String? = null

    private fun leaveReadOnlyIfHostBack() {
        val hostId = readOnlyAwaitingHostId ?: return
        // Asleep: reconnecting now would wake the stream with the screen off; the refresh after unlocking checks again.
        if (ahpSuspendedForScreenOff) return
        val st = _uiState.value
        val session = st.activeSessionSummary ?: return
        if (st.screen != AppScreen.CHAT || session.environmentId != hostId ||
            liveState.value.phase != ConnectionPhase.READ_ONLY_HISTORY
        ) return
        if (st.environments.none { it.id == hostId && it.status == "online" }) return
        readOnlyAwaitingHostId = null
        Log.i(CONN_LOG_TAG, "host $hostId is back: leaving read-only history for ${session.id}")
        openSession(session, forceReconnect = true)
    }

    private class PendingNewSessionModel(val sessionUri: String, val modelId: String?, val effort: String?, val tier: String?)
    @Volatile private var pendingNewSessionModel: PendingNewSessionModel? = null
    /** Input text the current `completions` were computed for. */
    private var completionsInput: String? = null
    private var changesetJob: Job? = null
    private class FeedSessionPatch(val state: String?, val updatedAt: String?, val atMs: Long)
    private val feedSessionPatches = java.util.concurrent.ConcurrentHashMap<String, FeedSessionPatch>()
    @Volatile private var lastActiveTasksSummary: ActiveTasksSummary? = null
    @Volatile private var lastActiveTasksAtMs = 0L
    /** taskId -> desired pinned state for pin/unpin calls still in flight. */
    private class PinChange(val pinned: Boolean) {
        /** 0 while the pin/unpin call is in flight. */
        @Volatile var confirmedAtMs: Long = 0L
    }
    private val pendingPinChanges = java.util.concurrent.ConcurrentHashMap<String, PinChange>()
    @Volatile private var restoredLocalTaskPins = false
    @Volatile private var creatingRemoteSession = false

    companion object {
        private const val AUTO_RECONNECT_MAX_ATTEMPTS = 8
        /** Label of the reference an edit's result is put in as (the next edit replaces it). */
        private const val STUDIO_RESULT_LABEL = "当前版本"
        // Sockets (live chat and parked hosts) survive a short lock: unlocking within it switches at once instead of
        // redoing every handshake (3.5-5 s each). 15 s was shorter than a glance at a notification.
        private const val SCREEN_OFF_SUSPEND_DELAY_MS = 120_000L
        private val ATTACH_START_REGEX = Regex("""attach start session=(\S+) .*cachedTurns=(\d+)""")
        private const val ENV_KEYS_FRESH_MS = 5 * 60_000L
        private const val REOPEN_GRACE_MS = 60_000L
        /** Within this long after leaving a chat a prewarm of another host would park it; reopens happen sooner. */
        private const val PREWARM_AFTER_BACK_MS = 10_000L
        /** Band updates go over Bluetooth through Mi Fitness (about 1-3 s each); more often only queues them. */
        private const val WEAR_PUSH_INTERVAL_MS = 1_500L
        /** Band alerts arriving within this long of the first are sent as one. */
        private const val BAND_ALERT_BATCH_MS = 1_500L
        private const val WEAR_LAST_LINE_REREAD_MS = 60_000L
        private const val ALERT_DETAIL_DEDUP_MS = 30_000L
        private const val ALERT_DETAIL_SETTLE_MS = 3_000L
        private const val ALERT_DETAIL_WAKE_MS = 45_000L
        /** Cards that get a last-sentence line (the list is newest first). */
        private const val SESSION_LAST_LINES_MAX = 40
        /** The band app pings every 2 minutes while it is open. */
        private const val WEAR_APP_OPEN_MS = 150_000L
        /** After launching the band app: push the list every interval, at most this often, until it says hello. */
        private const val WEAR_LAUNCH_PUSH_INTERVAL_MS = 3_000L
        private const val WEAR_LAUNCH_PUSH_TRIES = 20
        private const val MAX_RECENT_PREWARM_HOSTS = 2
        private const val HOST_DISCOVERY_COOLDOWN_MS = 180_000L
        private const val HOST_DISCOVERY_MAX_COOLDOWN_MS = 15 * 60_000L
        private const val HOST_DISCOVERY_STAGGER_MS = 700L
        private const val MODEL_CATALOG_RETRY_DELAY_MS = 2_000L
        /** A stop the host neither confirms nor refuses within this long means the turn was not running there. */
        private const val UNANSWERED_CANCEL_MS = 6_000L
        private const val BACKGROUND_WAIT_SETTLE_MS = 15_000L
        /** Opening Pilot on the band this soon after its notification opens that notification's session. */
        private const val BAND_ALERT_FOCUS_MS = 10 * 60_000L
        private const val BAND_DONE_REPEAT_MS = 2 * 60_000L
        /** How long a band notification waits for its text (filled ~6 s after the alert: 3 s settle + a catch-up). */
        private const val BAND_ALERT_TEXT_WAIT_MS = 12_000L
        private val PENDING_IMAGE_LABEL = Regex(""" \[图片×\d+]$""")
        /** Screen-off keep-alive: checked every minute, a host renewed after 12 min idle (it forgets at ~20). */
        private const val HOST_KEEPALIVE_CHECK_MS = 60_000L
        private const val HOST_KEEPALIVE_AFTER_IDLE_MS = 12 * 60_000L
        private const val HOST_KEEPALIVE_MAX_HOSTS = 3
        private const val HOST_KEEPALIVE_MAX_SLEEP_MS = 4 * 60 * 60_000L
        private const val HOST_KEEPALIVE_RETRY_MS = 5 * 60_000L
        /** A reply held for a chat left while connecting is sent if it connects within this; else it goes back. */
        private const val HELD_REPLY_AFTER_LEAVING_MS = 90_000L
        /** A band alert whose text is still being fetched (queued behind other alerts') waits for it this long. */
        private const val BAND_ALERT_TEXT_MAX_WAIT_MS = 30_000L
        private const val PENDING_HANDED_OFF_TOAST = "这条消息已交给 Copilot，撤不回了；它会在这一轮结束后作为新一轮执行"
        /** A connecting attach whose progress has not changed this long is treated as hung (host `initialize` can take ~45 s). */
        private const val ATTACH_STALL_MS = 75_000L
        /** Time for the host to process the cancel of a turn it failed to end before the message is resent. */
        private const val FINISHED_TURN_RESEND_DELAY_MS = 1_500L
        private const val STABLE_CONNECTION_MS = 30_000L
        private const val PREWARM_DISCOVERY_WAIT_MS = 12_000L
        // A local-only session never gets a cloud record (one created later reaches the list via listSessions).
        private const val CLOUD_HYDRATE_MISS_BACKOFF_MS = 6 * 60 * 60_000L
        private const val CLOUD_HYDRATE_IDLE_MISS_BACKOFF_MS = 7 * 24 * 60 * 60_000L
        private const val CHAT_FEED_REFRESH_MIN_INTERVAL_MS = 60_000L
        private const val LIST_FEED_REFRESH_MIN_INTERVAL_MS = 10_000L
    }
}

private const val CONN_LOG_TAG = "PilotConn"

private data class ConnectionDiagSnapshot(
    val phase: ConnectionPhase,
    val errorMessage: String?,
    val sessionUri: String?,
    val activeStep: String?,
    val historyNotSynced: Boolean,
    val turnCount: Int
)

private data class DashboardFetchResult(
    val envs: List<EnvironmentInfo>,
    val sessions: List<SessionSummary>,
    val pins: Set<String>,
    val activeTasks: ActiveTasksSummary?
)

@Suppress("DEPRECATION")
internal fun shouldDropSnapshotCacheOnTrim(level: Int): Boolean =
    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
        level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
        level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL

internal fun isSessionLocallyRemoved(session: SessionSummary, removedKeys: Set<String>): Boolean {
    if (removedKeys.isEmpty()) return false
    val taskId = session.taskId?.takeIf { it.isNotBlank() }
    return session.id in removedKeys || (taskId != null && taskId in removedKeys)
}

/**
 * Entries of the archived-sessions browser: archived cloud tasks (with the ids of their cloud sessions), plus host
 * sessions archived on the host or hidden here by a tombstone. A host session of an archived task joins its entry.
 */
internal fun buildArchivedSessionItems(
    archivedTasks: List<ArchivedTaskInfo>,
    cloudSessions: List<SessionSummary>,
    hostSessions: List<Pair<EnvironmentInfo, List<SessionSummary>>>,
    removedKeys: Set<String>,
    hostNameFor: (String?) -> String?
): List<ArchivedSessionItem> {
    val items = LinkedHashMap<String, ArchivedSessionItem>()
    for (task in archivedTasks) {
        val sessions = cloudSessions.filter { it.taskId == task.id }
        val envId = task.environmentId ?: sessions.firstNotNullOfOrNull { it.environmentId }
        val title = task.title.takeUnless { it == "任务 ${task.id.take(8)}" }
            ?: sessions.firstOrNull { !isPlaceholderSessionTitle(it.name) }?.name?.trim()
            ?: task.title
        items["task:${task.id}"] = ArchivedSessionItem(
            key = "task:${task.id}",
            title = title,
            source = hostNameFor(envId)?.let { "$it · 云端任务" } ?: "云端任务",
            updatedAt = task.updatedAt,
            archivedAt = task.archivedAt,
            taskId = task.id,
            sessionIds = sessions.mapTo(LinkedHashSet()) { it.id },
            cloudArchived = true
        )
    }
    val seenHostSessionIds = HashSet<String>()
    for ((host, sessions) in hostSessions) {
        for (s in sessions) {
            val archivedOnHost = s.state == "archived"
            if (!archivedOnHost && !isSessionLocallyRemoved(s, removedKeys)) continue
            if (!seenHostSessionIds.add(s.id)) continue
            val owner = items.values.firstOrNull { item ->
                item.cloudArchived && (s.id in item.sessionIds || (s.taskId != null && s.taskId == item.taskId))
            }
            if (owner != null) {
                items[owner.key] = owner.copy(
                    source = "${host.shortHostName} · 云端任务",
                    sessionIds = owner.sessionIds + s.id,
                    hostEnvId = host.id,
                    hostSession = s,
                    archivedOnHost = archivedOnHost
                )
            } else {
                val key = "host:${host.id}:${s.id}"
                items[key] = ArchivedSessionItem(
                    key = key,
                    title = s.displayTitle,
                    source = if (archivedOnHost) host.shortHostName else "${host.shortHostName} · 仅本机隐藏",
                    updatedAt = s.lastUpdatedAt ?: s.createdAt,
                    taskId = s.taskId?.takeIf { it.isNotBlank() },
                    sessionIds = setOf(s.id),
                    hostEnvId = host.id,
                    hostSession = s,
                    archivedOnHost = archivedOnHost
                )
            }
        }
    }
    // What is still live on a host comes first (running, then online): that is what one looks for to bring back.
    return items.values.sortedWith(
        compareByDescending<ArchivedSessionItem> { it.running }
            .thenByDescending { it.live }
            .thenByDescending { item ->
                (parseIsoInstantOrNull(item.archivedAt) ?: parseIsoInstantOrNull(item.updatedAt))?.toEpochMilli()
                    ?: Long.MIN_VALUE
            }
    )
}

/** Newest activity first (last update, else creation; unknown last). Stable, so ties keep their order. */
internal fun sortByRecentActivity(sessions: List<SessionSummary>): List<SessionSummary> =
    sessions.sortedByDescending { s ->
        (parseIsoInstantOrNull(s.lastUpdatedAt) ?: parseIsoInstantOrNull(s.createdAt))?.toEpochMilli() ?: Long.MIN_VALUE
    }

internal fun filterRemovedOrArchivedSessions(
    sessions: List<SessionSummary>,
    activeTasks: ActiveTasksSummary?,
    localDeletedKeys: Set<String>,
    onlineHostIds: Set<String>,
    keepUpdatedAfter: java.time.Instant? = null
): List<SessionSummary> {
    val oldestActive = parseIsoInstantOrNull(activeTasks?.oldestUpdatedAt)
    return sessions.filter { s ->
        if (isSessionLocallyRemoved(s, localDeletedKeys)) return@filter false
        if (keepUpdatedAfter != null) {
            val updated = parseIsoInstantOrNull(s.lastUpdatedAt)
            if (updated == null || updated.isAfter(keepUpdatedAfter)) return@filter true
        }
        val isOnlineActive = s.isLiveCapable &&
            s.environmentId in onlineHostIds &&
            (s.state == "in_progress" || s.state == "idle")
        if (isOnlineActive) return@filter true

        val taskId = s.taskId?.takeIf { it.isNotBlank() }
        if (activeTasks != null && taskId != null && taskId !in activeTasks.activeTaskIds) {
            if (activeTasks.isExhaustive) return@filter false
            // Non-exhaustive window: only drop when the session clearly falls inside the fetched window.
            // Missing / unparsable timestamps are kept rather than hidden by mistake.
            val updated = parseIsoInstantOrNull(s.lastUpdatedAt)
            if (oldestActive != null && updated != null && !updated.isBefore(oldestActive)) {
                return@filter false
            }
        }
        true
    }
}

internal fun extractCompletionTriggerToken(input: String): String? {
    if (input.isBlank()) return null
    val lastWhitespace = input.indexOfLast { it.isWhitespace() }
    val token = input.substring(lastWhitespace + 1)
    if (token.startsWith("@") && token.length >= 1) return token
    if (lastWhitespace < 0 && token.startsWith("/") && token.length >= 1) return token
    return null
}

internal fun applyCompletionInsert(
    input: String,
    insertText: String,
    rangeStart: Int? = null,
    rangeEnd: Int? = null
): String {
    val suffix = if (insertText.endsWith(" ") || insertText.endsWith("/")) "" else " "
    if (rangeStart != null && rangeEnd != null && rangeStart in 0..input.length && rangeEnd in rangeStart..input.length) {
        val before = input.substring(0, rangeStart)
        val after = input.substring(rangeEnd)
        val trailingSpace = if (after.startsWith(" ")) "" else suffix
        return "$before$insertText$trailingSpace$after"
    }
    val lastWhitespace = input.indexOfLast { it.isWhitespace() }
    val prefix = if (lastWhitespace < 0) "" else input.substring(0, lastWhitespace + 1)
    return "$prefix$insertText$suffix"
}

/**
 * State of a session listed by both the cloud and its host. The cloud wins for its own task states and for updates
 * newer than our last read of the host list; a later host reading wins (the cloud reports idle when the agent's
 * reply ends while the CLI may keep the turn open for attached background work). The cloud's waiting-for-the-user state
 * gives way only to a later idle host reading (answered or cancelled on the PC).
 */
internal fun mergeHostSessionState(cloudState: String, cloudUpdatedAt: String?, hostState: String, hostSeenAtMs: Long?): String {
    val cloudWaits = io.github.rinceyuan.pilot.data.isWaitingForUserState(cloudState)
    if (cloudState != "in_progress" && cloudState != "idle" && !cloudWaits) return hostState
    val cloudAtMs = io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(cloudUpdatedAt)?.toEpochMilli()
    val hostIsNewer = hostSeenAtMs != null && (cloudAtMs == null || hostSeenAtMs > cloudAtMs)
    // The host lists a session waiting for input as running (InProgress | InputNeeded), and an older host reading
    // often as idle: either replaced the cloud's waiting state, which dropped the 待处理 badge and withdrew its alert.
    if (cloudWaits && (!hostIsNewer || hostState != "idle")) return cloudState
    return if (hostIsNewer) hostState else cloudState
}

/**
 * 未读 badges a host list's read bits clear (seen on the PC or another client). A probe takes seconds: its read bit is
 * from before a completion that came in meanwhile (the previous turn's), so only older badges are cleared.
 */
internal fun attentionReadOnHost(
    attention: Map<String, SessionAttention>,
    changedAtMs: Map<String, Long>,
    hostSessions: List<SessionSummary>,
    listAskedAtMs: Long
): Set<String> {
    val readIds = hostSessions.filter { it.hostIsRead == true }.mapTo(HashSet()) { it.id }
    if (readIds.isEmpty()) return emptySet()
    return attention.filter { (id, level) ->
        level == SessionAttention.COMPLETED && id in readIds && (changedAtMs[id] ?: 0L) < listAskedAtMs
    }.keys
}

/**
 * The badges after merging what the pinned-session worker found while the app was away ([workerAttention] for the
 * sessions it tracks, [workerTracked]); the open chat [activeChatId] gets none.
 */
internal fun mergeWorkerPinnedAttention(
    current: Map<String, SessionAttention>,
    workerAttention: Map<String, SessionAttention>,
    workerTracked: Set<String>,
    activeChatId: String?
): Map<String, SessionAttention> {
    val merged = LinkedHashMap(current)
    for ((sid, level) in workerAttention) {
        if (sid == activeChatId) continue
        val prev = merged[sid]
        // A tracked session's level is the worker's, which started from this app's: escalating only, a 待处理 stayed
        // on a session the worker saw answered and finish since (已完成), until it was opened.
        if (prev == null || sid in workerTracked || (prev == SessionAttention.COMPLETED && level == SessionAttention.NEEDS_ATTENTION)) {
            merged[sid] = level
        }
    }
    // One the worker dropped meanwhile (running again, archived): kept, a stale 已完成 blocked that
    // session's next completion alert.
    for (sid in workerTracked) if (sid !in workerAttention) merged.remove(sid)
    return merged
}

/**
 * Whether an alert for [sessionId] goes out as a notification: not while the list (with its badges) or that chat is on
 * screen. The image studio covers the list too: an approval asked meanwhile was neither notified nor seen.
 */
internal fun shouldPostSessionAlert(foreground: Boolean, screen: AppScreen, activeSessionId: String?, sessionId: String): Boolean {
    if (!foreground) return true
    return when (screen) {
        AppScreen.SESSIONS -> false
        AppScreen.CHAT -> activeSessionId != sessionId
        AppScreen.LOGIN, AppScreen.IMAGE_STUDIO -> true
    }
}
