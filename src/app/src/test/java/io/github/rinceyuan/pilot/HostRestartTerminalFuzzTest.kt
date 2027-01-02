package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.network.AhpHostRestart
import io.github.rinceyuan.pilot.network.AhpSessionClient
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.attachToSession
import io.github.rinceyuan.pilot.network.closeTerminal
import io.github.rinceyuan.pilot.network.createClientTerminal
import io.github.rinceyuan.pilot.network.triggerHostRestartViaTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Drives the host-restart terminal and the phone terminal sheet against [FakeAhpHost] with randomly chunked shell output. */
class HostRestartTerminalFuzzTest {

    private lateinit var host: FakeAhpHost
    private lateinit var client: AhpSessionClient

    @Before
    fun setUp() {
        host = FakeAhpHost("t")
        client = AhpSessionClient(host.httpClient(), CmcApiClient(host.httpClient()))
        runBlocking { withTimeout(25_000) { client.attachToSession("gh-token", host.env, host.sessionUri, "Fake session") } }
        assertEquals(ConnectionPhase.CONNECTED, client.state.value.phase)
    }

    @After
    fun tearDown() {
        runCatching { client.closeSocketInternal() }
        host.close()
    }

    private fun channelOf(params: JsonObject) = params["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
    private fun actionOf(params: JsonObject) = params["action"] as? JsonObject
    private fun typeOf(action: JsonObject?) = action?.get("type")?.jsonPrimitive?.contentOrNull
    private fun dataOf(action: JsonObject?) = action?.get("data")?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun data(text: String) = buildJsonObject { put("type", "terminal/data"); put("data", text) }
    private fun title(text: String) = buildJsonObject { put("type", "terminal/titleChanged"); put("title", text) }

    private fun chunks(rnd: Random, text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val cuts = (1 until text.length).shuffled(rnd).take(rnd.nextInt(0, minOf(text.length, 10))).sorted()
        return (listOf(0) + cuts + text.length).zipWithNext { a, b -> text.substring(a, b) }
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    private val noise = listOf("Windows PowerShell\r\n", "\u001B[?25l", "\u001B[?25h", "\u001B]0;C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe\u0007",
        "PS C:\\work> ", "\u001B[6n", "\u001B[6n", "版权所有\r\n", "\u001B[2J\u001B[m\u001B[H", "\r\n", "\u001B[32m")
    private val codes = listOf("no_live_owner", "unsupported_host_process", "exe_not_found", "remote_not_persisted", "worker_start_failed", "odd_code_9")

    private fun describe(r: Result<Unit>?) = when {
        r == null -> "pending"
        r.isSuccess -> "ok"
        else -> "err:" + r.exceptionOrNull()!!.message
    }

    @Test
    fun restartTerminal_answersEachCursorQueryOnceAndReadsTheMarkerHoweverTheOutputIsChunked() {
        val seeds = (System.getenv("RESTART_TERMINAL_SEEDS") ?: "40").toInt()
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val startup = buildString { repeat(rnd.nextInt(1, 5)) { append(noise.random(rnd)) } }
            val marker = if (rnd.nextInt(3) == 0) AhpHostRestart.DISPATCHED_MARKER else AhpHostRestart.ERROR_MARKER_PREFIX + codes.random(rnd)
            val afterCommand = buildString {
                append("powershell -NoProfile -ExecutionPolicy Bypass -Command \"...\"\r\n")
                repeat(rnd.nextInt(0, 3)) { append(noise.random(rnd)) }
                append(marker)
                if (rnd.nextBoolean()) append("\u001B[K")
                append("\r\n\r\nPS C:\\work> ")
            }
            val expected = describe(AhpHostRestart.parseMarkerOutcome(afterCommand))
            val queries = (startup + afterCommand).windowed(4).count { it == "\u001B[6n" }
            val replies = CopyOnWriteArrayList<String>()
            val startupBeforeAnswer = rnd.nextBoolean()
            fun emitAll(channel: String, text: String) = chunks(rnd, text).forEach { host.emit(channel, data(it)) }
            host.beforeAnswer = { method, params ->
                val channel = channelOf(params)
                if (method == "subscribe" && channel.startsWith("ahp-terminal:") && startupBeforeAnswer) emitAll(channel, startup)
                if (method == "dispatchAction" && channel.startsWith("ahp-terminal:") && typeOf(actionOf(params)) == "terminal/input") {
                    val input = dataOf(actionOf(params))
                    if (input == "\u001B[1;1R") replies += channel
                    if (input.startsWith("powershell ")) Thread { emitAll(channel, afterCommand) }.start()
                }
                false
            }
            host.afterAnswer = { method, params ->
                val channel = channelOf(params)
                if (method == "subscribe" && channel.startsWith("ahp-terminal:") && !startupBeforeAnswer) emitAll(channel, startup)
            }
            val result = runBlocking {
                withTimeout(40_000) { client.triggerHostRestartViaTerminal("sess-$seed-abcd", "C:\\work", "win32") }
            }
            val ctx = "seed=$seed startup=${startup.esc()} output=${afterCommand.esc()}"
            assertEquals(ctx, expected, describe(result))
            assertTrue("$ctx: ${replies.size} of $queries cursor queries answered", waitFor(3_000) { replies.size >= queries })
            Thread.sleep(50)
            assertEquals("$ctx: cursor replies", queries, replies.size)
        }
    }

    @Test
    fun cmdTerminalChangesToTheSessionDirectoryOnce_whenItsTitleCameWithTheSnapshotOrLater() {
        val cmdTitle = "C:\\WINDOWS\\system32\\cmd.exe"
        val expectedCd = "cd /d \"C:\\work\\proj\"\r"
        for (variant in 0 until 3) {
            val cds = CopyOnWriteArrayList<String>()
            host.terminalTitleAtSubscribe = if (variant == 0) cmdTitle else "Pilot"
            host.beforeAnswer = { method, params ->
                val channel = channelOf(params)
                if (method == "dispatchAction" && typeOf(actionOf(params)) == "terminal/input" && dataOf(actionOf(params)).startsWith("cd /d")) {
                    cds += dataOf(actionOf(params))
                }
                // The shell sets its title while the subscribe is in flight: the snapshot already carries it.
                if (method == "subscribe" && channel.startsWith("ahp-terminal:") && variant == 2) {
                    host.emit(channel, title(cmdTitle))
                    host.terminalTitleAtSubscribe = cmdTitle
                }
                false
            }
            host.afterAnswer = { method, params ->
                val channel = channelOf(params)
                if (method == "subscribe" && channel.startsWith("ahp-terminal:") && variant == 1) host.emit(channel, title(cmdTitle))
            }
            runBlocking { withTimeout(25_000) { client.createClientTerminal("C:\\work\\proj") } }
            val uri = client.state.value.terminalView.uri!!
            assertTrue("variant=$variant: cd sent (${cds.size})", waitFor(3_000) { cds.isNotEmpty() })
            // Later title changes (a command running, then the prompt again) must not repeat it.
            host.emit(uri, title("$cmdTitle - dir"))
            host.emit(uri, title(cmdTitle))
            Thread.sleep(200)
            assertEquals("variant=$variant", listOf(expectedCd), cds.toList())
            client.closeTerminal()
        }
    }

    @Test
    fun restartCancelledAtAnyPoint_leavesNoShellOrSubscriptionBehind() {
        val seeds = (System.getenv("RESTART_TERMINAL_SEEDS") ?: "40").toInt().coerceAtMost(25)
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val createDelay = rnd.nextLong(0, 400)
            val subscribeDelay = rnd.nextLong(0, 400)
            val cancelAfter = rnd.nextLong(0, 900)
            host.createdTerminals.clear()
            host.received.clear()
            host.beforeAnswer = null
            host.afterAnswer = null
            // The shell never prints a marker: the restart is still waiting when it is cancelled.
            host.answerDelay = { method, params ->
                when {
                    method == "createTerminal" -> createDelay
                    method == "subscribe" && channelOf(params).startsWith("ahp-terminal:") -> subscribeDelay
                    else -> null
                }
            }
            runBlocking {
                val job = launch(Dispatchers.Default) { client.triggerHostRestartViaTerminal("sess-$seed-abcd", "C:\\work", "win32") }
                delay(cancelAfter)
                job.cancelAndJoin()
            }
            val ctx = "seed=$seed create=${createDelay}ms subscribe=${subscribeDelay}ms cancel=${cancelAfter}ms"
            assertTrue("$ctx: output sinks left", client.internalTerminalActionSinks.isEmpty())
            assertTrue("$ctx: subscribe buffers left", client.pendingExtraActions.keys.none { it.contains("pilot-restart") })
            fun sent(method: String, channel: String) = host.received.any {
                it["method"]?.jsonPrimitive?.contentOrNull == method && (it["params"] as? JsonObject)?.let(::channelOf) == channel
            }
            for (channel in host.createdTerminals.keys) {
                assertTrue("$ctx: $channel created on the host but never disposed", waitFor(2_000) { sent("disposeTerminal", channel) })
                if (sent("subscribe", channel)) assertTrue("$ctx: $channel still subscribed", sent("unsubscribe", channel))
            }
        }
        host.answerDelay = null
    }

