package io.github.rinceyuan.pilot.wear

import io.github.rinceyuan.pilot.data.ChatPart
import io.github.rinceyuan.pilot.data.ChatTurn
import io.github.rinceyuan.pilot.data.ToolCallStatus
import io.github.rinceyuan.pilot.network.AhpParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Messages between Pilot and its band app (wear/miband8pro), carried as UTF-8 JSON by the Xiaomi wearable SDK
 * (phone) and `@system.interconnect` (band). Every message has `t` (type) and `v` (protocol version). Bluetooth
 * carries about 1-2 KB per message comfortably, so texts are clipped and lists kept short.
 */
object WearProtocol {
    const val VERSION = 1
    const val MAX_LIST_ITEMS = 8
    const val MAX_TITLE_CHARS = 40
    const val MAX_SNIPPET_CHARS = 240
    const val MAX_PHRASES = 4
    const val MAX_PHRASE_CHARS = 16
    const val MAX_SEND_CHARS = 500
    /** One page of the full last reply (about 900 bytes of CJK text). */
    const val PAGE_CHARS = 300
    const val MAX_STEP_CHARS = 30
    const val MAX_LAST_LINE_CHARS = 40
    /** What the detail shows of a reply before 查看全文: at most this many characters and [SNIPPET_MAX_LINES] lines. */
    const val SNIPPET_BUDGET = MAX_SNIPPET_CHARS
    /** The band's MAX_SNIPPET_LINES and SNIPPET_UNITS (index.ux): more lines and it cut the start off mid-paragraph. */
    const val SNIPPET_MAX_LINES = 16
    const val SNIPPET_LINE_UNITS = 13.0
    /** What Mi Fitness takes of a band notification's body (WearBridge.notify). */
    const val NOTIFY_BODY_CHARS = 200

    /** Attention, most urgent first; the band sorts and colours by it. */
    const val ATTN_APPROVAL = "approval"
    const val ATTN_INPUT = "input"
    const val ATTN_DONE = "done"
    const val ALERT_DONE = "done"
    const val ALERT_WAIT = "wait"

    private val json = Json { ignoreUnknownKeys = true }

    sealed interface Incoming {
        /**
         * The band app opened (or came back to its list). [info]: its own diagnostics (page, module, listeners,
         * messages received), only logged.
         */
        data class Hello(val version: String?, val info: String? = null) : Incoming
        data object ListRequest : Incoming
        /** Pulled down on the band's list: reload the sessions, not only resend the list. */
        data object Refresh : Incoming
        /** The band app is still open (keeps updates coming); nothing else to do. */
        data object Ping : Incoming
        /** The band app is closing: stop treating it as open. */
        data object Bye : Incoming
        data class Open(val sid: String) : Incoming
        /**
         * [qid]: the question the band showed when this was sent ("" none), so an answer never goes to one it did not
         * show; null from a band app too old to say.
         */
        data class Send(val sid: String, val text: String, val rid: String, val qid: String? = null) : Incoming
        /** [tid]: the tool the band showed for approval; null from a band app too old to say. */
        data class Approve(val sid: String, val allow: Boolean, val rid: String, val tid: String? = null) : Incoming
        data class Stop(val sid: String, val rid: String) : Incoming
        /** Page [page] (0-based) of the session's full last reply; [n] numbers the request (band 1.0.31+), echoed back. */
        data class ReplyPage(val sid: String, val page: Int, val n: Int? = null) : Incoming
        /** A debug line from the band app (received data, JS errors), written to the diagnostics log. */
        data class Debug(val text: String) : Incoming
    }

    data class ListItem(
        val sid: String,
        val title: String,
        val host: String?,
        val running: Boolean,
        val attention: String?,
        val updatedMinutesAgo: Long?,
        val pinned: Boolean = false,
        /** Not drivable now (host offline or session closed); listed only because it is pinned. */
        val offline: Boolean = false,
        /** What a running turn is doing right now (see [currentStep]). */
        val step: String? = null,
        /** The last sentence of the last reply, for the list's second line (plain text from [lastSentence]). */
        val lastLine: String? = null
    )

