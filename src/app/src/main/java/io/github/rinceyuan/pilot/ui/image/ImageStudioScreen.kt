package io.github.rinceyuan.pilot.ui.image

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.rinceyuan.pilot.network.CopilotImageClient
import io.github.rinceyuan.pilot.network.ImageAspectOption
import io.github.rinceyuan.pilot.network.ImageQualityOption
import io.github.rinceyuan.pilot.network.ImageStylePreset
import io.github.rinceyuan.pilot.ui.GhColors
import io.github.rinceyuan.pilot.ui.LowPowerSpinner

data class StudioReferenceImage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val bytes: ByteArray,
    val mimeType: String = "image/jpeg",
    val label: String = "参考图"
)

data class ImageStudioTurn(
    val id: String,
    val prompt: String,
    val styleLabel: String? = null,
    val isEdit: Boolean = false,
    val sizeLabel: String = ImageAspectOption.SQUARE.label,
    val requestedCount: Int = 1,
    val sourceImages: List<StudioReferenceImage> = emptyList(),
    val resultImages: List<ByteArray> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null
) {
    val resultBytes: ByteArray?
        get() = resultImages.firstOrNull()
}

data class ImageStudioSession(
    val id: String,
    val title: String = "新画板",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val turns: List<ImageStudioTurn> = emptyList(),
    val references: List<StudioReferenceImage> = emptyList()
) {
    val previewBytes: ByteArray?
        get() = turns.lastOrNull { it.resultBytes != null }?.resultBytes ?: references.firstOrNull()?.bytes
}

