package io.github.rinceyuan.pilot.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rinceyuan.pilot.data.AutomationInfo
import io.github.rinceyuan.pilot.data.TerminalInfo
import io.github.rinceyuan.pilot.network.AhpTerminalParser
import io.github.rinceyuan.pilot.network.LiveSessionState
import io.github.rinceyuan.pilot.ui.GhColors
import java.util.TimeZone

private val TERMINAL_MAX_HEIGHT = 460.dp

/** Host terminal + automation operations, bundled to keep screen signatures manageable. */
data class TerminalAutomationActions(
    val refreshTerminals: () -> Unit = {},
    val openTerminal: (String, String) -> Unit = { _, _ -> },
    val closeTerminal: () -> Unit = {},
    val takeOverTerminal: () -> Unit = {},
    val sendTerminalInput: (String) -> Unit = {},
    val createTerminal: () -> Unit = {},
    val disposeTerminal: (String) -> Unit = {},
    val resizeTerminal: (Int, Int) -> Unit = { _, _ -> },
    val openAutomations: () -> Unit = {},
    val closeAutomations: () -> Unit = {},
    val runAutomation: (String) -> Unit = {},
    val setAutomationEnabled: (String, Boolean) -> Unit = { _, _ -> },
    val removeAutomation: (String) -> Unit = {},
    val loadAutomationRuns: (String) -> Unit = {},
    val createAutomation: (String, String, String, String, String) -> Unit = { _, _, _, _, _ -> }
)

