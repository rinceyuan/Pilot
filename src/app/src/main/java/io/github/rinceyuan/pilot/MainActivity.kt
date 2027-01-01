package io.github.rinceyuan.pilot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.rinceyuan.pilot.service.CopilotIslandService
import io.github.rinceyuan.pilot.ui.AppScreen
import io.github.rinceyuan.pilot.ui.EyeComfortWindowFilter
import io.github.rinceyuan.pilot.ui.rememberActiveEyeComfortLevel
import io.github.rinceyuan.pilot.ui.PilotTheme
import io.github.rinceyuan.pilot.ui.LoginScreen
import io.github.rinceyuan.pilot.ui.MainViewModel
import io.github.rinceyuan.pilot.ui.SessionListScreen
import io.github.rinceyuan.pilot.ui.chat.ChatScreen

class MainActivity : ComponentActivity() {
    private val deepLinkSessionId = MutableStateFlow<String?>(null)

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Live status island gracefully activates once granted */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Reopened from Recents the task re-delivers the intent it was started with: an old notification's session.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            captureSessionDeepLink(intent)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            PilotTheme {
                // Process-wide (see PilotApplication): the band link must outlive this activity.
                val vm: MainViewModel = remember { (application as PilotApplication).mainViewModel() }
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val liveState by vm.liveState.collectAsStateWithLifecycle()
                val backgroundWaitLabel by vm.backgroundWaitLabel.collectAsStateWithLifecycle()
                val pendingTargetSessionId by deepLinkSessionId.collectAsStateWithLifecycle()
                val pendingImageStudioSessionId by deepLinkImageStudioSessionId.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current

                EyeComfortWindowFilter(rememberActiveEyeComfortLevel(uiState.eyeComfort, uiState.eyeComfortPreview))

                LaunchedEffect(pendingTargetSessionId) {
                    val targetId = pendingTargetSessionId
                    if (!targetId.isNullOrBlank()) {
                        deepLinkSessionId.value = null
                        vm.openSessionById(targetId)
                    }
                }

