package io.github.rinceyuan.pilot.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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

enum class ImageAspectOption(val label: String, val shortLabel: String, val apiSize: String) {
    SQUARE("1:1 方形", "1:1", "1024x1024"),
    LANDSCAPE("3:2 横版", "3:2", "1536x1024"),
    PORTRAIT("2:3 竖版", "2:3", "1024x1536"),
    WIDE_16_9("16:9 横屏", "16:9", "1824x1024"),
    WALLPAPER_9_16("9:16 壁纸", "9:16", "1024x1824")
}

enum class ImageQualityOption(val label: String, val shortLabel: String, val apiValue: String) {
    HIGH("高清精修", "高清", "high"),
    STANDARD("标准速度", "标准", "medium"),
    FAST("极速草图", "极速", "low")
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
        size: String = ImageAspectOption.SQUARE.apiSize,
        quality: ImageQualityOption = ImageQualityOption.HIGH
    ): ByteArray = generateImages(token, prompt, size, quality, count = 1).first()

    suspend fun generateImages(
        token: String,
        prompt: String,
        size: String = ImageAspectOption.SQUARE.apiSize,
        quality: ImageQualityOption = ImageQualityOption.HIGH,
        count: Int = 1
    ): List<ByteArray> = withContext(Dispatchers.IO) {
        val n = count.coerceIn(1, 4)
        onDiagEvent?.invoke("ImageStudio", "generate start model=$MODEL_ID n=$n size=$size quality=${quality.apiValue} promptLen=${prompt.length}")
        val bodyJson = buildJsonObject {
            put("model", MODEL_ID)
            put("prompt", prompt)
            put("n", n)
            put("size", size)
            put("quality", quality.apiValue)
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
        executeImageRequestWithRetry(req, op = "generate")
    }

    suspend fun editImage(
        token: String,
        prompt: String,
        sourceImageBytes: ByteArray,
        sourceMimeType: String = "image/png",
        size: String = ImageAspectOption.SQUARE.apiSize,
        quality: ImageQualityOption = ImageQualityOption.HIGH
    ): ByteArray = editImagesBatch(
        token = token,
        prompt = prompt,
        sourceImages = listOf(sourceImageBytes to sourceMimeType),
        size = size,
        quality = quality,
        count = 1
    ).first()

    suspend fun editImages(
        token: String,
        prompt: String,
        sourceImages: List<Pair<ByteArray, String>>,
        size: String = ImageAspectOption.SQUARE.apiSize,
        quality: ImageQualityOption = ImageQualityOption.HIGH
    ): ByteArray = editImagesBatch(token, prompt, sourceImages, size, quality, count = 1).first()

    suspend fun editImagesBatch(
        token: String,
        prompt: String,
        sourceImages: List<Pair<ByteArray, String>>,
        size: String = ImageAspectOption.SQUARE.apiSize,
        quality: ImageQualityOption = ImageQualityOption.HIGH,
        count: Int = 1
    ): List<ByteArray> = withContext(Dispatchers.IO) {
        require(sourceImages.isNotEmpty()) { "至少需要 1 张参考图" }
        val n = count.coerceIn(1, 4)
        val totalSrcBytes = sourceImages.sumOf { it.first.size }
        onDiagEvent?.invoke(
            "ImageStudio",
            "edit start model=$MODEL_ID n=$n size=$size quality=${quality.apiValue} imgCount=${sourceImages.size} srcBytes=$totalSrcBytes promptLen=${prompt.length}"
        )
        val fieldName = if (sourceImages.size > 1) "image[]" else "image"
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", MODEL_ID)
            .addFormDataPart("prompt", prompt)
            .addFormDataPart("n", n.toString())
            .addFormDataPart("size", size)
            .addFormDataPart("quality", quality.apiValue)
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
        executeImageRequestWithRetry(req, op = "edit")
    }

    private suspend fun executeImageRequestWithRetry(req: Request, op: String): List<ByteArray> {
        var lastErr: Exception? = null
        for (attempt in 1..2) {
            try {
                return executeImageRequest(req, op = op, attempt = attempt)
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 2 && isTransientImageNetworkError(e)) {
                    onDiagEvent?.invoke("ImageStudio", "$op transient error on attempt=$attempt (${e.javaClass.simpleName}), retrying...")
                    kotlinx.coroutines.delay(1200L)
                    continue
                }
                throw e
            }
        }
        throw lastErr ?: IllegalStateException("生图失败")
    }

    private fun executeImageRequest(req: Request, op: String, attempt: Int): List<ByteArray> {
        val startedAt = System.currentTimeMillis()
        try {
            http.newCall(req).execute().use { resp ->
                val headersAt = System.currentTimeMillis()
                val raw = resp.body.string()
                val bodyDoneAt = System.currentTimeMillis()
                val ttfbMs = headersAt - startedAt
                val downloadMs = bodyDoneAt - headersAt
                if (!resp.isSuccessful) {
                    val detail = extractErrorMessage(raw, json)
                    onDiagEvent?.invoke(
                        "ImageStudio",
                        "$op failed attempt=$attempt http=${resp.code} ttfb=${ttfbMs}ms dl=${downloadMs}ms detail=${detail.take(120)}"
                    )
                    val friendly = when (resp.code) {
                        401 -> "登录凭据已失效 (HTTP 401)，请重新登录"
                        403 -> "当前账号无权调用 GPT Image 2.5 Flare (HTTP 403)"
                        429 -> "生图请求过于频繁，请稍后再试 (HTTP 429)"
                        else -> "生图失败 (HTTP ${resp.code})"
                    }
                    throw IllegalStateException(if (detail.isNotBlank()) "$friendly：$detail" else friendly)
                }
                val images = parseImageResponseBytesList(raw, json)
                val decodeMs = System.currentTimeMillis() - bodyDoneAt
                val totalMs = System.currentTimeMillis() - startedAt
                val totalOutBytes = images.sumOf { it.size }
                onDiagEvent?.invoke(
                    "ImageStudio",
                    "$op ok attempt=$attempt http=${resp.code} count=${images.size} rawLen=${raw.length} outBytes=$totalOutBytes ttfb=${ttfbMs}ms dl=${downloadMs}ms decode=${decodeMs}ms total=${totalMs}ms"
                )
                return images
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (e !is IllegalStateException) {
                onDiagEvent?.invoke("ImageStudio", "$op error attempt=$attempt elapsed=${elapsed}ms ${e.javaClass.simpleName}: ${e.message?.take(120)}")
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

        internal fun isTransientImageNetworkError(err: Throwable): Boolean {
            if (err is java.net.SocketException || err is java.io.EOFException || err is java.net.SocketTimeoutException) {
                return true
            }
            val msg = err.message.orEmpty()
            return msg.contains("connection abort", ignoreCase = true) ||
                msg.contains("connection reset", ignoreCase = true) ||
                msg.contains("unexpected end of stream", ignoreCase = true)
        }

        internal fun buildEffectivePrompt(
            userPrompt: String,
            preset: ImageStylePreset?,
            isEdit: Boolean,
            quality: ImageQualityOption = ImageQualityOption.HIGH
        ): String {
            val trimmed = userPrompt.trim()
            val base = if (preset == null) {
                trimmed
            } else if (isEdit) {
                if (trimmed.isEmpty()) preset.editPromptPrefix else "${preset.editPromptPrefix} 额外要求：$trimmed"
            } else {
                if (trimmed.isEmpty()) preset.generatePromptSuffix else "$trimmed，${preset.generatePromptSuffix}"
            }
            if (isEdit && quality == ImageQualityOption.HIGH && base.isNotBlank()) {
                return "$base 请严格保持人物原有五官比例、自然对称的双眼与清晰目光，避免局部畸形变形。"
            }
            return base
        }

        internal fun parseImageResponseBytes(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true }
        ): ByteArray = parseImageResponseBytesList(rawJson, json).first()

        internal fun parseImageResponseBytesList(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true }
        ): List<ByteArray> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: throw IllegalStateException("模型返回了无效的 JSON 响应")
            val dataArr = root["data"]?.jsonArray
                ?: throw IllegalStateException("响应中未包含生成的图片数据 (data)")
            val decoded = dataArr.mapNotNull { el ->
                val b64 = el.jsonObject["b64_json"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            }
            if (decoded.isEmpty()) {
                throw IllegalStateException("响应中未包含有效的图片数据 (b64_json)")
            }
            return decoded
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
