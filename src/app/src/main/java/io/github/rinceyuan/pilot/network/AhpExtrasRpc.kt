package io.github.rinceyuan.pilot.network

import android.util.Log
import io.github.rinceyuan.pilot.data.AutoTierOption
import io.github.rinceyuan.pilot.data.AutoTiersInfo
import io.github.rinceyuan.pilot.data.SessionCreditsUsage
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Copilot CLI session operations exposed through the `x-copilot/session` command
 * (`{channel: <session>, request: {operation: ...}}`), as used by the GitHub Android app.
 */
internal suspend fun AhpSessionClient.copilotSessionOperation(
    sessionUri: String,
    operation: String,
    extra: JsonObject? = null
): JsonElement = rpcCall(
    "x-copilot/session",
    buildJsonObject {
        put("channel", sessionUri)
        putJsonObject("request") {
            put("operation", operation)
            if (extra != null) put("params", extra)
        }
    },
    timeoutMs = 8_000
)

/** Refreshes AI-credit usage and the `auto` tier catalogue for the live session (session sheet open). */
suspend fun AhpSessionClient.refreshCreditsAndAutoTiers() = coroutineScope {
    val sessionUri = currentSessionUri ?: return@coroutineScope
    val usageJob = async {
        runCatchingActive { copilotSessionOperation(sessionUri, "getSessionUsage") }
            .onFailure { Log.w("AhpClient", "getSessionUsage unavailable: ${it.message}") }
            .getOrNull()?.let(AhpExtrasParser::parseSessionCredits)
    }
    val tiersJob = async {
        runCatchingActive { copilotSessionOperation(sessionUri, "getAutoTiers") }
            .onFailure { Log.w("AhpClient", "getAutoTiers unavailable: ${it.message}") }
            .getOrNull()?.let(AhpExtrasParser::parseAutoTiers)
    }
    val quotaJob = async {
        runCatchingActive { copilotSessionOperation(sessionUri, "getSessionQuota") }
            .onFailure { Log.w("AhpClient", "getSessionQuota unavailable: ${it.message}") }
            .getOrNull()
            ?.also { if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS) Log.d("AhpClient", "getSessionQuota keys=${(it as? JsonObject)?.keys}") }
            ?.let(AhpExtrasParser::parseSessionQuota)
    }
    val usage = usageJob.await()
    val tiers = tiersJob.await()
    val quota = quotaJob.await()
    if (currentSessionUri != sessionUri) return@coroutineScope
    _state.update { s ->
        if (s.sessionUri != sessionUri) s
        else s.copy(
            sessionCredits = usage ?: s.sessionCredits,
            autoTiers = tiers ?: s.autoTiers,
            premiumQuota = quota ?: s.premiumQuota
        )
    }
}

/** Picks the routing tier used when the selected model is `auto` (sent as model config `autoTier`). */
fun AhpSessionClient.selectAutoTier(tierId: String?) {
    _state.update { it.copy(selectedAutoTier = tierId?.takeIf { t -> t.isNotBlank() }, modelSelectionPinnedByUser = true) }
}

/**
 * Marks the live session and chat as read (`session/isReadChanged` / `chat/isReadChanged`), so the
 * PC and other clients stop flagging output the user already saw on the phone.
 */
fun AhpSessionClient.markCurrentSessionRead(): Boolean {
    // Passive (read-only) connections get every dispatch rejected, which would surface as an error banner.
    if (isPassiveConnection) return false
    val sessionUri = currentSessionUri ?: return false
    val chatUri = currentChatUri
    var ok = dispatchClientAction(sessionUri, "session/isReadChanged") { put("isRead", true) }
    if (chatUri != null) ok = dispatchClientAction(chatUri, "chat/isReadChanged") { put("isRead", true) } && ok
    return ok
}

/** Starts or stops a session MCP server (`session/mcpServerStartRequested` / `...StopRequested`). */
fun AhpSessionClient.requestMcpServerRunning(serverId: String, start: Boolean): Boolean {
    if (isPassiveConnection) return false
    val sessionUri = currentSessionUri ?: return false
    val type = if (start) "session/mcpServerStartRequested" else "session/mcpServerStopRequested"
    val previous = _state.value.mcpServers.firstOrNull { it.id == serverId }?.status
    val seq = dispatchClientActionSeq(sessionUri, type) { put("id", serverId) }
    val sent = seq != null
    if (seq != null && previous != null) {
        // Refused, the shown "starting" / "stopped" stayed until an unrelated MCP update.
        sessionActionRollbacks[seq] = sessionUri to { s ->
            s.copy(mcpServers = s.mcpServers.map { if (it.id == serverId) it.copy(status = previous) else it })
        }
    }
    if (sent) {
        _state.update { s ->
            s.copy(mcpServers = s.mcpServers.map {
                if (it.id == serverId) it.copy(status = if (start) "starting" else "stopped") else it
            })
        }
    }
    return sent
}

