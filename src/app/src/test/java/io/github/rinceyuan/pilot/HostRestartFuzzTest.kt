package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.network.AhpHostRestart
import io.github.rinceyuan.pilot.network.AhpTerminalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Seeded property tests for the host-restart command builder (quoting of the session id / working directory in
 * the generated PowerShell and sh scripts, the PowerShell worker's command-line handling), the restart marker
 * parser fed in arbitrary chunks, host OS detection and the terminal display text.
 */
class HostRestartFuzzTest {

    private val seeds = (System.getenv("RESTART_FUZZ_SEEDS") ?: "2000").toInt()

    // --- random inputs ---

    private val nastyChars = listOf(
        "'", "\"", "\u2018", "\u2019", "\u201A", "\u201B", "\u201C", "\u201D", "`", "$", ";", "&", "|", "\n", "\r", "\r\n",
        "\t", " ", "  |", "\n  |", "\n|", "(", ")", "{", "}", "[", "]", "%", "#", "?", "*", "\\", "/", ":", "<", ">", "^",
        "!", "@", "~", "=", "+", ",", ".", "\u00A0", "项目", "😀", "é", "\$(whoami)", "`whoami`", "';calc;'", "\"'\"'",
        "\${HOME}", "%PATH%", "PYEOF", "EOF", "\\'", "''", "\u2028", "-", "_"
    )

    private fun randomText(rnd: Random, maxParts: Int = 8): String = buildString {
        repeat(rnd.nextInt(0, maxParts + 1)) {
            if (rnd.nextInt(3) == 0) append(('a'..'z').random(rnd)).append(rnd.nextInt(100))
            else append(nastyChars.random(rnd))
        }
    }

    private fun randomDirectory(rnd: Random): String {
        val prefix = listOf(
            "", "C:\\", "c:/", "\\\\?\\C:\\", "//?/D:/", "\\\\?\\UNC\\srv\\share\\", "\\\\srv\\share\\", "/home/u/", "/Users/me/",
            "D:\\Bob\u2019s repo\\"
        ).random(rnd)
        return prefix + randomText(rnd)
    }

    // --- POSIX: the sid / cwd assignments of the generated sh script read back exactly ---

    /** Value of the sh word starting at [start] and the index after it; fails on anything the shell would expand. */
    private fun shWord(s: String, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\'' -> {
                    val end = s.indexOf('\'', i + 1)
                    if (end < 0) fail("unterminated single quote")
                    sb.append(s, i + 1, end)
                    i = end + 1
                }
                c == '"' -> {
                    i++
                    while (true) {
                        if (i >= s.length) fail("unterminated double quote")
                        val d = s[i]
                        if (d == '"') { i++; break }
                        if (d == '\\' && i + 1 < s.length && s[i + 1] in "$`\"\\\n") {
                            if (s[i + 1] != '\n') sb.append(s[i + 1])
                            i += 2
                            continue
                        }
                        if (d == '$' || d == '`') fail("expansion inside double quotes at $i")
                        sb.append(d)
                        i++
                    }
                }
                c == '\\' -> {
                    if (i + 1 < s.length && s[i + 1] != '\n') sb.append(s[i + 1])
                    i += 2
                }
                c == ' ' || c == '\t' || c == '\n' || c in ";&|<>()" -> break
                c == '$' || c == '`' -> fail("unquoted expansion at $i")
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString() to i
    }

    @Test
    fun posixScriptAssignsExactlyTheSessionIdAndDirectory() {
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val sid = if (rnd.nextBoolean()) randomText(rnd) else "31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb"
            val cwd = randomDirectory(rnd)
            val script = AhpHostRestart.buildPosixWorkerScript(sid, cwd)
            val ctx = "seed=$seed sid=${sid.escapeForMsg()} cwd=${cwd.escapeForMsg()}"
            assertTrue("$ctx: header", script.startsWith("#!/bin/sh\nSID="))
            val (gotSid, afterSid) = shWord(script, "#!/bin/sh\nSID=".length)
            assertEquals("$ctx: SID", sid, gotSid)
            assertTrue("$ctx: one command per line after SID", script.startsWith("\nPREF_CWD=", afterSid))
            val (gotCwd, afterCwd) = shWord(script, afterSid + "\nPREF_CWD=".length)
            assertEquals("$ctx: PREF_CWD", cwd, gotCwd)
            assertTrue("$ctx: one command per line after PREF_CWD", script.startsWith("\nCH=\"", afterCwd))
            // The launcher line itself carries the script as base64 only.
            val cmd = AhpHostRestart.buildPosixLauncherCommand(sid, cwd)
            val b64 = Regex("""printf "%s" "([A-Za-z0-9+/=]+)"""").find(cmd)!!.groupValues[1]
            assertEquals("$ctx: base64 payload", script, String(Base64.getDecoder().decode(b64), Charsets.UTF_8))
            assertEquals("$ctx: single quotes in launcher", 2, cmd.count { it == '\'' })
        }
    }

    // --- Windows: the same, checked by the real PowerShell parser when one is installed ---

    private fun powershell(): String? = listOf("powershell.exe", "pwsh").firstOrNull { exe ->
        runCatching {
            val p = ProcessBuilder(exe, "-NoProfile", "-Command", "exit 0").redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
    private fun unb64(s: String) = String(Base64.getDecoder().decode(s), Charsets.UTF_8)

    /** The PowerShell function [name] as the worker script defines it. */
    private fun psFunction(script: String, name: String): String {
        val start = script.indexOf("function $name(")
        assertTrue("worker script defines $name", start >= 0)
        var depth = 0
        var i = script.indexOf('{', start)
        while (true) {
            when (script[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return script.substring(start, i + 1)
            }
            i++
        }
    }

    /**
     * Runs [lines] (tab-separated base64 fields, first field the case kind) through the worker script's own functions
     * and the PowerShell parser in one PowerShell process; returns one output line per case.
     */
    private fun runPowerShellCases(exe: String, lines: List<String>): List<String> {
        val worker = AhpHostRestart.buildWindowsWorkerScript("31d60365-f4d8-4ced-bfc0-1d1ff2b0c5bb", "C:\\w")
        val harness = """
            |param([string]${'$'}In,[string]${'$'}Out)
            |${psFunction(worker, "Split-CmdArgs")}
            |${psFunction(worker, "QArgs")}
            |function D([string]${'$'}x){[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(${'$'}x))}
            |function E([string]${'$'}x){[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(${'$'}x))}
            |${'$'}res=New-Object Collections.Generic.List[string]
            |foreach(${'$'}line in [IO.File]::ReadAllLines(${'$'}In)){
            |  ${'$'}f=${'$'}line -split "`t"
            |  switch(${'$'}f[0]){
            |    'A' {
            |      ${'$'}tok=${'$'}null;${'$'}errs=${'$'}null
            |      ${'$'}ast=[System.Management.Automation.Language.Parser]::ParseInput((D ${'$'}f[1]),[ref]${'$'}tok,[ref]${'$'}errs)
            |      ${'$'}st=${'$'}ast.EndBlock.Statements;${'$'}r=@([string]${'$'}errs.Count,[string]${'$'}st.Count)
            |      foreach(${'$'}k in 0,1){
            |        ${'$'}s=${'$'}st[${'$'}k]
            |        if(${'$'}s -is [System.Management.Automation.Language.AssignmentStatementAst] -and ${'$'}s.Right.Expression -is [System.Management.Automation.Language.StringConstantExpressionAst]){${'$'}r+=E (${'$'}s.Left.VariablePath.UserPath+'='+${'$'}s.Right.Expression.Value)}else{${'$'}r+='-'}
            |      }
            |      ${'$'}res.Add(${'$'}r -join ',')
            |    }
            |    'S' {${'$'}a=if(${'$'}true){Split-CmdArgs (D ${'$'}f[1])};${'$'}res.Add((@(for(${'$'}k=0;${'$'}k -lt ${'$'}a.Length;${'$'}k++){E ${'$'}a[${'$'}k]}) -join ','))}
            |    'Q' {${'$'}arr=@(${'$'}f[1..(${'$'}f.Length-1)]|%{D ${'$'}_});${'$'}res.Add((E ((QArgs ${'$'}arr) -join ' ')))}
            |  }
            |}
            |[IO.File]::WriteAllLines(${'$'}Out,${'$'}res)
        """.trimMargin()
        val dir = File("build/tmp/hostRestartFuzz").apply { mkdirs() }
        val ps1 = File(dir, "harness.ps1").apply { writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + harness.toByteArray()) }
        val input = File(dir, "in.txt").apply { writeText(lines.joinToString("\n")) }
        val output = File(dir, "out.txt").apply { delete() }
        val p = ProcessBuilder(exe, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", ps1.absolutePath,
            "-In", input.absolutePath, "-Out", output.absolutePath).redirectErrorStream(true).start()
        val log = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("powershell finished", p.waitFor(300, TimeUnit.SECONDS))
        assertTrue("harness output missing: $log", output.exists())
        return output.readLines().also { assertEquals("one result per case: $log", lines.size, it.size) }
    }

    @Test
    fun windowsScriptAssignsExactlyTheSessionIdAndDirectory_powershellParser() {
        val exe = powershell()
        assumeTrue("PowerShell not installed", exe != null)
        val n = seeds
        val cases = (0 until n).map { seed ->
            val rnd = Random(seed)
            val sid = if (rnd.nextBoolean()) randomText(rnd) else "5e6ca488-7b1d-4926-9815-3325ebd536a2"
            Triple(seed, sid, randomDirectory(rnd))
        }
        val baseline = runPowerShellCases(exe!!, listOf("A\t" + b64(AhpHostRestart.buildWindowsWorkerScript("abcd", "C:\\w"))))
            .single().split(',')
        assertEquals("benign script parses", "0", baseline[0])
        cases.chunked(1000).forEach { batch -> checkWindowsAssignments(exe, baseline, batch) }
    }

    private fun checkWindowsAssignments(exe: String, baseline: List<String>, cases: List<Triple<Int, String, String>>) {
        val results = runPowerShellCases(exe, cases.map { (_, sid, cwd) -> "A\t" + b64(AhpHostRestart.buildWindowsWorkerScript(sid, cwd)) })
        cases.zip(results).forEach { (case, line) ->
            val (seed, sid, cwd) = case
            val f = line.split(',')
            val ctx = "seed=$seed sid=${sid.escapeForMsg()} cwd=${cwd.escapeForMsg()}"
            assertEquals("$ctx: parse errors", "0", f[0])
            assertEquals("$ctx: statement count (injected statement?)", baseline[1], f[1])
            assertEquals("$ctx: \$sid", "sid=$sid", unb64(f[2]))
            assertEquals("$ctx: \$prefCwd", "prefCwd=$cwd", unb64(f[3]))
        }
    }

    // Windows command lines as the C runtime (and so node.exe / copilot.exe) splits them.
    private fun ucrtArgv(cmd: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        val n = cmd.length
        fun blank(c: Char) = c == ' ' || c == '\t'
        while (i < n && blank(cmd[i])) i++
        if (i < n) {
            val sb = StringBuilder()
            var q = false
            while (i < n && (q || !blank(cmd[i]))) { if (cmd[i] == '"') q = !q else sb.append(cmd[i]); i++ }
            out += sb.toString()
        }
        while (true) {
            while (i < n && blank(cmd[i])) i++
            if (i >= n) break
            val sb = StringBuilder()
            var q = false
            while (true) {
                var bs = 0
                while (i < n && cmd[i] == '\\') { bs++; i++ }
                if (i < n && cmd[i] == '"') {
                    repeat(bs / 2) { sb.append('\\') }
                    if (bs % 2 == 1) { sb.append('"'); i++; continue }
                    if (q && i + 1 < n && cmd[i + 1] == '"') { sb.append('"'); i += 2; continue }
                    q = !q
                    i++
                    continue
                }
                repeat(bs) { sb.append('\\') }
                if (i >= n || (!q && blank(cmd[i]))) break
                sb.append(cmd[i])
                i++
            }
            out += sb.toString()
        }
        return out
    }

    /** How launchers (libuv / .NET / Python) quote one argument for a Windows command line. */
    private fun quoteWindowsArg(a: String): String {
        if (a.isNotEmpty() && a.none { it == ' ' || it == '\t' || it == '"' }) return a
        val sb = StringBuilder("\"")
        var bs = 0
        for (c in a) {
            when (c) {
                '\\' -> bs++
                '"' -> { repeat(bs * 2 + 1) { sb.append('\\') }; sb.append('"'); bs = 0 }
                else -> { repeat(bs) { sb.append('\\') }; sb.append(c); bs = 0 }
            }
        }
        repeat(bs * 2) { sb.append('\\') }
        return sb.append('"').toString()
    }

    private val argPieces = listOf(
        "--resume", "--resume=abc", "-r", "--model", "claude", "C:\\Program Files\\x", "D:\\my work\\", "\\", "\\\\", "\"",
        "\\\"", "a b", " ", "\t", "--add-dir", "shell(git push)", "x\"y", "\u00A0", "项目", "'", "=", "--allow-all-tools"
    )

    private fun randomArg(rnd: Random) = buildString { repeat(rnd.nextInt(0, 4)) { append(argPieces.random(rnd)) } }

    @Test
    fun windowsWorkerKeepsTheHostsArgumentsWhenItRelaunches_powershell() {
        val exe = powershell()
        assumeTrue("PowerShell not installed", exe != null)
        val n = seeds
        val argSets = (0 until n).map { seed ->
            val rnd = Random(seed)
            List(rnd.nextInt(0, 6)) { randomArg(rnd) }
        }
        // Split-CmdArgs reads the old host's Win32_Process.CommandLine; QArgs builds the relaunch's.
        val exePath = "C:\\Program Files\\nodejs\\node.exe"
        val splitLines = argSets.map { args -> "S\t" + b64((listOf("\"$exePath\"") + args.map(::quoteWindowsArg)).joinToString(" ")) }
        val quoteLines = argSets.map { args -> "Q\t" + args.joinToString("\t") { b64(it) } }
        val results = runPowerShellCases(exe!!, splitLines + quoteLines)
        argSets.forEachIndexed { idx, args ->
            val split = results[idx].split(',').map(::unb64)
            assertEquals("seed=$idx Split-CmdArgs of ${splitLines[idx].escapeForMsg()}", listOf(exePath) + args, split)
            // The worker calls QArgs only for plans with arguments.
            val relaunch = unb64(results[n + idx])
            if (args.isNotEmpty()) assertEquals("seed=$idx QArgs gave ${relaunch.escapeForMsg()}", args, ucrtArgv("node $relaunch").drop(1))
        }
    }

    // --- restart markers arriving in arbitrary terminal chunks ---

    private val ansi = listOf("\u001B[0m", "\u001B[?25l", "\u001B[?25h", "\u001B[32m", "\u001B]0;pwsh\u0007", "\u001B[K", "\u001B[2;1H")
    private val codes = listOf("no_live_owner", "unsupported_host_process", "exe_not_found", "remote_not_persisted", "worker_start_failed", "other_code_7")

    private fun describe(r: Result<Unit>?) = when {
        r == null -> "pending"
        r.isSuccess -> "ok"
        else -> "err:" + r.exceptionOrNull()!!.message
    }

    @Test
    fun restartOutcomeDoesNotDependOnHowTheOutputWasChunked() {
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val marker = if (rnd.nextBoolean()) AhpHostRestart.DISPATCHED_MARKER
                else AhpHostRestart.ERROR_MARKER_PREFIX + codes.random(rnd)
            val full = buildString {
                append("PS C:\\work> powershell -NoProfile ...\r\n")
                repeat(rnd.nextInt(3)) { append(ansi.random(rnd)) }
                append(marker)
                repeat(rnd.nextInt(2)) { append(ansi.random(rnd)) }
                append("\r\n")
                if (rnd.nextBoolean()) append("PS C:\\work> ")
            }
            val expected = describe(AhpHostRestart.parseMarkerOutcome(full))
            assertFalse("seed=$seed: complete output resolves", expected == "pending")
            // The restart terminal re-parses its whole buffer after every chunk and keeps the first verdict.
            val cuts = (1 until full.length).shuffled(rnd).take(rnd.nextInt(1, 8)).sorted() + full.length
            var first: String? = null
            for (cut in cuts) {
                val verdict = describe(AhpHostRestart.parseMarkerOutcome(full.substring(0, cut)))
                if (verdict != "pending") { first = verdict; break }
            }
            assertEquals("seed=$seed cuts=$cuts output=${full.escapeForMsg()}", expected, first)
        }
    }

    // --- host OS detection ---

    @Test
    fun windowsOnlyWorkingDirectoriesAreDetectedAsWindows() {
        val windowsForms = listOf("C:\\", "c:/", "\\\\?\\C:\\", "//?/C:/", "\\\\?\\UNC\\srv\\share\\", "\\\\srv\\share\\", "//?/UNC/srv/share/")
        val posixForms = listOf("/home/u/", "/Users/me/", "/", "/mnt/c/")
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val tail = randomText(rnd, 3).filter { it != '\n' && it != '\r' }.trim()
            val title = listOf(null, "", "Pilot Host Restart").random(rnd)
            val output = listOf(null, "", "\u001B[?25h").random(rnd)
            val win = windowsForms.random(rnd) + tail
            assertTrue("seed=$seed ${win.escapeForMsg()}", AhpHostRestart.isWindowsHost(null, win, title, output))
            val posix = posixForms.random(rnd) + tail
            assertFalse("seed=$seed ${posix.escapeForMsg()}", AhpHostRestart.isWindowsHost(null, posix, title, output))
        }
    }

    // --- terminal display text ---

    private fun randomEscape(rnd: Random): String = when (rnd.nextInt(7)) {
        0 -> "\u001B[" + buildString { repeat(rnd.nextInt(0, 6)) { append("0123456789:;<=>?".random(rnd)) } } +
            buildString { repeat(rnd.nextInt(0, 2)) { append(" !\"#$%&'()*+,-./".random(rnd)) } } +
            ('@'..'~').filter { it != 'H' && it != 'f' }.random(rnd)
        1 -> "\u001B]" + listOf("0;title", "8;;https://x.y/", "133;A", "7;file://h/C:/").random(rnd) + listOf("\u0007", "\u001B\\").random(rnd)
        2 -> "\u001B" + listOf("(B", ")0", "(0", "=", ">", "7", "8", "M", "c", "D", "E", "#8").random(rnd)
        3 -> "\u001BP" + listOf("+q544e", "1\$r0m", "tmux;x").random(rnd) + "\u001B\\"
        4 -> "\u001B[?" + listOf("1049h", "2004h", "25l", "1004h", "9001h").random(rnd)
        5 -> "\u001B[>" + listOf("4;2m", "c", "1u", "0q").random(rnd)
        else -> "\u001B[" + listOf("38:2::255:0:0m", "4:3m", "=5u", "<u", "0m").random(rnd)
    }

    @Test
    fun terminalDisplayTextDropsEveryEscapeSequenceAndKeepsTheText() {
        val words = listOf("PS C:\\work> ", "dir", "项目", "😀", "ok", " ", "\r\n", "\n", "a;b", "[1]", "x=y", "50%", "?")
        repeat(seeds) { seed ->
            val rnd = Random(seed)
            val raw = StringBuilder()
            val text = StringBuilder()
            repeat(rnd.nextInt(1, 12)) {
                if (rnd.nextBoolean()) raw.append(randomEscape(rnd))
                else words.random(rnd).let { raw.append(it); text.append(it) }
            }
            val shown = AhpTerminalParser.toDisplayText(raw.toString())
            assertEquals("seed=$seed raw=${raw.toString().escapeForMsg()}", text.toString().replace("\r\n", "\n"), shown)
        }
    }

    private fun String.escapeForMsg(): String = buildString {
        for (c in this@escapeForMsg) when {
            c == '\u001B' -> append("\\e")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 || c in '\u2018'..'\u201D' || c == '\u00A0' || c == '\u2028' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
    }
}
