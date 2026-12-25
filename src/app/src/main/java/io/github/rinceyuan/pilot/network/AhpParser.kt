package io.github.rinceyuan.pilot.network

import io.github.rinceyuan.pilot.data.ActiveClientInfo
import io.github.rinceyuan.pilot.data.AutoModeResolution
import io.github.rinceyuan.pilot.data.AutoTierFailureNotice
import io.github.rinceyuan.pilot.data.AutopilotObjectiveInfo
import io.github.rinceyuan.pilot.data.BackgroundWorkItem
import io.github.rinceyuan.pilot.data.ChangesetContent
import io.github.rinceyuan.pilot.data.ChangesetDescriptor
import io.github.rinceyuan.pilot.data.ChangesetFileDiff
import io.github.rinceyuan.pilot.data.ChangesetOperationInfo
import io.github.rinceyuan.pilot.data.ChangesetViewerState
import io.github.rinceyuan.pilot.data.ChatCompletionItem
import io.github.rinceyuan.pilot.data.ChatInputOption
import io.github.rinceyuan.pilot.data.ChatInputQuestion
import io.github.rinceyuan.pilot.data.ChatInputRequest
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.CheckpointSummary
import io.github.rinceyuan.pilot.data.CompactionStatus
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.GitHubReferenceItem
import io.github.rinceyuan.pilot.data.McpServerInfo
import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.data.PendingChatMessage
import io.github.rinceyuan.pilot.data.PlanTodoItem
import io.github.rinceyuan.pilot.data.RemoteProjectInfo
import io.github.rinceyuan.pilot.data.RemoteResourceEntry
import io.github.rinceyuan.pilot.data.SessionChangesSummary
import io.github.rinceyuan.pilot.data.SessionInputNeededAlert
import io.github.rinceyuan.pilot.data.SessionPlanState
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.SessionUsageInfo
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.data.ToolConfirmationOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID

object AhpParser {
    data class ParsedSessionMeta(
        val mode: String = "",
        val approvalMode: String = "",
        val effectiveApprovalMode: String = "",
        val effectiveAutoTier: String? = null,
        val usageInfo: SessionUsageInfo? = null,
        val autoModeResolution: AutoModeResolution? = null,
        val autoTierFailure: AutoTierFailureNotice? = null,
        val checkpoints: List<CheckpointSummary> = emptyList(),
        val githubReferences: List<GitHubReferenceItem> = emptyList(),
        val changes: SessionChangesSummary? = null,
        val mcpServers: List<McpServerInfo> = emptyList(),
        val compaction: CompactionStatus = CompactionStatus(),
        val activityLabel: String = "",
        val projectionStoppedReason: String? = null,
        val modelCallFailure: String? = null,
        val inputNeeded: List<SessionInputNeededAlert> = emptyList(),
        val backgroundTaskHintCount: Int = 0
    )