internal fun AhpSessionClient.dispatchClientAction(
    channel: String,
    type: String,
    fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit
): Boolean = dispatchClientActionSeq(channel, type, fields) != null

/** [dispatchClientAction] returning the action's clientSeq (null when not sent). */
internal fun AhpSessionClient.dispatchClientActionSeq(
    channel: String,
    type: String,
    fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit
): Long? {
    val seq = nextTrackedClientSeq()
    val params = buildJsonObject {
        put("channel", channel)
        put("clientSeq", seq)
        putJsonObject("action") {
            put("type", type)
            fields()
        }
    }
    if (!rpcNotify("dispatchAction", params)) {
        dispatchedSeqs.remove(seq)
        return null
    }
    return seq
}

internal object AhpExtrasParser {
    /** Some host operations wrap their payload (`{result: {...}}` / `{response: {...}}`); unwrap leniently. */
    fun unwrap(el: JsonElement?): JsonObject? {
        var obj = el as? JsonObject ?: return null
        repeat(3) {
            val inner = (obj["result"] ?: obj["response"] ?: obj["data"]) as? JsonObject ?: return obj
            obj = inner
        }
        return obj
    }

    /** Error text of a `chat/turnError` / `chat/error` action, wherever the host placed it. */
    fun turnErrorMessage(action: JsonObject): String? {
        // Never throws: a message of another shape made the whole chat/error fail, so the turn never ended.
        val partObj = action["part"] as? JsonObject
        return (partObj?.get("error") as? JsonObject)?.get("message").textOrMarkdown()
            ?: (action["error"] as? JsonObject)?.get("message").textOrMarkdown()
            ?: partObj?.get("message").textOrMarkdown()
            ?: partObj?.get("content").textOrMarkdown()
            ?: action["message"].textOrMarkdown()
    }

    // Host turn-admission failures where the sender's credentials were not bound to the turn (runtime.node).
    private val credentialPinFailureMarkers = listOf(
        "could not pin session credentials",
        "sponsor's credentials could no longer be resolved",
        "host runtime admission is unavailable",
        "requires client credential routing"
    )

    fun isCredentialPinFailure(message: String?): Boolean =
        message != null && credentialPinFailureMarkers.any { message.contains(it, ignoreCase = true) }

    /**
     * `session.model.switchTo` found no `(providerId, modelId)` entry in the runtime's model catalog
     * (runtime.node session_control). Seen transiently while a host reopens a session runtime, e.g. right
     * after waking, before its catalog has loaded.
     */
    fun isModelCatalogMiss(message: String?): Boolean =
        message != null && modelCatalogMissMarkers.any { message.contains(it, ignoreCase = true) }

    private val byokModelUnavailable = Regex(
        """(?:Model "|Provider model ')([A-Za-z0-9_.-]+/[^"']+)["'] is not (?:available|registered)"""
    )

    /**
     * Explains errors whose cause is not obvious from the host text. A provider-qualified model
     * (`<provider>/<model>`) comes from the PC's providers.json, which the CLI hands only to sessions its own
     * UI opens; a dormant session the host wakes for a phone message has cloud models only.
     */
    fun turnErrorHint(message: String?): String? {
        if (isCredentialPinFailure(message)) {
            return "电脑上这个会话的运行时无法绑定你的凭证（重新认证也无效，其他会话不受影响）。重发不会好转，" +
                "请点下方「重启宿主机恢复」或「新会话接力」。"
        }
        val model = byokUnavailableModel(message) ?: return null
        return "「$model」是电脑 providers.json 里的自定义模型。会话在电脑上未打开时，由手机唤醒的会话不会加载自定义模型。" +
            "请先在电脑 CLI 打开这个会话（/resume），再从手机发送；或换成云端模型重发。"
    }

    /** The provider-qualified (providers.json) model an error says is unavailable, if any. */
    fun byokUnavailableModel(message: String?): String? =
        message?.let { byokModelUnavailable.find(it)?.groupValues?.get(1) }

    /**
     * Cloud model to retry with after [byokModelId] proved unavailable: the same model name without the
     * provider prefix when the host offers it, else `auto`, else the first cloud model.
     */
    fun cloudFallbackModel(
        byokModelId: String,
        available: List<io.github.rinceyuan.pilot.data.ModelOption>
    ): io.github.rinceyuan.pilot.data.ModelOption? {
        val cloud = available.filter { '/' !in it.id }
        val bare = byokModelId.substringAfter('/')
        return cloud.firstOrNull { it.id.equals(bare, ignoreCase = true) }
            ?: cloud.firstOrNull { it.id == "auto" }
            ?: cloud.firstOrNull()
    }

