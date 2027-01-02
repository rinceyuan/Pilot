package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChangesetViewerState
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.computeSimpleUnifiedDiff
import io.github.rinceyuan.pilot.network.parseActiveClients
import io.github.rinceyuan.pilot.network.parseActiveSessionUris
import io.github.rinceyuan.pilot.network.parseAutopilotObjectiveResult
import io.github.rinceyuan.pilot.network.parseBackgroundTasksResult
import io.github.rinceyuan.pilot.network.parseChangesetDescriptors
import io.github.rinceyuan.pilot.network.parseChangesetSnapshot
import io.github.rinceyuan.pilot.network.parseChatDraftText
import io.github.rinceyuan.pilot.network.parseCompletionsResult
import io.github.rinceyuan.pilot.network.parseListProjectsResult
import io.github.rinceyuan.pilot.network.parseReadPendingMessagesResult
import io.github.rinceyuan.pilot.network.parseResourceListResult
import io.github.rinceyuan.pilot.network.reduceChangesetAction
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Host and cloud payloads of arbitrary shape: JSON built from the field names the parsers read, with values of every
 * JSON type. The parsers never throw (a throwing host result fails its whole screen), and the cloud list calls
 * (sessions, tasks, pins, hosts) skip an entry they cannot read instead of failing the whole list.
 */
class HostPayloadRobustnessFuzzTest {

    private val names = listOf(
        "id", "kind", "type", "status", "state", "uri", "uriTemplate", "resource", "label", "title", "name", "message",
        "description", "text", "content", "files", "edit", "before", "after", "diff", "added", "removed", "operations",
        "items", "entries", "projects", "path", "directory", "chats", "_meta", "workingDirectories", "snapshots",
        "agents", "models", "configSchema", "properties", "enum", "questions", "options", "answers", "value",
        "insertText", "attachment", "rangeStart", "clientId", "tasks", "objective", "plan", "todos", "dependsOn",
        "steeringMessage", "steeringMessages", "queuedMessages", "draft", "config", "values", "mode", "activity",
        "copilot.usageInfo", "copilot.compaction", "copilot.checkpoints", "copilot.githubReferences", "inputNeeded",
        "customizations", "modifiedAt", "createdAt", "task", "task_id", "archived_at", "deleted_at", "updated_at",
        "sessions", "environments", "environment", "error", "fileId", "operationId", "reviewed", "number", "url"
    )

    private fun Random.value(depth: Int): JsonElement = when (if (depth > 4) nextInt(5) else nextInt(9)) {
        0 -> JsonNull
        1 -> JsonPrimitive(nextBoolean())
        2 -> JsonPrimitive(nextLong(-100, 1L shl 40))
        3 -> JsonPrimitive(listOf("", "x", "file:///C:/a%20b", "\\\\?\\UNC\\srv\\s", "//?/C:/x", "ahp-session:/s", "2026-01-01T00:00:00Z", "/", "error", "computing", "a\nb\nc")[nextInt(11)])
        4 -> JsonPrimitive(nextDouble(-1e6, 1e6))
        5, 6 -> JsonArray(List(nextInt(4)) { value(depth + 1) })
        else -> obj(depth + 1)
    }

    private fun Random.obj(depth: Int = 0): JsonObject = JsonObject((0 until nextInt(7)).associate { names[nextInt(names.size)] to value(depth) })

    private val seeds = System.getenv("PILOT_FUZZ_SEEDS")?.toLongOrNull() ?: 3000L

