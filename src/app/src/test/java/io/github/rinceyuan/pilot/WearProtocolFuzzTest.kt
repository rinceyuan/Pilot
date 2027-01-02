package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ChatInputAnswerPayload
import io.github.rinceyuan.pilot.data.ChatInputOption
import io.github.rinceyuan.pilot.data.ChatInputQuestion
import io.github.rinceyuan.pilot.data.ChatInputRequest
import io.github.rinceyuan.pilot.data.answerInputRequestFromText
import io.github.rinceyuan.pilot.wear.BandAlertCoalescer
import io.github.rinceyuan.pilot.wear.WearProtocol
import io.github.rinceyuan.pilot.wear.WearProtocol.Incoming
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.PriorityQueue
import kotlin.random.Random

/**
 * Seeded property-based fuzzing of the phone <-> Xiaomi Band 8 Pro link: what the band sends (parse), what the phone
 * sends (list / session / page / result messages, their text clipping and Markdown stripping), the band's option
 * buttons mapped back to the answer, band notifications batched by [BandAlertCoalescer] under a fake clock, and the
 * band reader (index.ux requestPage / showPage, ported below) over a lossy, reordering Bluetooth link.
 *
 * WFUZZ_SEEDS=n runs n seeds per property (default 500); WFUZZ_ONLY=s runs seed s only.
 */
class WearProtocolFuzzTest {