/** Terminals visible to this client: host catalogue + background shells of the current chat. */
internal fun collectTerminalTargets(liveState: LiveSessionState): List<TerminalInfo> {
    val result = LinkedHashMap<String, TerminalInfo>()
    liveState.backgroundWork.forEach { w ->
        val uri = w.resourceUri?.takeIf { it.startsWith("ahp-terminal:") } ?: return@forEach
        result[uri] = TerminalInfo(uri = uri, title = w.label.ifBlank { uri.substringAfterLast('/') })
    }
    val currentChat = liveState.backgroundWork.mapNotNullTo(HashSet()) { it.resourceUri }
    liveState.hostTerminals.forEach { t -> result[t.uri] = t }
    // The host catalogue spans every session: show this client's shells, then this chat's, then live ones.
    return result.values.sortedWith(
        compareByDescending<TerminalInfo> { it.uri.startsWith("ahp-terminal:/pilot-") }
            .thenByDescending { it.uri in currentChat }
            .thenByDescending { it.running }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalBottomSheet(
    liveState: LiveSessionState,
    onRefreshList: () -> Unit,
    onOpenTerminal: (String, String) -> Unit,
    onCloseTerminal: () -> Unit,
    onSendInput: (String) -> Unit,
    onTakeOver: () -> Unit,
    onCreateTerminal: () -> Unit,
    onDisposeTerminal: (String) -> Unit,
    onResizeTerminal: (Int, Int) -> Unit = { _, _ -> },
    onDismiss: () -> Unit
) {
    LaunchedEffect(Unit) { onRefreshList() }
    DisposableEffect(Unit) { onDispose { onCloseTerminal() } }
    val view = liveState.terminalView
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = GhColors.Surface) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (view.uri == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "宿主机终端",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GhColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onRefreshList) { Text("刷新", color = GhColors.TextSecondary) }
                    OutlinedButton(onClick = onCreateTerminal) { Text("新建终端") }
                }
                val targets = collectTerminalTargets(liveState)
                if (targets.isEmpty()) {
                    Text(
                        "暂无可查看的终端。新建终端会在当前会话的工作目录启动一个 shell。",
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary
                    )
                }
                Column(
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    targets.forEach { t ->
                        Surface(
                            color = GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, GhColors.Border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenTerminal(t.uri, t.title) }
                        ) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .background(if (t.running) GhColors.Green else GhColors.TextSecondary, CircleShape)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(t.title, color = GhColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                    Text(
                                        t.uri.removePrefix("ahp-terminal:/"),
                                        color = GhColors.TextSecondary,
                                        fontSize = 10.sp,
                                        maxLines = 1
                                    )
                                }
                                if (t.uri.startsWith("ahp-terminal:/pilot-") && t.running) {
                                    TextButton(onClick = { onDisposeTerminal(t.uri) }) {
                                        Text("关闭", color = GhColors.Red, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                TerminalView(
                    view = view,
                    onBack = onCloseTerminal,
                    onSendInput = onSendInput,
                    onTakeOver = onTakeOver,
                    onResize = onResizeTerminal
                )
            }
        }
    }
}

@Composable
private fun TerminalView(
    view: io.github.rinceyuan.pilot.data.TerminalViewState,
    onBack: () -> Unit,
    onSendInput: (String) -> Unit,
    onTakeOver: () -> Unit,
    onResize: (Int, Int) -> Unit = { _, _ -> }
) {
    val inputEnabled = view.running && view.canInput
    // Fit the host PTY to the visible width so output wraps on the phone instead of scrolling sideways.
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val charWidthPx = remember(measurer, density) {
        measurer.measure("M".repeat(20), TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)).size.width / 20f
    }
    var fittedCols by remember(view.uri) { mutableStateOf<Int?>(null) }
    val fittedRows = remember(density) {
        with(density) { ((TERMINAL_MAX_HEIGHT - 16.dp).toPx() / 14.sp.toPx()).toInt() }.coerceIn(10, 120)
    }
    LaunchedEffect(view.uri, fittedCols, inputEnabled) {
        val cols = fittedCols ?: return@LaunchedEffect
        kotlinx.coroutines.delay(250)
        onResize(cols, fittedRows)
    }
    var input by remember(view.uri) { mutableStateOf("") }
    val scroll = rememberScrollState()
    // Re-rendering the whole 200k buffer on every chunk gets slow; the tail is what matters on a phone.
    val display = remember(view.output) {
        // A PTY resize repaints the screen; the cursor moves before the first row render as blank lines.
        AhpTerminalParser.toDisplayText(view.output.takeLast(60_000)).trimStart('\n', '\r')
    }
    var followBottom by remember(view.uri) { mutableStateOf(true) }
    LaunchedEffect(scroll.isScrollInProgress) {
        if (!scroll.isScrollInProgress) followBottom = scroll.value >= scroll.maxValue - 24
    }
    // Keyed on the text itself: once the 60k window is full, a new chunk can leave its length unchanged.
    LaunchedEffect(display) {
        if (followBottom) scroll.scrollTo(scroll.maxValue)
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回终端列表", tint = GhColors.TextPrimary)
        }
        Column(Modifier.weight(1f)) {
            Text(
                view.title.ifBlank { "终端" },
                color = GhColors.TextPrimary,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            Text(
                when {
                    view.error != null -> "错误：${view.error}"
                    view.running -> "运行中"
                    else -> "已退出" + (view.exitCode?.let { "（退出码 $it）" } ?: "")
                },
                color = if (view.running && view.error == null) GhColors.Green else GhColors.TextSecondary,
                fontSize = 11.sp
            )
        }
        TextButton(onClick = { onSendInput("\u0003") }, enabled = inputEnabled) {
            Text("Ctrl+C", color = if (inputEnabled) GhColors.Red else GhColors.TextSecondary)
        }
    }
    Surface(
        color = androidx.compose.ui.graphics.Color(0xFF0D1117),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 240.dp, max = TERMINAL_MAX_HEIGHT)
            .onSizeChanged { size ->
                if (charWidthPx > 0f) {
                    val paddingPx = with(density) { 16.dp.toPx() }
                    fittedCols = ((size.width - paddingPx) / charWidthPx).toInt().coerceIn(40, 240)
                }
            }
    ) {
        Box(
            Modifier
                .verticalScroll(scroll)
                .horizontalScroll(rememberScrollState())
                .padding(8.dp)
        ) {
            Text(
                text = display.ifEmpty {
                    if (view.running) "（暂无输出）" else "（宿主未保留已结束终端的输出）"
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                color = androidx.compose.ui.graphics.Color(0xFFC9D1D9)
            )
        }
    }
    if (view.running && !view.canInput) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (view.canTakeOver) "该终端由其他客户端占用，当前只读" else "该终端由 Copilot 会话使用，只读查看",
                fontSize = 11.sp,
                color = GhColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            if (view.canTakeOver) TextButton(onClick = onTakeOver) { Text("接管", color = GhColors.Primary) }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            singleLine = true,
            enabled = inputEnabled,
            placeholder = { Text("输入命令，回车发送", fontSize = 12.sp) },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = {
                onSendInput(input + view.enterSequence)
                input = ""
                followBottom = true
            }),
            modifier = Modifier.weight(1f)
        )
        IconButton(
            onClick = {
                onSendInput(input + view.enterSequence)
                input = ""
                followBottom = true
            },
            enabled = inputEnabled
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "发送", tint = GhColors.Primary)
        }
    }
}

internal data class CronPreset(
    val label: String,
    val cron: String
)

internal val DefaultCronPresets: List<CronPreset> = listOf(
    CronPreset("每天 9:00", "0 9 * * *"),
    CronPreset("工作日 9:00", "0 9 * * 1-5"),
    CronPreset("每小时", "0 * * * *"),
    CronPreset("每 30 分钟", "*/30 * * * *"),
    CronPreset("每天 18:00", "0 18 * * *")
)

