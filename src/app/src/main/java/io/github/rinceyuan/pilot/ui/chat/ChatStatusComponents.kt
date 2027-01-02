package io.github.rinceyuan.pilot.ui.chat

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
internal fun LiveStatusStrip(
    liveState: LiveSessionState,
    onClickModel: () -> Unit,
    onClickSessionInfo: () -> Unit,
    onClickApproveAll: () -> Unit,
    onClickPlan: () -> Unit,
    onClickChanges: () -> Unit
) {
    Surface(
        color = GhColors.Surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            LiveStatusPills(
                liveState = liveState,
                onClickModel = onClickModel,
                onClickSessionInfo = onClickSessionInfo,
                onClickApproveAll = onClickApproveAll,
                onClickPlan = onClickPlan,
                onClickChanges = onClickChanges,
                compact = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    // Pills sit high in the strip (the header above is 42 dp); the room below them is the strip's own
                    // padding rather than a gap of background colour before the messages.
                    .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 6.dp)
            )
            HorizontalDivider(color = GhColors.Border)
        }
    }
}

@Composable
internal fun LiveStatusPills(
    liveState: LiveSessionState,
    onClickModel: () -> Unit,
    onClickSessionInfo: () -> Unit,
    onClickApproveAll: () -> Unit,
    onClickPlan: () -> Unit,
    onClickChanges: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val modelLabel = remember(
        liveState.selectedModelId,
        liveState.selectedReasoningEffort,
        liveState.selectedContextTier,
        liveState.availableModels,
        liveState.autoModeResolution
    ) {
        val m = liveState.availableModels.firstOrNull { it.id == liveState.selectedModelId }
        val base = m?.name ?: liveState.selectedModelId ?: "默认模型"
        val chosenAutoModel = liveState.autoModeResolution?.chosenModel
        val resolvedSuffix = if (liveState.selectedModelId.equals("auto", ignoreCase = true) &&
            !chosenAutoModel.isNullOrBlank()
        ) "→$chosenAutoModel" else ""
        val tierTag = formatContextTierShortLabel(liveState.selectedContextTier)
        val effort = liveState.selectedReasoningEffort?.takeIf { it.isNotBlank() }
        buildString {
            append(base)
            append(resolvedSuffix)
            if (tierTag != null) append(" · $tierTag")
            if (effort != null) append(" · $effort")
        }
    }
    val modeLabel = when (liveState.sessionMode) {
        "autopilot" -> "自动模式"
        "plan" -> "计划模式"
        "interactive" -> "交互模式"
        "" -> ""
        else -> liveState.sessionMode
    }
    val usage = liveState.usageInfo
    val changes = liveState.changes
    val pillShape = RoundedCornerShape(6.dp)
    val fontSize = if (compact) 10.sp else 10.5.sp
    val lineHeight = if (compact) 12.sp else 13.sp
    val hPad = if (compact) 5.dp else 6.dp
    val vPad = if (compact) 1.5.dp else 2.dp

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Model & effort selector pill
        Surface(
            color = GhColors.SurfaceVariant,
            shape = pillShape,
            border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.45f)),
            modifier = Modifier
                .clip(pillShape)
                .clickable(onClick = onClickModel)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.SmartToy,
                    contentDescription = null,
                    tint = GhColors.Primary,
                    modifier = Modifier.size(if (compact) 11.dp else 12.dp)
                )
                Spacer(Modifier.width(3.dp))
                Text(
                    text = modelLabel,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = GhColors.TextPrimary
                )
            }
        }

        // Mode pill
        if (modeLabel.isNotBlank()) {
            Surface(
                color = GhColors.SurfaceVariant,
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Border),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickSessionInfo)
            ) {
                Text(
                    text = modeLabel,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = GhColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad)
                )
            }
        }

        // One-tap Approve-All toggle pill
        run {
            val approveAll = liveState.isApproveAllEnabled
            val pillColor = if (approveAll) GhColors.Green else GhColors.TextSecondary
            Surface(
                color = if (approveAll) GhColors.Green.copy(alpha = 0.14f) else GhColors.SurfaceVariant,
                shape = pillShape,
                border = BorderStroke(
                    0.8.dp,
                    if (approveAll) GhColors.Green.copy(alpha = 0.45f) else GhColors.Border
                ),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickApproveAll)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = pillColor,
                        modifier = Modifier.size(if (compact) 11.dp else 12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = if (approveAll) "免审批" else "需审批",
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = pillColor
                    )
                }
            }
        }

        // Co-presence indicator when desktop CLI / other client is also active
        if (!compact && liveState.otherActiveClients.isNotEmpty()) {
            Surface(
                color = GhColors.Primary.copy(alpha = 0.12f),
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.35f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.LaptopMac,
                        contentDescription = null,
                        tint = GhColors.Primary,
                        modifier = Modifier.size(11.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = "桌面同屏(${liveState.otherActiveClients.size})",
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = GhColors.Primary
                    )
                }
            }
        }

        // Plan & TODO pill
        run {
            val todos = liveState.planState.todos
            val doneCount = todos.count { it.status == "done" }
            val planLabel = if (todos.isNotEmpty()) "Plan $doneCount/${todos.size}" else "Plan"
            Surface(
                color = GhColors.SurfaceVariant,
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Border),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickPlan)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Checklist,
                        contentDescription = null,
                        tint = if (todos.isNotEmpty()) GhColors.Green else GhColors.TextSecondary,
                        modifier = Modifier.size(if (compact) 11.dp else 12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = planLabel,
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = GhColors.TextPrimary
                    )
                }
            }
        }

        // Running background tasks badge (tap to view details in SessionControlBottomSheet)
        if (liveState.totalBackgroundTasksCount > 0) {
            Surface(
                color = GhColors.Yellow.copy(alpha = 0.14f),
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Yellow.copy(alpha = 0.45f)),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickSessionInfo)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Terminal,
                        contentDescription = null,
                        tint = GhColors.Yellow,
                        modifier = Modifier.size(if (compact) 11.dp else 12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = "后台×${liveState.totalBackgroundTasksCount}",
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = GhColors.Yellow
                    )
                }
            }
        }

        // Compaction active badge
        if (liveState.compaction.isCompacting) {
            Surface(
                color = GhColors.Yellow.copy(alpha = 0.16f),
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Yellow.copy(alpha = 0.55f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LowPowerSpinner(
                        modifier = Modifier.size(if (compact) 9.dp else 10.dp),
                        strokeWidth = 1.6.dp,
                        color = GhColors.Yellow
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "压缩中",
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = GhColors.Yellow
                    )
                }
            }
        }

        // Context window usage pill
        if (usage != null && usage.tokenLimit > 0L) {
            val pctColor = when {
                usage.usagePercent >= 85 -> GhColors.Red
                usage.usagePercent >= 65 -> GhColors.Yellow
                else -> GhColors.Green
            }
            Surface(
                color = pctColor.copy(alpha = 0.14f),
                shape = pillShape,
                border = BorderStroke(0.8.dp, pctColor.copy(alpha = 0.35f)),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickSessionInfo)
            ) {
                Text(
                    text = if (compact) "${usage.usagePercent}%" else "${usage.usagePercent}% · ${formatK(usage.currentTokens)}/${formatK(usage.tokenLimit)}",
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = pctColor,
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad)
                )
            }
        }

        // Changes summary pill (tap to open Changeset Diff Viewer)
        val hasChanges = (changes != null && (changes.files > 0 || changes.additions > 0 || changes.deletions > 0)) ||
            liveState.changesets.isNotEmpty()
        if (!compact && hasChanges) {
            val pillLabel = if (changes != null && (changes.files > 0 || changes.additions > 0 || changes.deletions > 0)) {
                if (changes.files > 0) {
                    "+${changes.additions} -${changes.deletions} · ${changes.files}文件"
                } else {
                    "+${changes.additions} -${changes.deletions}"
                }
            } else {
                "变更 Diff"
            }
            Surface(
                color = GhColors.Green.copy(alpha = 0.10f),
                shape = pillShape,
                border = BorderStroke(0.8.dp, GhColors.Green.copy(alpha = 0.4f)),
                modifier = Modifier
                    .clip(pillShape)
                    .clickable(onClick = onClickChanges)
            ) {
                Text(
                    text = pillLabel,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    color = GhColors.Green,
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad)
                )
            }
        }
    }
}

