package io.github.rinceyuan.pilot.network

import io.github.rinceyuan.pilot.data.AutomationInfo
import io.github.rinceyuan.pilot.data.AutomationRunInfo
import io.github.rinceyuan.pilot.data.AutomationsState
import io.github.rinceyuan.pilot.data.TerminalInfo
import io.github.rinceyuan.pilot.data.TerminalViewState
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/*
 * AHP terminal channels (`ahp-terminal:`) and the automation catalogue (`ahp-automations://`).
 * Wire shapes follow AHP spec v1.1.0 (types/channels-terminal, types/channels-automation).
 */

const val AUTOMATIONS_CHANNEL = "ahp-automations://"
private const val MAX_TERMINAL_CHARS = 200_000

/** Routes actions for terminal / automation channels. Returns true when the action was consumed. */
internal fun AhpSessionClient.handleExtraChannelAction(channel: String, action: JsonObject, serverSeq: Long? = null): Boolean {
    val type = action["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (io.github.rinceyuan.pilot.BuildConfig.DEV_TOOLS &&
        (channel.startsWith("ahp-terminal:") || channel.startsWith("ahp-automation") || type == "root/terminalsChanged")
    ) {
        // Terminal payloads are shell I/O and must not land in the exportable diagnostic log.
        val detail = if (channel.startsWith("ahp-terminal:")) "" else " ${action.toString().take(200)}"
        android.util.Log.d("AhpExtras", "action[$type] channel=$channel$detail")
    }
    if ((channel.startsWith("ahp-terminal:") || channel == AUTOMATIONS_CHANNEL) && bufferWhileSubscribing(channel, serverSeq, action)) {
        return true
    }
    when {
        type == "root/terminalsChanged" -> {
            val terminals = AhpTerminalParser.parseTerminalList(action["terminals"] as? JsonArray)
            _state.update { it.copy(hostTerminals = terminals) }
            return true
        }
        channel.startsWith("ahp-terminal:") -> {
            val internalSink = internalTerminalActionSinks[channel]
            if (internalSink != null) {
                internalSink(action)
            } else {
                applyTerminalAction(channel, action)
            }
            return true
        }
        channel == AUTOMATIONS_CHANNEL -> {
            // Sheet closed: an action still in flight from the dropped subscription showed up in the next sheet's list
            // (possibly another host's) until its snapshot replaced it.
            if (automationsWanted) {
                _state.update { s -> s.copy(automations = AhpTerminalParser.reduceAutomations(s.automations, action)) }
            }
            return true
        }
        channel.startsWith("ahp-automation-run:") || channel.startsWith("ahp-resource-watch:") -> return true
    }
    return false
}

