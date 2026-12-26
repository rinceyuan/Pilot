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

fun AhpParser.reducePendingMessages(
    current: List<PendingChatMessage>,
    action: JsonObject
): List<PendingChatMessage> {
    return when (action["type"]?.primOrNull?.contentOrNull) {
        "chat/pendingMessageSet" -> {
            val pm = parseSinglePendingMessage(action) ?: return current
            if (pm.kind == "steering") {
                // AHP has a single steeringMessage slot; keep it pinned before queued messages.
                val withoutSteering = current.filterNot { it.kind == "steering" || it.id == pm.id }
                listOf(pm) + withoutSteering
            } else {
                val idx = current.indexOfFirst { it.id == pm.id }
                if (idx >= 0) {
                    current.toMutableList().also { it[idx] = pm }
                } else {
                    current + pm
                }
            }
        }
        "chat/pendingMessageRemoved" -> {
            val id = action["id"]?.primOrNull?.contentOrNull ?: return current
            current.filterNot { it.id == id }
        }
        "chat/queuedMessagesReordered" -> {
            val order = (action["order"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: return current
            val steering = current.filter { it.kind == "steering" }
            val queued = current.filter { it.kind != "steering" }
            val byId = queued.associateBy { it.id }
            val reordered = order.mapNotNull { byId[it] }
            val remaining = queued.filterNot { it.id in order }
            steering + reordered + remaining
        }
        "chat/turnStarted" -> {
            val turnId = action["turnId"]?.primOrNull?.contentOrNull
            val queuedId = action["queuedMessageId"]?.primOrNull?.contentOrNull
            val steeringId = action["steeringMessageId"]?.primOrNull?.contentOrNull
            if (turnId == null && queuedId == null && steeringId == null) return current
            current.filterNot { it.id == turnId || it.id == queuedId || it.id == steeringId }
        }
        else -> current
    }
}

fun AhpParser.rollbackRejectedPendingMessage(
    current: List<PendingChatMessage>,
    action: JsonObject
): List<PendingChatMessage> {
    if (action["type"]?.primOrNull?.contentOrNull != "chat/pendingMessageSet") return current
    val id = action["id"]?.primOrNull?.contentOrNull ?: return current
    return current.filterNot { it.id == id }
}


fun AhpParser.reduceActionsBatch(turns: List<ChatTurn>, actions: List<JsonObject>): List<ChatTurn> {
    if (actions.isEmpty()) return turns
    if (actions.size == 1) return reduceActionSafely(turns, actions[0])

    val coalesced = ArrayList<JsonObject>(actions.size)
    var i = 0
    while (i < actions.size) {
        val cur = actions[i]
        val curType = cur["type"]?.primOrNull?.contentOrNull
        if (curType == "chat/delta") {
            val turnId = cur["turnId"]?.primOrNull?.contentOrNull
            val partId = cur["partId"]?.primOrNull?.contentOrNull
            val firstChunk = cur["content"]?.primOrNull?.contentOrNull
                ?: cur["delta"]?.primOrNull?.contentOrNull
                ?: cur["text"]?.primOrNull?.contentOrNull
            if (firstChunk != null) {
                val sb = StringBuilder(firstChunk)
                var j = i + 1
                while (j < actions.size) {
                    val next = actions[j]
                    if (next["type"]?.primOrNull?.contentOrNull != "chat/delta") break
                    if (next["turnId"]?.primOrNull?.contentOrNull != turnId) break
                    if (next["partId"]?.primOrNull?.contentOrNull != partId) break
                    val nextChunk = next["content"]?.primOrNull?.contentOrNull
                        ?: next["delta"]?.primOrNull?.contentOrNull
                        ?: next["text"]?.primOrNull?.contentOrNull
                        ?: break
                    sb.append(nextChunk)
                    j++
                }
                if (j > i + 1) {
                    coalesced.add(
                        buildJsonObject {
                            put("type", "chat/delta")
                            if (turnId != null) put("turnId", turnId)
                            if (partId != null) put("partId", partId)
                            put("content", sb.toString())
                        }
                    )
                    i = j
                    continue
                }
            }
        }
        coalesced.add(cur)
        i++
    }

    var current = turns
    for (act in coalesced) {
        // One malformed action must not discard the rest of the batch (their serverSeq is already recorded).
        current = reduceActionSafely(current, act)
    }
    return current
}

private fun AhpParser.reduceActionSafely(turns: List<ChatTurn>, action: JsonObject): List<ChatTurn> =
    runCatching { reduceAction(turns, action) }.getOrElse { err ->
        android.util.Log.w("AhpReducer", "skipping ${action["type"]} that failed to apply: ${err.message}")
        turns
    }

/** Like `jsonPrimitive`, but null instead of throwing when a host field has an unexpected (object/array) shape. */
internal val JsonElement.primOrNull: JsonPrimitive? get() = this as? JsonPrimitive

/** Protocol `StringOrMarkdown` (`string | {markdown}`); never throws on an unexpected object shape. */
internal fun JsonElement?.textOrMarkdown(): String? = when (this) {
    null, is JsonNull -> null
    is JsonPrimitive -> contentOrNull
    is JsonObject -> (this["markdown"] as? JsonPrimitive)?.contentOrNull
        ?: (this["value"] as? JsonPrimitive)?.contentOrNull
    else -> null
}

/**
 * Pure state reducer applying live AHP `action` notifications onto the turn list.
 */
fun AhpParser.reduceAction(turns: List<ChatTurn>, action: JsonObject): List<ChatTurn> {
    val type = action["type"]?.primOrNull?.contentOrNull ?: return turns
    val turnId = action["turnId"]?.primOrNull?.contentOrNull

    return when (type) {
        "chat/turnStarted" -> {
            val id = turnId ?: return turns
            val startedAt = action["startedAt"]?.primOrNull?.contentOrNull
            val msgObj = action["message"] as? JsonObject
            val text = msgObj?.get("text")?.primOrNull?.contentOrNull.orEmpty()
            val modelObj = msgObj?.get("model") as? JsonObject
            val modelId = modelObj?.get("id")?.primOrNull?.contentOrNull
            val modelCfg = modelObj?.get("config") as? JsonObject
            val modelReasoningEffort = modelCfg?.get("reasoningEffort")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val modelContextTier = modelCfg?.get("contextTier")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val modelProviderId = modelCfg?.get("providerId")?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val isInternal = (msgObj?.get("_meta") as? JsonObject)
                ?.get("copilot.visibility")?.primOrNull?.contentOrNull
                .equals("internal", ignoreCase = true)
            val attachmentLabels = extractAttachmentLabels(msgObj?.get("attachments") as? JsonArray)
            // A chat has at most one running turn: one still marked active here missed its end action.
            val turns = turns.map { if (it.isActive && it.id != id) it.copy(isActive = false) else it }
            val existingIdx = turns.indexOfFirst { it.id == id }
            if (existingIdx >= 0) {
                turns.toMutableList().apply {
                    this[existingIdx] = this[existingIdx].copy(
                        isActive = true,
                        state = null,
                        userText = text.ifBlank { this[existingIdx].userText },
                        modelId = modelId ?: this[existingIdx].modelId,
                        modelReasoningEffort = modelReasoningEffort ?: this[existingIdx].modelReasoningEffort,
                        modelContextTier = modelContextTier ?: this[existingIdx].modelContextTier,
                        modelProviderId = modelProviderId ?: this[existingIdx].modelProviderId,
                        isInternal = isInternal || this[existingIdx].isInternal,
                        attachmentLabels = attachmentLabels.ifEmpty { this[existingIdx].attachmentLabels }
                    )
                }
            } else {
                turns + ChatTurn(
                    id = id,
                    startedAt = startedAt,
                    userText = text,
                    modelId = modelId,
                    modelReasoningEffort = modelReasoningEffort,
                    modelContextTier = modelContextTier,
                    modelProviderId = modelProviderId,
                    isActive = true,
                    isInternal = isInternal,
                    attachmentLabels = attachmentLabels
                )
            }
        }

        "chat/responsePart" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val partObj = action["part"] as? JsonObject ?: return turns
            val parsed = parsePart(partObj) ?: return turns
            updateTurn(turns, id) { turn ->
                val existingPartIdx = turn.parts.indexOfFirst { it.id == parsed.id }
                val newParts = if (existingPartIdx >= 0) {
                    turn.parts.toMutableList().also { it[existingPartIdx] = parsed }
                } else {
                    turn.parts + parsed
                }
                turn.copy(parts = newParts, isActive = turn.runsOnUpdate())
            }
        }

        "chat/delta" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val partId = action["partId"]?.primOrNull?.contentOrNull
            val chunk = action["content"]?.primOrNull?.contentOrNull
                ?: action["delta"]?.primOrNull?.contentOrNull
                ?: action["text"]?.primOrNull?.contentOrNull
                ?: return turns

            updateTurn(turns, id) { turn ->
                val parts = turn.parts.toMutableList()
                val idx = if (partId != null) {
                    parts.indexOfFirst { it.id == partId }
                } else {
                    parts.indexOfLast { it is ChatPart.Markdown || it is ChatPart.Reasoning }
                }
                if (idx >= 0) {
                    when (val existing = parts[idx]) {
                        is ChatPart.Markdown -> parts[idx] = existing.copy(content = existing.content + chunk)
                        is ChatPart.Reasoning -> parts[idx] = existing.copy(content = existing.content + chunk)
                        is ChatPart.ToolCall -> {
                            val maxLen = if (isTaskCompleteTool(existing)) 16000 else 3000
                            parts[idx] = existing.copy(output = (existing.output + chunk).take(maxLen))
                        }
                        is ChatPart.InputRequest -> Unit
                    }
                } else {
                    parts.add(ChatPart.Markdown(id = partId ?: "delta-${System.nanoTime()}", content = chunk))
                }
                turn.copy(parts = parts, isActive = turn.runsOnUpdate())
            }
        }

        "chat/toolCallStart", "chat/toolCallReady", "chat/toolCallResultReady", "chat/toolCallComplete", "chat/toolCallContentChanged" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val tcObj = (action["toolCall"] as? JsonObject) ?: action
            val callId = tcObj["toolCallId"]?.primOrNull?.contentOrNull
                ?: action["toolCallId"]?.primOrNull?.contentOrNull
                ?: return turns
            val toolName = tcObj["toolName"]?.primOrNull?.contentOrNull
            val displayName = tcObj["displayName"].textOrMarkdown()
                ?: tcObj["invocationMessage"].textOrMarkdown()
            val intention = tcObj["intention"].textOrMarkdown()
            // toolInput is `string | ContentRef`; a reference has no inline text.
            val input = (tcObj["toolInput"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
            // chat/toolCallComplete nests success / content / error in `result` (ToolCallResult).
            val resultObj = (tcObj["result"] as? JsonObject) ?: (action["result"] as? JsonObject)
            val contentEl = tcObj["content"] ?: action["content"] ?: resultObj?.get("content")
            val success = (tcObj["success"] as? JsonPrimitive)?.booleanOrNull
                ?: (action["success"] as? JsonPrimitive)?.booleanOrNull
                ?: (resultObj?.get("success") as? JsonPrimitive)?.booleanOrNull
            val resultError = resultObj?.get("error")?.let { (it as? JsonObject)?.get("message") ?: it }.textOrMarkdown()
            val requiresResultConfirmation =
                (action["requiresResultConfirmation"] as? JsonPrimitive)?.booleanOrNull == true
            val statusStr = tcObj["status"]?.primOrNull?.contentOrNull
                ?: action["status"]?.primOrNull?.contentOrNull
                ?: ""
            val confirmationTitle = tcObj["confirmationTitle"].textOrMarkdown()
                ?: action["confirmationTitle"].textOrMarkdown()
            val optionsArr = (tcObj["options"] as? JsonArray)
                ?: (tcObj["confirmationOptions"] as? JsonArray)
                ?: (action["options"] as? JsonArray)
                ?: (action["confirmationOptions"] as? JsonArray)
            val parsedOptions = parseToolConfirmationOptions(optionsArr)
            val confirmedEl = tcObj["confirmed"] ?: action["confirmed"]
            val hasConfirmedValue = confirmedEl != null && confirmedEl !is JsonNull

            val newStatus = when {
                statusStr == "pending-confirmation" -> ToolCallStatus.PENDING_CONFIRMATION
                statusStr == "pending-result-confirmation" -> ToolCallStatus.PENDING_RESULT_CONFIRMATION
                statusStr == "auth-required" -> ToolCallStatus.AUTH_REQUIRED
                statusStr == "cancelled" -> ToolCallStatus.CANCELLED
                type == "chat/toolCallReady" && !hasConfirmedValue &&
                    (!confirmationTitle.isNullOrBlank() || parsedOptions.isNotEmpty()) ->
                    ToolCallStatus.PENDING_CONFIRMATION
                type == "chat/toolCallComplete" && requiresResultConfirmation -> ToolCallStatus.PENDING_RESULT_CONFIRMATION
                type == "chat/toolCallComplete" && success == false -> ToolCallStatus.FAILED
                type == "chat/toolCallComplete" -> ToolCallStatus.COMPLETED
                else -> ToolCallStatus.RUNNING
            }

            updateTurn(turns, id, createIfMissing = type != "chat/toolCallComplete") { turn ->
                val parts = turn.parts.toMutableList()
                val idx = parts.indexOfFirst { it is ChatPart.ToolCall && it.id == callId }
                if (idx >= 0) {
                    val old = parts[idx] as ChatPart.ToolCall
                    val resolvedToolName = toolName ?: old.toolName
                    val resolvedDisplayName = displayName ?: old.displayName
                    val isTaskComplete = resolvedToolName == "task_complete" ||
                        resolvedDisplayName.equals("Task complete", ignoreCase = true) ||
                        resolvedDisplayName.equals("Marking task complete", ignoreCase = true)
                    val rich = extractRichToolOutput(
                        contentEl,
                        maxChars = if (isTaskComplete) 16000 else 3000
                    )
                    val inputLimit = if (isTaskComplete) 16000 else 2000
                    val resolvedStatus = if (type == "chat/toolCallContentChanged" &&
                        old.status in setOf(
                            ToolCallStatus.PENDING_CONFIRMATION,
                            ToolCallStatus.PENDING_RESULT_CONFIRMATION,
                            ToolCallStatus.AUTH_REQUIRED
                        ) && statusStr.isBlank()
                    ) {
                        old.status
                    } else {
                        newStatus
                    }
                    parts[idx] = old.copy(
                        toolName = resolvedToolName,
                        displayName = resolvedDisplayName,
                        intention = intention ?: old.intention,
                        input = if (!input.isNullOrBlank()) input.take(inputLimit) else old.input,
                        output = when {
                            rich.text.isNotBlank() -> rich.text
                            !resultError.isNullOrBlank() && old.output.isBlank() -> resultError
                            else -> old.output
                        },
                        outputResourceUri = rich.resourceUri ?: old.outputResourceUri,
                        outputSizeHint = rich.sizeHint ?: old.outputSizeHint,
                        inlineDiff = if (rich.inlineDiff.isNotBlank()) rich.inlineDiff else old.inlineDiff,
                        subagentSummary = if (rich.subagentSummary.isNotBlank()) rich.subagentSummary else old.subagentSummary,
                        status = resolvedStatus,
                        confirmationTitle = confirmationTitle ?: old.confirmationTitle,
                        confirmationOptions = if (parsedOptions.isNotEmpty()) parsedOptions else old.confirmationOptions
                    )
                } else {
                    val isTaskComplete = toolName == "task_complete" ||
                        displayName.equals("Task complete", ignoreCase = true) ||
                        displayName.equals("Marking task complete", ignoreCase = true)
                    val rich = extractRichToolOutput(
                        contentEl,
                        maxChars = if (isTaskComplete) 16000 else 3000
                    )
                    val inputLimit = if (isTaskComplete) 16000 else 2000
                    parts.add(
                        ChatPart.ToolCall(
                            id = callId,
                            toolName = toolName ?: "tool",
                            displayName = displayName ?: toolName ?: "tool",
                            intention = intention.orEmpty(),
                            input = input?.take(inputLimit).orEmpty(),
                            output = rich.text.ifBlank { resultError.orEmpty() },
                            outputResourceUri = rich.resourceUri,
                            outputSizeHint = rich.sizeHint,
                            inlineDiff = rich.inlineDiff,
                            subagentSummary = rich.subagentSummary,
                            status = newStatus,
                            confirmationTitle = confirmationTitle.orEmpty(),
                            confirmationOptions = parsedOptions
                        )
                    )
                }
                turn.copy(parts = parts, isActive = if (type == "chat/toolCallComplete") turn.runsOnUpdate() else true)
            }
        }

        "chat/toolCallConfirmed" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val callId = action["toolCallId"]?.primOrNull?.contentOrNull ?: return turns
            val approved = action["approved"]?.primOrNull?.booleanOrNull ?: true
            val editedInput = action["editedToolInput"]?.primOrNull?.contentOrNull
            val nextStatus = if (approved) ToolCallStatus.RUNNING else ToolCallStatus.CANCELLED
            updateTurn(turns, id, createIfMissing = false) { turn ->
                val parts = turn.parts.map { part ->
                    if (part is ChatPart.ToolCall && part.id == callId) {
                        part.copy(
                            input = editedInput ?: part.input,
                            status = nextStatus,
                            confirmationOptions = emptyList()
                        )
                    } else part
                }
                turn.copy(parts = parts)
            }
        }

        "chat/toolCallResultConfirmed" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val callId = action["toolCallId"]?.primOrNull?.contentOrNull ?: return turns
            val approved = action["approved"]?.primOrNull?.booleanOrNull ?: true
            val nextStatus = if (approved) ToolCallStatus.COMPLETED else ToolCallStatus.CANCELLED
            updateTurn(turns, id, createIfMissing = false) { turn ->
                val parts = turn.parts.map { part ->
                    if (part is ChatPart.ToolCall && part.id == callId) {
                        part.copy(status = nextStatus)
                    } else part
                }
                turn.copy(parts = parts)
            }
        }

        "chat/toolCallAuthRequired" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val callId = action["toolCallId"]?.primOrNull?.contentOrNull ?: return turns
            val authObj = action["auth"] as? JsonObject
            val authDesc = authObj?.get("description")?.primOrNull?.contentOrNull
                ?: authObj?.get("reason")?.primOrNull?.contentOrNull
                ?: action["description"]?.primOrNull?.contentOrNull
                ?: action["reason"]?.primOrNull?.contentOrNull
                ?: "需要完成授权认证"
            updateTurn(turns, id) { turn ->
                val parts = turn.parts.map { part ->
                    if (part is ChatPart.ToolCall && part.id == callId) {
                        part.copy(
                            status = ToolCallStatus.AUTH_REQUIRED,
                            authDescription = authDesc
                        )
                    } else part
                }
                turn.copy(parts = parts)
            }
        }

        "chat/toolCallAuthResolved" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val callId = action["toolCallId"]?.primOrNull?.contentOrNull ?: return turns
            updateTurn(turns, id, createIfMissing = false) { turn ->
                val parts = turn.parts.map { part ->
                    if (part is ChatPart.ToolCall && part.id == callId) {
                        part.copy(status = ToolCallStatus.RUNNING, authDescription = "")
                    } else part
                }
                turn.copy(parts = parts)
            }
        }

        "chat/inputRequested" -> {
            val reqObj = (action["request"] as? JsonObject) ?: return turns
            val parsed = parseInputRequest(reqObj, response = null) ?: return turns
            val targetTurnId = turnId
                ?: turns.lastOrNull { it.isActive }?.id
                ?: turns.lastOrNull()?.id
                ?: "input-${parsed.id}"
            updateTurn(turns, targetTurnId) { turn ->
                val existingIdx = turn.parts.indexOfFirst { it is ChatPart.InputRequest && it.id == parsed.id }
                val newParts = if (existingIdx >= 0) {
                    turn.parts.toMutableList().also { it[existingIdx] = ChatPart.InputRequest(parsed.id, parsed) }
                } else {
                    turn.parts + ChatPart.InputRequest(parsed.id, parsed)
                }
                turn.copy(parts = newParts, isActive = true)
            }
        }

        "chat/inputAnswerChanged" -> {
            val reqId = action["requestId"]?.primOrNull?.contentOrNull ?: return turns
            val questionId = action["questionId"]?.primOrNull?.contentOrNull ?: return turns
            val formatted = formatSingleInputAnswer(action["answer"])
            turns.map { turn ->
                if (turn.parts.none { it is ChatPart.InputRequest && it.id == reqId }) {
                    turn
                } else {
                    turn.copy(
                        parts = turn.parts.map { part ->
                            if (part is ChatPart.InputRequest && part.id == reqId) {
                                val nextDrafts = part.request.draftAnswers.toMutableMap()
                                if (formatted.isNullOrBlank()) {
                                    nextDrafts.remove(questionId)
                                } else {
                                    nextDrafts[questionId] = formatted
                                }
                                part.copy(request = part.request.copy(draftAnswers = nextDrafts))
                            } else part
                        }
                    )
                }
            }
        }

        "chat/truncated" -> {
            if (turnId.isNullOrBlank()) {
                emptyList()
            } else {
                val idx = turns.indexOfFirst { it.id == turnId }
                if (idx >= 0) turns.take(idx + 1) else turns
            }
        }

        "chat/inputCompleted" -> {
            val reqId = action["requestId"]?.primOrNull?.contentOrNull ?: return turns
            val response = action["response"]?.primOrNull?.contentOrNull ?: "accept"
            val summary = formatInputAnswersSummary(action["answers"] as? JsonObject)
            turns.map { turn ->
                if (turn.parts.none { it is ChatPart.InputRequest && it.id == reqId }) {
                    turn
                } else {
                    turn.copy(
                        parts = turn.parts.map { part ->
                            if (part is ChatPart.InputRequest && part.id == reqId) {
                                part.copy(
                                    request = part.request.copy(
                                        response = response,
                                        submittedSummary = summary ?: part.request.submittedSummary
                                    )
                                )
                            } else part
                        }
                    )
                }
            }
        }

        "chat/reasoning" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val partId = action["partId"]?.primOrNull?.contentOrNull
                ?: (action["part"] as? JsonObject)?.get("id")?.primOrNull?.contentOrNull
            val chunk = action["content"]?.primOrNull?.contentOrNull
                ?: action["delta"]?.primOrNull?.contentOrNull
                ?: action["text"]?.primOrNull?.contentOrNull
                ?: (action["part"] as? JsonObject)?.get("content")?.primOrNull?.contentOrNull
                ?: return turns

            updateTurn(turns, id) { turn ->
                val parts = turn.parts.toMutableList()
                val idx = if (partId != null) {
                    parts.indexOfFirst { it.id == partId }
                } else {
                    parts.indexOfLast { it is ChatPart.Reasoning }
                }
                if (idx >= 0 && parts[idx] is ChatPart.Reasoning) {
                    val existing = parts[idx] as ChatPart.Reasoning
                    parts[idx] = existing.copy(content = existing.content + chunk)
                } else {
                    parts.add(ChatPart.Reasoning(id = partId ?: "reasoning-${System.nanoTime()}", content = chunk))
                }
                turn.copy(parts = parts, isActive = turn.runsOnUpdate())
            }
        }

        "chat/toolCallDelta" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val callId = action["toolCallId"]?.primOrNull?.contentOrNull
                ?: (action["toolCall"] as? JsonObject)?.get("toolCallId")?.primOrNull?.contentOrNull
                ?: return turns
            val chunk = action["content"]?.primOrNull?.contentOrNull
                ?: action["delta"]?.primOrNull?.contentOrNull
                ?: action["text"]?.primOrNull?.contentOrNull
                ?: ""
            val invocationMsg = action["invocationMessage"].textOrMarkdown()?.takeIf { it.isNotBlank() }
            val inputDelta = action["toolInputDelta"]?.primOrNull?.contentOrNull
                ?: action["inputDelta"]?.primOrNull?.contentOrNull
                ?: ""
            if (chunk.isEmpty() && inputDelta.isEmpty() && invocationMsg == null) return turns

            updateTurn(turns, id) { turn ->
                val parts = turn.parts.toMutableList()
                val idx = parts.indexOfFirst { it is ChatPart.ToolCall && it.id == callId }
                if (idx >= 0) {
                    val old = parts[idx] as ChatPart.ToolCall
                    val maxOut = if (isTaskCompleteTool(old)) 16000 else 3000
                    val maxIn = if (isTaskCompleteTool(old)) 16000 else 2000
                    parts[idx] = old.copy(
                        displayName = invocationMsg ?: old.displayName,
                        input = if (inputDelta.isNotEmpty()) (old.input + inputDelta).take(maxIn) else old.input,
                        output = if (chunk.isNotEmpty()) (old.output + chunk).take(maxOut) else old.output
                    )
                }
                turn.copy(parts = parts, isActive = turn.runsOnUpdate())
            }
        }

        "chat/turnResume" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            updateTurn(turns, id) { turn ->
                turn.copy(isActive = true, state = null, isResumable = false)
            }
        }

        "chat/turnComplete", "chat/turnCancelled", "chat/turnError", "chat/error" -> {
            val id = turnId ?: turns.lastOrNull()?.id ?: return turns
            val duration = action["duration"]?.primOrNull?.longOrNull
            val isErrorAction = type == "chat/turnError" || type == "chat/error"
            val finalState = when {
                type == "chat/turnCancelled" -> "cancelled"
                isErrorAction -> "error"
                else -> "completed"
            }
            val partObj = action["part"] as? JsonObject
            val errMsg = AhpExtrasParser.turnErrorMessage(action)
            // Earlier turns still marked active missed their own end action (only one turn runs at a time).
            val endedIdx = if (turnId != null) turns.indexOfFirst { it.id == turnId } else -1
            val turns = when {
                endedIdx > 0 -> turns.mapIndexed { i, t -> if (i < endedIdx && t.isActive) t.copy(isActive = false) else t }
                // The host ended a turn this list holds under another id (or not at all): only one turn runs, so
                // the one still running here is that turn. A later action of a really running one revives it.
                endedIdx < 0 && turnId != null -> turns.map { if (it.isActive && it.state == null) it.copy(isActive = false) else it }
                else -> turns
            }

            updateTurn(turns, id) { turn ->
                val settledStatus = when {
                    type == "chat/turnCancelled" -> ToolCallStatus.CANCELLED
                    isErrorAction -> ToolCallStatus.FAILED
                    else -> ToolCallStatus.COMPLETED
                }
                val settledParts = turn.parts.map { part ->
                    if (part is ChatPart.ToolCall && (
                            part.status == ToolCallStatus.RUNNING ||
                            part.status == ToolCallStatus.PENDING_CONFIRMATION ||
                            part.status == ToolCallStatus.PENDING_RESULT_CONFIRMATION ||
                            part.status == ToolCallStatus.AUTH_REQUIRED
                        )
                    ) {
                        part.copy(status = settledStatus)
                    } else part
                }
                val newParts = if (isErrorAction && !errMsg.isNullOrBlank()) {
                    settledParts + ChatPart.Markdown(
                        id = "$id-err-${settledParts.size}",
                        content = "⚠️ 错误: $errMsg" +
                            (AhpExtrasParser.turnErrorHint(errMsg)?.let { "\n\n> $it" } ?: "")
                    )
                } else {
                    settledParts
                }
                turn.copy(
                    isActive = false,
                    state = finalState,
                    durationMs = duration ?: turn.durationMs,
                    parts = newParts,
                    isResumable = isErrorAction && partObj?.get("resumable")?.primOrNull?.booleanOrNull == true
                )
            }
        }

        else -> turns
    }
}

