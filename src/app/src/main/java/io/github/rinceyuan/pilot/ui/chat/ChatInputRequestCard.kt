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

@Composable
internal fun InputRequestCard(
    request: ChatInputRequest,
    isLiveConnected: Boolean,
    onComplete: (String, Map<String, ChatInputAnswerPayload>) -> Unit,
    onRejectPlanWithFeedback: (String) -> Unit = {},
    turnEnded: Boolean = false
) {
    if (!request.isPending || turnEnded) {
        val statusLabel = when (request.response) {
            null, "" -> "未回答（本轮已结束）"
            "accept" -> "已提交回复"
            "decline" -> "已拒绝"
            "cancel" -> "已取消"
            else -> "已完成"
        }
        val accent = if (request.response == "accept") GhColors.Green else GhColors.TextSecondary
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = GhColors.Surface),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(10.dp)
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.HelpOutline,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = request.message.ifBlank { "交互询问" },
                        style = MaterialTheme.typography.labelMedium,
                        color = GhColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = statusLabel,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent
                    )
                }
                val summary = request.submittedSummary.orEmpty()
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary
                    )
                }
            }
        }
        return
    }

    // Local draft state per question ID
    val singleSelections = remember(request.id) {
        mutableStateMapOf<String, String>().apply {
            request.questions.forEach { q ->
                if (q.kind == "single-select" && !q.defaultText.isNullOrBlank()) {
                    put(q.id, q.defaultText)
                }
            }
        }
    }
    val multiSelections = remember(request.id) { mutableStateMapOf<String, Set<String>>() }
    val boolSelections = remember(request.id) {
        mutableStateMapOf<String, Boolean>().apply {
            request.questions.forEach { q ->
                if (q.kind == "boolean" && q.defaultBool != null) {
                    put(q.id, q.defaultBool)
                }
            }
        }
    }
    val textValues = remember(request.id) {
        mutableStateMapOf<String, String>().apply {
            request.questions.forEach { q ->
                when (q.kind) {
                    "number", "integer" -> if (!q.defaultNumber.isNullOrBlank()) put(q.id, q.defaultNumber)
                    "text" -> if (!q.defaultText.isNullOrBlank()) put(q.id, q.defaultText)
                }
            }
        }
    }
    val freeformValues = remember(request.id) { mutableStateMapOf<String, String>() }
    var validationError by remember(request.id) { mutableStateOf<String?>(null) }

    fun submitAccept() {
        val answers = linkedMapOf<String, ChatInputAnswerPayload>()
        for (q in request.questions) {
            when (q.kind) {
                "single-select" -> {
                    val selected = singleSelections[q.id]?.takeIf { it.isNotBlank() }
                    val freeform = freeformValues[q.id]?.trim()?.takeIf { it.isNotBlank() }
                    if (selected == null && freeform == null) {
                        if (q.required) {
                            validationError = "请先选择或填写「${q.title.ifBlank { q.id }}」"
                            return
                        }
                    } else {
                        answers[q.id] = ChatInputAnswerPayload.Selected(
                            optionId = selected,
                            freeform = freeform
                        )
                    }
                }
                "multi-select" -> {
                    val selected = multiSelections[q.id].orEmpty().toList()
                    val freeform = freeformValues[q.id]?.trim()?.takeIf { it.isNotBlank() }
                    val count = selected.size + (if (freeform != null) 1 else 0)
                    if (count > 0 || q.required) {
                        // min / max count the chosen options here (spec: ChatInputMultiSelectQuestion).
                        if (q.min != null && count < q.min) {
                            validationError = "「${q.title.ifBlank { q.id }}」至少选择 ${q.min} 项"
                            return
                        }
                        if (q.max != null && count > q.max) {
                            validationError = "「${q.title.ifBlank { q.id }}」最多选择 ${q.max} 项"
                            return
                        }
                    }
                    if (selected.isEmpty() && freeform == null) {
                        if (q.required) {
                            validationError = "请至少选择一项「${q.title.ifBlank { q.id }}」"
                            return
                        }
                    } else {
                        answers[q.id] = ChatInputAnswerPayload.SelectedMany(
                            optionIds = selected,
                            freeform = if (freeform != null) listOf(freeform) else emptyList()
                        )
                    }
                }
                "boolean" -> {
                    val b = boolSelections[q.id]
                    if (b == null) {
                        if (q.required) {
                            validationError = "请选择是/否：「${q.title.ifBlank { q.id }}」"
                            return
                        }
                    } else {
                        answers[q.id] = ChatInputAnswerPayload.BooleanVal(b)
                    }
                }
                "number", "integer" -> {
                    val raw = textValues[q.id]?.trim().orEmpty()
                    if (raw.isBlank()) {
                        if (q.required) {
                            validationError = "请填写数字：「${q.title.ifBlank { q.id }}」"
                            return
                        }
                    } else {
                        val parsed = raw.toDoubleOrNull()
                        if (parsed == null || !parsed.isFinite()) {
                            validationError = "「${q.title.ifBlank { q.id }}」需要有效数字"
                            return
                        }
                        if (q.kind == "integer" && parsed % 1.0 != 0.0) {
                            validationError = "「${q.title.ifBlank { q.id }}」需要整数"
                            return
                        }
                        if (q.min != null && parsed < q.min.toDouble()) {
                            validationError = "「${q.title.ifBlank { q.id }}」不能小于 ${q.min}"
                            return
                        }
                        if (q.max != null && parsed > q.max.toDouble()) {
                            validationError = "「${q.title.ifBlank { q.id }}」不能大于 ${q.max}"
                            return
                        }
                        answers[q.id] = ChatInputAnswerPayload.NumberVal(
                            value = parsed,
                            isInteger = q.kind == "integer"
                        )
                    }
                }
                else -> {
                    val text = textValues[q.id]?.trim().orEmpty()
                    if (text.isBlank()) {
                        if (q.required) {
                            validationError = "请填写「${q.title.ifBlank { q.id }}」"
                            return
                        }
                    } else {
                        answers[q.id] = ChatInputAnswerPayload.Text(text)
                    }
                }
            }
        }
        validationError = null
        onComplete("accept", answers)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = GhColors.Primary.copy(alpha = 0.08f)),
        border = BorderStroke(1.2.dp, GhColors.Primary.copy(alpha = 0.55f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.HelpOutline,
                    contentDescription = null,
                    tint = GhColors.Primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = request.message.ifBlank { "Copilot 需要你的确认" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = GhColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
            }

            val url = request.url?.takeIf {
                it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
            }
            if (url != null) {
                val ctx = LocalContext.current
                Surface(
                    color = GhColors.Bg,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.8.dp, GhColors.Primary.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            runCatching {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                            }
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = url,
                            fontSize = 11.5.sp,
                            color = GhColors.Primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "打开链接",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = GhColors.Primary
                        )
                    }
                }
            }

            if (request.draftAnswers.isNotEmpty()) {
                val preview = request.draftAnswers.entries.joinToString(" · ") { (qId, ans) ->
                    val label = request.questions.firstOrNull { it.id == qId }?.title?.ifBlank { qId } ?: qId
                    "$label: $ans"
                }
                Surface(
                    color = GhColors.Primary.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "其他设备已同步草稿：$preview",
                        fontSize = 11.sp,
                        color = GhColors.Primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }

            request.questions.forEach { q ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (q.title.isNotBlank()) {
                        Text(
                            text = if (q.required) "${q.title} *" else q.title,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = GhColors.TextPrimary
                        )
                    }
                    if (q.message.isNotBlank()) {
                        Text(
                            text = q.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = GhColors.TextSecondary
                        )
                    }
                    when (q.kind) {
                        "single-select" -> {
                            q.options.forEach { opt ->
                                val isSelected = singleSelections[q.id] == opt.id
                                Surface(
                                    color = if (isSelected) GhColors.Primary.copy(alpha = 0.18f) else GhColors.Bg,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isSelected) GhColors.Primary else GhColors.Border
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            singleSelections[q.id] = opt.id
                                            freeformValues.remove(q.id)
                                            validationError = null
                                        }
                                ) {
                                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = opt.label,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (isSelected) GhColors.Primary else GhColors.TextPrimary,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (opt.recommended) {
                                                Surface(
                                                    color = GhColors.Green.copy(alpha = 0.18f),
                                                    shape = RoundedCornerShape(4.dp)
                                                ) {
                                                    Text(
                                                        text = "推荐",
                                                        fontSize = 10.sp,
                                                        color = GhColors.Green,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                            if (isSelected) {
                                                Spacer(Modifier.width(6.dp))
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = null,
                                                    tint = GhColors.Primary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                        if (opt.description.isNotBlank()) {
                                            Text(
                                                text = opt.description,
                                                fontSize = 11.sp,
                                                lineHeight = 14.sp,
                                                color = GhColors.TextSecondary,
                                                modifier = Modifier.padding(top = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            if (q.allowFreeformInput) {
                                OutlinedTextField(
                                    value = freeformValues[q.id].orEmpty(),
                                    onValueChange = {
                                        freeformValues[q.id] = it
                                        if (it.isNotBlank()) singleSelections.remove(q.id)
                                        validationError = null
                                    },
                                    placeholder = { Text("或自定义输入...", fontSize = 12.sp, color = GhColors.TextSecondary) },
                                    singleLine = true,
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = GhColors.Primary,
                                        unfocusedBorderColor = GhColors.Border,
                                        focusedContainerColor = GhColors.Bg,
                                        unfocusedContainerColor = GhColors.Bg,
                                        focusedTextColor = GhColors.TextPrimary,
                                        unfocusedTextColor = GhColors.TextPrimary
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        "multi-select" -> {
                            val current = multiSelections[q.id].orEmpty()
                            q.options.forEach { opt ->
                                val isSelected = opt.id in current
                                Surface(
                                    color = if (isSelected) GhColors.Primary.copy(alpha = 0.18f) else GhColors.Bg,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isSelected) GhColors.Primary else GhColors.Border
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            val next = if (isSelected) current - opt.id else current + opt.id
                                            multiSelections[q.id] = next
                                            validationError = null
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = opt.label,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (isSelected) GhColors.Primary else GhColors.TextPrimary
                                            )
                                            if (opt.description.isNotBlank()) {
                                                Text(
                                                    text = opt.description,
                                                    fontSize = 11.sp,
                                                    color = GhColors.TextSecondary
                                                )
                                            }
                                        }
                                        if (isSelected) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = null,
                                                tint = GhColors.Primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            if (q.allowFreeformInput) {
                                OutlinedTextField(
                                    value = freeformValues[q.id].orEmpty(),
                                    onValueChange = {
                                        freeformValues[q.id] = it
                                        validationError = null
                                    },
                                    placeholder = { Text("或补充其他内容...", fontSize = 12.sp, color = GhColors.TextSecondary) },
                                    singleLine = true,
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = GhColors.Primary,
                                        unfocusedBorderColor = GhColors.Border,
                                        focusedContainerColor = GhColors.Bg,
                                        unfocusedContainerColor = GhColors.Bg,
                                        focusedTextColor = GhColors.TextPrimary,
                                        unfocusedTextColor = GhColors.TextPrimary
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        "boolean" -> {
                            val selected = boolSelections[q.id]
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = selected == true,
                                    onClick = {
                                        boolSelections[q.id] = true
                                        validationError = null
                                    },
                                    label = { Text("是 (Yes)") }
                                )
                                FilterChip(
                                    selected = selected == false,
                                    onClick = {
                                        boolSelections[q.id] = false
                                        validationError = null
                                    },
                                    label = { Text("否 (No)") }
                                )
                            }
                        }

                        "number", "integer" -> {
                            val rangeHint = buildString {
                                if (q.min != null) append("最小 ${q.min} ")
                                if (q.max != null) append("最大 ${q.max}")
                            }.trim()
                            OutlinedTextField(
                                value = textValues[q.id].orEmpty(),
                                onValueChange = {
                                    textValues[q.id] = it
                                    validationError = null
                                },
                                placeholder = {
                                    Text(
                                        if (rangeHint.isNotBlank()) "输入数字 ($rangeHint)" else "输入数字...",
                                        fontSize = 12.sp,
                                        color = GhColors.TextSecondary
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = if (q.kind == "integer") KeyboardType.Number else KeyboardType.Decimal
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GhColors.Primary,
                                    unfocusedBorderColor = GhColors.Border,
                                    focusedContainerColor = GhColors.Bg,
                                    unfocusedContainerColor = GhColors.Bg,
                                    focusedTextColor = GhColors.TextPrimary,
                                    unfocusedTextColor = GhColors.TextPrimary
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        else -> {
                            OutlinedTextField(
                                value = textValues[q.id].orEmpty(),
                                onValueChange = {
                                    textValues[q.id] = it
                                    validationError = null
                                },
                                placeholder = { Text("输入回复内容...", fontSize = 12.sp, color = GhColors.TextSecondary) },
                                maxLines = 4,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GhColors.Primary,
                                    unfocusedBorderColor = GhColors.Border,
                                    focusedContainerColor = GhColors.Bg,
                                    unfocusedContainerColor = GhColors.Bg,
                                    focusedTextColor = GhColors.TextPrimary,
                                    unfocusedTextColor = GhColors.TextPrimary
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            if (!validationError.isNullOrBlank()) {
                Text(
                    text = validationError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = GhColors.Red
                )
            }

            if (request.allowsPlanRejectionFeedback) {
                var planFeedback by remember(request.id) { mutableStateOf("") }
                OutlinedTextField(
                    value = planFeedback,
                    onValueChange = { planFeedback = it },
                    label = { Text("如需打回计划，可附修改意见", fontSize = 11.sp) },
                    placeholder = { Text("例如：先不改数据库，只修接口层", fontSize = 11.5.sp) },
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = GhColors.Yellow,
                        unfocusedBorderColor = GhColors.Border,
                        focusedContainerColor = GhColors.Bg,
                        unfocusedContainerColor = GhColors.Bg,
                        focusedTextColor = GhColors.TextPrimary,
                        unfocusedTextColor = GhColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = { onRejectPlanWithFeedback(planFeedback) },
                    enabled = isLiveConnected && planFeedback.isNotBlank(),
                    border = BorderStroke(1.dp, GhColors.Yellow.copy(alpha = 0.65f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Yellow),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                ) {
                    Text("附修改意见打回计划", fontSize = 12.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = ::submitAccept,
                    enabled = isLiveConnected,
                    colors = ButtonDefaults.buttonColors(containerColor = GhColors.Primary),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                ) {
                    Text("提交回复", fontSize = 12.5.sp, color = GhColors.Bg)
                }
                OutlinedButton(
                    onClick = { onComplete("decline", emptyMap()) },
                    enabled = isLiveConnected,
                    border = BorderStroke(1.dp, GhColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.TextSecondary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(36.dp)
                ) {
                    Text("跳过", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { onComplete("cancel", emptyMap()) },
                    enabled = isLiveConnected,
                    border = BorderStroke(1.dp, GhColors.Red.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = GhColors.Red),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(36.dp)
                ) {
                    Text("取消", fontSize = 12.sp)
                }
            }
        }
    }
}
