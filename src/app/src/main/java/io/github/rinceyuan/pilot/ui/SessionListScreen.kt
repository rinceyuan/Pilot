package io.github.rinceyuan.pilot.ui

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.ScreenLockPortrait
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.LinearProgressIndicator
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.data.RemoteProjectInfo
import io.github.rinceyuan.pilot.data.RemoteResourceEntry
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.ui.chat.ManageQuickPhrasesDialog
import io.github.rinceyuan.pilot.network.parseIsoInstantOrNull
import androidx.compose.foundation.layout.defaultMinSize
import java.time.Duration
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionListScreen(
    state: MainUiState,
    defaultDirectory: String,
    /** Host [defaultDirectory] belongs to (the last connected one); it is not offered for another host. */
    defaultDirectoryHostId: String? = null,
    remoteProjects: List<RemoteProjectInfo> = emptyList(),
    availableModels: List<ModelOption> = emptyList(),
    hostActiveSessionUris: Map<String, Set<String>> = emptyMap(),
    onRefresh: () -> Unit,
    onOpenImageStudio: () -> Unit = {},
    onSelectFilter: (SessionFilter) -> Unit,
    onToggleHostFilter: (String?) -> Unit,
    /** Removes an offline host from the account; the callback gets whether the host left the offline list. */
    onRemoveOfflineHost: (String, (Boolean) -> Unit) -> Unit = { _, done -> done(false) },
    onOpenSession: (SessionSummary) -> Unit,
    onCreateSession: (
        targetEnvId: String?,
        workingDirectory: String?,
        mode: String?,
        modelId: String?,
        reasoningEffort: String?,
        contextTier: String?,
        extras: io.github.rinceyuan.pilot.data.CreateSessionExtras
    ) -> Unit,
    onLoadCheckoutBranches: (targetEnvId: String?, workingDirectory: String) -> Unit = { _, _ -> },
    onAddProject: (targetEnvId: String?, path: String) -> Unit = { _, _ -> },
    onCloneProject: (targetEnvId: String?, url: String) -> Unit = { _, _ -> },
    onRemoveProject: (targetEnvId: String?, projectId: String) -> Unit = { _, _ -> },
    onTogglePin: (SessionSummary) -> Unit = {},
    onArchiveSession: (SessionSummary) -> Unit = {},
    onDeleteSession: (SessionSummary) -> Unit = {},
    onDismissBatteryPrompt: () -> Unit = {},
    onLoadRemoteProjects: (targetEnvId: String?) -> Unit = {},
    onBrowseDirectory: (targetEnvId: String?, path: String) -> Unit = { _, _ -> },
    onClearDirectory: () -> Unit = {},
    onClearLocalCache: () -> Unit = {},
    onSetParkedConnectionConfig: (Int, Int) -> Unit = { _, _ -> },
    onSetEyeComfortConfig: (EyeComfortConfig) -> Unit = {},
    onPreviewEyeComfort: (EyeComfortConfig?) -> Unit = {},
    onSetWearBridgeEnabled: (Boolean) -> Unit = {},
    onSetWearNotifyEnabled: (Boolean) -> Unit = {},
    onAuthorizeWear: () -> Unit = {},
    onLaunchBandApp: () -> Unit = {},
    onInstallBandApp: () -> Unit = {},
    onTestBandNotify: () -> Unit = {},
    onSetPinnedAutoRefreshConfig: (Boolean, Int, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
    onExportDiagnosticLogs: () -> Unit = {},
    onSendDiagnosticLogsToHost: () -> Unit = {},
    onToggleSteerByDefault: () -> Unit = {},
    onToggleAutoDownloadHistoryOnMobile: () -> Unit = {},
    onToggleScreenOffHostKeepAlive: () -> Unit = {},
    onAddQuickPhrase: (String) -> Unit = {},
    onRemoveQuickPhrase: (String) -> Unit = {},
    onMoveQuickPhrase: (String, Int) -> Unit = { _, _ -> },
    onResetQuickPhrases: () -> Unit = {},
    liveState: io.github.rinceyuan.pilot.network.LiveSessionState = io.github.rinceyuan.pilot.network.LiveSessionState(),
    onOpenAutomations: (targetEnvId: String?) -> Unit = {},
    onCloseAutomations: () -> Unit = {},
    onRunAutomation: (String) -> Unit = {},
    onToggleAutomation: (String, Boolean) -> Unit = { _, _ -> },
    onRemoveAutomation: (String) -> Unit = {},
    onLoadAutomationRuns: (String) -> Unit = {},
    onCreateAutomation: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> },
    onOpenAutomationSession: (String, String?) -> Unit = { _, _ -> },
    onOpenArchivedBrowser: () -> Unit = {},
    onCloseArchivedBrowser: () -> Unit = {},
    onRestoreArchivedSession: (ArchivedSessionItem) -> Unit = {},
    onLogout: () -> Unit
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var showAutomationSheet by remember { mutableStateOf(false) }
    var automationHostId by remember { mutableStateOf<String?>(null) }
    var showAccountSheet by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showQuickPhrasesDialog by remember { mutableStateOf(false) }
    var showParkingDialog by remember { mutableStateOf(false) }
    var showEyeComfortDialog by remember { mutableStateOf(false) }
    var showWearDialog by remember { mutableStateOf(false) }
    var showPinnedRefreshDialog by remember { mutableStateOf(false) }
    var pendingDeleteSession by remember { mutableStateOf<SessionSummary?>(null) }

    if (showAutomationSheet) {
        val activeHostId = automationHostId ?: state.selectedHostFilterId ?: state.onlineHosts.firstOrNull()?.id
        val recentDirsForHost = remember(state.recentDirectoriesByHost, state.sessions, activeHostId) {
            val fromHistory = activeHostId?.let { state.recentDirectoriesByHost[it] }.orEmpty()
            val fromSessions = state.sessions
                .filter { activeHostId == null || it.environmentId == activeHostId }
                .mapNotNull { it.workingDirectory?.takeIf { d -> d.isNotBlank() } }
            (fromHistory + fromSessions).distinct().take(6)
        }
        io.github.rinceyuan.pilot.ui.chat.AutomationBottomSheet(
            liveState = liveState,
            onOpen = { onOpenAutomations(activeHostId) },
            onClose = onCloseAutomations,
            onRun = onRunAutomation,
            onToggleEnabled = onToggleAutomation,
            onRemove = onRemoveAutomation,
            onLoadRuns = onLoadAutomationRuns,
            onCreate = onCreateAutomation,
            onDismiss = { showAutomationSheet = false },
            onlineHosts = state.onlineHosts,
            selectedHostId = activeHostId,
            onSelectHost = { hostId -> automationHostId = hostId },
            recentDirectories = recentDirsForHost,
            onOpenRunSession = { sessionUri -> onOpenAutomationSession(sessionUri, activeHostId) }
        )
    }

    if (showCreateDialog) {
        CreateSessionDialog(
            onlineHosts = state.onlineHosts,
            initialHostId = state.selectedHostFilterId ?: state.onlineHosts.firstOrNull()?.id,
            initialDir = defaultDirectory,
            initialDirHostId = defaultDirectoryHostId,
            initialMode = state.lastCreateSessionMode,
            remoteProjects = remoteProjects,
            availableModels = availableModels,
            recentDirectoriesForHost = state::recentDirectoriesForHost,
            directoryEntries = state.directoryEntries,
            directoryError = state.directoryError,
            isLoadingDirectory = state.isLoadingDirectory,
            onLoadProjects = onLoadRemoteProjects,
            onBrowseDirectory = onBrowseDirectory,
            onClearDirectory = onClearDirectory,
            branchOptions = state.branchOptions,
            isLoadingBranches = state.isLoadingBranches,
            projectOperation = state.projectOperation,
            onLoadBranches = onLoadCheckoutBranches,
            onAddProject = onAddProject,
            onCloneProject = onCloneProject,
            onRemoveProject = onRemoveProject,
            onDismiss = {
                onClearDirectory()
                showCreateDialog = false
            },
            onConfirm = { envId, dir, mode, modelId, effort, contextTier, extras ->
                onClearDirectory()
                showCreateDialog = false
                onCreateSession(envId, dir.ifBlank { null }, mode, modelId, effort, contextTier, extras)
            }
        )
    }

    state.archivedBrowser?.let { browser ->
        ArchivedSessionsSheet(
            browser = browser,
            onRestore = onRestoreArchivedSession,
            onDismiss = onCloseArchivedBrowser
        )
    }

    pendingDeleteSession?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSession = null },
            containerColor = GhColors.Surface,
            title = {
                Text(if (target.taskId.isNullOrBlank()) "从列表移除会话？" else "确认永久删除会话？", color = GhColors.TextPrimary)
            },
            text = {
                Text(
                    text = if (target.taskId.isNullOrBlank()) {
                        "「${target.displayTitle}」只存在于宿主机上，没有云端记录，无法永久删除。确认后会在宿主机上归档它" +
                            "（宿主机已找不到该会话时跳过），并从 Pilot 列表中永久隐藏。"
                    } else {
                        "将从云端任务列表中删除「${target.displayTitle}」，该操作不可恢复。"
                    },
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteSession = null
                        onDeleteSession(target)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Red)
                ) {
                    Text(if (target.taskId.isNullOrBlank()) "确认移除" else "确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSession = null }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    if (showAccountSheet) {
        AccountMenuBottomSheet(
            state = state,
            onOpenQuickPhrases = {
                showAccountSheet = false
                showQuickPhrasesDialog = true
            },
            onOpenParkingSettings = {
                showAccountSheet = false
                showParkingDialog = true
            },
            onOpenEyeComfortSettings = {
                showAccountSheet = false
                showEyeComfortDialog = true
            },
            onOpenWearSettings = {
                showAccountSheet = false
                showWearDialog = true
            },
            onOpenPinnedRefreshSettings = {
                showAccountSheet = false
                showPinnedRefreshDialog = true
            },
            onClearLocalCache = {
                showAccountSheet = false
                onClearLocalCache()
            },
            onExportDiagnosticLogs = {
                showAccountSheet = false
                onExportDiagnosticLogs()
            },
            onSendDiagnosticLogsToHost = {
                showAccountSheet = false
                onSendDiagnosticLogsToHost()
            },
            onToggleSteerByDefault = onToggleSteerByDefault,
            onToggleAutoDownloadHistoryOnMobile = onToggleAutoDownloadHistoryOnMobile,
        onToggleScreenOffHostKeepAlive = onToggleScreenOffHostKeepAlive,
            onForceRefresh = {
                showAccountSheet = false
                onRefresh()
            },
            onRequestLogout = {
                showAccountSheet = false
                showLogoutConfirm = true
            },
            onDismiss = { showAccountSheet = false }
        )
    }

    if (showParkingDialog) {
        ParkedConnectionSettingsDialog(
            limit = state.parkedConnectionLimit,
            minutes = state.parkedConnectionMinutes,
            onSave = { limit, minutes ->
                showParkingDialog = false
                onSetParkedConnectionConfig(limit, minutes)
            },
            onDismiss = { showParkingDialog = false }
        )
    }

    if (showWearDialog) {
        WearSettingsDialog(
            state = state,
            onSetEnabled = onSetWearBridgeEnabled,
            onSetNotifyEnabled = onSetWearNotifyEnabled,
            onAuthorize = onAuthorizeWear,
            onLaunchBandApp = onLaunchBandApp,
            onInstallBandApp = onInstallBandApp,
            onTestNotify = onTestBandNotify,
            onDismiss = { showWearDialog = false }
        )
    }

    if (showEyeComfortDialog) {
        EyeComfortSettingsDialog(
            config = state.eyeComfort,
            onPreview = onPreviewEyeComfort,
            onSave = { config ->
                showEyeComfortDialog = false
                onSetEyeComfortConfig(config)
            },
            onDismiss = {
                showEyeComfortDialog = false
                onPreviewEyeComfort(null)
            }
        )
    }

    if (showPinnedRefreshDialog) {
        val pinnedCount = state.sessions.count { state.isPinned(it) }
        PinnedAutoRefreshSettingsDialog(
            bgRefreshEnabled = state.pinnedBgRefreshEnabled,
            intervalMinutes = state.pinnedBgRefreshIntervalMinutes,
            prewarmEnabled = state.pinnedPrewarmEnabled,
            prewarmWifiOnly = state.pinnedPrewarmWifiOnly,
            pinnedCount = pinnedCount,
            lastBgRefreshAtMs = state.lastPinnedBgRefreshAtMs,
            onSave = { bgEnabled, interval, prewarmEnabled, wifiOnly ->
                showPinnedRefreshDialog = false
                onSetPinnedAutoRefreshConfig(bgEnabled, interval, prewarmEnabled, wifiOnly)
            },
            onDismiss = { showPinnedRefreshDialog = false }
        )
    }

    if (showQuickPhrasesDialog) {
        ManageQuickPhrasesDialog(
            phrases = state.quickPhrases,
            onAdd = onAddQuickPhrase,
            onRemove = onRemoveQuickPhrase,
            onReset = onResetQuickPhrases,
            onDismiss = { showQuickPhrasesDialog = false },
            onMove = onMoveQuickPhrase
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            containerColor = GhColors.Surface,
            title = { Text("确认退出登录？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    text = "退出后将清除本机加密保存的 GitHub 登录凭据（@${state.userLogin}）并断开所有宿主机实时连接，下次需要重新授权或粘贴 Token 登录。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showLogoutConfirm = false
                        onLogout()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Red)
                ) {
                    Text("退出登录")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val horizontalSafeInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    val baseSessions = remember(state.sessions, state.selectedHostFilterId) {
        if (state.selectedHostFilterId.isNullOrBlank()) state.sessions
        else state.sessions.filter { it.environmentId == state.selectedHostFilterId }
    }
    val liveCount = baseSessions.count(state::isLiveSession)
    val onlineHosts = state.onlineHosts
    var groupByProject by rememberSaveable { mutableStateOf(false) }
    val collapsedGroups = remember { mutableStateMapOf<String, Boolean>() }
    val onlineHostIds = remember(onlineHosts) { onlineHosts.mapTo(HashSet()) { it.id } }
    val runningCounts = remember(state.sessions, onlineHostIds, hostActiveSessionUris) {
        runningSessionCountsByHost(state.sessions, onlineHostIds, hostActiveSessionUris)
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    // The + button hides while scrolling down (it covered the card under it) and comes back on scrolling up,
    // at the top, or at the end of the list (which leaves room for it).
    var fabVisible by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var prevIndex = 0
        var prevOffset = 0
        androidx.compose.runtime.snapshotFlow {
            Triple(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, listState.canScrollForward)
        }.collect { (index, offset, canScrollForward) ->
            val down = index > prevIndex || (index == prevIndex && offset > prevOffset + 8)
            val up = index < prevIndex || (index == prevIndex && offset < prevOffset - 8)
            fabVisible = when {
                (index == 0 && offset == 0) || !canScrollForward -> true
                down -> false
                up -> true
                else -> fabVisible
            }
            prevIndex = index
            prevOffset = offset
        }
    }
    Scaffold(
        containerColor = GhColors.Bg,
        contentWindowInsets = if (isLandscape) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        topBar = {
            if (isLandscape) {
                Surface(color = GhColors.Surface, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .windowInsetsPadding(horizontalSafeInsets)
                                .height(40.dp)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { showAccountSheet = true }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Pilot",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    imageVector = Icons.Default.ExpandMore,
                                    contentDescription = "账号与设置",
                                    tint = GhColors.TextSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (onlineHosts.isEmpty()) {
                                    Text(
                                        text = "离线",
                                        fontSize = 11.sp,
                                        color = GhColors.TextSecondary,
                                        maxLines = 1
                                    )
                                } else {
                                    onlineHosts.forEach { host ->
                                        val isSelected = state.selectedHostFilterId == host.id
                                        val chipShape = RoundedCornerShape(6.dp)
                                        Surface(
                                            color = if (isSelected) GhColors.Green.copy(alpha = 0.22f) else GhColors.Green.copy(alpha = 0.10f),
                                            shape = chipShape,
                                            border = BorderStroke(
                                                0.8.dp,
                                                if (isSelected) GhColors.Green else GhColors.Green.copy(alpha = 0.35f)
                                            ),
                                            modifier = Modifier
                                                .clip(chipShape)
                                                .clickable { onToggleHostFilter(host.id) }
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = host.shortHostName,
                                                    fontSize = 10.5.sp,
                                                    lineHeight = 13.sp,
                                                    color = GhColors.Green,
                                                    maxLines = 1
                                                )
                                                val running = runningCounts[host.id] ?: 0
                                                if (running > 0) {
                                                    Spacer(Modifier.width(4.dp))
                                                    HostRunningBadge(running)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(
                                    SessionFilter.LIVE to "在线($liveCount)",
                                    SessionFilter.ALL to "全部(${baseSessions.size})",
                                    SessionFilter.HISTORY to "历史"
                                ).forEach { (filter, label) ->
                                    val selected = state.filter == filter
                                    val chipShape = RoundedCornerShape(7.dp)
                                    Surface(
                                        color = if (selected) GhColors.UserBubble.copy(alpha = 0.25f) else GhColors.SurfaceVariant,
                                        shape = chipShape,
                                        border = BorderStroke(0.8.dp, if (selected) GhColors.Primary else GhColors.Border),
                                        modifier = Modifier
                                            .clip(chipShape)
                                            .clickable { onSelectFilter(filter) }
                                    ) {
                                        Text(
                                            text = label,
                                            fontSize = 10.5.sp,
                                            lineHeight = 13.sp,
                                            color = if (selected) GhColors.TextPrimary else GhColors.TextSecondary,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            if (onlineHosts.isNotEmpty()) {
                                if (io.github.rinceyuan.pilot.ui.chat.AUTOMATIONS_ENTRY_ENABLED) Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            automationHostId = state.selectedHostFilterId ?: onlineHosts.firstOrNull()?.id
                                            showAutomationSheet = true
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Schedule, contentDescription = "定时任务", tint = GhColors.Primary, modifier = Modifier.size(18.dp))
                                }
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable { showCreateDialog = true },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = "新建远程会话", tint = GhColors.Primary, modifier = Modifier.size(19.dp))
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = !state.isLoadingSessions, onClick = onRefresh),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = GhColors.TextPrimary, modifier = Modifier.size(18.dp))
                            }
                        }
                        HorizontalDivider(color = GhColors.Border)
                    }
                }
            } else {
                // Single-line title on a 44dp bar leaves more height for the host/session list.
                TopAppBar(
                    expandedHeight = 44.dp,
                    title = {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showAccountSheet = true }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Pilot",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            if (state.userLogin.isNotBlank()) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "@${state.userLogin}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = GhColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            }
                            Spacer(Modifier.width(2.dp))
                            Icon(
                                imageVector = Icons.Default.ExpandMore,
                                contentDescription = "账号与设置",
                                tint = GhColors.TextSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = GhColors.Surface,
                        titleContentColor = GhColors.TextPrimary
                    ),
                    actions = {
                        IconButton(onClick = onOpenImageStudio) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = "AI 生图 · 改图", tint = GhColors.Primary)
                        }
                        if (io.github.rinceyuan.pilot.ui.chat.AUTOMATIONS_ENTRY_ENABLED && onlineHosts.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    automationHostId = state.selectedHostFilterId ?: onlineHosts.firstOrNull()?.id
                                    showAutomationSheet = true
                                }
                            ) {
                                Icon(Icons.Default.Schedule, contentDescription = "定时任务", tint = GhColors.Primary)
                            }
                        }
                        IconButton(onClick = onRefresh, enabled = !state.isLoadingSessions) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = GhColors.TextPrimary)
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            if (!isLandscape && onlineHosts.isNotEmpty()) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = fabVisible,
                    enter = androidx.compose.animation.scaleIn() + androidx.compose.animation.fadeIn(),
                    exit = androidx.compose.animation.scaleOut() + androidx.compose.animation.fadeOut()
                ) {
                    FloatingActionButton(
                        onClick = { showCreateDialog = true },
                        containerColor = GhColors.UserBubble,
                        contentColor = GhColors.TextPrimary
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "新建远程会话")
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (state.isLoadingSessions && state.sessions.isNotEmpty()) {
                LowPowerLinearProgressBar(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = GhColors.Primary,
                    trackColor = GhColors.Surface
                )
            }
            val ctx = LocalContext.current
            if (state.isNetworkOffline) {
                Surface(
                    color = GhColors.Red.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "当前网络已断开，恢复网络后将自动重连并同步会话",
                        color = GhColors.Red,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                    )
                }
            }

            if (!state.isBatteryOptimizationIgnored && !state.batteryPromptDismissed && !isLandscape) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    color = GhColors.Yellow.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "建议设为「无限制后台运行」，防止 HyperOS 锁屏断连",
                            color = GhColors.Yellow,
                            fontSize = 11.5.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(6.dp))
                        TextButton(
                            onClick = {
                                val opened = runCatching {
                                    ctx.startActivity(
                                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }.isSuccess
                                if (!opened) {
                                    runCatching {
                                        ctx.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", ctx.packageName, null)
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("去开启", fontSize = 11.5.sp, color = GhColors.Primary)
                        }
                        IconButton(
                            onClick = onDismissBatteryPrompt,
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭提示",
                                tint = GhColors.TextSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }

            if (!isLandscape) {
                // Online Hosts Bar (all online user-local machines, tap chip to filter)
                HostStatusBanner(
                    state = state,
                    runningCounts = runningCounts,
                    onToggleHostFilter = onToggleHostFilter,
                    onRemoveOfflineHost = onRemoveOfflineHost
                )

                // Filter row: default Live first. The chips stay 32 dp; without the 48 dp minimum touch size the row
                // no longer carries 8 dp of empty space above and below them.
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 0.dp
                ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = state.filter == SessionFilter.LIVE,
                        onClick = { onSelectFilter(SessionFilter.LIVE) },
                        label = { Text("实时在线 ($liveCount)") }
                    )
                    FilterChip(
                        selected = state.filter == SessionFilter.ALL,
                        onClick = { onSelectFilter(SessionFilter.ALL) },
                        label = { Text("全部 (${baseSessions.size})") }
                    )
                    FilterChip(
                        selected = state.filter == SessionFilter.HISTORY,
                        onClick = { onSelectFilter(SessionFilter.HISTORY) },
                        label = { Text("历史") }
                    )
                    Spacer(Modifier.weight(1f))
                    FilterChip(
                        selected = groupByProject,
                        onClick = { groupByProject = !groupByProject },
                        label = {
                            Icon(
                                Icons.Default.Folder,
                                contentDescription = if (groupByProject) "取消按目录分组" else "按目录分组",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    )
                }
                }
            }

            if (!state.sessionsError.isNullOrBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = GhColors.Red.copy(alpha = 0.14f)),
                    border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.4f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = state.sessionsError,
                            color = GhColors.Red,
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (state.sessionsError.contains("403") || state.sessionsError.contains("401")) {
                            Spacer(Modifier.height(8.dp))
                            TextButton(
                                onClick = onLogout,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Token 权限不足或已过期，点此退出并重新授权", color = GhColors.Primary)
                            }
                        }
                    }
                }
            }

            if (state.filter == SessionFilter.HISTORY) {
                ArchivedSessionsEntry(
                    onClick = onOpenArchivedBrowser,
                    modifier = Modifier.windowInsetsPadding(horizontalSafeInsets)
                )
            }

            if (state.isLoadingSessions && state.sessions.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    LowPowerSpinner(modifier = Modifier.size(32.dp), strokeWidth = 3.dp, color = GhColors.Primary)
                }
            } else if (state.filteredSessions.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Text(
                            text = when {
                                state.filter == SessionFilter.HISTORY && state.selectedHostFilterId != null ->
                                    "历史会话不归属特定在线宿主机\n点击下方按钮可查看全部历史会话"
                                state.filter == SessionFilter.LIVE ->
                                    "当前没有实时在线的会话\n可点右下角 + 新建远程会话，或查看全部历史"
                                else ->
                                    "暂无符合条件的会话\n点击右上角刷新或右下角 + 新建远程会话"
                            },
                            color = GhColors.TextSecondary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (state.filter == SessionFilter.HISTORY && state.selectedHostFilterId != null) {
                            Spacer(Modifier.height(12.dp))
                            TextButton(onClick = { onToggleHostFilter(null) }) {
                                Text("取消宿主机筛选并查看全部历史", color = GhColors.Primary)
                            }
                        } else if (state.filter == SessionFilter.LIVE && baseSessions.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            TextButton(onClick = { onSelectFilter(SessionFilter.ALL) }) {
                                // The ALL tab keeps the host filter: count what it will show.
                                Text("查看全部 (${baseSessions.size})", color = GhColors.Primary)
                            }
                        }
                    }
                }
            } else {
                val orderedSessions = remember(state.filteredSessions, onlineHostIds, hostActiveSessionUris, state.attentionSessions, state.pinnedTaskIds, state.localPinnedSessionIds, state.pcNotOpenSessionUris) {
                    // LazyColumn keys are session ids; a duplicate would crash the list.
                    orderLiveSessionsFirst(state.filteredSessions.distinctBy { it.id }, onlineHostIds, hostActiveSessionUris, state.attentionSessions, state::isPinned, state.pcNotOpenSessionUris)
                }
                val sessionRow: @Composable (SessionSummary) -> Unit = { session ->
                    val isHostOnline = state.environments.any {
                        it.id == session.environmentId && it.status == "online"
                    }
                    val hostKnownActive = session.environmentId?.let { hostActiveSessionUris[it] }
                    val hostConfirmedActive = hostKnownActive?.let { set ->
                        session.ahpResourceUri != null && session.ahpResourceUri in set
                    }
                    SessionCard(
                        session = session,
                        hostShortName = state.hostShortNameFor(session.environmentId),
                        isHostOnline = isHostOnline,
                        hostConfirmedActive = hostConfirmedActive,
                        pcNotOpen = session.ahpResourceUri != null && session.ahpResourceUri in state.pcNotOpenSessionUris,
                        isPinned = state.isPinned(session),
                        attention = state.attentionSessions[session.id],
                        lastLine = state.sessionLastLines[session.id],
                        onClick = { onOpenSession(session) },
                        onTogglePin = { onTogglePin(session) },
                        onArchive = { onArchiveSession(session) },
                        onRequestDelete = { pendingDeleteSession = session }
                    )
                }
                // Group headers are inserted above the anchored first item; jump to the top so they are visible.
                LaunchedEffect(groupByProject) { listState.scrollToItem(0) }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(horizontalSafeInsets),
                    contentPadding = PaddingValues(
                        start = if (isLandscape) 12.dp else 16.dp,
                        end = if (isLandscape) 12.dp else 16.dp,
                        top = 4.dp,
                        bottom = if (isLandscape) 72.dp else 88.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 10.dp)
                ) {
                    val grouped = if (groupByProject) groupSessionsByProject(orderedSessions) else null
                    grouped?.forEach { (project, members) ->
                        item(key = "group:$project") {
                            // Same rule as the host badges: stale "in_progress" rows on offline hosts are not running.
                            val running = runningSessionCountsByHost(members, onlineHostIds, hostActiveSessionUris).values.sum()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { collapsedGroups[project] = !(collapsedGroups[project] ?: false) }
                                    .padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (collapsedGroups[project] == true) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = GhColors.TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = project,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = if (running > 0) "${members.size} · 运行中 $running" else "${members.size}",
                                    fontSize = 11.sp,
                                    color = if (running > 0) GhColors.Green else GhColors.TextSecondary
                                )
                            }
                        }
                        if (collapsedGroups[project] != true) {
                            items(members, key = { it.id }) { session -> sessionRow(session) }
                        }
                    }
                    if (grouped == null) items(orderedSessions, key = { it.id }) { session -> sessionRow(session) }
                }
            }
        }
    }
}