@Composable
internal fun PendingMessagesStrip(
    pendingMessages: List<PendingChatMessage>,
    isLandscape: Boolean,
    onCancelPending: (String, String) -> Unit,
    onReorderQueued: (List<String>) -> Unit,
    /** Set while the turn waits on background work: the host will not read steering until that work ends. */
    steeringBlockedNote: String? = null,
    onWithdrawPending: ((String, String) -> Unit)? = null
) {
    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    val queuedIds = remember(pendingMessages) {
        pendingMessages.filter { it.kind != "steering" }.map { it.id }
    }
    val steeringBlocked = steeringBlockedNote != null && pendingMessages.any { it.kind == "steering" }
    if (steeringBlocked) {
        Text(
            text = steeringBlockedNote.orEmpty(),
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = GhColors.Yellow,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isLandscape) Modifier.windowInsetsPadding(horizontalCutout) else Modifier)
                .padding(start = if (isLandscape) 8.dp else 12.dp, end = 12.dp, top = 2.dp)
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isLandscape) Modifier.windowInsetsPadding(horizontalCutout) else Modifier)
            .horizontalScroll(rememberScrollState())
            .padding(
                horizontal = if (isLandscape) 8.dp else 12.dp,
                vertical = if (isLandscape) 3.dp else 4.dp
            ),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        pendingMessages.forEach { pm ->
            val isSteering = pm.kind == "steering"
            val label = if (isSteering) "插队" else "排队中"
            val accent = if (isSteering) GhColors.Yellow else GhColors.Primary
            val qIdx = if (isSteering) -1 else queuedIds.indexOf(pm.id)
            val canMoveLeft = !isSteering && qIdx > 0
            val canMoveRight = !isSteering && qIdx >= 0 && qIdx < queuedIds.lastIndex

            Surface(
                color = accent.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.8.dp, accent.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(start = 7.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$label · ${pm.text.replace('\n', ' ').take(32)}",
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = GhColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (canMoveLeft) {
                        Spacer(Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    val reordered = queuedIds.toMutableList()
                                    val tmp = reordered[qIdx - 1]
                                    reordered[qIdx - 1] = reordered[qIdx]
                                    reordered[qIdx] = tmp
                                    onReorderQueued(reordered)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = "前移排队顺序",
                                tint = GhColors.TextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    if (canMoveRight) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    val reordered = queuedIds.toMutableList()
                                    val tmp = reordered[qIdx + 1]
                                    reordered[qIdx + 1] = reordered[qIdx]
                                    reordered[qIdx] = tmp
                                    onReorderQueued(reordered)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = "后移排队顺序",
                                tint = GhColors.TextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    if (pm.handedOff) {
                        Text("已交给 Copilot", fontSize = 11.sp, color = GhColors.TextSecondary, maxLines = 1)
                    } else Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable {
                                if (isSteering && steeringBlocked && onWithdrawPending != null) {
                                    onWithdrawPending(pm.id, pm.kind)
                                } else {
                                    onCancelPending(pm.id, pm.kind)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = if (isSteering && steeringBlocked) "撤回到输入框" else "取消排队消息",
                            tint = GhColors.TextSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

internal val QuickReplyPhrases = listOf("确认", "暂停", "继续", "排查下有没有bug")

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QuickReplyBar(
    canSend: Boolean,
    onQuickSend: (String) -> Unit,
    modifier: Modifier = Modifier,
    phrases: List<String> = QuickReplyPhrases,
    resolvedPhrases: List<ResolvedQuickPhrase>? = null,
    onManagePhrases: () -> Unit = {},
    inline: Boolean = false,
    compact: Boolean = inline,
    /** Long press on a phrase opens its menu (pin, move, remove); null = no menu. */
    onPhraseAction: ((ResolvedQuickPhrase, QuickPhraseAction) -> Unit)? = null
) {
    val items = resolvedPhrases ?: phrases.map { ResolvedQuickPhrase(it, QuickPhraseSource.GLOBAL) }
    val rowModifier = if (inline) {
        modifier.horizontalScroll(rememberScrollState())
    } else {
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 3.dp)
    }
    val chipMinHeight = if (compact) 30.dp else 34.dp
    val chipShape = RoundedCornerShape(if (compact) 8.dp else 9.dp)
    Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val textColor = if (canSend) GhColors.TextPrimary else GhColors.TextSecondary
        items.forEach { item ->
            val isSessionSpecific = item.isSessionSpecific
            var menuOpen by remember(item.text) { mutableStateOf(false) }
            Box {
            Surface(
                color = if (isSessionSpecific) GhColors.Primary.copy(alpha = 0.08f) else GhColors.SurfaceVariant,
                shape = chipShape,
                border = BorderStroke(
                    0.8.dp,
                    if (isSessionSpecific) GhColors.Primary.copy(alpha = 0.42f) else GhColors.Border
                ),
                modifier = Modifier
                    .heightIn(min = chipMinHeight)
                    .clip(chipShape)
                    .combinedClickable(
                        onClick = { onQuickSend(item.text) },
                        onLongClick = if (onPhraseAction != null) ({ menuOpen = true }) else null
                    )
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(
                        horizontal = if (compact) 9.dp else 12.dp,
                        vertical = if (compact) 5.dp else 7.dp
                    )
                ) {
                    Text(
                        text = item.text,
                        fontSize = if (compact) 12.sp else 13.sp,
                        lineHeight = if (compact) 16.sp else 17.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isSessionSpecific && canSend) GhColors.Primary else textColor,
                        maxLines = 1
                    )
                }
            }
            if (onPhraseAction != null) {
                QuickPhraseMenu(
                    item = item,
                    expanded = menuOpen,
                    vertical = false,
                    onDismiss = { menuOpen = false },
                    onAction = { action ->
                        menuOpen = false
                        onPhraseAction(item, action)
                    }
                )
            }
            }
        }
        Surface(
            color = GhColors.Primary.copy(alpha = 0.12f),
            shape = chipShape,
            border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.4f)),
            modifier = Modifier
                .heightIn(min = chipMinHeight)
                .clip(chipShape)
                .clickable(onClick = onManagePhrases)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(
                    horizontal = if (compact) 7.dp else 9.dp,
                    vertical = if (compact) 5.dp else 7.dp
                )
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "自定义快捷指令",
                    tint = GhColors.Primary,
                    modifier = Modifier.size(if (compact) 15.dp else 17.dp)
                )
            }
        }
    }
}