fun AhpParser.rollbackRejectedAction(turns: List<ChatTurn>, action: JsonObject): List<ChatTurn> {
    if (action["type"]?.primOrNull?.contentOrNull != "chat/turnStarted") return turns
    val turnId = action["turnId"]?.primOrNull?.contentOrNull ?: return turns
    return turns.filterNot { it.id == turnId }
}

/**
 * Determines whether a broadcast action rejection belongs to this client connection.
 * The AHP host broadcasts rejected actions from other subscribers (e.g., lingering passive
 * clients sending heartbeats) on the shared session channel; those must not trigger local errors.
 */
fun AhpParser.isRejectionFromClient(
    params: JsonObject,
    localClientId: String?,
    trackedClientSeqs: MutableSet<Long>
): Boolean {
    val origin = params["origin"] as? JsonObject
    val originClientId = origin?.get("clientId")?.primOrNull?.contentOrNull
        ?: origin?.get("client_id")?.primOrNull?.contentOrNull
        ?: params["clientId"]?.primOrNull?.contentOrNull
        ?: params["client_id"]?.primOrNull?.contentOrNull
    if (!originClientId.isNullOrBlank() && !localClientId.isNullOrBlank() && originClientId != localClientId) {
        return false
    }

    val originSeq = origin?.get("clientSeq")?.primOrNull?.longOrNull
        ?: origin?.get("client_seq")?.primOrNull?.longOrNull
        ?: params["clientSeq"]?.primOrNull?.longOrNull
        ?: params["client_seq"]?.primOrNull?.longOrNull
    if (originSeq != null) {
        return trackedClientSeqs.remove(originSeq)
    }

    return !originClientId.isNullOrBlank() && originClientId == localClientId
}

