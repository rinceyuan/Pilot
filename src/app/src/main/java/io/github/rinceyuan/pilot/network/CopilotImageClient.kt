package io.github.rinceyuan.pilot.network

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64

data class ImageStylePreset(
    val id: String,
    val label: String,
    val editPromptPrefix: String,
    val generatePromptSuffix: String
)

enum class ImageAspectOption(val label: String, val apiSize: String) {
    SQUARE("1:1 方形", "1024x1024"),
    LANDSCAPE("横版 3:2", "1536x1024"),
    PORTRAIT("竖版 2:3", "1024x1536")
}

/**
 * Direct client for GitHub Copilot's OpenAI `gpt-image-2.5-flare` endpoints:
 * - `POST /v1/images/generations` (text-to-image)
 * - `POST /v1/images/edits` (multi-turn image editing, restyling, and beautification)
 *
 * Uses Pilot's existing GitHub OAuth token — no extra login, API key, or PC host connection required.
 */
class CopilotImageClient(
    private val http: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val onDiagEvent: ((tag: String, message: String) -> Unit)? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun generateImage(
        token: String,
        prompt: String,
        size: String = ImageAspectOption.SQUARE.apiSize
    ): ByteArray = withContext(Dispatchers.IO) {
        onDiagEvent?.invoke("ImageStudio", "generate start model=$MODEL_ID size=$size promptLen=${prompt.length}")
        val bodyJson = buildJsonObject {
            put("model", MODEL_ID)
            put("prompt", prompt)
            put("n", 1)
            put("size", size)
            put("output_format", "jpeg")
            put("output_compression", 85)
        }.toString()
        val req = Request.Builder()
            .url(GENERATIONS_URL)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Copilot-Integration-Id", "copilot-developer-cli")
            .header("Editor-Version", "copilot-cli/1.0.129")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()
        executeImageRequest(req, op = "generate")
    }

    suspend fun editImage(
        token: String,
        prompt: String,
        sourceImageBytes: ByteArray,
        sourceMimeType: String = "image/png",
        size: String = ImageAspectOption.SQUARE.apiSize
    ): ByteArray = editImages(
        token = token,
        prompt = prompt,
        sourceImages = listOf(sourceImageBytes to sourceMimeType),
        size = size
    )

    suspend fun editImages(
        token: String,
        prompt: String,
        sourceImages: List<Pair<ByteArray, String>>,
        size: String = ImageAspectOption.SQUARE.apiSize
    ): ByteArray = withContext(Dispatchers.IO) {
        require(sourceImages.isNotEmpty()) { "至少需要 1 张参考图" }
        val totalSrcBytes = sourceImages.sumOf { it.first.size }
        onDiagEvent?.invoke(
            "ImageStudio",
            "edit start model=$MODEL_ID size=$size imgCount=${sourceImages.size} srcBytes=$totalSrcBytes promptLen=${prompt.length}"
        )
        val fieldName = if (sourceImages.size > 1) "image[]" else "image"
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", MODEL_ID)
            .addFormDataPart("prompt", prompt)
            .addFormDataPart("size", size)
            .addFormDataPart("output_format", "jpeg")
            .addFormDataPart("output_compression", "85")
        sourceImages.forEachIndexed { idx, (bytes, mime) ->
            val ext = when {
                mime.contains("jpeg", ignoreCase = true) || mime.contains("jpg", ignoreCase = true) -> "jpg"
                mime.contains("webp", ignoreCase = true) -> "webp"
                else -> "png"
            }
            builder.addFormDataPart(
                fieldName,
                "input${idx + 1}.$ext",
                bytes.toRequestBody(mime.toMediaType())
            )
        }
        val req = Request.Builder()
            .url(EDITS_URL)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Copilot-Integration-Id", "copilot-developer-cli")
            .header("Editor-Version", "copilot-cli/1.0.129")
            .post(builder.build())
            .build()
        executeImageRequest(req, op = "edit")
    }

    // The blocking call ignores coroutine cancellation (logout, closing the job) and would run for up to
    // its 120 s timeout: cancel the OkHttp call when the coroutine is cancelled.
    private suspend fun executeImageRequest(req: Request, op: String): ByteArray = coroutineScope {
        val call = http.newCall(req)
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            executeBlocking(call, op)
        } finally {
            canceller.cancel()
        }
    }

    private fun executeBlocking(call: Call, op: String): ByteArray {
        val startedAt = System.currentTimeMillis()
        try {
            call.execute().use { resp ->
                val headersAt = System.currentTimeMillis()
                val raw = resp.body.string()
                val bodyDoneAt = System.currentTimeMillis()
                val ttfbMs = headersAt - startedAt
                val downloadMs = bodyDoneAt - headersAt
                if (!resp.isSuccessful) {
                    val detail = extractErrorMessage(raw, json)
                    onDiagEvent?.invoke(
                        "ImageStudio",
                        "$op failed http=${resp.code} ttfb=${ttfbMs}ms dl=${downloadMs}ms detail=${detail.take(120)}"
                    )
                    val friendly = when (resp.code) {
                        401 -> "登录凭据已失效 (HTTP 401)，请重新登录"
                        403 -> "当前账号无权调用 GPT Image 2.5 Flare (HTTP 403)"
                        429 -> "生图请求过于频繁，请稍后再试 (HTTP 429)"
                        else -> "生图失败 (HTTP ${resp.code})"
                    }
                    throw IllegalStateException(if (detail.isNotBlank()) "$friendly：$detail" else friendly)
                }
                val bytes = parseImageResponseBytes(raw, json)
                val decodeMs = System.currentTimeMillis() - bodyDoneAt
                val totalMs = System.currentTimeMillis() - startedAt
                onDiagEvent?.invoke(
                    "ImageStudio",
                    "$op ok http=${resp.code} rawLen=${raw.length} outBytes=${bytes.size} ttfb=${ttfbMs}ms dl=${downloadMs}ms decode=${decodeMs}ms total=${totalMs}ms"
                )
                return bytes
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (e !is IllegalStateException) {
                onDiagEvent?.invoke("ImageStudio", "$op error elapsed=${elapsed}ms ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            }
            throw e
        }
    }

    companion object {
        const val MODEL_ID = "gpt-image-2.5-flare"
        private const val GENERATIONS_URL = "https://api.githubcopilot.com/v1/images/generations"
        private const val EDITS_URL = "https://api.githubcopilot.com/v1/images/edits"

        val STYLE_PRESETS: List<ImageStylePreset> = listOf(
            ImageStylePreset(
                id = "beautify",
                label = "画质美化",
                editPromptPrefix = "请美化这张图片：优化光影、色彩平衡、构图细节与清晰度，保留原有主体与构图。",
                generatePromptSuffix = "高清晰度，柔和自然光影，色彩通透，构图精致"
            ),
            ImageStylePreset(
                id = "flat",
                label = "扁平插画",
                editPromptPrefix = "将这张图片重绘为现代扁平矢量插画风格，色彩明快、线条利落，保留主体元素。",
                generatePromptSuffix = "现代扁平矢量插画风格，色彩明快，干净利落"
            ),
            ImageStylePreset(
                id = "cyber",
                label = "赛博霓虹",
                editPromptPrefix = "将这张图片改为赛博朋克霓虹夜景风格，加入青紫霓虹光效与电影质感，保留主体。",
                generatePromptSuffix = "赛博朋克霓虹光影风格，电影级质感"
            ),
            ImageStylePreset(
                id = "ghibli",
                label = "宫崎骏动漫",
                editPromptPrefix = "将这张图片转换为温暖治愈的吉卜力手绘动漫风格，细腻水彩光影，保留人物与场景结构。",
                generatePromptSuffix = "温暖治愈的吉卜力手绘动漫风格，细腻光影"
            ),
            ImageStylePreset(
                id = "icon",
                label = "极简图标",
                editPromptPrefix = "将这张图片提炼为精致现代的极简 App 图标风格，居中构图，干净背景。",
                generatePromptSuffix = "精致现代的极简 App 图标设计，居中构图，干净背景"
            ),
            ImageStylePreset(
                id = "photo",
                label = "写实摄影",
                editPromptPrefix = "将这张图片增强为电影级写实摄影质感，自然景深、真实材质与柔和光线。",
                generatePromptSuffix = "电影级写实摄影质感，自然景深，细节丰富"
            )
        )

        internal fun buildEffectivePrompt(
            userPrompt: String,
            preset: ImageStylePreset?,
            isEdit: Boolean
        ): String {
            val trimmed = userPrompt.trim()
            if (preset == null) return trimmed
            return if (isEdit) {
                if (trimmed.isEmpty()) preset.editPromptPrefix else "${preset.editPromptPrefix} 额外要求：$trimmed"
            } else {
                if (trimmed.isEmpty()) preset.generatePromptSuffix else "$trimmed，${preset.generatePromptSuffix}"
            }
        }

        internal fun parseImageResponseBytes(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true }
        ): ByteArray {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: throw IllegalStateException("模型返回了无效的 JSON 响应")
            val b64 = root["data"]
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("b64_json")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("响应中未包含生成的图片数据 (b64_json)")
            return runCatching { Base64.getDecoder().decode(b64) }
                .getOrElse { throw IllegalStateException("图片 Base64 解码失败") }
        }

        internal fun extractErrorMessage(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true }
        ): String = runCatching {
            val root = json.parseToJsonElement(rawJson).jsonObject
            (root["error"] as? kotlinx.serialization.json.JsonObject)
                ?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["message"]?.jsonPrimitive?.contentOrNull
                ?: ""
        }.getOrDefault(rawJson.take(160).trim())
    }
}