    data class Detail(
        val sid: String,
        val title: String,
        val host: String?,
        /** Connected to this session right now: actions go through at once. */
        val live: Boolean,
        val connecting: Boolean,
        val running: Boolean,
        val attention: String?,
        /** Plain text from [tailSnippet] (sent as is: no second Markdown pass). */
        val snippet: String,
        val approvalTool: String?,
        /** A question Copilot is waiting on; [phrases] are then its choices when the band can answer it. */
        val question: String? = null,
        val phrases: List<String>,
        /** Why actions are unavailable, shown instead of them (e.g. the phone shows another chat). */
        val blockedReason: String?,
        /** The last reply is longer than [snippet]: the band can page through it (ReplyPage). */
        val more: Boolean = false,
        /** What the tool waiting for approval would do (command, path, …). */
        val approvalDetail: String? = null,
        /** Ids of the tool waiting for approval and of the question shown; the band echoes them with its action. */
        val approvalToolId: String? = null,
        val questionId: String? = null,
        /** The running turn's current step and how long it has run. */
        val step: String? = null,
        val runningSeconds: Long? = null,
        /** The running turn's last few steps, oldest first (see [recentSteps]). */
        val steps: List<String> = emptyList(),
        /** Another session waiting for an answer or approval, for the band's 下一个待办 button. */
        val nextSid: String? = null,
        val nextTitle: String? = null
    )