    fun parseAvailableModels(initResult: JsonObject): List<ModelOption> {
        val snapshots = initResult["snapshots"] as? JsonArray ?: return emptyList()
        val rootState = snapshots.firstNotNullOfOrNull { el ->
            val obj = el as? JsonObject
            if (obj?.get("resource")?.jsonPrimitive?.contentOrNull == "ahp-root://") {
                obj["state"] as? JsonObject
            } else null
        } ?: return emptyList()

        val agents = rootState["agents"] as? JsonArray ?: return emptyList()
        val copilotAgent = agents.firstNotNullOfOrNull { el ->
            val obj = el as? JsonObject
            if (obj?.get("provider")?.jsonPrimitive?.contentOrNull == "copilot") obj else null
        } ?: (agents.firstOrNull() as? JsonObject) ?: return emptyList()

        val modelsArr = copilotAgent["models"] as? JsonArray ?: return emptyList()
        return modelsArr.mapNotNull { el ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val id = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = m["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val vendor = (m["_meta"] as? JsonObject)?.get("copilot.modelVendor")?.jsonPrimitive?.contentOrNull.orEmpty()
            val maxCtx = m["maxContextWindow"]?.jsonPrimitive?.intOrNull
            val props = ((m["configSchema"] as? JsonObject)?.get("properties") as? JsonObject)
            val efforts = ((props?.get("reasoningEffort") as? JsonObject)?.get("enum") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            val tiers = ((props?.get("contextTier") as? JsonObject)?.get("enum") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            ModelOption(
                id = id,
                name = name,
                vendor = vendor,
                maxContextWindow = maxCtx,
                reasoningEfforts = efforts,
                contextTiers = tiers
            )
        }
    }

    fun parseSessionMeta(sessionState: JsonObject): ParsedSessionMeta {
        val configValues = (sessionState["config"] as? JsonObject)?.get("values") as? JsonObject
        val mode = configValues?.get("mode")?.jsonPrimitive?.contentOrNull.orEmpty()
        val approvalMode = configValues?.get("approvalMode")?.jsonPrimitive?.contentOrNull.orEmpty()
        val effectiveApproval = configValues?.get("effectiveApprovalMode")?.jsonPrimitive?.contentOrNull
            ?: approvalMode

        val meta = sessionState["_meta"] as? JsonObject
        val usageInfo = parseUsageInfo(meta?.get("copilot.usageInfo") as? JsonObject)
        val autoModeResolution = parseAutoModeResolution(meta?.get("copilot.autoModeResolution"))
        val autoTierFailure = parseAutoTierSwitchFailure(meta?.get("copilot.autoTierSwitchFailure"))
        val checkpoints = parseCheckpoints(meta?.get("copilot.checkpoints"))
        val githubReferences = parseGitHubReferences(meta?.get("copilot.githubReferences"))
        val backgroundTaskHintCount = parseBackgroundTasksHintCount(meta?.get("copilot.backgroundTasksHint"))
        val inputNeeded = parseInputNeededList(sessionState["inputNeeded"] as? JsonArray)

        val firstChat = (sessionState["chats"] as? JsonArray)?.firstOrNull() as? JsonObject
        val changesObj = (firstChat?.get("changes") as? JsonObject)
            ?: (sessionState["changes"] as? JsonObject)
        val changes = if (changesObj != null) {
            val add = changesObj["additions"]?.jsonPrimitive?.intOrNull ?: 0
            val del = changesObj["deletions"]?.jsonPrimitive?.intOrNull ?: 0
            val files = changesObj["files"]?.jsonPrimitive?.intOrNull ?: 0
            if (add > 0 || del > 0 || files > 0) SessionChangesSummary(add, del, files) else null
        } else null

        val customizations = sessionState["customizations"] as? JsonArray
        val mcpServers = customizations?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            if (obj["type"]?.jsonPrimitive?.contentOrNull != "mcpServer") return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val status = (obj["state"] as? JsonObject)?.get("kind")?.jsonPrimitive?.contentOrNull ?: "unknown"
            McpServerInfo(id = id, name = name, status = status)
        }.orEmpty()

        val (activityLabel, activityCompacting) = parseActivitySignal(sessionState["activity"])
        val compactionFromMeta = if (meta?.containsKey("copilot.compaction") == true) {
            parseCompactionStatus(meta["copilot.compaction"], suppressNotice = true)
        } else {
            CompactionStatus()
        }
        val compaction = if (activityCompacting == true && !compactionFromMeta.isCompacting) {
            compactionFromMeta.copy(isCompacting = true, detail = activityLabel.ifBlank { compactionFromMeta.detail })
        } else {
            compactionFromMeta
        }

        val projectionStoppedReason = parseProjectionStopped(meta?.get("copilot.projectionStopped"))
        val modelCallFailure = parseModelCallFailure(meta?.get("copilot.modelCallFailure"))

        return ParsedSessionMeta(
            mode = mode,
            approvalMode = approvalMode,
            effectiveApprovalMode = effectiveApproval,
            effectiveAutoTier = configValues?.get("effectiveAutoTier")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            usageInfo = usageInfo,
            autoModeResolution = autoModeResolution,
            autoTierFailure = autoTierFailure,
            checkpoints = checkpoints,
            githubReferences = githubReferences,
            changes = changes,
            mcpServers = mcpServers,
            compaction = compaction,
            activityLabel = activityLabel,
            projectionStoppedReason = projectionStoppedReason,
            modelCallFailure = modelCallFailure,
            inputNeeded = inputNeeded,
            backgroundTaskHintCount = backgroundTaskHintCount
        )
    }

    fun parseProjectionStopped(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        val defaultNotice = "宿主机已停止同步该会话状态（输出过载或已中断），当前无法继续接收新轮次，建议新建远程会话或在电脑端重新打开。"
        if (el is JsonPrimitive) {
            val boolVal = el.booleanOrNull
            if (boolVal != null) return if (boolVal) defaultNotice else null
            val text = el.contentOrNull?.trim().orEmpty()
            return if (text.isBlank() || text.equals("false", ignoreCase = true)) null
            else if (text.equals("true", ignoreCase = true)) defaultNotice
            else "宿主机已停止同步该会话状态：$text"
        }
        val obj = el as? JsonObject ?: return null
        val explicitStopped = obj["stopped"]?.jsonPrimitive?.booleanOrNull
            ?: obj["active"]?.jsonPrimitive?.booleanOrNull
            ?: obj["isStopped"]?.jsonPrimitive?.booleanOrNull
        if (explicitStopped == false) return null
        val detail = obj["message"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["reason"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["detail"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
        return if (!detail.isNullOrBlank()) {
            "宿主机已停止同步该会话状态：$detail（建议新建远程会话或在电脑端重新打开）"
        } else {
            defaultNotice
        }
    }

    fun parseModelCallFailure(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        if (el is JsonPrimitive) {
            val boolVal = el.booleanOrNull
            if (boolVal == false) return null
            val text = el.contentOrNull?.trim().orEmpty()
            if (text.isBlank() || text.equals("false", ignoreCase = true)) return null
            return if (text.equals("true", ignoreCase = true)) "宿主机最近一次模型调用失败" else "模型调用异常：$text"
        }
        val obj = el as? JsonObject ?: return null
        val detail = obj["message"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["error"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["reason"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["code"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
            ?: return null
        return "模型调用异常：$detail"
    }

    /**
     * Extracts a metadata key from a `session/metaChanged` action regardless of wire shape:
     * `_meta: { key: val }`, `meta: { key: val }`, `{ key: "...", value: ... }`, or direct field.
     * Returns `(present, element)` so explicit `null` removals can be distinguished from absent keys.
     */
    fun extractMetaValue(action: JsonObject, key: String): Pair<Boolean, JsonElement?> {
        val underscoreMeta = action["_meta"] as? JsonObject
        if (underscoreMeta != null && underscoreMeta.containsKey(key)) {
            return true to underscoreMeta[key]
        }
        val plainMeta = action["meta"] as? JsonObject
        if (plainMeta != null && plainMeta.containsKey(key)) {
            return true to plainMeta[key]
        }
        if (action["key"]?.jsonPrimitive?.contentOrNull == key) {
            return true to action["value"]
        }
        if (action.containsKey(key)) {
            return true to action[key]
        }
        return false to null
    }

    fun formatCompactTokens(tokens: Long): String = when {
        tokens >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000L -> "${tokens / 1_000L}k"
        else -> "$tokens"
    }

    fun parseCompactionStatus(
        el: JsonElement?,
        prev: CompactionStatus = CompactionStatus(),
        suppressNotice: Boolean = false
    ): CompactionStatus {
        if (el == null || el is JsonNull) {
            return if (prev.isCompacting) {
                CompactionStatus(
                    isCompacting = false,
                    summaryNotice = if (suppressNotice) null else (prev.summaryNotice ?: "已完成对话压缩")
                )
            } else {
                prev.copy(isCompacting = false)
            }
        }

        if (el is JsonPrimitive) {
            val boolVal = el.booleanOrNull
            if (boolVal != null) {
                return if (boolVal) {
                    CompactionStatus(isCompacting = true, detail = prev.detail)
                } else {
                    CompactionStatus(
                        isCompacting = false,
                        summaryNotice = if (suppressNotice) null else if (prev.isCompacting) "已完成对话压缩" else prev.summaryNotice
                    )
                }
            }
            val str = el.contentOrNull?.trim().orEmpty()
            val lower = str.lowercase()
            val active = lower in setOf("started", "start", "in_progress", "inprogress", "running", "compacting", "active", "summarizing")
            val completed = lower in setOf("completed", "complete", "done", "succeeded", "success", "idle", "finished")
            return when {
                active -> CompactionStatus(isCompacting = true, detail = str)
                completed -> CompactionStatus(
                    isCompacting = false,
                    summaryNotice = if (suppressNotice) null else if (prev.isCompacting) "已完成对话压缩" else prev.summaryNotice
                )
                else -> prev
            }
        }

        val obj = el as? JsonObject ?: return prev
        val boolActive = obj["inProgress"]?.jsonPrimitive?.booleanOrNull
            ?: obj["isCompacting"]?.jsonPrimitive?.booleanOrNull
            ?: obj["compacting"]?.jsonPrimitive?.booleanOrNull
            ?: obj["active"]?.jsonPrimitive?.booleanOrNull
        val stateStr = (obj["status"] ?: obj["state"] ?: obj["phase"] ?: obj["kind"])
            ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val stateLower = stateStr.lowercase()
        val detail = (obj["detail"] ?: obj["message"] ?: obj["label"])
            ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val preTokens = (obj["preCompactionTokens"] ?: obj["beforeTokens"])?.jsonPrimitive?.longOrNull
        val postTokens = (obj["postCompactionTokens"] ?: obj["afterTokens"])?.jsonPrimitive?.longOrNull
        val tokensRemoved = obj["tokensRemoved"]?.jsonPrimitive?.longOrNull

        val isNowCompacting = when {
            boolActive != null -> boolActive
            stateLower in setOf("started", "start", "in_progress", "inprogress", "running", "compacting", "active", "summarizing") -> true
            stateLower in setOf("completed", "complete", "done", "succeeded", "success", "idle", "finished", "failed", "error", "cancelled") -> false
            else -> false
        }

        if (isNowCompacting) {
            return CompactionStatus(
                isCompacting = true,
                detail = detail,
                preTokens = preTokens,
                postTokens = postTokens,
                summaryNotice = null
            )
        }

        val isExplicitComplete = stateLower in setOf("completed", "complete", "done", "succeeded", "success") ||
            (preTokens != null && postTokens != null && preTokens > postTokens) ||
            (tokensRemoved != null && tokensRemoved > 0L)
        val notice = if (suppressNotice) {
            null
        } else {
            when {
                preTokens != null && postTokens != null && preTokens > postTokens ->
                    "已完成对话压缩（${formatCompactTokens(preTokens)} → ${formatCompactTokens(postTokens)} tokens）"
                tokensRemoved != null && tokensRemoved > 0L ->
                    "已完成对话压缩（已释放 ${formatCompactTokens(tokensRemoved)} tokens）"
                prev.isCompacting || isExplicitComplete ->
                    "已完成对话压缩"
                else -> prev.summaryNotice
            }
        }

        return CompactionStatus(
            isCompacting = false,
            detail = "",
            preTokens = preTokens,
            postTokens = postTokens,
            summaryNotice = notice
        )
    }

    /**
     * Parses `activity` from `SessionState`/`ChatState` snapshots or `activityChanged` actions.
     * Returns `(displayLabel, isCompactingOrNull)` where `true` = compacting active, `false` = clearly idle/done, `null` = unrelated/ambiguous.
     */
    fun parseActivitySignal(el: JsonElement?): Pair<String, Boolean?> {
        if (el == null || el is JsonNull) return "" to false
        val rawStr = when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonObject -> listOfNotNull(
                el["kind"]?.jsonPrimitive?.contentOrNull,
                el["status"]?.jsonPrimitive?.contentOrNull,
                el["state"]?.jsonPrimitive?.contentOrNull,
                el["phase"]?.jsonPrimitive?.contentOrNull,
                el["label"]?.jsonPrimitive?.contentOrNull,
                el["detail"]?.jsonPrimitive?.contentOrNull,
                el["message"]?.jsonPrimitive?.contentOrNull
            ).joinToString(" ")
            else -> ""
        }.trim()

        if (rawStr.isEmpty()) return "" to null
        val lower = rawStr.lowercase()
        val label = when (el) {
            is JsonObject -> (el["label"] ?: el["detail"] ?: el["message"] ?: el["phase"] ?: el["kind"] ?: el["status"])
                ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            is JsonPrimitive -> rawStr
            else -> ""
        }
        return when {
            lower.contains("compact") || lower.contains("压缩") -> label to true
            lower == "idle" || lower == "ready" || lower == "none" -> "" to false
            else -> label to null
        }
    }

    fun parsePendingMessages(chatState: JsonObject): List<PendingChatMessage> {
        val result = mutableListOf<PendingChatMessage>()
        (chatState["steeringMessage"] as? JsonObject)?.let { pm ->
            parseSinglePendingMessage(pm, defaultKind = "steering")?.let(result::add)
        }
        val queued = chatState["queuedMessages"] as? JsonArray
        if (queued != null) {
            for (el in queued) {
                (el as? JsonObject)?.let { pm ->
                    parseSinglePendingMessage(pm, defaultKind = "queued")?.let(result::add)
                }
            }
        }
        return result
    }

    internal fun parseSinglePendingMessage(obj: JsonObject, defaultKind: String = "queued"): PendingChatMessage? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val kind = obj["kind"]?.jsonPrimitive?.contentOrNull?.ifBlank { defaultKind } ?: defaultKind
        val msgObj = obj["message"] as? JsonObject
        val text = msgObj?.get("text")?.jsonPrimitive?.contentOrNull
            ?: msgObj?.get("content")?.jsonPrimitive?.contentOrNull
            ?: obj["text"]?.jsonPrimitive?.contentOrNull
            ?: ""
        if (text.isBlank()) return null
        return PendingChatMessage(id = id, kind = kind, text = text)
    }


    fun parseChatSnapshot(state: JsonObject): List<ChatTurn> {
        val result = mutableListOf<ChatTurn>()
        val turnsArr = state["turns"] as? JsonArray
        if (turnsArr != null) {
            for (t in turnsArr) {
                (t as? JsonObject)?.let { result.add(parseTurn(it, isActive = false)) }
            }
        }
        val activeObj = state["activeTurn"] as? JsonObject
        if (activeObj != null) {
            val active = parseTurn(activeObj, isActive = true)
            val idx = result.indexOfFirst { it.id == active.id }
            if (idx >= 0) result[idx] = active else result.add(active)
        }
        return result
    }

    fun parseTurn(obj: JsonObject, isActive: Boolean): ChatTurn {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: obj["turnId"]?.jsonPrimitive?.contentOrNull
            ?: "turn-${System.nanoTime()}"
        val startedAt = obj["startedAt"]?.jsonPrimitive?.contentOrNull
        val duration = obj["duration"]?.jsonPrimitive?.longOrNull
        val state = obj["state"]?.jsonPrimitive?.contentOrNull

        val msgObj = obj["message"] as? JsonObject
            ?: obj["userMessage"] as? JsonObject
        val userText = msgObj?.get("text")?.jsonPrimitive?.contentOrNull
            ?: msgObj?.get("content")?.jsonPrimitive?.contentOrNull
            ?: ""
        val modelObj = msgObj?.get("model") as? JsonObject
        val modelId = modelObj?.get("id")?.jsonPrimitive?.contentOrNull
        val modelCfg = modelObj?.get("config") as? JsonObject
        val modelReasoningEffort = modelCfg?.get("reasoningEffort")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val modelContextTier = modelCfg?.get("contextTier")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val modelProviderId = modelCfg?.get("providerId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val msgMeta = msgObj?.get("_meta") as? JsonObject
        val isInternal = msgMeta?.get("copilot.visibility")?.jsonPrimitive?.contentOrNull
            .equals("internal", ignoreCase = true)
        val attachmentLabels = extractAttachmentLabels(msgObj?.get("attachments") as? JsonArray)

        val partsArr = (obj["responseParts"] as? JsonArray) ?: (obj["parts"] as? JsonArray)
        val parts = partsArr?.mapNotNull { (it as? JsonObject)?.let(::parsePart) }.orEmpty()
        val lastRawPart = partsArr?.lastOrNull() as? JsonObject
        val isResumable = state == "error" &&
            lastRawPart?.get("kind")?.jsonPrimitive?.contentOrNull == "error" &&
            lastRawPart["resumable"]?.jsonPrimitive?.booleanOrNull == true

        return ChatTurn(
            id = id,
            startedAt = startedAt,
            userText = userText,
            modelId = modelId,
            modelReasoningEffort = modelReasoningEffort,
            modelContextTier = modelContextTier,
            modelProviderId = modelProviderId,
            parts = parts,
            isActive = isActive,
            state = state,
            durationMs = duration,
            isInternal = isInternal,
            attachmentLabels = attachmentLabels,
            isResumable = isResumable
        )
    }

    fun parsePart(obj: JsonObject): ChatPart? {
        val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: return null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "$kind-${System.nanoTime()}"
        return when (kind) {
            "markdown", "text" -> ChatPart.Markdown(
                id = id,
                content = obj["content"]?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: ""
            )
            "reasoning", "thinking" -> ChatPart.Reasoning(
                id = id,
                content = obj["content"]?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: ""
            )
            "toolCall" -> {
                val tc = obj["toolCall"] as? JsonObject ?: obj
                val callId = tc["toolCallId"]?.jsonPrimitive?.contentOrNull ?: id
                val toolName = tc["toolName"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val displayName = tc["displayName"].textOrMarkdown()
                    ?: tc["invocationMessage"].textOrMarkdown()
                    ?: toolName
                val intention = tc["intention"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val isTaskComplete = toolName == "task_complete" ||
                    displayName.equals("Task complete", ignoreCase = true) ||
                    displayName.equals("Marking task complete", ignoreCase = true)
                val inputLimit = if (isTaskComplete) 16000 else 2000
                val outputLimit = if (isTaskComplete) 16000 else 3000
                val input = (tc["toolInput"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.take(inputLimit).orEmpty()
                val statusStr = tc["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val success = tc["success"]?.jsonPrimitive?.booleanOrNull
                val confirmationTitle = tc["confirmationTitle"].textOrMarkdown().orEmpty()
                val confirmationOptions = parseToolConfirmationOptions(
                    (tc["options"] as? JsonArray) ?: (tc["confirmationOptions"] as? JsonArray)
                )
                val authObj = tc["auth"] as? JsonObject
                val authDesc = authObj?.get("description")?.jsonPrimitive?.contentOrNull
                    ?: authObj?.get("reason")?.jsonPrimitive?.contentOrNull
                    ?: ""
                val status = parseToolCallStatus(statusStr, success)
                val rich = extractRichToolOutput(tc["content"], maxChars = outputLimit)
                ChatPart.ToolCall(
                    id = callId,
                    toolName = toolName,
                    displayName = displayName,
                    intention = intention,
                    input = input,
                    output = rich.text,
                    outputResourceUri = rich.resourceUri,
                    outputSizeHint = rich.sizeHint,
                    inlineDiff = rich.inlineDiff,
                    subagentSummary = rich.subagentSummary,
                    status = status,
                    confirmationTitle = confirmationTitle,
                    confirmationOptions = confirmationOptions,
                    authDescription = authDesc
                )
            }
            "inputRequest" -> {
                val reqObj = (obj["request"] as? JsonObject) ?: obj
                val response = obj["response"]?.jsonPrimitive?.contentOrNull
                    ?: reqObj["response"]?.jsonPrimitive?.contentOrNull
                val parsed = parseInputRequest(reqObj, response = response) ?: return null
                ChatPart.InputRequest(id = parsed.id, request = parsed)
            }
            "taskComplete", "task_complete" -> {
                val content = obj["summary"]?.jsonPrimitive?.contentOrNull
                    ?: obj["content"]?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                ChatPart.ToolCall(
                    id = id,
                    toolName = "task_complete",
                    displayName = "Task complete",
                    output = content.take(16000),
                    status = ToolCallStatus.COMPLETED
                )
            }
            "error" -> {
                val errObj = obj["error"] as? JsonObject
                val errMsg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: obj["content"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                if (errMsg.isNotBlank()) {
                    val hint = AhpExtrasParser.turnErrorHint(errMsg)?.let { "\n\n> $it" } ?: ""
                    ChatPart.Markdown(id = id, content = "⚠️ 错误: $errMsg$hint")
                } else null
            }
            else -> {
                val fallback = obj["content"].textOrMarkdown()
                    ?: obj["text"].textOrMarkdown()
                if (!fallback.isNullOrBlank()) ChatPart.Markdown(id = id, content = fallback) else null
            }
        }
    }

    fun isTaskCompleteTool(part: ChatPart.ToolCall): Boolean =
        part.toolName == "task_complete" ||
            part.displayName.equals("Task complete", ignoreCase = true) ||
            part.displayName.equals("Marking task complete", ignoreCase = true)

    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun extractTaskCompleteSummary(part: ChatPart.ToolCall): String {
        val rawOut = part.output.trim()
        if (rawOut.isNotBlank()) {
            return rawOut.removePrefix("Task completed:").trim()
        }
        val rawIn = part.input.trim()
        if (rawIn.startsWith("{")) {
            val fromJson = runCatching {
                lenientJson.parseToJsonElement(rawIn).jsonObject["summary"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.trim()
            if (!fromJson.isNullOrBlank()) return fromJson
        }
        return part.intention.trim()
    }

    data class RichToolOutput(
        val text: String = "",
        val resourceUri: String? = null,
        val sizeHint: Long? = null,
        val inlineDiff: String = "",
        val subagentSummary: String = ""
    )

    internal fun extractRichToolOutput(contentEl: JsonElement?, maxChars: Int = 3000): RichToolOutput {
        if (contentEl == null || contentEl is JsonNull) return RichToolOutput()
        if (contentEl is JsonPrimitive) {
            return RichToolOutput(text = contentEl.contentOrNull?.take(maxChars).orEmpty())
        }
        val items = when (contentEl) {
            is JsonArray -> contentEl.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(contentEl)
        }
        val textParts = mutableListOf<String>()
        var resUri: String? = null
        var sizeHint: Long? = null
        val diffs = mutableListOf<String>()
        val subagents = mutableListOf<String>()

        for (item in items) {
            val kind = item["type"]?.jsonPrimitive?.contentOrNull
                ?: item["kind"]?.jsonPrimitive?.contentOrNull
                ?: ""
            when (kind) {
                "resource" -> {
                    val uri = item["uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (uri != null && resUri == null) {
                        resUri = uri
                        sizeHint = item["sizeHint"]?.jsonPrimitive?.longOrNull
                    }
                    item["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let(textParts::add)
                }
                "fileEdit" -> {
                    val beforeObj = item["before"] as? JsonObject
                    val afterObj = item["after"] as? JsonObject
                    val path = (afterObj?.get("uri")?.jsonPrimitive?.contentOrNull
                        ?: beforeObj?.get("uri")?.jsonPrimitive?.contentOrNull
                        ?: "").removePrefix("file:///").removePrefix("file://")
                    val diffObj = item["diff"] as? JsonObject
                    val rawDiff = item["diff"]?.let { d ->
                        when (d) {
                            is JsonPrimitive -> d.contentOrNull
                            is JsonObject -> d["text"]?.jsonPrimitive?.contentOrNull
                            else -> null
                        }
                    }
                    if (!rawDiff.isNullOrBlank()) {
                        diffs.add(rawDiff.take(4000))
                    } else {
                        val added = diffObj?.get("added")?.jsonPrimitive?.intOrNull ?: 0
                        val removed = diffObj?.get("removed")?.jsonPrimitive?.intOrNull ?: 0
                        val summary = buildString {
                            if (path.isNotBlank()) append(path.substringAfterLast('/').substringAfterLast('\\'))
                            if (added > 0 || removed > 0) append(" (+$added -$removed)")
                        }.trim()
                        if (summary.isNotBlank()) textParts.add("文件修改：$summary")
                    }
                }
                "subagent" -> {
                    val agentName = item["agentName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val desc = item["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val label = listOf(agentName.ifBlank { "Subagent" }, title, desc)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    if (label.isNotBlank()) subagents.add(label)
                }
                "terminal" -> {
                    val cmd = item["commandLine"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val out = item["output"]?.jsonPrimitive?.contentOrNull
                        ?: item["text"]?.jsonPrimitive?.contentOrNull
                        ?: ""
                    val exitCode = item["exitCode"]?.jsonPrimitive?.intOrNull
                    val block = buildString {
                        if (cmd.isNotBlank()) appendLine("$ $cmd")
                        if (out.isNotBlank()) appendLine(out)
                        if (exitCode != null && exitCode != 0) append("exitCode=$exitCode")
                    }.trim()
                    if (block.isNotBlank()) textParts.add(block)
                }
                else -> {
                    val t = item["text"]?.jsonPrimitive?.contentOrNull
                        ?: item["content"]?.jsonPrimitive?.contentOrNull
                    if (!t.isNullOrBlank()) textParts.add(t)
                    val uri = item["uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("ahp-") }
                    if (uri != null && resUri == null) {
                        resUri = uri
                        sizeHint = item["sizeHint"]?.jsonPrimitive?.longOrNull
                    }
                }
            }
        }
        return RichToolOutput(
            text = textParts.joinToString("\n").take(maxChars),
            resourceUri = resUri,
            sizeHint = sizeHint,
            inlineDiff = diffs.joinToString("\n").take(5000),
            subagentSummary = subagents.joinToString("\n").take(500)
        )
    }

    fun parseHostListSessions(result: JsonObject, env: EnvironmentInfo): List<SessionSummary> {
        val items = result["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val resource = obj["resource"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val id = resource.removePrefix("ahp-session:/").trim().ifBlank { return@mapNotNull null }
            val metaObj = obj["_meta"] as? JsonObject
            val title = listOf(
                obj["title"]?.jsonPrimitive?.contentOrNull,
                obj["name"]?.jsonPrimitive?.contentOrNull,
                obj["summary"]?.jsonPrimitive?.contentOrNull,
                metaObj?.get("title")?.jsonPrimitive?.contentOrNull,
                metaObj?.get("name")?.jsonPrimitive?.contentOrNull,
                metaObj?.get("summary")?.jsonPrimitive?.contentOrNull
            )
                .mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .firstOrNull { !io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(it) }
                .orEmpty()
            // AHP SessionStatus bit set (CLI 1.0.129): Idle = 1, Error = 2, InProgress = 8,
            // InputNeeded = 8|16, IsRead = 32, IsArchived = 64. An errored session stays usable, so it maps to idle.
            val statusInt = obj["status"]?.jsonPrimitive?.intOrNull
            // Archived on the host (e.g. from the PC): not part of the live list.
            if (statusInt != null && (statusInt and 64) != 0) return@mapNotNull null
            val stateStr = if (statusInt != null && (statusInt and 8) != 0) "in_progress" else "idle"
            val modifiedAt = obj["modifiedAt"]?.jsonPrimitive?.contentOrNull
            val createdAt = obj["createdAt"]?.jsonPrimitive?.contentOrNull
            val rawWorkingDir = listOf(
                // CLI 1.0.129 publishes `workingDirectories: [file URI, ...]`; the first one is the primary directory
                ((obj["workingDirectories"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull,
                obj["workingDirectory"]?.jsonPrimitive?.contentOrNull,
                obj["cwd"]?.jsonPrimitive?.contentOrNull,
                obj["directory"]?.jsonPrimitive?.contentOrNull,
                metaObj?.get("workingDirectory")?.jsonPrimitive?.contentOrNull,
                metaObj?.get("cwd")?.jsonPrimitive?.contentOrNull,
                ((metaObj?.get("copilot.context") as? JsonObject)?.get("cwd")?.jsonPrimitive?.contentOrNull)
            ).firstNotNullOfOrNull { normalizeRemoteDirectoryPath(it) }
            SessionSummary(
                id = id,
                name = title.ifBlank { "宿主机活跃会话 (${id.take(8)})" },
                state = stateStr,
                environmentId = env.id,
                environmentKind = env.kind.ifBlank { "user-local" },
                ahpResourceUri = resource,
                lastUpdatedAt = modifiedAt ?: createdAt,
                createdAt = createdAt,
                workingDirectory = rawWorkingDir,
                hostIsRead = statusInt?.let { (it and 32) != 0 }
            )
        }
    }

    internal fun normalizeRemoteDirectoryPath(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val unescaped = if (trimmed.startsWith("file://", ignoreCase = true)) {
            val withoutScheme = trimmed.substring("file://".length)
            val decoded = runCatching {
                java.net.URLDecoder.decode(withoutScheme, "UTF-8")
            }.getOrDefault(withoutScheme)
            // On Windows, file:///C:/foo decodes to /C:/foo -> strip leading slash
            if (decoded.length >= 3 && decoded[0] == '/' && decoded[2] == ':' && decoded[1].isLetter()) {
                decoded.substring(1)
            } else if (decoded.startsWith("/\\\\?\\") || decoded.startsWith("///?/")) {
                decoded.substring(1)
            } else {
                decoded
            }
        } else {
            trimmed
        }
        val stripped = when {
            unescaped.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> "\\\\" + unescaped.substring(8)
            unescaped.startsWith("//?/UNC/", ignoreCase = true) -> "\\\\" + unescaped.substring(8)
            unescaped.startsWith("\\\\?\\") -> unescaped.substring(4)
            unescaped.startsWith("//?/") -> unescaped.substring(4)
            else -> unescaped
        }
        return stripped.trim().ifBlank { null }
    }

    /**
     * Coalesces consecutive `chat/delta` actions targeting the same `(turnId, partId)` inside a
     * single AWPS `batch` frame before applying them to [turns], avoiding O(N * turns) list copies
     * and Compose recompositions during high-speed streaming.
     */

    fun parseToolCallStatus(statusStr: String, success: Boolean?): ToolCallStatus = when {
        statusStr == "pending-confirmation" -> ToolCallStatus.PENDING_CONFIRMATION
        statusStr == "pending-result-confirmation" -> ToolCallStatus.PENDING_RESULT_CONFIRMATION
        statusStr == "auth-required" -> ToolCallStatus.AUTH_REQUIRED
        statusStr == "cancelled" -> ToolCallStatus.CANCELLED
        success == false || statusStr == "failed" || statusStr == "error" -> ToolCallStatus.FAILED
        statusStr == "completed" || success == true -> ToolCallStatus.COMPLETED
        else -> ToolCallStatus.RUNNING
    }

    fun parseToolConfirmationOptions(arr: JsonArray?): List<ToolConfirmationOption> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val label = o["label"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val kind = o["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val group = o["group"]?.jsonPrimitive?.longOrNull
            ToolConfirmationOption(id = id, label = label, kind = kind, group = group)
        }
    }

    fun parseInputRequest(obj: JsonObject, response: String? = null): ChatInputRequest? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val message = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = obj["url"]?.jsonPrimitive?.contentOrNull
        val questionsArr = obj["questions"] as? JsonArray
        val questions = questionsArr?.mapNotNull { el ->
            val q = el as? JsonObject ?: return@mapNotNull null
            val qId = q["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val spec = (q["input"] as? JsonObject) ?: q
            val kind = spec["kind"]?.jsonPrimitive?.contentOrNull
                ?: q["kind"]?.jsonPrimitive?.contentOrNull
                ?: "text"
            val title = q["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val qMsg = q["message"]?.jsonPrimitive?.contentOrNull
                ?: q["description"]?.jsonPrimitive?.contentOrNull
                ?: ""
            val required = q["required"]?.jsonPrimitive?.booleanOrNull ?: false
            val allowFreeform = spec["allowFreeformInput"]?.jsonPrimitive?.booleanOrNull
                ?: q["allowFreeformInput"]?.jsonPrimitive?.booleanOrNull
                ?: false
            val optionsArr = (spec["options"] as? JsonArray) ?: (q["options"] as? JsonArray)
            val options = optionsArr?.mapNotNull { oEl ->
                val o = oEl as? JsonObject ?: return@mapNotNull null
                val oId = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val label = o["label"]?.jsonPrimitive?.contentOrNull?.ifBlank { oId } ?: oId
                val desc = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val recommended = o["recommended"]?.jsonPrimitive?.booleanOrNull ?: false
                ChatInputOption(id = oId, label = label, description = desc, recommended = recommended)
            }.orEmpty()
            val defaultEl = spec["defaultValue"] ?: spec["default"] ?: q["defaultValue"] ?: q["default"]
            val defaultBool = (defaultEl as? JsonPrimitive)?.booleanOrNull
            val defaultText = if (kind == "text" || kind == "single-select") (defaultEl as? JsonPrimitive)?.contentOrNull else null
            val defaultNumber = if (kind == "number" || kind == "integer") (defaultEl as? JsonPrimitive)?.contentOrNull else null
            val min = spec["min"]?.jsonPrimitive?.longOrNull ?: q["min"]?.jsonPrimitive?.longOrNull
            val max = spec["max"]?.jsonPrimitive?.longOrNull ?: q["max"]?.jsonPrimitive?.longOrNull
            ChatInputQuestion(
                id = qId,
                title = title,
                message = qMsg,
                required = required,
                kind = kind,
                options = options,
                allowFreeformInput = allowFreeform,
                defaultText = defaultText,
                defaultBool = defaultBool,
                defaultNumber = defaultNumber,
                min = min,
                max = max
            )
        }.orEmpty()

        val answersSummary = formatInputAnswersSummary(obj["answers"] as? JsonObject)
        val allowsPlanRejectionFeedback = ((obj["_meta"] as? JsonObject)
            ?.get("copilot.planRejectionFeedback") as? JsonObject)
            ?.get("available")?.jsonPrimitive?.booleanOrNull == true
        return ChatInputRequest(
            id = id,
            message = message,
            url = url,
            questions = questions,
            response = response,
            submittedSummary = answersSummary,
            allowsPlanRejectionFeedback = allowsPlanRejectionFeedback
        )
    }

    internal fun formatInputAnswersSummary(answersObj: JsonObject?): String? {
        if (answersObj == null || answersObj.isEmpty()) return null
        val parts = answersObj.entries.mapNotNull { (_, v) ->
            val ansObj = v as? JsonObject ?: return@mapNotNull null
            val valObj = ansObj["value"] as? JsonObject ?: return@mapNotNull null
            val kind = valObj["kind"]?.jsonPrimitive?.contentOrNull
            when (kind) {
                "text" -> valObj["value"]?.jsonPrimitive?.contentOrNull
                "boolean" -> if (valObj["value"]?.jsonPrimitive?.booleanOrNull == true) "是" else "否"
                "number" -> valObj["value"]?.jsonPrimitive?.contentOrNull
                "selected" -> {
                    val sel = valObj["value"]?.jsonPrimitive?.contentOrNull
                    val ff = (valObj["freeformValues"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        ?.joinToString(", ")
                    listOfNotNull(sel, ff?.takeIf { it.isNotBlank() }).joinToString(" / ")
                }
                "selected-many" -> {
                    val sels = (valObj["value"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    val ff = (valObj["freeformValues"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    (sels + ff).joinToString(", ")
                }
                else -> valObj["value"]?.jsonPrimitive?.contentOrNull
            }?.takeIf { it.isNotBlank() }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun parseGetPlanResult(result: JsonObject): SessionPlanState {
        val planObj = result["plan"] as? JsonObject
        val exists = planObj?.get("exists")?.jsonPrimitive?.booleanOrNull
            ?: result["exists"]?.jsonPrimitive?.booleanOrNull
            ?: false
        val content = planObj?.get("content")?.jsonPrimitive?.contentOrNull
            ?: result["content"]?.jsonPrimitive?.contentOrNull
            ?: ""

        val depsByTodo = mutableMapOf<String, MutableList<String>>()
        (result["dependencies"] as? JsonArray)?.forEach { el ->
            val dep = el as? JsonObject ?: return@forEach
            val todoId = dep["todoId"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val dependsOn = dep["dependsOn"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            depsByTodo.getOrPut(todoId) { mutableListOf() }.add(dependsOn)
        }

        val todos = (result["todos"] as? JsonArray)?.mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val id = t["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = t["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id
            val status = t["status"]?.jsonPrimitive?.contentOrNull?.ifBlank { "pending" } ?: "pending"
            val desc = t["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val inlineDeps = ((t["dependsOn"] as? JsonArray) ?: (t["depends_on"] as? JsonArray))
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            PlanTodoItem(
                id = id,
                title = title,
                status = status,
                description = desc,
                dependsOn = (depsByTodo[id].orEmpty() + inlineDeps).distinct()
            )
        }.orEmpty()

        return SessionPlanState(
            isLoading = false,
            loaded = true,
            exists = exists || content.isNotBlank(),
            content = content,
            todos = todos,
            errorMessage = null
        )
    }

    fun findPendingApprovalTool(turns: List<ChatTurn>): Pair<String, ChatPart.ToolCall>? {
        for (i in turns.indices.reversed()) {
            val turn = turns[i]
            val tc = turn.parts.lastOrNull {
                it is ChatPart.ToolCall && (
                    it.status == ToolCallStatus.PENDING_CONFIRMATION ||
                        it.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION
                    )
            } as? ChatPart.ToolCall
            if (tc != null) return turn.id to tc
        }
        return null
    }

    fun findAuthRequiredTool(turns: List<ChatTurn>): Pair<String, ChatPart.ToolCall>? {
        for (i in turns.indices.reversed()) {
            val turn = turns[i]
            val tc = turn.parts.lastOrNull {
                it is ChatPart.ToolCall && it.status == ToolCallStatus.AUTH_REQUIRED
            } as? ChatPart.ToolCall
            if (tc != null) return turn.id to tc
        }
        return null
    }

    internal fun formatSingleInputAnswer(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        if (el is JsonPrimitive) return el.contentOrNull?.takeIf { it.isNotBlank() }
        val obj = el as? JsonObject ?: return null
        val kind = obj["kind"]?.jsonPrimitive?.contentOrNull
        return when (kind) {
            "text" -> obj["value"]?.jsonPrimitive?.contentOrNull
            "boolean" -> obj["value"]?.jsonPrimitive?.booleanOrNull?.let { if (it) "是" else "否" }
            "number", "integer" -> obj["value"]?.jsonPrimitive?.contentOrNull
            "selected" -> obj["freeform"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["optionId"]?.jsonPrimitive?.contentOrNull
            "selected-many" -> {
                val ids = (obj["optionIds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                val free = (obj["freeform"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                (ids + free).joinToString(", ").takeIf { it.isNotBlank() }
            }
            else -> obj["value"]?.jsonPrimitive?.contentOrNull
                ?: obj["freeform"]?.jsonPrimitive?.contentOrNull
                ?: obj["optionId"]?.jsonPrimitive?.contentOrNull
        }
    }


    fun findPendingInputRequest(turns: List<ChatTurn>): ChatInputRequest? {
        for (i in turns.indices.reversed()) {
            val req = turns[i].parts.lastOrNull {
                it is ChatPart.InputRequest && it.request.isPending
            } as? ChatPart.InputRequest
            if (req != null) return req.request
        }
        return null
    }

    /**
     * Merges cloud-backfilled turns with any live turns created after a delta-replay `reconnect` started.
     * - Drops turns that existed prior to `reconnect` (`preReconnectTurnIds`) so stale turns outside the
     *   cloud 80-turn sliding window are never appended out of order at the bottom of the transcript.
     * - If the first newly arrived live turn has blank `userText` (mid-turn delta arriving for an active
     *   turn whose cloud-history turn has a different `evId`), folds its parts onto the last cloud turn
     *   and adopts the live `turnId` so subsequent live deltas target it directly.
     */

    internal fun extractAttachmentLabels(arr: JsonArray?): List<String> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            obj["label"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["contentType"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }
    }

}
