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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.rinceyuan.pilot.service.CopilotIslandService
import io.github.rinceyuan.pilot.ui.AppScreen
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
        if (savedInstanceState == null) {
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
                val vm: MainViewModel = viewModel()
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val liveState by vm.liveState.collectAsStateWithLifecycle()
                val pendingTargetSessionId by deepLinkSessionId.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current

                LaunchedEffect(pendingTargetSessionId) {
                    val targetId = pendingTargetSessionId
                    if (!targetId.isNullOrBlank()) {
                        deepLinkSessionId.value = null
                        vm.openSessionById(targetId)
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
                            remoteProjects = liveState.remoteProjects,
                            availableModels = liveState.availableModels,
                            hostActiveSessionUris = liveState.hostActiveSessionUris,
                            onRefresh = { vm.refreshDashboard(forceHostDiscovery = true) },
                            onSelectFilter = vm::setFilter,
                            onToggleHostFilter = vm::toggleHostFilter,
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
                            onExportDiagnosticLogs = {
                                val stamp = java.time.format.DateTimeFormatter
                                    .ofPattern("yyyyMMdd-HHmmss")
                                    .withZone(java.time.ZoneId.systemDefault())
                                    .format(java.time.Instant.now())
                                exportLogLauncher.launch("pilot-diag-$stamp.log")
                            },
                            onSendDiagnosticLogsToHost = vm::sendDiagnosticLogsToHost,
                            onToggleSteerByDefault = { vm.setSteerByDefault(!uiState.steerByDefault) },
                            onAddQuickPhrase = vm::addQuickPhrase,
                            onRemoveQuickPhrase = vm::removeQuickPhrase,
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
                            switchableSessions = switchableLiveSessions,
                            attentionSessions = uiState.attentionSessions,
                            hostNameForEnv = { envId -> uiState.hostShortNameFor(envId) },
                            completions = uiState.completions,
                            onInputTextChange = { text ->
                                vm.updateDraft(draftKey, text)
                                vm.updateCompletionsForInput(text)
                            },
                            onPickImage = { imagePicker.launch("image/*") },
                            onRemovePendingImage = vm::removePendingImage,
                            onAddQuickPhrase = vm::addQuickPhrase,
                            onRemoveQuickPhrase = vm::removeQuickPhrase,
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
                            onCreateNewSessionOnSameHost = vm::createNewSessionOnActiveHost,
                            onHandoffStuckSession = vm::handoffStuckSessionToNewSession,
                            hostRestartStatus = uiState.hostRestartStatus,
                            onRestartHost = vm::restartCurrentHostToRecoverSession,
                            onLoadOlderTurns = vm::loadOlderTurns,
                            onLoadCloudHistory = vm::loadCloudHistory
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureSessionDeepLink(intent)
    }

    private fun captureSessionDeepLink(intent: Intent?) {
        val sessionId = intent?.getStringExtra(CopilotIslandService.EXTRA_TARGET_SESSION_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return
        intent.removeExtra(CopilotIslandService.EXTRA_TARGET_SESSION_ID)
        deepLinkSessionId.value = sessionId
    }
}