    /**
     * Decodes what the band sent. The interconnect layer delivers `send({ data })` either as that object's JSON or
     * wrapped in `{"data": ...}` (possibly as a JSON string), so all three are accepted. Null for anything else.
     */
    fun parse(bytes: ByteArray): Incoming? {
        var element: JsonElement = runCatching { json.parseToJsonElement(bytes.decodeToString()) }.getOrNull() ?: return null
        repeat(2) {
            val obj = element as? JsonObject
            if (obj != null && obj["t"] == null && obj["data"] != null) element = obj["data"]!!
            val prim = element as? JsonPrimitive
            if (prim != null && prim.isString) {
                element = runCatching { json.parseToJsonElement(prim.content) }.getOrNull() ?: return null
            }
        }
        val obj = element as? JsonObject ?: return null
        fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val sid = str("sid")
        val rid = str("rid")
        return when (str("t")) {
            "hello" -> Incoming.Hello(str("ver").take(20).ifEmpty { null }, str("i").take(80).ifEmpty { null })
            "list" -> Incoming.ListRequest
            "refresh" -> Incoming.Refresh
            "ping" -> Incoming.Ping
            "open" -> sid.takeIf { it.isNotEmpty() }?.let { Incoming.Open(it) }
            "send" -> {
                val text = takeWhole(str("text"), MAX_SEND_CHARS)
                val qid = if (obj.containsKey("qid")) str("qid") else null
                if (sid.isEmpty() || text.isEmpty()) null else Incoming.Send(sid, text, rid, qid)
            }
            "approve" -> {
                val allow = (obj["allow"] as? JsonPrimitive)?.booleanOrNull ?: return null
                val tid = if (obj.containsKey("tid")) str("tid") else null
                if (sid.isEmpty()) null else Incoming.Approve(sid, allow, rid, tid)
            }
            "stop" -> if (sid.isEmpty()) null else Incoming.Stop(sid, rid)
            "page" -> {
                val page = (obj["page"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                val n = (obj["n"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                if (sid.isEmpty()) null else Incoming.ReplyPage(sid, page.coerceAtLeast(0), n)
            }
            "dbg" -> Incoming.Debug(str("m").take(300))
            "bye" -> Incoming.Bye
            else -> null
        }
    }

    /** [focus]: the band app opens this session at once (it was just opened after a notification about it). */
    fun listMessage(items: List<ListItem>, focus: String? = null): ByteArray = frame {
        put("v", VERSION)
        put("t", "list")
        focus?.let { put("focus", it) }
        put("items", buildJsonArray {
            items.take(MAX_LIST_ITEMS).forEach { item ->
                add(buildJsonObject {
                    put("sid", item.sid)
                    put("title", clip(item.title, MAX_TITLE_CHARS))
                    item.host?.let { put("host", clip(it, 12)) }
                    put("run", item.running)
                    item.attention?.let { put("attn", it) }
                    item.updatedMinutesAgo?.let { put("ago", it) }
                    if (item.pinned) put("pin", true)
                    if (item.offline) put("off", true)
                    item.step?.takeIf { it.isNotBlank() }?.let { put("step", clip(it, MAX_STEP_CHARS)) }
                    item.lastLine?.takeIf { it.isNotBlank() }?.let { put("last", clipPlain(it, MAX_LAST_LINE_CHARS)) }
                })
            }
        })
    }

    fun detailMessage(d: Detail): ByteArray = frame {
        put("v", VERSION)
        put("t", "session")
        put("sid", d.sid)
        put("title", clip(d.title, MAX_TITLE_CHARS))
        d.host?.let { put("host", clip(it, 12)) }
        put("live", d.live)
        put("connecting", d.connecting)
        put("run", d.running)
        d.attention?.let { put("attn", it) }
        put("snippet", clipPlain(d.snippet, MAX_SNIPPET_CHARS, keepEnd = true, keepLines = true))
        d.approvalTool?.let { put("tool", clip(it, 24)) }
        d.approvalToolId?.let { put("tid", it) }
        d.question?.let { put("q", clip(it, 80)) }
        d.questionId?.let { put("qid", it) }
        put("phrases", buildJsonArray { phraseButtons(d.phrases).forEach { add(JsonPrimitive(it.first)) } })
        d.blockedReason?.let { put("blocked", it) }
        if (d.more) put("more", true)
        d.approvalDetail?.takeIf { it.isNotBlank() }?.let { put("td", clip(it, 160)) }
        d.step?.takeIf { it.isNotBlank() }?.let { put("step", clip(it, MAX_STEP_CHARS * 2)) }
        d.runningSeconds?.let { put("el", it) }
        if (d.steps.isNotEmpty()) put("steps", buildJsonArray { d.steps.forEach { add(JsonPrimitive(clip(it, MAX_STEP_CHARS))) } })
        if (d.nextSid != null) put("next", buildJsonObject {
            put("sid", d.nextSid)
            put("title", clip(d.nextTitle.orEmpty(), 12))
        })
    }

    /**
     * The band's buttons for [phrases] (at most [MAX_PHRASES]), each as (its label, the phrase it stands for). Labels
     * are distinct and never empty: options cut to the same start ("Use the existing…") were two identical buttons that
     * both answered the first, and an emoji-only one ("👍") an empty button whose tap the phone could not read.
     */
    internal fun phraseButtons(phrases: List<String>): List<Pair<String, String>> {
        val shown = phrases.filter { it.isNotBlank() }.distinct().take(MAX_PHRASES)
        val heads = shown.map { clip(it, MAX_PHRASE_CHARS) }
        val taken = HashSet<String>()
        return shown.mapIndexed { i, phrase ->
            val others = heads.filterIndexed { j, _ -> j != i }
            val short = clip(phrase, MAX_PHRASE_CHARS - 3).takeIf { it.isNotBlank() }?.let { "${i + 1}. $it" }
            val candidates = sequenceOf(heads[i], clip(phrase, MAX_PHRASE_CHARS, keepEnd = true), short) +
                generateSequence(1) { it + 1 }.map { n -> if (n == 1) "选项${i + 1}" else "选项${i + 1}-$n" }
            val label = candidates.first { it != null && it.isNotBlank() && it !in taken && it !in others }!!
            taken += label
            label to phrase
        }
    }

    /** The phrase of [phrases] whose band button says [text] (the band sends the label it showed). */
    fun phraseFor(phrases: List<String>, text: String): String? = phraseButtons(phrases).firstOrNull { it.first == text }?.second

    /** Another session finished ([ALERT_DONE]) or started waiting for you ([ALERT_WAIT]) while the band app is open. */
    fun alertMessage(sid: String, title: String, kind: String): ByteArray = frame {
        put("v", VERSION)
        put("t", "alert")
        put("sid", sid)
        put("title", clip(title, 16))
        put("kind", kind)
    }

    /**
     * The full last reply as plain text in pages of at most [PAGE_CHARS], each ending at a line or sentence end (else
     * a space) when one is in its second half: a flat 300-character cut split words and sentences across pages.
     */
    fun replyPages(reply: String): List<String> {
        // Line breaks kept: the band wraps them, and a page of list items read as one run-on line.
        var rest = clip(reply, Int.MAX_VALUE, keepLines = true)
        val pages = ArrayList<String>()
        while (rest.length > PAGE_CHARS) {
            val cut = pageBreak(rest)
            pages.add(rest.substring(0, cut).trimEnd())
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty()) pages.add(rest)
        return pages
    }

    private fun pageBreak(text: String): Int {
        val window = text.substring(0, PAGE_CHARS)
        val min = PAGE_CHARS / 2
        window.lastIndexOf('\n').takeIf { it >= min }?.let { return it + 1 }
        window.indexOfLast { it in SENTENCE_ENDS }.takeIf { it >= min }?.let { return it + 1 }
        window.lastIndexOf(' ').takeIf { it >= min }?.let { return it + 1 }
        // Not between the two halves of a character outside the BMP.
        return if (Character.isHighSurrogate(text[PAGE_CHARS - 1])) PAGE_CHARS - 1 else PAGE_CHARS
    }

    private const val SENTENCE_ENDS = "。！？；!?;"

    /**
     * [body] cut to [NOTIFY_BODY_CHARS] for a band notification. A finished session's body is its conclusion, so
     * [keepEnd] keeps the end from a sentence start (Mi Fitness kept the first 200 and dropped the conclusion).
     */
    fun notifyBody(body: String, keepEnd: Boolean): String {
        if (body.length <= NOTIFY_BODY_CHARS) return body
        if (!keepEnd) {
            val head = takeWhole(body, NOTIFY_BODY_CHARS - 1)
            val end = head.indexOfLast { it in SENTENCE_ENDS }
            return (if (end >= NOTIFY_BODY_CHARS / 2) head.take(end + 1) else head).trimEnd() + "…"
        }
        val tail = takeLastWhole(body, NOTIFY_BODY_CHARS - 1)
        val start = tail.indexOfFirst { it in SENTENCE_ENDS }
        return "…" + (if (start in 0 until NOTIFY_BODY_CHARS / 2) tail.substring(start + 1) else tail).trimStart()
    }

    /**
     * How many lines the band wraps [text] into at [units] per line (index.ux's wrap and charUnits: CJK 1, Latin
     * about half, a Latin word moved to the next line whole, a newline always a new line).
     */
    internal fun bandLines(text: String, units: Double = SNIPPET_LINE_UNITS): Int {
        var lines = 0
        var cur = StringBuilder()
        var w = 0.0
        for (ch in text) {
            if (ch == '\n') {
                if (cur.isNotEmpty()) lines++
                cur = StringBuilder()
                w = 0.0
                continue
            }
            if (ch == ' ' && cur.isEmpty()) continue
            val cw = charUnits(ch)
            if (w + cw > units && cur.isNotEmpty()) {
                var carry = ""
                if (ch.code < 256 && ch != ' ') {
                    val sp = cur.lastIndexOf(" ")
                    val tail = if (sp >= 0) cur.substring(sp + 1) else ""
                    if (sp > 0 && tail.isNotEmpty() && tail.all { it.code < 256 && it != ' ' }) carry = tail
                }
                lines++
                cur = StringBuilder(carry)
                w = carry.sumOf { charUnits(it) }
            }
            cur.append(ch)
            w += cw
        }
        if (cur.isNotEmpty()) lines++
        return lines
    }

    private fun charUnits(ch: Char): Double = when {
        ch.code >= 256 -> 1.0
        ch in " iljtfr.,:;!|'()[]" -> 0.32
        ch == 'm' || ch == 'w' -> 0.82
        ch == 'M' || ch == 'W' -> 0.88
        ch in 'A'..'Z' -> 0.66
        ch in '0'..'9' -> 0.56
        else -> 0.54
    }

    /** [n]: the band's request number, echoed so it can drop a late answer to an earlier request. */
    fun pageMessage(sid: String, page: Int, pages: List<String>, n: Int? = null): ByteArray = frame {
        put("v", VERSION)
        put("t", "page")
        put("sid", sid)
        put("page", page)
        put("pages", pages.size)
        put("text", pages.getOrElse(page) { "" })
        n?.let { put("n", it) }
    }

    fun resultMessage(rid: String, ok: Boolean, message: String): ByteArray = frame {
        put("v", VERSION)
        put("t", "result")
        put("rid", rid)
        put("ok", ok)
        put("msg", clip(message, 40))
    }

    /**
     * Wraps a message as `{"data": {...}}`. The band's interconnect layer may hand the page either the whole payload
     * or only its `data` member (it wraps the band's own sends the same way), and bridge.js unwraps either form.
     */
    private fun frame(body: JsonObjectBuilder.() -> Unit): ByteArray =
        buildJsonObject { put("data", buildJsonObject(body)) }.toString().encodeToByteArray()

    /**
     * Collapses whitespace and Markdown markup for a small screen and limits it to [max] characters. A reply's end
     * carries its conclusion, so [keepEnd] keeps the tail instead of the start. [keepLines] keeps line breaks.
     */
    fun clip(text: String, max: Int, keepEnd: Boolean = false, keepLines: Boolean = false): String =
        clipPlain(plainMarkdown(text), max, keepEnd, keepLines)

    /**
     * [clip] for text that is plain already ([tailSnippet], [lastSentence]): a second Markdown pass took the
     * underscores and stars out of code the first one kept (`__init__.py` reached the band as init.py).
     */
    internal fun clipPlain(text: String, max: Int, keepEnd: Boolean = false, keepLines: Boolean = false): String {
        val plain = if (keepLines) {
            text.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").replace(Regex(" *\\n\\s*"), "\n").trim()
        } else {
            text.replace(Regex("\\s+"), " ").trim()
        }
        if (plain.length <= max) return plain
        return if (keepEnd) "…" + takeLastWhole(plain, max - 1).trimStart() else takeWhole(plain, max - 1).trimEnd() + "…"
    }

    /**
     * At most [n] characters of [s] without cutting a character outside the BMP (𠮷, 𝐀) in half: its lone half went
     * out as "?" and the band showed a broken glyph.
     */
    internal fun takeWhole(s: String, n: Int): String =
        if (n in 1 until s.length && Character.isHighSurrogate(s[n - 1])) s.take(n - 1) else s.take(n)

    internal fun takeLastWhole(s: String, n: Int): String {
        val start = s.length - n
        return if (start in 1 until s.length && Character.isLowSurrogate(s[start])) s.substring(start + 1) else s.takeLast(n)
    }

    /**
     * Markdown as plain text for the band. Only markup goes: a table row becomes its cells joined by " · " (its
     * separator row and rules go), heading / quote / bullet markers only at a line's start, emphasis only around words.
     * Underscores in names (task_complete), "->", "#123" and "a*b" stay; stripping every `_ # > | *` mangled them.
     */
    internal fun plainMarkdown(text: String): String = text
        .replace(CODE_BLOCK, " [代码] ")
        .lines()
        .mapNotNull { line ->
            when {
                TABLE_SEPARATOR.matches(line) || RULE.matches(line) -> null
                line.trim().startsWith("|") && line.count { it == '|' } >= 2 ->
                    line.trim().trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" · ")
                else -> line.replace(LINE_MARKUP, "").replace(BULLET, "· ")
            }
        }
        .joinToString("\n")
        .let { body ->
            // Inline code keeps its text as is: `__init__.py` and `**kwargs` lost their underscores and stars to the
            // emphasis rules below.
            val spans = ArrayList<String>()
            INLINE_CODE.replace(body) { m -> spans += m.groupValues[1]; "\uE000${spans.size - 1}\uE001" }
                .replace(IMAGE, "$1")
                .replace(LINK, "$1")
                .replace(STRONG_STARS, "$1")
                .replace(STRONG_UNDERSCORES, "$1")
                .replace(EMPHASIS_STAR, "$1")
                .replace(EMPHASIS_UNDERSCORE, "$1")
                .replace("`", "")
                // Before the code goes back: `<br>` in code was dropped as a line break tag.
                .replace(HTML_TAG, " ")
                .replace(CODE_SPAN_MARK) { m -> m.groupValues[1].toIntOrNull()?.let(spans::getOrNull) ?: m.value }
        }
        .let(::bandSafeSymbols)

    /** Symbols the band's font may lack, as ones it has; emoji (no glyph there) go. */
    private fun bandSafeSymbols(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when (cp) {
                0x2713, 0x2714, 0x2705, 0x2611 -> out.append('√')
                0x2717, 0x2718, 0x274C, 0x2716, 0x274E -> out.append('×')
                0x2022, 0x25CF, 0x25AA -> out.append('·')
                0x2013 -> out.append('-')
                0x26A0, 0x2757 -> out.append('!')
                0x2753 -> out.append('?')
                0x27A1, 0x279C, 0x2794 -> out.append('→')
                0xFE0F, 0x200D -> Unit
                else -> if (cp in 0x1F000..0x1FAFF || cp in 0x2600..0x26FF || cp in 0x2700..0x27BF) Unit else out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private val CODE_BLOCK = Regex("```[\\s\\S]*?```")
    private val TABLE_SEPARATOR = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?\\s*$|^\\s*\\|\\s*:?-+:?\\s*\\|\\s*$")
    private val RULE = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    private val LINE_MARKUP = Regex("^\\s{0,3}(#{1,6}\\s+|>\\s?)+")
    private val BULLET = Regex("^\\s*[-*+]\\s+")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]*)]\\([^)]*\\)")
    private val INLINE_CODE = Regex("`([^`\\n]+)`")
    private val CODE_SPAN_MARK = Regex("\uE000(\\d+)\uE001")
    private val STRONG_STARS = Regex("\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*")
    private val STRONG_UNDERSCORES = Regex("(?<![\\w_])__(?=\\S)(.+?)(?<=\\S)__(?![\\w_])")
    private val EMPHASIS_STAR = Regex("(?<![\\w*])\\*(?=\\S)([^*\\n]+?)(?<=\\S)\\*(?![\\w*])")
    private val EMPHASIS_UNDERSCORE = Regex("(?<![\\w_])_(?=\\S)([^_\\n]+?)(?<=\\S)_(?![\\w_])")
    private val HTML_TAG = Regex("</?(br|p|div|span|b|i|em|strong|code|sub|sup)\\s*/?>", RegexOption.IGNORE_CASE)

    /**
     * The last thing the assistant said in [turns]: its latest reply text or task-complete summary (autopilot turns
     * end with the summary in a task_complete call, not in a reply), else the latest user prompt.
     */
    fun lastReplyText(turns: List<ChatTurn>): String {
        for (turn in turns.asReversed()) {
            if (turn.isInternal) continue
            for (part in turn.parts.asReversed()) {
                val text = when {
                    // A notification can come back as a reply part of its own; the reply is the part before it.
                    part is ChatPart.Markdown -> part.content.replace(SYSTEM_NOTICE_BLOCK, "").trim()
                    part is ChatPart.ToolCall && AhpParser.isTaskCompleteTool(part) -> AhpParser.extractTaskCompleteSummary(part)
                    else -> ""
                }
                if (text.isNotBlank()) return text
            }
            val typed = turn.userText.replace(SYSTEM_NOTICE_BLOCK, "").trim()
            if (typed.isNotBlank()) return "你：" + typed
        }
        return ""
    }

    private val SYSTEM_NOTICE_BLOCK = Regex("""<system_notification>.*?</system_notification>""", RegexOption.DOT_MATCHES_ALL)

    /**
     * The last sentence of [reply] (its conclusion), for one short list line. A line also ends one: a heading or list
     * without a full stop ran into the conclusion, and the list showed that run-on line's start instead.
     */
    fun lastSentence(reply: String): String {
        val plain = clip(reply, Int.MAX_VALUE, keepLines = true).replace(TASK_COMPLETED_PREFIX, "")
        val sentences = plain.split(Regex("(?<=[。！？!?；;])\\s*|\\n")).map { it.trim() }.filter { it.length >= 2 }
        return clipPlain(sentences.lastOrNull() ?: plain, MAX_LAST_LINE_CHARS)
    }

    /**
     * The conclusion of [reply] for a notification: its last paragraph (with the one before when that is only a
     * line), as plain text, at most [maxChars] (keeping the end).
     */
    fun conclusion(reply: String, maxChars: Int = 300): String {
        val paragraphs = reply.split(Regex("\\n\\s*\\n"))
            .map { clip(it, Int.MAX_VALUE).replace(TASK_COMPLETED_PREFIX, "") }
            .filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return ""
        var out = paragraphs.last()
        if (out.length < 30 && paragraphs.size > 1) out = paragraphs[paragraphs.size - 2] + " " + out
        return clipPlain(out, maxChars, keepEnd = true)
    }

    /** What the band's detail shows of [reply]; [complete] when that is all of it (else 查看全文 has the rest). */
    data class Snippet(val text: String, val complete: Boolean)

    /**
     * The end of [reply] in whole paragraphs (line breaks kept, list markers as ·) within [budget] characters and
     * [maxLines] band lines. A last paragraph longer than that keeps its last whole sentences, so the band never
     * starts in the middle of one.
     */
    fun tailSnippet(reply: String, budget: Int = SNIPPET_BUDGET, maxLines: Int = SNIPPET_MAX_LINES): Snippet {
        val paragraphs = reply.replace(Regex("```[\\s\\S]*?```"), "\n[代码]\n")
            .split(Regex("\\n\\s*\\n"))
            .map { para ->
                para.lines()
                    .map { clip(it.replace(LIST_MARKER, "· "), Int.MAX_VALUE) }
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                    .replace(TASK_COMPLETED_PREFIX, "")
            }
            .filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return Snippet("", true)
        val kept = ArrayList<String>()
        var used = 0
        for (p in paragraphs.asReversed()) {
            val cost = p.length + if (kept.isEmpty()) 0 else 1
            if (used + cost > budget || bandLines((listOf(p) + kept).joinToString("\n")) > maxLines) break
            kept.add(0, p)
            used += cost
        }
        if (kept.isNotEmpty()) return Snippet(kept.joinToString("\n"), kept.size == paragraphs.size)
        val sentences = paragraphs.last().split(Regex("(?<=[。！？!?；;\\n])")).filter { it.isNotBlank() }
        val tail = ArrayList<String>()
        var n = 0
        for (s in sentences.asReversed()) {
            if (n + s.length > budget - 1 || bandLines("…" + (listOf(s) + tail).joinToString("").trimStart()) > maxLines) break
            tail.add(0, s)
            n += s.length
        }
        var text = if (tail.isEmpty()) takeLastWhole(paragraphs.last(), budget - 1) else tail.joinToString("")
        while (text.length > 1 && bandLines("…" + text.trimStart()) > maxLines) text = takeLastWhole(text, (text.length - SNIPPET_LINE_UNITS.toInt()).coerceAtLeast(0))
        return Snippet("…" + text.trimStart(), false)
    }

    private val LIST_MARKER = Regex("^\\s*[-*+]\\s+")

    /** The host's "✓ Task completed:" label in front of a task_complete summary. */
    private val TASK_COMPLETED_PREFIX = Regex("^\\s*[✓√]?\\s*Task completed:\\s*", RegexOption.IGNORE_CASE)

    private val DETAIL_KEYS = listOf("command", "cmd", "path", "file_path", "filePath", "url", "query", "pattern", "description")

    /** What [tool] does in a few words: its command, path or query instead of the raw JSON input. */
    fun toolDetail(tool: ChatPart.ToolCall): String {
        val input = tool.input.trim()
        val fromInput = if (input.startsWith("{")) {
            runCatching {
                val obj = json.parseToJsonElement(input) as? JsonObject
                DETAIL_KEYS.firstNotNullOfOrNull { k -> (obj?.get(k) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } }
            }.getOrNull()
        } else input.takeIf { it.isNotBlank() }
        return (fromInput ?: tool.intention.ifBlank { tool.confirmationTitle }).replace(Regex("\\s+"), " ").trim()
    }

    /** What the running [turn] is doing: its latest running tool, else replying or thinking. */
    fun currentStep(turn: ChatTurn): String {
        val tool = turn.parts.filterIsInstance<ChatPart.ToolCall>().lastOrNull { it.status == ToolCallStatus.RUNNING }
        return tool?.let(::stepText) ?: idleStep(turn)
    }

    /**
     * The running [turn]'s last [max] steps, oldest first, each marked √ done, × failed, ∥ waiting or → running
     * (symbols the band's GB2312 font has).
     * When no tool runs, the last line says it is replying or thinking.
     */
    fun recentSteps(turn: ChatTurn, max: Int = 3): List<String> {
        val tools = turn.parts.filterIsInstance<ChatPart.ToolCall>().filterNot { AhpParser.isTaskCompleteTool(it) }
        val lines = tools.takeLast(max).map { tool ->
            val mark = when (tool.status) {
                ToolCallStatus.RUNNING -> "→"
                ToolCallStatus.COMPLETED -> "√"
                ToolCallStatus.FAILED, ToolCallStatus.CANCELLED -> "×"
                else -> "∥"
            }
            "$mark ${stepText(tool)}"
        }
        val busy = tools.any { it.status == ToolCallStatus.RUNNING || it.status.name.startsWith("PENDING") }
        return if (busy) lines else (lines + "→ ${idleStep(turn)}").takeLast(max)
    }

    /** Short band labels for common tools ("Running command：Se…" left no room for what it does). */
    private val STEP_LABELS = mapOf(
        "powershell" to "命令", "bash" to "命令", "shell" to "命令", "read_powershell" to "读输出", "read_bash" to "读输出",
        "write_powershell" to "输入", "write_bash" to "输入", "view" to "查看", "edit" to "编辑", "create" to "新建",
        "apply_patch" to "改代码", "grep" to "搜索", "glob" to "找文件", "web_fetch" to "网页", "web_search" to "搜网页",
        "task" to "子任务", "read_agent" to "子任务", "sql" to "SQL", "skill" to "技能"
    )

    private fun stepText(tool: ChatPart.ToolCall): String {
        val name = STEP_LABELS[tool.toolName] ?: tool.displayName.ifBlank { tool.toolName }
        // A command's description says what it does; for a path only its file name fits.
        val what = inputField(tool, "description")
            ?: toolDetail(tool).let { d -> if (d.contains(' ') || !Regex("[/\\\\]").containsMatchIn(d)) d else d.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\') }
        return if (what.isBlank() || what == name) name else "$name：$what"
    }

    private fun inputField(tool: ChatPart.ToolCall, key: String): String? {
        val input = tool.input.trim()
        if (!input.startsWith("{")) return null
        return runCatching {
            ((json.parseToJsonElement(input) as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
        }.getOrNull()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun idleStep(turn: ChatTurn): String = if (turn.parts.lastOrNull() is ChatPart.Markdown) "正在回复" else "思考中"
}