enum class QuickPhraseAction { PIN, MOVE_BACK, MOVE_FORWARD, REMOVE, HIDE }

/** Long-press menu of a quick phrase; what it offers depends on where the phrase comes from. */
@Composable
private fun QuickPhraseMenu(
    item: ResolvedQuickPhrase,
    expanded: Boolean,
    vertical: Boolean,
    onDismiss: () -> Unit,
    onAction: (QuickPhraseAction) -> Unit
) {
    val actions = when (item.source) {
        QuickPhraseSource.GLOBAL -> listOf(
            QuickPhraseAction.PIN to "固定到本会话",
            QuickPhraseAction.MOVE_BACK to if (vertical) "上移" else "左移",
            QuickPhraseAction.MOVE_FORWARD to if (vertical) "下移" else "右移",
            QuickPhraseAction.REMOVE to "删除"
        )
        QuickPhraseSource.SESSION_PINNED -> listOf(
            QuickPhraseAction.MOVE_BACK to if (vertical) "上移" else "左移",
            QuickPhraseAction.MOVE_FORWARD to if (vertical) "下移" else "右移",
            QuickPhraseAction.REMOVE to "取消固定"
        )
        QuickPhraseSource.AUTO_LEARNED -> listOf(
            QuickPhraseAction.PIN to "固定到本会话",
            QuickPhraseAction.HIDE to "不再推荐"
        )
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, containerColor = GhColors.Surface) {
        actions.forEach { (action, label) ->
            DropdownMenuItem(
                text = {
                    Text(
                        label,
                        fontSize = 13.sp,
                        color = if (action == QuickPhraseAction.REMOVE || action == QuickPhraseAction.HIDE) GhColors.Red else GhColors.TextPrimary
                    )
                },
                onClick = { onAction(action) }
            )
        }
    }
}

