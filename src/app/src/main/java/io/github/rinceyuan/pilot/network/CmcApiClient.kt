package io.github.rinceyuan.pilot.network

import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ConnectResponse
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.EnvironmentsEnvelope
import io.github.rinceyuan.pilot.data.GitHubUser
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.SessionsEnvelope
import io.github.rinceyuan.pilot.data.TaskFeedConnectResponse
import io.github.rinceyuan.pilot.data.ToolCallStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

internal suspend inline fun <T> runCatchingActive(block: () -> T): Result<T> {
    val result = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure<T>(e)
    }
    currentCoroutineContext().ensureActive()
    return result
}

/**
 * Parses an ISO-8601 timestamp into an [java.time.Instant]. Accepts both `Z` and numeric offsets
 * (older Android java.time rejects offsets in `Instant.parse`). Returns null when blank or unparsable.
 */
internal fun parseIsoInstantOrNull(raw: String?): java.time.Instant? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { java.time.Instant.parse(clean) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(clean).toInstant() }.getOrNull()
}

data class ActiveTasksSummary(
    val activeTaskIds: Set<String>,
    val isExhaustive: Boolean,
    val oldestUpdatedAt: String?
)

data class ArchivedTaskInfo(
    val id: String,
    val title: String,
    val archivedAt: String,
    val updatedAt: String?,
    val environmentId: String?
)