private fun AhpSessionClient.applyTerminalAction(channel: String, action: JsonObject) {
    val type = action["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val outputBefore = _state.value.terminalView.takeIf { it.uri == channel }?.output.orEmpty()
    _state.update { s ->
        if (s.terminalView.uri != channel) s
        else s.copy(terminalView = AhpTerminalParser.reduceTerminal(s.terminalView, action))
    }
    val view = _state.value.terminalView
    if (type == "terminal/data" && view.uri == channel && view.canInput) {
        val queries = AhpTerminalParser.cursorQueriesIn(action["data"]?.jsonPrimitive?.contentOrNull.orEmpty(), outputBefore)
        repeat(queries) { answerCursorQuery(channel) }
    }
    if (type == "terminal/titleChanged") settlePendingCmdCwd(channel, action["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
}

/** The shell announced its [title]: a cmd.exe one gets the pending `cd /d`, any other drops it. */
private fun AhpSessionClient.settlePendingCmdCwd(channel: String, title: String) {
    val view = _state.value.terminalView
    if (view.uri != channel || view.pendingCmdCwd == null) return
    val safeCwd = view.pendingCmdCwd.takeIf { cwd ->
        cwd.isNotBlank() && cwd.none { it == '"' || it == '\r' || it == '\n' || it < ' ' }
    }
    if (view.canInput && safeCwd != null && title.endsWith("cmd.exe", ignoreCase = true)) {
        dispatchClientAction(channel, "terminal/input") { put("data", "cd /d \"$safeCwd\"\r") }
    }
    _state.update { s ->
        if (s.terminalView.uri == channel) s.copy(terminalView = s.terminalView.copy(pendingCmdCwd = null)) else s
    }
}

/*
 * `subscribe` completes on the socket thread, which keeps delivering frames before the caller applies the
 * snapshot. Actions for a channel whose snapshot is in flight are held here and replayed on top of it.
 */
internal fun AhpSessionClient.bufferWhileSubscribing(channel: String, serverSeq: Long?, action: JsonObject): Boolean {
    val buffer = pendingExtraActions[channel] ?: return false
    synchronized(buffer) {
        if (pendingExtraActions[channel] !== buffer) return false
        buffer.add(serverSeq to action)
        return true
    }
}

/**
 * Stops buffering [channel] and replays, in arrival order, the actions newer than the snapshot's [fromSeq].
 * [buffer] is the one this subscribe installed; it doubles as the call's ownership token.
 */
internal fun AhpSessionClient.flushBufferedActions(
    channel: String,
    buffer: MutableList<Pair<Long?, JsonObject>>,
    fromSeq: Long?,
    apply: (JsonObject) -> Unit
): Boolean {
    synchronized(buffer) {
        if (pendingExtraActions[channel] !== buffer) return false
        for ((seq, action) in buffer) {
            if (fromSeq == null || seq == null || seq > fromSeq) apply(action)
        }
        pendingExtraActions.remove(channel, buffer)
    }
    return true
}

/** Re-subscribes the terminal / automation channels an open sheet still shows (reconnect drops them). */
suspend fun AhpSessionClient.resubscribeExtraChannels() {
    wantedTerminal?.let { (uri, title) -> openTerminal(uri, title) }
    if (automationsWanted) openAutomations()
    // The changeset sheet lost its subscription with the socket: live file changes stopped reaching it.
    changesetWanted?.let { (sessionUri, uri, label) ->
        if (currentSessionUri == sessionUri && currentChangesetUri == null) openChangeset(uriOverride = uri, labelOverride = label)
    }
}

/** Re-reads the host terminal catalogue from the root snapshot. */
suspend fun AhpSessionClient.refreshHostTerminals() {
    val res = runCatchingKeepCancel {
        rpcCall("subscribe", buildJsonObject { put("channel", "ahp-root://") }, timeoutMs = 10_000).jsonObject
    }.getOrNull() ?: return
    val state = (res["snapshot"] as? JsonObject)?.get("state") as? JsonObject ?: return
    val terminals = AhpTerminalParser.parseTerminalList(state["terminals"] as? JsonArray)
    _state.update { it.copy(hostTerminals = terminals) }
}

suspend fun AhpSessionClient.openTerminal(uri: String, title: String = "", pendingCmdCwd: String? = null) {
    val previous = _state.value.terminalView.uri
    if (previous != null && previous != uri) closeTerminal()
    wantedTerminal = uri to title
    val selfId = currentClientId
    _state.update { it.copy(terminalView = TerminalViewState(uri = uri, title = title, selfClientId = selfId, pendingCmdCwd = pendingCmdCwd)) }
    val buffer = mutableListOf<Pair<Long?, JsonObject>>()
    pendingExtraActions[uri] = buffer
    val res = try {
        runCatchingKeepCancel {
            rpcCall("subscribe", buildJsonObject { put("channel", uri) }, timeoutMs = 15_000).jsonObject
        }
    } catch (ce: kotlinx.coroutines.CancellationException) {
        pendingExtraActions.remove(uri, buffer)
        throw ce
    }
    if (_state.value.terminalView.uri != uri) {
        pendingExtraActions.remove(uri, buffer)
        // Closed or switched while subscribing: drop the host-side subscription so output stops streaming.
        if (res.isSuccess) runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
        return
    }
    // A newer open of the same terminal (e.g. the post-reconnect re-subscribe) owns the view now.
    if (pendingExtraActions[uri] !== buffer) return
    _state.update { s ->
        if (s.terminalView.uri != uri) return@update s
        res.fold(
            onSuccess = { r ->
                val snap = (r["snapshot"] as? JsonObject)?.get("state") as? JsonObject
                s.copy(terminalView = AhpTerminalParser.parseTerminalSnapshot(uri, snap, title)
                    .copy(selfClientId = selfId, pendingCmdCwd = s.terminalView.pendingCmdCwd))
            },
            onFailure = { e -> s.copy(terminalView = s.terminalView.copy(error = e.message ?: "无法订阅终端")) }
        )
    }
    if (res.isFailure) {
        pendingExtraActions.remove(uri, buffer)
        return
    }
    val view = _state.value.terminalView
    // A shell still blocked on its startup cursor query (nothing printed after it) needs the reply now.
    var awaitingReply = view.uri == uri && view.running && view.canInput && AhpTerminalParser.awaitsCursorReply(view.output)
    val fromSeq = (res.getOrNull()?.get("snapshot") as? JsonObject)?.get("fromSeq")?.jsonPrimitive?.longOrNull
    val owned = flushBufferedActions(uri, buffer, fromSeq) { action ->
        // Replayed output either already answers its own queries or shows the shell moved past the old one.
        if (action["type"]?.jsonPrimitive?.contentOrNull == "terminal/data") awaitingReply = false
        applyTerminalAction(uri, action)
    }
    // An overlapping open may already have answered the same query; a second reply would be read as typed input.
    val recentlyAnswered = System.currentTimeMillis() - (lastCursorReplyMs[uri] ?: 0L) < 3_000L
    if (owned && awaitingReply && !recentlyAnswered) answerCursorQuery(uri)
    // cmd.exe set its title before the subscribe was answered: no titleChanged follows, the snapshot carries it.
    val shown = _state.value.terminalView
    if (owned && shown.uri == uri && shown.title.endsWith("cmd.exe", ignoreCase = true)) settlePendingCmdCwd(uri, shown.title)
}

/** Moves a terminal owned by another (e.g. stale) client to this client so it accepts our input. */
fun AhpSessionClient.takeOverTerminal(): Boolean {
    val view = _state.value.terminalView
    val uri = view.uri ?: return false
    val clientId = currentClientId ?: return false
    val sent = dispatchClientAction(uri, "terminal/claimed") {
        putJsonObject("claim") {
            put("kind", "client")
            put("clientId", clientId)
        }
    }
    if (!sent) return false
    claimBeforeTakeover = Triple(uri, view.claimKind, view.claimClientId)
    _state.update { s ->
        if (s.terminalView.uri != uri) s
        else s.copy(terminalView = s.terminalView.copy(claimKind = "client", claimClientId = clientId, selfClientId = clientId))
    }
    if (view.running && AhpTerminalParser.awaitsCursorReply(view.output)) answerCursorQuery(uri)
    return true
}

/**
 * ConPTY / PSReadLine send a cursor-position query (`ESC[6n`) and block until the terminal answers
 * `ESC[row;colR`. Real terminal emulators answer automatically; without it the shell never shows a prompt.
 */
internal fun AhpSessionClient.answerCursorQuery(channel: String) {
    lastCursorReplyMs[channel] = System.currentTimeMillis()
    dispatchClientAction(channel, "terminal/input") { put("data", "\u001B[1;1R") }
}

fun AhpSessionClient.closeTerminal() {
    // A session switch resets terminalView before the sheet is disposed; the host-side subscription (still
    // streaming output on the reused socket) is then only known from wantedTerminal.
    val wanted = wantedTerminal?.first
    wantedTerminal = null
    terminalOpenGeneration++
    val uri = _state.value.terminalView.uri ?: wanted ?: return
    pendingExtraActions.remove(uri)
    runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
    _state.update { it.copy(terminalView = TerminalViewState()) }
}

/**
 * Runs while the socket being parked is still current. The open terminal and the automations list belong to that
 * host; left subscribed, the parked socket keeps receiving (and acking) their output until it is closed.
 */
internal fun AhpSessionClient.releaseExtraChannelsForPark() {
    if (_state.value.terminalView.uri != null || wantedTerminal != null) closeTerminal()
    if (automationsWanted || _state.value.automations.subscribed) {
        pendingExtraActions.remove(AUTOMATIONS_CHANNEL)
        runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", AUTOMATIONS_CHANNEL) }) }
        // An open sheet (host chip switched) re-subscribes on the new host; the old host's entries must not stay
        // listed there with buttons that would send their addresses to the new host.
        _state.update { it.copy(automations = AutomationsState(loading = automationsWanted)) }
    }
}

/**
 * Fits the host PTY to the phone's terminal view (`terminal/resized`). Only shells this client owns
 * are resized: a Copilot-claimed shell keeps the geometry its agent is working with.
 */
fun AhpSessionClient.resizeTerminal(cols: Int, rows: Int): Boolean {
    lastTerminalSize = cols to rows
    val view = _state.value.terminalView
    val uri = view.uri ?: return false
    if (!view.running || !view.canInput) return false
    return dispatchClientAction(uri, "terminal/resized") {
        put("cols", cols)
        put("rows", rows)
    }
}

fun AhpSessionClient.sendTerminalInput(data: String): Boolean {
    val uri = _state.value.terminalView.uri ?: return false
    return dispatchClientAction(uri, "terminal/input") { put("data", data) }
}

/** Creates a client-claimed shell on the host (`createTerminal`) and opens it. */
suspend fun AhpSessionClient.createClientTerminal(cwdPath: String?) {
    val clientId = currentClientId ?: error("尚未连接宿主机")
    val uri = "ahp-terminal:/pilot-${UUID.randomUUID()}"
    val generation = terminalOpenGeneration
    try {
        rpcCall(
            "createTerminal",
            buildJsonObject {
                put("channel", uri)
                putJsonObject("claim") {
                    put("kind", "client")
                    put("clientId", clientId)
                }
                put("name", "Pilot")
                cwdPath?.takeIf { it.isNotBlank() }?.let { put("cwd", toFileUri(it)) }
                val (cols, rows) = lastTerminalSize ?: (100 to 32)
                put("cols", cols)
                put("rows", rows)
            },
            timeoutMs = 15_000
        )
    } catch (e: AhpRpcException) {
        throw e
    } catch (e: Throwable) {
        // Cancelled or unanswered: the host may still create the shell, which nobody would dispose (see the restart terminal).
        runCatching { rpcCall("disposeTerminal", buildJsonObject { put("channel", uri) }, timeoutMs = 10_000) }
        throw e
    }
    val winDir = cwdPath?.trim()?.takeIf { Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(it) }?.replace('/', '\\')
    if (terminalOpenGeneration != generation) {
        // The sheet closed while the shell was being created: opening it now would leave an orphan
        // subscription that every reconnect restores. Dispose the unused shell instead.
        runCatching { rpcCall("disposeTerminal", buildJsonObject { put("channel", uri) }, timeoutMs = 10_000) }
        return
    }
    openTerminal(uri, "Pilot 终端", pendingCmdCwd = winDir)
}

suspend fun AhpSessionClient.disposeTerminal(uri: String) {
    try {
        rpcCall("disposeTerminal", buildJsonObject { put("channel", uri) }, timeoutMs = 10_000)
    } catch (e: AhpRpcException) {
        // Client ids change on every full reconnect, so our own older shells are owned by a dead client.
        rpcCall(
            "extensions/forceDisposeTerminal",
            buildJsonObject {
                put("channel", uri)
                put("force", true)
                put("reason", "Mobile client closing a terminal it created on an earlier connection")
            },
            timeoutMs = 15_000
        )
    }
    if (_state.value.terminalView.uri == uri) {
        _state.update { it.copy(terminalView = it.terminalView.copy(running = false)) }
    }
}

// --- Automations ---

/** [expectedGeneration]: automationsOpenGeneration when the caller started (it may connect a host first). */
suspend fun AhpSessionClient.openAutomations(expectedGeneration: Long? = null) {
    if (expectedGeneration != null && expectedGeneration != automationsOpenGeneration) return
    automationsWanted = true
    _state.update { it.copy(automations = it.automations.copy(loading = true, error = null)) }
    val buffer = mutableListOf<Pair<Long?, JsonObject>>()
    pendingExtraActions[AUTOMATIONS_CHANNEL] = buffer
    val res = try {
        runCatchingKeepCancel {
            rpcCall("subscribe", buildJsonObject { put("channel", AUTOMATIONS_CHANNEL) }, timeoutMs = 15_000).jsonObject
        }
    } catch (ce: kotlinx.coroutines.CancellationException) {
        pendingExtraActions.remove(AUTOMATIONS_CHANNEL, buffer)
        throw ce
    }
    if (!automationsWanted) {
        pendingExtraActions.remove(AUTOMATIONS_CHANNEL, buffer)
        // Sheet closed while subscribing.
        if (res.isSuccess) runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", AUTOMATIONS_CHANNEL) }) }
        return
    }
    // Superseded by a newer open (sheet reopened or post-reconnect re-subscribe), which applies its own snapshot.
    if (pendingExtraActions[AUTOMATIONS_CHANNEL] !== buffer) return
    _state.update { s ->
        res.fold(
            onSuccess = { r ->
                val snap = (r["snapshot"] as? JsonObject)?.get("state") as? JsonObject
                val entries = AhpTerminalParser.parseAutomationEntries(snap?.get("entries") as? JsonArray)
                s.copy(automations = AutomationsState(subscribed = true, entries = entries))
            },
            onFailure = { e ->
                val unsupported = (e as? AhpRpcException)?.code == -32008 || (e as? AhpRpcException)?.code == -32601
                s.copy(
                    automations = s.automations.copy(
                        loading = false,
                        subscribed = false,
                        entries = emptyList(),
                        unsupported = unsupported,
                        error = if (unsupported) null else e.message ?: "无法加载自动化任务"
                    )
                )
            }
        )
    }
    val fromSeq = (res.getOrNull()?.get("snapshot") as? JsonObject)?.get("fromSeq")?.jsonPrimitive?.longOrNull
    if (res.isSuccess) {
        flushBufferedActions(AUTOMATIONS_CHANNEL, buffer, fromSeq) { action ->
            _state.update { s -> s.copy(automations = AhpTerminalParser.reduceAutomations(s.automations, action)) }
        }
    } else {
        pendingExtraActions.remove(AUTOMATIONS_CHANNEL, buffer)
    }
}

fun AhpSessionClient.closeAutomations() {
    val wasWanted = automationsWanted
    automationsWanted = false
    automationsOpenGeneration++
    pendingExtraActions.remove(AUTOMATIONS_CHANNEL)
    val current = _state.value.automations
    if (current.subscribed || (wasWanted && !current.unsupported)) {
        runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", AUTOMATIONS_CHANNEL) }) }
    }
    // Also after a failed open: late automation/set actions may have filled entries the next sheet would show.
    _state.update { it.copy(automations = AutomationsState()) }
}

suspend fun AhpSessionClient.runAutomationNow(automationUri: String) {
    rpcCall(
        "runAutomation",
        buildJsonObject {
            put("channel", AUTOMATIONS_CHANNEL)
            put("automation", automationUri)
            put("requestId", UUID.randomUUID().toString())
        },
        timeoutMs = 15_000
    )
}

suspend fun AhpSessionClient.fetchAutomationRuns(automationUri: String) {
    rpcCall(
        "fetchAutomationRuns",
        buildJsonObject {
            put("channel", AUTOMATIONS_CHANNEL)
            put("automation", automationUri)
        },
        timeoutMs = 15_000
    )
}

fun AhpSessionClient.setAutomationEnabled(automationUri: String, enabled: Boolean): Boolean =
    dispatchClientAction(AUTOMATIONS_CHANNEL, "automation/updateRequested") {
        put("resource", automationUri)
        putJsonObject("changes") { put("enabled", enabled) }
    }

fun AhpSessionClient.removeAutomation(automationUri: String): Boolean =
    dispatchClientAction(AUTOMATIONS_CHANNEL, "automation/removed") { put("resource", automationUri) }

/** Creates a scheduled automation that starts a new session in [workingDirectory] with [prompt]. */
fun AhpSessionClient.createScheduledAutomation(
    title: String,
    prompt: String,
    cronExpression: String,
    timeZone: String,
    workingDirectory: String?
): Boolean = dispatchClientAction(AUTOMATIONS_CHANNEL, "automation/createRequested") {
    put("resource", "ahp-automation:/${UUID.randomUUID()}")
    putJsonObject("definition") {
        put("title", title)
        putJsonObject("message") {
            put("text", prompt)
            putJsonObject("origin") { put("kind", "automation") }
        }
        putJsonObject("session") {
            workingDirectory?.takeIf { it.isNotBlank() }?.let { dir ->
                putJsonArray("workingDirectories") { add(toFileUri(dir)) }
            }
        }
        put("enabled", true)
        putJsonArray("triggers") {
            add(buildJsonObject {
                put("id", "schedule-1")
                put("kind", "schedule")
                putJsonObject("schedule") {
                    put("expression", cronExpression)
                    put("timeZone", timeZone)
                }
            })
        }
    }
}

private inline fun <T> runCatchingKeepCancel(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: kotlinx.coroutines.CancellationException) {
    throw ce
} catch (e: Exception) {
    Result.failure(e)
}

internal object AhpTerminalParser {
    // CSI parameter bytes are 0x30-0x3F: private modes (`ESC[>4;2m`, `ESC[=5u`, `ESC[<u`) and `:` sub-parameters
    // (`ESC[4:3m`) included.
    private val ansiCsi = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
    private val ansiOsc = Regex("\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)")
    /** DCS / SOS / PM / APC strings (e.g. `ESC P+q...ESC \` terminal capability queries), up to the string terminator. */
    private val ansiString = Regex("\u001B[PX^_][^\u001B]*\u001B\\\\")
    /** Remaining two-byte escapes, with intermediates: `ESC(B`, `ESC=`, `ESC7`/`ESC8`, `ESC M`, `ESC#8`. */
    private val ansiOther = Regex("\u001B[ -/]*[0-~]")

    /** Terminal bytes rendered as plain text: ANSI control sequences removed, CR/LF normalised. */
    private val cursorPosition = Regex("\u001B\\[\\d*(;\\d*)?[Hf]")

    fun toDisplayText(raw: String): String = raw
        .replace(ansiOsc, "")
        .replace(ansiString, "")
        // Full-screen redraws position the cursor instead of printing newlines; approximate with a line break.
        .replace(cursorPosition, "\n")
        .replace(ansiCsi, "")
        .replace(ansiOther, "")
        .replace("\r\n", "\n")
        .replace("\r", "")

    private const val CURSOR_QUERY = "\u001B[6n"

    fun cursorQueryCount(data: String): Int {
        var count = 0
        var i = data.indexOf(CURSOR_QUERY)
        while (i >= 0) {
            count++
            i = data.indexOf(CURSOR_QUERY, i + CURSOR_QUERY.length)
        }
        return count
    }

    /** Queries in [data], counting one split across the chunk boundary with [precedingOutput] (the shell waits for each reply). */
    fun cursorQueriesIn(data: String, precedingOutput: String): Int =
        cursorQueryCount(precedingOutput.takeLast(CURSOR_QUERY.length - 1) + data)

    /** True when the last thing the shell printed is an unanswered cursor query. */
    fun awaitsCursorReply(rawOutput: String): Boolean = rawOutput.trimEnd().endsWith(CURSOR_QUERY)

    fun parseTerminalList(arr: JsonArray?): List<TerminalInfo> = arr.orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val uri = o["resource"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val claim = o["claim"] as? JsonObject
        TerminalInfo(
            uri = uri,
            title = o["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: uri.substringAfterLast('/'),
            running = (o["lifecycle"] as? JsonObject)?.get("status")?.jsonPrimitive?.contentOrNull != "exited",
            ownedByClientId = claim?.get("clientId")?.jsonPrimitive?.contentOrNull
        )
    }

    fun parseTerminalSnapshot(uri: String, state: JsonObject?, fallbackTitle: String): TerminalViewState {
        if (state == null) return TerminalViewState(uri = uri, title = fallbackTitle)
        val content = (state["content"] as? JsonArray).orEmpty().joinToString("") { el ->
            val p = el as? JsonObject ?: return@joinToString ""
            when (p["type"]?.jsonPrimitive?.contentOrNull) {
                // The raw VT stream already holds the typed command line before the command part (spec:
                // `content.map(p => p.type === 'command' ? p.output : p.value).join('')`).
                "command" -> p["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
                else -> p["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }
        val lifecycle = state["lifecycle"] as? JsonObject
        val claim = state["claim"] as? JsonObject
        return TerminalViewState(
            uri = uri,
            title = state["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: fallbackTitle,
            output = content.takeLast(MAX_TERMINAL_CHARS),
            running = lifecycle?.get("status")?.jsonPrimitive?.contentOrNull != "exited",
            exitCode = lifecycle?.get("exitCode")?.jsonPrimitive?.longOrNull,
            claimKind = claim?.get("kind")?.jsonPrimitive?.contentOrNull,
            claimClientId = claim?.get("clientId")?.jsonPrimitive?.contentOrNull,
            isPty = state["isPty"]?.jsonPrimitive?.booleanOrNull ?: true
        )
    }

    fun reduceTerminal(view: TerminalViewState, action: JsonObject): TerminalViewState =
        when (action["type"]?.jsonPrimitive?.contentOrNull) {
            "terminal/data" -> {
                val data = action["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
                view.copy(output = (view.output + data).takeLast(MAX_TERMINAL_CHARS))
            }
            "terminal/cleared" -> view.copy(output = "")
            // Windows exit codes are DWORDs (Ctrl+C in cmd: 0xC000013A), beyond Int.
            "terminal/exited" -> view.copy(running = false, exitCode = action["exitCode"]?.jsonPrimitive?.longOrNull)
            "terminal/titleChanged" -> view.copy(title = action["title"]?.jsonPrimitive?.contentOrNull ?: view.title)
            "terminal/claimed" -> {
                val claim = action["claim"] as? JsonObject
                view.copy(
                    claimKind = claim?.get("kind")?.jsonPrimitive?.contentOrNull,
                    claimClientId = claim?.get("clientId")?.jsonPrimitive?.contentOrNull
                )
            }
            "terminal/commandExecuted" -> {
                val line = action["commandLine"]?.jsonPrimitive?.contentOrNull
                if (line.isNullOrBlank()) view else view
            }
            else -> view
        }

    fun parseAutomationEntries(arr: JsonArray?): List<AutomationInfo> =
        arr.orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseAutomationEntry) }

    fun parseAutomationEntry(o: JsonObject): AutomationInfo? {
        val uri = o["resource"]?.jsonPrimitive?.contentOrNull ?: return null
        val def = o["definition"] as? JsonObject
        val triggers = (def?.get("triggers") as? JsonArray).orEmpty().mapNotNull { t ->
            val tj = t as? JsonObject ?: return@mapNotNull null
            when (tj["kind"]?.jsonPrimitive?.contentOrNull) {
                "schedule" -> "定时 " + ((tj["schedule"] as? JsonObject)?.get("expression")?.jsonPrimitive?.contentOrNull ?: "")
                "oneTime" -> "单次 " + (tj["runAt"]?.jsonPrimitive?.contentOrNull ?: "")
                "event" -> "事件 " + (tj["title"]?.jsonPrimitive?.contentOrNull ?: "")
                else -> null
            }
        }
        val runs = (o["runs"] as? JsonArray).orEmpty().mapNotNull { r ->
            val rj = r as? JsonObject ?: return@mapNotNull null
            val lifecycle = rj["lifecycle"] as? JsonObject
            AutomationRunInfo(
                uri = rj["resource"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                status = lifecycle?.get("status")?.jsonPrimitive?.contentOrNull
                    ?: rj["status"]?.jsonPrimitive?.contentOrNull ?: "unknown",
                createdAt = lifecycle?.get("createdAt")?.jsonPrimitive?.contentOrNull,
                completedAt = lifecycle?.get("completedAt")?.jsonPrimitive?.contentOrNull,
                origin = (rj["origin"] as? JsonObject)?.get("kind")?.jsonPrimitive?.contentOrNull,
                primarySession = rj["primarySession"]?.jsonPrimitive?.contentOrNull
            )
        }
        return AutomationInfo(
            uri = uri,
            title = def?.get("title")?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: uri.substringAfterLast('/'),
            prompt = (def?.get("message") as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty(),
            enabled = def?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: true,
            nextRunAt = o["nextRunAt"]?.jsonPrimitive?.contentOrNull,
            runCount = o["runCount"]?.jsonPrimitive?.intOrNull,
            triggerSummary = triggers.joinToString("；"),
            operations = (o["operations"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet(),
            runs = runs
        )
    }

    fun reduceAutomations(state: AutomationsState, action: JsonObject): AutomationsState =
        when (action["type"]?.jsonPrimitive?.contentOrNull) {
            "automation/set" -> {
                val entry = (action["automation"] as? JsonObject)?.let(::parseAutomationEntry) ?: return state
                val idx = state.entries.indexOfFirst { it.uri == entry.uri }
                val next = if (idx >= 0) state.entries.toMutableList().apply { this[idx] = entry } else state.entries + entry
                state.copy(entries = next, loading = false)
            }
            "automation/removed" -> {
                val uri = action["resource"]?.jsonPrimitive?.contentOrNull ?: return state
                state.copy(entries = state.entries.filterNot { it.uri == uri })
            }
            else -> state
        }
}