internal fun isValidFiveFieldCron(cron: String): Boolean =
    cron.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size == 5

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutomationBottomSheet(
    liveState: LiveSessionState,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onRun: (String) -> Unit,
    onToggleEnabled: (String, Boolean) -> Unit,
    onRemove: (String) -> Unit,
    onLoadRuns: (String) -> Unit,
    onCreate: (title: String, prompt: String, cron: String, timeZone: String, workingDirectory: String) -> Unit,
    onDismiss: () -> Unit,
    onlineHosts: List<io.github.rinceyuan.pilot.data.EnvironmentInfo> = emptyList(),
    selectedHostId: String? = null,
    onSelectHost: (String) -> Unit = {},
    recentDirectories: List<String> = emptyList(),
    onOpenRunSession: (String) -> Unit = {}
) {
    LaunchedEffect(selectedHostId) { onOpen() }
    DisposableEffect(Unit) { onDispose { onClose() } }
    val state = liveState.automations
    var showCreate by remember { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf<AutomationInfo?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }

    pendingRemove?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            containerColor = GhColors.Surface,
            title = { Text("删除自动化？", color = GhColors.TextPrimary) },
            text = { Text("将永久删除「${target.title}」及其调度。", color = GhColors.TextSecondary) },
            confirmButton = {
                TextButton(onClick = { pendingRemove = null; onRemove(target.uri) }) {
                    Text("删除", color = GhColors.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { pendingRemove = null }) { Text("取消", color = GhColors.TextSecondary) } }
        )
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = GhColors.Surface) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "定时自动化任务（Cronjob）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GhColors.TextPrimary
                    )
                    Text(
                        "宿主机级定时任务，与交互会话分离管理",
                        fontSize = 11.sp,
                        color = GhColors.TextSecondary
                    )
                }
                if (!state.unsupported) {
                    OutlinedButton(onClick = { showCreate = !showCreate }) { Text(if (showCreate) "收起" else "新建") }
                }
            }
            if (onlineHosts.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    onlineHosts.forEach { host ->
                        val selected = host.id == (selectedHostId ?: onlineHosts.first().id)
                        Surface(
                            color = if (selected) GhColors.Primary.copy(alpha = 0.16f) else GhColors.Bg,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, if (selected) GhColors.Primary else GhColors.Border),
                            modifier = Modifier.clickable { onSelectHost(host.id) }
                        ) {
                            Text(
                                text = host.shortHostName,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) GhColors.Primary else GhColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
            if (showCreate) {
                AutomationCreateForm(
                    defaultDirectory = liveState.workingDirectory.ifBlank { liveState.defaultDirectory },
                    recentDirectories = recentDirectories,
                    onSubmit = { t, p, c, tz, d ->
                        onCreate(t, p, c, tz, d)
                        showCreate = false
                    }
                )
            }
            when {
                state.loading -> Text("加载中…", color = GhColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
                state.unsupported -> Text(
                    "当前宿主机的 Copilot CLI 版本还不支持自动化任务，升级 CLI 后再试。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
                state.error != null -> Text("无法加载：${state.error}", color = GhColors.Red, style = MaterialTheme.typography.bodySmall)
                state.entries.isEmpty() -> Text(
                    "宿主机上还没有自动化任务。可新建一个定时任务，到点由宿主机自动开新会话执行指令。",
                    color = GhColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            state.entries.forEach { a ->
                AutomationRow(
                    a = a,
                    expanded = expanded == a.uri,
                    onToggleExpand = {
                        expanded = if (expanded == a.uri) null else a.uri.also { onLoadRuns(it) }
                    },
                    onRun = { onRun(a.uri) },
                    onToggleEnabled = { onToggleEnabled(a.uri, it) },
                    onRemove = { pendingRemove = a },
                    onOpenRunSession = { sessionUri ->
                        onDismiss()
                        onOpenRunSession(sessionUri)
                    }
                )
            }
        }
    }
}

@Composable
private fun AutomationRow(
    a: AutomationInfo,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onRun: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onOpenRunSession: (String) -> Unit
) {
    val canUpdate = a.operations.isEmpty() || "update" in a.operations
    val latestRun = a.runs.firstOrNull()
    Surface(
        color = GhColors.Bg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier
                        .weight(1f)
                        .clickable(onClick = onToggleExpand)
                ) {
                    Text(a.title, color = GhColors.TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    val meta = listOfNotNull(
                        a.triggerSummary.ifBlank { "仅手动" },
                        a.nextRunAt?.let { "下次 ${formatIsoShort(it)}" },
                        a.runCount?.let { "已运行 $it 次" },
                        latestRun?.let { "最近 ${runStatusLabel(it.status)}" }
                    ).joinToString(" · ")
                    Text(meta, color = GhColors.TextSecondary, fontSize = 11.sp, maxLines = 2)
                }
                Switch(checked = a.enabled, onCheckedChange = onToggleEnabled, enabled = canUpdate)
            }
            if (expanded) {
                if (a.prompt.isNotBlank()) {
                    Text(a.prompt, color = GhColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
                if (a.runs.isEmpty()) {
                    Text("暂无运行记录", color = GhColors.TextSecondary, fontSize = 11.sp)
                } else {
                    a.runs.take(8).forEach { r ->
                        val color = when (r.status) {
                            "completed" -> GhColors.Green
                            "failed" -> GhColors.Red
                            "running", "pending" -> GhColors.Primary
                            else -> GhColors.TextSecondary
                        }
                        val sessionUri = r.primarySession?.takeIf { it.isNotBlank() }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (sessionUri != null) {
                                        Modifier.clickable { onOpenRunSession(sessionUri) }
                                    } else Modifier
                                )
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "• ${runStatusLabel(r.status)}  ${r.createdAt?.let(::formatIsoShort).orEmpty()}" +
                                    if (r.origin == "manual") "（手动）" else "",
                                color = color,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f)
                            )
                            if (sessionUri != null) {
                                Text(
                                    text = "查看会话 ›",
                                    color = GhColors.Primary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (a.operations.isEmpty() || "run" in a.operations) {
                    TextButton(onClick = onRun) { Text("立即运行", color = GhColors.Primary, fontSize = 12.sp) }
                }
                TextButton(onClick = onToggleExpand) {
                    Text(if (expanded) "收起" else "运行记录", color = GhColors.TextSecondary, fontSize = 12.sp)
                }
                if (a.operations.isEmpty() || "remove" in a.operations) {
                    TextButton(onClick = onRemove) { Text("删除", color = GhColors.Red, fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun AutomationCreateForm(
    defaultDirectory: String,
    recentDirectories: List<String>,
    onSubmit: (String, String, String, String, String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var cron by remember { mutableStateOf("0 9 * * 1-5") }
    var timeZone by remember { mutableStateOf(TimeZone.getDefault().id) }
    var dir by remember { mutableStateOf(defaultDirectory) }
    val cronValid = isValidFiveFieldCron(cron)
    Surface(
        color = GhColors.Bg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(title, { title = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(prompt, { prompt = it }, label = { Text("每次运行发送的指令") }, minLines = 2, modifier = Modifier.fillMaxWidth())
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DefaultCronPresets.forEach { preset ->
                    val selected = cron.trim() == preset.cron
                    Surface(
                        color = if (selected) GhColors.Primary.copy(alpha = 0.16f) else GhColors.Surface,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, if (selected) GhColors.Primary else GhColors.Border),
                        modifier = Modifier.clickable { cron = preset.cron }
                    ) {
                        Text(
                            text = preset.label,
                            fontSize = 11.sp,
                            color = if (selected) GhColors.Primary else GhColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            OutlinedTextField(
                cron, { cron = it },
                label = { Text("Cron（分 时 日 月 周）") },
                supportingText = { Text(if (cronValid) "例：0 9 * * 1-5 = 工作日 9:00" else "需要 5 个字段") },
                isError = !cronValid,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(timeZone, { timeZone = it }, label = { Text("时区") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(dir, { dir = it }, label = { Text("工作目录（可空）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (recentDirectories.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    recentDirectories.take(6).forEach { path ->
                        val shortLabel = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { path }
                        val selected = dir.trim().equals(path.trim(), ignoreCase = true)
                        Surface(
                            color = if (selected) GhColors.Primary.copy(alpha = 0.16f) else GhColors.Surface,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, if (selected) GhColors.Primary else GhColors.Border),
                            modifier = Modifier.clickable { dir = path }
                        ) {
                            Text(
                                text = shortLabel,
                                fontSize = 11.sp,
                                color = if (selected) GhColors.Primary else GhColors.TextSecondary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = { onSubmit(title.trim(), prompt.trim(), cron.trim(), timeZone.trim(), dir.trim()) },
                enabled = title.isNotBlank() && prompt.isNotBlank() && cronValid && timeZone.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) { Text("创建定时任务") }
        }
    }
}

private fun runStatusLabel(status: String) = when (status) {
    "pending" -> "排队中"
    "running" -> "运行中"
    "completed" -> "已完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    else -> status
}

private fun formatIsoShort(iso: String): String = runCatching {
    val instant = java.time.Instant.parse(iso)
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault())
        .format(instant)
}.getOrDefault(iso)