/** Groups sessions by project (working-directory leaf), keeping the incoming order within and across groups. */
internal fun groupSessionsByProject(sessions: List<SessionSummary>): List<Pair<String, List<SessionSummary>>> {
    fun leaf(s: SessionSummary) = s.workingDirectory?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')
        ?.takeIf { it.isNotBlank() } ?: "未知目录"
    // Windows paths are case-insensitive; group on a lowercase key but show the first spelling seen.
    return sessions.groupBy { leaf(it).lowercase() }.values.map { group -> leaf(group.first()) to group }
}

@Composable
private fun ArchivedSessionsEntry(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        color = GhColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, GhColors.Border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Archive, contentDescription = null, tint = GhColors.TextSecondary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = "已归档的会话 · 可恢复",
                style = MaterialTheme.typography.labelLarge,
                color = GhColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = GhColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchivedSessionsSheet(
    browser: ArchivedBrowserState,
    onRestore: (ArchivedSessionItem) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val liveCount = browser.items.count { it.live }
    // Opens on the sessions still live on a host, the ones usually looked for; 全部 shows the rest.
    var onlyLive by remember { mutableStateOf<Boolean?>(null) }
    val showOnlyLive = onlyLive ?: (liveCount > 0)
    val shown = if (showOnlyLive) browser.items.filter { it.live } else browser.items
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "已归档的会话",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = GhColors.TextPrimary
            )
            Text(
                text = "包括云端归档的任务、宿主机上归档的会话，以及只在本机列表中隐藏的会话。恢复后会重新出现在会话列表中。",
                style = MaterialTheme.typography.bodySmall,
                color = GhColors.TextSecondary
            )
            if (!browser.loading && browser.items.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = showOnlyLive,
                        onClick = { onlyLive = true },
                        label = { Text("在线 ($liveCount)") }
                    )
                    FilterChip(
                        selected = !showOnlyLive,
                        onClick = { onlyLive = false },
                        label = { Text("全部 (${browser.items.size})") }
                    )
                }
            }
            (browser.notes + browser.errors.map { "加载失败 · $it" }).forEach { line ->
                Text(
                    text = line,
                    fontSize = 11.5.sp,
                    color = if (line.startsWith("加载失败")) GhColors.Red else GhColors.Yellow
                )
            }
            when {
                browser.loading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LowPowerSpinner(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                        Spacer(Modifier.width(10.dp))
                        Text("正在加载…", color = GhColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                shown.isEmpty() -> Text(
                    text = if (browser.items.isEmpty()) "没有可恢复的会话" else "没有在线的会话，点「全部」查看其余",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 24.dp).align(Alignment.CenterHorizontally)
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(shown, key = { it.key }) { item ->
                        ArchivedSessionRow(
                            item = item,
                            restoring = item.key in browser.restoringKeys,
                            onRestore = { onRestore(item) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchivedSessionRow(item: ArchivedSessionItem, restoring: Boolean, onRestore: () -> Unit) {
    // Same marks as the session list: green running, blue live on its host.
    val accent = when {
        item.running -> GhColors.Green
        item.live -> GhColors.Primary
        else -> null
    }
    Surface(
        color = GhColors.Bg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, accent?.copy(alpha = if (item.running) 0.8f else 0.45f) ?: GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accent ?: GhColors.TextSecondary.copy(alpha = 0.5f))
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = GhColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = listOfNotNull(
                        if (item.running) "运行中" else if (item.live) "在线" else null,
                        item.source,
                        formatLastSeen(item.updatedAt)?.let { "更新于 $it" },
                        formatLastSeen(item.archivedAt)?.let { "归档于 $it" }
                    ).joinToString(" · "),
                    fontSize = 11.sp,
                    color = GhColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            if (restoring) {
                LowPowerSpinner(
                    modifier = Modifier
                        .padding(horizontal = 18.dp)
                        .size(18.dp),
                    strokeWidth = 2.dp,
                    color = GhColors.Primary
                )
            } else {
                TextButton(onClick = onRestore) {
                    Text("恢复", color = GhColors.Primary)
                }
            }
        }
    }
}


@Composable
private fun HostStatusBanner(
    state: MainUiState,
    runningCounts: Map<String, Int>,
    onToggleHostFilter: (String?) -> Unit,
    onRemoveOfflineHost: (String, (Boolean) -> Unit) -> Unit
) {
    val hosts = state.onlineHosts
    val offlineHosts = state.recentlyOfflineHosts
    var offlineInfo by remember { mutableStateOf<EnvironmentInfo?>(null) }
    var confirmRemove by remember { mutableStateOf<EnvironmentInfo?>(null) }
    var removing by remember { mutableStateOf(false) }
    confirmRemove?.let { host ->
        AlertDialog(
            onDismissRequest = { if (!removing) confirmRemove = null },
            containerColor = GhColors.Surface,
            title = { Text("从账号移除 ${host.shortHostName}？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    "只删除账号里这条宿主机记录（电脑端 /environments 的 Outgoing connections 也会随之消失），" +
                        "那台电脑上的 Copilot CLI 和会话都不受影响。\n\n" +
                        "它已同步到云端的会话仍可作为历史查看；只在宿主机上的会话会从列表中消失。\n\n" +
                        "那台电脑以后重新开启远程控制，会自动重新出现。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !removing,
                    onClick = {
                        removing = true
                        onRemoveOfflineHost(host.id) { closeInfo ->
                            removing = false
                            confirmRemove = null
                            if (closeInfo) offlineInfo = null
                        }
                    }
                ) { Text(if (removing) "移除中…" else "移除", color = GhColors.Red) }
            },
            dismissButton = {
                TextButton(enabled = !removing, onClick = { confirmRemove = null }) {
                    Text("取消", color = GhColors.Primary)
                }
            }
        )
    }
    offlineInfo?.takeIf { confirmRemove == null }?.let { host ->
        AlertDialog(
            onDismissRequest = { offlineInfo = null },
            containerColor = GhColors.Surface,
            title = { Text("${host.shortHostName} 已离线", color = GhColors.TextPrimary) },
            text = {
                Text(
                    buildString {
                        formatLastSeen(host.lastHeartbeatAt)?.let { append("最后在线：$it\n\n") }
                        append("这台电脑上的 Copilot CLI 已停止远程控制（关闭了 CLI、执行了 /remote off，或宿主服务自行退出）。")
                        append("\n\n在该电脑的 Copilot CLI 中执行 /remote on 即可恢复；不行的话执行 /restart 后再 /remote on。")
                    },
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = { TextButton(onClick = { offlineInfo = null }) { Text("知道了", color = GhColors.Primary) } },
            dismissButton = {
                TextButton(onClick = { confirmRemove = host }) { Text("从账号移除", color = GhColors.Red) }
            }
        )
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        color = if (hosts.isNotEmpty()) GhColors.Green.copy(alpha = 0.10f) else GhColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (hosts.isNotEmpty()) GhColors.Green.copy(alpha = 0.35f) else GhColors.Border
        )
    ) {
        if (hosts.isEmpty()) {
            Column {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Computer,
                    contentDescription = null,
                    tint = GhColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "暂无在线宿主机",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.TextSecondary
                )
            }
            if (offlineHosts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    offlineHosts.forEach { host -> OfflineHostChip(host) { offlineInfo = host } }
                }
            }
            }
        } else {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Computer,
                        contentDescription = null,
                        tint = GhColors.Green,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (state.taskFeedConnected) "在线宿主机 (${hosts.size}) · 实时推送" else "在线宿主机 (${hosts.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Green
                    )
                    if (!state.selectedHostFilterId.isNullOrBlank()) {
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "显示全部",
                            style = MaterialTheme.typography.labelSmall,
                            color = GhColors.Primary,
                            modifier = Modifier.clickable { onToggleHostFilter(null) }
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    hosts.forEach { host ->
                        val isSelected = state.selectedHostFilterId == host.id
                        val chipShape = RoundedCornerShape(8.dp)
                        val running = runningCounts[host.id] ?: 0
                        Box {
                        Surface(
                            color = if (isSelected) GhColors.Green.copy(alpha = 0.24f) else GhColors.Surface,
                            shape = chipShape,
                            border = BorderStroke(
                                1.dp,
                                if (isSelected) GhColors.Green else GhColors.Green.copy(alpha = 0.35f)
                            ),
                            modifier = Modifier
                                .padding(top = 6.dp, end = 6.dp)
                                .clip(chipShape)
                                .clickable { onToggleHostFilter(host.id) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(GhColors.Green)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = host.shortHostName,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isSelected) GhColors.Green else GhColors.TextPrimary,
                                    maxLines = 1
                                )
                            }
                        }
                        if (running > 0) {
                            HostRunningBadge(running, Modifier.align(Alignment.TopEnd))
                        }
                        }
                    }
                    offlineHosts.forEach { host ->
                        OfflineHostChip(host, Modifier.padding(top = 6.dp)) { offlineInfo = host }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineHostChip(host: EnvironmentInfo, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val chipShape = RoundedCornerShape(8.dp)
    Surface(
        color = GhColors.Surface,
        shape = chipShape,
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = modifier
            .clip(chipShape)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(GhColors.TextSecondary)
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = host.shortHostName + (formatLastSeen(host.lastHeartbeatAt)?.let { " · 离线 $it" } ?: " · 离线"),
                style = MaterialTheme.typography.labelMedium,
                color = GhColors.TextSecondary,
                maxLines = 1
            )
        }
    }
}

/** "21:23" today, "12/23 21:23" otherwise, in the device time zone. */
internal fun formatLastSeen(iso: String?, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String? {
    val instant = io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(iso) ?: return null
    val at = instant.atZone(zone)
    val today = java.time.LocalDate.now(zone)
    val pattern = if (at.toLocalDate() == today) "HH:mm" else "M/d HH:mm"
    return at.format(java.time.format.DateTimeFormatter.ofPattern(pattern))
}

@Composable
private fun SessionCard(
    session: SessionSummary,
    hostShortName: String?,
    isHostOnline: Boolean,
    hostConfirmedActive: Boolean? = null,
    pcNotOpen: Boolean = false,
    isPinned: Boolean = false,
    attention: SessionAttention? = null,
    /** The last sentence of its last reply: where the session got to, at a glance. */
    lastLine: String? = null,
    onClick: () -> Unit,
    onTogglePin: () -> Unit = {},
    onArchive: () -> Unit = {},
    onRequestDelete: () -> Unit = {}
) {
    val liveControllable = session.isLiveCapable && isHostOnline &&
        (session.state == "in_progress" || session.state == "idle")
    val isStaleOnHost = liveControllable && hostConfirmedActive == false
    val isLiveRunning = liveControllable && !isStaleOnHost && session.state == "in_progress"
    val looksStoppedOnHost = isLikelyStaleRunningSession(session, liveControllable, isStaleOnHost)
    var menuExpanded by remember { mutableStateOf(false) }

    val isUnread = attention == SessionAttention.COMPLETED
    val dotColor = when {
        isStaleOnHost -> GhColors.Yellow
        session.state == "in_progress" && liveControllable -> GhColors.Green
        liveControllable -> GhColors.Primary
        session.state == "failed" -> GhColors.Red
        else -> GhColors.TextSecondary
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isUnread) GhColors.Purple.copy(alpha = 0.07f).compositeOver(GhColors.Surface) else GhColors.Surface
        ),
        border = BorderStroke(
            if (isLiveRunning) 1.5.dp else 1.dp,
            when {
                isLiveRunning -> GhColors.Green.copy(alpha = 0.8f)
                isPinned -> GhColors.Yellow.copy(alpha = 0.55f)
                liveControllable -> GhColors.Primary.copy(alpha = 0.45f)
                else -> GhColors.Border
            }
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier
                .drawBehind {
                    if (isUnread) drawRect(GhColors.Purple, size = Size(4.dp.toPx(), size.height))
                }
                .padding(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isLiveRunning) {
                    LowPowerBreathingDot(color = dotColor, modifier = Modifier.size(10.dp))
                } else {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (isPinned) {
                    Icon(
                        imageVector = Icons.Default.PushPin,
                        contentDescription = "已置顶",
                        tint = GhColors.Yellow,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = session.displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = GhColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                if (attention != null) {
                    val isNeedsAction = attention == SessionAttention.NEEDS_ATTENTION
                    Surface(
                        color = if (isNeedsAction) GhColors.Yellow.copy(alpha = 0.22f) else GhColors.Purple,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = if (isNeedsAction) "待办" else "未读",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isNeedsAction) FontWeight.SemiBold else FontWeight.Bold,
                            color = if (isNeedsAction) GhColors.Yellow else GhColors.Bg,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                // The dot + border already show run state; this badge only flags sessions you can't drive live.
                val connectivityBadge = when {
                    isStaleOnHost -> "离线"
                    liveControllable && pcNotOpen -> "电脑未打开"
                    liveControllable -> null
                    session.state == "disposed" -> "已关"
                    else -> "只读"
                }
                if (connectivityBadge != null) {
                    Surface(
                        color = if (isStaleOnHost || connectivityBadge == "电脑未打开") GhColors.Yellow.copy(alpha = 0.16f) else GhColors.SurfaceVariant,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = connectivityBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isStaleOnHost || connectivityBadge == "电脑未打开") GhColors.Yellow else GhColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Box {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable { menuExpanded = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "更多操作",
                            tint = GhColors.TextSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = GhColors.SurfaceVariant
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (isPinned) "取消置顶" else "置顶会话", color = GhColors.TextPrimary) },
                            leadingIcon = {
                                Icon(Icons.Default.PushPin, contentDescription = null, tint = GhColors.Yellow, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onTogglePin()
                            }
                        )
                        // Host sessions without a cloud task can still be archived on their (online) host.
                        val canArchiveOnHost = isHostOnline && session.ahpResourceUri?.startsWith("ahp-session:/") == true
                        if (!session.taskId.isNullOrBlank() || canArchiveOnHost) {
                            DropdownMenuItem(
                                text = { Text("归档会话", color = GhColors.TextPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.Archive, contentDescription = null, tint = GhColors.TextSecondary, modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    menuExpanded = false
                                    onArchive()
                                }
                            )
                        }
                        val isHostOnly = session.taskId.isNullOrBlank()
                        if (!isHostOnly || session.ahpResourceUri?.startsWith("ahp-session:/") == true) {
                            DropdownMenuItem(
                                text = { Text(if (isHostOnly) "从列表移除" else "删除会话", color = GhColors.Red) },
                                leadingIcon = {
                                    Icon(Icons.Default.Delete, contentDescription = null, tint = GhColors.Red, modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    menuExpanded = false
                                    onRequestDelete()
                                }
                            )
                        }
                    }
                }
            }
            if (!lastLine.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = lastLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextPrimary.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val metaLeft = buildString {
                    if (!hostShortName.isNullOrBlank()) {
                        append(hostShortName)
                        append(" · ")
                    }
                    append(if (looksStoppedOnHost) "可能已停止" else session.displayState)
                    // The id only tells sessions apart when there is nothing better to show.
                    if (lastLine.isNullOrBlank()) {
                        append(" · ")
                        append(session.id.take(8))
                    }
                }
                Text(
                    text = metaLeft,
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatRelativeTime(session.lastUpdatedAt ?: session.createdAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
            }
        }
    }
}

private const val STALE_RUNNING_AFTER_MINUTES = 30L

/**
 * Cloud task state can stay "in_progress"/"queued" long after the host process died. Treat it as
 * "possibly stopped" when the host says the session is no longer active, or when nobody can reach it
 * live and it has not been updated for [STALE_RUNNING_AFTER_MINUTES].
 */
internal fun isLikelyStaleRunningSession(
    session: SessionSummary,
    liveControllable: Boolean,
    isStaleOnHost: Boolean,
    now: Instant = Instant.now()
): Boolean {
    val state = session.state.lowercase()
    if (state != "in_progress" && state != "queued") return false
    if (isStaleOnHost) return true
    if (liveControllable) return false
    val updated = parseIsoInstantOrNull(session.lastUpdatedAt ?: session.createdAt) ?: return false
    return Duration.between(updated, now).toMinutes() >= STALE_RUNNING_AFTER_MINUTES
}

/**
 * Stable reorder of the list: pinned sessions always on top, then sessions awaiting approval, then sessions the
 * phone can drive live, then everything else (offline on the host, read-only, closed). Order within a band is kept.
 */
internal fun orderLiveSessionsFirst(
    sessions: List<SessionSummary>,
    onlineHostIds: Set<String>,
    hostActiveSessionUris: Map<String, Set<String>>,
    attention: Map<String, SessionAttention>,
    isPinned: (SessionSummary) -> Boolean = { false },
    pcNotOpenUris: Set<String> = emptySet()
): List<SessionSummary> = sessions.sortedBy { s ->
    val envId = s.environmentId
    val live = envId != null && envId in onlineHostIds && s.isLiveCapable &&
        (s.state == "in_progress" || s.state == "idle") &&
        hostActiveSessionUris[envId]?.let { s.ahpResourceUri != null && s.ahpResourceUri in it } != false
    when {
        isPinned(s) -> 0
        attention[s.id] == SessionAttention.NEEDS_ATTENTION -> 1
        // Drivable, but its providers.json models are unavailable until the PC opens it: after normal live ones.
        live && s.ahpResourceUri != null && s.ahpResourceUri in pcNotOpenUris -> 3
        live -> 2
        else -> 4
    }
}

/** Live, host-confirmed running sessions per environment id (feeds the host chip badges). */
internal fun runningSessionCountsByHost(
    sessions: List<SessionSummary>,
    onlineHostIds: Set<String>,
    hostActiveSessionUris: Map<String, Set<String>>
): Map<String, Int> = sessions
    .filter { s ->
        val envId = s.environmentId ?: return@filter false
        s.state == "in_progress" && s.isLiveCapable && envId in onlineHostIds &&
            hostActiveSessionUris[envId]?.let { s.ahpResourceUri in it } != false
    }
    .groupingBy { it.environmentId!! }
    .eachCount()

@Composable
private fun HostRunningBadge(count: Int, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 15.dp, minHeight = 15.dp)
            .clip(CircleShape)
            .background(GhColors.Green)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (count > 9) "9+" else count.toString(),
            fontSize = 9.5.sp,
            lineHeight = 10.sp,
            fontWeight = FontWeight.Bold,
            color = GhColors.Bg
        )
    }
}

private fun formatRelativeTime(iso: String?): String {
    val instant = io.github.rinceyuan.pilot.network.parseIsoInstantOrNull(iso) ?: return ""
    return runCatching {
        val mins = Duration.between(instant, Instant.now()).toMinutes()
        when {
            mins < 1 -> "刚刚"
            mins < 60 -> "${mins} 分钟前"
            mins < 1440 -> "${mins / 60} 小时前"
            else -> "${mins / 1440} 天前"
        }
    }.getOrDefault("")
}

@Composable
private fun CreateSessionDialog(
    onlineHosts: List<EnvironmentInfo>,
    initialHostId: String?,
    initialDir: String,
    initialDirHostId: String?,
    initialMode: String = "interactive",
    remoteProjects: List<RemoteProjectInfo>,
    availableModels: List<ModelOption>,
    recentDirectoriesForHost: (String?) -> List<String>,
    directoryEntries: List<RemoteResourceEntry>,
    directoryError: String?,
    isLoadingDirectory: Boolean,
    onLoadProjects: (targetEnvId: String?) -> Unit,
    onBrowseDirectory: (targetEnvId: String?, path: String) -> Unit,
    onClearDirectory: () -> Unit,
    branchOptions: List<io.github.rinceyuan.pilot.data.ConfigCompletionItem>,
    isLoadingBranches: Boolean,
    projectOperation: String?,
    onLoadBranches: (targetEnvId: String?, workingDirectory: String) -> Unit,
    onAddProject: (targetEnvId: String?, path: String) -> Unit,
    onCloneProject: (targetEnvId: String?, url: String) -> Unit,
    onRemoveProject: (targetEnvId: String?, projectId: String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (
        targetEnvId: String?,
        workingDirectory: String,
        mode: String,
        modelId: String?,
        reasoningEffort: String?,
        contextTier: String?,
        extras: io.github.rinceyuan.pilot.data.CreateSessionExtras
    ) -> Unit
) {
    var selectedHostId by remember {
        mutableStateOf(initialHostId ?: onlineHosts.firstOrNull()?.id)
    }
    LaunchedEffect(onlineHosts) {
        if (onlineHosts.none { it.id == selectedHostId }) {
            selectedHostId = onlineHosts.firstOrNull()?.id
        }
    }
    val hostRecentDirs = remember(selectedHostId, recentDirectoriesForHost) {
        recentDirectoriesForHost(selectedHostId)
    }
    val projectDirKeys = remember(remoteProjects) {
        remoteProjects.map { io.github.rinceyuan.pilot.data.TokenStore.directoryDedupKey(it.path) }.toSet()
    }
    val historyDirs = remember(hostRecentDirs, projectDirKeys) {
        hostRecentDirs.filterNot { io.github.rinceyuan.pilot.data.TokenStore.directoryDedupKey(it) in projectDirKeys }
    }
    val selectableModels = remember(availableModels) {
        filterSelectableCreateModels(availableModels)
    }
    // The live default directory is the last connected host's; another host starts from its own recent directory.
    var dir by remember {
        mutableStateOf(
            normalizeRemotePath(
                if (initialDirHostId == selectedHostId) initialDir
                else recentDirectoriesForHost(selectedHostId).firstOrNull().orEmpty()
            )
        )
    }
    var selectedMode by remember { mutableStateOf(initialMode) }
    var selectedModelId by remember { mutableStateOf<String?>(null) }
    var selectedEffort by remember { mutableStateOf<String?>(null) }
    var selectedContextTier by remember { mutableStateOf<String?>(null) }
    // A refreshed model list kept the pick (keyed on the list, it fell back to the default while the effort and tier
    // chosen for it stayed); only a model no longer offered resets all three together.
    LaunchedEffect(selectableModels) {
        if (selectedModelId != null && selectableModels.none { it.id == selectedModelId }) {
            selectedModelId = null
            selectedEffort = null
            selectedContextTier = null
        }
    }
    var showBrowser by remember { mutableStateOf(false) }
    var useWorktree by remember { mutableStateOf(false) }
    var checkoutBranch by remember { mutableStateOf<String?>(null) }
    var imageGeneration by remember { mutableStateOf(false) }
    var showProjectManager by remember { mutableStateOf(false) }
    var cloneUrl by remember { mutableStateOf("") }
    val modes = listOf(
        "interactive" to "交互模式",
        "plan" to "计划模式（手动）",
        "autopilot" to "自动模式（免审批）"
    )

    LaunchedEffect(selectedHostId, dir) {
        checkoutBranch = null
        kotlinx.coroutines.delay(600)
        onLoadBranches(selectedHostId, dir.trim())
    }

    var dirHostId by remember { mutableStateOf(selectedHostId) }
    LaunchedEffect(selectedHostId) {
        if (selectedHostId != dirHostId) {
            // initialDir belongs to the previously selected host; don't carry it to another machine.
            dirHostId = selectedHostId
            dir = hostRecentDirs.firstOrNull()?.let(::normalizeRemotePath).orEmpty()
        }
        onClearDirectory()
        onLoadProjects(selectedHostId)
        if (showBrowser && dir.isNotBlank()) {
            onBrowseDirectory(selectedHostId, dir)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("新建远程会话", color = GhColors.TextPrimary) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (onlineHosts.size > 1) {
                    Text(
                        text = "目标宿主机",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        onlineHosts.forEach { host ->
                            FilterChip(
                                selected = selectedHostId == host.id,
                                onClick = { selectedHostId = host.id },
                                label = { Text(host.shortHostName, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }
                if (remoteProjects.isNotEmpty()) {
                    Text(
                        text = "宿主机项目快捷选择",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        remoteProjects.forEach { proj ->
                            val label = if (proj.defaultBranch.isNotBlank()) "${proj.name} (${proj.defaultBranch})" else proj.name
                            FilterChip(
                                selected = dir.equals(proj.path, ignoreCase = true),
                                onClick = {
                                    dir = proj.path
                                    if (showBrowser) onBrowseDirectory(selectedHostId, proj.path)
                                },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                }
                if (historyDirs.isNotEmpty()) {
                    Text(
                        text = "历史会话目录",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val currentDirKey = io.github.rinceyuan.pilot.data.TokenStore.directoryDedupKey(dir)
                        historyDirs.forEach { histDir ->
                            val histKey = io.github.rinceyuan.pilot.data.TokenStore.directoryDedupKey(histDir)
                            FilterChip(
                                selected = currentDirKey.isNotEmpty() && currentDirKey == histKey,
                                onClick = {
                                    dir = histDir
                                    if (showBrowser) onBrowseDirectory(selectedHostId, histDir)
                                },
                                label = {
                                    Text(
                                        text = formatCompactDirectoryLabel(histDir),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = dir,
                    onValueChange = { dir = it },
                    label = { Text("宿主机工作目录（可选）") },
                    placeholder = { Text("留空则使用宿主机默认目录") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = GhColors.Primary,
                        unfocusedBorderColor = GhColors.Border,
                        focusedTextColor = GhColors.TextPrimary,
                        unfocusedTextColor = GhColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = {
                            if (showBrowser) {
                                showBrowser = false
                                onClearDirectory()
                            } else {
                                showBrowser = true
                                val hostDefault = if (selectedHostId == initialDirHostId) initialDir else ""
                                val selectedHost = onlineHosts.firstOrNull { it.id == selectedHostId }
                                val isPosixHost = selectedHost?.platform?.lowercase()?.let {
                                    it.contains("linux") || it.contains("darwin") || it.contains("mac")
                                } == true
                                val target = dir.ifBlank {
                                    hostDefault.ifBlank {
                                        hostRecentDirs.firstOrNull()
                                            ?: remoteProjects.firstOrNull()?.path
                                            ?: if (isPosixHost) "/" else "C:\\"
                                    }
                                }
                                dir = target
                                onBrowseDirectory(selectedHostId, target)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, tint = GhColors.Primary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (showBrowser) "收起目录浏览" else "浏览宿主机目录", color = GhColors.Primary, fontSize = 12.sp)
                    }
                    val parentDir = if (showBrowser) computeParentDirectory(dir) else dir
                    if (showBrowser && parentDir != dir) {
                        TextButton(
                            onClick = {
                                dir = parentDir
                                onBrowseDirectory(selectedHostId, parentDir)
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text("上一级 ..", color = GhColors.TextSecondary, fontSize = 12.sp)
                        }
                    }
                }
                if (showBrowser) {
                    Surface(
                        color = GhColors.Bg,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, GhColors.Border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (isLoadingDirectory) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LowPowerSpinner(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                                    Text("正在读取目录...", fontSize = 11.5.sp, color = GhColors.TextSecondary)
                                }
                            } else if (!directoryError.isNullOrBlank()) {
                                Text(
                                    text = "读取失败: $directoryError",
                                    fontSize = 11.5.sp,
                                    color = GhColors.Red
                                )
                                if (historyDirs.isNotEmpty() || remoteProjects.isNotEmpty()) {
                                    Text(
                                        text = "可直接从上方「历史会话目录」或「宿主机项目」快捷选择",
                                        fontSize = 11.sp,
                                        color = GhColors.TextSecondary
                                    )
                                }
                            } else {
                                val dirs = directoryEntries.filter { it.isDirectory }.take(20)
                                if (dirs.isEmpty()) {
                                    Text("此目录下无子文件夹", fontSize = 11.5.sp, color = GhColors.TextSecondary)
                                } else {
                                    dirs.forEach { entry ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable {
                                                    val next = joinRemotePath(dir, entry.name)
                                                    dir = next
                                                    onBrowseDirectory(selectedHostId, next)
                                                }
                                                .padding(horizontal = 6.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Default.Folder, contentDescription = null, tint = GhColors.Yellow, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = entry.name,
                                                fontSize = 12.sp,
                                                color = GhColors.TextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                TextButton(
                    onClick = { showProjectManager = !showProjectManager },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        if (showProjectManager) "收起项目管理" else "管理宿主机项目（添加 / 克隆 / 移除）",
                        color = GhColors.Primary,
                        fontSize = 12.sp
                    )
                }
                if (showProjectManager) {
                    ProjectManagerPanel(
                        projects = remoteProjects,
                        currentDir = dir.trim(),
                        cloneUrl = cloneUrl,
                        onCloneUrlChange = { cloneUrl = it },
                        projectOperation = projectOperation,
                        onAddCurrentDir = { onAddProject(selectedHostId, dir.trim()) },
                        onClone = { onCloneProject(selectedHostId, cloneUrl.trim()) },
                        onRemove = { onRemoveProject(selectedHostId, it) }
                    )
                }
                if (dir.isNotBlank()) {
                    Text(
                        text = "会话位置",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = !useWorktree,
                            onClick = { useWorktree = false },
                            label = { Text("直接使用该目录", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = useWorktree,
                            onClick = { useWorktree = true },
                            label = { Text("新建 git worktree", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                        )
                    }
                    if (useWorktree) {
                        Text("将基于该目录当前分支新建 worktree，不影响原目录", fontSize = 11.sp, color = GhColors.TextSecondary)
                    } else if (isLoadingBranches || branchOptions.isNotEmpty()) {
                        Text(
                            text = "检出分支（会切换该目录的 HEAD）",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.TextSecondary
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = checkoutBranch == null,
                                onClick = { checkoutBranch = null },
                                label = { Text("不切换", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                            )
                            if (isLoadingBranches) {
                                LowPowerSpinner(modifier = Modifier.size(14.dp).align(Alignment.CenterVertically), strokeWidth = 2.dp, color = GhColors.Primary)
                            }
                            branchOptions.forEach { b ->
                                FilterChip(
                                    selected = checkoutBranch == b.value,
                                    onClick = { checkoutBranch = b.value },
                                    label = { Text(b.label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                        branchOptions.firstOrNull { it.value == checkoutBranch }?.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, fontSize = 11.sp, color = GhColors.TextSecondary)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("启用图像生成", style = MaterialTheme.typography.labelMedium, color = GhColors.TextSecondary)
                        Text("允许 Copilot 生成 / 编辑图片（创建后不可更改）", fontSize = 11.sp, color = GhColors.TextSecondary)
                    }
                    Switch(checked = imageGeneration, onCheckedChange = { imageGeneration = it })
                }
                Text(
                    text = "初始执行模式",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.TextSecondary
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    modes.forEach { (key, label) ->
                        FilterChip(
                            selected = selectedMode == key,
                            onClick = { selectedMode = key },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                        )
                    }
                }
                if (selectableModels.isNotEmpty()) {
                    val chosenModel = selectableModels.firstOrNull { it.id == selectedModelId }
                    Text(
                        text = "初始模型（不含 Auto）",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = selectedModelId == null,
                            onClick = {
                                selectedModelId = null
                                selectedEffort = null
                                selectedContextTier = null
                            },
                            label = { Text("宿主机默认", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                        )
                        selectableModels.forEach { model ->
                            FilterChip(
                                selected = selectedModelId == model.id,
                                onClick = {
                                    selectedModelId = model.id
                                    if (selectedEffort != null && selectedEffort !in model.reasoningEfforts) {
                                        selectedEffort = null
                                    }
                                    if (selectedContextTier != null && model.contextTiers.isNotEmpty() && selectedContextTier !in model.contextTiers) {
                                        selectedContextTier = null
                                    }
                                },
                                label = { Text(model.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                    if (chosenModel != null) {
                        val tierOptions = chosenModel.contextTiers.ifEmpty { listOf("default", "long_context") }
                        Text(
                            text = "上下文窗口 (contextTier)",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.TextSecondary
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = selectedContextTier == null,
                                onClick = { selectedContextTier = null },
                                label = { Text("默认", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                            )
                            tierOptions.forEach { tier ->
                                val tierLabel = when (tier) {
                                    "long_context" -> "长上下文 (1M)"
                                    "default" -> "标准 (200K)"
                                    else -> tier
                                }
                                FilterChip(
                                    selected = selectedContextTier == tier,
                                    onClick = { selectedContextTier = tier },
                                    label = { Text(tierLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                    }
                    if (chosenModel != null && chosenModel.reasoningEfforts.isNotEmpty()) {
                        Text(
                            text = "推理强度 (reasoningEffort)",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.TextSecondary
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = selectedEffort == null,
                                onClick = { selectedEffort = null },
                                label = { Text("默认", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                            )
                            chosenModel.reasoningEfforts.forEach { eff ->
                                FilterChip(
                                    selected = selectedEffort == eff,
                                    onClick = { selectedEffort = eff },
                                    label = { Text(eff, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        selectedHostId,
                        dir.trim(),
                        selectedMode,
                        selectedModelId,
                        selectedEffort,
                        selectedContextTier,
                        io.github.rinceyuan.pilot.data.CreateSessionExtras(
                            target = if (useWorktree && dir.isNotBlank()) "worktree" else "workspace",
                            // checkoutBranch switches the existing checkout's HEAD, so never combine it with a worktree.
                            checkoutBranch = checkoutBranch.takeIf { dir.isNotBlank() && !useWorktree },
                            imageGeneration = imageGeneration
                        )
                    )
                }
            ) {
                Text("创建并进入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = GhColors.TextSecondary)
            }
        }
    )
}

@Composable
private fun ProjectManagerPanel(
    projects: List<RemoteProjectInfo>,
    currentDir: String,
    cloneUrl: String,
    onCloneUrlChange: (String) -> Unit,
    projectOperation: String?,
    onAddCurrentDir: () -> Unit,
    onClone: () -> Unit,
    onRemove: (String) -> Unit
) {
    val busy = projectOperation != null
    Surface(
        color = GhColors.Bg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LowPowerSpinner(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                    Text("$projectOperation 中…", fontSize = 11.5.sp, color = GhColors.TextSecondary)
                }
            }
            if (projects.isEmpty()) {
                Text("宿主机还没有登记的项目", fontSize = 11.5.sp, color = GhColors.TextSecondary)
            }
            projects.forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, fontSize = 12.sp, color = GhColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(p.path, fontSize = 10.sp, color = GhColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { onRemove(p.id) }, enabled = !busy) {
                        Text("移除", color = GhColors.Red, fontSize = 12.sp)
                    }
                }
            }
            TextButton(
                onClick = onAddCurrentDir,
                enabled = !busy && currentDir.isNotBlank(),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    if (currentDir.isBlank()) "先在上方填写目录，再添加为项目" else "将当前目录添加为项目",
                    fontSize = 12.sp
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = cloneUrl,
                    onValueChange = onCloneUrlChange,
                    singleLine = true,
                    label = { Text("Git 仓库地址", fontSize = 11.sp) },
                    placeholder = { Text("https://github.com/owner/repo", fontSize = 11.sp) },
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onClone, enabled = !busy && cloneUrl.isNotBlank()) { Text("克隆") }
            }
        }
    }
}

private fun normalizeRemotePath(path: String): String {
    val raw = path.trim()
    val trimmed = when {
        raw.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> "\\\\" + raw.substring(8)
        raw.startsWith("//?/UNC/", ignoreCase = true) -> "\\\\" + raw.substring(8)
        raw.startsWith("\\\\?\\") -> raw.substring(4)
        raw.startsWith("//?/") -> raw.substring(4)
        else -> raw
    }
    val isWindowsDrive = trimmed.length >= 2 && trimmed[0].isLetter() && trimmed[1] == ':'
    return if (isWindowsDrive) trimmed.replace('/', '\\') else trimmed
}

private fun joinRemotePath(base: String, child: String): String {
    val normalized = normalizeRemotePath(base)
    val cleanBase = normalized.trimEnd('/', '\\')
    val sep = if (normalized.contains('\\') || (normalized.length >= 2 && normalized[1] == ':')) '\\' else '/'
    return if (cleanBase.isEmpty()) "/$child" else "$cleanBase$sep$child"
}

private fun computeParentDirectory(path: String): String {
    val normalized = normalizeRemotePath(path)
    val sep = if (normalized.contains('\\') || (normalized.length >= 2 && normalized[1] == ':')) '\\' else '/'
    val trimmed = normalized.trimEnd('/', '\\')
    val idx = trimmed.lastIndexOfAny(charArrayOf('/', '\\'))
    if (idx <= 0) return if (sep == '/') "/" else normalized
    val parent = trimmed.substring(0, idx)
    return if (parent.length == 2 && parent[1] == ':') "$parent\\" else parent
}

private fun parkedDurationLabel(minutes: Int): String =
    if (minutes >= 60 && minutes % 60 == 0) "${minutes / 60} 小时" else "$minutes 分钟"

@Composable
private fun ParkedConnectionSettingsDialog(
    limit: Int,
    minutes: Int,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var selLimit by remember { mutableStateOf(limit) }
    var selMinutes by remember { mutableStateOf(minutes) }
    val limitOptions = (listOf(2, 4, 6, 8) + limit).distinct().sorted()
    val minuteOptions = (listOf(5, 15, 30, 60) + minutes).distinct().sorted()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("宿主机连接暂存", color = GhColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "切换到其他宿主机时，把刚离开的宿主机的已认证连接保留一段时间；切回时直接复用，" +
                        "省去申请隧道、建立连接和加密认证（约 2.5–4.5 秒）。息屏休眠时会全部断开。",
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
                Text("暂存连接数", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    limitOptions.forEach { n ->
                        FilterChip(
                            selected = selLimit == n,
                            onClick = { selLimit = n },
                            label = { Text("$n 条") }
                        )
                    }
                }
                Text("最长暂存时间", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    minuteOptions.forEach { m ->
                        FilterChip(
                            selected = selMinutes == m,
                            onClick = { selMinutes = m },
                            label = { Text(parkedDurationLabel(m)) }
                        )
                    }
                }
                Text(
                    text = "默认：${io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_LIMIT} 条 · " +
                        "${parkedDurationLabel(io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_MINUTES)}（按实际使用记录回放选出）。" +
                        "每条暂存连接都会定时心跳，数量越多越耗电。",
                    style = MaterialTheme.typography.labelSmall,
                    color = GhColors.TextSecondary
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(selLimit, selMinutes) }) { Text("保存") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    selLimit = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_LIMIT
                    selMinutes = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PARKED_CONNECTION_MINUTES
                }) { Text("恢复默认", color = GhColors.TextSecondary) }
                TextButton(onClick = onDismiss) { Text("取消", color = GhColors.TextSecondary) }
            }
        }
    )
}

private fun eyeComfortSummary(c: EyeComfortConfig): String = when {
    !c.enabled -> "已关闭 · 打开后界面偏暖色，减少蓝光"
    !c.scheduled -> "强度${c.level.label} · 始终开启"
    else -> "强度${c.level.label} · 定时 ${formatMinuteOfDay(c.startMinute)}–${formatMinuteOfDay(c.endMinute)}"
}

/** The band runs an older band app than the one bundled in this APK. */
private fun bandAppOutdated(state: MainUiState): Boolean {
    val reported = state.bandAppVersion ?: return false
    val bundled = state.bundledBandAppVersion ?: return false
    return io.github.rinceyuan.pilot.wear.BandAppInstaller.isOutdated(reported, bundled)
}

private fun wearSummary(state: MainUiState): String {
    val w = state.wearState
    return when {
        !state.wearBridgeEnabled -> "已关闭"
        !w.miFitnessInstalled -> "需要小米运动健康"
        w.listening -> "已连接 ${w.nodeName.orEmpty()}".trim() + when {
            w.wearAppInstalled == false -> " · 手环未装 Pilot"
            bandAppOutdated(state) -> " · 手环应用可更新"
            else -> ""
        }
        w.permitted == false -> "待授权"
        else -> w.error ?: "未连接"
    }
}

@Composable
private fun WearSettingsDialog(
    state: MainUiState,
    onSetEnabled: (Boolean) -> Unit,
    onSetNotifyEnabled: (Boolean) -> Unit,
    onAuthorize: () -> Unit,
    onLaunchBandApp: () -> Unit,
    onInstallBandApp: () -> Unit,
    onTestNotify: () -> Unit,
    onDismiss: () -> Unit
) {
    val w = state.wearState
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("手环联动", color = GhColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "在小米手环上查看需要处理的会话，并发送「继续」、快捷短语、批准或停止。手环应用通过小米运动健康与 Pilot 通信，" +
                        "用「安装手环应用」经表盘自定义工具蓝牙安装。",
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("开启手环联动", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(checked = state.wearBridgeEnabled, onCheckedChange = onSetEnabled)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("手环单独提醒", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                        Text(
                            "手环应用没打开时，会话完成或等你处理也在手环上提醒；小米运动健康已转发 Pilot 通知时可关闭，避免重复",
                            style = MaterialTheme.typography.bodySmall,
                            color = GhColors.TextSecondary
                        )
                    }
                    Switch(checked = state.wearNotifyEnabled, enabled = state.wearBridgeEnabled, onCheckedChange = onSetNotifyEnabled)
                }
                if (state.wearBridgeEnabled) {
                    val context = androidx.compose.ui.platform.LocalContext.current
                    var notificationHidden by remember {
                        mutableStateOf(io.github.rinceyuan.pilot.service.BandLinkService.isNotificationHidden(context))
                    }
                    // Re-read when coming back from the system settings.
                    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                        notificationHidden = io.github.rinceyuan.pilot.service.BandLinkService.isNotificationHidden(context)
                        onPauseOrDispose { }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("后台连接通知", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                            Text(
                                if (notificationHidden) "已隐藏，后台连接照常保持"
                                else "保持连接需要一条常驻通知；Android 只允许在系统设置里关闭它，关闭后连接不受影响",
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.TextSecondary
                            )
                        }
                        TextButton(onClick = { io.github.rinceyuan.pilot.service.BandLinkService.openNotificationSettings(context) }) {
                            Text(if (notificationHidden) "设置" else "去隐藏", color = GhColors.Primary)
                        }
                    }
                }
                Text(
                    buildString {
                        append("小米运动健康：").append(if (w.miFitnessInstalled) "已安装" else "未安装").append('\n')
                        append("手环：").append(w.nodeName ?: "未连接").append('\n')
                        append("授权：").append(when (w.permitted) { true -> "已授权"; false -> "未授权"; null -> "未知" }).append('\n')
                        append("手环应用：").append(when (w.wearAppInstalled) { true -> "已安装"; false -> "未安装"; null -> "未知" })
                        state.bandAppVersion?.takeIf { w.wearAppInstalled != false }?.let { append(' ').append(it) }
                        state.bundledBandAppVersion?.let { append("（内置 ").append(it).append('）') }
                        append('\n')
                        append("消息通道：").append(if (w.listening) "已连接" else "未连接")
                        w.error?.takeIf { !w.listening }?.let { append("（").append(it).append("）") }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = state.wearBridgeEnabled, onClick = onAuthorize) { Text("授权 / 重连", color = GhColors.Primary) }
                    TextButton(enabled = state.wearBridgeEnabled, onClick = onLaunchBandApp) { Text("在手环上打开", color = GhColors.Primary) }
                    if (state.bundledBandAppVersion != null) {
                        val label = when {
                            w.wearAppInstalled == false -> "安装手环应用"
                            bandAppOutdated(state) -> "更新手环应用"
                            else -> "重装手环应用"
                        }
                        TextButton(onClick = onInstallBandApp) { Text(label, color = GhColors.Primary) }
                    }
                    TextButton(enabled = state.wearBridgeEnabled, onClick = onTestNotify) { Text("测试提醒", color = GhColors.Primary) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成", color = GhColors.Primary) } }
    )
}

@Composable
private fun EyeComfortSettingsDialog(
    config: EyeComfortConfig,
    onPreview: (EyeComfortConfig?) -> Unit,
    onSave: (EyeComfortConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var sel by remember { mutableStateOf(config) }
    var editingStart by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(sel) { onPreview(sel.takeIf { it != config }) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { onPreview(null) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("护眼模式（防蓝光）", color = GhColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "按色温压低界面的蓝光和部分绿光，整体偏暖橙，只影响 Pilot 自己；「强」接近系统夜间模式。" +
                        "调整时即时预览，点取消还原。配合调低屏幕亮度效果更好。",
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "开启护眼模式",
                        style = MaterialTheme.typography.labelLarge,
                        color = GhColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = sel.enabled, onCheckedChange = { sel = sel.copy(enabled = it) })
                }
                Text("强度", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EyeComfortLevel.entries.forEach { level ->
                        FilterChip(
                            selected = sel.level == level,
                            enabled = sel.enabled,
                            onClick = { sel = sel.copy(level = level) },
                            label = { Text("${level.label} ${level.kelvin}K") }
                        )
                    }
                }
                Text("生效时间", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !sel.scheduled,
                        enabled = sel.enabled,
                        onClick = { sel = sel.copy(scheduled = false) },
                        label = { Text("始终") }
                    )
                    FilterChip(
                        selected = sel.scheduled,
                        enabled = sel.enabled,
                        onClick = { sel = sel.copy(scheduled = true) },
                        label = { Text("定时") }
                    )
                }
                if (sel.scheduled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.OutlinedButton(
                            enabled = sel.enabled,
                            onClick = { editingStart = true }
                        ) { Text("开始 ${formatMinuteOfDay(sel.startMinute)}") }
                        androidx.compose.material3.OutlinedButton(
                            enabled = sel.enabled,
                            onClick = { editingStart = false }
                        ) { Text("结束 ${formatMinuteOfDay(sel.endMinute)}") }
                    }
                    val now = java.time.LocalTime.now()
                    val hint = when {
                        sel.startMinute == sel.endMinute -> "开始和结束相同，按全天生效。"
                        sel.startMinute > sel.endMinute -> "跨零点：到次日 ${formatMinuteOfDay(sel.endMinute)} 结束。"
                        else -> ""
                    } + if (sel.enabled && !sel.isActiveAt(now.hour * 60 + now.minute)) {
                        "现在不在时段内，保存后到 ${formatMinuteOfDay(sel.startMinute)} 自动开启。"
                    } else {
                        ""
                    }
                    if (hint.isNotEmpty()) {
                        Text(hint, style = MaterialTheme.typography.labelSmall, color = GhColors.TextSecondary)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(sel) }) { Text("保存") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { sel = EyeComfortConfig() }) { Text("恢复默认", color = GhColors.TextSecondary) }
                TextButton(onClick = onDismiss) { Text("取消", color = GhColors.TextSecondary) }
            }
        }
    )
    editingStart?.let { isStart ->
        EyeComfortTimePickerDialog(
            title = if (isStart) "开始时间" else "结束时间",
            initialMinute = if (isStart) sel.startMinute else sel.endMinute,
            onConfirm = { minute ->
                sel = if (isStart) sel.copy(startMinute = minute) else sel.copy(endMinute = minute)
                editingStart = null
            },
            onDismiss = { editingStart = null }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EyeComfortTimePickerDialog(
    title: String,
    initialMinute: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val pickerState = androidx.compose.material3.rememberTimePickerState(
        initialHour = initialMinute / 60,
        initialMinute = initialMinute % 60,
        is24Hour = true
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text(title, color = GhColors.TextPrimary) },
        text = { androidx.compose.material3.TimePicker(state = pickerState) },
        confirmButton = {
            Button(onClick = { onConfirm(pickerState.hour * 60 + pickerState.minute) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = GhColors.TextSecondary) }
        }
    )
}

@Composable
private fun PinnedAutoRefreshSettingsDialog(
    bgRefreshEnabled: Boolean,
    intervalMinutes: Int,
    prewarmEnabled: Boolean,
    prewarmWifiOnly: Boolean,
    pinnedCount: Int,
    lastBgRefreshAtMs: Long,
    onSave: (Boolean, Int, Boolean, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var selBgEnabled by remember { mutableStateOf(bgRefreshEnabled) }
    var selInterval by remember { mutableStateOf(intervalMinutes) }
    var selPrewarmEnabled by remember { mutableStateOf(prewarmEnabled) }
    var selWifiOnly by remember { mutableStateOf(prewarmWifiOnly) }
    val intervalOptions = (listOf(15, 30, 60) + intervalMinutes).distinct().sorted()
    val lastRefreshText = remember(lastBgRefreshAtMs) {
        if (lastBgRefreshAtMs <= 0L) {
            "尚未触发后台巡检"
        } else {
            val mins = ((System.currentTimeMillis() - lastBgRefreshAtMs).coerceAtLeast(0L) / 60_000L)
            when {
                mins < 1L -> "上次后台巡检：刚刚"
                mins < 60L -> "上次后台巡检：$mins 分钟前"
                mins < 24 * 60L -> "上次后台巡检：${mins / 60L} 小时前"
                else -> "上次后台巡检：${mins / (24 * 60L)} 天前"
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("置顶会话自动刷新", color = GhColors.TextPrimary) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("后台状态巡检", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                        Text(
                            "退后台或进程被杀后定期检查置顶会话状态，完成/待审批时推系统通知（仅拉轻量列表，电量非低时运行）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = GhColors.TextSecondary
                        )
                    }
                    Switch(checked = selBgEnabled, onCheckedChange = { selBgEnabled = it })
                }
                Text("巡检周期", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    intervalOptions.forEach { m ->
                        FilterChip(
                            selected = selInterval == m,
                            enabled = selBgEnabled,
                            onClick = { selInterval = m },
                            label = { Text("$m 分") }
                        )
                    }
                }
                HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("置顶内容静默预热", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                        Text(
                            "收到置顶会话更新时，后台仅做增量同步并更新本地加密缓存，点开会话秒看最新回复。",
                            style = MaterialTheme.typography.bodySmall,
                            color = GhColors.TextSecondary
                        )
                    }
                    Switch(checked = selPrewarmEnabled, onCheckedChange = { selPrewarmEnabled = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("仅 Wi-Fi 预热内容", style = MaterialTheme.typography.labelLarge, color = GhColors.TextPrimary)
                        Text(
                            "避免移动网络下同步置顶会话增量快照。",
                            style = MaterialTheme.typography.bodySmall,
                            color = GhColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = selWifiOnly,
                        enabled = selPrewarmEnabled,
                        onCheckedChange = { selWifiOnly = it }
                    )
                }
                Text(
                    text = if (pinnedCount == 0) {
                        "当前暂无置顶会话（置顶任意会话后自动启用）· $lastRefreshText"
                    } else {
                        "当前已置顶 $pinnedCount 个会话（最多跟踪 ${io.github.rinceyuan.pilot.data.TokenStore.MAX_PINNED_BG_SESSIONS} 个）· $lastRefreshText"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = GhColors.TextSecondary
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(selBgEnabled, selInterval, selPrewarmEnabled, selWifiOnly) }) {
                Text("保存")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    selBgEnabled = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PINNED_BG_REFRESH_ENABLED
                    selInterval = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PINNED_BG_REFRESH_INTERVAL_MINUTES
                    selPrewarmEnabled = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PINNED_PREWARM_ENABLED
                    selWifiOnly = io.github.rinceyuan.pilot.data.TokenStore.DEFAULT_PINNED_PREWARM_WIFI_ONLY
                }) { Text("恢复默认", color = GhColors.TextSecondary) }
                TextButton(onClick = onDismiss) { Text("取消", color = GhColors.TextSecondary) }
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountMenuBottomSheet(
    state: MainUiState,
    onOpenQuickPhrases: () -> Unit,
    onOpenParkingSettings: () -> Unit,
    onOpenEyeComfortSettings: () -> Unit,
    onOpenWearSettings: () -> Unit,
    onOpenPinnedRefreshSettings: () -> Unit,
    onClearLocalCache: () -> Unit,
    onExportDiagnosticLogs: () -> Unit,
    onSendDiagnosticLogsToHost: () -> Unit,
    onToggleSteerByDefault: () -> Unit,
    onToggleAutoDownloadHistoryOnMobile: () -> Unit,
    onToggleScreenOffHostKeepAlive: () -> Unit,
    onForceRefresh: () -> Unit,
    onRequestLogout: () -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val versionLabel = remember(ctx) {
        runCatching {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "v${info.versionName ?: "1.0"}"
        }.getOrDefault("v1.0")
    }
    val liveCount = state.sessions.count(state::isLiveSession)
    val onlineHostCount = state.onlineHosts.size

    @Suppress("DEPRECATION")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Account & Connection Summary Card
            Surface(
                color = GhColors.Bg,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, GhColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(GhColors.Primary.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = state.userLogin.firstOrNull()?.uppercaseChar()?.toString() ?: "P",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = GhColors.Primary
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.userLogin.isNotBlank()) "@${state.userLogin}" else "GitHub 账号",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = GhColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(3.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            state.isNetworkOffline -> GhColors.Red
                                            state.taskFeedConnected -> GhColors.Green
                                            else -> GhColors.Yellow
                                        }
                                    )
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = when {
                                    state.isNetworkOffline -> "离线 · 等待恢复网络"
                                    state.taskFeedConnected -> "实时推送已连接 · ${onlineHostCount} 台宿主机 · 在线 $liveCount / 共 ${state.sessions.size}"
                                    else -> "轮询同步 · ${onlineHostCount} 台宿主机 · 在线 $liveCount / 共 ${state.sessions.size}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = GhColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Settings & Utilities Group
            Surface(
                color = GhColors.Bg,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, GhColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    AccountMenuRow(
                        icon = Icons.Default.BatteryChargingFull,
                        iconTint = if (state.isBatteryOptimizationIgnored) GhColors.Green else GhColors.Yellow,
                        title = "后台保活与电池优化",
                        subtitle = if (state.isBatteryOptimizationIgnored) {
                            "已设为无限制，锁屏保持实时连接"
                        } else {
                            "未开启无限制 · 点击前往系统设置"
                        },
                        badgeText = if (state.isBatteryOptimizationIgnored) "已开启" else "建议开启",
                        badgeColor = if (state.isBatteryOptimizationIgnored) GhColors.Green else GhColors.Yellow,
                        onClick = {
                            val opened = runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }.isSuccess
                            if (!opened) {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", ctx.packageName, null)
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Notifications,
                        iconTint = GhColors.Primary,
                        title = "通知与灵动岛权限",
                        subtitle = "管理任务完成提醒、审批通知与锁屏展示",
                        onClick = {
                            val opened = runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }.isSuccess
                            if (!opened) {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", ctx.packageName, null)
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Bolt,
                        iconTint = GhColors.Primary,
                        title = "自定义快捷指令",
                        subtitle = "编辑聊天底部的快捷回复短语（当前 ${state.quickPhrases.size} 条）",
                        onClick = onOpenQuickPhrases
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.SwapHoriz,
                        iconTint = GhColors.Primary,
                        title = "执行中发送：" + if (state.steerByDefault) "插队优先" else "排队优先",
                        subtitle = if (state.steerByDefault) {
                            "默认插队，Copilot 在下一工具节点读取；点此改为排队。聊天里可单条切换"
                        } else {
                            "默认排队，当前轮次结束后发送；点此改为插队。聊天里可单条切换"
                        },
                        showChevron = false,
                        onClick = onToggleSteerByDefault
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.CloudDownload,
                        iconTint = GhColors.Primary,
                        title = "移动网络下载历史：" + if (state.autoDownloadHistoryOnMobile) "自动" else "点击后才下载",
                        subtitle = if (state.autoDownloadHistoryOnMobile) {
                            "移动网络下和 Wi-Fi 一样自动下载云端历史（长会话约 10 MB）；点此改为点击后才下载"
                        } else {
                            "移动网络下先显示缓存，云端历史点击后才下载（长会话约 10 MB）；点此改为自动下载"
                        },
                        showChevron = false,
                        onClick = onToggleAutoDownloadHistoryOnMobile
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.ScreenLockPortrait,
                        iconTint = GhColors.Primary,
                        title = "锁屏保持主机连接：" + if (state.screenOffHostKeepAlive) "开" else "关",
                        subtitle = if (state.screenOffHostKeepAlive) {
                            "锁屏后约每 12 分钟为最近用过的主机（最多 3 台）续一次连接，解锁后约 1 秒打开（流量很少，稍多耗电）；点此关闭"
                        } else {
                            "锁屏超过约 20 分钟后，首次打开需重新握手（5–7 秒）；点此开启"
                        },
                        showChevron = false,
                        onClick = onToggleScreenOffHostKeepAlive
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Cable,
                        iconTint = GhColors.Primary,
                        title = "宿主机连接暂存",
                        subtitle = "暂存 ${state.parkedConnectionLimit} 条 · 最长 ${parkedDurationLabel(state.parkedConnectionMinutes)}，切回宿主机免重连",
                        onClick = onOpenParkingSettings
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Nightlight,
                        iconTint = GhColors.Yellow,
                        title = "护眼模式（防蓝光）",
                        subtitle = eyeComfortSummary(state.eyeComfort),
                        onClick = onOpenEyeComfortSettings
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Watch,
                        iconTint = GhColors.Primary,
                        title = "手环联动",
                        subtitle = wearSummary(state),
                        onClick = onOpenWearSettings
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.PushPin,
                        iconTint = GhColors.Primary,
                        title = "置顶会话自动刷新",
                        subtitle = buildString {
                            append(
                                if (state.pinnedBgRefreshEnabled) {
                                    "后台巡检每 ${state.pinnedBgRefreshIntervalMinutes} 分"
                                } else {
                                    "后台巡检已关"
                                }
                            )
                            append(" · ")
                            append(
                                when {
                                    !state.pinnedPrewarmEnabled -> "内容预热已关"
                                    state.pinnedPrewarmWifiOnly -> "仅 Wi-Fi 增量预热"
                                    else -> "全网络增量预热"
                                }
                            )
                        },
                        onClick = onOpenPinnedRefreshSettings
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.SaveAlt,
                        iconTint = GhColors.Primary,
                        title = "导出诊断日志",
                        subtitle = "导出脱敏的连接/网络日志（不含对话内容）",
                        onClick = onExportDiagnosticLogs
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Computer,
                        iconTint = GhColors.Primary,
                        title = "发送诊断日志到电脑",
                        subtitle = "通过实时通道直接写到在线电脑的 pilot-diagnostics 文件夹",
                        onClick = onSendDiagnosticLogsToHost
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.CleaningServices,
                        iconTint = GhColors.TextSecondary,
                        title = "清理本地缓存并重新同步",
                        subtitle = "重置快照、超大历史标记与本地记录（保留登录态）",
                        onClick = onClearLocalCache
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Refresh,
                        iconTint = GhColors.TextSecondary,
                        title = "立即全量刷新宿主机与会话",
                        subtitle = "强制重新探测所有在线宿主机并同步列表",
                        onClick = onForceRefresh
                    )
                    HorizontalDivider(color = GhColors.Border.copy(alpha = 0.6f))
                    AccountMenuRow(
                        icon = Icons.Default.Info,
                        iconTint = GhColors.TextSecondary,
                        title = "关于 Pilot ($versionLabel)",
                        subtitle = "Token 已通过 Android Keystore (Tink AEAD) 加密保存",
                        showChevron = false,
                        onClick = null
                    )
                }
            }

            // Danger Zone: Logout
            Surface(
                color = GhColors.Red.copy(alpha = 0.10f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onRequestLogout)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Logout,
                        contentDescription = null,
                        tint = GhColors.Red,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "退出登录",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Red
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountMenuRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    badgeText: String? = null,
    badgeColor: Color = GhColors.Primary,
    showChevron: Boolean = true,
    onClick: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(19.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = GhColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!badgeText.isNullOrBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        color = badgeColor.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(5.dp)
                    ) {
                        Text(
                            text = badgeText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = GhColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showChevron && onClick != null) {
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = GhColors.TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

internal fun formatCompactDirectoryLabel(path: String): String {
    val clean = path.trim().trimEnd('/', '\\')
    if (clean.isEmpty()) return path
    val parts = clean.split('/', '\\').filter { it.isNotEmpty() }
    return when {
        parts.size <= 2 -> clean
        else -> "…/${parts[parts.size - 2]}/${parts.last()}"
    }
}

internal fun filterSelectableCreateModels(models: List<ModelOption>): List<ModelOption> =
    models.filterNot { it.id.equals("auto", ignoreCase = true) }
