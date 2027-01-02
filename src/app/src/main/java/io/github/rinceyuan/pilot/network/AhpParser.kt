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
            if (obj?.get("resource")?.primOrNull?.contentOrNull == "ahp-root://") {
                obj["state"] as? JsonObject
            } else null
        } ?: return emptyList()

        val agents = rootState["agents"] as? JsonArray ?: return emptyList()
        val copilotAgent = agents.firstNotNullOfOrNull { el ->
            val obj = el as? JsonObject
            if (obj?.get("provider")?.primOrNull?.contentOrNull == "copilot") obj else null
        } ?: (agents.firstOrNull() as? JsonObject) ?: return emptyList()

        val modelsArr = copilotAgent["models"] as? JsonArray ?: return emptyList()
        return modelsArr.mapNotNull { el ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val id = m["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
            val name = m["name"]?.primOrNull?.contentOrNull?.ifBlank { id } ?: id
            val vendor = (m["_meta"] as? JsonObject)?.get("copilot.modelVendor")?.primOrNull?.contentOrNull.orEmpty()
            val maxCtx = m["maxContextWindow"]?.primOrNull?.intOrNull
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
        }.distinctBy { it.id }
    }

    fun parseSessionMeta(sessionState: JsonObject): ParsedSessionMeta {
        val configValues = (sessionState["config"] as? JsonObject)?.get("values") as? JsonObject
        val mode = configValues?.get("mode")?.primOrNull?.contentOrNull.orEmpty()
        val approvalMode = configValues?.get("approvalMode")?.primOrNull?.contentOrNull.orEmpty()
        val effectiveApproval = configValues?.get("effectiveApprovalMode")?.primOrNull?.contentOrNull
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
            val add = changesObj["additions"]?.primOrNull?.intOrNull ?: 0
            val del = changesObj["deletions"]?.primOrNull?.intOrNull ?: 0
            val files = changesObj["files"]?.primOrNull?.intOrNull ?: 0
            if (add > 0 || del > 0 || files > 0) SessionChangesSummary(add, del, files) else null
        } else null

        val customizations = sessionState["customizations"] as? JsonArray
        val mcpServers = customizations?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            if (obj["type"]?.primOrNull?.contentOrNull != "mcpServer") return@mapNotNull null
            val id = obj["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.primOrNull?.contentOrNull?.ifBlank { id } ?: id
            val status = (obj["state"] as? JsonObject)?.get("kind")?.primOrNull?.contentOrNull ?: "unknown"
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
            effectiveAutoTier = configValues?.get("effectiveAutoTier")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() },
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
        val defaultNotice = "宿主机已停止同步该会话状态（输出过载或已中断），当前无法继续接收新轮次。重启宿主机可原地恢复本会话，也可新建会话。"
        if (el is JsonPrimitive) {
            val boolVal = el.booleanOrNull
            if (boolVal != null) return if (boolVal) defaultNotice else null
            val text = el.contentOrNull?.trim().orEmpty()
            return if (text.isBlank() || text.equals("false", ignoreCase = true)) null
            else if (text.equals("true", ignoreCase = true)) defaultNotice
            else "宿主机已停止同步该会话状态：$text"
        }
        val obj = el as? JsonObject ?: return null
        val explicitStopped = obj["stopped"]?.primOrNull?.booleanOrNull
            ?: obj["active"]?.primOrNull?.booleanOrNull
            ?: obj["isStopped"]?.primOrNull?.booleanOrNull
        if (explicitStopped == false) return null
        val detail = obj["message"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["reason"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["detail"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["error"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
        return if (!detail.isNullOrBlank()) {
            "宿主机已停止同步该会话状态：$detail（重启宿主机可原地恢复本会话，也可新建会话）"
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
        val detail = obj["message"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["error"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["reason"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
            ?: obj["code"]?.primOrNull?.contentOrNull?.trim()?.ifBlank { null }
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
        if (action["key"]?.primOrNull?.contentOrNull == key) {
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
        val boolActive = obj["inProgress"]?.primOrNull?.booleanOrNull
            ?: obj["isCompacting"]?.primOrNull?.booleanOrNull
            ?: obj["compacting"]?.primOrNull?.booleanOrNull
            ?: obj["active"]?.primOrNull?.booleanOrNull
        val stateStr = (obj["status"] ?: obj["state"] ?: obj["phase"] ?: obj["kind"])
            ?.primOrNull?.contentOrNull?.trim().orEmpty()
        val stateLower = stateStr.lowercase()
        val detail = (obj["detail"] ?: obj["message"] ?: obj["label"])
            ?.primOrNull?.contentOrNull?.trim().orEmpty()
        val preTokens = (obj["preCompactionTokens"] ?: obj["beforeTokens"])?.primOrNull?.longOrNull
        val postTokens = (obj["postCompactionTokens"] ?: obj["afterTokens"])?.primOrNull?.longOrNull
        val tokensRemoved = obj["tokensRemoved"]?.primOrNull?.longOrNull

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
                el["kind"]?.primOrNull?.contentOrNull,
                el["status"]?.primOrNull?.contentOrNull,
                el["state"]?.primOrNull?.contentOrNull,
                el["phase"]?.primOrNull?.contentOrNull,
                el["label"]?.primOrNull?.contentOrNull,
                el["detail"]?.primOrNull?.contentOrNull,
                el["message"]?.primOrNull?.contentOrNull
            ).joinToString(" ")
            else -> ""
        }.trim()

        if (rawStr.isEmpty()) return "" to null
        val lower = rawStr.lowercase()
        val label = when (el) {
            is JsonObject -> (el["label"] ?: el["detail"] ?: el["message"] ?: el["phase"] ?: el["kind"] ?: el["status"])
                ?.primOrNull?.contentOrNull?.trim().orEmpty()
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
        val id = obj["id"]?.primOrNull?.contentOrNull ?: return null
        val kind = obj["kind"]?.primOrNull?.contentOrNull?.ifBlank { defaultKind } ?: defaultKind
        val msgObj = obj["message"] as? JsonObject
        val text = msgObj?.get("text")?.primOrNull?.contentOrNull
            ?: msgObj?.get("content")?.primOrNull?.contentOrNull
            ?: obj["text"]?.primOrNull?.contentOrNull
            ?: ""
        if (text.isBlank()) return null
        return PendingChatMessage(id = id, kind = kind, text = text)
    }


    fun parseChatSnapshot(state: JsonObject): List<ChatTurn> {
        val result = mutableListOf<ChatTurn>()
        val indexById = HashMap<String, Int>()
        fun upsert(turn: ChatTurn) {
            val existingIdx = indexById[turn.id]
            if (existingIdx != null) {
                result[existingIdx] = turn
            } else {
                indexById[turn.id] = result.size
                result.add(turn)
            }
        }
        val turnsArr = state["turns"] as? JsonArray
        if (turnsArr != null) {
            for (t in turnsArr) {
                (t as? JsonObject)?.let { upsert(parseTurn(it, isActive = false)) }
            }
        }
        val activeObj = state["activeTurn"] as? JsonObject
        if (activeObj != null) {
            upsert(parseTurn(activeObj, isActive = true))
        }
        return result
    }

    fun parseTurn(obj: JsonObject, isActive: Boolean): ChatTurn {
        val id = obj["id"]?.primOrNull?.contentOrNull
            ?: obj["turnId"]?.primOrNull?.contentOrNull
            ?: "turn-${System.nanoTime()}"
        val startedAt = obj["startedAt"]?.primOrNull?.contentOrNull
        val duration = obj["duration"]?.primOrNull?.longOrNull
        val state = obj["state"]?.primOrNull?.contentOrNull

        val msgObj = obj["message"] as? JsonObject
            ?: obj["userMessage"] as? JsonObject
        val userText = msgObj?.get("text")?.primOrNull?.contentOrNull
            ?: msgObj?.get("content")?.primOrNull?.contentOrNull
            ?: ""
        val modelObj = msgObj?.get("model") as? JsonObject
        val modelId = modelObj?.get("id")?.primOrNull?.contentOrNull
        val modelCfg = modelObj?.get("config") as? JsonObject
        val modelReasoningEffort = modelCfg?.get("reasoningEffort")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
        val modelContextTier = modelCfg?.get("contextTier")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
        val modelProviderId = modelCfg?.get("providerId")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
        val msgMeta = msgObj?.get("_meta") as? JsonObject
        val isInternal = msgMeta?.get("copilot.visibility")?.primOrNull?.contentOrNull
            .equals("internal", ignoreCase = true)
        val attachmentLabels = extractAttachmentLabels(msgObj?.get("attachments") as? JsonArray)

        val partsArr = (obj["responseParts"] as? JsonArray) ?: (obj["parts"] as? JsonArray)
        val parts = ArrayList<ChatPart>()
        partsArr?.forEach { el ->
            val partObj = el as? JsonObject ?: return@forEach
            parsePart(partObj, idlessPartId(id, partObj, parts.size))?.let(parts::add)
        }
        val lastRawPart = partsArr?.lastOrNull() as? JsonObject
        val isResumable = state == "error" &&
            lastRawPart?.get("kind")?.primOrNull?.contentOrNull == "error" &&
            lastRawPart["resumable"]?.primOrNull?.booleanOrNull == true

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

    /**
     * Id of a response part the protocol gives none (error, systemNotification, contentRef): its kind and position
     * in the turn, the same whether the part came from the snapshot or a live action (chat/error appends
     * `<turn>-err-<index>`). A random id differed between the two, so merging the cloud history into the live turn
     * (by part id) listed such a part twice, and every re-parse replaced it.
     */
    internal fun idlessPartId(turnId: String, part: JsonObject, index: Int): String? {
        val kind = part["kind"]?.primOrNull?.contentOrNull ?: return null
        return if (kind == "error") "$turnId-err-$index" else "$turnId-$kind-$index"
    }

    fun parsePart(obj: JsonObject, fallbackId: String? = null): ChatPart? {
        val kind = obj["kind"]?.primOrNull?.contentOrNull ?: return null
        val id = obj["id"]?.primOrNull?.contentOrNull ?: fallbackId ?: "$kind-${System.nanoTime()}"
        return when (kind) {
            "markdown", "text" -> ChatPart.Markdown(
                id = id,
                content = obj["content"]?.primOrNull?.contentOrNull
                    ?: obj["text"]?.primOrNull?.contentOrNull
                    ?: ""
            )
            "reasoning", "thinking" -> ChatPart.Reasoning(
                id = id,
                content = obj["content"]?.primOrNull?.contentOrNull
                    ?: obj["text"]?.primOrNull?.contentOrNull
                    ?: ""
            )
            "toolCall" -> {
                val tc = obj["toolCall"] as? JsonObject ?: obj
                val callId = tc["toolCallId"]?.primOrNull?.contentOrNull ?: id
                val toolName = tc["toolName"]?.primOrNull?.contentOrNull ?: "tool"
                // The invocation message replaces the provisional display name, as live actions do (toolCallReady /
                // toolCallDelta carry it): preferring displayName renamed every tool card on re-subscribe.
                val displayName = tc["invocationMessage"].textOrMarkdown()?.takeIf { it.isNotBlank() }
                    ?: tc["displayName"].textOrMarkdown()
                    ?: toolName
                val intention = tc["intention"]?.primOrNull?.contentOrNull.orEmpty()
                val isTaskComplete = toolName == "task_complete" ||
                    displayName.equals("Task complete", ignoreCase = true) ||
                    displayName.equals("Marking task complete", ignoreCase = true)
                val inputLimit = if (isTaskComplete) 16000 else 2000
                val outputLimit = if (isTaskComplete) 16000 else 3000
                // A streaming tool call has only the parameters received so far (chat/toolCallDelta).
                val input = ((tc["toolInput"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                    ?: tc["partialInput"]?.primOrNull?.contentOrNull)?.take(inputLimit).orEmpty()
                val statusStr = tc["status"]?.primOrNull?.contentOrNull.orEmpty()
                val success = tc["success"]?.primOrNull?.booleanOrNull
                val confirmationTitle = tc["confirmationTitle"].textOrMarkdown().orEmpty()
                val confirmationOptions = parseToolConfirmationOptions(
                    (tc["options"] as? JsonArray) ?: (tc["confirmationOptions"] as? JsonArray)
                )
                val authObj = tc["auth"] as? JsonObject
                val authDesc = authObj?.get("description")?.primOrNull?.contentOrNull
                    ?: authObj?.get("reason")?.primOrNull?.contentOrNull
                    ?: ""
                val status = parseToolCallStatus(statusStr, success)
                val rich = extractRichToolOutput(tc["content"], maxChars = outputLimit)
                // A failed result's `error` (ToolCallResult fields are spread onto the state), as chat/toolCallComplete
                // shows it live.
                val resultError = tc["error"]?.let { (it as? JsonObject)?.get("message") ?: it }.textOrMarkdown()
                ChatPart.ToolCall(
                    id = callId,
                    toolName = toolName,
                    displayName = displayName,
                    intention = intention,
                    input = input,
                    output = rich.text.ifBlank { resultError.orEmpty() },
                    outputResourceUri = rich.resourceUri,
                    outputSizeHint = rich.sizeHint,
                    inlineDiff = rich.inlineDiff,
                    subagentSummary = rich.subagentSummary,
                    status = status,
                    confirmationTitle = confirmationTitle,
                    confirmationOptions = confirmationOptions,
                    authDescription = authDesc,
                    resultFailed = status == ToolCallStatus.PENDING_RESULT_CONFIRMATION && success == false
                )
            }
            "inputRequest" -> {
                val reqObj = (obj["request"] as? JsonObject) ?: obj
                val response = obj["response"]?.primOrNull?.contentOrNull
                    ?: reqObj["response"]?.primOrNull?.contentOrNull
                val parsed = parseInputRequest(reqObj, response = response) ?: return null
                ChatPart.InputRequest(id = parsed.id, request = parsed)
            }
            "taskComplete", "task_complete" -> {
                val content = obj["summary"]?.primOrNull?.contentOrNull
                    ?: obj["content"]?.primOrNull?.contentOrNull
                    ?: obj["text"]?.primOrNull?.contentOrNull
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
                val errMsg = errObj?.get("message")?.primOrNull?.contentOrNull
                    ?: obj["message"]?.primOrNull?.contentOrNull
                    ?: obj["content"]?.primOrNull?.contentOrNull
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

    /**
     * The turn's last tool call is a task_complete that did not fail (text or reasoning may follow it): its work is
     * done, whatever the host still reports.
     */
    fun endsWithCompletedTaskComplete(turn: ChatTurn): Boolean {
        val last = turn.parts.lastOrNull { it is ChatPart.ToolCall } as? ChatPart.ToolCall ?: return false
        return isTaskCompleteTool(last) && last.status != ToolCallStatus.FAILED && last.status != ToolCallStatus.CANCELLED
    }

    /** Milliseconds since [turn] started, or null when its start time is unknown. */
    fun turnAgeMs(turn: ChatTurn, nowMs: Long = System.currentTimeMillis()): Long? =
        parseIsoInstantOrNull(turn.startedAt)?.let { nowMs - it.toEpochMilli() }

    /**
     * A turn with no content at all long after it started: the CLI never ran it (seen on a Mac host: a turn the
     * host started from a steering message just as the user pressed stop stayed "running" with nothing in it).
     */
    fun isEmptyLongAfterStart(turn: ChatTurn, nowMs: Long = System.currentTimeMillis()): Boolean =
        turn.parts.isEmpty() && (turnAgeMs(turn, nowMs) ?: return false) >= EMPTY_TURN_ABANDONED_MS

    const val EMPTY_TURN_ABANDONED_MS = 2 * 60_000L

    /**
     * The turn's reply is written out: its last part is non-blank text and no tool call still runs or waits on the
     * user. An active turn in this shape is not generating; with attached background work running, the CLI keeps
     * it open until that work ends (device log: a robocopy started with an attached async shell held the turn for
     * hours).
     */
    fun isReplyFinished(turn: ChatTurn): Boolean {
        val last = turn.parts.lastOrNull() as? io.github.rinceyuan.pilot.data.ChatPart.Markdown ?: return false
        if (last.content.isBlank()) return false
        return turn.parts.none { p ->
            p is io.github.rinceyuan.pilot.data.ChatPart.ToolCall && p.status in UNSETTLED_TOOL_STATUSES
        }
    }

    private val UNSETTLED_TOOL_STATUSES = setOf(
        io.github.rinceyuan.pilot.data.ToolCallStatus.RUNNING,
        io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION,
        io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_RESULT_CONFIRMATION,
        io.github.rinceyuan.pilot.data.ToolCallStatus.AUTH_REQUIRED
    )

    /** Builds a clear continuation title on the same host (avoiding repeated "(续)" suffixes). */
    fun buildHandoffSessionTitle(sourceTitle: String): String {
        val base = sourceTitle.trim()
        if (base.isEmpty() || base == "新远程会话") return "会话接力"
        return if (base.endsWith("(续)") || base.endsWith("（续）")) base else "$base (续)"
    }

    /**
     * Picks a safe cloud model for a phone-created handoff session. Phone-created (`createSession`) SDK sessions do
     * not load local `providers.json` BYOK models (`provider/model`), so carrying over e.g. `M365/claude-opus-5.5`
     * caused the initial handoff turn to fail with `send_runtime_open_failed` / `Model is not available`.
     */
    fun resolveHandoffModelSelection(
        selectedModelId: String?,
        selectedReasoningEffort: String?,
        selectedContextTier: String?,
        availableModels: List<io.github.rinceyuan.pilot.data.ModelOption>
    ): Triple<String?, String?, String?> {
        val rawId = selectedModelId?.trim()?.takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }
            ?: return Triple(null, null, null)
        val cloudModels = availableModels.filter { '/' !in it.id }
        val resolvedOption = if ('/' in rawId) {
            AhpExtrasParser.cloudFallbackModel(rawId, availableModels)
        } else {
            cloudModels.firstOrNull { it.id.equals(rawId, ignoreCase = true) }
                ?: if (availableModels.isEmpty()) null else AhpExtrasParser.cloudFallbackModel(rawId, availableModels)
        }
        val finalId = when {
            resolvedOption != null -> resolvedOption.id.takeUnless { it.equals("auto", ignoreCase = true) }
            '/' in rawId -> null // BYOK model with no known cloud catalog: fall back to host default / auto.
            availableModels.isEmpty() -> rawId
            else -> null
        } ?: return Triple(null, null, null)
        val effort = selectedReasoningEffort?.trim()?.takeIf { e ->
            e.isNotEmpty() && (resolvedOption == null || resolvedOption.reasoningEfforts.isEmpty() || e in resolvedOption.reasoningEfforts)
        }
        val tier = selectedContextTier?.trim()?.takeIf { t ->
            t.isNotEmpty() && (resolvedOption == null || resolvedOption.contextTiers.isEmpty() || t in resolvedOption.contextTiers)
        }
        return Triple(finalId, effort, tier)
    }

    /**
     * Builds a self-contained handoff prompt for a fresh session created on the **same host** when the previous
     * session's AHP projector is wedged on a zombie turn. Works identically on Windows, macOS, and Linux hosts.
     */
    fun buildSessionHandoffPrompt(
        sourceSessionId: String,
        sourceTitle: String,
        workingDirectory: String,
        recentTurns: List<ChatTurn>,
        pendingUserMessage: String = ""
    ): String {
        val cleanId = sourceSessionId.removePrefix("ahp-session:/").trim()
        val cleanTitle = sourceTitle.trim().ifBlank { cleanId.ifBlank { "原会话" } }
        val cleanDir = workingDirectory.trim()
        val recapTurns = recentTurns
            .filter { t -> t.userText.isNotBlank() || t.parts.isNotEmpty() }
            .takeLast(3)
        val recapLines = recapTurns.mapNotNull { turn ->
            val userSummary = turn.userText
                .replace(Regex("""<[^>]+>.*?</[^>]+>""", RegexOption.DOT_MATCHES_ALL), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(180)
            val assistantSummary = turn.parts.asReversed().firstNotNullOfOrNull { part ->
                when (part) {
                    is ChatPart.ToolCall -> if (isTaskCompleteTool(part)) {
                        extractTaskCompleteSummary(part).ifBlank { part.output }.trim()
                    } else null
                    is ChatPart.Markdown -> part.content.trim().takeIf { it.isNotBlank() }
                    else -> null
                }
            }?.replace(Regex("""\s+"""), " ")?.take(260).orEmpty()
            if (userSummary.isBlank() && assistantSummary.isBlank()) null
            else buildString {
                if (userSummary.isNotBlank()) append("- 用户：").append(userSummary)
                if (assistantSummary.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append("  助手结果：").append(assistantSummary)
                }
            }
        }
        val cleanPending = pendingUserMessage.trim()
        return buildString {
            append("原会话「").append(cleanTitle).append("」")
            if (cleanId.isNotBlank()) append("（session_id: `").append(cleanId).append("`）")
            append("因宿主机 AHP 投影层卡在已结束的轮次上，已在本宿主机新建此接力会话。")
            if (cleanDir.isNotBlank()) {
                append("\n工作目录：`").append(cleanDir).append("`")
            }
            if (cleanId.isNotBlank()) {
                append("\n\n请先通过 `session_store_sql` 直接按 `session_id = '").append(cleanId)
                    .append("'` 查询原会话最近几轮对话（注意：原会话可能早于 7 天前创建，勿按 created_at 过滤成近 7 天），或读取本机 `~/.copilot/session-state/")
                    .append(cleanId).append("/events.jsonl` 末尾记录，恢复原会话上下文。")
            }
            if (recapLines.isNotEmpty()) {
                append("\n\n原会话最近几轮摘要：\n")
                append(recapLines.joinToString("\n"))
            }
            if (cleanPending.isNotBlank()) {
                append("\n\n恢复上下文后，请直接继续处理我刚才要发的消息：\n")
                append(cleanPending)
            } else {
                append("\n\n恢复上下文后，请简短确认当前进度并等待我下一步指示。")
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
                lenientJson.parseToJsonElement(rawIn).jsonObject["summary"]?.primOrNull?.contentOrNull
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
            val kind = item["type"]?.primOrNull?.contentOrNull
                ?: item["kind"]?.primOrNull?.contentOrNull
                ?: ""
            when (kind) {
                "resource" -> {
                    val uri = item["uri"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (uri != null && resUri == null) {
                        resUri = uri
                        sizeHint = item["sizeHint"]?.primOrNull?.longOrNull
                    }
                    item["text"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }?.let(textParts::add)
                }
                "fileEdit" -> {
                    val beforeObj = item["before"] as? JsonObject
                    val afterObj = item["after"] as? JsonObject
                    val path = (afterObj?.get("uri")?.primOrNull?.contentOrNull
                        ?: beforeObj?.get("uri")?.primOrNull?.contentOrNull
                        ?: "").removePrefix("file:///").removePrefix("file://")
                    val diffObj = item["diff"] as? JsonObject
                    val rawDiff = item["diff"]?.let { d ->
                        when (d) {
                            is JsonPrimitive -> d.contentOrNull
                            is JsonObject -> d["text"]?.primOrNull?.contentOrNull
                            else -> null
                        }
                    }
                    if (!rawDiff.isNullOrBlank()) {
                        diffs.add(rawDiff.take(4000))
                    } else {
                        val added = diffObj?.get("added")?.primOrNull?.intOrNull ?: 0
                        val removed = diffObj?.get("removed")?.primOrNull?.intOrNull ?: 0
                        val summary = buildString {
                            if (path.isNotBlank()) append(path.substringAfterLast('/').substringAfterLast('\\'))
                            if (added > 0 || removed > 0) append(" (+$added -$removed)")
                        }.trim()
                        if (summary.isNotBlank()) textParts.add("文件修改：$summary")
                    }
                }
                "subagent" -> {
                    val agentName = item["agentName"]?.primOrNull?.contentOrNull.orEmpty()
                    val title = item["title"]?.primOrNull?.contentOrNull.orEmpty()
                    val desc = item["description"]?.primOrNull?.contentOrNull.orEmpty()
                    val label = listOf(agentName.ifBlank { "Subagent" }, title, desc)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    if (label.isNotBlank()) subagents.add(label)
                }
                "terminal" -> {
                    val cmd = item["commandLine"]?.primOrNull?.contentOrNull.orEmpty()
                    val out = item["output"]?.primOrNull?.contentOrNull
                        ?: item["text"]?.primOrNull?.contentOrNull
                        ?: ""
                    val exitCode = item["exitCode"]?.primOrNull?.intOrNull
                    val block = buildString {
                        if (cmd.isNotBlank()) appendLine("$ $cmd")
                        if (out.isNotBlank()) appendLine(out)
                        if (exitCode != null && exitCode != 0) append("exitCode=$exitCode")
                    }.trim()
                    if (block.isNotBlank()) textParts.add(block)
                }
                else -> {
                    val t = item["text"]?.primOrNull?.contentOrNull
                        ?: item["content"]?.primOrNull?.contentOrNull
                    if (!t.isNullOrBlank()) textParts.add(t)
                    val uri = item["uri"]?.primOrNull?.contentOrNull?.takeIf { it.startsWith("ahp-") }
                    if (uri != null && resUri == null) {
                        resUri = uri
                        sizeHint = item["sizeHint"]?.primOrNull?.longOrNull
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

    fun parseHostListSessions(
        result: JsonObject,
        env: EnvironmentInfo,
        includeArchived: Boolean = false
    ): List<SessionSummary> {
        val items = result["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val resource = obj["resource"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val id = resource.removePrefix("ahp-session:/").trim().ifBlank { return@mapNotNull null }
            val metaObj = obj["_meta"] as? JsonObject
            val title = listOf(
                obj["title"]?.primOrNull?.contentOrNull,
                obj["name"]?.primOrNull?.contentOrNull,
                obj["summary"]?.primOrNull?.contentOrNull,
                metaObj?.get("title")?.primOrNull?.contentOrNull,
                metaObj?.get("name")?.primOrNull?.contentOrNull,
                metaObj?.get("summary")?.primOrNull?.contentOrNull
            )
                .mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .firstOrNull { !io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle(it) }
                .orEmpty()
            // AHP SessionStatus bit set (CLI 1.0.129): Idle = 1, Error = 2, InProgress = 8,
            // InputNeeded = 8|16, IsRead = 32, IsArchived = 64. An errored session stays usable, so it maps to idle.
            val statusInt = obj["status"]?.primOrNull?.intOrNull
            // Archived on the host (e.g. from the PC): not part of the live list unless the caller asks for it.
            val archived = statusInt != null && (statusInt and 64) != 0
            if (archived && !includeArchived) return@mapNotNull null
            // The session-level bit flips back to idle while a chat still runs (a turn waiting on an attached
            // background shell: session 33, chat 8), so a running chat also counts.
            val chatRunning = (obj["chats"] as? JsonArray)?.any { c ->
                ((c as? JsonObject)?.get("status")?.primOrNull?.intOrNull ?: 0) and 8 != 0
            } == true
            val stateStr = when {
                archived -> "archived"
                (statusInt != null && (statusInt and 8) != 0) || chatRunning -> "in_progress"
                else -> "idle"
            }
            // Some host sessions report a modifiedAt months ahead (PC host: 2027-03-01 for sessions last used in
            // December). Kept, it sorted them as just-updated and made pinned prewarm treat them as always newer.
            val modifiedAt = obj["modifiedAt"]?.primOrNull?.contentOrNull?.takeUnless { raw ->
                val at = parseIsoInstantOrNull(raw)
                at != null && at.isAfter(java.time.Instant.now().plus(java.time.Duration.ofMinutes(10)))
            }
            val createdAt = obj["createdAt"]?.primOrNull?.contentOrNull
            val rawWorkingDir = listOf(
                // CLI 1.0.129 publishes `workingDirectories: [file URI, ...]`; the first one is the primary directory
                ((obj["workingDirectories"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull,
                obj["workingDirectory"]?.primOrNull?.contentOrNull,
                obj["cwd"]?.primOrNull?.contentOrNull,
                obj["directory"]?.primOrNull?.contentOrNull,
                metaObj?.get("workingDirectory")?.primOrNull?.contentOrNull,
                metaObj?.get("cwd")?.primOrNull?.contentOrNull,
                ((metaObj?.get("copilot.context") as? JsonObject)?.get("cwd")?.primOrNull?.contentOrNull)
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
                // URLDecoder turns '+' into space (form encoding); preserve literal '+' in directory paths.
                java.net.URLDecoder.decode(withoutScheme.replace("+", "%2B"), "UTF-8")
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
            val id = o["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
            val label = o["label"]?.primOrNull?.contentOrNull?.ifBlank { id } ?: id
            val kind = o["kind"]?.primOrNull?.contentOrNull.orEmpty()
            val group = o["group"]?.primOrNull?.longOrNull
            ToolConfirmationOption(id = id, label = label, kind = kind, group = group)
        }
    }

    fun parseInputRequest(obj: JsonObject, response: String? = null): ChatInputRequest? {
        val id = obj["id"]?.primOrNull?.contentOrNull ?: return null
        val message = obj["message"]?.primOrNull?.contentOrNull.orEmpty()
        val url = obj["url"]?.primOrNull?.contentOrNull
        val questionsArr = obj["questions"] as? JsonArray
        val questions = questionsArr?.mapNotNull { el ->
            val q = el as? JsonObject ?: return@mapNotNull null
            val qId = q["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
            val spec = (q["input"] as? JsonObject) ?: q
            val kind = spec["kind"]?.primOrNull?.contentOrNull
                ?: q["kind"]?.primOrNull?.contentOrNull
                ?: "text"
            val title = q["title"]?.primOrNull?.contentOrNull.orEmpty()
            val qMsg = q["message"]?.primOrNull?.contentOrNull
                ?: q["description"]?.primOrNull?.contentOrNull
                ?: ""
            val required = q["required"]?.primOrNull?.booleanOrNull ?: false
            val allowFreeform = spec["allowFreeformInput"]?.primOrNull?.booleanOrNull
                ?: q["allowFreeformInput"]?.primOrNull?.booleanOrNull
                ?: false
            val optionsArr = (spec["options"] as? JsonArray) ?: (q["options"] as? JsonArray)
            val options = optionsArr?.mapNotNull { oEl ->
                val o = oEl as? JsonObject ?: return@mapNotNull null
                val oId = o["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
                val label = o["label"]?.primOrNull?.contentOrNull?.ifBlank { oId } ?: oId
                val desc = o["description"]?.primOrNull?.contentOrNull.orEmpty()
                val recommended = o["recommended"]?.primOrNull?.booleanOrNull ?: false
                ChatInputOption(id = oId, label = label, description = desc, recommended = recommended)
            }.orEmpty()
            val defaultEl = spec["defaultValue"] ?: spec["default"] ?: q["defaultValue"] ?: q["default"]
            val defaultBool = (defaultEl as? JsonPrimitive)?.booleanOrNull
            val defaultText = if (kind == "text" || kind == "single-select") (defaultEl as? JsonPrimitive)?.contentOrNull else null
            val defaultNumber = if (kind == "number" || kind == "integer") (defaultEl as? JsonPrimitive)?.contentOrNull else null
            val min = spec["min"]?.primOrNull?.longOrNull ?: q["min"]?.primOrNull?.longOrNull
            val max = spec["max"]?.primOrNull?.longOrNull ?: q["max"]?.primOrNull?.longOrNull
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
        // While the request is open, `answers` holds the drafts clients synced (chat/inputAnswerChanged).
        val drafts = if (response.isNullOrBlank()) {
            (obj["answers"] as? JsonObject)?.entries
                ?.mapNotNull { (qId, v) -> formatSingleInputAnswer(v)?.let { qId to it } }
                ?.toMap().orEmpty()
        } else emptyMap()
        val allowsPlanRejectionFeedback = ((obj["_meta"] as? JsonObject)
            ?.get("copilot.planRejectionFeedback") as? JsonObject)
            ?.get("available")?.primOrNull?.booleanOrNull == true
        return ChatInputRequest(
            id = id,
            message = message,
            url = url,
            questions = questions,
            response = response,
            submittedSummary = answersSummary,
            allowsPlanRejectionFeedback = allowsPlanRejectionFeedback,
            draftAnswers = drafts
        )
    }

    internal fun formatInputAnswersSummary(answersObj: JsonObject?): String? {
        if (answersObj == null || answersObj.isEmpty()) return null
        val parts = answersObj.entries.mapNotNull { (_, v) ->
            val ansObj = v as? JsonObject ?: return@mapNotNull null
            val valObj = ansObj["value"] as? JsonObject ?: return@mapNotNull null
            formatInputAnswerValue(valObj)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun formatInputAnswerValue(valObj: JsonObject): String? {
        val kind = valObj["kind"]?.primOrNull?.contentOrNull
        return when (kind) {
                "text" -> valObj["value"]?.primOrNull?.contentOrNull
                "boolean" -> if (valObj["value"]?.primOrNull?.booleanOrNull == true) "是" else "否"
                "number" -> valObj["value"]?.primOrNull?.contentOrNull
                "selected" -> {
                    val sel = valObj["value"]?.primOrNull?.contentOrNull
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
                else -> valObj["value"]?.primOrNull?.contentOrNull
            }?.takeIf { it.isNotBlank() }
    }

    fun parseGetPlanResult(result: JsonObject): SessionPlanState {
        val planObj = result["plan"] as? JsonObject
        val exists = planObj?.get("exists")?.primOrNull?.booleanOrNull
            ?: result["exists"]?.primOrNull?.booleanOrNull
            ?: false
        val content = planObj?.get("content")?.primOrNull?.contentOrNull
            ?: result["content"]?.primOrNull?.contentOrNull
            ?: ""

        val depsByTodo = mutableMapOf<String, MutableList<String>>()
        (result["dependencies"] as? JsonArray)?.forEach { el ->
            val dep = el as? JsonObject ?: return@forEach
            val todoId = dep["todoId"]?.primOrNull?.contentOrNull ?: return@forEach
            val dependsOn = dep["dependsOn"]?.primOrNull?.contentOrNull ?: return@forEach
            depsByTodo.getOrPut(todoId) { mutableListOf() }.add(dependsOn)
        }

        val todos = (result["todos"] as? JsonArray)?.mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val id = t["id"]?.primOrNull?.contentOrNull ?: return@mapNotNull null
            val title = t["title"]?.primOrNull?.contentOrNull?.ifBlank { id } ?: id
            val status = t["status"]?.primOrNull?.contentOrNull?.ifBlank { "pending" } ?: "pending"
            val desc = t["description"]?.primOrNull?.contentOrNull.orEmpty()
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
        // AHP ChatInputAnswer: {state, value: {kind, value, freeformValues}} (what this app sends too); skipped has no value.
        (obj["value"] as? JsonObject)?.let { return formatInputAnswerValue(it) }
        val kind = obj["kind"]?.primOrNull?.contentOrNull
        return when (kind) {
            "text" -> obj["value"]?.primOrNull?.contentOrNull
            "boolean" -> obj["value"]?.primOrNull?.booleanOrNull?.let { if (it) "是" else "否" }
            "number", "integer" -> obj["value"]?.primOrNull?.contentOrNull
            "selected" -> obj["freeform"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["optionId"]?.primOrNull?.contentOrNull
            "selected-many" -> {
                val ids = (obj["optionIds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                val free = (obj["freeform"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                (ids + free).joinToString(", ").takeIf { it.isNotBlank() }
            }
            else -> obj["value"]?.primOrNull?.contentOrNull
                ?: obj["freeform"]?.primOrNull?.contentOrNull
                ?: obj["optionId"]?.primOrNull?.contentOrNull
        }
    }


    fun findPendingInputRequest(turns: List<ChatTurn>): ChatInputRequest? {
        for (i in turns.indices.reversed()) {
            // A question holds its turn open; one left unanswered in a finished turn (e.g. from the cloud history,
            // which does not carry the answer) waits for nothing. Device: "Copilot 正在等你回答" alerts right after
            // a history backfill, and again on sending a new message, while the session asked nothing.
            if (!turns[i].isActive) continue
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
            obj["label"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["contentType"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
        }
    }

}