/**
 * Releases a tracked `clientSeq` once the host echoes back our accepted action.
 */
fun AhpParser.releaseAcceptedClientSeq(
    params: JsonObject,
    localClientId: String?,
    trackedClientSeqs: MutableSet<Long>
) {
    val origin = params["origin"] as? JsonObject ?: return
    val originClientId = origin["clientId"]?.primOrNull?.contentOrNull
        ?: origin["client_id"]?.primOrNull?.contentOrNull
    if (!originClientId.isNullOrBlank() && !localClientId.isNullOrBlank() && originClientId != localClientId) {
        return
    }
    val originSeq = origin["clientSeq"]?.primOrNull?.longOrNull
        ?: origin["client_seq"]?.primOrNull?.longOrNull
        ?: return
    trackedClientSeqs.remove(originSeq)
}


fun AhpParser.applyMcpServerStateChanged(
    servers: List<McpServerInfo>,
    action: JsonObject
): List<McpServerInfo> {
    val id = action["id"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() } ?: return servers
    val name = action["name"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() } ?: id
    val stateEl = action["state"]
    val status = when (stateEl) {
        is JsonPrimitive -> stateEl.contentOrNull
        is JsonObject -> stateEl["status"]?.primOrNull?.contentOrNull
            ?: stateEl["state"]?.primOrNull?.contentOrNull
            ?: stateEl["type"]?.primOrNull?.contentOrNull
        else -> null
    }?.takeIf { it.isNotBlank() } ?: return servers
    val idx = servers.indexOfFirst { it.id == id || it.name == id }
    return if (idx >= 0) {
        servers.toMutableList().apply {
            this[idx] = this[idx].copy(status = status)
        }
    } else {
        servers + McpServerInfo(id = id, name = name, status = status)
    }
}


