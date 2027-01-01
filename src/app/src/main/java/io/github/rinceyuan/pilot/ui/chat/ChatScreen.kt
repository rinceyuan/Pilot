package io.github.rinceyuan.pilot.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.core.net.toUri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rinceyuan.pilot.data.BackgroundWorkItem
import io.github.rinceyuan.pilot.data.ChangesetContent
import io.github.rinceyuan.pilot.data.ChangesetOperationInfo
import io.github.rinceyuan.pilot.data.ChangesetViewerState
import io.github.rinceyuan.pilot.data.ChatCompletionItem
import io.github.rinceyuan.pilot.data.ChatInputAnswerPayload
import io.github.rinceyuan.pilot.data.ChatInputRequest
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ConnectStepState
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.ConnectionProgress
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.PendingImageAttachment
import io.github.rinceyuan.pilot.data.RemoteFileContent
import io.github.rinceyuan.pilot.data.SessionPlanState
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.network.AhpExtrasParser
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.LiveSessionState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.ui.GhColors
import io.github.rinceyuan.pilot.ui.LowPowerSpinner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    liveState: LiveSessionState,
    isNetworkOffline: Boolean = false,
    inputText: String,
    pendingImages: List<PendingImageAttachment> = emptyList(),
    quickPhrases: List<String> = QuickReplyPhrases,
    sessionPinnedPhrases: List<String> = emptyList(),
    onAddSessionQuickPhrase: (String) -> Unit = {},
    onRemoveSessionQuickPhrase: (String) -> Unit = {},
    onMoveSessionQuickPhrase: (String, Int) -> Unit = { _, _ -> },
    hiddenLearnedPhrases: Set<String> = emptySet(),
    aiLearnedPhrases: List<String>? = null,
    onHideLearnedPhrase: (String) -> Unit = {},
    switchableSessions: List<SessionSummary> = emptyList(),
    attentionSessions: Map<String, SessionAttention> = emptyMap(),
    hostNameForEnv: (String?) -> String? = { null },
    completions: List<ChatCompletionItem> = emptyList(),
    onInputTextChange: (String) -> Unit,
    onPickImage: () -> Unit = {},
    onOpenImageStudio: () -> Unit = {},
    onRemovePendingImage: (String) -> Unit = {},
    onAddQuickPhrase: (String) -> Unit = {},
    onRemoveQuickPhrase: (String) -> Unit = {},
    onMoveQuickPhrase: (String, Int) -> Unit = { _, _ -> },
    onResetQuickPhrases: () -> Unit = {},
    onRefreshBackgroundStatus: () -> Unit = {},
    onSwitchSession: (SessionSummary) -> Unit = {},
    onRenameSession: (String) -> Unit = {},
    onReadCheckpoint: (Int) -> Unit = {},
    onApplyRemoteDraft: () -> Unit = {},
    onDismissRemoteDraft: () -> Unit = {},
    onDismissAutoTierFailure: () -> Unit = {},
    onRejectPlanWithFeedback: (String, String) -> Unit = { _, _ -> },
    onApplyCompletion: (ChatCompletionItem) -> Unit = {},
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onSendReply: (String, Boolean) -> Boolean,
    /** Default for a message sent while Copilot is running: steer (true) or queue; the chip flips one message. */
    steerByDefault: Boolean = true,
    onCancelTurn: () -> Unit,
    onResumeTurn: (String) -> Unit = {},
    onRetryTurnWithModel: (String, String) -> Unit = { _, _ -> },
    onToggleApproveAll: () -> Unit = {},
    onCancelPendingMessage: (String, String) -> Unit,
    onWithdrawPendingMessage: (String, String) -> Unit = { _, _ -> },
    /** Background work the open turn waits on (see MainViewModel.backgroundWaitLabel), or null. */
    backgroundWaitLabel: String? = null,
    /** This session was found not open on the PC: providers.json models are unavailable to it. */
    pcNotOpen: Boolean = false,
    /** A reply sent while connecting, held until the chat is connected. */
    deferredSendText: String? = null,
    onCancelDeferredSend: () -> Unit = {},
    onReorderQueuedMessages: (List<String>) -> Unit,
    onConfirmToolCall: (String, String, Boolean, String?, String?, String?) -> Unit,
    onConfirmToolCallResult: (String, String, Boolean) -> Unit,
    onLoadFullToolOutput: (String, String, String) -> Unit = { _, _, _ -> },
    onCompleteInputRequest: (String, String, Map<String, ChatInputAnswerPayload>) -> Unit,
    onRefreshPlan: () -> Unit,
    onUpdatePlan: (String) -> Unit = {},
    onDeletePlan: () -> Unit = {},
    onDismissSteeringConsumedNotice: () -> Unit = {},
    onOpenChangeset: () -> Unit = {},
    onSelectChangeset: (String, String) -> Unit = { _, _ -> },
    onLoadChangesetFileDiff: (String) -> Unit = {},
    onInvokeChangesetOperation: (String, String?) -> Unit = { _, _ -> },
    onCloseChangeset: () -> Unit = {},
    onOpenRemoteFile: (String) -> Unit = {},
    onDismissRemoteFile: () -> Unit = {},
    onDismissError: () -> Unit,
    onDismissCompactionNotice: () -> Unit,
    onSelectModel: (String?) -> Unit,
    onSelectReasoningEffort: (String?) -> Unit,
    onSelectContextTier: (String?) -> Unit = {},
    onUpdateSessionMode: (String) -> Unit,
    onUpdateApprovalMode: (String) -> Unit,
    onRepairSandbox: () -> Unit = {},
    onForceDisposeTerminal: (BackgroundWorkItem) -> Unit = {},
    onSetMcpServerRunning: (String, Boolean) -> Unit = { _, _ -> },
    cloudSteerable: Boolean = false,
    onAbortCloudTask: () -> Unit = {},
    onCreateCloudPullRequest: () -> Unit = {},
    terminalAutomationActions: TerminalAutomationActions = TerminalAutomationActions(),
    onSelectAutoTier: (String?) -> Unit = {},
    onDisposeSession: () -> Unit,
    onClearSessionCache: () -> Unit = {},
    onCreateNewSessionOnSameHost: () -> Unit = {},
    onHandoffStuckSession: () -> Unit = {},
    hostRestartStatus: String? = null,
    onRestartHost: () -> Unit = {},
    onLoadOlderTurns: () -> Unit = {},
    onLoadCloudHistory: () -> Unit = {}
) {
    // Session-scoped sheets / dialogs close when another session is opened (e.g. from a notification) while the
    // chat screen stays composed; a still-open "destroy session" dialog would otherwise target the new session.
    val sheetSessionKey = liveState.sessionUri
    var showModelSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showSessionSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showTerminalSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showAutomationSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showPlanSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showChangesetSheet by remember(sheetSessionKey) { mutableStateOf(false) }
    var showDisposeConfirm by remember(sheetSessionKey) { mutableStateOf(false) }
    var showRestartHostConfirm by remember(sheetSessionKey) { mutableStateOf(false) }
    // A turn whose reply is written out but stays open while background work runs: the CLI waits for that work
    // (an attached async shell) before ending it. 15 s of quiet keeps a pause between two steps from flashing it.
    val runningBackgroundWork = liveState.runningBackgroundWork
    val activeTurnForWait = liveState.turns.lastOrNull { it.isActive }
    val waitingOnBackgroundLabel = backgroundWaitLabel
    var showQuickPhrasesDialog by remember { mutableStateOf(false) }
    var showSessionSwitcherSheet by remember { mutableStateOf(false) }
    // Per chat: switching between two running chats kept the last one's steer / queue choice.
    var sendAsSteering by remember(sheetSessionKey, steerByDefault) { mutableStateOf(steerByDefault) }
    val haptic = LocalHapticFeedback.current
    // Bumped on every successful send so the transcript re-attaches to the bottom and shows the new message
    var sendTick by remember { mutableIntStateOf(0) }
    val hapticSendReply: (String, Boolean) -> Boolean = { msg, steer ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onSendReply(msg, steer).also { if (it) sendTick++ }
    }
    val hapticCancelTurn: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onCancelTurn()
    }
    val hapticToggleApproveAll: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onToggleApproveAll()
    }
    val hapticConfirmToolCall: (String, String, Boolean, String?, String?, String?) -> Unit = { tId, cId, approved, optId, edited, sugg ->
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onConfirmToolCall(tId, cId, approved, optId, edited, sugg)
    }
    // Windowed history pagination: render only the latest turns initially, load older on scroll-to-top
    val initialWindow = 8
    val loadStep = 12
    val sessionKey = liveState.sessionUri ?: liveState.sessionTitle
    val listState = remember(sessionKey) { LazyListState() }
    val uiScope = rememberCoroutineScope()
    var visibleCount by remember(sessionKey) { mutableIntStateOf(initialWindow) }
    var didInitialJump by remember(sessionKey) { mutableStateOf(false) }
    var userHasDragged by remember(sessionKey) { mutableStateOf(false) }
    // Follow streaming output only while the user hasn't dragged away from the bottom. A running turn is a
    // single very tall item, so "last item visible" cannot tell whether the user is reading further up.
    var followBottom by remember(sessionKey) { mutableStateOf(true) }
    var hasNewWhileAway by remember(sessionKey) { mutableStateOf(false) }
    var userGestureScroll by remember(sessionKey) { mutableStateOf(false) }
    val lastSeenTotalTurns = remember(sessionKey) { intArrayOf(-1) }
    var pendingAnchorIndex by remember(sessionKey) { mutableStateOf<Int?>(null) }

    // Internal turns (`copilot.visibility == "internal"`, e.g. autopilot's injected "continue") hide only their
    // injected prompt: hiding the whole turn hid all of Copilot's work in it, leaving just "Copilot 正在执行".
    val displayTurns = remember(liveState.turns) {
        liveState.turns.filterNot { it.isInternal && it.parts.isEmpty() && !it.isActive }
    }
    val totalTurns = displayTurns.size
    val hiddenCount = (totalTurns - visibleCount).coerceAtLeast(0)
    val hasRemoteOlder = !liveState.turnsNextCursor.isNullOrBlank()
    // A live-only chat whose cloud history is still downloading, or failed to: say so above the live turns.
    val cloudHistoryPending = !hasRemoteOlder &&
        (liveState.historyBackfillMissing || liveState.isLoadingOlderTurns || liveState.cloudHistoryOnDemand)
    val hasOlderHeader = hiddenCount > 0 || hasRemoteOlder || cloudHistoryPending
    val visibleTurns = remember(displayTurns, visibleCount) {
        if (totalTurns <= visibleCount) displayTurns
        else displayTurns.subList(totalTurns - visibleCount, totalTurns)
    }

    val cloudLag = liveState.cloudHistoryLag?.takeIf { it.chatUri == liveState.chatUri }
    // A chat whose last cloud download added nothing: a second tap confirms downloading it again.
    var cloudLoadArmed by remember(cloudLag) { mutableStateOf(false) }
    LaunchedEffect(cloudLoadArmed) {
        if (cloudLoadArmed) {
            delay(6_000L)
            cloudLoadArmed = false
        }
    }

    fun loadMoreOlder() {
        if (hiddenCount > 0) {
            val toAdd = minOf(loadStep, hiddenCount)
            val remainingAfter = hiddenCount - toAdd
            // The header row stays whenever it shows (hasOlderHeader), cloud history pending included.
            pendingAnchorIndex = if (remainingAfter > 0 || hasRemoteOlder || cloudHistoryPending) toAdd + 1 else toAdd
            visibleCount += toAdd
        } else if (hasRemoteOlder && !liveState.isLoadingOlderTurns) {
            visibleCount += 20
            onLoadOlderTurns()
        } else if ((liveState.historyBackfillMissing || liveState.cloudHistoryOnDemand) && !liveState.isLoadingOlderTurns) {
            if (cloudLag != null && !liveState.historyBackfillMissing && !cloudLoadArmed) {
                cloudLoadArmed = true
            } else {
                cloudLoadArmed = false
                onLoadCloudHistory()
            }
        }
    }

    val lastTurnPartCount = displayTurns.lastOrNull()?.parts?.size ?: 0
    val lastTurnContentLen = displayTurns.lastOrNull()?.parts?.sumOf {
        when (it) {
            is ChatPart.Markdown -> it.content.length
            is ChatPart.Reasoning -> it.content.length
            is ChatPart.ToolCall -> it.output.length
            is ChatPart.InputRequest -> it.request.questions.size
        }
    } ?: 0

    // Keep viewport anchored after prepending older turns
    LaunchedEffect(visibleTurns.size, pendingAnchorIndex) {
        val anchor = pendingAnchorIndex
        if (anchor != null && visibleTurns.isNotEmpty()) {
            val clamped = anchor.coerceIn(0, visibleTurns.size)
            listState.scrollToItem(index = clamped)
            pendingAnchorIndex = null
        }
    }

    // Instant jump to newest message bottom on first load; only follow streaming when already near bottom
    LaunchedEffect(sessionKey, totalTurns, lastTurnPartCount, lastTurnContentLen) {
        if (visibleTurns.isEmpty() || pendingAnchorIndex != null) return@LaunchedEffect
        // Last item in LazyColumn is the bottom_anchor sentinel so tall turns still scroll all the way to the bottom
        val bottomAnchorIndex = (if (hasOlderHeader) 1 else 0) + visibleTurns.size
        if (!didInitialJump) {
            // Wait one frame when LazyColumn has not measured items yet so scrollToItem reliably lands on bottom_anchor
            if (listState.layoutInfo.totalItemsCount == 0) {
                withFrameNanos { }
            }
            listState.scrollToItem(bottomAnchorIndex)
            didInitialJump = true
        } else if (followBottom) {
            if (!listState.isScrollInProgress) {
                listState.scrollToItem(bottomAnchorIndex)
            }
        } else if (totalTurns - lastSeenTotalTurns[0] in 0..1) {
            // A jump of several turns is a history merge, not new output
            hasNewWhileAway = true
        }
        lastSeenTotalTurns[0] = totalTurns
    }

    LaunchedEffect(sendTick) {
        if (sendTick == 0) return@LaunchedEffect
        followBottom = true
        hasNewWhileAway = false
        val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
        listState.scrollToItem(target)
    }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                followBottom = false
                userGestureScroll = true
            }
        }
    }
    // Re-attach only when the user's own drag/fling settles at the very bottom. History merges and other
    // layout changes can momentarily report "cannot scroll forward" and must not yank the reader back down.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && userGestureScroll) {
                userGestureScroll = false
                if (!listState.canScrollForward) {
                    followBottom = true
                    hasNewWhileAway = false
                }
            }
        }
    }

    // Auto-dismiss post-compaction notice after 8 seconds so it stays unobtrusive
    LaunchedEffect(liveState.compaction.summaryNotice) {
        if (!liveState.compaction.summaryNotice.isNullOrBlank()) {
            delay(8_000L)
            onDismissCompactionNotice()
        }
    }
    LaunchedEffect(liveState.steeringConsumedNotice) {
        if (!liveState.steeringConsumedNotice.isNullOrBlank()) {
            delay(4_500L)
            onDismissSteeringConsumedNotice()
        }
    }

    // Track user drag and auto-load older turns when scrolled to the very top
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            userHasDragged = true
        } else if (didInitialJump && userHasDragged && hiddenCount > 0 && listState.firstVisibleItemIndex == 0) {
            loadMoreOlder()
        }
    }

    if (showModelSheet) {
        ModelPickerBottomSheet(
            liveState = liveState,
            onSelectModel = onSelectModel,
            onSelectEffort = onSelectReasoningEffort,
            onSelectContextTier = onSelectContextTier,
            onDismiss = { showModelSheet = false }
        )
    }

    if (showSessionSheet) {
        LaunchedEffect(Unit) {
            onRefreshBackgroundStatus()
        }
        SessionControlBottomSheet(
            liveState = liveState,
            onUpdateMode = onUpdateSessionMode,
            onUpdateApprovalMode = onUpdateApprovalMode,
            onRefreshBackgroundStatus = onRefreshBackgroundStatus,
            onRenameSession = onRenameSession,
            onReadCheckpoint = onReadCheckpoint,
            onRepairSandbox = onRepairSandbox,
            onForceDisposeTerminal = onForceDisposeTerminal,
            onSetMcpServerRunning = onSetMcpServerRunning,
            onSelectAutoTier = onSelectAutoTier,
            onOpenTerminals = {
                showSessionSheet = false
                showTerminalSheet = true
            },
            onOpenTaskOutput = { uri, title ->
                showSessionSheet = false
                showTerminalSheet = true
                terminalAutomationActions.openTerminal(uri, title)
            },
            onOpenAutomations = {
                showSessionSheet = false
                showAutomationSheet = true
            },
            onOpenChangeset = {
                showSessionSheet = false
                showChangesetSheet = true
                onOpenChangeset()
            },
            onRequestRestartHost = {
                showSessionSheet = false
                showRestartHostConfirm = true
            },
            onClearSessionCache = {
                showSessionSheet = false
                onClearSessionCache()
            },
            onRequestDispose = {
                showSessionSheet = false
                showDisposeConfirm = true
            },
            onDismiss = { showSessionSheet = false }
        )
    }

    if (showTerminalSheet) {
        val a = terminalAutomationActions
        TerminalBottomSheet(
            liveState = liveState,
            onRefreshList = a.refreshTerminals,
            onOpenTerminal = a.openTerminal,
            onCloseTerminal = a.closeTerminal,
            onSendInput = a.sendTerminalInput,
            onTakeOver = a.takeOverTerminal,
            onCreateTerminal = a.createTerminal,
            onDisposeTerminal = a.disposeTerminal,
            onResizeTerminal = a.resizeTerminal,
            onDismiss = { showTerminalSheet = false }
        )
    }

    if (showAutomationSheet) {
        val a = terminalAutomationActions
        AutomationBottomSheet(
            liveState = liveState,
            onOpen = a.openAutomations,
            onClose = a.closeAutomations,
            onRun = a.runAutomation,
            onToggleEnabled = a.setAutomationEnabled,
            onRemove = a.removeAutomation,
            onLoadRuns = a.loadAutomationRuns,
            onCreate = a.createAutomation,
            onDismiss = { showAutomationSheet = false }
        )
    }

    // The session this chat was switched from (Alt+Tab style): a chip switches back, and back again.
    var previousSessionId by remember { mutableStateOf<String?>(null) }
    val currentSessionId = switchableSessions.firstOrNull { s ->
        val curUri = liveState.sessionUri
        !curUri.isNullOrBlank() && (s.ahpResourceUri == curUri || curUri.endsWith("/${s.id}"))
    }?.id
    val previousSession = previousSessionId?.takeIf { it != currentSessionId }
        ?.let { id -> switchableSessions.firstOrNull { it.id == id } }
    val switchFromChat: (SessionSummary) -> Unit = { target ->
        if (target.id != currentSessionId) {
            currentSessionId?.let { previousSessionId = it }
            onSwitchSession(target)
        }
    }

    if (showSessionSwitcherSheet) {
        QuickSessionSwitcherBottomSheet(
            sessions = switchableSessions,
            currentSessionUri = liveState.sessionUri,
            attentionSessions = attentionSessions,
            hostNameForEnv = hostNameForEnv,
            onSelectSession = { target ->
                showSessionSwitcherSheet = false
                switchFromChat(target)
            },
            onDismiss = { showSessionSwitcherSheet = false }
        )
    }

    if (showChangesetSheet) {
        ChangesetBottomSheet(
            viewerState = liveState.changesetViewer,
            availableChangesets = liveState.changesets,
            summaryChanges = liveState.changes,
            onSelectChangeset = { descriptor ->
                onSelectChangeset(descriptor.uriTemplate, descriptor.label)
            },
            onRefresh = {
                val activeUri = liveState.changesetViewer.uri
                val activeLabel = liveState.changesetViewer.label
                if (!activeUri.isNullOrBlank()) {
                    onSelectChangeset(activeUri, activeLabel)
                } else {
                    onOpenChangeset()
                }
            },
            onLoadFileDiff = onLoadChangesetFileDiff,
            onOpenFullFile = onOpenRemoteFile,
            onInvokeOperation = onInvokeChangesetOperation,
            onDismiss = {
                showChangesetSheet = false
                onCloseChangeset()
            }
        )
    }

    liveState.remoteFilePreview?.let { fileContent ->
        RemoteFilePreviewDialog(
            fileContent = fileContent,
            onDismiss = onDismissRemoteFile
        )
    }

    if (showPlanSheet) {
        LaunchedEffect(Unit) {
            onRefreshPlan()
        }
        PlanBottomSheet(
            planState = liveState.planState,
            onRefresh = onRefreshPlan,
            onUpdatePlan = onUpdatePlan,
            onDeletePlan = onDeletePlan,
            onDismiss = { showPlanSheet = false }
        )
    }

    // Learned phrases come from the user's own messages only: keyed on the turn list, this re-ran for every streamed
    // delta (~0.7 MB of garbage and 1 ms each in a long chat).
    val userTexts = liveState.turns.map { it.userText }
    val resolvedQuickPhrases = remember(
        userTexts,
        quickPhrases,
        sessionPinnedPhrases,
        hiddenLearnedPhrases,
        aiLearnedPhrases
    ) {
        SessionQuickPhrases.resolve(
            turns = liveState.turns,
            globalPhrases = quickPhrases,
            sessionPinnedPhrases = sessionPinnedPhrases,
            hiddenLearned = hiddenLearnedPhrases,
            aiRefinedLearned = aiLearnedPhrases
        )
    }

    if (showQuickPhrasesDialog) {
        ManageQuickPhrasesDialog(
            phrases = quickPhrases,
            onAdd = onAddQuickPhrase,
            onRemove = onRemoveQuickPhrase,
            onReset = onResetQuickPhrases,
            onDismiss = { showQuickPhrasesDialog = false },
            onMove = onMoveQuickPhrase,
            sessionPinnedPhrases = sessionPinnedPhrases,
            onAddSessionPhrase = onAddSessionQuickPhrase,
            onRemoveSessionPhrase = onRemoveSessionQuickPhrase,
            onMoveSessionPhrase = onMoveSessionQuickPhrase,
            learnedPhrases = resolvedQuickPhrases.filter { it.source == QuickPhraseSource.AUTO_LEARNED }.map { it.text },
            onHideLearnedPhrase = onHideLearnedPhrase
        )
    }

    if (showDisposeConfirm) {
        AlertDialog(
            onDismissRequest = { showDisposeConfirm = false },
            containerColor = GhColors.Surface,
            title = { Text("确认销毁远程会话？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    text = "这会通知宿主机结束当前会话进程（disposeSession），正在执行的任务将中止。历史记录仍保留在云端。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDisposeConfirm = false
                        onDisposeSession()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Red)
                ) {
                    Text("确认销毁")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisposeConfirm = false }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    if (showRestartHostConfirm) {
        val currentSessionId = liveState.sessionUri?.removePrefix("ahp-session:/")
        val currentEnvId = switchableSessions.firstOrNull { it.id == currentSessionId }?.environmentId
        val hostLabel = currentEnvId
            ?.let(hostNameForEnv)
            ?.takeIf { it.isNotBlank() }
            ?: "当前宿主机"
        val otherActiveOnSameHost = if (currentEnvId != null) {
            switchableSessions.count { s ->
                s.id != currentSessionId && s.environmentId == currentEnvId && s.state == "in_progress"
            }
        } else 0
        val backgroundNote = if (runningBackgroundWork.isNotEmpty()) {
            "⚠ 本会话还有 ${runningBackgroundWork.size} 个后台任务在运行（${runningBackgroundWork.first().label.take(40)}），" +
                "重启会结束它们。若只是在等它完成，不需要重启。\n\n"
        } else ""
        val impactNote = backgroundNote + if (otherActiveOnSameHost > 0) {
            "⚠ 注意：「$hostLabel」上当前还有 $otherActiveOnSameHost 个其他运行中的会话，重启会中断它们正在生成的轮次（不丢历史，不影响其他宿主机）。"
        } else {
            "当前未检测到「$hostLabel」上有其他正在运行的会话。重启不影响其他宿主机，也不丢历史。"
        }
        AlertDialog(
            onDismissRequest = { showRestartHostConfirm = false },
            containerColor = GhColors.Surface,
            title = { Text("重启宿主机以恢复原会话？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    text = "将在「$hostLabel」上重启 Copilot CLI 托管进程并自动重连当前原会话（不新建会话）。\n\n$impactNote",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRestartHostConfirm = false
                        onRestartHost()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Yellow, contentColor = GhColors.Bg)
                ) {
                    Text("确认重启")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartHostConfirm = false }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    val statusText = when {
        isNetworkOffline && liveState.phase != ConnectionPhase.READ_ONLY_HISTORY -> "网络已断开"
        liveState.phase == ConnectionPhase.CONNECTED && !liveState.projectionStoppedReason.isNullOrBlank() -> "同步已停止"
        liveState.phase == ConnectionPhase.CONNECTED -> "实时已连接"
        liveState.phase == ConnectionPhase.CONNECTING -> liveState.connectionProgress.activeStep?.label ?: "连接中..."
        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY && liveState.errorMessage?.contains("32MB") == true -> "云端只读"
        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY -> "历史只读"
        liveState.phase == ConnectionPhase.ERROR -> "连接异常"
        else -> "未连接"
    }
    val statusColor = when {
        isNetworkOffline && liveState.phase != ConnectionPhase.READ_ONLY_HISTORY -> GhColors.Red
        liveState.phase == ConnectionPhase.CONNECTED && !liveState.projectionStoppedReason.isNullOrBlank() -> GhColors.Yellow
        liveState.phase == ConnectionPhase.CONNECTED -> GhColors.Green
        liveState.phase == ConnectionPhase.CONNECTING -> GhColors.Yellow
        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY && liveState.errorMessage?.contains("32MB") == true -> GhColors.Yellow
        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY -> GhColors.TextSecondary
        liveState.phase == ConnectionPhase.ERROR -> GhColors.Red
        else -> GhColors.TextSecondary
    }
    val isLiveConnected = liveState.phase == ConnectionPhase.CONNECTED
    val hasActiveTurn = liveState.activeTurnId != null
    val otherSessionAttentions = remember(switchableSessions, attentionSessions, liveState.sessionUri) {
        val curUri = liveState.sessionUri
        switchableSessions.mapNotNull { s ->
            val isCurrent = !curUri.isNullOrBlank() &&
                (s.ahpResourceUri == curUri || curUri.endsWith("/${s.id}"))
            if (isCurrent) null else attentionSessions[s.id]?.let { s to it }
        }
    }
    val otherNeedsCount = otherSessionAttentions.count { it.second == SessionAttention.NEEDS_ATTENTION }
    val otherUnreadCount = otherSessionAttentions.size - otherNeedsCount
    // Tapping the badge goes straight to the most urgent one: 待办 first, then the newest 未读.
    val nextAttentionSession = remember(otherSessionAttentions) {
        otherSessionAttentions
            .sortedWith(
                compareBy<Pair<SessionSummary, SessionAttention>> { if (it.second == SessionAttention.NEEDS_ATTENTION) 0 else 1 }
                    .thenByDescending { it.first.lastUpdatedAt.orEmpty() }
            )
            .firstOrNull()?.first
    }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Cloud tasks are read-only history but accept text follow-ups through the steer API.
    val canSend = isLiveConnected || cloudSteerable
    // While connecting one reply can be sent ahead; it goes out once connected (see MainViewModel.sendReply).
    val canDeferSend = liveState.phase == ConnectionPhase.CONNECTING && !isNetworkOffline && deferredSendText == null
    val canSubmit = canSend || canDeferSend
    val canEditInput = liveState.phase != ConnectionPhase.READ_ONLY_HISTORY || cloudSteerable
    val onQuickPhrase: (String) -> Unit = { phrase ->
        if (phrase == "暂停" && canSend && hasActiveTurn) {
            hapticCancelTurn()
        } else if (canSubmit && !hasActiveTurn) {
            if (!hapticSendReply(phrase, false)) {
                onInputTextChange(if (inputText.isBlank()) phrase else "$inputText$phrase")
            }
        } else {
            onInputTextChange(if (inputText.isBlank()) phrase else "$inputText $phrase")
        }
    }
    val onQuickPhraseAction: (ResolvedQuickPhrase, QuickPhraseAction) -> Unit = { p, action ->
        val pinned = p.source == QuickPhraseSource.SESSION_PINNED
        when (action) {
            QuickPhraseAction.PIN -> onAddSessionQuickPhrase(p.text)
            QuickPhraseAction.MOVE_BACK -> if (pinned) onMoveSessionQuickPhrase(p.text, -1) else onMoveQuickPhrase(p.text, -1)
            QuickPhraseAction.MOVE_FORWARD -> if (pinned) onMoveSessionQuickPhrase(p.text, 1) else onMoveQuickPhrase(p.text, 1)
            QuickPhraseAction.REMOVE -> if (pinned) onRemoveSessionQuickPhrase(p.text) else onRemoveQuickPhrase(p.text)
            QuickPhraseAction.HIDE -> onHideLearnedPhrase(p.text)
        }
    }
    // Landscape: the quick phrases sit in a column at the side of the chat, on the side away from a 3-button
    // navigation bar (it moves to the left or right edge depending on which way the phone is turned).
    val sideDensity = LocalDensity.current
    val sideLayoutDir = LocalLayoutDirection.current
    val navOnRight = WindowInsets.navigationBars.getRight(sideDensity, sideLayoutDir) > 0
    val navOnLeft = WindowInsets.navigationBars.getLeft(sideDensity, sideLayoutDir) > 0
    val quickSideOnLeft = navOnRight && !navOnLeft
    val showQuickSide = isLandscape && canEditInput
    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    val horizontalSafeInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)

    Scaffold(
        containerColor = GhColors.Bg,
        contentWindowInsets = if (isLandscape) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        topBar = {
            Surface(
                color = GhColors.Surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isLandscape) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .windowInsetsPadding(horizontalSafeInsets)
                                .height(36.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onBack),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "返回会话列表",
                                    tint = GhColors.TextPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                            )
                            Spacer(Modifier.width(6.dp))
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = switchableSessions.size > 1) {
                                        showSessionSwitcherSheet = true
                                    }
                                    .padding(horizontal = 2.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = liveState.sessionTitle.ifBlank { "Copilot 会话" },
                                    fontSize = 13.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (switchableSessions.size > 1) {
                                    Icon(
                                        imageVector = Icons.Default.ExpandMore,
                                        contentDescription = "快速切换在线会话",
                                        tint = GhColors.TextSecondary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                                if (otherNeedsCount + otherUnreadCount > 0) {
                                    Spacer(Modifier.width(4.dp))
                                    OtherAttentionBadge(
                                        needsCount = otherNeedsCount,
                                        unreadCount = otherUnreadCount,
                                        onClick = { nextAttentionSession?.let(switchFromChat) },
                                        onLongClick = { showSessionSwitcherSheet = true }
                                    )
                                }
                                previousSession?.let { prev ->
                                    Spacer(Modifier.width(4.dp))
                                    BackToPreviousChip(title = prev.displayTitle, onClick = { switchFromChat(prev) })
                                }
                            }
                            if (isLiveConnected) {
                                Spacer(Modifier.width(6.dp))
                                LiveStatusPills(
                                    liveState = liveState,
                                    onClickModel = { showModelSheet = true },
                                    onClickSessionInfo = { showSessionSheet = true },
                                    onClickApproveAll = hapticToggleApproveAll,
                                    onClickPlan = { showPlanSheet = true },
                                    onClickChanges = {
                                        showChangesetSheet = true
                                        onOpenChangeset()
                                    },
                                    compact = true,
                                    modifier = Modifier.horizontalScroll(rememberScrollState())
                                )
                                Spacer(Modifier.width(4.dp))
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable { showSessionSheet = true },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Tune,
                                        contentDescription = "会话设置与状态",
                                        tint = GhColors.TextPrimary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onReconnect),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = "重连/刷新",
                                    tint = GhColors.TextPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        HorizontalDivider(color = GhColors.Border)
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .height(42.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "返回会话列表",
                                tint = GhColors.TextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = switchableSessions.size > 1) {
                                    showSessionSwitcherSheet = true
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = liveState.sessionTitle.ifBlank { "Copilot 会话" },
                                    fontSize = 14.sp,
                                    lineHeight = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (switchableSessions.size > 1) {
                                    Icon(
                                        imageVector = Icons.Default.ExpandMore,
                                        contentDescription = "快速切换在线会话",
                                        tint = GhColors.TextSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = statusText,
                                    fontSize = 11.sp,
                                    lineHeight = 13.sp,
                                    color = statusColor
                                )
                                if (otherNeedsCount + otherUnreadCount > 0) {
                                    Spacer(Modifier.width(5.dp))
                                    OtherAttentionBadge(
                                        needsCount = otherNeedsCount,
                                        unreadCount = otherUnreadCount,
                                        onClick = { nextAttentionSession?.let(switchFromChat) },
                                        onLongClick = { showSessionSwitcherSheet = true }
                                    )
                                }
                                previousSession?.let { prev ->
                                    Spacer(Modifier.width(5.dp))
                                    BackToPreviousChip(title = prev.displayTitle, onClick = { switchFromChat(prev) })
                                }
                            }
                        }
                        if (isLiveConnected) {
                            IconButton(onClick = { showSessionSheet = true }, modifier = Modifier.size(38.dp)) {
                                Icon(
                                    Icons.Default.Tune,
                                    contentDescription = "会话设置与状态",
                                    tint = GhColors.TextPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        IconButton(onClick = onReconnect, modifier = Modifier.size(38.dp)) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = "重连/刷新",
                                tint = GhColors.TextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            Surface(
                color = GhColors.Surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    HorizontalDivider(color = GhColors.Border)
                    LaunchedEffect(hasActiveTurn) {
                        if (!hasActiveTurn) sendAsSteering = steerByDefault
                    }
                    val inputPlaceholder = when {
                        isNetworkOffline && liveState.phase != ConnectionPhase.READ_ONLY_HISTORY ->
                            "当前网络已断开，文字仍可编辑和复制..."
                        liveState.phase == ConnectionPhase.CONNECTED && waitingOnBackgroundLabel != null ->
                            "Copilot 在等后台任务，消息会在任务结束后处理..."
                        liveState.phase == ConnectionPhase.CONNECTED && hasActiveTurn && sendAsSteering ->
                            "插队：Copilot 将在下一节点立即读取..."
                        liveState.phase == ConnectionPhase.CONNECTED && hasActiveTurn ->
                            "Copilot 执行中，发送将自动排队..."
                        liveState.phase == ConnectionPhase.CONNECTED ->
                            "输入消息发送到电脑上的 Copilot CLI..."
                        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY && cloudSteerable ->
                            "向云端任务追加指令..."
                        liveState.phase == ConnectionPhase.READ_ONLY_HISTORY ->
                            "历史离线会话仅支持只读查看"
                        liveState.phase == ConnectionPhase.CONNECTING && deferredSendText != null ->
                            "正在连接，上一条消息连上后自动发送..."
                        liveState.phase == ConnectionPhase.CONNECTING ->
                            "正在连接，可先输入，连上后自动发送..."
                        else ->
                            "连接已断开（正在自动重连），文字仍可编辑和复制..."
                    }

                    if (deferredSendText != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(GhColors.SurfaceVariant)
                                .padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                tint = GhColors.Yellow,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "连上后自动发送：" + deferredSendText.ifBlank { "（图片）" },
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onCancelDeferredSend) {
                                Text("取消", color = GhColors.Primary)
                            }
                        }
                    }
                    val pendingApproval = remember(liveState.turns) {
                        AhpParser.findPendingApprovalTool(liveState.turns)
                    }
                    if (isLiveConnected && pendingApproval != null) {
                        val (approvalTurnId, approvalTool) = pendingApproval
                        PendingApprovalStickyBar(
                            tool = approvalTool,
                            isLandscape = isLandscape,
                            onJumpToTool = {
                                val visibleIdx = visibleTurns.indexOfFirst { it.id == approvalTurnId }
                                if (visibleIdx >= 0) {
                                    val listIdx = (if (hasOlderHeader) 1 else 0) + visibleIdx
                                    uiScope.launch { listState.animateScrollToItem(listIdx) }
                                } else {
                                    val displayIdx = displayTurns.indexOfFirst { it.id == approvalTurnId }
                                    if (displayIdx >= 0) {
                                        val nextVisible = (totalTurns - displayIdx).coerceAtLeast(visibleCount)
                                        val nextHidden = (totalTurns - nextVisible).coerceAtLeast(0)
                                        val nextHasOlderHeader = nextHidden > 0 || hasRemoteOlder || cloudHistoryPending
                                        visibleCount = nextVisible
                                        pendingAnchorIndex = if (nextHasOlderHeader) 1 else 0
                                    } else {
                                        val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                        uiScope.launch { listState.animateScrollToItem(target) }
                                    }
                                }
                            },
                            onApprove = { optionId ->
                                if (approvalTool.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION) {
                                    onConfirmToolCallResult(approvalTurnId, approvalTool.id, true)
                                } else {
                                    hapticConfirmToolCall(approvalTurnId, approvalTool.id, true, optionId, null, null)
                                }
                            },
                            onDeny = { optionId ->
                                if (approvalTool.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION) {
                                    onConfirmToolCallResult(approvalTurnId, approvalTool.id, false)
                                } else {
                                    hapticConfirmToolCall(approvalTurnId, approvalTool.id, false, optionId, null, null)
                                }
                            }
                        )
                    }

                    if (pcNotOpen && liveState.phase == ConnectionPhase.CONNECTED) {
                        Surface(
                            color = GhColors.Yellow.copy(alpha = 0.16f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "⚠ 此会话在电脑上未打开（由手机唤醒），自定义模型（M365/… 等）不可用，请选云端模型",
                                color = GhColors.Yellow,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .windowInsetsPadding(horizontalSafeInsets)
                                    .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 8.dp)
                            )
                        }
                    }

                    if (liveState.pendingMessages.isNotEmpty()) {
                        PendingMessagesStrip(
                            pendingMessages = liveState.pendingMessages,
                            isLandscape = isLandscape,
                            onCancelPending = onCancelPendingMessage,
                            onReorderQueued = onReorderQueuedMessages,
                            steeringBlockedNote = waitingOnBackgroundLabel?.let {
                                "插队消息要等后台任务「$it」结束后才会被读取（宿主不允许重新连接后的手机唤醒这一轮），点 ✕ 可撤回到输入框"
                            },
                            onWithdrawPending = onWithdrawPendingMessage
                        )
                    }

                    val remoteDraft = liveState.remoteDraftText?.takeIf {
                        it.isNotBlank() && it.trim() != inputText.trim()
                    }
                    if (remoteDraft != null && canEditInput) {
                        Surface(
                            color = GhColors.Primary.copy(alpha = 0.12f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.LaptopMac,
                                    contentDescription = null,
                                    tint = GhColors.Primary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "电脑端草稿：${remoteDraft.replace('\n', ' ').take(40)}",
                                    fontSize = 11.5.sp,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = onApplyRemoteDraft,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(24.dp)
                                ) {
                                    Text("填入", fontSize = 11.5.sp, color = GhColors.Primary)
                                }
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .clickable(onClick = onDismissRemoteDraft),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "忽略草稿",
                                        tint = GhColors.TextSecondary,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (completions.isNotEmpty() && canEditInput) {
                        CompletionsStrip(
                            completions = completions,
                            isLandscape = isLandscape,
                            onSelect = onApplyCompletion
                        )
                    }

                    if (isLandscape) {
                        if (pendingImages.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .windowInsetsPadding(horizontalCutout)
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                pendingImages.forEach { img ->
                                    Surface(
                                        color = GhColors.SurfaceVariant,
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.45f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 6.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Default.Image, contentDescription = null, tint = GhColors.Primary, modifier = Modifier.size(12.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text(img.label.take(14), fontSize = 10.5.sp, color = GhColors.TextPrimary, maxLines = 1)
                                            Box(
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .clickable { onRemovePendingImage(img.id) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(Icons.Default.Close, contentDescription = "移除图片", tint = GhColors.TextSecondary, modifier = Modifier.size(11.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val hasLandscapePayload = inputText.isNotBlank() || pendingImages.isNotEmpty()
                        // Single ultra-compact bottom bar in landscape: quick pills + image picker + slim input + 34dp action button
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .windowInsetsPadding(horizontalCutout)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (canEditInput) {
                                // The quick phrases are in the side column (showQuickSide).
                                if (canSend && hasActiveTurn) {
                                    SteeringToggleChip(
                                        sendAsSteering = sendAsSteering,
                                        onToggle = { sendAsSteering = !sendAsSteering },
                                        compact = true
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                            }
                            val btnShape = RoundedCornerShape(9.dp)
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(btnShape)
                                    .background(GhColors.SurfaceVariant)
                                    .clickable(enabled = isLiveConnected, onClick = onPickImage),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.Image,
                                    contentDescription = "选择图片发送",
                                    tint = if (isLiveConnected) GhColors.Primary else GhColors.TextSecondary,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                color = GhColors.Bg,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, GhColors.Border),
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 32.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (inputText.isEmpty()) {
                                        Text(
                                            text = inputPlaceholder,
                                            fontSize = 12.5.sp,
                                            lineHeight = 16.sp,
                                            color = GhColors.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    val landscapeInputState = rememberTextFieldState(initialText = inputText)
                                    val latestInputText by rememberUpdatedState(inputText)
                                    val latestOnInputTextChange by rememberUpdatedState(onInputTextChange)
                                    LaunchedEffect(inputText) {
                                        if (landscapeInputState.text.toString() != inputText) {
                                            landscapeInputState.setTextAndPlaceCursorAtEnd(inputText)
                                        }
                                    }
                                    LaunchedEffect(landscapeInputState) {
                                        snapshotFlow { landscapeInputState.text.toString() }.collect { current ->
                                            if (current != latestInputText) {
                                                latestOnInputTextChange(current)
                                            }
                                        }
                                    }
                                    BasicTextField(
                                        state = landscapeInputState,
                                        enabled = canEditInput,
                                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
                                        textStyle = TextStyle(
                                            color = GhColors.TextPrimary,
                                            fontSize = 13.sp,
                                            lineHeight = 17.sp
                                        ),
                                        cursorBrush = SolidColor(GhColors.Primary),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            if (canSend && hasActiveTurn && !hasLandscapePayload) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(btnShape)
                                        .background(GhColors.Red)
                                        .clickable(onClick = hapticCancelTurn),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = "中断当前生成",
                                        tint = GhColors.TextPrimary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            } else {
                                val sendEnabled = canSubmit && hasLandscapePayload
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(btnShape)
                                        .background(
                                            if (sendEnabled) {
                                                if (hasActiveTurn && sendAsSteering) GhColors.Yellow else GhColors.UserBubble
                                            } else GhColors.SurfaceVariant
                                        )
                                        .clickable(enabled = sendEnabled) {
                                            val toSend = inputText.trim()
                                            if (hasLandscapePayload && hapticSendReply(toSend, hasActiveTurn && sendAsSteering)) {
                                                onInputTextChange("")
                                                sendAsSteering = steerByDefault
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "发送",
                                        tint = if (sendEnabled) {
                                            if (hasActiveTurn && sendAsSteering) GhColors.Bg else GhColors.TextPrimary
                                        } else GhColors.TextSecondary,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }
                        }
                    } else {
                        if (canEditInput) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                QuickReplyBar(
                                    phrases = quickPhrases,
                                    resolvedPhrases = resolvedQuickPhrases,
                                    canSend = canSend,
                                    onQuickSend = onQuickPhrase,
                                    onManagePhrases = { showQuickPhrasesDialog = true },
                                    inline = true,
                                    compact = false,
                                    modifier = Modifier.weight(1f, fill = false),
                                    onPhraseAction = onQuickPhraseAction
                                )
                                if (canSend && hasActiveTurn) {
                                    Spacer(Modifier.width(6.dp))
                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .height(18.dp)
                                            .background(GhColors.Border)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    SteeringToggleChip(
                                        sendAsSteering = sendAsSteering,
                                        onToggle = { sendAsSteering = !sendAsSteering },
                                        compact = false
                                    )
                                }
                            }
                        }
                        if (pendingImages.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pendingImages.forEach { img ->
                                    Surface(
                                        color = GhColors.SurfaceVariant,
                                        shape = RoundedCornerShape(8.dp),
                                        border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.45f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Image,
                                                contentDescription = null,
                                                tint = GhColors.Primary,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = "${img.label.take(18)} (${formatBytes(img.sizeBytes.toLong())})",
                                                fontSize = 11.sp,
                                                color = GhColors.TextPrimary,
                                                maxLines = 1
                                            )
                                            Spacer(Modifier.width(2.dp))
                                            Box(
                                                modifier = Modifier
                                                    .size(20.dp)
                                                    .clip(CircleShape)
                                                    .clickable { onRemovePendingImage(img.id) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Close,
                                                    contentDescription = "移除图片",
                                                    tint = GhColors.TextSecondary,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val hasPayloadToSend = inputText.isNotBlank() || pendingImages.isNotEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Same size, corner and spacing as the send button on the right, so the row is symmetric.
                            IconButton(
                                onClick = onPickImage,
                                enabled = isLiveConnected,
                                modifier = Modifier
                                    .size(48.dp)
                                    .background(
                                        color = GhColors.SurfaceVariant,
                                        shape = RoundedCornerShape(14.dp)
                                    )
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Image,
                                    contentDescription = "选择图片发送",
                                    tint = if (isLiveConnected) GhColors.Primary else GhColors.TextSecondary
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            val inputColors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = if (hasActiveTurn && sendAsSteering) GhColors.Yellow else GhColors.Primary,
                                unfocusedBorderColor = GhColors.Border,
                                focusedContainerColor = GhColors.Bg,
                                unfocusedContainerColor = GhColors.Bg,
                                focusedTextColor = GhColors.TextPrimary,
                                unfocusedTextColor = GhColors.TextPrimary
                            )
                            val inputInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                            // OutlinedTextField with 14dp instead of its fixed 16dp inner padding.
                            BasicTextField(
                                value = inputText,
                                onValueChange = onInputTextChange,
                                // Keep editable & selectable/copyable even during reconnect or disconnect so typed text is never trapped or lost
                                enabled = canEditInput,
                                maxLines = 5,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = GhColors.TextPrimary),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(
                                    if (hasActiveTurn && sendAsSteering) GhColors.Yellow else GhColors.Primary
                                ),
                                interactionSource = inputInteraction,
                                modifier = Modifier.weight(1f)
                            ) { innerTextField ->
                                OutlinedTextFieldDefaults.DecorationBox(
                                    value = inputText,
                                    innerTextField = innerTextField,
                                    enabled = canEditInput,
                                    singleLine = false,
                                    visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
                                    interactionSource = inputInteraction,
                                    placeholder = {
                                        Text(
                                            text = inputPlaceholder,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = GhColors.TextSecondary
                                        )
                                    },
                                    colors = inputColors,
                                    contentPadding = OutlinedTextFieldDefaults.contentPadding(
                                        start = 14.dp, top = 14.dp, end = 14.dp, bottom = 14.dp
                                    ),
                                    container = {
                                        OutlinedTextFieldDefaults.Container(
                                            enabled = canEditInput,
                                            isError = false,
                                            interactionSource = inputInteraction,
                                            colors = inputColors,
                                            shape = RoundedCornerShape(16.dp)
                                        )
                                    }
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            if (canSend && hasActiveTurn && !hasPayloadToSend) {
                                IconButton(
                                    onClick = hapticCancelTurn,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .background(
                                            color = GhColors.Red,
                                            shape = RoundedCornerShape(14.dp)
                                        )
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Stop,
                                        contentDescription = "中断当前生成",
                                        tint = GhColors.TextPrimary
                                    )
                                }
                            } else {
                                IconButton(
                                    onClick = {
                                        val toSend = inputText.trim()
                                        if (hasPayloadToSend && hapticSendReply(toSend, hasActiveTurn && sendAsSteering)) {
                                            onInputTextChange("")
                                            sendAsSteering = steerByDefault
                                        }
                                    },
                                    enabled = canSubmit && hasPayloadToSend,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .background(
                                            color = if (canSubmit && hasPayloadToSend) {
                                                if (hasActiveTurn && sendAsSteering) GhColors.Yellow else GhColors.UserBubble
                                            } else GhColors.SurfaceVariant,
                                            shape = RoundedCornerShape(14.dp)
                                        )
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "发送",
                                        tint = if (canSubmit && hasPayloadToSend) {
                                            if (hasActiveTurn && sendAsSteering) GhColors.Bg else GhColors.TextPrimary
                                        } else GhColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
      Box(
          modifier = Modifier
              .fillMaxSize()
              .padding(padding)
      ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = if (showQuickSide && quickSideOnLeft) QUICK_SIDE_WIDTH else 0.dp,
                    end = if (showQuickSide && !quickSideOnLeft) QUICK_SIDE_WIDTH else 0.dp
                )
        ) {
            if (isLiveConnected && !isLandscape) {
                LiveStatusStrip(
                    liveState = liveState,
                    onClickModel = { showModelSheet = true },
                    onClickSessionInfo = { showSessionSheet = true },
                    onClickApproveAll = hapticToggleApproveAll,
                    onClickPlan = { showPlanSheet = true },
                    onClickChanges = {
                        showChangesetSheet = true
                        onOpenChangeset()
                    }
                )
            }

            if (liveState.compaction.isCompacting) {
                Surface(
                    color = GhColors.Yellow.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LowPowerSpinner(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = GhColors.Yellow
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (liveState.compaction.detail.isNotBlank()) {
                                "正在压缩对话历史 · ${liveState.compaction.detail}"
                            } else {
                                "正在压缩对话历史，释放上下文窗口..."
                            },
                            color = GhColors.Yellow,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else if (!liveState.compaction.summaryNotice.isNullOrBlank()) {
                Surface(
                    color = GhColors.Green.copy(alpha = 0.13f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(start = 14.dp, end = 8.dp, top = if (isLandscape) 3.dp else 6.dp, bottom = if (isLandscape) 3.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = GhColors.Green,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = liveState.compaction.summaryNotice,
                            color = GhColors.Green,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onDismissCompactionNotice),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭压缩提示",
                                tint = GhColors.Green,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }

            if (!liveState.projectionStoppedReason.isNullOrBlank()) {
                Surface(
                    color = GhColors.Yellow.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "⚠ ${liveState.projectionStoppedReason}",
                            color = GhColors.Yellow,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        // The host asks for the session to be resumed; a host restart does that and re-attaches it.
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.End) {
                            OutlinedButton(
                                onClick = { showRestartHostConfirm = true },
                                enabled = hostRestartStatus.isNullOrBlank(),
                                border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.8f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = "重启宿主机",
                                    color = GhColors.Yellow,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            TextButton(
                                onClick = onCreateNewSessionOnSameHost,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = "新建会话",
                                    color = GhColors.TextSecondary,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }

            if (!hostRestartStatus.isNullOrBlank()) {
                Surface(
                    color = GhColors.Primary.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = GhColors.Primary
                        )
                        Text(
                            text = hostRestartStatus,
                            color = GhColors.Primary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            } else if (isLiveConnected && !liveState.unrecoverableStuckTurnId.isNullOrBlank() && liveState.projectionStoppedReason.isNullOrBlank()) {
                Surface(
                    color = GhColors.Yellow.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "⚠ 宿主机卡死在上一轮且无法取消，可重启宿主机原地恢复原会话",
                            color = GhColors.Yellow,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onHandoffStuckSession,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = "新会话接力",
                                    color = GhColors.TextSecondary,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            OutlinedButton(
                                onClick = { showRestartHostConfirm = true },
                                border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.8f)),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = "重启宿主机",
                                    color = GhColors.Yellow,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            if (!liveState.modelCallFailure.isNullOrBlank() && liveState.projectionStoppedReason.isNullOrBlank()) {
                Surface(
                    color = GhColors.Red.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = liveState.modelCallFailure,
                            color = GhColors.Red,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            if (!liveState.steeringConsumedNotice.isNullOrBlank()) {
                Surface(
                    color = GhColors.Green.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = GhColors.Green,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = liveState.steeringConsumedNotice,
                            color = GhColors.Green,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onDismissSteeringConsumedNotice),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭",
                                tint = GhColors.Green,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }

            liveState.autoTierFailure?.let { tierFail ->
                Surface(
                    color = GhColors.Yellow.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(start = 14.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "⚠ Auto 档位切换未生效（请求 ${tierFail.requestedTier}，实际 ${tierFail.effectiveTier.ifBlank { "保持原档位" }}" +
                                (if (tierFail.reason.isNotBlank()) " · ${tierFail.reason}" else "") + "）",
                            color = GhColors.Yellow,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onDismissAutoTierFailure),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭告警",
                                tint = GhColors.Yellow,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }

            if (isNetworkOffline) {
                Surface(
                    color = GhColors.Red.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "当前网络已断开，恢复网络后将自动重连会话",
                        color = GhColors.Red,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 7.dp)
                    )
                }
            }

            val showErrorBanner = !liveState.errorMessage.isNullOrBlank() &&
                !(isNetworkOffline && liveState.phase != ConnectionPhase.READ_ONLY_HISTORY)
            if (showErrorBanner) {
                val isReadOnlyNotice = liveState.phase == ConnectionPhase.READ_ONLY_HISTORY
                val bannerColor = if (isReadOnlyNotice) GhColors.Yellow else GhColors.Red
                Surface(
                    color = bannerColor.copy(alpha = if (isReadOnlyNotice) 0.15f else 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(start = 14.dp, end = 8.dp, top = if (isLandscape) 4.dp else 7.dp, bottom = if (isLandscape) 4.dp else 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = liveState.errorMessage.orEmpty(),
                            color = bannerColor,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (!isReadOnlyNotice && !isNetworkOffline && liveState.phase != ConnectionPhase.CONNECTING) {
                            Spacer(Modifier.width(6.dp))
                            TextButton(
                                onClick = onReconnect,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp)
                            ) {
                                Text("重连", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = bannerColor)
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onDismissError),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭提示",
                                tint = bannerColor,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }

            if (cloudSteerable) {
                Surface(color = GhColors.Primary.copy(alpha = 0.10f), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "云端任务 · 可追加指令",
                            color = GhColors.Primary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onAbortCloudTask, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("中止", fontSize = 12.sp, color = GhColors.Red)
                        }
                        TextButton(onClick = onCreateCloudPullRequest, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("创建 PR", fontSize = 12.sp, color = GhColors.Primary)
                        }
                    }
                }
            }

            if (liveState.phase == ConnectionPhase.CONNECTING && displayTurns.isNotEmpty() && !isNetworkOffline) {
                Surface(
                    color = GhColors.Primary.copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(horizontal = 14.dp, vertical = if (isLandscape) 4.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LowPowerSpinner(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = GhColors.Primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = liveState.connectionProgress.summaryText,
                            color = GhColors.Primary,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (liveState.phase == ConnectionPhase.CONNECTING && displayTurns.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(horizontalSafeInsets)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = if (isLandscape) 10.dp else 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ConnectionProgressCard(
                        progress = liveState.connectionProgress,
                        compact = isLandscape,
                        onRetry = onReconnect
                    )
                }
            } else if (displayTurns.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (liveState.isLoadingOlderTurns) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(horizontal = 24.dp)
                        ) {
                            LowPowerSpinner(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.2.dp,
                                color = GhColors.Primary
                            )
                            Text(
                                text = "实时通道已连接，正在同步历史对话...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = GhColors.TextPrimary
                            )
                            if (liveState.historyBackfillBytes > 0L) {
                                Text(
                                    text = "已接收云端历史 %.1f MB（长会话首次打开需下载完整记录）".format(
                                        liveState.historyBackfillBytes / (1024.0 * 1024.0)
                                    ) + historyRetryNote(liveState.historyBackfillRetry),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = GhColors.TextSecondary
                                )
                            }
                            Text(
                                text = "历史加载中仍可直接发送指令",
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.TextSecondary
                            )
                        }
                    } else if (liveState.phase == ConnectionPhase.CONNECTED && liveState.isOversizedWithoutHistory) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 28.dp)
                        ) {
                            Text(
                                text = "轻量实时通道已连接（历史记录未同步）",
                                style = MaterialTheme.typography.titleSmall,
                                color = GhColors.TextPrimary
                            )
                            Text(
                                text = "该会话历史记录较大，当前网络下未能及时传完（或超出宿主机 32MB 上限），且云端暂无可回填的历史记录。你仍可直接发送指令，后续新消息会实时显示。若只是网络未传完，可点下方按钮重试；超出 32MB 上限的会话重试也无法加载，请在电脑上查看。",
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.TextSecondary,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            OutlinedButton(
                                onClick = onReconnect,
                                border = BorderStroke(1.dp, GhColors.Border)
                            ) {
                                Text("重新尝试加载历史", color = GhColors.TextPrimary, fontSize = 13.sp)
                            }
                        }
                    } else if (liveState.cloudHistoryOnDemand) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 28.dp)
                        ) {
                            Text(
                                text = "移动网络下未自动下载历史记录（长会话约 10 MB），可在设置「移动网络下载历史」中改为自动",
                                style = MaterialTheme.typography.bodyMedium,
                                color = GhColors.TextSecondary,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            OutlinedButton(
                                onClick = onLoadCloudHistory,
                                border = BorderStroke(1.dp, GhColors.Border)
                            ) {
                                Text("下载历史记录", color = GhColors.TextPrimary, fontSize = 13.sp)
                            }
                        }
                    } else {
                        Text(
                            text = if (liveState.phase == ConnectionPhase.CONNECTED) {
                                "会话已实时就绪，在下方输入第一条指令吧"
                            } else {
                                "暂无对话内容"
                            },
                            color = GhColors.TextSecondary
                        )
                    }
                }
            } else {
                val showJumpToBottom by remember(listState) {
                    derivedStateOf {
                        val info = listState.layoutInfo
                        val total = info.totalItemsCount
                        val lastVis = info.visibleItemsInfo.lastOrNull()
                        when {
                            total <= 1 || lastVis == null -> false
                            lastVis.index < total - 2 -> true
                            lastVis.index == total - 2 -> (lastVis.offset + lastVis.size - info.viewportEndOffset) > 240
                            else -> false
                        }
                    }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(horizontalSafeInsets),
                        contentPadding = PaddingValues(
                            horizontal = if (isLandscape) 10.dp else 12.dp,
                            vertical = if (isLandscape) 6.dp else 12.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 14.dp)
                    ) {
                        if (hasOlderHeader) {
                            item(key = "load_older_header") {
                                Surface(
                                    onClick = { loadMoreOlder() },
                                    color = GhColors.Surface,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, GhColors.Border),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (liveState.isLoadingOlderTurns) {
                                            LowPowerSpinner(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = GhColors.Primary
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = when {
                                                    hasRemoteOlder -> "正在从宿主机加载更早对话..."
                                                    liveState.historyBackfillBytes > 0L -> "正在下载云端历史 %.1f MB...".format(
                                                        liveState.historyBackfillBytes / (1024.0 * 1024.0)
                                                    ) + historyRetryNote(liveState.historyBackfillRetry)
                                                    else -> "正在下载云端历史..."
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                                color = GhColors.Primary
                                            )
                                        } else {
                                            Text(
                                                text = if (hiddenCount > 0) {
                                                    "↑ 还有 $hiddenCount 轮已缓存历史，上滑或点此展开"
                                                } else if (hasRemoteOlder) {
                                                    "↑ 点此从宿主机加载更早对话"
                                                } else if (liveState.cloudHistoryOnDemand && cloudLag != null) {
                                                    if (cloudLoadArmed) "再点一次确认下载" +
                                                        (cloudLag.bytes.takeIf { it > 0L }?.let { "（约 %.0f MB）".format(it / (1024.0 * 1024.0)) } ?: "") +
                                                        "，可能仍没有新内容"
                                                    else "↑ 云端记录落后于电脑，上次下载没有新内容；仍要下载请点此"
                                                } else if (liveState.cloudHistoryOnDemand) {
                                                    "↑ 更早的记录在云端，点此加载"
                                                } else {
                                                    "↑ 历史记录未同步完成，点此重新下载"
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                                color = GhColors.Primary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        val lastTurnId = visibleTurns.lastOrNull()?.id
                        items(visibleTurns, key = { it.id }) { turn ->
                            val canResume = turn.id == lastTurnId &&
                                !turn.isActive &&
                                isLiveConnected &&
                                turn.state == "error" &&
                                turn.isResumable
                            val cloudRetryModel = if (turn.id == lastTurnId && !turn.isActive && isLiveConnected &&
                                liveState.activeTurnId == null && turn.userText.isNotBlank()
                            ) {
                                turn.parts.asReversed().firstNotNullOfOrNull { part ->
                                    (part as? ChatPart.Markdown)?.content?.let(AhpExtrasParser::byokUnavailableModel)
                                }?.let { AhpExtrasParser.cloudFallbackModel(it, liveState.availableModels) }
                            } else null
                            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 14.dp)) {
                            TurnItem(
                                turn = turn,
                                isLandscape = isLandscape,
                                isCompacting = turn.isActive && liveState.compaction.isCompacting,
                                isLiveConnected = isLiveConnected,
                                isSyncingHistory = liveState.isLoadingOlderTurns,
                                canResumeTurn = canResume,
                                onResumeTurn = { onResumeTurn(turn.id) },
                                isStuck = turn.isActive && turn.id == liveState.stuckTurnId,
                                isUnrecoverableStuck = turn.isActive && turn.id == liveState.unrecoverableStuckTurnId,
                                waitingOnBackground = waitingOnBackgroundLabel?.takeIf { turn.id == activeTurnForWait?.id },
                                onEndStuckTurn = hapticCancelTurn,
                                onRestartHost = { showRestartHostConfirm = true },
                                onHandoffStuckSession = onHandoffStuckSession,
                                credentialPinFailed = turn.id == lastTurnId && !turn.isActive && isLiveConnected &&
                                    turn.parts.lastOrNull()?.let { p ->
                                        (p as? ChatPart.Markdown)?.content?.let(AhpExtrasParser::isCredentialPinFailure)
                                    } == true,
                                cloudRetryModelName = cloudRetryModel?.let { it.name.ifBlank { it.id } },
                                onRetryWithCloudModel = { cloudRetryModel?.let { onRetryTurnWithModel(turn.id, it.id) } },
                                onConfirmToolCall = { toolCallId, approved, optionId, editedInput, suggestion ->
                                    hapticConfirmToolCall(turn.id, toolCallId, approved, optionId, editedInput, suggestion)
                                },
                                onConfirmToolCallResult = { toolCallId, approved ->
                                    onConfirmToolCallResult(turn.id, toolCallId, approved)
                                },
                                onLoadFullToolOutput = { toolCallId, uri ->
                                    onLoadFullToolOutput(turn.id, toolCallId, uri)
                                },
                                onCompleteInputRequest = onCompleteInputRequest,
                                onRejectPlanWithFeedback = onRejectPlanWithFeedback
                            )
                            if (turn.id == liveState.unsyncedAfterTurnId) {
                                UnsyncedTurnsNotice(
                                    unavailable = liveState.isOversizedWithoutHistory,
                                    loading = liveState.isLoadingOlderTurns,
                                    receivedBytes = liveState.historyBackfillBytes,
                                    failed = liveState.historyBackfillMissing,
                                    lag = liveState.cloudHistoryLag?.takeIf { it.chatUri == liveState.chatUri },
                                    onLoad = onLoadCloudHistory
                                )
                            }
                            }
                        }
                        if (liveState.isSyncingLatestTurns) {
                            item(key = "syncing_latest") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    LowPowerSpinner(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp,
                                        color = GhColors.Primary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "正在同步最新对话" + if (liveState.historyBackfillBytes > 0L) {
                                            "（已接收 %.1f MB）".format(liveState.historyBackfillBytes / (1024.0 * 1024.0))
                                        } else "…",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = GhColors.Primary
                                    )
                                }
                            }
                        }
                        item(key = "bottom_anchor") {
                            Spacer(Modifier.height(1.dp))
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = showJumpToBottom || (!followBottom && listState.canScrollForward),
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .windowInsetsPadding(horizontalSafeInsets)
                            .padding(end = 14.dp, bottom = 12.dp)
                    ) {
                        Surface(
                            onClick = {
                                followBottom = true
                                hasNewWhileAway = false
                                uiScope.launch {
                                    val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                    listState.animateScrollToItem(target)
                                }
                            },
                            color = GhColors.Surface.copy(alpha = 0.94f),
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.55f)),
                            shadowElevation = 4.dp
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ExpandMore,
                                    contentDescription = "回到底部",
                                    tint = GhColors.Primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (hasNewWhileAway) "有新输出" else "回到底部",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = GhColors.Primary
                                )
                            }
                        }
                    }
                }
            }
        }
        if (showQuickSide) {
            Surface(
                color = GhColors.Surface,
                modifier = Modifier
                    .align(if (quickSideOnLeft) Alignment.CenterStart else Alignment.CenterEnd)
                    .fillMaxHeight()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(if (quickSideOnLeft) WindowInsetsSides.Left else WindowInsetsSides.Right)
                    )
                    .width(QUICK_SIDE_WIDTH)
            ) {
                QuickReplyColumn(
                    items = resolvedQuickPhrases,
                    canSend = canSend,
                    onQuickSend = onQuickPhrase,
                    onManagePhrases = { showQuickPhrasesDialog = true },
                    modifier = Modifier.fillMaxSize(),
                    onPhraseAction = onQuickPhraseAction
                )
            }
        }
      }
    }
}

private fun historyRetryNote(retry: Int): String = if (retry > 0) "（网络中断，第 $retry 次重新下载）" else ""

/** Other sessions needing you, e.g. 「另 2 待办」, 「另 3 未读」 or 「另 1 待办 · 2 未读」 (yellow while any 待办). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OtherAttentionBadge(
    needsCount: Int,
    unreadCount: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val color = if (needsCount > 0) GhColors.Yellow else GhColors.Purple
    val label = when {
        needsCount > 0 && unreadCount > 0 -> "另 $needsCount 待办 · $unreadCount 未读"
        needsCount > 0 -> "另 $needsCount 待办"
        else -> "另 $unreadCount 未读"
    }
    Surface(
        color = color.copy(alpha = 0.22f),
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.7.dp, color.copy(alpha = 0.65f)),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = label,
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/** 「↩ 会话名」: back to the session this chat was switched from. */
@Composable
private fun BackToPreviousChip(title: String, onClick: () -> Unit) {
    Surface(
        color = GhColors.SurfaceVariant,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.7.dp, GhColors.Border),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = "↩ " + title.ifBlank { "上一个会话" },
            fontSize = 10.sp,
            lineHeight = 12.sp,
            color = GhColors.Primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .widthIn(max = 120.dp)
                .padding(horizontal = 6.dp, vertical = 1.dp)
        )
    }
}

private val QUICK_SIDE_WIDTH = 92.dp

private fun formatLagAge(atMs: Long): String {
    val min = ((System.currentTimeMillis() - atMs) / 60_000L).coerceAtLeast(0L)
    return when {
        min < 1 -> "刚才"
        min < 60 -> "$min 分钟前"
        else -> "${min / 60} 小时前"
    }
}

/** Marks where the turns after the cached ones are missing (not downloaded on mobile data); a tap loads them. */
@Composable
private fun UnsyncedTurnsNotice(
    /** Neither the host (over 32 MB) nor the cloud (no record) can fill the gap: a tap would only fail again. */
    unavailable: Boolean,
    loading: Boolean,
    receivedBytes: Long,
    failed: Boolean,
    lag: io.github.rinceyuan.pilot.network.CloudHistoryLag?,
    onLoad: () -> Unit
) {
    // The cloud copy lagged the host last time (device: 102-122 MB, ~15 s, for no new turn, then tapped again):
    // say so, and let a second tap confirm the download.
    var armed by remember(lag) { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(6_000L)
            armed = false
        }
    }
    val lagSize = lag?.bytes?.takeIf { it > 0L }?.let { "%.0f MB".format(it / (1024.0 * 1024.0)) }
    Surface(
        onClick = {
            when {
                loading || unavailable -> Unit
                lag != null && !failed && !armed -> armed = true
                else -> {
                    armed = false
                    onLoad()
                }
            }
        },
        color = GhColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (loading) {
                LowPowerSpinner(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = when {
                    loading && receivedBytes > 0L ->
                        "正在下载离开期间的对话 %.1f MB...".format(receivedBytes / (1024.0 * 1024.0))
                    loading -> "正在下载离开期间的对话..."
                    unavailable -> "离开期间的对话无法在手机上补齐：会话超出宿主机 32MB 上限，云端也没有记录，请在电脑上查看"
                    failed -> "离开期间的对话下载失败，点此重试"
                    lag != null && armed ->
                        "再点一次确认下载" + (lagSize?.let { "（约 $it）" } ?: "") + "，可能仍没有新内容"
                    lag != null ->
                        "离开期间的对话未同步：云端记录落后于电脑，${formatLagAge(lag.atMs)}下载的云端记录" +
                            (lagSize?.let { "（$it）" } ?: "") + "没有新内容，请在电脑上查看。仍要下载请点此"
                    else -> "离开期间的对话未同步（云端记录较大，未自动下载；移动网络下可在设置中改为自动），点此下载"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (loading) GhColors.Primary else GhColors.Yellow,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}
