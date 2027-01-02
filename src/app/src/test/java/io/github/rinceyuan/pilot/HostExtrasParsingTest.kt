package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.AutomationsState
import io.github.rinceyuan.pilot.data.CreateSessionExtras
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.TerminalViewState
import io.github.rinceyuan.pilot.network.AhpExtrasParser
import io.github.rinceyuan.pilot.network.AhpParser
import io.github.rinceyuan.pilot.network.AhpRpcException
import io.github.rinceyuan.pilot.network.AhpTerminalParser
import io.github.rinceyuan.pilot.network.AhpWorkspaceParser
import io.github.rinceyuan.pilot.network.ResourceGrant
import io.github.rinceyuan.pilot.network.buildCreateSessionConfig
import io.github.rinceyuan.pilot.network.parseListProjectsResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostExtrasParsingTest {

    @Test
    fun mergeHostSessionState_laterHostReadingBeatsCloudIdle_laterCloudUpdateStillWins() {
        val merge = { c: String, at: String?, h: String, seen: Long? -> io.github.rinceyuan.pilot.ui.mergeHostSessionState(c, at, h, seen) }
        val hostReadAt = java.time.Instant.parse("2026-12-28T00:11:37Z").toEpochMilli()
        // Device: cloud flipped to idle when the reply ended (22:33), host still runs the turn when read at 00:11.
        assertEquals("in_progress", merge("idle", "2026-12-27T22:33:14.753392578Z", "in_progress", hostReadAt))
        // A cloud update after our host reading (e.g. the turn really ended) is newer.
        assertEquals("idle", merge("idle", "2026-12-28T00:12:00Z", "in_progress", hostReadAt))
        // No host reading time yet: keep the cloud state.
        assertEquals("idle", merge("idle", "2026-12-27T22:33:14Z", "in_progress", null))
        // Cloud-only task states defer to the host as before.
        assertEquals("in_progress", merge("queued", "2026-12-28T00:12:00Z", "in_progress", hostReadAt))
    }

    @Test
    fun replyFinished_onlyWhenLastPartIsTextAndNoToolIsUnsettled() {
        fun tool(status: io.github.rinceyuan.pilot.data.ToolCallStatus) =
            io.github.rinceyuan.pilot.data.ChatPart.ToolCall(id = "t", toolName = "powershell", displayName = "Run", status = status)
        val text = io.github.rinceyuan.pilot.data.ChatPart.Markdown(id = "m", content = "已启动，后台运行中")
        fun turn(vararg parts: io.github.rinceyuan.pilot.data.ChatPart) =
            io.github.rinceyuan.pilot.data.ChatTurn(id = "x", isActive = true, parts = parts.toList())

        assertTrue(AhpParser.isReplyFinished(turn(tool(io.github.rinceyuan.pilot.data.ToolCallStatus.COMPLETED), text)))
        assertFalse(AhpParser.isReplyFinished(turn(text, tool(io.github.rinceyuan.pilot.data.ToolCallStatus.COMPLETED))))
        assertFalse(AhpParser.isReplyFinished(turn(tool(io.github.rinceyuan.pilot.data.ToolCallStatus.RUNNING), text)))
        assertFalse(AhpParser.isReplyFinished(turn(tool(io.github.rinceyuan.pilot.data.ToolCallStatus.PENDING_CONFIRMATION), text)))
        assertFalse(AhpParser.isReplyFinished(turn(io.github.rinceyuan.pilot.data.ChatPart.Markdown(id = "m", content = " "))))
        assertFalse(AhpParser.isReplyFinished(turn()))
    }

    @Test
    fun hostListSessions_countsRunningChatAsInProgressWhenSessionBitSaysIdle() {
        // Device data: a turn waiting on an attached background shell reported session status 33 (idle|read)
        // while its chat stayed 8 (in progress).
        val res = Json.parseToJsonElement(
            """{"items":[{"resource":"ahp-session:/s1","title":"Copy","status":33,
                "chats":[{"resource":"ahp-chat:/c1","status":8}]},
              {"resource":"ahp-session:/s2","title":"Idle","status":33,
                "chats":[{"resource":"ahp-chat:/c2","status":33}]}]}"""
        ).jsonObject
        val env = EnvironmentInfo(id = "e", name = "NAS", kind = "user-local", status = "online")
        val sessions = AhpParser.parseHostListSessions(res, env).associateBy { it.id }
        assertEquals("in_progress", sessions["s1"]?.state)
        assertEquals("idle", sessions["s2"]?.state)
    }

    @Test
    fun hostListSessions_keepsArchivedOnlyWhenAsked() {
        val res = Json.parseToJsonElement(
            """{"items":[{"resource":"ahp-session:/live","title":"Live","status":33},
              {"resource":"ahp-session:/old","title":"Old","status":97}]}"""
        ).jsonObject
        val env = EnvironmentInfo(id = "e", name = "NAS", kind = "user-local", status = "online")
        assertEquals(listOf("live"), AhpParser.parseHostListSessions(res, env).map { it.id })
        val all = AhpParser.parseHostListSessions(res, env, includeArchived = true).associateBy { it.id }
        assertEquals("idle", all["live"]?.state)
        assertEquals("archived", all["old"]?.state)
    }

    @Test
    fun archivedSessionItems_joinHostSessionToItsArchivedTaskAndKeepLocallyHiddenOnes() {
        val nas = EnvironmentInfo(id = "nas", name = "Copilot CLI on NAS", kind = "user-local", status = "online")
        val tasks = listOf(
            io.github.rinceyuan.pilot.network.ArchivedTaskInfo(
                id = "t1", title = "任务 t1", archivedAt = "2026-12-30T10:00:00Z", updatedAt = null, environmentId = "nas"
            )
        )
        val cloud = listOf(io.github.rinceyuan.pilot.data.SessionSummary(id = "s1", name = "Fix build", taskId = "t1"))
        fun host(id: String, state: String) = io.github.rinceyuan.pilot.data.SessionSummary(
            id = id, name = id, state = state, environmentId = "nas", ahpResourceUri = "ahp-session:/$id"
        )
        val items = io.github.rinceyuan.pilot.ui.buildArchivedSessionItems(
            archivedTasks = tasks,
            cloudSessions = cloud,
            hostSessions = listOf(nas to listOf(host("s1", "archived"), host("s2", "idle"), host("s3", "idle"))),
            removedKeys = setOf("s2"),
            hostNameFor = { if (it == "nas") "NAS" else null }
        ).associateBy { it.key }
        assertEquals(setOf("task:t1", "host:nas:s2"), items.keys)
        val joined = items.getValue("task:t1")
        assertEquals("Fix build", joined.title)
        assertEquals("NAS · 云端任务", joined.source)
        assertTrue(joined.cloudArchived && joined.archivedOnHost)
        assertEquals(setOf("s1"), joined.sessionIds)
        val hidden = items.getValue("host:nas:s2")
        assertEquals("NAS · 仅本机隐藏", hidden.source)
        assertFalse(hidden.archivedOnHost)
        assertTrue(hidden.live)
        assertFalse(joined.live)
        // What is still live on a host comes first, ahead of a more recently archived cloud task.
        val ordered = io.github.rinceyuan.pilot.ui.buildArchivedSessionItems(
            archivedTasks = tasks,
            cloudSessions = cloud,
            hostSessions = listOf(nas to listOf(host("s1", "archived"), host("s2", "idle"), host("s4", "in_progress"))),
            removedKeys = setOf("s2", "s4"),
            hostNameFor = { null }
        ).map { it.key }
        assertEquals(listOf("host:nas:s4", "host:nas:s2", "task:t1"), ordered)
    }

    @Test
    fun hostListSessions_ignoresModifiedAtFarInTheFuture() {
        val res = Json.parseToJsonElement(
            """{"items":[{"resource":"ahp-session:/s1","title":"A","status":33,
                "createdAt":"2026-10-29T02:12:23Z","modifiedAt":"2099-03-01T04:04:14Z"},
              {"resource":"ahp-session:/s2","title":"B","status":33,
                "createdAt":"2026-10-29T02:12:23Z","modifiedAt":"2026-12-28T00:30:27Z"}]}"""
        ).jsonObject
        val env = EnvironmentInfo(id = "e", name = "PC", kind = "user-local", status = "online")
        val sessions = AhpParser.parseHostListSessions(res, env).associateBy { it.id }
        assertEquals("2026-10-29T02:12:23Z", sessions["s1"]?.lastUpdatedAt)
        assertEquals("2026-12-28T00:30:27Z", sessions["s2"]?.lastUpdatedAt)
    }

    @Test
    fun cloudHistoryGap_detectedWhenHostChangedLongAfterLastCloudTurn() {
        val history = listOf(
            io.github.rinceyuan.pilot.data.ChatTurn(id = "a", startedAt = "2026-12-28T01:06:52Z", durationMs = 158_000L)
        )
        // Device data: two later turns (03:19, 06:21) and ping (07:17) exist only on the host.
        assertTrue(io.github.rinceyuan.pilot.network.cloudHistoryMissesHostTurns(history, java.time.Instant.parse("2026-12-28T07:18:04Z")))
        // The host time is the end of the same last turn.
        assertFalse(io.github.rinceyuan.pilot.network.cloudHistoryMissesHostTurns(history, java.time.Instant.parse("2026-12-28T01:09:30Z")))
        assertFalse(io.github.rinceyuan.pilot.network.cloudHistoryMissesHostTurns(emptyList(), java.time.Instant.parse("2026-12-28T07:18:04Z")))
        assertFalse(io.github.rinceyuan.pilot.network.cloudHistoryMissesHostTurns(history, null))
    }

    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun createSessionConfig_planUsesHostApprovalEnumAndCarriesExtras() {
        assertEquals("manual", buildCreateSessionConfig("plan")["approvalMode"]?.jsonPrimitive?.content)

        val plain = buildCreateSessionConfig("interactive")
        assertNull(plain["target"])
        assertNull(plain["checkoutBranch"])
        assertNull(plain["imageGeneration"])

        val cfg = buildCreateSessionConfig(
            "interactive",
            CreateSessionExtras(checkoutBranch = "refs/heads/main", imageGeneration = true)
        )
        assertNull(cfg["target"])
        assertEquals("refs/heads/main", cfg["checkoutBranch"]?.jsonPrimitive?.content)
        assertEquals("true", cfg["imageGeneration"]?.jsonPrimitive?.content)

        val worktree = buildCreateSessionConfig(
            "interactive",
            CreateSessionExtras(target = "worktree", checkoutBranch = "refs/heads/main")
        )
        assertEquals("worktree", worktree["target"]?.jsonPrimitive?.content)
        assertNull(worktree["checkoutBranch"])
    }

    @Test
    fun permissionDenied_exposesGrantRequestOnlyForMinus32009() {
        val data = obj("""{"request":{"channel":"ahp-root://","uri":"file:///D:/repo","write":true}}""")
        assertEquals(
            ResourceGrant(uri = "file:///D:/repo", read = false, write = true),
            AhpRpcException(-32009, "denied", data).permissionRequest()
        )
        assertEquals(
            ResourceGrant(uri = "file:///D:/repo", read = true, write = false),
            AhpRpcException(-32009, "denied", obj("""{"request":{"uri":"file:///D:/repo"}}""")).permissionRequest()
        )
        assertNull(AhpRpcException(-32009, "denied", null).permissionRequest())
        assertNull(AhpRpcException(-32602, "invalid", data).permissionRequest())
        assertEquals("RPC -32009: denied", AhpRpcException(-32009, "denied", null).message)
    }

    @Test
    fun autoTiers_parsesHostPayloadById() {
        val info = AhpExtrasParser.parseAutoTiers(
            obj(
                """{"defaultTier":"balance","providerId":"copilot","tiers":[
                {"billing":{"promo":{"discountPercent":30.0,"message":"30% off","showBanner":true}},
                 "description":"Everyday","displayName":"Standard","fusionTier":"standard","id":"balance",
                 "status":{"enabled":true,"pickerVisible":true},"type":"auto"},
                {"displayName":"High","id":"hydrafusion","status":{"enabled":true,"pickerVisible":true},"type":"fusion"},
                {"displayName":"Fast","id":"fast","status":{"enabled":true,"pickerVisible":false},"type":"auto"}]}"""
            )
        )!!
        assertEquals("balance", info.defaultTier)
        assertEquals(listOf("balance", "hydrafusion", "fast"), info.tiers.map { it.id })
        assertEquals(listOf("auto", "fusion", "auto"), info.tiers.map { it.type })
        assertEquals(30, info.tiers[0].discountPercent)
        assertFalse(info.tiers[2].pickerVisible)
    }

    @Test
    fun branchCompletions_parseItems() {
        val items = AhpWorkspaceParser.parseConfigCompletions(
            obj(
                """{"items":[{"value":"refs/heads/main","label":"main","description":"Existing local branch"},
                {"value":"refs/remotes/origin/dev"}]}"""
            )
        )
        assertEquals(listOf("main", "refs/remotes/origin/dev"), items.map { it.label })
        assertEquals("refs/heads/main", items[0].value)
    }

    @Test
    fun terminal_stripsAnsiAndReducesDataAndExit() {
        assertEquals(
            "PS C:\\> dir\nok\n",
            AhpTerminalParser.toDisplayText("\u001B]0;title\u0007\u001B[32mPS C:\\>\u001B[0m dir\r\nok\r\n")
        )
        var view = TerminalViewState(uri = "ahp-terminal:/t1", output = "a")
        view = AhpTerminalParser.reduceTerminal(view, obj("""{"type":"terminal/data","data":"bc"}"""))
        assertEquals("abc", view.output)
        view = AhpTerminalParser.reduceTerminal(view, obj("""{"type":"terminal/exited","exitCode":3221225786}"""))
        assertFalse(view.running)
        // cmd after Ctrl+C: 0xC000013A, beyond Int.
        assertEquals(3221225786L, view.exitCode)
        view = AhpTerminalParser.reduceTerminal(view, obj("""{"type":"terminal/cleared"}"""))
        assertEquals("", view.output)
    }

    @Test
    fun terminalSnapshot_rendersCommandsAndClaim() {
        val view = AhpTerminalParser.parseTerminalSnapshot(
            "ahp-terminal:/t1",
            obj(
                """{"title":"pwsh","content":[{"type":"unclassified","value":"PS> ls\n"},
                {"type":"command","commandId":"c1","commandLine":"ls","output":"x\n","timestamp":1,"isComplete":true}],
                "lifecycle":{"status":"exited","exitCode":0},"claim":{"kind":"client","clientId":"me"}}"""
            ),
            "fallback"
        )
        assertEquals("pwsh", view.title)
        // The typed line is already in the stream: a command part adds only its output.
        assertEquals("PS> ls\nx\n", view.output)
        assertFalse(view.running)
        assertEquals("me", view.claimClientId)
    }

    @Test
    fun automations_parseEntryAndApplySetRemove() {
        val entry = obj(
            """{"resource":"ahp-automation:/a1","nextRunAt":"2026-12-25T01:00:00Z","runCount":2,"operations":["run","update"],
            "definition":{"title":"Daily","message":{"text":"check","origin":{"kind":"automation"}},"session":{},"enabled":false,
              "triggers":[{"id":"t","kind":"schedule","schedule":{"expression":"0 9 * * 1-5","timeZone":"Asia/Shanghai"}}]},
            "runs":[{"resource":"ahp-automation-run:/r1","automation":"ahp-automation:/a1","origin":{"kind":"manual"},
              "lifecycle":{"status":"completed","createdAt":"x","startedAt":"y","completedAt":"z"},"primarySession":"ahp-session:/s","sessionCount":1}]}"""
        )
        val parsed = AhpTerminalParser.parseAutomationEntry(entry)!!
        assertEquals("Daily", parsed.title)
        assertEquals("check", parsed.prompt)
        assertFalse(parsed.enabled)
        assertEquals("定时 0 9 * * 1-5", parsed.triggerSummary)
        assertEquals(setOf("run", "update"), parsed.operations)
        assertEquals("completed", parsed.runs.single().status)
        assertEquals("ahp-session:/s", parsed.runs.single().primarySession)

        var state = AutomationsState(subscribed = true, loading = true)
        state = AhpTerminalParser.reduceAutomations(state, obj("""{"type":"automation/set","automation":$entry}"""))
        assertEquals(1, state.entries.size)
        assertFalse(state.loading)
        state = AhpTerminalParser.reduceAutomations(state, obj("""{"type":"automation/set","automation":$entry}"""))
        assertEquals(1, state.entries.size)
        state = AhpTerminalParser.reduceAutomations(state, obj("""{"type":"automation/removed","resource":"ahp-automation:/a1"}"""))
        assertTrue(state.entries.isEmpty())
    }

    @Test
    fun hostListSessions_readsStatusBitmask() {
        val env = EnvironmentInfo(id = "env-1", name = "DevBox", kind = "user-local", status = "online")
        val sessions = AhpParser.parseHostListSessions(
            obj(
                """{"items":[
                {"resource":"ahp-session:/a","title":"busy+read","status":40,
                 "workingDirectories":["file:///C:/Users/dev/Pilot","file:///D:/other"]},
                {"resource":"ahp-session:/b","title":"idle unread","status":1},
                {"resource":"ahp-session:/c","title":"waiting for input","status":24},
                {"resource":"ahp-session:/d","title":"errored","status":2},
                {"resource":"ahp-session:/e","title":"archived on PC","status":97}]}"""
            ),
            env
        )
        assertEquals(listOf("a", "b", "c", "d"), sessions.map { it.id })
        assertEquals(listOf("in_progress", "idle", "in_progress", "idle"), sessions.map { it.state })
        assertEquals(true, sessions[0].hostIsRead)
        assertEquals(false, sessions[1].hostIsRead)
        assertEquals("C:/Users/dev/Pilot", sessions[0].workingDirectory)
    }

    @Test
    fun credentialPinFailure_detectedFromTurnErrorPayload() {
        val action = obj(
            """{"type":"chat/turnError","turnId":"t1","part":{"error":{"message":"could not pin session credentials to the turn starter"}}}"""
        )
        val msg = AhpExtrasParser.turnErrorMessage(action)
        assertEquals("could not pin session credentials to the turn starter", msg)
        assertTrue(AhpExtrasParser.isCredentialPinFailure(msg))
        assertTrue(AhpExtrasParser.isCredentialPinFailure("the message sponsor's credentials could no longer be resolved"))
        assertFalse(AhpExtrasParser.isCredentialPinFailure("The selected model is unavailable from the requested provider"))
        assertFalse(AhpExtrasParser.isCredentialPinFailure(null))
        assertTrue(AhpExtrasParser.isModelCatalogMiss(
            "internal error: copilot-sdk session.model.switchTo: RPC error -32603: Request session.model.switchTo failed " +
                "with message: The selected model is unavailable from the requested provider. Refresh the model list " +
                "and select an available provider/model pair."
        ))
        assertFalse(AhpExtrasParser.isModelCatalogMiss(msg))
        assertTrue(AhpExtrasParser.turnErrorHint("Execution failed: Model \"M365/claude-opus-5.5\" is not available.")
            ?.contains("M365/claude-opus-5.5") == true)
        assertTrue(AhpExtrasParser.turnErrorHint("Provider model 'M365/claude-opus-5.5' is not registered") != null)
        assertNull(AhpExtrasParser.turnErrorHint("Execution failed: Model \"gemini-4-neon\" is not available."))
        // A host-listed session whose data is gone fails archive this way; Pilot then only hides it locally.
        assertTrue(io.github.rinceyuan.pilot.network.isSessionNotFoundRpcError(
            "RPC -32603: internal error: copilot-sdk resume_session: session not found: c6954d3d-04eb-4e20-a776-7164bae143aa"
        ))
        val models = listOf("M365/claude-opus-5.5", "auto", "claude-opus-5.5", "gpt-6-sol")
            .map { io.github.rinceyuan.pilot.data.ModelOption(id = it, name = it) }
        assertEquals("claude-opus-5.5", AhpExtrasParser.cloudFallbackModel("M365/claude-opus-5.5", models)?.id)
        assertEquals("auto", AhpExtrasParser.cloudFallbackModel("GPU/Qwen4-35B", models)?.id)
        assertEquals("gpt-6-sol", AhpExtrasParser.cloudFallbackModel("GPU/x", models.filter { it.id == "gpt-6-sol" || '/' in it.id })?.id)
        assertNull(AhpExtrasParser.cloudFallbackModel("GPU/x", models.filter { '/' in it.id }))
        assertTrue(AhpExtrasParser.isModelCatalogMiss(
            "internal error: copilot-sdk set_model: RPC error -32603: Request session.model.switchTo failed " +
                "with message: Provider model 'M365/claude-opus-5.5' is not registered"
        ))
    }

    @Test
    fun sessionQuota_findsPremiumSnapshotInEitherShape() {
        val snake = AhpExtrasParser.parseSessionQuota(
            obj(
                """{"result":{"quota_reset_date":"2027-01-01","quota_snapshots":{
                "chat":{"unlimited":true},
                "premium_interactions":{"entitlement":300,"remaining":261,"percent_remaining":87.0,"unlimited":false,"overage_count":0}}}}"""
            )
        )!!
        assertEquals(87.0, snake.percentRemaining!!, 0.0)
        assertEquals(261.0, snake.remaining!!, 0.0)
        assertEquals("2027-01-01", snake.resetAt)
        assertEquals(
            "Premium 请求：剩余 87%（261/300） · 1/1 重置",
            io.github.rinceyuan.pilot.ui.chat.formatPremiumQuota(snake)
        )

        // Shape returned by CLI 1.0.129 for a token-based-billing account.
        val cli = AhpExtrasParser.parseSessionQuota(
            obj(
                """{"planTier":"enterprise","snapshots":{"premium_interactions":{"entitlementRequests":1000000.0,
                "hasQuota":true,"isUnlimitedEntitlement":false,"overage":0.0,"remainingPercentage":58.1,
                "tokenBasedBilling":true,"usedRequests":419000.0}}}"""
            )
        )!!
        assertEquals(58.1, cli.percentRemaining!!, 0.0)
        assertEquals(581000.0, cli.remaining!!, 0.0)
        assertEquals("账号 AI 点数额度：剩余 58%", io.github.rinceyuan.pilot.ui.chat.formatPremiumQuota(cli))

        val camel = AhpExtrasParser.parseSessionQuota(
            obj("""{"quotaSnapshots":{"premiumInteractions":{"percentRemaining":5,"unlimited":false}}}""")
        )!!
        assertEquals(5.0, camel.percentRemaining!!, 0.0)

        val unlimited = AhpExtrasParser.parseSessionQuota(obj("""{"premium_interactions":{"unlimited":true}}"""))!!
        assertEquals("Premium 请求：不限量", io.github.rinceyuan.pilot.ui.chat.formatPremiumQuota(unlimited))

        assertNull(AhpExtrasParser.parseSessionQuota(obj("""{"quota_snapshots":{"chat":{"remaining":10}}}""")))
    }

    @Test
    fun offlineHosts_onlyRecentUserLocalOnesAreShown() {
        val now = java.time.Instant.parse("2026-12-24T14:20:00Z").toEpochMilli()
        val envs = listOf(
            EnvironmentInfo(id = "a", kind = "user-local", status = "offline", lastHeartbeatAt = "2026-12-24T13:23:02.983998192Z"),
            EnvironmentInfo(id = "b", kind = "user-local", status = "online", lastHeartbeatAt = "2026-12-24T14:20:00Z"),
            EnvironmentInfo(id = "c", kind = "user-local", status = "offline", lastHeartbeatAt = "2026-11-01T00:00:00Z"),
            EnvironmentInfo(id = "d", kind = "managed-actions", status = "offline", lastHeartbeatAt = "2026-12-24T13:00:00Z"),
            EnvironmentInfo(id = "e", kind = "user-local", status = "offline", lastHeartbeatAt = null)
        )
        assertEquals(listOf("a"), io.github.rinceyuan.pilot.ui.MainUiState.recentlyOfflineHosts(envs, now).map { it.id })

        val shanghai = java.time.ZoneId.of("Asia/Shanghai")
        val today = java.time.LocalDate.now(shanghai)
        val todayIso = today.atTime(21, 23).atZone(shanghai).toInstant().toString()
        assertEquals("21:23", io.github.rinceyuan.pilot.ui.formatLastSeen(todayIso, shanghai))
        val earlier = today.minusDays(3).atTime(9, 5).atZone(shanghai)
        assertEquals("${earlier.monthValue}/${earlier.dayOfMonth} 09:05", io.github.rinceyuan.pilot.ui.formatLastSeen(earlier.toInstant().toString(), shanghai))
        assertNull(io.github.rinceyuan.pilot.ui.formatLastSeen("not a date", shanghai))
    }

    @Test
    fun groupSessionsByProject_groupsByDirectoryLeafIgnoringCase() {
        val groups = io.github.rinceyuan.pilot.ui.groupSessionsByProject(
            listOf(
                io.github.rinceyuan.pilot.data.SessionSummary(id = "1", workingDirectory = "C:\\work\\Pilot\\"),
                io.github.rinceyuan.pilot.data.SessionSummary(id = "2", workingDirectory = "c:/work/pilot"),
                io.github.rinceyuan.pilot.data.SessionSummary(id = "3", workingDirectory = null),
                io.github.rinceyuan.pilot.data.SessionSummary(id = "4", workingDirectory = "/srv/api")
            )
        )
        assertEquals(listOf("Pilot", "未知目录", "api"), groups.map { it.first })
        assertEquals(listOf("1", "2"), groups[0].second.map { it.id })
    }

    @Test
    fun listProjects_stripsWindowsExtendedLengthPrefix() {
        val projects = AhpParser.parseListProjectsResult(
            obj("""{"projects":[{"id":"p1","name":"Repo","path":"\\\\?\\C:\\work\\Repo"}]}""")
        )
        assertEquals("C:\\work\\Repo", projects.single().path)
    }

    @Test
    fun listProjects_keepsUncSharesAndPosixRoots() {
        val projects = AhpParser.parseListProjectsResult(
            obj("""{"projects":[{"id":"p1","path":"\\\\?\\UNC\\srv\\share\\repo"},{"id":"p2","path":"file:///home/u/p"}]}""")
        )
        assertEquals(listOf("\\\\srv\\share\\repo", "/home/u/p"), projects.map { it.path })
    }

    @Test
    fun terminal_detectsUnansweredCursorQuery() {
        assertEquals(2, AhpTerminalParser.cursorQueryCount("\u001B[6nabc\u001B[6n"))
        assertEquals(0, AhpTerminalParser.cursorQueryCount("plain"))
        // Split across two terminal/data chunks: counted once, with the chunk that completes it.
        assertEquals(0, AhpTerminalParser.cursorQueriesIn("PS> \u001B[6", precedingOutput = "x"))
        assertEquals(1, AhpTerminalParser.cursorQueriesIn("n", precedingOutput = "PS> \u001B[6"))
        assertEquals(1, AhpTerminalParser.cursorQueriesIn("\u001B[6n", precedingOutput = "abc\u001B[6n"))
        assertTrue(AhpTerminalParser.awaitsCursorReply("\u001B[6n"))
        assertFalse(AhpTerminalParser.awaitsCursorReply("\u001B[6nPS C:\\> "))
        assertEquals(
            "版权所有。\nC:\\Windows>",
            AhpTerminalParser.toDisplayText("\u001B[?25l版权所有。\u001B[7;1HC:\\Windows>\u001B[?25h")
        )
    }

    @Test
    fun modelSelection_ignoresTurnRejectedBeforeModelRan() {
        val ok = io.github.rinceyuan.pilot.data.ChatTurn(
            id = "t1", modelId = "gemini-4-neon", modelProviderId = "copilot", state = "complete",
            parts = listOf(io.github.rinceyuan.pilot.data.ChatPart.Markdown("p1", "done"))
        )
        val rejected = io.github.rinceyuan.pilot.data.ChatTurn(
            id = "t2", modelId = "auto", modelProviderId = "copilot", state = "error",
            parts = listOf(io.github.rinceyuan.pilot.data.ChatPart.Markdown("e", "model unavailable"))
        )
        val resolved = io.github.rinceyuan.pilot.network.resolveModelSelectionFromTurns(
            turns = listOf(ok, rejected),
            availableModels = emptyList(),
            fallbackModelId = null,
            fallbackEffort = null,
            fallbackContextTier = null,
            fallbackProviderId = null
        )
        assertEquals("gemini-4-neon", resolved.modelId)

        val ranThenFailed = rejected.copy(
            parts = listOf(io.github.rinceyuan.pilot.data.ChatPart.Reasoning("r", "thinking"), rejected.parts.single())
        )
        val resolved2 = io.github.rinceyuan.pilot.network.resolveModelSelectionFromTurns(
            listOf(ok, ranThenFailed), emptyList(), null, null, null, null
        )
        assertEquals("auto", resolved2.modelId)
    }

    @Test
    fun diffHeaderLineFlags_onlyMarksFileHeadersNotDashedContentLines() {
        val diff = listOf(
            "--- a/notes.md", "+++ b/notes.md", "@@ hunk @@", " a", "----", "+++counter", " b",
            "diff --git a/x b/x", "--- a/x", "+++ b/x", "@@ -1 +1 @@", "-old", "+new"
        )
        val flags = io.github.rinceyuan.pilot.ui.chat.diffHeaderLineFlags(diff)
        val headers = diff.indices.filter { flags[it] }
        org.junit.Assert.assertEquals(listOf(0, 1, 8, 9), headers)
    }

    @Test
    fun toolConfirmationOption_kindDecidesDenyAndFallbackKnowsSkip() {
        val opt = { id: String, label: String, kind: String -> io.github.rinceyuan.pilot.data.ToolConfirmationOption(id, label, kind) }
        org.junit.Assert.assertTrue(opt("skip", "Skip", "deny").isDeny)
        org.junit.Assert.assertTrue(opt("not-now", "Not Now", "").isDeny)
        org.junit.Assert.assertTrue(opt("x", "跳过", "").isDeny)
        org.junit.Assert.assertFalse(opt("approve-once", "Allow once", "approve").isDeny)
        // An explicit kind wins over a misleading id.
        org.junit.Assert.assertFalse(opt("cancel-and-retry", "Retry", "approve").isDeny)
        org.junit.Assert.assertFalse(opt("approve-for-session", "Allow for session", "").isDeny)
    }

    @Test
    fun historyProgressStream_reportsBytesAndStopsOnceCancelled() {
        val reported = mutableListOf<Long>()
        val job = kotlinx.coroutines.Job()
        val stream = io.github.rinceyuan.pilot.network.HistoryProgressInputStream(
            java.io.ByteArrayInputStream(ByteArray(600 * 1024)), job
        ) { reported += it }
        val buf = ByteArray(64 * 1024)
        repeat(5) { stream.read(buf, 0, buf.size) }
        assertEquals(listOf(256L * 1024), reported)

        job.cancel()
        val stopped = runCatching { stream.read(buf, 0, buf.size) }.exceptionOrNull()
        assertTrue(stopped is java.io.InterruptedIOException)
    }

    @Test
    fun cloudHistory_skipsTurnsTheHostRefused() {
        val raw = """
            {"events": [
              {"root_chat_uri": "ahp-chat:/c", "payload": {"data": {"channel": "ahp-chat:/c",
                "action": {"type": "chat/turnStarted", "turnId": "t1", "message": {"text": "first", "origin": {"kind": "user"}}}}}},
              {"root_chat_uri": "ahp-chat:/c", "payload": {"data": {"channel": "ahp-chat:/c",
                "action": {"type": "chat/turnStarted", "turnId": "t2", "message": {"text": "refused", "origin": {"kind": "user"}}},
                "rejectionReason": "chat/turnStarted rejected: turn 't1' is already active"}}}
            ]}
        """.trimIndent()

        val turns = io.github.rinceyuan.pilot.network.CmcApiClient.parseAhpHistoryEnvelope(raw)

        assertEquals(listOf("t1"), turns.map { it.id })
    }
}
