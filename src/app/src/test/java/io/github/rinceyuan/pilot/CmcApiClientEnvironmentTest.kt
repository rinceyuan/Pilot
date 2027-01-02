package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.CmcAuthException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class CmcApiClientEnvironmentTest {
    private val requests = CopyOnWriteArrayList<Request>()
    @Volatile private var deleteCode = 204
    @Volatile private var listedStatus = "offline"

    private val api = CmcApiClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests += req
            val (code, body) = if (req.method == "DELETE") {
                deleteCode to ""
            } else {
                200 to """[{"id":"gone","kind":"user-local","status":"$listedStatus","name":"Copilot CLI on mbp"},""" +
                    """{"id":"kept","kind":"user-local","status":"online","name":"Copilot CLI on BZA"}]"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
    )

    @Test
    fun deleteEnvironment_sendsDeleteAndHidesTheHostFromALaterList() = runBlocking {
        api.deleteEnvironment("tok", "gone")
        val req = requests.single()
        assertEquals("DELETE", req.method)
        assertEquals("/cmc_internal/api/agents/environments/gone", req.url.encodedPath)
        assertEquals("Bearer tok", req.header("Authorization"))
        // A list requested before the removal may still carry it.
        assertEquals(listOf("kept"), api.listEnvironments("tok").map { it.id })
        // Unless it is back online (re-registered).
        listedStatus = "online"
        assertEquals(listOf("gone", "kept"), api.listEnvironments("tok").map { it.id })
    }

    private fun apiAnswering(code: Int, body: String) = CmcApiClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
    )

    @Test
    fun malformedTasksOrPins_failInsteadOfReadingAsEmpty() = runBlocking {
        // Read as empty, the callers saved "no tasks" (hiding every cloud session) or "no pins".
        try {
            apiAnswering(200, """{"unexpected":true}""").listActiveTasksSummary("tok")
            fail("tasks without a list must fail")
        } catch (e: IllegalStateException) { }
        try {
            apiAnswering(200, "<html>busy</html>").listPinnedTaskIds("tok")
            fail("unreadable pins must fail")
        } catch (e: IllegalStateException) { }
        assertEquals(emptySet<String>(), apiAnswering(200, """{"items":[]}""").listPinnedTaskIds("tok"))
        // A successful object without the list (error body, renamed field): the pins, sessions and hosts were wiped.
        for (call in listOf<suspend () -> Any>(
            { apiAnswering(200, """{"message":"busy"}""").listPinnedTaskIds("tok") },
            { apiAnswering(200, """{"message":"busy"}""").listSessions("tok") },
            { apiAnswering(200, """{"message":"busy"}""").listEnvironments("tok") }
        )) {
            try {
                call()
                fail("an object without its list must fail")
            } catch (e: IllegalStateException) { }
        }
        assertEquals(0, apiAnswering(200, """{"sessions":[]}""").listSessions("tok").size)
    }

    @Test
    fun aTaskOrPinOfAnotherShape_isSkippedInsteadOfFailingTheList() = runBlocking {
        val tasks = """{"tasks":[{"id":{"n":1}},{"id":"t1"},{"id":"t2","archived_at":["x"]}]}"""
        assertEquals(setOf("t1", "t2"), apiAnswering(200, tasks).listActiveTasksSummary("tok").activeTaskIds)
        val pins = """{"items":[{"task":{"id":[1]}},{"task":{"id":"p1"}},{"task_id":{"x":1},"id":"p2"}]}"""
        assertEquals(setOf("p1", "p2"), apiAnswering(200, pins).listPinnedTaskIds("tok"))
    }

    @Test
    fun deleteTask_alreadyGoneCountsAsDeleted() = runBlocking {
        apiAnswering(404, """{"message":"Not Found"}""").deleteTask("tok", "t1")
        apiAnswering(404, """{"message":"Not Found"}""").unpinTask("tok", "t1")
    }

    @Test
    fun deleteEnvironment_alreadyGoneCountsAsRemoved() = runBlocking {
        deleteCode = 404
        api.deleteEnvironment("tok", "gone")
        assertEquals(listOf("kept"), api.listEnvironments("tok").map { it.id })
    }

    @Test
    fun deleteEnvironment_refusedIsReportedAndKeepsTheHost() = runBlocking {
        deleteCode = 403
        try {
            api.deleteEnvironment("tok", "gone")
            fail("expected a refusal")
        } catch (e: CmcAuthException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("权限不足"))
        }
        assertEquals(listOf("gone", "kept"), api.listEnvironments("tok").map { it.id })
    }

    @Test
    fun listArchivedTasks_asksForArchivedOnlyAndSkipsDeletedOrActive() = runBlocking {
        val seen = CopyOnWriteArrayList<Request>()
        val body = """[{"id":"a1","name":"Fix build","archived_at":"2026-12-30T10:00:00Z","environment_id":"nas"},""" +
            """{"id":"a2bcdefgh9","archived_at":"2026-12-31T10:00:00Z","deleted_at":null},""" +
            """{"id":"gone","name":"Gone","archived_at":"2026-12-29T10:00:00Z","deleted_at":"2026-12-30T00:00:00Z"},""" +
            """{"id":"live","name":"Live","archived_at":null}]"""
        val client = CmcApiClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                seen += chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("x")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build()
        )
        val tasks = client.listArchivedTasks("tok")
        assertEquals("true", seen.single().url.queryParameter("archived"))
        assertEquals(listOf("a2bcdefgh9", "a1"), tasks.map { it.id })
        assertEquals("任务 a2bcdefg", tasks[0].title)
        assertEquals("Fix build", tasks[1].title)
        assertEquals("nas", tasks[1].environmentId)
    }

    @Test
    fun recentlyRemovedHosts_reappearAfterTheHideWindow() {
        val removed = mutableMapOf("gone" to 0L)
        val envs = listOf(EnvironmentInfo(id = "gone", status = "offline"))
        assertEquals(emptyList<EnvironmentInfo>(), CmcApiClient.withoutRecentlyRemoved(envs, removed, 1_000L))
        val later = CmcApiClient.REMOVED_ENVIRONMENT_HIDE_MS + 1
        assertEquals(envs, CmcApiClient.withoutRecentlyRemoved(envs, removed, later))
        assertTrue("expired entry dropped", removed.isEmpty())
    }
}