    private fun seeds(default: Long = 500L): LongRange {
        System.getenv("WFUZZ_ONLY")?.toLongOrNull()?.let { return it..it }
        return 0L until (System.getenv("WFUZZ_SEEDS")?.toLongOrNull() ?: default)
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** What bridge.js hands its page: the `data` member of Pilot's `{"data": {...}}` frame. */
    private fun unwrap(bytes: ByteArray): JsonObject = json.parseToJsonElement(bytes.decodeToString()).jsonObject["data"]!!.jsonObject

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun lone(s: String): Int? {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return i
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c)) return i
            i++
        }
        return null
    }

    /** [sent]: decoded from the bytes sent, where a lone surrogate became "?" (the random texts have none). */
    private fun assertWhole(ctx: String, s: String, sent: Boolean = false) {
        lone(s)?.let { fail("$ctx: half a character (lone surrogate) at $it in ${s.take(80)}") }
        assertTrue("$ctx: replacement char in ${s.take(80)}", '\uFFFD' !in s && (!sent || '?' !in s))
    }

    // --- random text -------------------------------------------------------------------------------------------------

    private val words = listOf(
        "修复", "登录", "问题", "已推送", "测试通过", "缓存", "手环", "会话", "build", "the", "APK", "install", "config",
        "error", "value", "Gradle", "a", "I", "HANDOFF", "42", "3.14", "ok", "中文", "𠮷野家", "𝐀𝐁", "★", "→", "é"
    )
    private val ends = listOf("。", "！", "？", "；", ".", "!", "?", "", "", "，")
    // Code span contents: no backtick or newline, no sentence end (it would split a sentence in the test's check).
    private val codeAlphabet = listOf("a", "b", "x", "_", "__", "*", "**", "#", "|", "<br>", "<div>", "-", ".", "/", "init", "py", "kw", "0", "=")

    private fun codeSpan(rnd: Random): String {
        val s = buildString { repeat(1 + rnd.nextInt(6)) { append(codeAlphabet.random(rnd)) } }
        return s
    }

    private fun sentence(rnd: Random, codes: MutableList<String>?): String = buildString {
        repeat(1 + rnd.nextInt(8)) {
            when (rnd.nextInt(14)) {
                0 -> append("**").append(words.random(rnd)).append("**")
                1 -> append("[").append(words.random(rnd)).append("](https://x.y/").append(rnd.nextInt(9)).append(")")
                2 -> if (codes != null) codeSpan(rnd).let { codes += it; append('`').append(it).append('`') }
                3 -> append("🎉")
                4 -> append(" ")
                else -> append(words.random(rnd))
            }
            if (rnd.nextInt(3) == 0) append(' ')
        }
        append(ends.random(rnd))
    }

    private fun reply(rnd: Random, codes: MutableList<String>? = null): String = buildString {
        repeat(rnd.nextInt(12)) { p ->
            if (p > 0) append(if (rnd.nextBoolean()) "\n\n" else "\n")
            when (rnd.nextInt(10)) {
                0 -> append("- ")
                1 -> append("## ")
                2 -> append("> ")
                3 -> { append("```kotlin\nval x = 1\n```"); return@repeat }
                4 -> { append("| 项 | 状态 |\n|---|---|\n| a | b |"); return@repeat }
            }
            repeat(1 + rnd.nextInt(if (rnd.nextInt(4) == 0) 20 else 3)) { append(sentence(rnd, codes)) }
        }
    }

    private fun randomString(rnd: Random, max: Int): String = buildString {
        val pool = listOf("a", "Z", " ", "  ", "\n", "\t", "中", "文", "😀", "𠮷", "\"", "\\", "*", "_", "`", "#", "|", "é", "…", "·", "<br>")
        repeat(rnd.nextInt(max + 1)) { append(pool.random(rnd)) }
    }

    // --- index.ux wrap(), ported: the band's line breaking -------------------------------------------------------------

    private fun bandUnits(ch: Char): Double = when {
        ch.code >= 256 -> 1.0
        " iljtfr.,:;!|'()[]".indexOf(ch) >= 0 -> 0.32
        ch == 'm' || ch == 'w' -> 0.82
        ch == 'M' || ch == 'W' -> 0.88
        ch.code in 65..90 -> 0.66
        ch.code in 48..57 -> 0.56
        else -> 0.54
    }

    private fun bandWrap(text: String, units: Double): List<String> {
        val lines = ArrayList<String>()
        var cur = ""
        var w = 0.0
        for (ch in text) {
            if (ch == '\n') {
                if (cur.isNotEmpty()) lines.add(cur)
                cur = ""
                w = 0.0
                continue
            }
            if (ch == ' ' && cur.isEmpty()) continue
            val cw = bandUnits(ch)
            if (w + cw > units && cur.isNotEmpty()) {
                var carry = ""
                if (ch.code < 256 && ch != ' ') {
                    val sp = cur.lastIndexOf(' ')
                    val tail = if (sp >= 0) cur.substring(sp + 1) else ""
                    if (sp > 0 && tail.isNotEmpty() && tail.all { it.code < 256 && it != ' ' }) {
                        carry = tail
                        cur = cur.substring(0, sp)
                    }
                }
                lines.add(cur.trimEnd(' '))
                cur = carry
                w = carry.sumOf { bandUnits(it) }
            }
            cur += ch
            w += cw
        }
        if (cur.isNotEmpty()) lines.add(cur)
        return lines
    }

    // --- band -> phone -------------------------------------------------------------------------------------------------

    @Test
    fun bandMessages_parseAsSentInEveryWrapping_andNoInputCrashes() {
        for (seed in seeds()) {
            val rnd = Random(seed)
            val sid = listOf("s1", " s2 ", "会话-3", "x".repeat(40)).random(rnd)
            val rid = "r${rnd.nextInt(1000)}-${rnd.nextInt(9)}"
            val text = randomString(rnd, 30)
            val (obj, expected) = when (rnd.nextInt(8)) {
                0 -> buildJsonObject { put("t", "hello"); put("v", 1); put("ver", "1.0.${rnd.nextInt(40)}") } to null
                1 -> buildJsonObject { put("t", "open"); put("v", 1); put("sid", sid) } to Incoming.Open(sid.trim())
                2 -> buildJsonObject { put("t", "send"); put("v", 1); put("sid", sid); put("rid", rid); put("text", text); put("qid", "") } to
                    text.trim().take(WearProtocol.MAX_SEND_CHARS).takeIf { it.isNotEmpty() }?.let { Incoming.Send(sid.trim(), it, rid, "") }
                3 -> { val allow = rnd.nextBoolean(); buildJsonObject { put("t", "approve"); put("v", 1); put("sid", sid); put("rid", rid); put("allow", allow); put("tid", "tc") } to Incoming.Approve(sid.trim(), allow, rid, "tc") }
                4 -> buildJsonObject { put("t", "stop"); put("v", 1); put("sid", sid); put("rid", rid) } to Incoming.Stop(sid.trim(), rid)
                5 -> { val p = rnd.nextInt(-2, 6); buildJsonObject { put("t", "page"); put("v", 1); put("sid", sid); put("page", p) } to Incoming.ReplyPage(sid.trim(), p.coerceAtLeast(0)) }
                6 -> buildJsonObject { put("t", "list"); put("v", 1) } to Incoming.ListRequest
                else -> buildJsonObject { put("t", "ping"); put("v", 1) } to Incoming.Ping
            }
            val raw = obj.toString()
            val framed = when (rnd.nextInt(3)) {
                0 -> raw
                1 -> """{"data":$raw}"""
                else -> buildJsonObject { put("data", raw) }.toString()
            }
            val parsed = WearProtocol.parse(framed.encodeToByteArray())
            val ctx = "seed $seed $framed"
            if (obj.str("t") == "hello") assertTrue(ctx, parsed is Incoming.Hello) else assertEquals(ctx, expected, parsed)
            // Cut or corrupted on the way: never a crash.
            val bytes = framed.encodeToByteArray()
            repeat(5) {
                val broken = bytes.copyOf(rnd.nextInt(bytes.size + 1))
                if (broken.isNotEmpty() && rnd.nextBoolean()) broken[rnd.nextInt(broken.size)] = rnd.nextInt(256).toByte()
                runCatching { WearProtocol.parse(broken) }.onFailure { fail("$ctx: parse threw $it on ${broken.decodeToString()}") }
            }
        }
    }

    // --- phone -> band: texts ------------------------------------------------------------------------------------------

    @Test
    fun replyTexts_keepCodeWholeFitTheBandAndSurviveTheMessage() {
        for (seed in seeds()) {
            val rnd = Random(seed)
            val codes = ArrayList<String>()
            var text = reply(rnd, codes)
            // Often end on a short sentence quoting code: it is the list line, the conclusion and the snippet's end.
            val lastCode = if (rnd.nextBoolean()) codeSpan(rnd).also { codes += it; text += "\n\n改了 `$it`。" } else null
            val ctx = "seed $seed reply=${text.take(300)}"

            val plain = WearProtocol.plainMarkdown(text)
            assertWhole("$ctx plain", plain)
            for (c in codes) assertTrue("$ctx: inline code `$c` not kept as is in $plain", c in plain)

            val snippet = WearProtocol.tailSnippet(text)
            assertWhole("$ctx snippet", snippet.text)
            assertTrue("$ctx: snippet over budget ${snippet.text.length}", snippet.text.length <= WearProtocol.SNIPPET_BUDGET)
            val bandLines = bandWrap(snippet.text, WearProtocol.SNIPPET_LINE_UNITS)
            assertTrue("$ctx: band wraps the snippet into ${bandLines.size} lines (cuts its start)", bandLines.size <= WearProtocol.SNIPPET_MAX_LINES)
            assertEquals("$ctx: bandLines disagrees with the band", bandLines.size, WearProtocol.bandLines(snippet.text))
            val detail = WearProtocol.Detail(
                sid = "s", title = "t", host = null, live = true, connecting = false, running = false, attention = null,
                snippet = snippet.text, approvalTool = null, phrases = emptyList(), blockedReason = null, more = !snippet.complete
            )
            assertEquals("$ctx: the band shows another snippet than the phone measured", snippet.text, unwrap(WearProtocol.detailMessage(detail)).str("snippet"))

            val last = WearProtocol.lastSentence(text)
            assertWhole("$ctx last", last)
            assertTrue("$ctx: last line too long: $last", last.length <= WearProtocol.MAX_LAST_LINE_CHARS)
            val item = WearProtocol.ListItem("s", "t", null, running = false, attention = null, updatedMinutesAgo = 1, lastLine = last)
            val sentLast = (unwrap(WearProtocol.listMessage(listOf(item)))["items"] as JsonArray)[0].jsonObject.str("last")
            assertEquals("$ctx: list line changed on its way", last.takeIf { it.isNotBlank() }, sentLast)

            val conclusion = WearProtocol.conclusion(text)
            assertWhole("$ctx conclusion", conclusion)
            if (lastCode != null) {
                assertTrue("$ctx: list line lost code `$lastCode`: $last", lastCode in last)
                assertTrue("$ctx: conclusion lost code `$lastCode`: $conclusion", lastCode in conclusion)
                if (WearProtocol.plainMarkdown("改了 `$lastCode`。").length < 40) {
                    assertTrue("$ctx: snippet lost code `$lastCode`: ${snippet.text}", lastCode in snippet.text)
                }
            }

            for (keepEnd in listOf(true, false)) {
                val body = WearProtocol.notifyBody(conclusion + text, keepEnd)
                assertWhole("$ctx notify", body)
                assertTrue("$ctx: notify body ${body.length}", body.length <= WearProtocol.NOTIFY_BODY_CHARS)
            }

            val pages = WearProtocol.replyPages(text)
            val whole = WearProtocol.clip(text, Int.MAX_VALUE, keepLines = true)
            pages.forEachIndexed { i, page ->
                assertWhole("$ctx page $i", page)
                assertTrue("$ctx: page $i empty or long (${page.length})", page.isNotEmpty() && page.length <= WearProtocol.PAGE_CHARS)
                assertEquals("$ctx: page $i changed on its way", page, unwrap(WearProtocol.pageMessage("s", i, pages)).str("text"))
            }
            fun squash(s: String) = s.filterNot { it.isWhitespace() }
            assertEquals("$ctx: pages are not the whole reply", squash(whole), squash(pages.joinToString("")))
        }
    }

    @Test
    fun listAndDetailMessages_keepTheirLimitsForAnyText() {
        for (seed in seeds()) {
            val rnd = Random(seed)
            val ctx = "seed $seed"
            val items = List(rnd.nextInt(14)) {
                WearProtocol.ListItem(
                    sid = "s$it", title = randomString(rnd, 80), host = randomString(rnd, 20).takeIf { rnd.nextBoolean() },
                    running = rnd.nextBoolean(), attention = listOf(null, "input", "done").random(rnd),
                    updatedMinutesAgo = rnd.nextLong(0, 5000), pinned = rnd.nextBoolean(), offline = rnd.nextBoolean(),
                    step = randomString(rnd, 60).takeIf { rnd.nextBoolean() }, lastLine = randomString(rnd, 60).takeIf { rnd.nextBoolean() }
                )
            }
            val list = unwrap(WearProtocol.listMessage(items, focus = items.randomOrNull(rnd)?.sid))
            val rows = list["items"] as JsonArray
            assertEquals(ctx, minOf(items.size, WearProtocol.MAX_LIST_ITEMS), rows.size)
            rows.forEachIndexed { i, r ->
                val o = r.jsonObject
                assertEquals(ctx, items[i].sid, o.str("sid"))
                for ((key, max) in listOf("title" to WearProtocol.MAX_TITLE_CHARS, "host" to 12, "step" to WearProtocol.MAX_STEP_CHARS, "last" to WearProtocol.MAX_LAST_LINE_CHARS)) {
                    val v = o.str(key) ?: continue
                    assertWhole("$ctx row $i $key", v, sent = true)
                    assertTrue("$ctx row $i $key: ${v.length} > $max", v.length <= max)
                }
            }
            val d = WearProtocol.Detail(
                sid = "s", title = randomString(rnd, 80), host = randomString(rnd, 20), live = rnd.nextBoolean(),
                connecting = rnd.nextBoolean(), running = rnd.nextBoolean(), attention = null,
                snippet = WearProtocol.tailSnippet(randomString(rnd, 400)).text, approvalTool = randomString(rnd, 40),
                question = randomString(rnd, 120), phrases = List(rnd.nextInt(7)) { randomString(rnd, 30) },
                blockedReason = null, approvalDetail = randomString(rnd, 300), step = randomString(rnd, 90),
                steps = List(rnd.nextInt(4)) { randomString(rnd, 50) }, nextSid = "n", nextTitle = randomString(rnd, 30)
            )
            val o = unwrap(WearProtocol.detailMessage(d))
            for ((key, max) in listOf("title" to 40, "host" to 12, "snippet" to 240, "tool" to 24, "q" to 80, "td" to 160, "step" to 60)) {
                val v = o.str(key) ?: continue
                assertWhole("$ctx detail $key", v, sent = true)
                assertTrue("$ctx detail $key: ${v.length} > $max", v.length <= max)
            }
            (o["phrases"] as JsonArray).forEach { assertWhole("$ctx phrase", it.jsonPrimitive.content, sent = true) }
            (o["steps"] as? JsonArray)?.forEach { assertWhole("$ctx step", it.jsonPrimitive.content, sent = true) }
            assertWhole("$ctx next", o["next"]!!.jsonObject.str("title")!!, sent = true)
        }
    }

    // --- band buttons -> answer ----------------------------------------------------------------------------------------

    @Test
    fun bandButtons_eachSendWhatItShows() {
        val labelPool = listOf(
            "是", "否", "Yes", "No", "👍", "👎", "🎉", "1", "2", "3", "5", "10", "Rebuild", "Skip",
            "Use the existing config file", "Use the existing config directory", "Tests, lint", "Tests", "lint",
            "请继续按计划执行并在完成后运行全部测试", "请继续按计划执行并在完成后运行部分测试", "**粗体**", "粗体", "`a_b`", "  空格  "
        )
        for (seed in seeds()) {
            val rnd = Random(seed)
            val labels = labelPool.shuffled(rnd).take(2 + rnd.nextInt(4)).distinctBy { it.trim().lowercase() }
            val kind = listOf("single-select", "multi-select").random(rnd)
            val options = labels.mapIndexed { i, l -> ChatInputOption("o$i", l) }
            val request = ChatInputRequest(id = "r", questions = listOf(ChatInputQuestion(id = "q", kind = kind, options = options)))
            val phrases = options.map { it.label }
            val detail = WearProtocol.Detail(
                sid = "s", title = "t", host = null, live = true, connecting = false, running = true, attention = null,
                snippet = "", approvalTool = null, question = "选哪个？", phrases = phrases, blockedReason = null
            )
            val buttons = (unwrap(WearProtocol.detailMessage(detail))["phrases"] as JsonArray).map { it.jsonPrimitive.content }
            val ctx = "seed $seed $kind options=$labels buttons=$buttons"
            assertEquals("$ctx: two buttons look the same", buttons.size, buttons.distinct().size)
            buttons.forEach { assertTrue("$ctx: empty or long button '$it'", it.isNotBlank() && it.length <= WearProtocol.MAX_PHRASE_CHARS) }
            buttons.forEachIndexed { i, b ->
                // The band sends the label it shows; the phone maps it back to the option.
                val sent = WearProtocol.parse("""{"t":"send","sid":"s","rid":"r","qid":"r","text":${JsonPrimitive(b)}}""".encodeToByteArray()) as? Incoming.Send
                    ?: return@forEachIndexed fail("$ctx: button '$b' sends nothing the phone understands")
                val label = WearProtocol.phraseFor(phrases, sent.text) ?: sent.text
                val answer = answerInputRequestFromText(request, label)
                val want = options[i]
                val expected = if (kind == "single-select") ChatInputAnswerPayload.Selected(want.id) else ChatInputAnswerPayload.SelectedMany(listOf(want.id))
                assertEquals("$ctx: button '$b' answered", mapOf("q" to expected), answer)
            }
            // Quick phrases: a button sends the whole phrase, never its clipped label.
            val quick = labelPool.shuffled(rnd).take(1 + rnd.nextInt(4))
            val qb = WearProtocol.phraseButtons(quick)
            for ((b, phrase) in qb) assertEquals("seed $seed quick=$quick: button '$b' sends", phrase, WearProtocol.phraseFor(quick, b))
        }
    }

    // --- band notifications ----------------------------------------------------------------------------------------------

    private class Notification(val epoch: Int, val at: Long, val title: String, val body: String, val sid: String?, var ok: Boolean? = null)

    private class Offered(val i: Int, val epoch: Int, val at: Long, val sid: String?, val title: String, val body: String, val result: BandAlertCoalescer.Offer) {
        val accepted get() = result != BandAlertCoalescer.Offer.DUPLICATE
    }

    private fun stripHost(t: String) = t.replace(Regex("^\\[[^\\]]*]\\s*"), "")

    @Test
    fun bandAlerts_oneBuzzPerEvent_noneLost_noneStale() {
        val dedup = 30_000L
        val batch = 1_500L
        for (seed in seeds()) {
            val rnd = Random(seed)
            val c = BandAlertCoalescer(dedupMs = dedup)
            // Sessions on two hosts; untitled ones all read "Copilot 会话", and titles repeat across hosts.
            val sessions = List(2 + rnd.nextInt(4)) { i ->
                Triple("s$i", listOf("PC", "NAS").random(rnd), listOf("Copilot 会话", "修复登录", "发布").random(rnd))
            }
            val events = PriorityQueue<Triple<Long, Long, () -> Unit>>(compareBy<Triple<Long, Long, () -> Unit>> { it.first }.thenBy { it.second })
            var seq = 0L
            fun at(t: Long, f: () -> Unit) { events.add(Triple(t, seq++, f)) }
            val offers = ArrayList<Offered>()
            val notes = ArrayList<Notification>()
            val trace = StringBuilder()
            var now = 0L
            fun scheduleDrain(t: Long): Unit = at(t + batch) {
                val d = c.drain() ?: return@at
                val n = Notification(notes.size, now, d.title, d.body, d.sid)
                notes += n
                trace.append("@$now drain '${d.title}' / '${d.body.replace("\n", " | ")}'\n")
                val took = rnd.nextLong(0, 12_000)
                val ok = rnd.nextInt(4) != 0
                at(now + took) {
                    n.ok = ok
                    trace.append("@$now ${if (ok) "sent" else "FAILED"} '${d.title}'\n")
                    if (ok) c.sent(d) else if (c.notSent(d, now)) scheduleDrain(now)
                }
            }
            var t = 0L
            var prev: Offered? = null
            repeat(4 + rnd.nextInt(16)) {
                t += if (rnd.nextInt(3) == 0) rnd.nextLong(0, 800) else rnd.nextLong(0, 40_000)
                val p = prev
                val (sid, title, body) = if (p != null && rnd.nextInt(3) == 0) {
                    // The same alert again (e.g. once without the host name, before the host list loaded).
                    Triple(p.sid, if (rnd.nextBoolean()) stripHost(p.title) else p.title, p.body)
                } else {
                    val (id, host, name) = sessions.random(rnd)
                    val done = rnd.nextBoolean()
                    val kindTitle = (if (done) "已完成 · " else "待处理 · ") + name
                    val generic = if (done) "后台会话已完成运行 · 点击直达" else "宿主机上的 Copilot 会话正在等待你的审批或回复 · 点击直达"
                    Triple(id.takeIf { rnd.nextInt(10) != 0 }, "[$host] $kindTitle", if (rnd.nextBoolean()) generic else "结论 ${rnd.nextInt(3)}")
                }
                val offerAt = t
                at(offerAt) {
                    val r = c.offer(title, body, now, sid)
                    val o = Offered(offers.size, notes.size, now, sid, title, body, r)
                    offers += o
                    prev = o
                    trace.append("@$now offer #${o.i} sid=$sid '$title' / '$body' -> $r\n")
                    if (r == BandAlertCoalescer.Offer.QUEUED_FIRST) scheduleDrain(now)
                }
            }
            while (events.isNotEmpty()) {
                val (k, _, f) = events.poll()!!
                now = k
                f()
            }
            val ctx = "seed $seed\n$trace"
            assertEquals("$ctx: alerts left queued with no send scheduled", null, c.drain()?.title)

            fun compatible(a: String?, b: String?) = a == null || b == null || a == b
            fun key(o: Offered) = stripHost(o.title) + "\n" + o.body
            for (o in offers.filter { it.result == BandAlertCoalescer.Offer.DUPLICATE }) {
                // A repeat queued again after a failed send counts from then (up to a send's 12 s + the batch later).
                val twin = offers.any { it.i < o.i && key(it) == key(o) && compatible(it.sid, o.sid) && o.at - it.at < dedup + 12_000 + batch }
                assertTrue("$ctx: #${o.i} dropped as a duplicate of another session's alert", twin)
            }
            for (o in offers.filter { it.result == BandAlertCoalescer.Offer.QUEUED_FIRST }) {
                assertTrue("$ctx: #${o.i} started a second batch", offers.none { it.i < o.i && it.epoch == o.epoch && it.accepted })
            }
            for (n in notes) {
                val lines = if (n.title.endsWith("个会话有更新")) n.body.lines() else listOf(stripHost(n.title))
                if (n.title.endsWith("个会话有更新")) assertEquals("$ctx: '${n.title}' lists ${lines.size}", n.title.substringBefore(" ").toInt(), lines.size)
                // Alerts of one session batched together: only its latest goes out (待处理 then 已完成: 已完成 only).
                val window = offers.filter { it.epoch == n.epoch && it.accepted }
                for (s in window.mapNotNull { it.sid }.distinct()) {
                    val mine = window.filter { it.sid == s }
                    val latest = stripHost(mine.last().title)
                    for (old in mine.dropLast(1).map { stripHost(it.title) }.filter { it != latest }) {
                        // Another session's alert of that title (or its repeat queued again after a failed send).
                        if (offers.any { it.at <= n.at && it.sid != s && stripHost(it.title) == old }) continue
                        assertTrue("$ctx: '${n.title}' still shows $s's superseded '$old'", old !in lines)
                    }
                }
            }
            // Every alert reaches the band (or its own notification failed), unless a newer one of its session replaced it
            // (also a repeat held for a notification that then failed: it is queued again and replaces the older one).
            for (o in offers) {
                fun covers(n: Notification) = if (n.title.endsWith("个会话有更新")) stripHost(o.title) in n.body.lines()
                else stripHost(n.title) == stripHost(o.title) && n.body == o.body
                val delivered = notes.any { it.ok == true && covers(it) && it.at >= o.at - dedup && it.at <= o.at + 60_000 }
                val failedItself = notes.any { it.ok == false && covers(it) && it.at >= o.at && it.at <= o.at + 60_000 }
                fun replaced(a: Offered) = a.sid != null && offers.any { it.i > a.i && it.sid == a.sid && (it.epoch == a.epoch || !a.accepted) }
                // A repeat without a session id goes with the queued alert it repeats.
                val superseded = replaced(o) || !o.accepted && offers.any {
                    it.i < o.i && it.accepted && key(it) == key(o) && compatible(it.sid, o.sid) && o.at - it.at < dedup && replaced(it)
                }
                assertTrue("$ctx: #${o.i} '${o.title}' never reached the band", delivered || failedItself || superseded)
            }
        }
    }

    // --- band reader (index.ux openReader / turnPage / requestPage / showPage) ---------------------------------------

    /** index.ux's reader state, requestPage's numbering and showPage's guard, ported line by line. */
    private class BandReader {
        var page = 0
        var pages = 0
        var pendingPage = -1
        var pageReq = 0

        /** requestPage: the request's number, sent as `n`. */
        fun request(p: Int): Int {
            pendingPage = p
            pageReq += 1
            return pageReq
        }

        /** showPage: true when the message was taken. */
        fun showPage(msgPage: Int, msgPages: Int, msgN: Int?): Boolean {
            val page = msgPage
            if (msgN != null) {
                if (msgN != pageReq) return false
            } else if (pendingPage >= 0 && page != pendingPage && pendingPage < msgPages) return false
            pendingPage = -1
            this.page = msgPage
            this.pages = msgPages
            return true
        }
    }

    @Test
    fun bandReader_endsOnThePageLastAskedFor() {
        for (seed in seeds()) {
            val rnd = Random(seed)
            val replies = List(1 + rnd.nextInt(3)) { "第${it}版。" + "很长的一句话，说明了很多事情。".repeat(rnd.nextInt(0, 70)) }
            var reply = replies[0]
            val band = BandReader()
            val events = PriorityQueue<Triple<Long, Long, () -> Unit>>(compareBy<Triple<Long, Long, () -> Unit>> { it.first }.thenBy { it.second })
            var seq = 0L
            var now = 0L
            fun at(t: Long, f: () -> Unit) { events.add(Triple(t, seq++, f)) }
            val trace = StringBuilder()
            class Req(val n: Int, val page: Int)
            val requests = ArrayList<Req>()
            // Per request: the pages the phone served for it that reached the band.
            val arrived = HashMap<Int, MutableList<Int>>()
            fun link(f: () -> Unit) {
                if (rnd.nextInt(6) == 0) return
                at(now + rnd.nextLong(50, 4_000), f)
                if (rnd.nextInt(8) == 0) at(now + rnd.nextLong(50, 9_000), f)
            }
            fun requestPage(p: Int) {
                val req = Req(band.request(p), p)
                requests += req
                trace.append("@$now band asks page $p (#${req.n})\n")
                link {
                    val msg = WearProtocol.parse("""{"t":"page","v":1,"sid":"s","page":$p,"n":${req.n}}""".encodeToByteArray()) as Incoming.ReplyPage
                    val pages = WearProtocol.replyPages(reply)
                    // MainViewModel's ReplyPage handler.
                    val served = msg.page.coerceAtMost((pages.size - 1).coerceAtLeast(0))
                    val bytes = WearProtocol.pageMessage(msg.sid, served, pages, msg.n)
                    trace.append("@$now phone serves #${req.n} page $served/${pages.size}\n")
                    link {
                        val o = unwrap(bytes)
                        val page = o.str("page")!!.toInt()
                        val took = band.showPage(page, o.str("pages")!!.toInt(), o.str("n")?.toInt())
                        arrived.getOrPut(req.n) { ArrayList() } += page
                        trace.append("@$now band gets #${req.n} page $page -> ${if (took) "shown" else "ignored"}\n")
                    }
                }
            }
            requestPage(0)
            var t = 0L
            repeat(rnd.nextInt(8)) {
                t += rnd.nextLong(100, 6_000)
                at(t) {
                    val next = band.page + if (rnd.nextBoolean()) 1 else -1
                    if (next < 0 || (band.pages != 0 && next >= band.pages)) return@at
                    requestPage(next)
                }
                if (rnd.nextInt(4) == 0) at(t + rnd.nextLong(0, 3_000)) { reply = replies.random(rnd) }
            }
            while (events.isNotEmpty()) {
                val (k, _, f) = events.poll()!!
                now = k
                f()
            }
            val last = requests.last()
            val ctx = "seed $seed\n$trace"
            if (arrived[last.n].isNullOrEmpty()) continue
            // What the band shows is the answer to the page asked for last, whatever arrived after it.
            val served = arrived[last.n].orEmpty()
            assertTrue("$ctx: band ends on page ${band.page}, last asked for ${last.page} (served $served)", band.page in served)
        }
    }
}