class CmcApiClient(
    private val http: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val onDiagEvent: ((tag: String, message: String) -> Unit)? = null
) {
    private val emptyJsonBody = "{}".toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun Request.Builder.githubHeaders(token: String, accept: String = "application/vnd.github+json") = this
        .header("Authorization", "Bearer $token")
        .header("Accept", accept)
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", "Pilot-Android/1.0")

    private suspend fun executeJson(req: Request): String = withContext(Dispatchers.IO) {
        val isIdempotentGet = req.method.equals("GET", ignoreCase = true)
        val retryDelaysMs = if (isIdempotentGet) GET_RETRY_DELAYS_MS else emptyList()
        val path = req.url.encodedPath
        var lastIoError: java.io.IOException? = null
        for (attempt in 0..retryDelaysMs.size) {
            val startedAtMs = System.currentTimeMillis()
            try {
                return@withContext http.newCall(req).execute().use { resp ->
                    val elapsedMs = System.currentTimeMillis() - startedAtMs
                    val raw = resp.body.string()
                    if (!resp.isSuccessful) {
                        onDiagEvent?.invoke("NetDiag", "rest fail ${req.method} $path http=${resp.code} ms=$elapsedMs attempt=${attempt + 1}")
                        val prefix = when (resp.code) {
                            401 -> "GitHub 登录凭据已失效 (HTTP 401)，请退出重新登录"
                            403 -> "GitHub 权限不足或被企业策略拒绝 (HTTP 403)"
                            else -> "GitHub API 错误 (HTTP ${resp.code})"
                        }
                        if (resp.code == 401 || resp.code == 403) {
                            throw CmcAuthException(resp.code, "$prefix: ${raw.take(200)}")
                        }
                        throw IllegalStateException("$prefix: ${raw.take(200)}")
                    }
                    if (attempt > 0 || elapsedMs >= 1000L) {
                        onDiagEvent?.invoke("NetDiag", "rest ok ${req.method} $path http=${resp.code} ms=$elapsedMs attempt=${attempt + 1}")
                    }
                    raw
                }
            } catch (e: java.io.IOException) {
                val elapsedMs = System.currentTimeMillis() - startedAtMs
                lastIoError = e
                if (attempt >= retryDelaysMs.size || !isTransientRetryableIoException(e)) {
                    onDiagEvent?.invoke("NetDiag", "rest ioFail ${req.method} $path ms=$elapsedMs attempt=${attempt + 1} err=${e.javaClass.simpleName}: ${e.message}")
                    throw e
                }
                val delayMs = retryDelaysMs[attempt]
                onDiagEvent?.invoke("NetDiag", "rest retry ${req.method} $path ms=$elapsedMs attempt=${attempt + 1} nextIn=${delayMs}ms err=${e.javaClass.simpleName}: ${e.message}")
                kotlinx.coroutines.delay(delayMs)
            }
        }
        throw lastIoError ?: java.io.IOException("Request failed")
    }

    private suspend fun getJson(url: String, token: String): String {
        val req = Request.Builder().url(url).githubHeaders(token).get().build()
        return executeJson(req)
    }

    suspend fun getCurrentUser(token: String): GitHubUser {
        val raw = getJson("https://api.github.com/user", token)
        return json.decodeFromString(raw)
    }

    /** When [listEnvironments] last succeeded (host list incl. HPKE keys); 0 = never in this process. */
    @Volatile
    var environmentsFetchedAtMs: Long = 0L
        private set

    suspend fun listEnvironments(token: String): List<EnvironmentInfo> {
        val raw = getJson("https://api.github.com/cmc_internal/api/agents/environments", token)
        val el = json.parseToJsonElement(raw)
        return when (el) {
            is JsonArray -> json.decodeFromString<List<EnvironmentInfo>>(raw)
            // An object without the list must fail (callers keep the cached hosts), like tasks and pins.
            is JsonObject -> if (el["environments"] is JsonArray) json.decodeFromString<EnvironmentsEnvelope>(raw).environments
            else throw IllegalStateException("environments 响应缺少 environments 列表")
            else -> throw IllegalStateException("environments 响应格式异常")
        }.also { environmentsFetchedAtMs = System.currentTimeMillis() }
            .let { withoutRecentlyRemoved(it, removedEnvironmentAtMs, System.currentTimeMillis()) }
    }

    suspend fun listSessions(token: String, pageSize: Int = 50): List<SessionSummary> {
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/sessions?page_size=$pageSize",
            token
        )
        val el = json.parseToJsonElement(raw)
        return when (el) {
            is JsonArray -> json.decodeFromString(raw)
            is JsonObject -> if (el["sessions"] is JsonArray) json.decodeFromString<SessionsEnvelope>(raw).sessions
            else throw IllegalStateException("sessions 响应缺少 sessions 列表")
            else -> throw IllegalStateException("sessions 响应格式异常")
        }
    }

    /**
     * Fetches the active (non-archived, non-deleted) Mission Control tasks list so
     * [listSessions] can filter out orphaned sessions whose parent task was deleted or archived.
     */
    suspend fun listActiveTasksSummary(token: String, pageSize: Int = 100): ActiveTasksSummary {
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/tasks?page_size=$pageSize",
            token
        )
        val root = json.parseToJsonElement(raw)
        // A reply without the list must fail (callers keep the cached summary): read as "no tasks", the short list
        // counted as exhaustive and every session of a cloud task was hidden, and that was saved.
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> root["tasks"] as? JsonArray ?: throw IllegalStateException("tasks 响应缺少 tasks 列表")
            else -> throw IllegalStateException("tasks 响应格式异常")
        }
        val activeIds = HashSet<String>(arr.size)
        var oldestUpdatedAt: String? = null
        var oldestInstant: java.time.Instant? = null
        for (item in arr) {
            // An entry of another shape is skipped: a throw kept the cached summary (and its stale filter) for good.
            val obj = item as? JsonObject ?: continue
            val id = obj["id"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val archivedAt = obj["archived_at"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val deletedAt = obj["deleted_at"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            if (archivedAt == null && deletedAt == null) {
                activeIds += id
            }
            val updatedAt = obj["updated_at"]?.primOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
            val updatedInstant = parseIsoInstantOrNull(updatedAt)
            if (updatedInstant != null && (oldestInstant == null || updatedInstant.isBefore(oldestInstant))) {
                oldestInstant = updatedInstant
                oldestUpdatedAt = updatedAt
            }
        }
        return ActiveTasksSummary(
            activeTaskIds = activeIds,
            isExhaustive = arr.size < pageSize,
            oldestUpdatedAt = oldestUpdatedAt
        )
    }

    /** Archived (not deleted) Mission Control tasks (`tasks?archived=true` lists only those), newest archive first. */
    suspend fun listArchivedTasks(token: String, pageSize: Int = 100): List<ArchivedTaskInfo> {
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/tasks?page_size=$pageSize&archived=true",
            token
        )
        val root = json.parseToJsonElement(raw)
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> root["tasks"] as? JsonArray ?: emptyList<JsonElement>()
            else -> emptyList<JsonElement>()
        }
        fun JsonObject.text(key: String) =
            (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.text("id") ?: return@mapNotNull null
            val archivedAt = obj.text("archived_at") ?: return@mapNotNull null
            if (obj.text("deleted_at") != null) return@mapNotNull null
            ArchivedTaskInfo(
                id = id,
                title = obj.text("name") ?: obj.text("title") ?: "任务 ${id.take(8)}",
                archivedAt = archivedAt,
                updatedAt = obj.text("updated_at"),
                environmentId = obj.text("environment_id") ?: (obj["environment"] as? JsonObject)?.text("id")
            )
        }.sortedByDescending { parseIsoInstantOrNull(it.archivedAt) ?: java.time.Instant.EPOCH }
    }

    suspend fun getSession(token: String, sessionId: String): SessionSummary? {
        val encodedId = Uri.encode(sessionId)
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/sessions/$encodedId",
            token
        )
        val el = json.parseToJsonElement(raw)
        return if (el is JsonObject) json.decodeFromString<SessionSummary>(raw) else null
    }

    /**
     * Removes a host from the account's environment list (what CLI `/environments` > Outgoing connections shows;
     * that screen can only delete direct connections). Its machine registers again when remote control is turned
     * on there. A host already gone (404) counts as removed. Not retried: a delete is not idempotent to the caller.
     */
    suspend fun deleteEnvironment(token: String, environmentId: String) {
        val url = "https://api.github.com/cmc_internal/api/agents/environments".toHttpUrl().newBuilder()
            .addPathSegment(environmentId)
            .build()
        val req = Request.Builder()
            .url(url)
            .githubHeaders(token)
            .delete()
            .build()
        try {
            executeJson(req)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("HTTP 404") != true) throw e
        }
        removedEnvironmentAtMs[environmentId] = System.currentTimeMillis()
    }

    /** Hosts just removed: a host list requested before the removal must not bring them back for a while. */
    private val removedEnvironmentAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** For a host list that was fetched before a removal finished and is applied only now. */
    fun dropRecentlyRemoved(envs: List<EnvironmentInfo>): List<EnvironmentInfo> =
        withoutRecentlyRemoved(envs, removedEnvironmentAtMs, System.currentTimeMillis())

    suspend fun connectEnvironment(token: String, environmentId: String): ConnectResponse {
        val encodedEnvId = Uri.encode(environmentId)
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/environments/$encodedEnvId/connect",
            token
        )
        return json.decodeFromString(raw)
    }

    suspend fun reconnectEnvironment(
        token: String,
        environmentId: String,
        clientId: String
    ): ConnectResponse {
        val encodedEnvId = Uri.encode(environmentId)
        val encodedClientId = java.net.URLEncoder.encode(clientId, "UTF-8")
        val raw = getJson(
            "https://api.github.com/cmc_internal/api/agents/environments/$encodedEnvId/reconnect?client_id=$encodedClientId",
            token
        )
        return json.decodeFromString(raw)
    }

    // --- Mission Control Task Feed & Server-side Pins / Archive / Delete ---

    suspend fun connectTaskFeed(token: String): TaskFeedConnectResponse {
        val raw = getJson("https://api.github.com/cmc_internal/api/agents/feed/connect", token)
        return json.decodeFromString(raw)
    }

    suspend fun listPinnedTaskIds(token: String): Set<String> {
        val raw = getJson("https://api.github.com/cmc_internal/api/agents/pins", token)
        // Unreadable must fail (callers keep the known pins): read as "no pins", every pin was dropped and saved.
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw IllegalStateException("pins 响应格式异常")
        // The service sends {"items":[]} when nothing is pinned; without the key the reply is not a pins list.
        val items = root["items"] as? JsonArray ?: throw IllegalStateException("pins 响应缺少 items 列表")
        val ids = mutableSetOf<String>()
        for (el in items) {
            val obj = el as? JsonObject ?: continue
            val task = obj["task"] as? JsonObject
            // An id of another shape skips the entry instead of failing the whole list (the known pins were kept).
            val id = task?.get("id")?.primOrNull?.contentOrNull
                ?: obj["task_id"]?.primOrNull?.contentOrNull
                ?: obj["id"]?.primOrNull?.contentOrNull
            if (!id.isNullOrBlank()) ids += id
        }
        return ids
    }

    suspend fun pinTask(token: String, taskId: String): String {
        val encodedId = Uri.encode(taskId)
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/pin")
            .githubHeaders(token)
            .put(emptyJsonBody)
            .build()
        return executeJson(req)
    }

    suspend fun unpinTask(token: String, taskId: String) {
        val encodedId = Uri.encode(taskId)
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/pin")
            .githubHeaders(token)
            .delete()
            .build()
        executeIgnoringNotFound(req)
    }

    /** A DELETE repeated after a lost reply finds nothing left (404): that is the outcome asked for. */
    private suspend fun executeIgnoringNotFound(req: Request) {
        try {
            executeJson(req)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("HTTP 404") != true) throw e
        }
    }

    suspend fun archiveTask(token: String, taskId: String) {
        val encodedId = Uri.encode(taskId)
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/archive")
            .githubHeaders(token)
            .post(emptyJsonBody)
            .build()
        try {
            executeJson(req)
        } catch (e: IllegalStateException) {
            // Archiving the host session already archives its cloud task, so the follow-up call gets 409.
            if (e.message?.contains("task_already_archived") != true) throw e
        }
    }

    suspend fun unarchiveTask(token: String, taskId: String) {
        val encodedId = Uri.encode(taskId)
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/unarchive")
            .githubHeaders(token)
            .post(emptyJsonBody)
            .build()
        executeJson(req)
    }

    /**
     * Steers a cloud coding-agent task (`POST tasks/{id}/steer`), mirroring the GitHub app:
     * `{type: "user_message", content: {type, message}}` to add a follow-up, `{type: "abort"}` to stop it.
     */
    suspend fun steerTask(token: String, taskId: String, message: String?) {
        val body = kotlinx.serialization.json.buildJsonObject {
            if (message == null) {
                put("type", kotlinx.serialization.json.JsonPrimitive("abort"))
            } else {
                put("type", kotlinx.serialization.json.JsonPrimitive("user_message"))
                put("content", kotlinx.serialization.json.buildJsonObject {
                    put("type", kotlinx.serialization.json.JsonPrimitive("user_message"))
                    put("message", kotlinx.serialization.json.JsonPrimitive(message))
                })
            }
            put("event_type", kotlinx.serialization.json.JsonPrimitive("android_mobile_mission_control"))
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/${Uri.encode(taskId)}/steer")
            .githubHeaders(token)
            .post(body)
            .build()
        executeJson(req)
    }

    enum class TaskArchiveState { ACTIVE, ARCHIVED, DELETED }

    /**
     * A task's archive state from `GET tasks/{id}` (`archived_at`; `deleted_at` or 404 = deleted). The pin list
     * leaves archived and deleted tasks out, so a pin on one is accepted and then gone at the next refresh.
     */
    suspend fun taskArchiveState(token: String, taskId: String): TaskArchiveState {
        val raw = try {
            getJson("https://api.github.com/cmc_internal/api/agents/tasks/${Uri.encode(taskId)}", token)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("HTTP 404") == true) return TaskArchiveState.DELETED
            throw e
        }
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return TaskArchiveState.ACTIVE
        fun set(key: String) = obj[key]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true
        return when {
            set("deleted_at") -> TaskArchiveState.DELETED
            set("archived_at") -> TaskArchiveState.ARCHIVED
            else -> TaskArchiveState.ACTIVE
        }
    }

    /** Repository (`owner`, `name`) a cloud task works on, from `GET tasks/{id}`; null for repo-less CLI tasks. */
    suspend fun getTaskRepository(token: String, taskId: String): Pair<String, String>? {
        val raw = getJson("https://api.github.com/cmc_internal/api/agents/tasks/${Uri.encode(taskId)}", token)
        val repo = runCatching { json.parseToJsonElement(raw).jsonObject["repository"] as? JsonObject }.getOrNull()
            ?: return null
        val owner = (repo["owner"] as? JsonObject)?.get("login")?.jsonPrimitive?.contentOrNull
            ?: repo["owner"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        val name = repo["name"]?.jsonPrimitive?.contentOrNull
        return if (owner.isNullOrBlank() || name.isNullOrBlank()) null else owner to name
    }

    /** Opens a pull request for a cloud task (`POST repos/{owner}/{repo}/tasks/{id}/pulls`); returns the PR number. */
    suspend fun createTaskPullRequest(token: String, owner: String, repo: String, taskId: String): Int? {
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/repos/${Uri.encode(owner)}/${Uri.encode(repo)}/tasks/${Uri.encode(taskId)}/pulls")
            .githubHeaders(token)
            .post(emptyJsonBody)
            .build()
        val raw = executeJson(req)
        return runCatching { json.parseToJsonElement(raw).jsonObject["number"]?.jsonPrimitive?.intOrNull }.getOrNull()
    }

    suspend fun deleteTask(token: String, taskId: String) {
        val encodedId = Uri.encode(taskId)
        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId")
            .githubHeaders(token)
            .delete()
            .build()
        executeIgnoringNotFound(req)
    }

    /**
     * Historical event viewer via REST `/tasks/{taskId}/events`.
     * Prefers the official native AHP replay format (`Accept: application/vnd.github.ahp+json`),
     * which preserves reasoning, tool inputs/outputs, errors, and structured parts via `AhpParser.reduceAction`.
     * Automatically falls back to the legacy raw JSONL event stream when AHP events are empty or unavailable.
     * [onProgress] receives the decoded bytes read so far (a long session's history runs to 10+ MB).
     */
    /**
     * [okhttp3.Call.execute] whose call is cancelled with the coroutine: the progress stream only notices cancellation
     * between reads, so a download stalled in one read kept its socket and thread until the 90 s read timeout.
     */
    private suspend fun <T> okhttp3.Call.executeCancellable(block: (okhttp3.Response) -> T): T =
        kotlinx.coroutines.coroutineScope {
            val call = this@executeCancellable
            val canceller = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try { kotlinx.coroutines.awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use(block)
            } finally {
                canceller.cancel()
            }
        }

    suspend fun fetchHistoricalTaskTurns(
        token: String,
        taskId: String,
        onProgress: ((bytesRead: Long) -> Unit)? = null
    ): List<ChatTurn> = withContext(Dispatchers.IO) {
        val encodedId = Uri.encode(taskId)
        val streamHttp = http.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
        val job = coroutineContext[kotlinx.coroutines.Job]
        val startedAtMs = System.currentTimeMillis()
        fun logDownload(format: String, body: HistoryProgressInputStream, encoding: String?, turns: Int) {
            onDiagEvent?.invoke(
                "NetDiag",
                "history download task=${taskId.take(8)} format=$format bytes=${body.totalBytes} " +
                    "encoding=${encoding ?: "identity"} ms=${System.currentTimeMillis() - startedAtMs} turns=$turns"
            )
        }

        val ahpReq = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/events")
            .githubHeaders(token, accept = "application/vnd.github.ahp+json")
            .get()
            .build()
        val ahpTurns = streamHttp.newCall(ahpReq).executeCancellable { resp ->
            when {
                resp.isSuccessful -> {
                    val body = HistoryProgressInputStream(resp.body.byteStream(), job, onProgress)
                    val reader = JsonReader(BufferedReader(InputStreamReader(body, Charsets.UTF_8), 64 * 1024))
                    reader.use { jr -> parseAhpHistoryEvents(jr, maxTurns = 80) }
                        .also { logDownload("ahp", body, resp.networkResponse?.header("Content-Encoding"), it.size) }
                }
                resp.code == 401 || resp.code == 403 -> {
                    val err = resp.body.string().take(200)
                    throw CmcAuthException(resp.code, "加载历史会话失败 (HTTP ${resp.code}): $err")
                }
                resp.code == 404 -> {
                    val err = resp.body.string().take(200)
                    throw IllegalStateException("加载历史会话失败 (HTTP 404): $err")
                }
                // Only fall back to legacy JSONL when the server does not accept the AHP media type
                // or returned a non-auth error that the legacy endpoint might still serve.
                else -> emptyList()
            }
        }

        if (ahpTurns.isNotEmpty()) {
            return@withContext ahpTurns
        }

        val req = Request.Builder()
            .url("https://api.github.com/cmc_internal/api/agents/tasks/$encodedId/events")
            .githubHeaders(token)
            .get()
            .build()

        streamHttp.newCall(req).executeCancellable { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body.string().take(200)
                if (resp.code == 401 || resp.code == 403) {
                    throw CmcAuthException(resp.code, "加载历史会话失败 (HTTP ${resp.code}): $err")
                }
                throw IllegalStateException("加载历史会话失败 (HTTP ${resp.code}): $err")
            }
            val body = HistoryProgressInputStream(resp.body.byteStream(), job, onProgress)
            val reader = JsonReader(BufferedReader(InputStreamReader(body, Charsets.UTF_8), 64 * 1024))
            reader.use { jr ->
                parseHistoricalTaskEvents(jr, maxTurns = 80)
            }.also { logDownload("legacy", body, resp.networkResponse?.header("Content-Encoding"), it.size) }
        }
    }

    /**
     * Streams `Accept: application/vnd.github.ahp+json` events (`events[].payload.data.action`)
     * and replays chat actions directly through [AhpParser.reduceAction]. Actions the host refused
     * (`payload.data.rejectionReason`) are skipped: the cloud keeps them, and a refused `chat/turnStarted`
     * otherwise showed as a user message with no reply (276 of them in one chat).
     */
    internal fun parseAhpHistoryEvents(jr: JsonReader, maxTurns: Int = 80): List<ChatTurn> {
        var turns = emptyList<ChatTurn>()
        if (jr.peek() != JsonToken.BEGIN_OBJECT) return emptyList()
        jr.beginObject()
        while (jr.hasNext()) {
            if (jr.nextName() == "events" && jr.peek() == JsonToken.BEGIN_ARRAY) {
                jr.beginArray()
                while (jr.hasNext()) {
                    if (jr.peek() != JsonToken.BEGIN_OBJECT) {
                        jr.skipValue()
                        continue
                    }
                    var rootChatUri: String? = null
                    var channel: String? = null
                    var actionObj: JsonObject? = null
                    var rejected = false
                    jr.beginObject()
                    while (jr.hasNext()) {
                        when (jr.nextName()) {
                            "root_chat_uri" -> rootChatUri = nextStringOrNull(jr)
                            "payload" -> {
                                if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                                    jr.beginObject()
                                    while (jr.hasNext()) {
                                        if (jr.nextName() == "data" && jr.peek() == JsonToken.BEGIN_OBJECT) {
                                            jr.beginObject()
                                            while (jr.hasNext()) {
                                                when (jr.nextName()) {
                                                    "channel" -> channel = nextStringOrNull(jr)
                                                    "action" -> {
                                                        actionObj = readJsonElement(jr, maxStringLen = 20_000) as? JsonObject
                                                    }
                                                    "rejectionReason" -> rejected = !nextStringOrNull(jr).isNullOrBlank()
                                                    else -> jr.skipValue()
                                                }
                                            }
                                            jr.endObject()
                                        } else {
                                            jr.skipValue()
                                        }
                                    }
                                    jr.endObject()
                                } else {
                                    jr.skipValue()
                                }
                            }
                            else -> jr.skipValue()
                        }
                    }
                    jr.endObject()

                    if (!rejected) turns = reduceAhpHistoryRecord(turns, rootChatUri, channel, actionObj, maxTurns)
                }
                jr.endArray()
            } else {
                jr.skipValue()
            }
        }
        jr.endObject()
        // Historical replay turns are completed snapshots, never spinning active
        return turns.map { t -> if (t.isActive) t.copy(isActive = false) else t }
    }

    companion object {
        private val historyJson = Json { ignoreUnknownKeys = true }
        internal val GET_RETRY_DELAYS_MS = listOf(350L, 900L)
        internal const val REMOVED_ENVIRONMENT_HIDE_MS = 2 * 60_000L

        /** Leaves out hosts removed within [REMOVED_ENVIRONMENT_HIDE_MS], unless one is online again (re-registered). */
        internal fun withoutRecentlyRemoved(
            envs: List<EnvironmentInfo>,
            removedAtMs: MutableMap<String, Long>,
            nowMs: Long
        ): List<EnvironmentInfo> {
            removedAtMs.entries.removeIf { nowMs - it.value > REMOVED_ENVIRONMENT_HIDE_MS }
            if (removedAtMs.isEmpty()) return envs
            return envs.filter { it.id !in removedAtMs || it.status == "online" }
        }

        internal fun isTransientRetryableIoException(e: java.io.IOException): Boolean =
            e is java.net.UnknownHostException ||
                e is java.net.SocketTimeoutException ||
                e is java.net.ConnectException ||
                e is java.io.EOFException ||
                // Connection resets and broken HTTP/2 handshakes (device log: "Required SETTINGS preface not
                // received") are transient too; certificate failures are not.
                e is java.net.SocketException ||
                e is okhttp3.internal.http2.StreamResetException ||
                // The peer dropping the TLS handshake (not a certificate failure): device logs show it right after
                // the app resumed, each failing a dashboard / prewarm request after 5 s although a retry succeeds.
                (e is javax.net.ssl.SSLHandshakeException && e.message.orEmpty().contains("connection closed", ignoreCase = true)) ||
                e.message.orEmpty().let { it.contains("SETTINGS preface") || it.contains("unexpected end of stream") }

        internal fun reduceAhpHistoryRecord(
            turns: List<ChatTurn>,
            rootChatUri: String?,
            channel: String?,
            actionObj: JsonObject?,
            maxTurns: Int = 80
        ): List<ChatTurn> {
            val act = actionObj ?: return turns
            // One malformed action must not fail the whole download (a `type` of the wrong JSON type threw, and the
            // chat's history never loaded); like live actions (reduceActionsBatch), it is skipped.
            val actType = act["type"]?.primOrNull?.contentOrNull ?: return turns
            if (!actType.startsWith("chat/")) return turns
            // When root_chat_uri is present, filter out subagent chats so main conversation stays clean
            if (!rootChatUri.isNullOrBlank() && !channel.isNullOrBlank() && channel != rootChatUri) return turns
            val updated = runCatching { AhpParser.reduceAction(turns, act) }.getOrElse { return turns }
            return if (updated.size > maxTurns) updated.takeLast(maxTurns) else updated
        }

        internal fun parseAhpHistoryEnvelope(raw: String, maxTurns: Int = 80): List<ChatTurn> {
            val root = historyJson.parseToJsonElement(raw).jsonObject
            val events = root["events"] as? JsonArray ?: return emptyList()
            var turns = emptyList<ChatTurn>()
            for (item in events) {
                val obj = item as? JsonObject ?: continue
                val rootChatUri = obj["root_chat_uri"]?.jsonPrimitive?.contentOrNull
                val data = (obj["payload"] as? JsonObject)?.get("data") as? JsonObject
                val channel = data?.get("channel")?.jsonPrimitive?.contentOrNull
                val actionObj = data?.get("action") as? JsonObject
                // The host refused this action (e.g. a message sent while another turn ran): it never happened.
                if (!data?.get("rejectionReason")?.jsonPrimitive?.contentOrNull.isNullOrBlank()) continue
                turns = reduceAhpHistoryRecord(turns, rootChatUri, channel, actionObj, maxTurns)
            }
            return turns.map { t -> if (t.isActive) t.copy(isActive = false) else t }
        }
    }

    private fun readJsonElement(jr: JsonReader, maxStringLen: Int = 20_000, depth: Int = 0): JsonElement {
        if (depth > 16) {
            jr.skipValue()
            return JsonNull
        }
        return when (jr.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val map = linkedMapOf<String, JsonElement>()
                jr.beginObject()
                while (jr.hasNext()) {
                    val key = jr.nextName()
                    // Skip giant inline binary payloads (base64 screenshots) to protect heap
                    if (key == "data" && depth >= 2 && jr.peek() == JsonToken.STRING) {
                        val s = jr.nextString()
                        map[key] = JsonPrimitive(if (s.length > 256) "" else s)
                    } else {
                        map[key] = readJsonElement(jr, maxStringLen, depth + 1)
                    }
                }
                jr.endObject()
                JsonObject(map)
            }
            JsonToken.BEGIN_ARRAY -> {
                val list = mutableListOf<JsonElement>()
                jr.beginArray()
                while (jr.hasNext()) {
                    list.add(readJsonElement(jr, maxStringLen, depth + 1))
                }
                jr.endArray()
                JsonArray(list)
            }
            JsonToken.STRING -> {
                val s = jr.nextString()
                JsonPrimitive(if (s.length > maxStringLen) s.take(maxStringLen) else s)
            }
            JsonToken.NUMBER -> {
                val raw = jr.nextString()
                raw.toLongOrNull()?.let { JsonPrimitive(it) }
                    ?: raw.toDoubleOrNull()?.let { JsonPrimitive(it) }
                    ?: JsonPrimitive(raw)
            }
            JsonToken.BOOLEAN -> JsonPrimitive(jr.nextBoolean())
            JsonToken.NULL -> {
                jr.nextNull()
                JsonNull
            }
            else -> {
                jr.skipValue()
                JsonNull
            }
        }
    }

    internal fun parseHistoricalTaskEvents(jr: JsonReader, maxTurns: Int = 80): List<ChatTurn> {
        val turns = ArrayDeque<ChatTurn>(maxTurns)
        var currentTurn: ChatTurn? = null
        var partCounter = 0
        var activeModelId: String? = null
        val seenClientTurnIds = HashSet<String>()

        fun pushTurn(turn: ChatTurn) {
            if (turns.size >= maxTurns) turns.removeFirst()
            turns.addLast(turn)
        }

        if (jr.peek() != JsonToken.BEGIN_OBJECT) return emptyList()
        jr.beginObject()
        while (jr.hasNext()) {
            if (jr.nextName() == "events" && jr.peek() == JsonToken.BEGIN_ARRAY) {
                jr.beginArray()
                while (jr.hasNext()) {
                    if (jr.peek() != JsonToken.BEGIN_OBJECT) {
                        jr.skipValue()
                        continue
                    }
                    var evType: String? = null
                    var evId: String? = null
                    var evTs: String? = null
                    var userText: String? = null
                    var assistantContent: String? = null
                    var assistantReasoning: String? = null
                    var toolCallId: String? = null
                    var toolName: String? = null
                    var toolSuccess: Boolean? = null
                    var toolResultContent: String? = null
                    var taskSummary: String? = null
                    var eventModel: String? = null
                    var selectedModel: String? = null
                    var newModel: String? = null
                    var clientTurnId: String? = null
                    var delivery: String? = null

                    jr.beginObject()
                    while (jr.hasNext()) {
                        when (jr.nextName()) {
                            "type" -> evType = nextStringOrNull(jr)
                            "id" -> evId = nextStringOrNull(jr)
                            "timestamp" -> evTs = nextStringOrNull(jr)
                            "data" -> {
                                if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                                    jr.beginObject()
                                    while (jr.hasNext()) {
                                        when (jr.nextName()) {
                                            "content" -> {
                                                val s = nextStringOrNull(jr)
                                                if (userText == null) userText = s
                                                if (assistantContent == null) assistantContent = s
                                            }
                                            "text" -> {
                                                val s = nextStringOrNull(jr)
                                                if (userText.isNullOrBlank()) userText = s
                                            }
                                            "reasoningText" -> assistantReasoning = nextStringOrNull(jr)
                                            "summary" -> taskSummary = nextStringOrNull(jr)?.take(16000)
                                            "model" -> eventModel = nextStringOrNull(jr)?.trim()?.ifBlank { null }
                                            "selectedModel" -> selectedModel = nextStringOrNull(jr)?.trim()?.ifBlank { null }
                                            "newModel" -> newModel = nextStringOrNull(jr)?.trim()?.ifBlank { null }
                                            "toolCallId" -> toolCallId = nextStringOrNull(jr)
                                            "clientTurnId" -> clientTurnId = nextStringOrNull(jr)?.trim()?.ifBlank { null }
                                            "delivery" -> delivery = if (jr.peek() == JsonToken.STRING) jr.nextString() else { jr.skipValue(); null }
                                            "toolName" -> toolName = nextStringOrNull(jr)
                                            "success" -> {
                                                if (jr.peek() == JsonToken.BOOLEAN) toolSuccess = jr.nextBoolean()
                                                else jr.skipValue()
                                            }
                                            "result" -> {
                                                if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                                                    jr.beginObject()
                                                    while (jr.hasNext()) {
                                                        if (jr.nextName() == "content") {
                                                            toolResultContent = nextStringOrNull(jr)?.take(16000)
                                                        } else jr.skipValue()
                                                    }
                                                    jr.endObject()
                                                } else jr.skipValue()
                                            }
                                            else -> jr.skipValue()
                                        }
                                    }
                                    jr.endObject()
                                } else jr.skipValue()
                            }
                            else -> jr.skipValue()
                        }
                    }
                    jr.endObject()

                    val id = evId ?: "ev-${partCounter++}"
                    when (evType) {
                        "session.start" -> {
                            (selectedModel ?: eventModel)?.let { activeModelId = it }
                        }
                        "session.model_change" -> {
                            (newModel ?: eventModel)?.let { activeModelId = it }
                        }
                        "assistant.usage" -> {
                            eventModel?.let { m ->
                                activeModelId = m
                                currentTurn = currentTurn?.let { t ->
                                    if (t.modelId.isNullOrBlank()) t.copy(modelId = m) else t
                                }
                            }
                        }
                        "user.message" -> {
                            currentTurn?.let(::pushTurn)
                            // The host names a turn a client started after that client's turn id, so using it keeps one id
                            // per turn across cloud history and the host snapshot. Steering and autopilot follow-ups
                            // repeat the id of the turn they joined, and `copilot-turn-*` ids are the host's own.
                            val hostTurnId = clientTurnId?.takeIf {
                                delivery != "steering" && !it.startsWith("copilot-turn-") && seenClientTurnIds.add(it)
                            }
                            currentTurn = ChatTurn(
                                id = hostTurnId ?: id,
                                startedAt = evTs,
                                userText = userText.orEmpty().trim().take(8000),
                                modelId = activeModelId
                            )
                        }
                        "assistant.message" -> {
                            eventModel?.let { activeModelId = it }
                            val turn = currentTurn ?: ChatTurn(id = "turn-$id", startedAt = evTs, modelId = activeModelId)
                            val newParts = turn.parts.toMutableList()
                            val reasoning = assistantReasoning.orEmpty()
                            val content = assistantContent.orEmpty()
                            if (reasoning.isNotBlank()) {
                                newParts.add(ChatPart.Reasoning(id = "$id-r", content = reasoning.take(8000)))
                            }
                            if (content.isNotBlank()) {
                                newParts.add(ChatPart.Markdown(id = "$id-m", content = content.take(16000)))
                            }
                            currentTurn = turn.copy(
                                modelId = eventModel ?: turn.modelId ?: activeModelId,
                                parts = newParts
                            )
                        }
                        "tool.execution_start" -> {
                            val turn = currentTurn ?: ChatTurn(id = "turn-$id", startedAt = evTs, modelId = activeModelId)
                            val callId = toolCallId ?: id
                            val name = toolName ?: "tool"
                            val newParts = turn.parts.toMutableList()
                            newParts.add(
                                ChatPart.ToolCall(
                                    id = callId,
                                    toolName = name,
                                    displayName = name,
                                    status = ToolCallStatus.COMPLETED
                                )
                            )
                            currentTurn = turn.copy(parts = newParts)
                        }
                        "tool.execution_complete" -> {
                            val turn = currentTurn ?: continue
                            val callId = toolCallId ?: continue
                            val ok = toolSuccess != false
                            val updated = turn.parts.map { p ->
                                if (p is ChatPart.ToolCall && p.id == callId) {
                                    val limit = if (p.toolName == "task_complete") 16000 else 1500
                                    p.copy(
                                        status = if (ok) ToolCallStatus.COMPLETED else ToolCallStatus.FAILED,
                                        output = toolResultContent.orEmpty().take(limit)
                                    )
                                } else p
                            }
                            currentTurn = turn.copy(parts = updated)
                        }
                        "session.task_complete" -> {
                            val summary = taskSummary.orEmpty().trim()
                            if (summary.isNotBlank()) {
                                val turn = currentTurn ?: ChatTurn(id = "turn-$id", startedAt = evTs, modelId = activeModelId)
                                val alreadyHasTaskComplete = turn.parts.any {
                                    it is ChatPart.ToolCall && AhpParser.isTaskCompleteTool(it) && it.output.isNotBlank()
                                }
                                if (!alreadyHasTaskComplete) {
                                    val newParts = turn.parts + ChatPart.ToolCall(
                                        id = "$id-tc",
                                        toolName = "task_complete",
                                        displayName = "Task complete",
                                        output = summary,
                                        status = if (toolSuccess == false) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED
                                    )
                                    currentTurn = turn.copy(parts = newParts)
                                }
                            }
                        }
                    }
                }
                jr.endArray()
            } else {
                jr.skipValue()
            }
        }
        jr.endObject()
        currentTurn?.let(::pushTurn)
        return turns.toList()
    }

    private fun nextStringOrNull(jr: JsonReader): String? = when (jr.peek()) {
        JsonToken.NULL -> {
            jr.nextNull()
            null
        }
        JsonToken.STRING, JsonToken.NUMBER -> jr.nextString()
        JsonToken.BOOLEAN -> jr.nextBoolean().toString()
        else -> {
            jr.skipValue()
            null
        }
    }
}