private fun parseTurnInstant(raw: String): java.time.Instant? =
    runCatching { java.time.Instant.parse(raw) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(raw).toInstant() }.getOrNull()

/** Live part by default; the cloud copy only where it carries more text (the live one is a shrunk cache preview). */
private fun richerPart(live: ChatPart, hist: ChatPart): ChatPart = when {
    live is ChatPart.Markdown && hist is ChatPart.Markdown ->
        if (hist.content.length > live.content.length) hist else live
    live is ChatPart.Reasoning && hist is ChatPart.Reasoning ->
        if (hist.content.length > live.content.length) hist else live
    live is ChatPart.ToolCall && hist is ChatPart.ToolCall -> live.copy(
        intention = longer(live.intention, hist.intention),
        input = longer(live.input, hist.input),
        output = longer(live.output, hist.output),
        inlineDiff = longer(live.inlineDiff, hist.inlineDiff),
        subagentSummary = longer(live.subagentSummary, hist.subagentSummary)
    )
    else -> live
}

/** Cache previews only ever shorten text, so the longer copy of a field is the complete one. */
private fun longer(live: String, hist: String): String = if (hist.length > live.length) hist else live

fun AhpParser.mergeDeltaBypassTurns(
    historicalTurns: List<ChatTurn>,
    currentStateTurns: List<ChatTurn>,
    preReconnectTurnIds: Set<String>
): List<ChatTurn> {
    // Cloud history also contains the in-flight turn, but never as active. Keep it running (or activeTurnId
    // drops to null and the next send becomes a rejected turnStarted) and keep both its earlier cloud parts
    // and the newer live parts: a live-only attach only holds parts streamed since the reconnect.
    // The same holds for live turns that already finished: a background history fetch can predate their last
    // parts. Per part the richer copy wins (cached turns may be shrunk previews, cloud copies may be stale).
    val liveById = currentStateTurns.associateBy { it.id }
    @Suppress("NAME_SHADOWING")
    val historicalTurns = historicalTurns.map { hist ->
        val live = liveById[hist.id] ?: return@map hist
        val livePartsById = live.parts.associateBy { it.id }
        val histPartIds = hist.parts.mapTo(HashSet()) { it.id }
        live.copy(
            userText = longer(live.userText, hist.userText),
            parts = hist.parts.map { h -> livePartsById[h.id]?.let { richerPart(it, h) } ?: h } +
                live.parts.filter { it.id !in histPartIds }
        )
    }
    val historicalIds = historicalTurns.mapTo(HashSet()) { it.id }
    // Both the cloud history and the turn cache keep a sliding window of recent turns, so cached turns can be
    // older than the history's first turn; those belong before it, not after the newest one.
    val historyStart = historicalTurns.firstOrNull()?.startedAt?.let(::parseTurnInstant)
    val firstSharedIdx = currentStateTurns.indexOfFirst { it.id in historicalIds }
    val olderLive = ArrayList<ChatTurn>()
    val liveNewTurns = ArrayList<ChatTurn>()
    currentStateTurns.forEachIndexed { idx, turn ->
        if (turn.id in preReconnectTurnIds || turn.id in historicalIds) return@forEachIndexed
        val started = turn.startedAt?.let(::parseTurnInstant)
        val isOlder = if (started != null && historyStart != null) started.isBefore(historyStart)
        else firstSharedIdx >= 0 && idx < firstSharedIdx
        if (isOlder) olderLive += turn else liveNewTurns += turn
    }
    if (liveNewTurns.isEmpty() || historicalTurns.isEmpty()) {
        return olderLive + historicalTurns + liveNewTurns
    }
    val firstLive = liveNewTurns.first()
    val lastHist = historicalTurns.last()
    val canFoldIntoLastHist = firstLive.userText.isBlank() &&
        lastHist.userText.isNotBlank() &&
        lastHist.parts.none { it is ChatPart.ToolCall && isTaskCompleteTool(it) }
    if (!canFoldIntoLastHist) {
        return olderLive + historicalTurns + liveNewTurns
    }
    val existingPartIds = lastHist.parts.mapTo(HashSet()) { it.id }
    val mergedParts = lastHist.parts + firstLive.parts.filter { it.id !in existingPartIds }
    val folded = lastHist.copy(
        id = firstLive.id,
        parts = mergedParts,
        isActive = firstLive.isActive,
        state = firstLive.state ?: lastHist.state,
        durationMs = firstLive.durationMs ?: lastHist.durationMs,
        modelId = firstLive.modelId ?: lastHist.modelId,
        modelReasoningEffort = firstLive.modelReasoningEffort ?: lastHist.modelReasoningEffort,
        modelContextTier = firstLive.modelContextTier ?: lastHist.modelContextTier,
        modelProviderId = firstLive.modelProviderId ?: lastHist.modelProviderId
    )
    return olderLive + historicalTurns.dropLast(1) + folded + liveNewTurns.drop(1)
}