    @Test
    fun hostResultParsers_neverThrow() {
        val failures = ArrayList<String>()
        val env = EnvironmentInfo(id = "env", kind = "user-local")
        for (seed in 0L until seeds) {
            val rnd = Random(seed)
            val o = rnd.obj()
            val arr = JsonArray(List(rnd.nextInt(4)) { if (rnd.nextInt(3) == 0) rnd.value(1) else rnd.obj(1) })
            val checks = listOf<Pair<String, () -> Any?>>(
                "parseAvailableModels" to { AhpParser.parseAvailableModels(o) },
                "parseSessionMeta" to { AhpParser.parseSessionMeta(o) },
                "parseChatSnapshot" to { AhpParser.parseChatSnapshot(o) },
                "parsePendingMessages" to { AhpParser.parsePendingMessages(o) },
                "parseHostListSessions" to { AhpParser.parseHostListSessions(o, env, includeArchived = rnd.nextBoolean()) },
                "parseCompactionStatus" to { AhpParser.parseCompactionStatus(o["copilot.compaction"] ?: o) },
                "parseProjectionStopped" to { AhpParser.parseProjectionStopped(o["status"] ?: o) },
                "parseModelCallFailure" to { AhpParser.parseModelCallFailure(o["error"] ?: o) },
                "parseActivitySignal" to { AhpParser.parseActivitySignal(o["activity"] ?: o) },
                "parseGetPlanResult" to { AhpParser.parseGetPlanResult(o) },
                "parseChangesetDescriptors" to { AhpParser.parseChangesetDescriptors(arr) },
                "parseChangesetSnapshot" to { AhpParser.parseChangesetSnapshot("ahp-changeset:/c", "", o) },
                "reduceChangesetAction" to {
                    AhpParser.reduceChangesetAction(ChangesetViewerState(), JsonObject(o + ("type" to JsonPrimitive(
                        listOf("changeset/contentChanged", "changeset/fileSet", "changeset/fileRemoved", "changeset/filesReviewChanged",
                            "changeset/operationsChanged", "changeset/operationStatusChanged", "changeset/statusChanged", "changeset/cleared")[rnd.nextInt(8)]
                    ))))
                },
                "parseListProjectsResult" to { AhpParser.parseListProjectsResult(if (rnd.nextBoolean()) o else arr) },
                "parseResourceListResult" to { AhpParser.parseResourceListResult(o) },
                "parseCompletionsResult" to { AhpParser.parseCompletionsResult(o) },
                "parseActiveClients" to { AhpParser.parseActiveClients(arr) },
                "parseActiveSessionUris" to { AhpParser.parseActiveSessionUris(arr) },
                "parseBackgroundTasksResult" to { AhpParser.parseBackgroundTasksResult(o) },
                "parseAutopilotObjectiveResult" to { AhpParser.parseAutopilotObjectiveResult(o) },
                "parseReadPendingMessagesResult" to { AhpParser.parseReadPendingMessagesResult(o) },
                "parseChatDraftText" to { AhpParser.parseChatDraftText(o) },
                "parseInputRequest" to { AhpParser.parseInputRequest(o) },
                "computeSimpleUnifiedDiff" to {
                    val a = List(rnd.nextInt(700)) { "l${rnd.nextInt(5)}" }.joinToString("\n")
                    val b = List(rnd.nextInt(700)) { "l${rnd.nextInt(5)}" }.joinToString("\n")
                    AhpParser.computeSimpleUnifiedDiff(a.takeIf { rnd.nextInt(5) != 0 }, b.takeIf { rnd.nextInt(5) != 0 }, "f")
                }
            )
            for ((name, call) in checks) {
                runCatching(call).exceptionOrNull()?.let { e ->
                    failures += "seed $seed $name: $e at ${e.stackTrace.firstOrNull { it.className.contains("pilot.") }} on $o"
                }
            }
        }
        assertTrue("${failures.size} failures:\n" + failures.take(8).joinToString("\n") { it.take(600) }, failures.isEmpty())
    }

    private fun apiAnswering(body: String) = CmcApiClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
    )

    /** One entry of another shape (a number, an object id) must not cost the whole list. */
    @Test
    fun cloudLists_skipEntriesTheyCannotRead() = runBlocking {
        val failures = ArrayList<String>()
        for (seed in 0L until seeds / 10) {
            val rnd = Random(seed)
            val good = listOf(
                """{"id":"t1","name":"Task","updated_at":"2026-01-01T00:00:00Z"}""",
                """{"id":"t2","archived_at":"2026-01-02T00:00:00Z"}"""
            )
            val bad = rnd.obj(1).toString()
            val entries = (good + bad).shuffled(rnd).joinToString(",")
            val calls = listOf<Pair<String, suspend () -> Any?>>(
                "listActiveTasksSummary" to { apiAnswering("""{"tasks":[$entries]}""").listActiveTasksSummary("tok") },
                "listArchivedTasks" to { apiAnswering("""{"tasks":[$entries]}""").listArchivedTasks("tok") },
                "listPinnedTaskIds" to { apiAnswering("""{"items":[$entries]}""").listPinnedTaskIds("tok") }
            )
            for ((name, call) in calls) {
                try {
                    call()
                } catch (e: Throwable) {
                    failures += "seed $seed $name: $e at ${e.stackTrace.firstOrNull { it.className.contains("pilot.") }} with $bad"
                }
            }
        }
        assertTrue("${failures.size} failures:\n" + failures.take(8).joinToString("\n") { it.take(600) }, failures.isEmpty())
    }
}