/** HTTP 401 / 403 from the GitHub API: retrying with the same token cannot succeed (401) or soon (403). */
class CmcAuthException(val code: Int, message: String) : IllegalStateException(message)

/**
 * Counts bytes for [onProgress] (at most every 256 KiB) and stops a download whose coroutine was cancelled: the
 * blocking OkHttp read ignores cancellation, so a backfill for a chat the user already left kept pulling 10+ MB.
 */
internal class HistoryProgressInputStream(
    source: java.io.InputStream,
    private val job: kotlinx.coroutines.Job?,
    private val onProgress: ((Long) -> Unit)?
) : java.io.FilterInputStream(source) {
    private var total = 0L
    private var reported = 0L

    /** Decoded bytes read so far (OkHttp has already undone any gzip). */
    val totalBytes: Long get() = total

    private fun advance(n: Int) {
        if (job?.isActive == false) throw java.io.InterruptedIOException("history download cancelled")
        if (n <= 0) return
        total += n
        if (onProgress != null && total - reported >= PROGRESS_STEP_BYTES) {
            reported = total
            onProgress.invoke(total)
        }
    }

    override fun read(): Int = super.read().also { if (it >= 0) advance(1) else advance(0) }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { advance(it) }

    private companion object {
        const val PROGRESS_STEP_BYTES = 256L * 1024
    }
}