private fun updateTurn(
    turns: List<ChatTurn>,
    turnId: String,
    // Actions that only update an existing part must not invent a turn: the placeholder had no content,
    // stayed "active" forever and later hid the real turn when it was loaded.
    createIfMissing: Boolean = true,
    transform: (ChatTurn) -> ChatTurn
): List<ChatTurn> {
    val idx = turns.indexOfFirst { it.id == turnId }
    return if (idx >= 0) {
        turns.toMutableList().apply { this[idx] = transform(this[idx]) }
    } else if (createIfMissing) {
        // An update that adds nothing (e.g. a late tool result for a turn this list does not hold) would leave an
        // invisible turn "running" forever: the chat kept showing "Copilot 正在执行" after the reply had ended.
        val created = transform(ChatTurn(id = turnId, isActive = true))
        if (created.parts.isEmpty() && created.userText.isBlank()) turns else turns + created
    } else {
        turns
    }
}

/**
 * Whether a content update keeps (or makes) this turn running. A turn the host already ended stays ended: a late
 * update after its end action revived it, and with no further end action the chat showed "running" until restart.
 * A turn whose end is unknown (no state, e.g. its running flag was only cleared locally) runs again.
 */
private fun ChatTurn.runsOnUpdate(): Boolean = isActive || state == null