                LaunchedEffect(pendingImageStudioSessionId) {
                    val targetId = pendingImageStudioSessionId
                    if (!targetId.isNullOrBlank()) {
                        deepLinkImageStudioSessionId.value = null
                        vm.openImageStudio(targetId)
                    }
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> vm.onAppResumed()
                            Lifecycle.Event.ON_STOP -> vm.onAppBackgrounded()
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                LaunchedEffect(uiState.toastMessage) {
                    val msg = uiState.toastMessage
                    if (!msg.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        vm.clearToast()
                    }
                }

                uiState.workspaceGrantPrompt?.let { grant ->
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { vm.answerWorkspaceGrant(false) },
                        title = { androidx.compose.material3.Text("授权访问工作目录？") },
                        text = {
                            androidx.compose.material3.Text(
                                "宿主机尚未信任该目录，需要授予" + (if (grant.write) "读写" else "读取") +
                                    "权限后才能" + uiState.workspaceGrantPurpose.ifBlank { "在此创建会话" } + "：\n" +
                                    grant.uri.removePrefix("file:///")
                            )
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = { vm.answerWorkspaceGrant(true) }) {
                                androidx.compose.material3.Text("授权并继续")
                            }
                        },
                        dismissButton = {
                            androidx.compose.material3.TextButton(onClick = { vm.answerWorkspaceGrant(false) }) {
                                androidx.compose.material3.Text("取消")
                            }
                        }
                    )
                }

                androidx.compose.foundation.layout.Box(
                    modifier = androidx.compose.ui.Modifier.fillMaxSize()
                ) {
                    when (uiState.screen) {
                    AppScreen.LOGIN -> LoginScreen(
                        state = uiState,
                        onStartDeviceLogin = vm::startDeviceLogin,
                        onCancelDeviceLogin = vm::cancelDeviceLogin,
                        onManualTokenLogin = vm::loginWithManualToken
                    )

                    AppScreen.SESSIONS -> {
                        val exportLogLauncher = rememberLauncherForActivityResult(
                            contract = ActivityResultContracts.CreateDocument("text/plain")
                        ) { uri ->
                            if (uri != null) vm.exportDiagnosticLogsToUri(uri)
                        }
                        SessionListScreen(
                            state = uiState,
                            defaultDirectory = liveState.defaultDirectory,
                            defaultDirectoryHostId = vm.liveHostId(),
                            remoteProjects = liveState.remoteProjects,
                            availableModels = liveState.availableModels,
                            hostActiveSessionUris = liveState.hostActiveSessionUris,
                            onRefresh = { vm.refreshDashboard(forceHostDiscovery = true) },
                            onOpenImageStudio = { vm.openImageStudio() },
                            onSelectFilter = vm::setFilter,
                            onToggleHostFilter = vm::toggleHostFilter,
                            onRemoveOfflineHost = vm::removeOfflineHost,
                            onSetWearBridgeEnabled = vm::setWearBridgeEnabled,
                            onSetWearNotifyEnabled = vm::setWearNotifyEnabled,
                            onAuthorizeWear = vm::authorizeWear,
                            onLaunchBandApp = vm::launchBandApp,
                            onInstallBandApp = vm::installBandApp,
                            onTestBandNotify = vm::testBandNotify,
                            onOpenSession = vm::openSession,
                            onCreateSession = vm::createNewRemoteSession,
                            onLoadCheckoutBranches = vm::loadCheckoutBranches,
                            onAddProject = vm::addRemoteProject,
                            onCloneProject = vm::cloneRemoteProject,
                            onRemoveProject = vm::removeRemoteProject,
                            onTogglePin = vm::togglePinSession,
                            onArchiveSession = vm::archiveSession,
                            onDeleteSession = vm::deleteSession,
                            onDismissBatteryPrompt = vm::dismissBatteryPrompt,
                            onLoadRemoteProjects = vm::loadRemoteProjects,
                            onBrowseDirectory = vm::browseRemoteDirectory,
                            onClearDirectory = vm::clearDirectoryEntries,
                            onClearLocalCache = vm::clearLocalCache,
                            onSetParkedConnectionConfig = vm::setParkedConnectionConfig,
                            onSetEyeComfortConfig = vm::setEyeComfortConfig,
                            onPreviewEyeComfort = vm::previewEyeComfort,
                            onSetPinnedAutoRefreshConfig = vm::setPinnedAutoRefreshConfig,
                            onExportDiagnosticLogs = {
                                val stamp = java.time.format.DateTimeFormatter
                                    .ofPattern("yyyyMMdd-HHmmss")
                                    .withZone(java.time.ZoneId.systemDefault())
                                    .format(java.time.Instant.now())
                                exportLogLauncher.launch("pilot-diag-$stamp.log")
                            },
                            onSendDiagnosticLogsToHost = vm::sendDiagnosticLogsToHost,
                            onToggleSteerByDefault = { vm.setSteerByDefault(!uiState.steerByDefault) },
                            onToggleAutoDownloadHistoryOnMobile = { vm.setAutoDownloadHistoryOnMobile(!uiState.autoDownloadHistoryOnMobile) },
                onToggleScreenOffHostKeepAlive = { vm.setScreenOffHostKeepAlive(!uiState.screenOffHostKeepAlive) },
                            onAddQuickPhrase = vm::addQuickPhrase,
                            onRemoveQuickPhrase = vm::removeQuickPhrase,
                            onMoveQuickPhrase = vm::moveQuickPhrase,
                            onResetQuickPhrases = vm::resetQuickPhrases,
                            liveState = liveState,
                            onOpenAutomations = vm::openAutomations,
                            onCloseAutomations = vm::closeAutomations,
                            onRunAutomation = vm::runAutomationNow,
                            onToggleAutomation = vm::setAutomationEnabled,
                            onRemoveAutomation = vm::removeAutomation,
                            onLoadAutomationRuns = vm::loadAutomationRuns,
                            onCreateAutomation = vm::createAutomation,
                            onOpenAutomationSession = vm::openSessionByUri,
                            onOpenArchivedBrowser = vm::openArchivedBrowser,
                            onCloseArchivedBrowser = vm::closeArchivedBrowser,
                            onRestoreArchivedSession = vm::restoreArchivedSession,
                            onLogout = vm::logout
                        )
                    }

                    AppScreen.CHAT -> {
                        BackHandler(onBack = vm::backToSessions)
                        val imagePicker = rememberLauncherForActivityResult(
                            contract = ActivityResultContracts.GetContent()
                        ) { uri ->
                            if (uri != null) vm.addImageFromUri(uri)
                        }
                        val draftKey = uiState.activeSessionSummary?.id
                            ?: liveState.sessionUri?.removePrefix("ahp-session:/").orEmpty()
                        val onlineHostIds = uiState.onlineHosts.mapTo(HashSet()) { it.id }
                        val switchableLiveSessions = uiState.sessions.filter { s ->
                            s.isLiveCapable &&
                                (s.state == "in_progress" || s.state == "idle") &&
                                (s.environmentId in onlineHostIds)
                        }
                        ChatScreen(
                            liveState = liveState,
                            isNetworkOffline = uiState.isNetworkOffline,
                            inputText = uiState.draftFor(draftKey),
                            pendingImages = uiState.pendingImages,
                            quickPhrases = uiState.quickPhrases,
                            sessionPinnedPhrases = uiState.sessionQuickPhrases[draftKey].orEmpty(),
                            onAddSessionQuickPhrase = { phrase -> vm.addSessionQuickPhrase(draftKey, phrase) },
                            onRemoveSessionQuickPhrase = { phrase -> vm.removeSessionQuickPhrase(draftKey, phrase) },
                            onMoveSessionQuickPhrase = { phrase, delta -> vm.moveSessionQuickPhrase(draftKey, phrase, delta) },
                            hiddenLearnedPhrases = uiState.hiddenLearnedPhrases,
                            aiLearnedPhrases = uiState.aiLearnedQuickPhrases[draftKey],
                            onHideLearnedPhrase = vm::hideLearnedPhrase,
                            switchableSessions = switchableLiveSessions,
                            attentionSessions = uiState.attentionSessions,
                            hostNameForEnv = { envId -> uiState.hostShortNameFor(envId) },
                            completions = uiState.completions,
                            onInputTextChange = { text ->
                                vm.updateDraft(draftKey, text)
                                vm.updateCompletionsForInput(text)
                            },
                            onPickImage = { imagePicker.launch("image/*") },
                            onOpenImageStudio = { vm.openImageStudio() },
                            onRemovePendingImage = vm::removePendingImage,
                            onAddQuickPhrase = vm::addQuickPhrase,
                            onRemoveQuickPhrase = vm::removeQuickPhrase,
                            onMoveQuickPhrase = vm::moveQuickPhrase,
                            onResetQuickPhrases = vm::resetQuickPhrases,
                            onRefreshBackgroundStatus = {
                                vm.refreshBackgroundStatus()
                                vm.refreshCheckpoints()
                            },
                            onSwitchSession = { targetSession -> vm.openSession(targetSession) },
                            onRenameSession = vm::renameCurrentSession,
                            onReadCheckpoint = vm::readCheckpoint,
                            onApplyRemoteDraft = { vm.applyRemoteDraft(draftKey) },
                            onDismissRemoteDraft = vm::dismissRemoteDraft,
                            onDismissAutoTierFailure = vm::dismissAutoTierFailure,
                            onRejectPlanWithFeedback = vm::rejectPlanWithFeedback,
                            onApplyCompletion = { item -> vm.applyCompletion(draftKey, item) },
                            onBack = vm::backToSessions,
                            onReconnect = vm::reconnectActiveSession,
                            onSendReply = { msg, steer ->
                                vm.clearCompletions()
                                vm.sendReply(msg, steer)
                            },
                            steerByDefault = uiState.steerByDefault,
                            onCancelTurn = vm::cancelActiveTurn,
                            onResumeTurn = vm::resumeTurn,
                            onRetryTurnWithModel = vm::retryTurnWithModel,
                            onToggleApproveAll = vm::toggleApproveAll,
                            onCancelPendingMessage = vm::cancelPendingMessage,
                            onWithdrawPendingMessage = vm::withdrawPendingMessageToDraft,
                            backgroundWaitLabel = backgroundWaitLabel,
                            pcNotOpen = liveState.sessionUri?.let { it in uiState.pcNotOpenSessionUris } == true,
                            deferredSendText = uiState.deferredSend?.takeIf { it.sessionKey == draftKey }?.text,
                            onCancelDeferredSend = vm::cancelDeferredSend,
                            onReorderQueuedMessages = vm::reorderQueuedMessages,
                            onConfirmToolCall = vm::confirmToolCall,
                            onConfirmToolCallResult = vm::confirmToolCallResult,
                            onLoadFullToolOutput = vm::loadFullToolOutput,
                            onCompleteInputRequest = vm::completeInputRequest,
                            onRefreshPlan = vm::refreshSessionPlan,
                            onUpdatePlan = vm::updateSessionPlan,
                            onDeletePlan = vm::deleteSessionPlan,
                            onDismissSteeringConsumedNotice = vm::dismissSteeringConsumedNotice,
                            onOpenChangeset = { vm.openChangeset() },
                            onSelectChangeset = { uri, label -> vm.openChangeset(uri, label) },
                            onLoadChangesetFileDiff = vm::loadChangesetFileDiff,
                            onInvokeChangesetOperation = vm::invokeChangesetOperation,
                            onCloseChangeset = vm::closeChangeset,
                            onOpenRemoteFile = vm::openRemoteFile,
                            onDismissRemoteFile = vm::dismissRemoteFile,
                            onDismissError = vm::dismissError,
                            onDismissCompactionNotice = vm::dismissCompactionNotice,
                            onSelectModel = vm::selectModel,
                            onSelectReasoningEffort = vm::selectReasoningEffort,
                            onSelectContextTier = vm::selectContextTier,
                            onUpdateSessionMode = vm::updateSessionMode,
                            onUpdateApprovalMode = vm::updateApprovalMode,
                            onRepairSandbox = vm::repairSandbox,
                            onForceDisposeTerminal = vm::forceDisposeTerminal,
                            onSetMcpServerRunning = vm::setMcpServerRunning,
                            cloudSteerable = uiState.activeSessionSummary?.let { it.remoteSteerable == true && !it.taskId.isNullOrBlank() } == true && liveState.phase == io.github.rinceyuan.pilot.data.ConnectionPhase.READ_ONLY_HISTORY,
                            onAbortCloudTask = vm::abortCloudTask,
                            onCreateCloudPullRequest = vm::createCloudTaskPullRequest,
                            onSelectAutoTier = vm::selectAutoTier,
                            terminalAutomationActions = androidx.compose.runtime.remember(vm) {
                                io.github.rinceyuan.pilot.ui.chat.TerminalAutomationActions(
                                    refreshTerminals = vm::refreshHostTerminals,
                                    openTerminal = vm::openTerminal,
                                    closeTerminal = vm::closeTerminal,
                                    takeOverTerminal = vm::takeOverTerminal,
                                    sendTerminalInput = vm::sendTerminalInput,
                                    createTerminal = vm::createTerminal,
                                    disposeTerminal = vm::disposeTerminal,
                                    resizeTerminal = vm::resizeTerminal,
                                    openAutomations = vm::openAutomations,
                                    closeAutomations = vm::closeAutomations,
                                    runAutomation = vm::runAutomationNow,
                                    setAutomationEnabled = vm::setAutomationEnabled,
                                    removeAutomation = vm::removeAutomation,
                                    loadAutomationRuns = vm::loadAutomationRuns,
                                    createAutomation = vm::createAutomation
                                )
                            },
                            onDisposeSession = vm::disposeCurrentSession,
                            onClearSessionCache = vm::clearSessionCacheAndReload,
                            onCreateNewSessionOnSameHost = vm::createNewSessionOnActiveHost,
                            onHandoffStuckSession = vm::handoffStuckSessionToNewSession,
                            hostRestartStatus = uiState.hostRestartStatus,
                            onRestartHost = vm::restartCurrentHostToRecoverSession,
                            onLoadOlderTurns = vm::loadOlderTurns,
                            onLoadCloudHistory = vm::loadCloudHistory
                        )
                    }

                    AppScreen.IMAGE_STUDIO -> {
                        androidx.activity.compose.BackHandler { vm.closeImageStudio() }
                        io.github.rinceyuan.pilot.ui.image.ImageStudioScreen(
                            state = uiState.imageStudio,
                            canSendToActiveChat = uiState.activeSessionSummary != null,
                            activeChatTitle = uiState.activeSessionSummary?.displayTitle,
                            onBack = vm::closeImageStudio,
                            onNewSession = vm::createNewImageStudioSession,
                            onSelectSession = vm::selectImageStudioSession,
                            onDeleteSession = vm::deleteImageStudioSession,
                            onGenerateOrEdit = vm::generateOrEditStudioImage,
                            onPickReferenceUri = vm::setStudioReferenceFromUri,
                            onAddReferenceImage = { bytes, label -> vm.addStudioReferenceImage(bytes, label) },
                            onRemoveReferenceImage = vm::removeStudioReferenceImage,
                            onClearReference = vm::clearStudioReference,
                            onSaveToGallery = vm::saveStudioImageToGallery,
                            onAttachToActiveChat = vm::attachStudioImageToActiveChat
                        )
                    }
                    }
                    if (uiState.screen == AppScreen.SESSIONS || uiState.screen == AppScreen.CHAT) {
                        io.github.rinceyuan.pilot.ui.image.ImageStudioStatusBanner(
                            state = uiState.imageStudio,
                            onOpenStudio = { sid -> vm.openImageStudio(sid) },
                            onDismissUnread = vm::dismissImageStudioUnreadBanner,
                            modifier = androidx.compose.ui.Modifier
                                .align(androidx.compose.ui.Alignment.TopCenter)
                                .padding(top = 56.dp)
                        )
                    }
                }
            }
        }
    }

    private val deepLinkImageStudioSessionId = MutableStateFlow<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureSessionDeepLink(intent)
    }

    private fun captureSessionDeepLink(intent: Intent?) {
        val studioId = intent?.getStringExtra(EXTRA_OPEN_IMAGE_STUDIO_SESSION_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (studioId != null) {
            intent.removeExtra(EXTRA_OPEN_IMAGE_STUDIO_SESSION_ID)
            deepLinkImageStudioSessionId.value = studioId
            return
        }
        val sessionId = intent?.getStringExtra(CopilotIslandService.EXTRA_TARGET_SESSION_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return
        intent.removeExtra(CopilotIslandService.EXTRA_TARGET_SESSION_ID)
        deepLinkSessionId.value = sessionId
    }

    companion object {
        const val EXTRA_OPEN_IMAGE_STUDIO_SESSION_ID = "pilot_open_image_studio_session_id"
    }
}