data class ImageStudioState(
    val sessions: List<ImageStudioSession> = emptyList(),
    val activeSessionId: String? = null,
    val isGenerating: Boolean = false,
    val generatingLabel: String? = null,
    val unreadCompletedSessionId: String? = null,
    val unreadCompletedLabel: String? = null,
    val unreadCompletedPreviewBytes: ByteArray? = null
) {
    val activeSession: ImageStudioSession?
        get() = sessions.firstOrNull { it.id == activeSessionId } ?: sessions.firstOrNull()
    val turns: List<ImageStudioTurn>
        get() = activeSession?.turns.orEmpty()
    val references: List<StudioReferenceImage>
        get() = activeSession?.references.orEmpty()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageStudioScreen(
    state: ImageStudioState,
    canSendToActiveChat: Boolean,
    activeChatTitle: String?,
    onBack: () -> Unit,
    onNewSession: () -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onGenerateOrEdit: (prompt: String, preset: ImageStylePreset?, aspect: ImageAspectOption, quality: ImageQualityOption, count: Int) -> Unit,
    onRetryTurn: (ImageStudioTurn) -> Unit,
    onPickReferenceUri: (Uri) -> Unit,
    onAddReferenceImage: (bytes: ByteArray, label: String) -> Unit,
    onRemoveReferenceImage: (refId: String) -> Unit,
    onClearReference: () -> Unit,
    onSaveToGallery: (ByteArray) -> Unit,
    onAttachToActiveChat: (ByteArray) -> Unit
) {
    var prompt by remember { mutableStateOf("") }
    var selectedAspect by remember { mutableStateOf(ImageAspectOption.SQUARE) }
    var selectedQuality by remember { mutableStateOf(ImageQualityOption.HIGH) }
    var selectedCount by remember { mutableStateOf(1) }
    var selectedPreset by remember { mutableStateOf<ImageStylePreset?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var showSessionsSheet by remember { mutableStateOf(false) }
    val promptFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onPickReferenceUri(uri)
    }

    LaunchedEffect(state.turns.size) {
        if (state.turns.isNotEmpty()) {
            listState.animateScrollToItem(state.turns.lastIndex)
        }
    }

    previewBytes?.let { bytes ->
        val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
        Dialog(
            onDismissRequest = { previewBytes = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { previewBytes = null },
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "全屏预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    )
                }
                IconButton(
                    onClick = { previewBytes = null },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp)
                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "关闭预览", tint = Color.White)
                }
            }
        }
    }

    if (showSessionsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSessionsSheet = false },
            containerColor = GhColors.Surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "生图会话管理 (${state.sessions.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GhColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            onNewSession()
                            showSessionsSheet = false
                        },
                        enabled = !state.isGenerating,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("新建画板", fontSize = 12.sp)
                    }
                }
                if (state.sessions.isEmpty()) {
                    Text(
                        text = "暂无历史生图会话，点击右上角「+」即可创建新画板。",
                        fontSize = 12.sp,
                        color = GhColors.TextSecondary,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(state.sessions, key = { it.id }) { session ->
                            val isCurrent = session.id == state.activeSession?.id
                            val thumb = remember(session.previewBytes) {
                                session.previewBytes?.let { decodeSampledThumbnail(it) }
                            }
                            Surface(
                                color = if (isCurrent) GhColors.Primary.copy(alpha = 0.12f) else GhColors.Bg,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, if (isCurrent) GhColors.Primary else GhColors.Border),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onSelectSession(session.id)
                                        showSessionsSheet = false
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    if (thumb != null) {
                                        Image(
                                            bitmap = thumb.asImageBitmap(),
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .background(GhColors.SurfaceVariant, RoundedCornerShape(8.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = GhColors.Primary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = session.title,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isCurrent) GhColors.Primary else GhColors.TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${session.turns.size} 轮生图/改图${if (isCurrent) " · 当前画板" else ""}",
                                            fontSize = 11.sp,
                                            color = GhColors.TextSecondary
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDeleteSession(session.id) },
                                        enabled = !state.isGenerating || !isCurrent,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "删除画板", tint = GhColors.Red, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Scaffold(
        containerColor = GhColors.Bg,
        topBar = {
            TopAppBar(
                expandedHeight = 52.dp,
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = GhColors.TextPrimary)
                    }
                },
                title = {
                    Column {
                        Text(
                            text = state.activeSession?.title?.takeIf { it.isNotBlank() } ?: "AI 生图 · 改图",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = GhColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "GPT Image 2.5 Flare · 多画板会话",
                            fontSize = 11.sp,
                            color = GhColors.TextSecondary,
                            maxLines = 1
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showSessionsSheet = true }) {
                        Icon(Icons.Default.History, contentDescription = "历史画板与会话管理", tint = GhColors.TextPrimary)
                    }
                    IconButton(
                        onClick = onNewSession,
                        enabled = !state.isGenerating
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "新建生图画板", tint = GhColors.Primary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = GhColors.Surface)
            )
        },
        bottomBar = {
            Surface(
                color = GhColors.Surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = GhColors.Border)
                    // Multi-reference image strip (supports up to 4 images, e.g. original photo + current edit!)
                    if (state.references.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(GhColors.Primary.copy(alpha = 0.08f))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "改图参考图 (${state.references.size}/4) · 可在指令中称「图1」「图2」",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = GhColors.Primary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "清空",
                                    fontSize = 11.sp,
                                    color = GhColors.TextSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable(onClick = onClearReference)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                state.references.forEachIndexed { idx, ref ->
                                    val thumb = remember(ref.bytes) { decodeSampledThumbnail(ref.bytes) }
                                    Surface(
                                        color = GhColors.Surface,
                                        shape = RoundedCornerShape(8.dp),
                                        border = BorderStroke(0.8.dp, GhColors.Border)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 4.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            if (thumb != null) {
                                                Image(
                                                    bitmap = thumb.asImageBitmap(),
                                                    contentDescription = "图${idx + 1}",
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .size(34.dp)
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .clickable { previewBytes = ref.bytes }
                                                )
                                            }
                                            Column {
                                                Text(
                                                    text = "图${idx + 1}",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = GhColors.Primary
                                                )
                                                Text(
                                                    text = ref.label.take(6),
                                                    fontSize = 10.sp,
                                                    color = GhColors.TextSecondary,
                                                    maxLines = 1
                                                )
                                            }
                                            IconButton(
                                                onClick = { onRemoveReferenceImage(ref.id) },
                                                modifier = Modifier.size(22.dp)
                                            ) {
                                                Icon(Icons.Default.Close, contentDescription = "移除图${idx + 1}", tint = GhColors.TextSecondary, modifier = Modifier.size(14.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Tier 1: Compact parameter bar (Aspect / Quality / Count) — always visible in one row without scrolling
                    var showAspectMenu by remember { mutableStateOf(false) }
                    var showQualityMenu by remember { mutableStateOf(false) }
                    var showCountMenu by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box {
                            StudioChip(
                                label = "比例 ${selectedAspect.shortLabel} ▾",
                                selected = true,
                                accent = GhColors.TextPrimary,
                                onClick = { showAspectMenu = true }
                            )
                            DropdownMenu(
                                expanded = showAspectMenu,
                                onDismissRequest = { showAspectMenu = false },
                                containerColor = GhColors.Surface
                            ) {
                                ImageAspectOption.entries.forEach { opt ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = "${opt.label} (${opt.apiSize})",
                                                fontSize = 13.sp,
                                                fontWeight = if (selectedAspect == opt) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selectedAspect == opt) GhColors.Primary else GhColors.TextPrimary
                                            )
                                        },
                                        onClick = {
                                            selectedAspect = opt
                                            showAspectMenu = false
                                        }
                                    )
                                }
                            }
                        }
                        Box {
                            StudioChip(
                                label = "画质 ${selectedQuality.shortLabel} ▾",
                                selected = selectedQuality == ImageQualityOption.HIGH,
                                accent = GhColors.Green,
                                onClick = { showQualityMenu = true }
                            )
                            DropdownMenu(
                                expanded = showQualityMenu,
                                onDismissRequest = { showQualityMenu = false },
                                containerColor = GhColors.Surface
                            ) {
                                ImageQualityOption.entries.forEach { q ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = q.label,
                                                fontSize = 13.sp,
                                                fontWeight = if (selectedQuality == q) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selectedQuality == q) GhColors.Primary else GhColors.TextPrimary
                                            )
                                        },
                                        onClick = {
                                            selectedQuality = q
                                            showQualityMenu = false
                                        }
                                    )
                                }
                            }
                        }
                        Box {
                            StudioChip(
                                label = "${selectedCount}张 ▾",
                                selected = selectedCount > 1,
                                accent = GhColors.Primary,
                                onClick = { showCountMenu = true }
                            )
                            DropdownMenu(
                                expanded = showCountMenu,
                                onDismissRequest = { showCountMenu = false },
                                containerColor = GhColors.Surface
                            ) {
                                listOf(1, 2, 4).forEach { cnt ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = "一次出 ${cnt} 张",
                                                fontSize = 13.sp,
                                                fontWeight = if (selectedCount == cnt) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selectedCount == cnt) GhColors.Primary else GhColors.TextPrimary
                                            )
                                        },
                                        onClick = {
                                            selectedCount = cnt
                                            showCountMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    // Tier 2: Dedicated Style / Beautify preset chips row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CopilotImageClient.STYLE_PRESETS.forEach { preset ->
                            val selected = selectedPreset?.id == preset.id
                            StudioChip(
                                label = preset.label,
                                selected = selected,
                                accent = GhColors.Primary,
                                onClick = { selectedPreset = if (selected) null else preset }
                            )
                        }
                    }

                    // Input row
                    val isEditMode = state.references.isNotEmpty()
                    val canSubmit = !state.isGenerating && (prompt.isNotBlank() || selectedPreset != null)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        IconButton(
                            onClick = {
                                photoPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            enabled = !state.isGenerating,
                            modifier = Modifier
                                .size(44.dp)
                                .background(GhColors.SurfaceVariant, RoundedCornerShape(12.dp))
                        ) {
                            Icon(
                                imageVector = Icons.Default.Image,
                                contentDescription = "选择相册图片改图/美化",
                                tint = GhColors.Primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { prompt = it },
                            enabled = !state.isGenerating,
                            placeholder = {
                                Text(
                                    text = if (isEditMode) "输入修改要求，或直接发送…" else "描述你想生成的画面…",
                                    fontSize = 13.sp,
                                    color = GhColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            maxLines = 4,
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = GhColors.Primary,
                                unfocusedBorderColor = GhColors.Border,
                                focusedContainerColor = GhColors.Bg,
                                unfocusedContainerColor = GhColors.Bg,
                                focusedTextColor = GhColors.TextPrimary,
                                unfocusedTextColor = GhColors.TextPrimary
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(promptFocusRequester)
                        )
                        Spacer(Modifier.width(8.dp))
                        IconButton(
                            onClick = {
                                if (canSubmit) {
                                    onGenerateOrEdit(prompt, selectedPreset, selectedAspect, selectedQuality, selectedCount)
                                    prompt = ""
                                }
                            },
                            enabled = canSubmit,
                            modifier = Modifier
                                .size(46.dp)
                                .background(
                                    color = if (canSubmit) GhColors.UserBubble else GhColors.SurfaceVariant,
                                    shape = RoundedCornerShape(14.dp)
                                )
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = if (isEditMode) "开始改图" else "生成图片",
                                tint = if (canSubmit) GhColors.TextPrimary else GhColors.TextSecondary
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        if (state.turns.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = GhColors.Primary,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = "AI 生图 · 多轮改图 · 一键风格美化",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.TextPrimary
                    )
                    Text(
                        text = "输入描述即可生成高清图片；点击左下角相册图标可上传照片进行「画质美化 / 宫崎骏动漫 / 赛博霓虹」等风格转换，并可一键发给当前 Copilot 会话。",
                        style = MaterialTheme.typography.bodySmall,
                        color = GhColors.TextSecondary
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(state.turns, key = { it.id }) { turn ->
                    ImageStudioTurnCard(
                        turn = turn,
                        canSendToActiveChat = canSendToActiveChat,
                        activeChatTitle = activeChatTitle,
                        onPreview = { bytes -> previewBytes = bytes },
                        onSave = onSaveToGallery,
                        onContinueEdit = { bytes ->
                            onAddReferenceImage(bytes, turn.prompt.take(12))
                            runCatching { promptFocusRequester.requestFocus() }
                        },
                        onReuseSourceImage = { src ->
                            onAddReferenceImage(src.bytes, src.label)
                            runCatching { promptFocusRequester.requestFocus() }
                        },
                        onRetry = { onRetryTurn(turn) },
                        onAttachToChat = onAttachToActiveChat
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) accent.copy(alpha = 0.16f) else GhColors.Bg,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) accent else GhColors.Border),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) accent else GhColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun ImageStudioTurnCard(
    turn: ImageStudioTurn,
    canSendToActiveChat: Boolean,
    activeChatTitle: String?,
    onPreview: (ByteArray) -> Unit,
    onSave: (ByteArray) -> Unit,
    onContinueEdit: (ByteArray) -> Unit,
    onReuseSourceImage: (StudioReferenceImage) -> Unit,
    onRetry: () -> Unit,
    onAttachToChat: (ByteArray) -> Unit
) {
    Surface(
        color = GhColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, GhColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    color = GhColors.Primary.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = if (turn.isEdit) "改图" else "生图",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (!turn.styleLabel.isNullOrBlank()) {
                    Surface(
                        color = GhColors.SurfaceVariant,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = turn.styleLabel,
                            fontSize = 10.sp,
                            color = GhColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = turn.sizeLabel,
                    fontSize = 10.sp,
                    color = GhColors.TextSecondary
                )
            }
            Text(
                text = turn.prompt,
                style = MaterialTheme.typography.bodySmall,
                color = GhColors.TextPrimary
            )
            if (turn.sourceImages.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    turn.sourceImages.forEachIndexed { idx, src ->
                        val srcThumb = remember(src.bytes) { decodeSampledThumbnail(src.bytes) }
                        if (srcThumb != null) {
                            Surface(
                                color = GhColors.Bg,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(0.8.dp, GhColors.Border)
                            ) {
                                Row(
                                    modifier = Modifier.padding(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Image(
                                        bitmap = srcThumb.asImageBitmap(),
                                        contentDescription = "参考图${idx + 1}",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { onPreview(src.bytes) }
                                    )
                                    Column {
                                        Text(
                                            text = "图${idx + 1} · ${src.label.take(8)}",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = GhColors.TextPrimary,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = "+ 加回参考",
                                            fontSize = 10.sp,
                                            color = GhColors.Primary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .clickable { onReuseSourceImage(src) }
                                                .padding(vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            when {
                turn.isLoading -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LowPowerSpinner(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                        Spacer(Modifier.width(10.dp))
                        Text("GPT Image 2.5 Flare 正在绘制中…", fontSize = 12.sp, color = GhColors.TextSecondary)
                    }
                }
                turn.errorMessage != null -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = turn.errorMessage,
                            fontSize = 12.sp,
                            color = GhColors.Red
                        )
                        OutlinedButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("重试本次请求", fontSize = 12.sp)
                        }
                    }
                }
                turn.resultImages.isNotEmpty() -> {
                    var selectedIdx by remember(turn.id, turn.resultImages.size) { mutableStateOf(0) }
                    val safeIdx = selectedIdx.coerceIn(0, turn.resultImages.lastIndex)
                    val activeBytes = turn.resultImages[safeIdx]

                    if (turn.resultImages.size == 1) {
                        val bmp = remember(activeBytes) {
                            BitmapFactory.decodeByteArray(activeBytes, 0, activeBytes.size)
                        }
                        if (bmp != null) {
                            val ratio = (bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()).coerceIn(0.5f, 2.0f)
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = turn.prompt,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(ratio)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onPreview(activeBytes) }
                            )
                        }
                    } else {
                        // 2-column selectable candidate grid; tap selects candidate, tap again previews full-screen
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            turn.resultImages.chunked(2).forEachIndexed { rowIdx, rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    rowItems.forEachIndexed { colIdx, bytes ->
                                        val idx = rowIdx * 2 + colIdx
                                        val isSelected = idx == safeIdx
                                        val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .aspectRatio(1f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(GhColors.Bg)
                                                .clickable {
                                                    if (isSelected) onPreview(bytes) else selectedIdx = idx
                                                }
                                        ) {
                                            if (bmp != null) {
                                                Image(
                                                    bitmap = bmp.asImageBitmap(),
                                                    contentDescription = "方案 ${idx + 1}",
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            }
                                            Surface(
                                                color = if (isSelected) GhColors.Primary else Color.Black.copy(alpha = 0.55f),
                                                shape = RoundedCornerShape(6.dp),
                                                modifier = Modifier
                                                    .align(Alignment.TopStart)
                                                    .padding(6.dp)
                                            ) {
                                                Text(
                                                    text = if (isSelected) "✓ 方案 ${idx + 1}" else "方案 ${idx + 1}",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color.White,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                    if (rowItems.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                            Text(
                                text = "已选「方案 ${safeIdx + 1}」（再点一次全屏预览，下方操作作用于已选方案）",
                                fontSize = 11.sp,
                                color = GhColors.TextSecondary
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onSave(activeBytes) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("存相册", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { onContinueEdit(activeBytes) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("继续改图", fontSize = 12.sp)
                        }
                        if (canSendToActiveChat) {
                            OutlinedButton(
                                onClick = { onAttachToChat(activeBytes) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (!activeChatTitle.isNullOrBlank()) "发给「${activeChatTitle.take(8)}」" else "发给当前会话",
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun decodeSampledThumbnail(bytes: ByteArray): Bitmap? = runCatching {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    var sample = 1
    while (opts.outWidth / sample > 160 || opts.outHeight / sample > 160) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

@Composable
fun ImageStudioStatusBanner(
    state: ImageStudioState,
    onOpenStudio: (sessionId: String?) -> Unit,
    onDismissUnread: () -> Unit,
    modifier: Modifier = Modifier
) {
    val showGenerating = state.isGenerating
    val showCompleted = !showGenerating && state.unreadCompletedSessionId != null
    if (!showGenerating && !showCompleted) return

    Surface(
        color = GhColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, GhColors.Primary.copy(alpha = 0.55f)),
        shadowElevation = 4.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable { onOpenStudio(state.unreadCompletedSessionId ?: state.activeSessionId) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (showGenerating) {
                LowPowerSpinner(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = GhColors.Primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "正在绘制「${state.generatingLabel ?: "图片"}」…",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "后台运行中 · 点击返回画板",
                        fontSize = 10.sp,
                        color = GhColors.TextSecondary
                    )
                }
            } else {
                val thumb = remember(state.unreadCompletedPreviewBytes) {
                    state.unreadCompletedPreviewBytes?.let { decodeSampledThumbnail(it) }
                }
                if (thumb != null) {
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(6.dp))
                    )
                } else {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = GhColors.Primary, modifier = Modifier.size(18.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "「${state.unreadCompletedLabel ?: "AI 生图"}」已生成",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = GhColors.Primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "点击查看成图、继续改图或存相册",
                        fontSize = 10.sp,
                        color = GhColors.TextSecondary
                    )
                }
                IconButton(onClick = onDismissUnread, modifier = Modifier.size(26.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭提示", tint = GhColors.TextSecondary, modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

internal fun savePngToGallery(context: Context, bytes: ByteArray): Result<String> = runCatching {
    val isJpeg = bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
    val ext = if (isJpeg) "jpg" else "png"
    val mime = if (isJpeg) "image/jpeg" else "image/png"
    val filename = "Pilot_${System.currentTimeMillis()}.$ext"
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, filename)
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Pilot")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: error("无法创建相册条目")
    resolver.openOutputStream(uri)?.use { out ->
        out.write(bytes)
        out.flush()
    } ?: error("无法写入相册文件")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        resolver.update(uri, done, null, null)
    }
    filename
}