    @Test
    fun terminalSheetCreateCancelledWhileTheHostCreatesTheShell_disposesIt() {
        repeat(10) { seed ->
            val rnd = Random(seed)
            val createDelay = rnd.nextLong(300, 600)
            val cancelAfter = rnd.nextLong(100, createDelay - 100)
            host.createdTerminals.clear()
            host.received.clear()
            host.answerDelay = { method, _ -> if (method == "createTerminal") createDelay else null }
            runBlocking {
                val job = launch(Dispatchers.Default) { client.createClientTerminal("C:\\work") }
                delay(cancelAfter)
                job.cancelAndJoin()
            }
            val created = host.createdTerminals.keys.toList()
            val ctx = "seed=$seed create=${createDelay}ms cancel=${cancelAfter}ms created=$created"
            assertEquals("$ctx: the host created one shell", 1, created.size)
            for (channel in created) {
                assertTrue("$ctx: $channel never disposed", waitFor(2_000) {
                    host.received.any {
                        it["method"]?.jsonPrimitive?.contentOrNull == "disposeTerminal" &&
                            (it["params"] as? JsonObject)?.let(::channelOf) == channel
                    }
                })
            }
        }
        host.answerDelay = null
    }

    private fun String.esc() = replace("\u001B", "\\e").replace("\r", "\\r").replace("\n", "\\n")
}
