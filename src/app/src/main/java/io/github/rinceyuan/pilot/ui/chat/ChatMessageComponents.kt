package io.github.rinceyuan.pilot.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.core.net.toUri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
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
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.LiveSessionState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.ui.GhColors
import io.github.rinceyuan.pilot.ui.LowPowerSpinner

@Composable
internal fun TurnItem(
    turn: ChatTurn,
    isLandscape: Boolean = false,
    isCompacting: Boolean = false,
    isLiveConnected: Boolean = false,
    isSyncingHistory: Boolean = false,
    canResumeTurn: Boolean = false,
    onResumeTurn: () -> Unit = {},
    isStuck: Boolean = false,
    isUnrecoverableStuck: Boolean = false,
    /** Label of the background work this finished-but-open turn waits on; null when it is not waiting. */
    waitingOnBackground: String? = null,
    onEndStuckTurn: () -> Unit = {},
    onRestartHost: () -> Unit = {},
    onHandoffStuckSession: () -> Unit = {},
    cloudRetryModelName: String? = null,
    onRetryWithCloudModel: () -> Unit = {},
    /** This ended latest turn failed because the host could not pin the credentials: offer the ways out. */
    credentialPinFailed: Boolean = false,
    onConfirmToolCall: (String, Boolean, String?, String?, String?) -> Unit = { _, _, _, _, _ -> },
    onConfirmToolCallResult: (String, Boolean) -> Unit = { _, _ -> },
    onLoadFullToolOutput: (String, String) -> Unit = { _, _ -> },
    onCompleteInputRequest: (String, String, Map<String, ChatInputAnswerPayload>) -> Unit = { _, _, _ -> },
    onRejectPlanWithFeedback: (String, String) -> Unit = { _, _ -> }
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (isLandscape) 6.dp else 8.dp)) {
        if (turn.isInternal) {
            // The prompt was injected by the CLI (autopilot continuing on its own), not typed by the user.
            Text(
                text = "⟳ 自动继续",
                style = MaterialTheme.typography.labelSmall,
                color = GhColors.TextSecondary
            )
        }
        val userMessage = remember(turn.userText) { splitSystemNotices(turn.userText) }
        if (!turn.isInternal) SystemNoticesRow(userMessage.notices)
        // User bubble (right-aligned)
        if (!turn.isInternal && (userMessage.text.isNotBlank() || turn.attachmentLabels.isNotEmpty())) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Surface(
                    color = GhColors.UserBubble,
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomStart = 16.dp, bottomEnd = 16.dp),
                    modifier = Modifier.widthIn(max = if (isLandscape) 560.dp else 310.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = if (isLandscape) 12.dp else 14.dp,
                            vertical = if (isLandscape) 7.dp else 10.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (userMessage.text.isNotBlank()) {
                            SelectionContainer {
                                Text(
                                    text = userMessage.text,
                                    color = GhColors.TextPrimary,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                        if (turn.attachmentLabels.isNotEmpty()) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                turn.attachmentLabels.forEach { label ->
                                    Surface(
                                        color = GhColors.Bg.copy(alpha = 0.35f),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Image,
                                                contentDescription = null,
                                                tint = GhColors.TextPrimary,
                                                modifier = Modifier.size(11.dp)
                                            )
                                            Spacer(Modifier.width(3.dp))
                                            Text(
                                                text = label.take(24),
                                                fontSize = 10.5.sp,
                                                color = GhColors.TextPrimary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Assistant response parts
        for (part in turn.parts) {
            when (part) {
                is ChatPart.Reasoning -> if (part.content.isNotBlank()) ReasoningCard(part)
                is ChatPart.ToolCall -> if (AhpParser.isTaskCompleteTool(part)) {
                    TaskCompleteBubble(part)
                } else {
                    ToolCallCard(
                        part = part,
                        turnEnded = !turn.isActive,
                        isLiveConnected = isLiveConnected,
                        onConfirmToolCall = { approved, optionId, editedInput, suggestion ->
                            onConfirmToolCall(part.id, approved, optionId, editedInput, suggestion)
                        },
                        onConfirmToolCallResult = { approved ->
                            onConfirmToolCallResult(part.id, approved)
                        },
                        onLoadFullOutput = { uri ->
                            onLoadFullToolOutput(part.id, uri)
                        }
                    )
                }
                is ChatPart.InputRequest -> InputRequestCard(
                    request = part.request,
                    // An unanswered question stays in a finished turn without a response (spec); answering it
                    // then goes nowhere. A turn ended only by a guess (state still null) stays answerable.
                    turnEnded = !turn.isActive && turn.state != null,
                    isLiveConnected = isLiveConnected,
                    onComplete = { response, answers ->
                        onCompleteInputRequest(part.request.id, response, answers)
                    },
                    onRejectPlanWithFeedback = { fb ->
                        onRejectPlanWithFeedback(part.request.id, fb)
                    }
                )
                is ChatPart.Markdown -> {
                    // A notification that arrives mid-turn can come back as a reply part of its own (device: a
                    // finished shell command showed as a raw <system_notification> bubble with a copy button).
                    val split = remember(part.content) { splitSystemNotices(part.content) }
                    if (split.notices.isEmpty()) {
                        AssistantMarkdownBubble(part.content)
                    } else {
                        SystemNoticesRow(split.notices)
                        if (split.text.isNotBlank()) AssistantMarkdownBubble(split.text)
                    }
                }
            }
        }

        // Never flash stuck hints while still connecting / replaying cached snapshots or backfilling history.
        val canShowStuckHint = isLiveConnected && !isSyncingHistory
        // Done (task_complete succeeded) yet still running: wait generously before showing the hint so normal
        // post-task_complete wrap-up / streaming never flashes buttons right above the composer.
        val finishedButHeld = turn.isActive && remember(turn.parts) { AhpParser.endsWithCompletedTaskComplete(turn) }
        var heldLongAfterFinish by remember(turn.id, turn.parts, canShowStuckHint) { mutableStateOf(false) }
        if (canShowStuckHint && finishedButHeld) {
            LaunchedEffect(turn.id, turn.parts, canShowStuckHint) {
                kotlinx.coroutines.delay(45_000L)
                heldLongAfterFinish = true
            }
        }
        // An empty turn long after it started never ran in the CLI (the host started it, then nothing happened).
        // Always wait at least 10 s after live sync settles so cached/replaying snapshots never flash on open.
        val emptyTurnAgeMs = if (canShowStuckHint && turn.isActive && turn.parts.isEmpty()) AhpParser.turnAgeMs(turn) else null
        var emptyLongAfterStart by remember(turn.id, turn.parts.size, canShowStuckHint) { mutableStateOf(false) }
        if (emptyTurnAgeMs != null && !emptyLongAfterStart) {
            LaunchedEffect(turn.id, turn.parts.size, canShowStuckHint) {
                val waitMs = maxOf(10_000L, AhpParser.EMPTY_TURN_ABANDONED_MS - emptyTurnAgeMs)
                kotlinx.coroutines.delay(waitMs)
                emptyLongAfterStart = true
            }
        }
        // A turn waiting on its own background work is not stuck; ending it or restarting the host would not help
        // (the CLI ignores the cancel) and a restart would kill that work.
        val showStuck = canShowStuckHint && waitingOnBackground == null &&
            (isUnrecoverableStuck || isStuck || (finishedButHeld && heldLongAfterFinish) || emptyLongAfterStart)
        if (turn.isActive) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            ) {
                LowPowerSpinner(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = if (isCompacting) GhColors.Yellow else GhColors.Primary
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        isCompacting -> "正在压缩对话历史..."
                        waitingOnBackground != null -> "等待后台任务结束：$waitingOnBackground"
                        else -> "Copilot 正在执行..."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isCompacting) GhColors.Yellow else GhColors.Primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (waitingOnBackground != null) {
                Text(
                    text = "回复已完成，这一轮要等后台任务结束才会收尾（任务完成后 Copilot 会收到通知继续）。期间宿主可能不会读取插队消息。",
                    style = MaterialTheme.typography.labelSmall,
                    color = GhColors.TextSecondary,
                    modifier = Modifier.padding(start = 26.dp, top = 2.dp)
                )
            }
            if (showStuck) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                ) {
                    Text(
                        text = when {
                            isUnrecoverableStuck -> "宿主机卡死在这一轮且无法取消，可重启宿主机原地恢复原会话"
                            finishedButHeld -> "任务已完成，但宿主机仍把这一轮当作在执行（宿主机没有正常结束它）"
                            turn.parts.isEmpty() -> "这一轮一直没有任何内容，可能没有真正开始执行（宿主机没有正常结束它）"
                            else -> "宿主机仍报告这一轮在执行，但一直没有任何进展，可能已卡住"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = GhColors.Yellow
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isUnrecoverableStuck) {
                            OutlinedButton(
                                onClick = onRestartHost,
                                border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.75f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(
                                    text = "重启宿主机恢复",
                                    fontSize = 11.5.sp,
                                    color = GhColors.Yellow
                                )
                            }
                            OutlinedButton(
                                onClick = onHandoffStuckSession,
                                border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.75f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(
                                    text = "新会话接力",
                                    fontSize = 11.5.sp,
                                    color = GhColors.Primary
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onEndStuckTurn,
                                border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.65f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text("结束这一轮", fontSize = 11.5.sp, color = GhColors.Yellow)
                            }
                        }
                    }
                }
            }
        } else if (canResumeTurn) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            ) {
                Text(
                    text = if (turn.state == "cancelled") "该轮次已中断" else "该轮次异常停止",
                    style = MaterialTheme.typography.labelSmall,
                    color = GhColors.Yellow
                )
                OutlinedButton(
                    onClick = onResumeTurn,
                    border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = GhColors.Primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text("继续恢复", fontSize = 11.5.sp, color = GhColors.Primary)
                }
            }
        }
        if (!turn.isActive && cloudRetryModelName != null) {
            OutlinedButton(
                onClick = onRetryWithCloudModel,
                border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.65f)),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                modifier = Modifier.padding(start = 4.dp).height(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = GhColors.Primary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(3.dp))
                Text("改用 $cloudRetryModelName 重发", fontSize = 11.5.sp, color = GhColors.Primary, maxLines = 1)
            }
        }
        if (credentialPinFailed) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            ) {
                OutlinedButton(
                    onClick = onRestartHost,
                    border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.75f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Text("重启宿主机恢复", fontSize = 11.5.sp, color = GhColors.Yellow)
                }
                OutlinedButton(
                    onClick = onHandoffStuckSession,
                    border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.75f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Text("新会话接力", fontSize = 11.5.sp, color = GhColors.Primary)
                }
            }
        }
        if (!turn.isActive && !canResumeTurn && turn.parts.isNotEmpty() && ((turn.durationMs ?: 0L) > 0L || !turn.modelId.isNullOrBlank())) {
            val durLabel = turn.durationMs?.takeIf { it > 0L }?.let(::formatDuration)
            val metaText = listOfNotNull(durLabel, turn.modelId?.takeIf { it.isNotBlank() }).joinToString(" · ")
            if (metaText.isNotBlank()) {
                Text(
                    text = metaText,
                    fontSize = 10.sp,
                    color = GhColors.TextSecondary.copy(alpha = 0.72f),
                    modifier = Modifier.liftUp(4.dp).padding(start = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun ReasoningCard(part: ChatPart.Reasoning) {
    var expanded by remember(part.id) { mutableStateOf(false) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(containerColor = GhColors.Surface),
        border = BorderStroke(1.dp, GhColors.Border),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = GhColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "思考过程 (${part.content.length} 字)",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = GhColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(visible = expanded) {
                SelectionContainer {
                    Text(
                        text = part.content,
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallCard(
    part: ChatPart.ToolCall,
    // The host can leave a step "running" after its turn ended (a tool call interrupted on the PC never got its
    // completion): it then spun forever.
    turnEnded: Boolean = false,
    isLiveConnected: Boolean = false,
    onConfirmToolCall: (Boolean, String?, String?, String?) -> Unit = { _, _, _, _ -> },
    onConfirmToolCallResult: (Boolean) -> Unit = {},
    onLoadFullOutput: (String) -> Unit = {}
) {
    val needsApproval = part.status == ToolCallStatus.PENDING_CONFIRMATION ||
        part.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION
    val needsAuth = part.status == ToolCallStatus.AUTH_REQUIRED
    val interrupted = turnEnded && part.status == ToolCallStatus.RUNNING
    var expanded by remember(part.id) { mutableStateOf(needsApproval || needsAuth) }
    var editingInput by remember(part.id) { mutableStateOf(false) }
    var editedInputText by remember(part.id, part.input) { mutableStateOf(part.input) }
    var showingDenySuggestion by remember(part.id) { mutableStateOf(false) }
    var denySuggestionText by remember(part.id) { mutableStateOf("") }
    LaunchedEffect(needsApproval, needsAuth) {
        if (needsApproval || needsAuth) expanded = true
    }

    val statusIcon = when (part.status) {
        ToolCallStatus.COMPLETED -> Icons.Default.CheckCircle
        ToolCallStatus.FAILED, ToolCallStatus.CANCELLED -> Icons.Default.Error
        ToolCallStatus.PENDING_CONFIRMATION,
        ToolCallStatus.PENDING_RESULT_CONFIRMATION,
        ToolCallStatus.AUTH_REQUIRED -> Icons.Default.GppMaybe
        ToolCallStatus.RUNNING -> if (interrupted) Icons.Default.Error else Icons.Default.Build
    }
    val statusColor = when (part.status) {
        ToolCallStatus.COMPLETED -> GhColors.Green
        ToolCallStatus.FAILED -> GhColors.Red
        ToolCallStatus.CANCELLED -> GhColors.TextSecondary
        ToolCallStatus.PENDING_CONFIRMATION,
        ToolCallStatus.PENDING_RESULT_CONFIRMATION,
        ToolCallStatus.AUTH_REQUIRED -> GhColors.Yellow
        ToolCallStatus.RUNNING -> if (interrupted) GhColors.TextSecondary else GhColors.Yellow
    }
    val statusTag = when (part.status) {
        ToolCallStatus.PENDING_CONFIRMATION -> "待审批"
        ToolCallStatus.PENDING_RESULT_CONFIRMATION -> "待放行"
        ToolCallStatus.AUTH_REQUIRED -> "需授权"
        ToolCallStatus.CANCELLED -> "已取消"
        ToolCallStatus.RUNNING -> if (interrupted) "已中断" else null
        else -> null
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(
            containerColor = if (needsApproval || needsAuth) {
                GhColors.Yellow.copy(alpha = 0.08f)
            } else {
                GhColors.SurfaceVariant.copy(alpha = 0.65f)
            }
        ),
        border = BorderStroke(
            width = if (needsApproval || needsAuth) 1.2.dp else 1.dp,
            color = if (needsApproval || needsAuth) GhColors.Yellow.copy(alpha = 0.6f) else GhColors.Border
        ),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (part.status == ToolCallStatus.RUNNING && !interrupted) {
                    LowPowerSpinner(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = GhColors.Yellow
                    )
                } else {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = part.displayName,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = GhColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (statusTag != null) {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                color = statusColor.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = statusTag,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = statusColor,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    val subtitle = part.confirmationTitle.ifBlank { part.intention }
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (needsApproval) GhColors.TextPrimary else GhColors.TextSecondary,
                            maxLines = if (expanded) 4 else 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = GhColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (needsAuth) {
                Text(
                    text = part.authDescription.ifBlank { "此工具需要授权，请在电脑端完成授权认证后继续。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.Yellow,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    if (part.input.isNotBlank()) {
                        Text("参数:", style = MaterialTheme.typography.labelSmall, color = GhColors.Primary)
                        SelectionContainer {
                            Text(
                                text = part.input.take(1000),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = GhColors.TextSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(GhColors.Bg, RoundedCornerShape(6.dp))
                                    .padding(8.dp)
                            )
                        }
                    }
                    if (part.subagentSummary.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            color = GhColors.Primary.copy(alpha = 0.10f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "子代理：${part.subagentSummary}",
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.Primary,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                    if (part.inlineDiff.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text("代码变更:", style = MaterialTheme.typography.labelSmall, color = GhColors.Green)
                        UnifiedDiffBlock(diffText = part.inlineDiff)
                    }
                    if (part.output.isNotBlank() || !part.outputResourceUri.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("输出:", style = MaterialTheme.typography.labelSmall, color = GhColors.Green)
                            if (!part.outputResourceUri.isNullOrBlank() && isLiveConnected) {
                                TextButton(
                                    onClick = { onLoadFullOutput(part.outputResourceUri) },
                                    enabled = !part.isLoadingFullOutput,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(24.dp)
                                ) {
                                    if (part.isLoadingFullOutput) {
                                        LowPowerSpinner(
                                            modifier = Modifier.size(11.dp),
                                            strokeWidth = 1.6.dp,
                                            color = GhColors.Primary
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("加载中...", fontSize = 11.sp, color = GhColors.Primary)
                                    } else {
                                        val sizeTag = part.outputSizeHint?.takeIf { it > 0 }?.let { " (${formatBytes(it.toLong())})" }.orEmpty()
                                        Text("加载完整输出$sizeTag", fontSize = 11.sp, color = GhColors.Primary)
                                    }
                                }
                            }
                        }
                        if (part.output.isNotBlank()) {
                            // "加载完整输出" builds a head + tail view (the error stack is at the end); cutting it
                            // to the first 8000 chars again hid exactly that part.
                            val shownOutput = remember(part.output) { toolOutputForDisplay(part.output) }
                            SelectionContainer {
                                Text(
                                    text = shownOutput,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = GhColors.TextPrimary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(GhColors.Bg, RoundedCornerShape(6.dp))
                                        .padding(8.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (part.status == ToolCallStatus.PENDING_CONFIRMATION) {
                val editedPayload = if (editingInput && editedInputText.trim() != part.input.trim()) {
                    editedInputText
                } else null
                val suggestionPayload = denySuggestionText.trim().takeIf { showingDenySuggestion && it.isNotEmpty() }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = {
                            showingDenySuggestion = !showingDenySuggestion
                            if (showingDenySuggestion) editingInput = false
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Text(
                            text = if (showingDenySuggestion) "收起指正" else "拒绝并指正",
                            fontSize = 11.5.sp,
                            color = GhColors.Red
                        )
                    }
                    if (part.input.isNotBlank()) {
                        TextButton(
                            onClick = {
                                editingInput = !editingInput
                                if (editingInput) showingDenySuggestion = false
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = null,
                                tint = GhColors.Primary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (editingInput) "收起参数编辑" else "修改参数后放行",
                                fontSize = 11.5.sp,
                                color = GhColors.Primary
                            )
                        }
                    }
                }
                AnimatedVisibility(visible = showingDenySuggestion) {
                    OutlinedTextField(
                        value = denySuggestionText,
                        onValueChange = { denySuggestionText = it },
                        label = { Text("告诉 Copilot 怎么改（随拒绝一并发送）", fontSize = 11.sp) },
                        placeholder = { Text("例如：不要改这个文件，只跑单测", fontSize = 11.5.sp) },
                        maxLines = 3,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = GhColors.Red,
                            unfocusedBorderColor = GhColors.Border,
                            focusedContainerColor = GhColors.Bg,
                            unfocusedContainerColor = GhColors.Bg,
                            focusedTextColor = GhColors.TextPrimary,
                            unfocusedTextColor = GhColors.TextPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    )
                }
                if (part.input.isNotBlank()) {
                    AnimatedVisibility(visible = editingInput) {
                        OutlinedTextField(
                            value = editedInputText,
                            onValueChange = { editedInputText = it },
                            label = { Text("编辑工具参数（放行时提交）", fontSize = 11.sp) },
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                color = GhColors.TextPrimary
                            ),
                            maxLines = 6,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = GhColors.Primary,
                                unfocusedBorderColor = GhColors.Border,
                                focusedContainerColor = GhColors.Bg,
                                unfocusedContainerColor = GhColors.Bg
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (part.confirmationOptions.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        part.confirmationOptions.forEach { opt ->
                            if (opt.isDeny) {
                                OutlinedButton(
                                    onClick = { onConfirmToolCall(false, opt.id, null, suggestionPayload) },
                                    enabled = isLiveConnected,
                                    border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.6f)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Red),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Text(if (suggestionPayload != null) "拒绝并发送建议" else opt.label, fontSize = 12.sp)
                                }
                            } else {
                                Button(
                                    onClick = { onConfirmToolCall(true, opt.id, editedPayload, null) },
                                    enabled = isLiveConnected,
                                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Green),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Text(opt.label, fontSize = 12.sp, color = GhColors.Bg)
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onConfirmToolCall(true, null, editedPayload, null) },
                            enabled = isLiveConnected,
                            colors = ButtonDefaults.buttonColors(containerColor = GhColors.Green),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = GhColors.Bg, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (editedPayload != null) "提交修改并允许" else "允许执行", fontSize = 12.sp, color = GhColors.Bg)
                        }
                        OutlinedButton(
                            onClick = { onConfirmToolCall(false, null, null, suggestionPayload) },
                            enabled = isLiveConnected,
                            border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Red),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (suggestionPayload != null) "拒绝并指正" else "拒绝", fontSize = 12.sp)
                        }
                    }
                }
            } else if (part.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onConfirmToolCallResult(true) },
                        enabled = isLiveConnected,
                        colors = ButtonDefaults.buttonColors(containerColor = GhColors.Green),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                    ) {
                        Text("放行结果", fontSize = 12.sp, color = GhColors.Bg)
                    }
                    OutlinedButton(
                        onClick = { onConfirmToolCallResult(false) },
                        enabled = isLiveConnected,
                        border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Red),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                    ) {
                        Text("拒绝结果", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskCompleteBubble(part: ChatPart.ToolCall) {
    val summary = remember(part.output, part.input, part.intention) {
        AhpParser.extractTaskCompleteSummary(part)
    }
    if (summary.isBlank() && part.status == ToolCallStatus.RUNNING) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            LowPowerSpinner(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = GhColors.Green
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "正在整理任务完成总结...",
                style = MaterialTheme.typography.labelSmall,
                color = GhColors.Green
            )
        }
        return
    }

    val isFailed = part.status == ToolCallStatus.FAILED
    val accent = if (isFailed) GhColors.Red else GhColors.Green
    val headerLabel = if (isFailed) "任务未完成" else "任务完成"

    Surface(
        color = GhColors.Surface,
        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isFailed) Icons.Default.Error else Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = headerLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = accent
                    )
                }
                if (summary.isNotBlank()) {
                    MarkdownContentColumn(summary)
                }
            }
        }
    }
}

/** Draws the element [by] higher and takes that much less height, so what follows moves up too. */
private fun Modifier.liftUp(by: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val shift = by.roundToPx()
    layout(placeable.width, (placeable.height - shift).coerceAtLeast(0)) {
        placeable.place(0, -shift)
    }
}

internal fun copyTextWithToast(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}

@Composable
private fun AssistantMarkdownBubble(content: String) {
    if (content.isBlank()) return
    val context = LocalContext.current
    Surface(
        color = GhColors.Surface,
        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MarkdownContentColumn(content)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().liftUp(4.dp),
                horizontalArrangement = Arrangement.End
            ) {
                val bubbleHaptic = LocalHapticFeedback.current
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            bubbleHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            copyTextWithToast(context, "回复全文", content)
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "复制全文",
                        tint = GhColors.TextSecondary,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text("复制", fontSize = 11.sp, color = GhColors.TextSecondary)
                }
            }
        }
    }
}

@Composable
internal fun MarkdownContentColumn(content: String) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val haptic = LocalHapticFeedback.current
    val linkListener = remember(context, uriHandler) {
        LinkInteractionListener { link ->
            val url = (link as? LinkAnnotation.Url)?.url ?: return@LinkInteractionListener
            runCatching { uriHandler.openUri(url) }
                .onFailure { copyTextWithToast(context, "链接", url) }
        }
    }
    val blocks = remember(content) { parseMarkdownBlocks(content) }
    for (block in blocks) {
        when (block) {
            is MarkdownBlock.CodeBlock -> {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = GhColors.Bg,
                    border = BorderStroke(1.dp, GhColors.Border.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(GhColors.SurfaceVariant.copy(alpha = 0.45f))
                                .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = block.language.ifBlank { "code" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = GhColors.TextSecondary
                            )
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        copyTextWithToast(context, "代码块", block.code)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "复制代码块",
                                    tint = GhColors.Primary,
                                    modifier = Modifier.size(12.dp)
                                )
                                Spacer(Modifier.width(3.dp))
                                Text("复制", fontSize = 10.sp, color = GhColors.Primary)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = GhColors.TextPrimary,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            is MarkdownBlock.TableBlock -> {
                MarkdownTableView(
                    headers = block.headers,
                    rows = block.rows,
                    linkListener = linkListener
                )
            }

            is MarkdownBlock.QuoteBlock -> {
                val formatted = remember(block.text, linkListener) {
                    renderInlineMarkdown(block.text, linkListener)
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = GhColors.SurfaceVariant.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(GhColors.Primary.copy(alpha = 0.7f))
                        )
                        Text(
                            text = formatted,
                            style = MaterialTheme.typography.bodyMedium,
                            lineHeight = 20.sp,
                            color = GhColors.TextSecondary,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            // With the column's 8 dp spacing this matches the blank line the paragraphs had in one Text (21 sp).
            MarkdownBlock.ParagraphGap -> Spacer(Modifier.height(5.dp))

            is MarkdownBlock.ProseBlock -> {
                if (block.text.isNotBlank()) {
                    val formatted = remember(block.text, linkListener) {
                        renderInlineMarkdown(block.text, linkListener)
                    }
                    Text(
                        text = formatted,
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 21.sp,
                        color = GhColors.TextPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownTableView(
    headers: List<String>,
    rows: List<List<String>>,
    linkListener: LinkInteractionListener? = null
) {
    val colCount = headers.size.coerceAtLeast(1)
    val em = with(LocalDensity.current) { 12.sp.toDp() }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
    // Row padding (2 x 4 dp) and the border; each cell also has 2 x 8 dp padding inside its width.
    val available = maxWidth - 10.dp
    val colWidths = remember(headers, rows, available, em) {
        val natural = List(colCount) { col ->
            val cells = listOf(headers.getOrNull(col).orEmpty()) + rows.map { it.getOrNull(col).orEmpty() }
            val units = cells.maxOf { cell -> cell.sumOf { ch -> if (ch.code < 256) 0.55 else 1.0 } }
            (em * units.toFloat() + 18.dp).coerceIn(56.dp, 320.dp)
        }
        fitTableColumns(natural, available, minWidth = 64.dp)
    }
    val needsScroll = colWidths.fold(0.dp) { acc, w -> acc + w } > available + 1.dp
    Column {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = GhColors.Bg,
        border = BorderStroke(1.dp, GhColors.Border.copy(alpha = 0.75f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.horizontalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier
                    .background(GhColors.SurfaceVariant.copy(alpha = 0.7f))
                    .padding(vertical = 7.dp, horizontal = 4.dp)
            ) {
                headers.forEachIndexed { col, cell ->
                    val rendered = remember(cell, linkListener) {
                        renderInlineMarkdown(cell, linkListener)
                    }
                    Text(
                        text = rendered,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = GhColors.TextPrimary,
                        modifier = Modifier
                            .width(colWidths[col])
                            .padding(horizontal = 8.dp)
                    )
                }
            }
            rows.forEachIndexed { rowIdx, row ->
                HorizontalDivider(color = GhColors.Border.copy(alpha = 0.5f), thickness = 0.5.dp)
                Row(
                    modifier = Modifier
                        .background(
                            if (rowIdx % 2 == 1) GhColors.SurfaceVariant.copy(alpha = 0.2f)
                            else GhColors.Bg
                        )
                        .padding(vertical = 6.dp, horizontal = 4.dp)
                ) {
                    for (col in 0 until colCount) {
                        val cell = row.getOrNull(col).orEmpty()
                        val rendered = remember(cell, linkListener) {
                            renderInlineMarkdown(cell, linkListener)
                        }
                        Text(
                            text = rendered,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = GhColors.TextPrimary,
                            modifier = Modifier
                                .width(colWidths[col])
                                .padding(horizontal = 8.dp)
                        )
                    }
                }
            }
        }
    }
    if (needsScroll) {
        Text(
            text = "← 左右滑动查看 →",
            fontSize = 10.sp,
            color = GhColors.TextSecondary,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(top = 2.dp)
        )
    }
    }
    }
}

/**
 * Column widths that fit [available] when they can: short columns keep their natural width and the long
 * ones share the rest equally (water-filling), never below [minWidth]; a table that fits anyway is widened
 * to fill the row. Only when even the minimums do not fit is the result wider than [available] (scrolls).
 */
internal fun fitTableColumns(natural: List<Dp>, available: Dp, minWidth: Dp): List<Dp> {
    if (natural.isEmpty()) return natural
    val total = natural.fold(0.dp) { acc, w -> acc + w }
    if (total <= available) return natural.map { it * (available / total) }
    val result = MutableList(natural.size) { 0.dp }
    var remaining = available
    var left = natural.size
    for (i in natural.indices.sortedBy { natural[it].value }) {
        val share = remaining / left
        val w = if (natural[i] <= share) natural[i] else share
        result[i] = w
        remaining -= w
        left -= 1
    }
    return result.map { maxOf(it, minWidth) }
}

private val INLINE_TOKEN_REGEX = Regex(
    """(`[^`\n]+`|\*\*[^*\n]+\*\*|\[[^\]\n]+]\(https?://(?:[^\s()]|\([^\s()]*\))+\)|https?://[^\s<>"'`\u3000-\u303F\uFF00-\uFFEF]+|~~[^~\n]+~~|(?<!\*)\*(?!\s)(?:[^*\n]*?[^\s*])?\*(?!\*))"""
)

private val TRAILING_URL_PUNCTUATION = setOf(
    '.', ',', ';', ':', '!', '?', ')', ']',
    '。', '，', '、', '；', '：', '！', '？', '）', '】', '》', '」', '』', '”', '’'
)

private val LINK_STYLE = TextLinkStyles(
    style = SpanStyle(
        color = GhColors.Primary,
        textDecoration = TextDecoration.Underline
    )
)

internal fun renderInlineMarkdown(
    raw: String,
    linkListener: LinkInteractionListener? = null
): AnnotatedString = buildAnnotatedString {
    val lines = raw.lines()
    lines.forEachIndexed { lineIdx, rawLine ->
        val trimmed = rawLine.trimStart()
        val headingLevel = when {
            trimmed.startsWith("#### ") -> 4
            trimmed.startsWith("### ") -> 3
            trimmed.startsWith("## ") -> 2
            trimmed.startsWith("# ") -> 1
            else -> 0
        }
        val isHorizontalRule = trimmed.length >= 3 &&
            (trimmed.all { it == '-' || it == ' ' } && trimmed.count { it == '-' } >= 3 ||
                trimmed.all { it == '_' || it == ' ' } && trimmed.count { it == '_' } >= 3)

        if (isHorizontalRule) {
            pushStyle(SpanStyle(color = GhColors.Border))
            append("────────────────")
            pop()
            if (lineIdx < lines.lastIndex) append("\n")
            return@forEachIndexed
        }

        val cleanLine = when {
            headingLevel == 4 -> trimmed.removePrefix("#### ")
            headingLevel == 3 -> trimmed.removePrefix("### ")
            headingLevel == 2 -> trimmed.removePrefix("## ")
            headingLevel == 1 -> trimmed.removePrefix("# ")
            trimmed.startsWith("- ") -> "• " + trimmed.removePrefix("- ")
            trimmed.startsWith("* ") -> "• " + trimmed.removePrefix("* ")
            else -> rawLine
        }

        if (headingLevel > 0) {
            val size = when (headingLevel) {
                1 -> 17.sp
                2 -> 16.sp
                3 -> 15.sp
                else -> 14.sp
            }
            pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = size, color = GhColors.TextPrimary))
        }

        appendInlineFormatted(cleanLine, linkListener)

        if (headingLevel > 0) {
            pop()
        }
        if (lineIdx < lines.lastIndex) {
            append("\n")
        }
    }
}

private fun AnnotatedString.Builder.appendInlineFormatted(
    text: String,
    linkListener: LinkInteractionListener? = null
) {
    var cursor = 0
    for (m in INLINE_TOKEN_REGEX.findAll(text)) {
        if (m.range.first > cursor) {
            append(text.substring(cursor, m.range.first))
        }
        val token = m.value
        when {
            token.startsWith("`") && token.endsWith("`") && token.length > 2 -> {
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = GhColors.Bg,
                        color = GhColors.Primary
                    )
                )
                append(" ")
                append(token.substring(1, token.length - 1))
                append(" ")
                pop()
            }

            token.startsWith("**") && token.endsWith("**") && token.length > 4 -> {
                val inner = token.substring(2, token.length - 2)
                if (inner.startsWith("`") && inner.endsWith("`") && inner.length > 2) {
                    pushStyle(
                        SpanStyle(
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            background = GhColors.Bg,
                            color = GhColors.Primary
                        )
                    )
                    append(" ")
                    append(inner.substring(1, inner.length - 1))
                    append(" ")
                    pop()
                } else {
                    // Parsed again so a link inside bold (e.g. a download link) stays tappable.
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold, color = GhColors.TextPrimary))
                    appendInlineFormatted(inner, linkListener)
                    pop()
                }
            }

            token.startsWith("[") && token.contains("](") && token.endsWith(")") -> {
                val splitIdx = token.indexOf("](")
                val label = token.substring(1, splitIdx)
                val url = token.substring(splitIdx + 2, token.length - 1)
                withLink(
                    LinkAnnotation.Url(
                        url = url,
                        styles = LINK_STYLE,
                        linkInteractionListener = linkListener
                    )
                ) {
                    append(label)
                }
            }

            token.startsWith("http://") || token.startsWith("https://") -> {
                var cleanUrl = token
                var trailing = ""
                while (cleanUrl.isNotEmpty() && cleanUrl.last() in TRAILING_URL_PUNCTUATION) {
                    if (cleanUrl.last() == ')' && cleanUrl.count { it == '(' } >= cleanUrl.count { it == ')' }) break
                    trailing = cleanUrl.last() + trailing
                    cleanUrl = cleanUrl.dropLast(1)
                }
                if (cleanUrl.length > 8) {
                    withLink(
                        LinkAnnotation.Url(
                            url = cleanUrl,
                            styles = LINK_STYLE,
                            linkInteractionListener = linkListener
                        )
                    ) {
                        append(cleanUrl)
                    }
                    if (trailing.isNotEmpty()) append(trailing)
                } else {
                    append(token)
                }
            }

            token.startsWith("~~") && token.endsWith("~~") && token.length > 4 -> {
                pushStyle(
                    SpanStyle(
                        textDecoration = TextDecoration.LineThrough,
                        color = GhColors.TextSecondary
                    )
                )
                append(token.substring(2, token.length - 2))
                pop()
            }

            token.startsWith("*") && token.endsWith("*") && token.length > 2 -> {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(token.substring(1, token.length - 1))
                pop()
            }

            else -> append(token)
        }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}

internal sealed class MarkdownBlock {
    data class CodeBlock(val code: String, val language: String = "") : MarkdownBlock()
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock()
    data class QuoteBlock(val text: String) : MarkdownBlock()
    data class ProseBlock(val text: String) : MarkdownBlock()
    /** Blank line between two paragraphs, which are separate blocks (see parseMarkdownBlocks). */
    data object ParagraphGap : MarkdownBlock()
}

private val TABLE_SEPARATOR_REGEX = Regex("""^\s*\|?(?:\s*:?-{1,}:?\s*\|)+\s*:?-{1,}:?\s*\|?\s*$""")

private fun splitTableRow(line: String): List<String> {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var escaped = false
    var inCodeSpan = false
    for (ch in trimmed) {
        if (escaped) {
            if (ch != '|' && ch != '\\') current.append('\\')
            current.append(ch)
            escaped = false
        } else if (ch == '\\' && !inCodeSpan) {
            escaped = true
        } else if (ch == '`') {
            inCodeSpan = !inCodeSpan
            current.append(ch)
        } else if (ch == '|' && !inCodeSpan) {
            cells.add(current.toString().trim())
            current.clear()
        } else {
            current.append(ch)
        }
    }
    if (escaped) current.append('\\')
    cells.add(current.toString().trim())
    return cells
}

private val PARAGRAPH_BREAK_REGEX = Regex("\n(?:[ \t]*\n)+")

internal fun parseMarkdownBlocks(markdown: String): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    for (seg in splitCodeFences(markdown)) {
        if (seg.isCode) {
            blocks.add(MarkdownBlock.CodeBlock(code = seg.text, language = seg.language))
            continue
        }
        val lines = seg.text.lines()
        val proseBuf = mutableListOf<String>()

        fun flushProse() {
            val joined = proseBuf.joinToString("\n").trim()
            // One block per paragraph: while a reply streams only its last paragraph changes, so the others keep their
            // rendered text (one block re-rendered and re-laid out the whole reply for every delta, ~1 MB each).
            var first = true
            for (paragraph in joined.split(PARAGRAPH_BREAK_REGEX)) {
                // Leading spaces stay: an indented line after a blank one (a list item's paragraph) keeps its indent.
                val text = paragraph.trimEnd()
                if (text.isBlank()) continue
                if (!first) blocks.add(MarkdownBlock.ParagraphGap)
                blocks.add(MarkdownBlock.ProseBlock(text))
                first = false
            }
            proseBuf.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val next = lines.getOrNull(i + 1)

            // GFM table: header with '|' followed by separator row
            if (line.contains('|') && next != null && TABLE_SEPARATOR_REGEX.matches(next)) {
                val headers = splitTableRow(line)
                if (headers.size >= 2) {
                    flushProse()
                    val rows = mutableListOf<List<String>>()
                    i += 2
                    while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                        val cells = splitTableRow(lines[i])
                        val normalized = List(headers.size) { col -> cells.getOrNull(col).orEmpty() }
                        rows.add(normalized)
                        i++
                    }
                    blocks.add(MarkdownBlock.TableBlock(headers = headers, rows = rows))
                    continue
                }
            }

            // Blockquote: consecutive lines starting with '>'
            if (line.trimStart().startsWith(">")) {
                flushProse()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quoteLines.add(lines[i].trimStart().removePrefix(">").removePrefix(" "))
                    i++
                }
                val qText = quoteLines.joinToString("\n").trim()
                if (qText.isNotEmpty()) blocks.add(MarkdownBlock.QuoteBlock(qText))
                continue
            }

            proseBuf.add(line)
            i++
        }
        flushProse()
    }
    return blocks
}

internal data class TextSegment(val text: String, val isCode: Boolean, val language: String = "")

internal fun splitCodeFences(markdown: String): List<TextSegment> {
    val result = mutableListOf<TextSegment>()
    val regex = Regex("```([^\\r\\n]*)\\r?\\n([\\s\\S]*?)```")
    var lastEnd = 0
    for (m in regex.findAll(markdown)) {
        if (m.range.first > lastEnd) {
            val plain = markdown.substring(lastEnd, m.range.first).trim()
            if (plain.isNotEmpty()) result.add(TextSegment(plain, isCode = false))
        }
        result.add(
            TextSegment(
                text = m.groupValues[2].trimEnd(),
                isCode = true,
                language = m.groupValues[1].trim()
            )
        )
        lastEnd = m.range.last + 1
    }
    if (lastEnd < markdown.length) {
        val tail = markdown.substring(lastEnd)
        val unclosed = Regex("^([\\s\\S]*?)```([^\\r\\n]*)\\r?\\n([\\s\\S]*)$").matchEntire(tail)
        if (unclosed != null) {
            val before = unclosed.groupValues[1].trim()
            if (before.isNotEmpty()) result.add(TextSegment(before, isCode = false))
            result.add(
                TextSegment(
                    text = unclosed.groupValues[3].trimEnd(),
                    isCode = true,
                    language = unclosed.groupValues[2].trim()
                )
            )
        } else {
            val plain = tail.trim()
            if (plain.isNotEmpty()) result.add(TextSegment(plain, isCode = false))
        }
    }
    return result
}

/** 12 KB · 1.5 MB */
internal fun formatBytes(bytes: Long): String =
    if (bytes >= 1024L * 1024L) String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else "${(bytes / 1024L).coerceAtLeast(1L)} KB"

/** 8.0s · 42s · 1m · 5m 48s · 2h · 1h 15m */
internal fun formatDuration(ms: Long): String {
    val totalSec = ms.coerceAtLeast(0L) / 1000L
    return when {
        ms < 10_000L -> String.format(java.util.Locale.US, "%.1fs", (ms.coerceAtLeast(0L) / 100L) / 10.0)
        totalSec < 60L -> "${totalSec}s"
        totalSec < 3600L -> if (totalSec % 60L == 0L) "${totalSec / 60L}m" else "${totalSec / 60L}m ${totalSec % 60L}s"
        else -> {
            val minutes = (totalSec % 3600L) / 60L
            if (minutes == 0L) "${totalSec / 3600L}h" else "${totalSec / 3600L}h ${minutes}m"
        }
    }
}

internal fun formatK(n: Long): String = when {
    n >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000L -> String.format(java.util.Locale.US, "%.0fk", n / 1_000.0)
    else -> n.toString()
}

private const val TOOL_OUTPUT_DISPLAY_MAX = 25_000

internal fun toolOutputForDisplay(output: String): String =
    if (output.length <= TOOL_OUTPUT_DISPLAY_MAX) output
    else output.take(8_000) + "\n… [中间省略 ${output.length - 24_000} 字] …\n" + output.takeLast(16_000)
