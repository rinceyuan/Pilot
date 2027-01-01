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
import io.github.rinceyuan.pilot.data.ChangesetDescriptor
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
import io.github.rinceyuan.pilot.data.SessionChangesSummary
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
internal fun PlanBottomSheet(
    planState: SessionPlanState,
    onRefresh: () -> Unit,
    onUpdatePlan: (String) -> Unit = {},
    onDeletePlan: () -> Unit = {},
    onDismiss: () -> Unit
) {
    var editing by remember { mutableStateOf(false) }
    var draftContent by remember { mutableStateOf(planState.content) }
    // The user changed the draft and it is not on the host yet (still typing, or the save failed).
    var draftDirty by remember { mutableStateOf(false) }
    var savePending by remember { mutableStateOf(false) }
    var saveAttempt by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    // A fetch landing while the user types must not replace the text; a save that landed matches the draft.
    LaunchedEffect(planState.content) {
        if (!draftDirty || planState.content == draftContent) {
            draftContent = planState.content
            draftDirty = false
        }
    }
    // When a save finishes: success puts the draft on the host; a failure keeps the text and reopens the editor.
    LaunchedEffect(saveAttempt, savePending, planState.isLoading, planState.errorMessage) {
        if (!savePending || planState.isLoading) return@LaunchedEffect
        if (planState.errorMessage?.startsWith("保存计划失败") == true) {
            savePending = false
            editing = true
        } else if (planState.content == draftContent) {
            savePending = false
            draftContent = planState.content
            draftDirty = false
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = GhColors.Surface,
            title = { Text("清空当前任务计划？", color = GhColors.TextPrimary) },
            text = { Text("这会清空宿主机上的 plan.md 内容（extensions/deletePlan）。", color = GhColors.TextSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmClear = false
                        editing = false
                        draftDirty = false
                        onDeletePlan()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Red)
                ) { Text("确认清空") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Checklist,
                    contentDescription = null,
                    tint = GhColors.Primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "任务计划与 TODO",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = GhColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        editing = !editing
                        if (!editing) {
                            // "取消编辑" discards the unsaved text.
                            draftContent = planState.content
                            draftDirty = false
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text(if (editing) "取消编辑" else "编辑", fontSize = 12.sp, color = GhColors.Primary)
                }
                if (planState.exists || planState.content.isNotBlank()) {
                    TextButton(
                        onClick = { confirmClear = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("清空", fontSize = 12.sp, color = GhColors.Red)
                    }
                }
                IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "刷新计划",
                        tint = GhColors.Primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (editing) {
                OutlinedTextField(
                    value = draftContent,
                    onValueChange = {
                        draftContent = it
                        draftDirty = it != planState.content
                    },
                    label = { Text("编辑 plan.md 内容", fontSize = 11.5.sp) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = GhColors.TextPrimary
                    ),
                    minLines = 6,
                    maxLines = 14,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = GhColors.Primary,
                        unfocusedBorderColor = GhColors.Border,
                        focusedContainerColor = GhColors.Bg,
                        unfocusedContainerColor = GhColors.Bg
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        editing = false
                        savePending = true
                        saveAttempt++
                        onUpdatePlan(draftContent)
                    },
                    enabled = !planState.isLoading,
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Green),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("保存到宿主机", color = GhColors.Bg)
                }
            }

            if (planState.isLoading) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LowPowerSpinner(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                    Spacer(Modifier.width(8.dp))
                    Text("正在拉取当前会话计划...", style = MaterialTheme.typography.bodySmall, color = GhColors.TextSecondary)
                }
            }

            if (planState.todos.isNotEmpty()) {
                val doneCount = planState.todos.count { it.status == "done" }
                val progress = doneCount.toFloat() / planState.todos.size.toFloat()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "TODO 进度",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.TextPrimary
                        )
                        Text(
                            text = "$doneCount / ${planState.todos.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = GhColors.Green
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        color = GhColors.Green,
                        trackColor = GhColors.Bg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                    planState.todos.forEach { todo ->
                        val (badgeText, badgeColor) = when (todo.status) {
                            "done" -> "完成" to GhColors.Green
                            "in_progress" -> "进行中" to GhColors.Yellow
                            "blocked" -> "阻塞" to GhColors.Red
                            else -> "待办" to GhColors.TextSecondary
                        }
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, GhColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = todo.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = GhColors.TextPrimary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        color = badgeColor.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            text = badgeText,
                                            fontSize = 10.sp,
                                            color = badgeColor,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                if (todo.description.isNotBlank()) {
                                    Text(
                                        text = todo.description,
                                        fontSize = 11.sp,
                                        color = GhColors.TextSecondary
                                    )
                                }
                                if (todo.dependsOn.isNotEmpty()) {
                                    Text(
                                        text = "依赖: ${todo.dependsOn.joinToString(", ")}",
                                        fontSize = 10.5.sp,
                                        color = GhColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!planState.errorMessage.isNullOrBlank()) {
                Text(
                    text = planState.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.Red
                )
            }

            if (planState.exists && planState.content.isNotBlank()) {
                HorizontalDivider(color = GhColors.Border)
                Text(
                    text = "Plan 文档",
                    style = MaterialTheme.typography.labelMedium,
                    color = GhColors.TextPrimary
                )
                Surface(
                    color = GhColors.Bg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, GhColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SelectionContainer {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            MarkdownContentColumn(planState.content)
                        }
                    }
                }
            }

            if (!planState.isLoading && !planState.hasAnyContent && planState.errorMessage.isNullOrBlank()) {
                Text(
                    text = "当前会话还没有创建 Plan 或 TODO 列表。",
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChangesetBottomSheet(
    viewerState: ChangesetViewerState,
    availableChangesets: List<ChangesetDescriptor> = emptyList(),
    summaryChanges: SessionChangesSummary? = null,
    onSelectChangeset: (ChangesetDescriptor) -> Unit = {},
    onRefresh: () -> Unit,
    onLoadFileDiff: (String) -> Unit,
    onOpenFullFile: (String) -> Unit,
    onInvokeOperation: (String, String?) -> Unit,
    onDismiss: () -> Unit
) {
    var expandedFileId by remember(viewerState.uri) { mutableStateOf<String?>(null) }
    var pendingConfirmOp by remember { mutableStateOf<Pair<ChangesetOperationInfo, String?>?>(null) }
    val concreteChangesets = remember(availableChangesets) {
        availableChangesets.filter { it.uriTemplate.isNotBlank() && !it.uriTemplate.contains('{') }
    }

    pendingConfirmOp?.let { (op, fileId) ->
        AlertDialog(
            onDismissRequest = { pendingConfirmOp = null },
            containerColor = GhColors.Surface,
            title = { Text("确认执行「${op.label}」？", color = GhColors.TextPrimary) },
            text = {
                Text(
                    text = op.description.ifBlank { "此操作将修改宿主机上的文件变更，请确认是否继续。" },
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingConfirmOp = null
                        onInvokeOperation(op.id, fileId)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (op.destructive) GhColors.Red else GhColors.Primary
                    )
                ) {
                    Text("确认执行")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmOp = null }) {
                    Text("取消", color = GhColors.TextSecondary)
                }
            }
        )
    }

    val totalAdded = remember(viewerState.files) { viewerState.files.sumOf { it.additions } }
    val totalRemoved = remember(viewerState.files) { viewerState.files.sumOf { it.deletions } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = GhColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Code,
                    contentDescription = null,
                    tint = GhColors.Green,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = viewerState.label.ifBlank { "会话文件变更" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GhColors.TextPrimary
                    )
                    Text(
                        text = buildString {
                            append("${viewerState.files.size} 个文件 · +$totalAdded -$totalRemoved")
                            if (viewerState.status == "recomputing") append(" · 正在刷新…")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = GhColors.TextSecondary
                    )
                }
                IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "刷新变更集",
                        tint = GhColors.Primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (concreteChangesets.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    concreteChangesets.forEach { desc ->
                        val activeUri = viewerState.uri
                        val selected = !activeUri.isNullOrBlank() && (
                            desc.uriTemplate == activeUri ||
                                activeUri.endsWith("/${desc.uriTemplate.trimStart('/')}")
                            )
                        FilterChip(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    expandedFileId = null
                                    onSelectChangeset(desc)
                                }
                            },
                            label = {
                                Text(
                                    text = desc.label.ifBlank { desc.changeKind.ifBlank { "变更集" } },
                                    fontSize = 11.5.sp,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                }
            }

            if (viewerState.operations.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    viewerState.operations.forEach { op ->
                        val opEnabled = op.status != "disabled" && viewerState.busyOperationId == null
                        OutlinedButton(
                            onClick = {
                                if (op.destructive) pendingConfirmOp = op to null
                                else onInvokeOperation(op.id, null)
                            },
                            enabled = opEnabled,
                            border = BorderStroke(1.dp, if (op.destructive) GhColors.Red.copy(alpha = 0.6f) else GhColors.Primary.copy(alpha = 0.5f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (op.destructive) GhColors.Red else GhColors.Primary
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Text(op.label, fontSize = 11.5.sp)
                        }
                    }
                }
            }

            val isComputing = viewerState.isLoading || viewerState.status == "computing"
            if (isComputing) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LowPowerSpinner(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (viewerState.status == "computing") "正在计算文件变更集..." else "正在拉取文件变更集...",
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary
                    )
                }
            }

            if (!viewerState.errorMessage.isNullOrBlank()) {
                Text(
                    text = viewerState.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.Red
                )
            }

            if (!isComputing && viewerState.files.isEmpty() && viewerState.errorMessage.isNullOrBlank()) {
                val historical = summaryChanges?.takeIf {
                    it.files > 0 || it.additions > 0 || it.deletions > 0
                }
                Text(
                    text = when {
                        concreteChangesets.size > 1 ->
                            "当前变更集暂无文件变更记录，可切换上方其他变更集视图查看。"
                        historical != null -> {
                            val filesPart = if (historical.files > 0) " · ${historical.files} 个文件" else ""
                            "宿主机当前实时变更集为空（历史累计 +${historical.additions} / -${historical.deletions}$filesPart；非 Git 目录或宿主机重启后可能仅保留统计摘要）。"
                        }
                        else ->
                            "当前会话暂无文件变更记录。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.TextSecondary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            viewerState.files.forEach { file ->
                val isExpanded = expandedFileId == file.id
                Surface(
                    color = GhColors.Bg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (isExpanded) GhColors.Primary.copy(alpha = 0.55f) else GhColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (isExpanded) {
                                        expandedFileId = null
                                    } else {
                                        expandedFileId = file.id
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = null,
                                tint = GhColors.Primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            val normalizedPath = file.path.replace('\\', '/').trimEnd('/')
                            val slashIdx = normalizedPath.lastIndexOf('/')
                            val fileName = if (slashIdx >= 0 && slashIdx < normalizedPath.lastIndex) {
                                normalizedPath.substring(slashIdx + 1)
                            } else {
                                normalizedPath
                            }
                            val parentDir = if (slashIdx > 0) {
                                val rawDir = normalizedPath.substring(0, slashIdx)
                                if (rawDir.length > 44) "…/${rawDir.takeLast(42).substringAfter('/', rawDir.takeLast(42))}" else rawDir
                            } else ""
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = fileName,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = GhColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (parentDir.isNotBlank()) {
                                    Text(
                                        text = parentDir,
                                        fontSize = 10.5.sp,
                                        color = GhColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (file.additions > 0) {
                                        Text("+${file.additions}", fontSize = 11.sp, color = GhColors.Green, fontFamily = FontFamily.Monospace)
                                    }
                                    if (file.deletions > 0) {
                                        Text("-${file.deletions}", fontSize = 11.sp, color = GhColors.Red, fontFamily = FontFamily.Monospace)
                                    }
                                    if (file.beforeContent == null && file.afterContent != null) {
                                        Text("新增", fontSize = 10.5.sp, color = GhColors.Green)
                                    } else if (file.beforeContent != null && file.afterContent == null) {
                                        Text("删除", fontSize = 10.5.sp, color = GhColors.Red)
                                    }
                                }
                            }
                            Icon(
                                imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = GhColors.TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        if (isExpanded) {
                            LaunchedEffect(file.id, file.beforeContent, file.afterContent) {
                                if (file.diff.isBlank()) onLoadFileDiff(file.id)
                            }
                            val deleted = file.beforeContent != null && file.afterContent == null
                            // A deleted file's path no longer exists on the host.
                            val openTarget = if (deleted) null else (file.afterContent as? ChangesetContent.Reference)?.uri
                                ?.takeIf { it.startsWith("ahp-") || it.startsWith("file://") }
                                ?: file.path.takeIf { it.isNotBlank() }
                            if (!openTarget.isNullOrBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(
                                        onClick = { onOpenFullFile(openTarget) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text("查看完整文件", fontSize = 11.5.sp, color = GhColors.Primary)
                                    }
                                }
                            }
                            if (file.diffError != null) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(file.diffError, fontSize = 12.sp, color = GhColors.Red, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { onLoadFileDiff(file.id) }) { Text("重试") }
                                }
                            } else if (file.diff.isBlank()) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LowPowerSpinner(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                                    Text("正在加载文件内容并计算 Diff...", fontSize = 11.5.sp, color = GhColors.TextSecondary)
                                }
                            } else {
                                UnifiedDiffBlock(diffText = file.diff)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UnifiedDiffBlock(diffText: String) {
    val lines = remember(diffText) { diffText.lines().take(400) }
    val headerLines = remember(lines) { diffHeaderLineFlags(lines) }
    Surface(
        color = GhColors.Surface,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.8.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 6.dp)
            ) {
                lines.forEachIndexed { index, line ->
                    val (bg, fg) = when {
                        headerLines[index] -> androidx.compose.ui.graphics.Color.Transparent to GhColors.TextSecondary
                        line.startsWith("@@") -> GhColors.Primary.copy(alpha = 0.14f) to GhColors.Primary
                        line.startsWith("+") -> GhColors.Green.copy(alpha = 0.16f) to GhColors.Green
                        line.startsWith("-") -> GhColors.Red.copy(alpha = 0.16f) to GhColors.Red
                        else -> androidx.compose.ui.graphics.Color.Transparent to GhColors.TextSecondary
                    }
                    Text(
                        text = line.ifEmpty { " " },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = fg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bg)
                            .padding(horizontal = 8.dp, vertical = 0.5.dp)
                    )
                }
            }
        }
    }
}

/**
 * Marks the `--- a/x` / `+++ b/x` file header pairs. Inside a hunk body a removed line starting with `--` or an
 * added line starting with `++` also begins with `---` / `+++` and must stay red / green.
 */
internal fun diffHeaderLineFlags(lines: List<String>): BooleanArray {
    val flags = BooleanArray(lines.size)
    var inHunk = false
    for (i in lines.indices) {
        val line = lines[i]
        when {
            line.startsWith("diff ") || line.startsWith("index ") || line.startsWith("Index: ") -> inHunk = false
            line.startsWith("@@") -> inHunk = true
            !inHunk && line.startsWith("---") && lines.getOrNull(i + 1)?.startsWith("+++") == true -> {
                flags[i] = true
                flags[i + 1] = true
            }
        }
    }
    return flags
}
