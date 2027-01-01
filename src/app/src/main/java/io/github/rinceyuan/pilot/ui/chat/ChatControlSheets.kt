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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelPickerBottomSheet(
    liveState: LiveSessionState,
    onSelectModel: (String?) -> Unit,
    onSelectEffort: (String?) -> Unit,
    onSelectContextTier: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val selectedModel = liveState.availableModels.firstOrNull { it.id == liveState.selectedModelId }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = "切换模型与推理强度",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = GhColors.TextPrimary
            )
            Text(
                text = "下一条发送的消息将携带所选模型配置",
                style = MaterialTheme.typography.bodySmall,
                color = GhColors.TextSecondary
            )

            if (selectedModel != null && selectedModel.reasoningEfforts.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "推理强度 (reasoningEffort)",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.Primary
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = liveState.selectedReasoningEffort == null,
                        onClick = { onSelectEffort(null) },
                        label = { Text("默认") }
                    )
                    selectedModel.reasoningEfforts.forEach { eff ->
                        FilterChip(
                            selected = liveState.selectedReasoningEffort == eff,
                            onClick = { onSelectEffort(eff) },
                            label = { Text(eff) }
                        )
                    }
                }
            }

            val availableTiers = selectedModel?.contextTiers.orEmpty()
            val isConcreteNonAutoModel = selectedModel != null && !selectedModel.id.equals("auto", ignoreCase = true)
            val showContextTierSelector = availableTiers.isNotEmpty() ||
                liveState.selectedContextTier != null ||
                isConcreteNonAutoModel
            if (showContextTierSelector) {
                val tierOptions = if (availableTiers.isNotEmpty()) availableTiers else listOf("default", "long_context")
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "上下文窗口 (contextTier)",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.Primary
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = liveState.selectedContextTier == null,
                        onClick = { onSelectContextTier(null) },
                        label = { Text("跟随会话") }
                    )
                    tierOptions.forEach { tier ->
                        val label = when (tier) {
                            "long_context" -> "长上下文 (1M)"
                            "default" -> "标准 (200K)"
                            else -> tier
                        }
                        FilterChip(
                            selected = liveState.selectedContextTier == tier,
                            onClick = { onSelectContextTier(tier) },
                            label = { Text(label) }
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = GhColors.Border)
            Spacer(Modifier.height(8.dp))

            if (liveState.availableModels.isEmpty()) {
                Text(
                    text = "宿主机尚未返回可用模型列表",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 16.dp)
                )
            } else {
                val isSheetLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (isSheetLandscape) 200.dp else 340.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item(key = "default_model") {
                        val isSelected = liveState.selectedModelId == null
                        Surface(
                            onClick = { onSelectModel(null) },
                            color = if (isSelected) GhColors.UserBubble.copy(alpha = 0.25f) else GhColors.Bg,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (isSelected) GhColors.Primary else GhColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("跟随会话默认", style = MaterialTheme.typography.bodyMedium, color = GhColors.TextPrimary)
                                    Text("不覆盖宿主机当前模型", style = MaterialTheme.typography.labelSmall, color = GhColors.TextSecondary)
                                }
                                if (isSelected) {
                                    Icon(Icons.Default.Check, contentDescription = null, tint = GhColors.Primary)
                                }
                            }
                        }
                    }

                    items(liveState.availableModels, key = { "model:${it.id}" }) { model ->
                        val isSelected = liveState.selectedModelId == model.id
                        Surface(
                            onClick = { onSelectModel(model.id) },
                            color = if (isSelected) GhColors.UserBubble.copy(alpha = 0.25f) else GhColors.Bg,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (isSelected) GhColors.Primary else GhColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = model.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = GhColors.TextPrimary
                                    )
                                    val sub = buildString {
                                        append(model.id)
                                        if (model.vendor.isNotBlank()) append(" · ${model.vendor}")
                                        val ctx = model.maxContextWindow
                                        if (ctx != null && ctx > 0) append(" · ${formatK(ctx.toLong())}")
                                        if ("long_context" in model.contextTiers) append(" · 支持 1M")
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = GhColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (isSelected) {
                                    Icon(Icons.Default.Check, contentDescription = null, tint = GhColors.Primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Host automations (定时任务) do not work yet: their entries (session list, session sheet) are hidden until they do. */
internal const val AUTOMATIONS_ENTRY_ENABLED = false

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionControlBottomSheet(
    liveState: LiveSessionState,
    onUpdateMode: (String) -> Unit,
    onUpdateApprovalMode: (String) -> Unit,
    onRefreshBackgroundStatus: () -> Unit = {},
    onRenameSession: (String) -> Unit = {},
    onReadCheckpoint: (Int) -> Unit = {},
    onRepairSandbox: () -> Unit = {},
    onForceDisposeTerminal: (BackgroundWorkItem) -> Unit = {},
    onSetMcpServerRunning: (String, Boolean) -> Unit = { _, _ -> },
    onOpenTerminals: () -> Unit = {},
    onOpenTaskOutput: (String, String) -> Unit = { _, _ -> },
    onSelectAutoTier: (String?) -> Unit = {},
    onOpenAutomations: () -> Unit = {},
    onOpenChangeset: () -> Unit,
    onRequestRestartHost: () -> Unit = {},
    onClearSessionCache: () -> Unit = {},
    onRequestDispose: () -> Unit,
    onDismiss: () -> Unit
) {
    var titleDraft by remember(liveState.sessionTitle) { mutableStateOf(liveState.sessionTitle) }
    var expandedCheckpointNum by remember { mutableStateOf<Int?>(null) }
    var pendingKillTask by remember { mutableStateOf<BackgroundWorkItem?>(null) }

    pendingKillTask?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingKillTask = null },
            containerColor = GhColors.Surface,
            title = { Text("确认强杀终端？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    "将向宿主机发送强制终止指令（forceDisposeTerminal），结束后台任务「${target.label}」。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingKillTask = null
                        onForceDisposeTerminal(target)
                    }
                ) {
                    Text("强制结束", color = GhColors.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingKillTask = null }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }
    val modes = listOf(
        "interactive" to "交互模式",
        "plan" to "计划模式",
        "autopilot" to "自动模式"
    )
    val approvals = listOf(
        "manual" to "手动审批",
        "assisted" to "半自动",
        "allow-all" to "全部放行"
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "会话设置与实时状态",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = GhColors.TextPrimary
            )

            // Session Mode
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("执行模式 (mode)", style = MaterialTheme.typography.labelMedium, color = GhColors.Primary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    modes.forEach { (key, label) ->
                        FilterChip(
                            selected = liveState.sessionMode == key,
                            onClick = { onUpdateMode(key) },
                            label = { Text(label) }
                        )
                    }
                }
            }

            // Approval Mode
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val effNote = liveState.effectiveApprovalMode.takeIf { it.isNotBlank() && it != liveState.approvalMode }
                Text(
                    text = if (effNote != null) "审批策略 (当前生效: $effNote)" else "审批策略 (approvalMode)",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.Primary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    approvals.forEach { (key, label) ->
                        FilterChip(
                            selected = liveState.approvalMode == key || (liveState.approvalMode.isBlank() && liveState.effectiveApprovalMode == key),
                            onClick = { onUpdateApprovalMode(key) },
                            label = { Text(label) }
                        )
                    }
                }
            }

            // Context Usage + 3-segment breakdown + Auto model resolution
            liveState.usageInfo?.takeIf { it.tokenLimit > 0L }?.let { usage ->
                val progress = (usage.currentTokens.toFloat() / usage.tokenLimit.toFloat()).coerceIn(0f, 1f)
                val barColor = when {
                    usage.usagePercent >= 85 -> GhColors.Red
                    usage.usagePercent >= 65 -> GhColors.Yellow
                    else -> GhColors.Green
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("上下文窗口用量", style = MaterialTheme.typography.labelMedium, color = GhColors.TextPrimary)
                        Text(
                            text = "${usage.usagePercent}% (${formatK(usage.currentTokens)} / ${formatK(usage.tokenLimit)})",
                            style = MaterialTheme.typography.labelSmall,
                            color = barColor
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        color = barColor,
                        trackColor = GhColors.Bg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                    if (usage.hasBreakdown) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            usage.systemTokens?.let {
                                Text("系统 ${formatK(it)}", fontSize = 11.sp, color = GhColors.TextSecondary)
                            }
                            usage.toolDefinitionsTokens?.let {
                                Text("工具 ${formatK(it)}", fontSize = 11.sp, color = GhColors.TextSecondary)
                            }
                            usage.conversationTokens?.let {
                                Text("对话 ${formatK(it)}", fontSize = 11.sp, color = GhColors.TextSecondary)
                            }
                        }
                    }
                }
            }

            liveState.autoModeResolution?.let { autoRes ->
                Surface(
                    color = GhColors.Bg,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, GhColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Auto 模型路由：${autoRes.chosenModel}",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.Primary
                        )
                        if (autoRes.selectionReason.isNotBlank()) {
                            Text(
                                text = autoRes.selectionReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = GhColors.TextSecondary
                            )
                        }
                    }
                }
            }

            SessionCreditsAndTiersSection(liveState, onSelectAutoTier)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onOpenTerminals, modifier = Modifier.weight(1f)) { Text("终端") }
                if (AUTOMATIONS_ENTRY_ENABLED) {
                    OutlinedButton(onClick = onOpenAutomations, modifier = Modifier.weight(1f)) { Text("自动化任务") }
                }
            }

            // Background tasks & Autopilot objective status
            if (liveState.backgroundWork.isNotEmpty() || liveState.backgroundTaskHintCount > 0 || liveState.autopilotObjective != null) {
                Surface(
                    color = GhColors.Bg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, GhColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Terminal,
                                    contentDescription = null,
                                    tint = GhColors.Yellow,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "后台任务与自动推进 (${liveState.totalBackgroundTasksCount})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = GhColors.TextPrimary
                                )
                            }
                            TextButton(
                                onClick = onRefreshBackgroundStatus,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp)
                            ) {
                                Text("刷新", fontSize = 11.5.sp, color = GhColors.Primary)
                            }
                        }
                        liveState.autopilotObjective?.let { obj ->
                            if (obj.objective.isNotBlank()) {
                                Text(
                                    text = "Autopilot 目标：${obj.objective}" +
                                        if (obj.status.isNotBlank()) " [${obj.status}]" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = GhColors.Primary
                                )
                            }
                            if (obj.stepSummary.isNotBlank()) {
                                Text(
                                    text = obj.stepSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = GhColors.TextSecondary
                                )
                            }
                        }
                        liveState.backgroundWork.forEach { task ->
                            val isRunning = task.status.equals("running", ignoreCase = true) ||
                                task.status.equals("in_progress", ignoreCase = true)
                            val isKillableTerminal = isRunning && (
                                task.kind.equals("shell", ignoreCase = true) ||
                                    task.kind.equals("terminal", ignoreCase = true) ||
                                    !task.resourceUri.isNullOrBlank()
                                )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "[${task.kind}] ${task.label}",
                                        fontSize = 12.sp,
                                        color = GhColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (task.detail.isNotBlank() && task.detail != task.label) {
                                        Text(
                                            text = task.detail,
                                            fontSize = 11.sp,
                                            color = GhColors.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = task.status,
                                    fontSize = 11.sp,
                                    color = if (isRunning) GhColors.Yellow else GhColors.Green
                                )
                                val outputUri = task.resourceUri?.takeIf { it.startsWith("ahp-terminal:") }
                                if (outputUri != null) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "输出",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = GhColors.Primary,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable { onOpenTaskOutput(outputUri, task.label) }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (isKillableTerminal) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "强杀",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = GhColors.Red,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable { pendingKillTask = task }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Code Changes (clickable to open full Changeset Diff Viewer)
            val ch = liveState.changes
            Surface(
                color = GhColors.Bg,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (ch != null && ch.files > 0) GhColors.Green.copy(alpha = 0.45f) else GhColors.Border),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenChangeset)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Code,
                            contentDescription = null,
                            tint = GhColors.Green,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "代码变更 (Diff)",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = if (ch != null) {
                            if (ch.files > 0) "+${ch.additions} / -${ch.deletions} · ${ch.files}文件"
                            else "+${ch.additions} / -${ch.deletions}"
                        } else "打开",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.Green,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            // The chat header no longer shows the working directory (too long for it): it is here, copyable.
            if (liveState.workingDirectory.isNotBlank()) {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        text = "工作目录：${liveState.workingDirectory}",
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary
                    )
                }
            }

            // Rename Session (`session/titleChanged`)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it },
                    label = { Text("重命名会话", fontSize = 11.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = GhColors.Primary,
                        unfocusedBorderColor = GhColors.Border,
                        focusedContainerColor = GhColors.Bg,
                        unfocusedContainerColor = GhColors.Bg,
                        focusedTextColor = GhColors.TextPrimary,
                        unfocusedTextColor = GhColors.TextPrimary
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onRenameSession(titleDraft) },
                    enabled = titleDraft.trim().isNotEmpty() && titleDraft.trim() != liveState.sessionTitle.trim(),
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Primary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("保存", fontSize = 12.sp, color = GhColors.Bg)
                }
            }

            // Compaction Checkpoints viewer (`extensions/listCheckpoints` & `extensions/readCheckpoint`)
            if (liveState.checkpoints.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "压缩检查点摘要 (${liveState.checkpoints.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextPrimary
                    )
                    liveState.checkpoints.forEach { cp ->
                        val isExp = expandedCheckpointNum == cp.number
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.8.dp, if (isExp) GhColors.Primary.copy(alpha = 0.5f) else GhColors.Border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (isExp) {
                                        expandedCheckpointNum = null
                                    } else {
                                        expandedCheckpointNum = cp.number
                                        if (cp.content == null && !cp.isLoading) {
                                            onReadCheckpoint(cp.number)
                                        }
                                    }
                                }
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "#${cp.number} ${cp.title}",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = GhColors.TextPrimary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (cp.tokensRemoved > 0L || cp.messagesRemoved > 0) {
                                            Text(
                                                text = "释放 ${formatK(cp.tokensRemoved)} tokens · 折叠 ${cp.messagesRemoved} 条消息",
                                                fontSize = 10.5.sp,
                                                color = GhColors.TextSecondary
                                            )
                                        }
                                    }
                                    Icon(
                                        imageVector = if (isExp) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        tint = GhColors.TextSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                if (isExp) {
                                    if (cp.isLoading) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            LowPowerSpinner(modifier = Modifier.size(12.dp), strokeWidth = 1.8.dp, color = GhColors.Primary)
                                            Text("正在读取检查点摘要...", fontSize = 11.sp, color = GhColors.TextSecondary)
                                        }
                                    } else if (!cp.content.isNullOrBlank()) {
                                        SelectionContainer {
                                            Text(
                                                text = cp.content.take(4000),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = GhColors.TextPrimary
                                            )
                                        }
                                    } else if (cp.loadError != null) {
                                        Text(
                                            text = "${cp.loadError}（点此重试）",
                                            fontSize = 11.sp,
                                            color = GhColors.Red,
                                            modifier = Modifier.clickable { onReadCheckpoint(cp.number) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Linked GitHub PRs / Issues (`copilot.githubReferences`)
            if (liveState.githubReferences.isNotEmpty()) {
                val ctx = LocalContext.current
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "关联 GitHub PR / Issue (${liveState.githubReferences.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextPrimary
                    )
                    liveState.githubReferences.forEach { ref ->
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    runCatching {
                                        ctx.startActivity(Intent(Intent.ACTION_VIEW, ref.url.toUri()))
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (ref.referenceType.equals("pr", ignoreCase = true)) "PR" else "Issue",
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = GhColors.Primary
                                )
                                Spacer(Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    val heading = buildString {
                                        if (ref.repository.isNotBlank()) append(ref.repository)
                                        if (ref.number != null) append("#${ref.number}")
                                        if (isEmpty()) append(ref.url)
                                    }
                                    Text(
                                        text = heading,
                                        fontSize = 12.sp,
                                        color = GhColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (ref.title.isNotBlank()) {
                                        Text(
                                            text = ref.title,
                                            fontSize = 11.sp,
                                            color = GhColors.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Text("打开", fontSize = 11.sp, color = GhColors.Primary)
                            }
                        }
                    }
                }
            }

            // MCP Servers
            if (liveState.mcpServers.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "已挂载 MCP 服务 (${liveState.mcpServers.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextPrimary
                    )
                    liveState.mcpServers.forEach { mcp ->
                        val statusLower = mcp.status.lowercase()
                        val dotColor = when (statusLower) {
                            "ready", "connected" -> GhColors.Green
                            "starting", "connecting", "authrequired", "auth_required", "auth-required" -> GhColors.Yellow
                            else -> GhColors.Red
                        }
                        val statusDisplay = when (statusLower) {
                            "ready", "connected" -> "在线"
                            "starting", "connecting" -> "启动中"
                            "authrequired", "auth_required", "auth-required" -> "待授权"
                            "stopped" -> "已停止"
                            else -> mcp.status
                        }
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, GhColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = mcp.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = GhColors.TextPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = statusDisplay,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = dotColor
                                )
                                val canStop = statusLower in setOf("ready", "connected", "starting", "connecting")
                                TextButton(
                                    onClick = { onSetMcpServerRunning(mcp.id, !canStop) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text(if (canStop) "停止" else "启动", fontSize = 11.sp, color = GhColors.Primary)
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = GhColors.Border)

            // Rebuilds this chat's transcript when the cached one is wrong (e.g. bubbles an older version kept).
            OutlinedButton(
                onClick = onClearSessionCache,
                border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("清除本会话缓存并重拉记录")
            }

            // Host Recovery: Restart AHP host process in place to unstick zombie turns while preserving original session
            val canRestartHost = liveState.phase == io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTED
            OutlinedButton(
                onClick = onRequestRestartHost,
                enabled = canRestartHost,
                border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = if (canRestartHost) 0.7f else 0.25f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Yellow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (canRestartHost) "重启宿主机以恢复原会话" else "重启宿主机（需实时连接）")
            }

            // Host Emergency Action: Repair Sandbox
            OutlinedButton(
                onClick = onRepairSandbox,
                border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("修复宿主机沙箱环境")
            }

            Spacer(Modifier.height(4.dp))

            // Dispose Remote Session
            OutlinedButton(
                onClick = onRequestDispose,
                border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.6f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Red),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("关闭并销毁此远程会话")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickSessionSwitcherBottomSheet(
    sessions: List<SessionSummary>,
    currentSessionUri: String?,
    attentionSessions: Map<String, SessionAttention> = emptyMap(),
    hostNameForEnv: (String?) -> String?,
    onSelectSession: (SessionSummary) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "快速切换在线会话 (${sessions.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = GhColors.TextPrimary
            )
            sessions.forEach { s ->
                val isCurrent = !currentSessionUri.isNullOrBlank() &&
                    (s.ahpResourceUri == currentSessionUri || currentSessionUri.endsWith("/${s.id}"))
                val hostLabel = hostNameForEnv(s.environmentId)
                val attention = if (isCurrent) null else attentionSessions[s.id]
                Surface(
                    color = if (isCurrent) GhColors.Primary.copy(alpha = 0.15f) else GhColors.Bg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(
                        1.dp,
                        when {
                            isCurrent -> GhColors.Primary
                            attention == SessionAttention.NEEDS_ATTENTION -> GhColors.Yellow.copy(alpha = 0.7f)
                            attention == SessionAttention.COMPLETED -> GhColors.Green.copy(alpha = 0.65f)
                            else -> GhColors.Border
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            if (isCurrent) onDismiss() else onSelectSession(s)
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        attention == SessionAttention.NEEDS_ATTENTION -> GhColors.Yellow
                                        attention == SessionAttention.COMPLETED -> GhColors.Green
                                        s.state == "in_progress" -> GhColors.Green
                                        else -> GhColors.Primary
                                    }
                                )
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = s.displayTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                color = GhColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOfNotNull(hostLabel, s.displayState, s.id.take(8)).joinToString(" · "),
                                fontSize = 11.sp,
                                color = GhColors.TextSecondary,
                                maxLines = 1
                            )
                        }
                        if (isCurrent) {
                            Text("当前", fontSize = 11.sp, color = GhColors.Primary, fontWeight = FontWeight.SemiBold)
                        } else if (attention != null) {
                            val isNeedsAction = attention == SessionAttention.NEEDS_ATTENTION
                            // Same look as the session list badges: yellow 待办, solid purple 未读.
                            Surface(
                                color = if (isNeedsAction) GhColors.Yellow.copy(alpha = 0.20f) else GhColors.Purple,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = if (isNeedsAction) "待办" else "未读",
                                    fontSize = 10.5.sp,
                                    color = if (isNeedsAction) GhColors.Yellow else GhColors.Bg,
                                    fontWeight = if (isNeedsAction) FontWeight.SemiBold else FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun RemoteFilePreviewDialog(
    fileContent: RemoteFileContent,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface,
        title = {
            Column {
                Text(
                    text = fileContent.displayName,
                    color = GhColors.TextPrimary,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = fileContent.uri,
                    color = GhColors.TextSecondary,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 420.dp)
            ) {
                when {
                    fileContent.isLoading -> {
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            LowPowerSpinner(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                            Text("正在通过 resourceRead 读取远程文件...", fontSize = 12.sp, color = GhColors.TextSecondary)
                        }
                    }
                    !fileContent.errorMessage.isNullOrBlank() -> {
                        Text(fileContent.errorMessage, color = GhColors.Red, fontSize = 12.sp)
                    }
                    else -> {
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.8.dp, GhColors.Border),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            SelectionContainer {
                                Text(
                                    text = fileContent.text.orEmpty().take(60_000),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = GhColors.TextPrimary,
                                    modifier = Modifier
                                        .verticalScroll(rememberScrollState())
                                        .horizontalScroll(rememberScrollState())
                                        .padding(10.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = GhColors.Primary)
            }
        }
    )
}
