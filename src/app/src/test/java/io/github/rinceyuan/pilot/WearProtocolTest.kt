package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.wear.BandAppInstaller
import io.github.rinceyuan.pilot.wear.WearProtocol
import io.github.rinceyuan.pilot.wear.WearProtocol.Incoming
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearProtocolTest {
    private fun parse(s: String) = WearProtocol.parse(s.encodeToByteArray())
    private fun unwrap(bytes: ByteArray) = Json.parseToJsonElement(bytes.decodeToString()).jsonObject["data"]!!.jsonObject

    @Test
    fun parse_acceptsThePlainObjectAndBothWrappedForms() {
        val expected = Incoming.Send("s1", "继续", "r1")
        assertEquals(expected, parse("""{"t":"send","sid":"s1","text":"继续","rid":"r1"}"""))
        assertEquals(expected, parse("""{"data":{"t":"send","sid":"s1","text":"继续","rid":"r1"}}"""))
        assertEquals(expected, parse("""{"data":"{\"t\":\"send\",\"sid\":\"s1\",\"text\":\"继续\",\"rid\":\"r1\"}"}"""))
        assertEquals(Incoming.Hello(null), parse("""{"t":"hello","v":1}"""))
        assertEquals(Incoming.Hello("1.0.3"), parse("""{"data":{"t":"hello","v":1,"ver":"1.0.3"}}"""))
        assertEquals(Incoming.Ping, parse("""{"t":"ping","v":1}"""))
        assertEquals(Incoming.Debug("rx string t=list"), parse("""{"data":{"t":"dbg","v":1,"m":"rx string t=list"}}"""))
        assertEquals(Incoming.Approve("s1", false, "r2"), parse("""{"t":"approve","sid":"s1","allow":false,"rid":"r2"}"""))
    }

    @Test
    fun parse_keepsTheShownToolAndQuestion_apartFromAnOldBandThatSendsNone() {
        assertEquals(Incoming.Approve("s1", true, "r1", tid = "tc-1"), parse("""{"t":"approve","sid":"s1","allow":true,"rid":"r1","tid":"tc-1"}"""))
        // A 1.0.28 band showing no question sends qid "" (so a question that just came up is not answered unseen).
        assertEquals(Incoming.Send("s1", "继续", "r2", qid = ""), parse("""{"t":"send","sid":"s1","text":"继续","rid":"r2","qid":""}"""))
        assertEquals(null, (parse("""{"t":"send","sid":"s1","text":"继续","rid":"r2"}""") as Incoming.Send).qid)
    }

    @Test
    fun parse_rejectsIncompleteOrUnknownMessages() {
        assertNull(parse("not json"))
        assertNull(parse("""{"t":"send","sid":"s1","text":"  "}"""))
        assertNull(parse("""{"t":"approve","sid":"s1"}"""))
        assertNull(parse("""{"t":"open"}"""))
        assertNull(parse("""{"t":"format-disk"}"""))
        val long = parse("""{"t":"send","sid":"s1","text":"${"字".repeat(900)}"}""") as Incoming.Send
        assertEquals(WearProtocol.MAX_SEND_CHARS, long.text.length)
    }

    @Test
    fun replyPages_splitTheWholePlainReplyIntoBluetoothSizedPages() {
        assertEquals(Incoming.ReplyPage("s1", 2), parse("""{"data":{"t":"page","v":1,"sid":"s1","page":2}}"""))
        assertEquals(Incoming.ReplyPage("s1", 0), parse("""{"t":"page","sid":"s1","page":-3}"""))
        assertNull(parse("""{"t":"page","page":1}"""))

        val reply = "**开头**" + "字".repeat(WearProtocol.PAGE_CHARS * 2) + "结尾"
        val pages = WearProtocol.replyPages(reply)
        assertEquals(3, pages.size)
        assertTrue(pages[0].startsWith("开头") && pages[2].endsWith("结尾"))
        val obj = unwrap(WearProtocol.pageMessage("s1", 2, pages))
        assertEquals(3, obj["pages"]!!.jsonPrimitive.content.toInt())
        assertEquals(pages[2], obj["text"]!!.jsonPrimitive.content)
        assertTrue(WearProtocol.pageMessage("s1", 0, pages).size < 2_048)
    }

    @Test
    fun lastReplyText_skipsANotificationThatCameBackAsAReplyPart() {
        val notice = "<system_notification>\nShell command \"x\" (shellId: 9) has completed successfully.\n</system_notification>"
        val turns = listOf(
            ChatTurn(id = "t1", userText = "做吧", parts = listOf(ChatPart.Markdown("m1", "真正的结论"), ChatPart.Markdown("m2", notice)))
        )
        assertEquals("真正的结论", WearProtocol.lastReplyText(turns))
        assertEquals("你：继续", WearProtocol.lastReplyText(listOf(ChatTurn(id = "t2", userText = "$notice\n继续"))))
    }

    @Test
    fun detailMessage_keepsTheEndOfALongReplyAndFitsBluetooth() {
        val reply = "开头".repeat(400) + "```kotlin\nval x = 1\n```" + " **结论：已完成**"
        val turns = listOf(ChatTurn(id = "t1", userText = "做吧", parts = listOf(ChatPart.Markdown("m", reply))))
        val bytes = WearProtocol.detailMessage(
            WearProtocol.Detail(
                sid = "s1", title = "标题".repeat(50), host = "NAS", live = true, connecting = false, running = false,
                attention = null, snippet = WearProtocol.lastReplyText(turns), approvalTool = null,
                phrases = listOf("继续", "好", "可以", "再看看", "暂停"), blockedReason = null
            )
        )
        val obj = unwrap(bytes)
        val snippet = obj["snippet"]!!.jsonPrimitive.content
        assertTrue(snippet, snippet.endsWith("结论：已完成") && snippet.startsWith("…") && "[代码]" in snippet)
        assertEquals(WearProtocol.MAX_SNIPPET_CHARS, snippet.length)
        assertEquals(WearProtocol.MAX_TITLE_CHARS, obj["title"]!!.jsonPrimitive.content.length)
        assertEquals(WearProtocol.MAX_PHRASES, (obj["phrases"] as JsonArray).size)
        assertTrue("${bytes.size} bytes", bytes.size < 2_048)
    }

    @Test
    fun bandAppInstaller_readsTheRpkVersionAndComparesNumerically() {
        val rpk = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("app.js")); zip.write("x".toByteArray()); zip.closeEntry()
                zip.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
                zip.write("""{"package":"p","versionName":"1.0.10","versionCode":11}""".toByteArray()); zip.closeEntry()
            }
        }.toByteArray()
        assertEquals(BandAppInstaller.BundledApp("1.0.10", 11), BandAppInstaller.readManifest(rpk.inputStream()))
        assertTrue(BandAppInstaller.isOutdated("1.0.9", "1.0.10"))
        assertTrue(BandAppInstaller.isOutdated("1.0", "1.0.1"))
        assertFalse(BandAppInstaller.isOutdated("1.0.10", "1.0.10"))
        assertFalse(BandAppInstaller.isOutdated("1.1.0", "1.0.10"))
    }

    @Test
    fun listMessage_sendsAtMostTheListLimit() {
        val items = (1..20).map { WearProtocol.ListItem("s$it", "会话 $it", "PC", running = false, attention = null, updatedMinutesAgo = 3) }
        val obj = unwrap(WearProtocol.listMessage(items))
        assertEquals(WearProtocol.MAX_LIST_ITEMS, (obj["items"] as JsonArray).size)
    }
    @Test
    fun toolDetail_prefersTheCommandOrPathOverTheRawInput() {
        val shell = ChatPart.ToolCall(id = "a", toolName = "powershell", displayName = "powershell", input = """{"command":"git  push\n origin main","description":"Push"}""")
        assertEquals("git push origin main", WearProtocol.toolDetail(shell))
        val edit = ChatPart.ToolCall(id = "b", toolName = "edit", displayName = "edit", input = """{"path":"C:\\a.kt"}""")
        assertEquals("C:\\a.kt", WearProtocol.toolDetail(edit))
        val opaque = ChatPart.ToolCall(id = "c", toolName = "x", displayName = "x", input = """{"n":1}""", intention = "Doing x")
        assertEquals("Doing x", WearProtocol.toolDetail(opaque))
    }

    @Test
    fun lastSentence_keepsTheConclusion() {
        assertEquals("已推送。", WearProtocol.lastSentence("修好了列表。测试通过！已推送。"))
        assertEquals("ok", WearProtocol.lastSentence("ok"))
        assertEquals("已推送。", WearProtocol.lastSentence("✓ Task completed: 已推送。"))
    }

    @Test
    fun recentSteps_marksTheLastToolsAndSaysWhenItIsReplying() {
        fun tool(id: String, status: io.github.rinceyuan.pilot.data.ToolCallStatus) =
            ChatPart.ToolCall(id = id, toolName = "edit", displayName = "edit", input = """{"path":"$id.kt"}""", status = status)
        val done = io.github.rinceyuan.pilot.data.ToolCallStatus.COMPLETED
        val running = ChatTurn(id = "t", parts = listOf(tool("a", done), tool("b", done), tool("c", io.github.rinceyuan.pilot.data.ToolCallStatus.RUNNING)))
        assertEquals(listOf("√ 编辑：a.kt", "√ 编辑：b.kt", "→ 编辑：c.kt"), WearProtocol.recentSteps(running))
        val replying = ChatTurn(id = "t", parts = listOf(tool("a", done), tool("b", io.github.rinceyuan.pilot.data.ToolCallStatus.FAILED), ChatPart.Markdown("m", "好")))
        assertEquals(listOf("√ 编辑：a.kt", "× 编辑：b.kt", "→ 正在回复"), WearProtocol.recentSteps(replying))
        val cmd = ChatPart.ToolCall(id = "p", toolName = "powershell", displayName = "Running command",
            input = """{"command":"gradlew assembleLite","description":"Build the APK"}""", status = done)
        val view = ChatPart.ToolCall(id = "v", toolName = "view", displayName = "Viewing file",
            input = """{"path":"C:\\\\Users\\\\me\\\\index.ux"}""", status = done)
        assertEquals(listOf("√ 命令：Build the APK", "√ 查看：index.ux", "→ 思考中"),
            WearProtocol.recentSteps(ChatTurn(id = "t", parts = listOf(cmd, view))))
    }

    @Test
    fun tailSnippet_keepsWholeParagraphsOrWholeSentencesFromTheEnd() {
        val reply = "✓ Task completed: 第一段。\n\n- 甲\n- 乙\n\n**结论**：已推送。"
        assertEquals(WearProtocol.Snippet("第一段。\n· 甲\n· 乙\n结论：已推送。", true), WearProtocol.tailSnippet(reply))
        assertEquals(WearProtocol.Snippet("· 甲\n· 乙\n结论：已推送。", false), WearProtocol.tailSnippet(reply, budget = 15))
        val long = "很长的前文。".repeat(10) + "最后一句。"
        assertEquals(WearProtocol.Snippet("…很长的前文。最后一句。", false), WearProtocol.tailSnippet(long, budget = 12))
    }

    @Test
    fun conclusion_isTheLastParagraphWithoutTheTaskCompletedLabel() {
        val reply = "✓ Task completed: 修好了。\n\n**原因**：缓存太小。\n\n已推送 abc123，请更新手环。"
        assertEquals("原因：缓存太小。 已推送 abc123，请更新手环。", WearProtocol.conclusion(reply))
        assertEquals("已完成。", WearProtocol.conclusion("✓ Task completed: 已完成。"))
    }

    @Test
    fun plainMarkdown_dropsOnlyMarkup() {
        val md = "## 结果\n| 项 | 状态 |\n|---|:---:|\n| task_complete | ✅ 通过 |\n> 注意 a->b，见 #123 与 **2*3**\n- 第一条 🎉\n---\n[文档](https://x.y)"
        assertEquals(
            "结果\n项 · 状态\ntask_complete · √ 通过\n注意 a->b，见 #123 与 2*3\n· 第一条 \n文档",
            WearProtocol.plainMarkdown(md),
        )
        assertEquals("改 __init__.py 与 **kwargs，粗 和 斜", WearProtocol.plainMarkdown("改 `__init__.py` 与 `**kwargs`，__粗__ 和 *斜*"))
        assertEquals("a\nb c", WearProtocol.clip("a  \n\n b   c", 99, keepLines = true))
        assertEquals(listOf("项 · 状态\n甲 · 好"), WearProtocol.replyPages("| 项 | 状态 |\n|--|--|\n| 甲 | 好 |"))
    }

    @Test
    fun bandContent_fitsTheBandsLinesAndBreaksAtSentences() {
        assertEquals(2, WearProtocol.bandLines("一二三四五六七八九十一二三四"))
        assertEquals(2, WearProtocol.bandLines("a\n\nb"))
        assertEquals(1, WearProtocol.bandLines("Build the APK and install it"))
        assertEquals(2, WearProtocol.bandLines("Build the APK and install it on the phone"))

        // Twenty short list lines take twenty band lines though they are far under the character budget.
        val list = "前言。\n\n" + (1..20).joinToString("\n") { "- 第${it}项" } + "\n\n结论：完成。"
        val snippet = WearProtocol.tailSnippet(list)
        assertEquals(WearProtocol.Snippet("结论：完成。", false), snippet)
        val cjk = "很长的前文。".repeat(50) + "最后一句。"
        assertTrue(WearProtocol.bandLines(WearProtocol.tailSnippet(cjk).text) <= WearProtocol.SNIPPET_MAX_LINES)

        val pages = WearProtocol.replyPages("第一句话。".repeat(70))
        assertTrue(pages.all { it.endsWith("。") && it.length <= WearProtocol.PAGE_CHARS })
        assertEquals("第一句话。".repeat(70), pages.joinToString(""))

        val body = "开头的背景。".repeat(40) + "最终结论：已推送。"
        val end = WearProtocol.notifyBody(body, keepEnd = true)
        assertTrue(end.length <= WearProtocol.NOTIFY_BODY_CHARS && end.startsWith("…开头") && end.endsWith("最终结论：已推送。"))
        val start = WearProtocol.notifyBody("问题是什么？" + "补充说明。".repeat(60), keepEnd = false)
        assertTrue(start.length <= WearProtocol.NOTIFY_BODY_CHARS && start.startsWith("问题是什么？") && start.endsWith("。…"))
        assertEquals("短。", WearProtocol.notifyBody("短。", keepEnd = true))
    }
}