/** Landscape: the quick phrases as a narrow column at the side of the chat (see ChatScreen). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QuickReplyColumn(
    items: List<ResolvedQuickPhrase>,
    canSend: Boolean,
    onQuickSend: (String) -> Unit,
    onManagePhrases: () -> Unit,
    modifier: Modifier = Modifier,
    onPhraseAction: ((ResolvedQuickPhrase, QuickPhraseAction) -> Unit)? = null
) {
    val chipShape = RoundedCornerShape(8.dp)
    val textColor = if (canSend) GhColors.TextPrimary else GhColors.TextSecondary
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 5.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        items.forEach { item ->
            val special = item.isSessionSpecific
            var menuOpen by remember(item.text) { mutableStateOf(false) }
            Box {
            Surface(
                color = if (special) GhColors.Primary.copy(alpha = 0.08f) else GhColors.SurfaceVariant,
                shape = chipShape,
                border = BorderStroke(0.8.dp, if (special) GhColors.Primary.copy(alpha = 0.42f) else GhColors.Border),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 32.dp)
                    .clip(chipShape)
                    .combinedClickable(
                        onClick = { onQuickSend(item.text) },
                        onLongClick = if (onPhraseAction != null) ({ menuOpen = true }) else null
                    )
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {
                    Text(
                        text = item.text,
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (special && canSend) GhColors.Primary else textColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
            if (onPhraseAction != null) {
                QuickPhraseMenu(
                    item = item,
                    expanded = menuOpen,
                    vertical = true,
                    onDismiss = { menuOpen = false },
                    onAction = { action ->
                        menuOpen = false
                        onPhraseAction(item, action)
                    }
                )
            }
            }
        }
        Surface(
            color = GhColors.Primary.copy(alpha = 0.12f),
            shape = chipShape,
            border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.4f)),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 30.dp)
                .clip(chipShape)
                .clickable(onClick = onManagePhrases)
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 5.dp)) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "自定义快捷指令",
                    tint = GhColors.Primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
internal fun ManageQuickPhrasesDialog(
    phrases: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
    onMove: (phrase: String, delta: Int) -> Unit = { _, _ -> },
    sessionPinnedPhrases: List<String>? = null,
    onAddSessionPhrase: ((String) -> Unit)? = null,
    onRemoveSessionPhrase: ((String) -> Unit)? = null,
    onMoveSessionPhrase: ((String, Int) -> Unit)? = null,
    /** Phrases currently learned from this session's history (shown in the session tab, removable). */
    learnedPhrases: List<String> = emptyList(),
    onHideLearnedPhrase: ((String) -> Unit)? = null
) {
    val supportsSessionScope = sessionPinnedPhrases != null && onAddSessionPhrase != null && onRemoveSessionPhrase != null
    var editingSessionScope by remember(supportsSessionScope) { mutableStateOf(supportsSessionScope) }
    var newPhrase by remember { mutableStateOf("") }
    val activePhrases = if (editingSessionScope && supportsSessionScope) sessionPinnedPhrases else phrases
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = { Text("自定义快捷指令", color = GhColors.TextPrimary) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (supportsSessionScope) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(true to "当前会话专属", false to "全局默认").forEach { (isSession, label) ->
                            val selected = editingSessionScope == isSession
                            Surface(
                                color = if (selected) GhColors.Primary.copy(alpha = 0.16f) else GhColors.Bg,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, if (selected) GhColors.Primary else GhColors.Border),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { editingSessionScope = isSession }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 6.dp)
                                ) {
                                    Text(
                                        text = label,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) GhColors.Primary else GhColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        text = if (editingSessionScope) {
                            "优先展示在当前会话最前面；下方也会展示自动学到的常用短句，可固定或删除。"
                        } else {
                            "作为兜底快捷指令排在常用短句之后；可点击 × 删除不需要的系统默认项，或用 ↑↓ 调整顺序。"
                        },
                        fontSize = 11.sp,
                        color = GhColors.TextSecondary
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = newPhrase,
                        onValueChange = { newPhrase = it },
                        placeholder = { Text("如：/compact 或 跑单测并修复", fontSize = 12.sp) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = GhColors.Primary,
                            unfocusedBorderColor = GhColors.Border,
                            focusedTextColor = GhColors.TextPrimary,
                            unfocusedTextColor = GhColors.TextPrimary
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (newPhrase.isNotBlank()) {
                                if (editingSessionScope && onAddSessionPhrase != null) {
                                    onAddSessionPhrase(newPhrase)
                                } else {
                                    onAdd(newPhrase)
                                }
                                newPhrase = ""
                            }
                        },
                        enabled = newPhrase.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = GhColors.Primary),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("添加", fontSize = 12.sp, color = GhColors.Bg)
                    }
                }
                if (activePhrases.isEmpty()) {
                    Text(
                        text = if (editingSessionScope) "当前会话还没有手动固定的快捷指令。本会话共 2 个位置，空着的会推荐本会话常用短句；固定 1 条就只推荐 1 条，固定满 2 条不再推荐。" else "暂无全局快捷指令。",
                        fontSize = 12.sp,
                        color = GhColors.TextSecondary
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        activePhrases.forEachIndexed { index, p ->
                            Surface(
                                color = GhColors.Bg,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(0.8.dp, GhColors.Border),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = p,
                                        color = GhColors.TextPrimary,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    val move: ((String, Int) -> Unit)? = if (editingSessionScope) onMoveSessionPhrase else onMove
                                    if (move != null) {
                                        IconButton(
                                            onClick = { move(p, -1) },
                                            enabled = index > 0,
                                            modifier = Modifier.size(26.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.KeyboardArrowUp,
                                                contentDescription = "上移",
                                                tint = if (index > 0) GhColors.TextSecondary else GhColors.Border,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = { move(p, 1) },
                                            enabled = index < activePhrases.lastIndex,
                                            modifier = Modifier.size(26.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.KeyboardArrowDown,
                                                contentDescription = "下移",
                                                tint = if (index < activePhrases.lastIndex) GhColors.TextSecondary else GhColors.Border,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            if (editingSessionScope && onRemoveSessionPhrase != null) {
                                                onRemoveSessionPhrase(p)
                                            } else {
                                                onRemove(p)
                                            }
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "删除",
                                            tint = GhColors.Red,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (editingSessionScope && learnedPhrases.isNotEmpty() && onHideLearnedPhrase != null) {
                    Text(
                        text = "最近常用（自动）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.TextSecondary
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        learnedPhrases.forEach { p ->
                            Surface(
                                color = GhColors.Bg,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(0.8.dp, GhColors.Border),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = p,
                                        color = GhColors.TextSecondary,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (onAddSessionPhrase != null) {
                                        TextButton(
                                            onClick = { onAddSessionPhrase(p) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(26.dp)
                                        ) {
                                            Text("固定", fontSize = 12.sp, color = GhColors.Primary)
                                        }
                                    }
                                    IconButton(
                                        onClick = { onHideLearnedPhrase(p) },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "不再推荐",
                                            tint = GhColors.Red,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成", color = GhColors.Primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onReset) {
                Text("恢复默认", color = GhColors.TextSecondary)
            }
        }
    )
}

@Composable
internal fun ConnectionProgressCard(
    progress: ConnectionProgress,
    compact: Boolean,
    onRetry: () -> Unit
) {
    val startMs = remember(progress.startedAtMs) {
        if (progress.startedAtMs > 0L) progress.startedAtMs else System.currentTimeMillis()
    }
    var elapsedMs by remember(startMs) { mutableLongStateOf(0L) }
    LaunchedEffect(startMs) {
        while (true) {
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            delay(500L)
        }
    }

    val elapsedSec = elapsedMs / 1000.0
    val elapsedText = formatDuration(elapsedMs)
    val steps = progress.steps

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 360.dp),
        colors = CardDefaults.cardColors(containerColor = GhColors.Surface),
        border = BorderStroke(1.dp, GhColors.Border),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = if (compact) 14.dp else 18.dp,
                vertical = if (compact) 12.dp else 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                LowPowerSpinner(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = GhColors.Primary
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = progress.title.ifBlank { "正在建立实时连接" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = GhColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = elapsedText,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (elapsedSec >= 8.0) GhColors.Yellow else GhColors.TextSecondary
                )
            }

            if (steps.isNotEmpty()) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = GhColors.Primary,
                    trackColor = GhColors.SurfaceVariant
                )

                Column(verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)) {
                    steps.forEach { step ->
                        val isDone = step.state == ConnectStepState.DONE
                        val isActive = step.state == ConnectStepState.ACTIVE
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier.size(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                when (step.state) {
                                    ConnectStepState.DONE -> Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = GhColors.Green,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    ConnectStepState.ACTIVE -> LowPowerSpinner(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.8.dp,
                                        color = GhColors.Primary
                                    )
                                    ConnectStepState.PENDING -> Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(GhColors.Border)
                                    )
                                }
                            }
                            Spacer(Modifier.width(9.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = step.label,
                                    fontSize = if (compact) 12.sp else 13.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                    color = when {
                                        isActive -> GhColors.TextPrimary
                                        isDone -> GhColors.TextSecondary
                                        else -> GhColors.TextSecondary.copy(alpha = 0.55f)
                                    }
                                )
                                if (isActive && step.detail.isNotBlank()) {
                                    Text(
                                        text = step.detail,
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        color = GhColors.Primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = "正在准备加密通道...",
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
            }

            if (elapsedSec >= 6.0) {
                HorizontalDivider(color = GhColors.Border)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (progress.activeStep?.label == "同步对话记录") {
                            "会话历史较长，正在持续拉取..."
                        } else {
                            "连接耗时偏长，可尝试重新握手"
                        },
                        fontSize = 11.5.sp,
                        color = GhColors.TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("重试", color = GhColors.Primary, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SteeringToggleChip(
    sendAsSteering: Boolean,
    onToggle: () -> Unit,
    compact: Boolean
) {
    val shape = RoundedCornerShape(if (compact) 8.dp else 9.dp)
    val accent = if (sendAsSteering) GhColors.Yellow else GhColors.TextSecondary
    Surface(
        color = if (sendAsSteering) GhColors.Yellow.copy(alpha = 0.18f) else GhColors.SurfaceVariant,
        shape = shape,
        border = BorderStroke(0.8.dp, if (sendAsSteering) GhColors.Yellow.copy(alpha = 0.7f) else GhColors.Border),
        modifier = Modifier
            .heightIn(min = if (compact) 30.dp else 34.dp)
            .clip(shape)
            .clickable(onClick = onToggle)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(
                horizontal = if (compact) 8.dp else 10.dp,
                vertical = if (compact) 5.dp else 7.dp
            )
        ) {
            Text(
                text = if (sendAsSteering) "插队" else "排队",
                fontSize = if (compact) 11.5.sp else 12.5.sp,
                lineHeight = if (compact) 15.sp else 16.sp,
                fontWeight = if (sendAsSteering) FontWeight.SemiBold else FontWeight.Medium,
                color = accent,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun PendingApprovalStickyBar(
    tool: ChatPart.ToolCall,
    isLandscape: Boolean,
    onJumpToTool: () -> Unit = {},
    onApprove: (String?) -> Unit,
    onDeny: (String?) -> Unit
) {
    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    val firstApproveOption = tool.confirmationOptions.firstOrNull { !it.isDeny }
    val firstDenyOption = tool.confirmationOptions.firstOrNull { it.isDeny }
    Surface(
        color = GhColors.Yellow.copy(alpha = 0.15f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isLandscape) Modifier.windowInsetsPadding(horizontalCutout) else Modifier)
                .padding(horizontal = if (isLandscape) 8.dp else 12.dp, vertical = if (isLandscape) 4.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onJumpToTool)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.GppMaybe,
                    contentDescription = null,
                    tint = GhColors.Yellow,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "待审批: ${tool.displayName} · 查看",
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = GhColors.Yellow,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Surface(
                color = GhColors.Green,
                shape = RoundedCornerShape(7.dp),
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .clickable { onApprove(firstApproveOption?.id) }
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (tool.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION) "放行" else "允许",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Bg
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Surface(
                color = GhColors.Red.copy(alpha = 0.18f),
                shape = RoundedCornerShape(7.dp),
                border = BorderStroke(0.8.dp, GhColors.Red.copy(alpha = 0.6f)),
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .clickable { onDeny(firstDenyOption?.id) }
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "拒绝",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Red
                    )
                }
            }
        }
    }
}

@Composable
internal fun CompletionsStrip(
    completions: List<ChatCompletionItem>,
    isLandscape: Boolean,
    onSelect: (ChatCompletionItem) -> Unit
) {
    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isLandscape) Modifier.windowInsetsPadding(horizontalCutout) else Modifier)
            .background(GhColors.Bg.copy(alpha = 0.7f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = if (isLandscape) 8.dp else 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        completions.forEach { item ->
            val shape = RoundedCornerShape(7.dp)
            Surface(
                color = GhColors.SurfaceVariant,
                shape = shape,
                border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .clip(shape)
                    .clickable { onSelect(item) }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val isCommandToken = item.label.startsWith("/") || item.label.startsWith("@") || item.label.startsWith("#")
                    Text(
                        text = item.label,
                        fontSize = 11.5.sp,
                        fontWeight = if (isCommandToken) FontWeight.SemiBold else FontWeight.Medium,
                        fontFamily = if (isCommandToken) FontFamily.Monospace else FontFamily.Default,
                        color = GhColors.Primary,
                        maxLines = 1
                    )
                    if (!item.detail.isNullOrBlank()) {
                        Text(
                            text = item.detail,
                            fontSize = 10.sp,
                            color = GhColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 160.dp)
                        )
                    }
                }
            }
        }
    }
}

internal fun formatContextTierShortLabel(contextTier: String?): String? {
    val clean = contextTier?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "long_context" -> "1M"
        "default" -> "200K"
        else -> clean
    }
}