    private val modelCatalogMissMarkers = listOf(
        "unavailable from the requested provider",
        "' is not registered",
        "Could not initialize the session model catalog"
    )

    /**
     * `getSessionQuota` returns the Copilot user quota snapshots (`premium_interactions` with
     * `percent_remaining`, `remaining`, `entitlement`, `unlimited`, `overage_count`, `quota_reset_at`).
     * The wrapper and key casing are not fixed, so the premium snapshot is located leniently.
     */
    fun parseSessionQuota(el: JsonElement): io.github.rinceyuan.pilot.data.PremiumQuota? {
        val root = unwrap(el) ?: return null
        val premium = findObject(root, setOf("premium_interactions", "premiumInteractions"), depth = 4) ?: return null
        fun num(vararg keys: String) = keys.firstNotNullOfOrNull { (premium[it] as? JsonPrimitive)?.doubleOrNull }
        fun str(obj: JsonObject, vararg keys: String) =
            keys.firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
        fun flag(key: String) = (premium[key] as? JsonPrimitive)?.booleanOrNull == true
        val unlimited = flag("unlimited") || flag("isUnlimitedEntitlement") ||
            (root["premium_interactions_unlimited"] as? JsonPrimitive)?.booleanOrNull == true
        val entitlement = num("entitlement", "entitlementRequests")
        // CLI 1.0.129: {snapshots:{premium_interactions:{entitlementRequests, usedRequests, remainingPercentage, ...}}}
        val remaining = num("remaining", "quota_remaining", "quotaRemaining")
            ?: num("usedRequests")?.let { used -> entitlement?.let { (it - used).coerceAtLeast(0.0) } }
        val quota = io.github.rinceyuan.pilot.data.PremiumQuota(
            percentRemaining = num("percent_remaining", "percentRemaining", "remainingPercentage"),
            remaining = remaining,
            entitlement = entitlement,
            unlimited = unlimited,
            overageCount = num("overage_count", "overageCount", "overage"),
            tokenBased = flag("tokenBasedBilling") || flag("token_based_billing"),
            resetAt = str(premium, "quota_reset_at", "quotaResetAt", "reset_date")
                ?: str(root, "quota_reset_date", "quotaResetDate", "quota_reset_at", "quotaResetAt")
        )
        return quota.takeIf { it.unlimited || it.percentRemaining != null || it.remaining != null }
    }

    private fun findObject(obj: JsonObject, keys: Set<String>, depth: Int): JsonObject? {
        keys.firstNotNullOfOrNull { obj[it] as? JsonObject }?.let { return it }
        if (depth <= 0) return null
        return obj.values.firstNotNullOfOrNull { (it as? JsonObject)?.let { child -> findObject(child, keys, depth - 1) } }
    }

    fun parseSessionCredits(el: JsonElement): SessionCreditsUsage? {
        val obj = unwrap(el) ?: return null
        val status = obj["aiCreditsStatus"]?.let { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() }
        val nano = obj["totalNanoAiu"]?.jsonPrimitive?.doubleOrNull
        if (status == null && nano == null) return null
        return SessionCreditsUsage(aiCreditsStatus = status, totalNanoAiu = nano)
    }

    fun parseAutoTiers(el: JsonElement): AutoTiersInfo? {
        val obj = unwrap(el) ?: return null
        val tiersArr = obj["tiers"] as? JsonArray ?: return null
        val tiers = tiersArr.mapNotNull { t ->
            val o = t as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: o["type"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val type = o["type"]?.jsonPrimitive?.contentOrNull ?: "auto"
            val status = o["status"] as? JsonObject
            val promo = (o["billing"] as? JsonObject)?.get("promo") as? JsonObject
            AutoTierOption(
                id = id,
                type = type,
                displayName = o["displayName"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: id,
                description = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                enabled = status?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: true,
                pickerVisible = status?.get("pickerVisible")?.jsonPrimitive?.booleanOrNull ?: true,
                disabledReason = status?.get("reason")?.jsonPrimitive?.contentOrNull,
                statusMessage = status?.get("message")?.jsonPrimitive?.contentOrNull,
                promoMessage = promo?.get("message")?.jsonPrimitive?.contentOrNull,
                discountPercent = promo?.get("discountPercent")?.jsonPrimitive?.doubleOrNull?.toInt(),
                showPromoBanner = promo?.get("showBanner")?.jsonPrimitive?.booleanOrNull ?: false
            )
        }
        return AutoTiersInfo(defaultTier = obj["defaultTier"]?.jsonPrimitive?.contentOrNull, tiers = tiers)
    }
}
