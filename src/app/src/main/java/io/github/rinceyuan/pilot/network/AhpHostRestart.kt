package io.github.rinceyuan.pilot.network

import io.github.rinceyuan.pilot.data.ConnectionPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Builds and dispatches detached host-restart commands over an AHP `createTerminal` channel so a host whose
 * in-memory `session_projector_driver` is wedged on a zombie turn can restart cleanly and re-project the
 * original session from disk without creating a cloned handoff session.
 */
object AhpHostRestart {

    const val DISPATCHED_MARKER = "PILOT_RESTART_DISPATCHED"
    const val ERROR_MARKER_PREFIX = "PILOT_RESTART_ERR:"

    private val SAFE_SESSION_ID_REGEX = Regex("^[A-Za-z0-9._-]{4,128}$")
    private val WINDOWS_DRIVE_PREFIX_REGEX = Regex("""^(?:\\\\\?\\|//\?/)?[A-Za-z]:[\\/]""")
    private val WINDOWS_PROMPT_REGEX = Regex("""[A-Za-z]:\\[^>]*>""")
    private val ANSI_ESCAPE_REGEX = Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-_])""")
    private val ERROR_CODE_REGEX = Regex("^[A-Za-z0-9_]+")

    fun stripAnsi(raw: String): String = ANSI_ESCAPE_REGEX.replace(raw, "").replace("\r", "")

    /** [raw] was cut inside an escape sequence (stripAnsi would drop only its `ESC [` / `ESC ]` and keep the rest). */
    private fun endsInsideEscape(raw: String): Boolean {
        val esc = raw.lastIndexOf('\u001B')
        if (esc < 0) return false
        val match = ANSI_ESCAPE_REGEX.find(raw, esc)?.takeIf { it.range.first == esc } ?: return true
        return match.value.length == 2 && (match.value[1] == '[' || match.value[1] == ']')
    }

    /**
     * Parses stripped terminal output for [ERROR_MARKER_PREFIX] or [DISPATCHED_MARKER].
     * Returns `null` when neither marker has appeared yet, `Result.success(Unit)` when dispatched,
     * or `Result.failure(...)` with a user-facing message when an explicit error marker was emitted.
     * Output still streaming in may end inside the error code ("no_li" + "ve_owner" in the next chunk), so the code
     * only counts once something follows it; pass [endOfOutput] when no more output will come.
     */
    fun parseMarkerOutcome(rawOutput: String, endOfOutput: Boolean = false): Result<Unit>? {
        val clean = stripAnsi(rawOutput)
        val errIdx = clean.indexOf(ERROR_MARKER_PREFIX)
        if (errIdx >= 0) {
            val rest = clean.substring(errIdx + ERROR_MARKER_PREFIX.length).trimStart(' ', '\t')
            val codeMatch = ERROR_CODE_REGEX.find(rest)?.value
            if (!endOfOutput && (rest.length == (codeMatch?.length ?: 0) || endsInsideEscape(rawOutput))) return null
            val code = codeMatch ?: rest.lineSequence().firstOrNull()?.trim().orEmpty()
            val message = when (code) {
                "no_live_owner" -> "未在宿主机找到正在运行的 Copilot 托管进程（.attached-host.owner）"
                "unsupported_host_process" -> "当前宿主机由非 Copilot CLI 进程（如桌面版 App）托管，为防止误操作已中止重启"
                "exe_not_found" -> "未找到可执行的 Copilot CLI 路径，已中止重启以保护原宿主机"
                "remote_not_persisted" -> "宿主机未持久化开启远程托管（settings.json acceptRemoteConnections），已中止重启以防失联"
                "worker_start_failed" -> "宿主机未能启动独立重启守护进程，已中止重启（原宿主机保持在线）"
                else -> "宿主机拒绝执行重启：${code.ifBlank { "未知错误" }}"
            }
            return Result.failure(IllegalStateException(message))
        }
        if (clean.contains(DISPATCHED_MARKER)) {
            return Result.success(Unit)
        }
        return null
    }

    fun isSafeSessionId(sessionId: String): Boolean = SAFE_SESSION_ID_REGEX.matches(sessionId)

    fun sanitizeWorkingDirectory(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val stripped = when {
            // A long-path UNC share keeps its leading \\: stripped like a drive path it became "UNC\srv\share" (relative).
            trimmed.startsWith("""\\?\UNC\""", ignoreCase = true) -> "\\\\" + trimmed.substring(8)
            trimmed.startsWith("//?/UNC/", ignoreCase = true) -> "//" + trimmed.substring(8)
            trimmed.startsWith("""\\?\""") -> trimmed.removePrefix("""\\?\""")
            trimmed.startsWith("//?/") -> trimmed.removePrefix("//?/")
            else -> trimmed
        }.trim()
        return stripped.ifEmpty { null }
    }

    fun isWindowsHost(
        platform: String?,
        workingDirectory: String?,
        terminalTitle: String? = null,
        initialOutput: String? = null
    ): Boolean {
        val p = platform?.trim()?.lowercase().orEmpty()
        if (p.contains("darwin") || p.contains("mac") || p.contains("linux")) return false
        if (p.startsWith("win") || p.contains("windows")) return true

        val rawCwd = workingDirectory?.trim().orEmpty()
        val cwd = sanitizeWorkingDirectory(workingDirectory)
        if (cwd != null) {
            // Long-path (\\?\, //?/) and UNC (\\server\share) forms exist only on Windows; //?/UNC/ sanitizes to "//srv/...".
            if (rawCwd.startsWith("""\\?\""") || rawCwd.startsWith("//?/") || cwd.startsWith("""\\""")) return true
            if (WINDOWS_DRIVE_PREFIX_REGEX.containsMatchIn(cwd)) return true
            if (cwd.startsWith("/")) return false
        }

        val title = terminalTitle?.trim()?.lowercase().orEmpty()
        if (title.contains("cmd.exe") || title.contains("powershell") || title.contains("pwsh")) return true

        val out = initialOutput.orEmpty()
        if (out.contains("Microsoft Windows", ignoreCase = true) || WINDOWS_PROMPT_REGEX.containsMatchIn(out)) {
            return true
        }
        return false
    }

    fun buildLauncherCommand(
        isWindows: Boolean,
        targetSessionId: String,
        workingDirectory: String?
    ): String {
        val safeId = targetSessionId.trim().takeIf { isSafeSessionId(it) }.orEmpty()
        val safeCwd = sanitizeWorkingDirectory(workingDirectory).orEmpty()
        return if (isWindows) {
            buildWindowsLauncherCommand(safeId, safeCwd)
        } else {
            buildPosixLauncherCommand(safeId, safeCwd)
        }
    }

    /**
     * Produces a single-line `powershell -Command "..."` invocation containing zero `$`, `%`, or nested `"`
     * characters so it executes identically in `cmd.exe`, Windows PowerShell 5.1, and PowerShell 7 without
     * UTF-16LE `-EncodedCommand` bloat (keeping length ~3.2 KB, well under `cmd.exe`'s 8,191-char limit).
     * The script validates a live `.attached-host.owner` and executable synchronously (`-Mode launch`), verifies
     * the detached worker actually started via a `.started` handshake file (`wt.exe` -> `Shell.Application` ->
     * `Win32_Process`), and supervises relaunch with automatic minimal-args / PATH fallback in `-Mode worker`.
     */
    fun buildWindowsLauncherCommand(targetSessionId: String, workingDirectory: String): String {
        val script = buildWindowsWorkerScript(targetSessionId, workingDirectory)
        val gzB64 = gzipBase64(script)
        val fname = "pilot-r-${UUID.randomUUID().toString().replace("-", "").take(8)}.ps1"
        val body = buildString {
            append("[IO.File]::WriteAllText(([IO.Path]::Combine([IO.Path]::GetTempPath(),'$fname')),")
            append("([IO.StreamReader]::new([IO.Compression.GzipStream]::new(")
            append("[IO.MemoryStream]::new([Convert]::FromBase64String('$gzB64')),")
            append("[IO.Compression.CompressionMode]::Decompress),[Text.Encoding]::UTF8)).ReadToEnd(),")
            append("[Text.UTF8Encoding]::new(1));")
            append("powershell.exe -NoProfile -ExecutionPolicy Bypass -File ([IO.Path]::Combine([IO.Path]::GetTempPath(),'$fname')) -Mode launch")
        }
        return "powershell -NoProfile -ExecutionPolicy Bypass -Command \"$body\""
    }

    internal fun gzipBase64(text: String): String {
        val baos = ByteArrayOutputStream()
        object : GZIPOutputStream(baos) {
            init { def.setLevel(java.util.zip.Deflater.BEST_COMPRESSION) }
        }.use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
        return Base64.getEncoder().encodeToString(baos.toByteArray())
    }

    // A worker signals ready before its slow owner lookup (the launcher tries its next start method after 2.5 s) and
    // takes a lock file so only one runs: a second worker would kill the host the first had just restarted.
    internal fun buildWindowsWorkerScript(targetSessionId: String, workingDirectory: String): String {
        val psSid = escapePowerShellSingleQuoted(targetSessionId)
        val psCwd = escapePowerShellSingleQuoted(workingDirectory)
        // The values stay out of the trimMargin template: a directory line starting with "  |" lost its margin there.
        return "param([string]\$Mode='worker',[string]\$ReadyFile='',[string]\$CopilotHome='')\n" +
            "\$sid='$psSid';\$prefCwd='$psCwd'\n" + """
            |if(${"$"}Mode -ne 'launch'){
            |  if(${"$"}ReadyFile){Set-Content -LiteralPath ${"$"}ReadyFile -Value '1' -EA 0}
            |  try{${"$"}wlock=[IO.File]::Open(${"$"}PSCommandPath+'.worker','CreateNew','Write','None')}catch{exit 0}
            |}
            |${"$"}log=Join-Path ${"$"}env:TEMP 'pilot-restart-host.log'
            |function WL([string]${"$"}m){try{Add-Content -LiteralPath ${"$"}log -Value ((Get-Date -Format 's')+' '+${"$"}m) -EA 0}catch{}}
            |function RMF([string]${"$"}p){if(${"$"}p){Remove-Item -LiteralPath ${"$"}p -Force -EA 0}}
            |function IsF([string]${"$"}p){${"$"}p -and (Test-Path -LiteralPath ${"$"}p -PathType Leaf)}
            |if(${"$"}CopilotHome){${"$"}env:COPILOT_HOME=${"$"}CopilotHome}
            |${"$"}ch=if(${"$"}env:COPILOT_HOME){${"$"}env:COPILOT_HOME}else{Join-Path ${"$"}env:USERPROFILE '.copilot'}
            |function Read-Owner([string]${"$"}p){
            |  ${"$"}r=Get-Content -LiteralPath ${"$"}p -Raw -EA 0
            |  if(${"$"}r -and ${"$"}r.Trim() -match '^\d+$'){${"$"}c=[int]${"$"}r.Trim();if(Get-Process -Id ${"$"}c -EA 0){return ${"$"}c}}
            |  return ${"$"}null
            |}
            |function Is-CliProc(${"$"}p){
            |  if(-not ${"$"}p){return ${"$"}false}
            |  ${"$"}pn=if(${"$"}p.Name){${"$"}p.Name.ToLower()}else{''}
            |  ${"$"}pc=if(${"$"}p.CommandLine){${"$"}p.CommandLine.ToLower()}else{''}
            |  return (${"$"}pn -like '*copilot*') -or (${"$"}pn -eq 'node.exe' -and ${"$"}pc -like '*copilot*')
            |}
            |${"$"}of=${"$"}null;${"$"}op=${"$"}null;${"$"}pr=${"$"}null;${"$"}sawOther=${"$"}false
            |foreach(${"$"}f in (Get-ChildItem (Join-Path ${"$"}ch 'ahp\*\sessions\.attached-host.owner') -EA 0|Sort LastWriteTime -Desc)){
            |  ${"$"}c=Read-Owner ${"$"}f.FullName
            |  if(${"$"}c){
            |    ${"$"}cp0=Get-CimInstance Win32_Process -Filter "ProcessId=${"$"}c" -EA 0
            |    if(Is-CliProc ${"$"}cp0){${"$"}of=${"$"}f;${"$"}op=${"$"}c;${"$"}pr=${"$"}cp0;break}
            |    else{${"$"}sawOther=${"$"}true}
            |  }
            |}
            |${"$"}pe=(Get-Command copilot -EA 0|Select -First 1).Source
            |${"$"}exe=if(${"$"}pr -and (IsF ${"$"}pr.ExecutablePath)){${"$"}pr.ExecutablePath}else{${"$"}pe}
            |if(${"$"}Mode -eq 'launch'){
            |  if(-not ${"$"}op){
            |    RMF ${"$"}PSCommandPath
            |    if(${"$"}sawOther){Write-Output '${ERROR_MARKER_PREFIX}unsupported_host_process'}else{Write-Output '${ERROR_MARKER_PREFIX}no_live_owner'}
            |    exit 1
            |  }
            |  if(-not (IsF ${"$"}exe)){RMF ${"$"}PSCommandPath;Write-Output '${ERROR_MARKER_PREFIX}exe_not_found';exit 1}
            |  ${"$"}remOk=${"$"}false
            |  ${"$"}sf=Join-Path ${"$"}ch 'settings.json'
            |  if(IsF ${"$"}sf){try{${"$"}sj=Get-Content -LiteralPath ${"$"}sf -Raw|ConvertFrom-Json;${"$"}remOk=(${"$"}sj.ahpEnvironment.acceptRemoteConnections -eq ${"$"}true)}catch{}}
            |  if(-not ${"$"}remOk){RMF ${"$"}PSCommandPath;Write-Output '${ERROR_MARKER_PREFIX}remote_not_persisted';exit 1}
            |  ${"$"}rf=${"$"}PSCommandPath+'.started'
            |  function Wait-Ready([string]${"$"}p){for(${"$"}w=0;${"$"}w -lt 25;${"$"}w++){if(Test-Path -LiteralPath ${"$"}p){return ${"$"}true};Start-Sleep -Milliseconds 100};return ${"$"}false}
            |  ${"$"}wa="-NoProfile -ExecutionPolicy Bypass -File `"${"$"}PSCommandPath`" -Mode worker -ReadyFile `"${"$"}rf`" -CopilotHome `"${"$"}ch`""
            |  ${"$"}ok=${"$"}false;${"$"}wt=Get-Command wt.exe -EA 0
            |  if(${"$"}wt){try{Start-Process ${"$"}wt.Source -ArgumentList @('-w','0','nt','--','powershell.exe','-NoProfile','-ExecutionPolicy','Bypass','-File',${"$"}PSCommandPath,'-Mode','worker','-ReadyFile',${"$"}rf,'-CopilotHome',${"$"}ch) -EA Stop;${"$"}ok=Wait-Ready ${"$"}rf}catch{}}
            |  if(-not ${"$"}ok){try{(New-Object -ComObject Shell.Application).ShellExecute('powershell.exe',${"$"}wa,'','open',1);${"$"}ok=Wait-Ready ${"$"}rf}catch{}}
            |  if(-not ${"$"}ok){try{Invoke-CimMethod Win32_Process Create -Arguments @{CommandLine="powershell.exe -WindowStyle Hidden ${"$"}wa"}|Out-Null;${"$"}ok=Wait-Ready ${"$"}rf}catch{}}
            |  if(-not ${"$"}ok){RMF ${"$"}PSCommandPath;Write-Output '${ERROR_MARKER_PREFIX}worker_start_failed';exit 1}
            |  Write-Output '$DISPATCHED_MARKER';exit 0
            |}
            |try{
            |  Set-Content -LiteralPath ${"$"}log -Value ((Get-Date -Format 's')+" worker ch=${"$"}ch") -EA 0
            |  if(${"$"}ReadyFile){Set-Content -LiteralPath ${"$"}ReadyFile -Value '1' -EA 0}
            |  if(-not ${"$"}op -or -not (IsF ${"$"}exe)){WL 'abort: missing owner/exe';exit 1}
            |  # Splits like the C runtime that parsed the owner's argv: 2n backslashes + quote -> n backslashes and a quote toggle,
            |  # 2n+1 -> n and a literal quote, "" inside quotes -> a quote; only space and tab separate arguments.
            |  function Split-CmdArgs([string]${"$"}s){
            |    ${"$"}res=New-Object Collections.Generic.List[string];${"$"}n=${"$"}s.Length;${"$"}i=0;${"$"}ws=" `t"
            |    while(${"$"}i -lt ${"$"}n -and ${"$"}ws.IndexOf(${"$"}s[${"$"}i]) -ge 0){${"$"}i++}
            |    if(${"$"}i -lt ${"$"}n){
            |      ${"$"}cur=New-Object Text.StringBuilder;${"$"}q=${"$"}false
            |      while(${"$"}i -lt ${"$"}n -and (${"$"}q -or ${"$"}ws.IndexOf(${"$"}s[${"$"}i]) -lt 0)){if(${"$"}s[${"$"}i] -eq '"'){${"$"}q=-not ${"$"}q}else{${"$"}null=${"$"}cur.Append(${"$"}s[${"$"}i])};${"$"}i++}
            |      ${"$"}res.Add(${"$"}cur.ToString())
            |    }
            |    while(${"$"}true){
            |      while(${"$"}i -lt ${"$"}n -and ${"$"}ws.IndexOf(${"$"}s[${"$"}i]) -ge 0){${"$"}i++}
            |      if(${"$"}i -ge ${"$"}n){break}
            |      ${"$"}cur=New-Object Text.StringBuilder;${"$"}q=${"$"}false
            |      while(${"$"}true){
            |        ${"$"}b=0;while(${"$"}i -lt ${"$"}n -and ${"$"}s[${"$"}i] -eq '\'){${"$"}b++;${"$"}i++}
            |        if(${"$"}i -lt ${"$"}n -and ${"$"}s[${"$"}i] -eq '"'){
            |          ${"$"}null=${"$"}cur.Append([char]92,(${"$"}b -shr 1))
            |          if(${"$"}b % 2){${"$"}null=${"$"}cur.Append('"')}elseif(${"$"}q -and (${"$"}i+1) -lt ${"$"}n -and ${"$"}s[${"$"}i+1] -eq '"'){${"$"}null=${"$"}cur.Append('"');${"$"}i++}else{${"$"}q=-not ${"$"}q}
            |          ${"$"}i++;continue
            |        }
            |        ${"$"}null=${"$"}cur.Append([char]92,${"$"}b)
            |        if(${"$"}i -ge ${"$"}n -or (-not ${"$"}q -and ${"$"}ws.IndexOf(${"$"}s[${"$"}i]) -ge 0)){break}
            |        ${"$"}null=${"$"}cur.Append(${"$"}s[${"$"}i]);${"$"}i++
            |      }
            |      ${"$"}res.Add(${"$"}cur.ToString())
            |    }
            |    return ,${"$"}res.ToArray()
            |  }
            |  ${"$"}av=if(${"$"}pr -and ${"$"}pr.CommandLine){Split-CmdArgs ${"$"}pr.CommandLine}else{@(${"$"}exe)}
            |  ${"$"}na=New-Object Collections.Generic.List[string];${"$"}rs=${"$"}false
            |  for(${"$"}i=1;${"$"}i -lt ${"$"}av.Length;${"$"}i++){
            |    ${"$"}a=${"$"}av[${"$"}i]
            |    if(${"$"}a -eq '--resume' -or ${"$"}a -eq '-r'){if((${"$"}i+1) -lt ${"$"}av.Length -and -not ${"$"}av[${"$"}i+1].StartsWith('-')){${"$"}i++};if(${"$"}sid -and -not ${"$"}rs){${"$"}na.Add("--resume=${"$"}sid");${"$"}rs=${"$"}true}}
            |    elseif(${"$"}a -like '--resume=*' -or ${"$"}a -like '-r=*'){if(${"$"}sid -and -not ${"$"}rs){${"$"}na.Add("--resume=${"$"}sid");${"$"}rs=${"$"}true}}
            |    else{${"$"}na.Add(${"$"}a)}
            |  }
            |  if(${"$"}sid -and -not ${"$"}rs){${"$"}na.Add("--resume=${"$"}sid")}
            |  WL "stopping pid=${"$"}op exe=${"$"}exe";Start-Sleep -Milliseconds 800
            |  ${"$"}gp=Get-Process -Id ${"$"}op -EA 0;if(${"$"}gp){try{${"$"}null=${"$"}gp.CloseMainWindow()}catch{}};try{taskkill /PID ${"$"}op 2>${"$"}null|Out-Null}catch{}
            |  for(${"$"}g=0;${"$"}g -lt 10;${"$"}g++){if(-not (Get-Process -Id ${"$"}op -EA 0)){break};Start-Sleep -Milliseconds 500}
            |  if(Get-Process -Id ${"$"}op -EA 0){WL 'force killing old owner';Stop-Process -Id ${"$"}op -Force -EA 0}
            |  ${"$"}lp=Join-Path (Split-Path ${"$"}of.FullName -Parent) '.attached-host.lock'
            |  for(${"$"}t=0;${"$"}t -lt 24;${"$"}t++){
            |    if(-not (Get-Process -Id ${"$"}op -EA 0)){
            |      ${"$"}lk=${"$"}false;if(Test-Path -LiteralPath ${"$"}lp){try{${"$"}fs=[IO.File]::Open(${"$"}lp,'Open','ReadWrite','None');${"$"}fs.Close()}catch{${"$"}lk=${"$"}true}}
            |      if(-not ${"$"}lk){break}
            |    }
            |    Start-Sleep -Milliseconds 500
            |  }
            |  Start-Sleep -Milliseconds 800
            |  if(${"$"}prefCwd -and (Test-Path -LiteralPath ${"$"}prefCwd -PathType Container)){Set-Location -LiteralPath ${"$"}prefCwd}
            |  ${"$"}plans=@(@{E=${"$"}exe;A=@(${"$"}na.ToArray());L='primary'})
            |  if(${"$"}sid){${"$"}plans+=@{E=${"$"}exe;A=@("--resume=${"$"}sid");L='minimal-resume'}}
            |  ${"$"}plans+=@{E=${"$"}exe;A=@();L='plain-host'}
            |  if(${"$"}pe -and ${"$"}pe -ne ${"$"}exe -and (IsF ${"$"}pe)){${"$"}plans+=@{E=${"$"}pe;A=@();L='path-fallback'}}
            |  # Quotes for that runtime too: backslashes before a quote or the closing quote are doubled, empty arguments kept.
            |  function QArgs([string[]]${"$"}arr){@(${"$"}arr|%{if(${"$"}_ -and ${"$"}_ -notmatch '[\s"]'){${"$"}_}else{'"'+((${"$"}_ -replace '(\\*)"','${"$"}1${"$"}1\"') -replace '(\\+)${"$"}','${"$"}1${"$"}1')+'"'}})}
            |  foreach(${"$"}p in ${"$"}plans){
            |    WL ("launch ["+${"$"}p.L+"] "+${"$"}p.E);${"$"}pa=${"$"}p.A
            |    ${"$"}cp=if(${"$"}pa.Count -gt 0){Start-Process ${"$"}p.E -ArgumentList (QArgs ${"$"}pa) -NoNewWindow -PassThru}else{Start-Process ${"$"}p.E -NoNewWindow -PassThru}
            |    ${"$"}newOwner=${"$"}null
            |    for(${"$"}k=0;${"$"}k -lt 24;${"$"}k++){
            |      Start-Sleep -Milliseconds 500
            |      ${"$"}o=Read-Owner ${"$"}of.FullName
            |      if(${"$"}o -and ${"$"}o -ne ${"$"}op){${"$"}newOwner=${"$"}o;break}
            |      if(${"$"}cp.HasExited){break}
            |    }
            |    if(${"$"}newOwner){WL ("recovered ["+${"$"}p.L+"] owner=${"$"}newOwner");${"$"}cp.WaitForExit();break}
            |    WL ("failed ["+${"$"}p.L+"] exited="+${"$"}cp.HasExited)
            |    if(-not ${"$"}cp.HasExited){Stop-Process -Id ${"$"}cp.Id -Force -EA 0}
            |    Start-Sleep 1
            |  }
            |}finally{RMF ${"$"}ReadyFile;if(${"$"}wlock){${"$"}wlock.Close()};RMF (${"$"}PSCommandPath+'.worker');RMF ${"$"}PSCommandPath}
        """.trimMargin()
    }

    /**
     * Produces a single-line POSIX `sh -c '...'` invocation compatible with `bash`, `zsh`, `sh`, `dash`, and `fish`,
     * supporting both Linux (`base64 -d`, `/proc`, `setsid`, `screen`/`tmux`) and macOS (`base64 -d/-D`, `ps`, `python3` PTY).
     */
    fun buildPosixLauncherCommand(targetSessionId: String, workingDirectory: String): String {
        val script = buildPosixWorkerScript(targetSessionId, workingDirectory)
        val b64 = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_8))
        return "sh -c 'f=\"/tmp/pilot-restart-host-$$.sh\"; printf \"%s\" \"$b64\" | (base64 -d 2>/dev/null || base64 -D) > \"\$f\" && chmod +x \"\$f\" && sh \"\$f\" --launch'"
    }

    internal fun buildPosixWorkerScript(targetSessionId: String, workingDirectory: String): String {
        val shSid = escapePosixSingleQuoted(targetSessionId)
        val shCwd = escapePosixSingleQuoted(workingDirectory)
        // The values stay out of the trimMargin template (see buildWindowsWorkerScript).
        return "#!/bin/sh\nSID='$shSid'\nPREF_CWD='$shCwd'\n" + """
            |CH="${"$"}{COPILOT_HOME:-${"$"}HOME/.copilot}"
            |export COPILOT_HOME="${"$"}CH"
            |READY_FILE="${"$"}0.started"
            |
            |has_real_python3() {
            |  py=${"$"}(command -v python3 2>/dev/null || true)
            |  [ -n "${"$"}py" ] || return 1
            |  if [ "${"$"}(uname -s 2>/dev/null)" = "Darwin" ] && [ "${"$"}py" = "/usr/bin/python3" ]; then
            |    xcode-select -p >/dev/null 2>&1 || return 1
            |  fi
            |  python3 -c 'import json,pty' >/dev/null 2>&1
            |}
            |
            |check_remote_persisted() {
            |  sf="${"$"}CH/settings.json"
            |  [ -f "${"$"}sf" ] || return 1
            |  if has_real_python3; then
            |    python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); sys.exit(0 if d.get("ahpEnvironment",{}).get("acceptRemoteConnections") is True else 1)' "${"$"}sf" 2>/dev/null
            |    return ${"$"}?
            |  fi
            |  grep -Eq '"acceptRemoteConnections"[[:space:]]*:[[:space:]]*true' "${"$"}sf" 2>/dev/null
            |}
            |
            |is_copilot_cli_owner() {
            |  p="${"$"}1"; ex="${"$"}2"
            |  case "${"$"}ex" in
            |    *.app/*|*GitHub.app*|*github-desktop*) return 1 ;;
            |  esac
            |  bn=${"$"}(basename "${"$"}ex" 2>/dev/null | tr '[:upper:]' '[:lower:]')
            |  case "${"$"}bn" in
            |    *copilot*) return 0 ;;
            |    node|nodejs)
            |      ps -ww -o args= -p "${"$"}p" 2>/dev/null | grep -iq 'copilot'
            |      return ${"$"}? ;;
            |  esac
            |  return 1
            |}
            |
            |find_cli_owner_entry() {
            |  saw_other=0
            |  for f in "${"$"}CH"/ahp/*/sessions/.attached-host.owner; do
            |    [ -f "${"$"}f" ] || continue
            |    p=${"$"}(tr -d ' \t\r\n' < "${"$"}f" 2>/dev/null)
            |    case "${"$"}p" in
            |      ''|*[!0-9]*) continue ;;
            |    esac
            |    if kill -0 "${"$"}p" 2>/dev/null; then
            |      ex=${"$"}(resolve_exe "${"$"}p" 2>/dev/null || true)
            |      if [ -n "${"$"}ex" ] && is_copilot_cli_owner "${"$"}p" "${"$"}ex"; then
            |        printf "%s\t%s\t%s\n" "${"$"}p" "${"$"}f" "${"$"}ex"
            |        return 0
            |      fi
            |      saw_other=1
            |    fi
            |  done
            |  [ "${"$"}saw_other" -eq 1 ] && return 2
            |  return 1
            |}
            |
            |resolve_exe() {
            |  p="${"$"}1"
            |  if [ -r "/proc/${"$"}p/exe" ]; then
            |    e=${"$"}(readlink "/proc/${"$"}p/exe" 2>/dev/null || true)
            |    [ -x "${"$"}e" ] && { echo "${"$"}e"; return 0; }
            |  fi
            |  e=${"$"}(ps -ww -o comm= -p "${"$"}p" 2>/dev/null | sed 's/^[[:space:]]*//;s/[[:space:]]*${"$"}//' || true)
            |  [ -x "${"$"}e" ] && { echo "${"$"}e"; return 0; }
            |  command -v copilot 2>/dev/null || return 1
            |}
            |
            |if [ "${"$"}1" = "--launch" ]; then
            |  ENTRY=${"$"}(find_cli_owner_entry)
            |  rc=${"$"}?
            |  if [ "${"$"}rc" -eq 2 ]; then
            |    echo "${ERROR_MARKER_PREFIX}unsupported_host_process"
            |    rm -f "${"$"}0"
            |    exit 1
            |  elif [ "${"$"}rc" -ne 0 ]; then
            |    echo "${ERROR_MARKER_PREFIX}no_live_owner"
            |    rm -f "${"$"}0"
            |    exit 1
            |  fi
            |  OWNER_PID=${"$"}(printf "%s" "${"$"}ENTRY" | cut -f1)
            |  RESOLVED_EXE=${"$"}(printf "%s" "${"$"}ENTRY" | cut -f3)
            |  if [ -z "${"$"}RESOLVED_EXE" ]; then
            |    echo "${ERROR_MARKER_PREFIX}exe_not_found"
            |    rm -f "${"$"}0"
            |    exit 1
            |  fi
            |  if ! check_remote_persisted; then
            |    echo "${ERROR_MARKER_PREFIX}remote_not_persisted"
            |    rm -f "${"$"}0"
            |    exit 1
            |  fi
            |  rm -f "${"$"}READY_FILE"
            |  if command -v setsid >/dev/null 2>&1; then
            |    setsid sh "${"$"}0" --worker >/tmp/pilot-restart-host.log 2>&1 </dev/null &
            |  else
            |    nohup sh "${"$"}0" --worker >/tmp/pilot-restart-host.log 2>&1 </dev/null &
            |  fi
            |  w=0
            |  while [ "${"$"}w" -lt 25 ] && [ ! -f "${"$"}READY_FILE" ]; do
            |    sleep 0.1
            |    w=${"$"}((w + 1))
            |  done
            |  if [ ! -f "${"$"}READY_FILE" ]; then
            |    echo "${ERROR_MARKER_PREFIX}worker_start_failed"
            |    rm -f "${"$"}0"
            |    exit 1
            |  fi
            |  echo "$DISPATCHED_MARKER"
            |  exit 0
            |fi
            |
            |trap '' HUP
            |: > "${"$"}READY_FILE"
            |ENTRY=${"$"}(find_cli_owner_entry) || {
            |  rm -f "${"$"}0" "${"$"}READY_FILE"
            |  exit 1
            |}
            |OWNER_PID=${"$"}(printf "%s" "${"$"}ENTRY" | cut -f1)
            |OWNER_FILE=${"$"}(printf "%s" "${"$"}ENTRY" | cut -f2)
            |
            |if has_real_python3; then
            |  python3 - "${"$"}OWNER_PID" "${"$"}OWNER_FILE" "${"$"}SID" "${"$"}PREF_CWD" "${"$"}0" "${"$"}READY_FILE" <<'PYEOF'
            |import os, shlex, shutil, signal, subprocess, sys, time
            |
            |owner_pid = int(sys.argv[1])
            |owner_file = sys.argv[2]
            |sid = sys.argv[3]
            |pref_cwd = sys.argv[4]
            |script_path = sys.argv[5]
            |ready_file = sys.argv[6]
            |
            |def log(msg):
            |    print(f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {msg}", flush=True)
            |
            |def resolve_argv(pid):
            |    proc_cmdline = f"/proc/{pid}/cmdline"
            |    if os.path.exists(proc_cmdline):
            |        raw = open(proc_cmdline, "rb").read()
            |        parts = [x.decode("utf-8", "replace") for x in raw.split(b"\0") if x]
            |        if parts:
            |            return parts[0], parts[1:]
            |    # On macOS (no /proc), extract exact executable path via `ps -o comm=` first so spaces in paths
            |    # (e.g. "Application Support") are never mangled by shlex.split.
            |    comm = ""
            |    try:
            |        comm = subprocess.check_output(["ps", "-ww", "-o", "comm=", "-p", str(pid)], text=True).strip()
            |    except Exception:
            |        pass
            |    full = ""
            |    try:
            |        full = subprocess.check_output(["ps", "-ww", "-o", "args=", "-p", str(pid)], text=True).strip()
            |    except Exception:
            |        pass
            |    if comm and os.path.isfile(comm) and os.access(comm, os.X_OK):
            |        rest = full[len(comm):].strip() if full.startswith(comm) else ""
            |        try:
            |            return comm, (shlex.split(rest) if rest else [])
            |        except ValueError:
            |            return comm, []
            |    if full:
            |        try:
            |            parts = shlex.split(full)
            |            if parts and os.path.isfile(parts[0]) and os.access(parts[0], os.X_OK):
            |                return parts[0], parts[1:]
            |        except ValueError:
            |            pass
            |    return shutil.which("copilot") or "copilot", []
            |
            |def read_live_owner():
            |    try:
            |        raw = open(owner_file, "r", encoding="utf-8", errors="ignore").read().strip()
            |        if raw.isdigit():
            |            p = int(raw)
            |            os.kill(p, 0)
            |            return p
            |    except Exception:
            |        return None
            |    return None
            |
            |def spawn_with_pty(cmd, cwd, tag):
            |    if shutil.which("screen"):
            |        sname = f"copilot-host-{tag}"
            |        subprocess.Popen(["screen", "-dmS", sname] + cmd, cwd=cwd, start_new_session=True)
            |        return ("screen", sname)
            |    elif shutil.which("tmux"):
            |        tname = f"copilot-host-{tag}"
            |        subprocess.Popen(["tmux", "new-session", "-d", "-s", tname] + cmd, cwd=cwd, start_new_session=True)
            |        return ("tmux", tname)
            |    else:
            |        keeper = (
            |            "import os,pty,subprocess,sys;"
            |            "m,s=pty.openpty();"
            |            "p=subprocess.Popen(sys.argv[2:],cwd=sys.argv[1],stdin=s,stdout=s,stderr=s,start_new_session=True,close_fds=True);"
            |            "os.close(s)\n"
            |            "try:\n"
            |            " while p.poll() is None:\n"
            |            "  try:\n"
            |            "   if not os.read(m,4096): break\n"
            |            "  except OSError: break\n"
            |            "finally:\n"
            |            " try: os.close(m)\n"
            |            " except OSError: pass\n"
            |        )
            |        proc = subprocess.Popen(
            |            [sys.executable, "-c", keeper, cwd] + cmd,
            |            stdin=subprocess.DEVNULL,
            |            stdout=subprocess.DEVNULL,
            |            stderr=subprocess.DEVNULL,
            |            start_new_session=True,
            |            close_fds=True,
            |        )
            |        return ("proc", proc)
            |
            |def stop_candidate(handle):
            |    kind, ref = handle
            |    try:
            |        if kind == "screen":
            |            subprocess.run(["screen", "-S", ref, "-X", "quit"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3)
            |        elif kind == "tmux":
            |            subprocess.run(["tmux", "kill-session", "-t", ref], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3)
            |        elif kind == "proc" and ref.poll() is None:
            |            os.killpg(ref.pid, signal.SIGTERM)
            |            time.sleep(0.5)
            |            if ref.poll() is None:
            |                os.killpg(ref.pid, signal.SIGKILL)
            |    except Exception:
            |        pass
            |
            |try:
            |    exe, orig_args = resolve_argv(owner_pid)
            |    which_copilot = shutil.which("copilot")
            |    if not (os.path.isfile(exe) and os.access(exe, os.X_OK)):
            |        exe = which_copilot or exe
            |    cwd = pref_cwd if (pref_cwd and os.path.isdir(pref_cwd)) else ""
            |    if not cwd and os.path.exists(f"/proc/{owner_pid}/cwd"):
            |        try:
            |            cwd = os.readlink(f"/proc/{owner_pid}/cwd")
            |        except OSError:
            |            cwd = ""
            |    if not cwd or not os.path.isdir(cwd):
            |        cwd = os.path.expanduser("~")
            |
            |    new_args = []
            |    r_set = False
            |    i = 0
            |    while i < len(orig_args):
            |        a = orig_args[i]
            |        if a in ("--resume", "-r"):
            |            if i + 1 < len(orig_args) and not orig_args[i + 1].startswith("-"):
            |                i += 1
            |            if sid and not r_set:
            |                new_args.append(f"--resume={sid}")
            |                r_set = True
            |        elif a.startswith("--resume=") or a.startswith("-r="):
            |            if sid and not r_set:
            |                new_args.append(f"--resume={sid}")
            |                r_set = True
            |        else:
            |            new_args.append(a)
            |        i += 1
            |    if sid and not r_set:
            |        new_args.append(f"--resume={sid}")
            |
            |    log(f"stopping owner_pid={owner_pid} exe={exe}")
            |    time.sleep(0.8)
            |    try:
            |        os.kill(owner_pid, signal.SIGTERM)
            |    except ProcessLookupError:
            |        pass
            |    for _ in range(20):
            |        try:
            |            os.kill(owner_pid, 0)
            |        except ProcessLookupError:
            |            break
            |        time.sleep(0.5)
            |    else:
            |        try:
            |            os.kill(owner_pid, signal.SIGKILL)
            |        except ProcessLookupError:
            |            pass
            |    time.sleep(1.0)
            |
            |    candidates = [("primary", [exe] + new_args)]
            |    if sid:
            |        candidates.append(("minimal-resume", [exe, f"--resume={sid}"]))
            |    candidates.append(("plain-host", [exe]))
            |    if which_copilot and which_copilot != exe:
            |        candidates.append(("path-fallback", [which_copilot]))
            |
            |    for idx, (label, cmd) in enumerate(candidates):
            |        log(f"launching [{label}]: {cmd}")
            |        handle = spawn_with_pty(cmd, cwd, f"{int(time.time())}-{idx}")
            |        recovered_pid = None
            |        for _ in range(24):
            |            time.sleep(0.5)
            |            p = read_live_owner()
            |            if p and p != owner_pid:
            |                recovered_pid = p
            |                break
            |        if recovered_pid:
            |            log(f"recovered [{label}] new_owner_pid={recovered_pid}")
            |            break
            |        log(f"candidate [{label}] did not register a new owner within 12s; cleaning up and trying fallback")
            |        stop_candidate(handle)
            |        time.sleep(0.5)
            |finally:
            |    for p in (ready_file, script_path):
            |        try:
            |            os.remove(p)
            |        except OSError:
            |            pass
            |PYEOF
            |  exit 0
            |fi
            |
            |sleep 1
            |kill -TERM "${"$"}OWNER_PID" 2>/dev/null || true
            |i=0
            |while [ "${"$"}i" -lt 20 ] && kill -0 "${"$"}OWNER_PID" 2>/dev/null; do
            |  sleep 0.5
            |  i=${"$"}((i + 1))
            |done
            |kill -KILL "${"$"}OWNER_PID" 2>/dev/null || true
            |sleep 1
            |if [ -n "${"$"}PREF_CWD" ] && [ -d "${"$"}PREF_CWD" ]; then cd "${"$"}PREF_CWD" || true; fi
            |launch_sh() {
            |  if command -v screen >/dev/null 2>&1; then
            |    screen -dmS copilot-host "${"$"}@"
            |  elif command -v tmux >/dev/null 2>&1; then
            |    tmux new-session -d -s "copilot-host-$$" "${"$"}@"
            |  else
            |    nohup "${"$"}@" >/tmp/pilot-copilot-host.log 2>&1 </dev/null &
            |  fi
            |}
            |wait_new_owner() {
            |  k=0
            |  while [ "${"$"}k" -lt 24 ]; do
            |    sleep 0.5
            |    np=${"$"}(tr -d ' \t\r\n' < "${"$"}OWNER_FILE" 2>/dev/null || true)
            |    case "${"$"}np" in
            |      ''|*[!0-9]*) ;;
            |      *) if [ "${"$"}np" != "${"$"}OWNER_PID" ] && kill -0 "${"$"}np" 2>/dev/null; then return 0; fi ;;
            |    esac
            |    k=${"$"}((k + 1))
            |  done
            |  return 1
            |}
            |EXE_SH=${"$"}(command -v copilot 2>/dev/null || echo copilot)
            |if [ -n "${"$"}SID" ]; then
            |  launch_sh "${"$"}EXE_SH" "--resume=${"$"}SID"
            |  wait_new_owner || launch_sh "${"$"}EXE_SH"
            |else
            |  launch_sh "${"$"}EXE_SH"
            |fi
            |rm -f "${"$"}0" "${"$"}READY_FILE"
        """.trimMargin() + "\n"
    }

    /** PowerShell also ends a single-quoted string at the typographic quotes U+2018-U+201B (e.g. a folder "Bob’s repo"). */
    internal fun escapePowerShellSingleQuoted(value: String): String =
        value.replace(Regex("['\u2018\u2019\u201A\u201B]")) { it.value + it.value }

    private fun escapePosixSingleQuoted(value: String): String = value.replace("'", "'\"'\"'")
}

/**
 * Opens a short-lived silent AHP terminal on the currently connected host, dispatches a detached host-restart
 * launcher, and awaits its confirmation marker (`PILOT_RESTART_DISPATCHED`) or immediate transport drop.
 */
suspend fun AhpSessionClient.triggerHostRestartViaTerminal(
    targetSessionId: String,
    workingDirectory: String?,
    platformHint: String?
): Result<Unit> {
    val clientId = currentClientId ?: return Result.failure(IllegalStateException("尚未连接到宿主机"))
    val safeId = targetSessionId.trim()
    if (safeId.isNotEmpty() && !AhpHostRestart.isSafeSessionId(safeId)) {
        return Result.failure(IllegalArgumentException("会话 ID 格式无效，已中止重启"))
    }
    val cleanCwd = AhpHostRestart.sanitizeWorkingDirectory(workingDirectory)
    val uri = "ahp-terminal:/pilot-restart-${UUID.randomUUID()}"

    val outputLock = Any()
    val outputBuf = StringBuilder()
    var observedTitle: String? = null
    val readySignal = CompletableDeferred<Unit>()
    val resultSignal = CompletableDeferred<Result<Unit>>()
    var commandSent = false

    fun inspectOutput(chunk: String) {
        if (chunk.isEmpty()) return
        val full = synchronized(outputLock) {
            outputBuf.append(chunk)
            if (outputBuf.length > 16_000) outputBuf.delete(0, outputBuf.length - 8_000)
            outputBuf.toString()
        }
        if (!readySignal.isCompleted) readySignal.complete(Unit)
        if (!commandSent || resultSignal.isCompleted) return
        val parsed = AhpHostRestart.parseMarkerOutcome(full)
        if (parsed != null) {
            resultSignal.complete(parsed)
        }
    }

    internalTerminalActionSinks[uri] = { action ->
        when (action["type"]?.jsonPrimitive?.contentOrNull) {
            "terminal/data" -> {
                val data = action["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val before = synchronized(outputLock) { outputBuf.takeLast(3).toString() }
                val queries = AhpTerminalParser.cursorQueriesIn(data, before)
                repeat(queries) { answerCursorQuery(uri) }
                inspectOutput(data)
            }
            "terminal/titleChanged" -> {
                observedTitle = action["title"]?.jsonPrimitive?.contentOrNull
                if (!readySignal.isCompleted) readySignal.complete(Unit)
            }
            "terminal/exited" -> {
                if (commandSent && !resultSignal.isCompleted) {
                    val outcome = synchronized(outputLock) { AhpHostRestart.parseMarkerOutcome(outputBuf.toString(), endOfOutput = true) }
                    if (outcome != null) {
                        resultSignal.complete(outcome)
                    } else if (_state.value.phase != ConnectionPhase.CONNECTED) {
                        resultSignal.complete(Result.success(Unit))
                    } else {
                        resultSignal.complete(
                            Result.failure(IllegalStateException("宿主机终端提前退出且未收到重启确认（原宿主机保持在线）"))
                        )
                    }
                }
            }
        }
    }

    var terminalCreated = false
    var shouldDisposeTerminal = true
    try {
        try {
            rpcCall(
                "createTerminal",
                buildJsonObject {
                    put("channel", uri)
                    putJsonObject("claim") {
                        put("kind", "client")
                        put("clientId", clientId)
                    }
                    put("name", "Pilot Host Restart")
                    cleanCwd?.let { put("cwd", toFileUri(it)) }
                    put("cols", 120)
                    put("rows", 24)
                },
                timeoutMs = 15_000
            )
        } catch (e: AhpRpcException) {
            throw e
        } catch (e: Throwable) {
            // Cancelled (chat left, logout) or unanswered: the host may still create the shell, which nobody disposed.
            terminalCreated = true
            throw e
        }
        terminalCreated = true

        val buffer = mutableListOf<Pair<Long?, JsonObject>>()
        pendingExtraActions[uri] = buffer
        val subRes = rpcCall("subscribe", buildJsonObject { put("channel", uri) }, timeoutMs = 15_000).jsonObject
        val snap = (subRes["snapshot"] as? JsonObject)?.get("state") as? JsonObject
        val snapTitle = snap?.get("title")?.jsonPrimitive?.contentOrNull
        if (!snapTitle.isNullOrBlank()) observedTitle = snapTitle
        val snapOutput = AhpTerminalParser.parseTerminalSnapshot(uri, snap, "Pilot Host Restart").output
        if (snapOutput.isNotEmpty()) {
            if (AhpTerminalParser.awaitsCursorReply(snapOutput)) answerCursorQuery(uri)
            inspectOutput(snapOutput)
        }
        val fromSeq = (subRes["snapshot"] as? JsonObject)?.get("fromSeq")?.jsonPrimitive?.longOrNull
        flushBufferedActions(uri, buffer, fromSeq) { action ->
            internalTerminalActionSinks[uri]?.invoke(action)
        }

        withTimeoutOrNull(1_200L) { readySignal.await() }
        delay(250L)

        val initialOut = synchronized(outputLock) { outputBuf.toString() }
        val isWindows = AhpHostRestart.isWindowsHost(
            platform = platformHint,
            workingDirectory = workingDirectory,
            terminalTitle = observedTitle,
            initialOutput = initialOut
        )
        val cmd = AhpHostRestart.buildLauncherCommand(
            isWindows = isWindows,
            targetSessionId = safeId,
            workingDirectory = cleanCwd
        )
        onDiagEvent?.invoke("AhpPerf", "hostRestart dispatch isWindows=$isWindows cmdLen=${cmd.length} session=$safeId")
        commandSent = true
        val sent = dispatchClientAction(uri, "terminal/input") { put("data", "$cmd\r") }
        if (!sent) {
            return Result.failure(IllegalStateException("无法向宿主机终端发送重启指令（连接已断开）"))
        }

        val outcome = withTimeoutOrNull(12_000L) { resultSignal.await() }
            ?: synchronized(outputLock) { AhpHostRestart.parseMarkerOutcome(outputBuf.toString(), endOfOutput = true) }
        if (outcome != null) {
            if (outcome.isSuccess) shouldDisposeTerminal = false
            return outcome
        }

        // If the host disconnected before echoing the marker, the restart already took effect.
        if (_state.value.phase != ConnectionPhase.CONNECTED) {
            shouldDisposeTerminal = false
            return Result.success(Unit)
        }
        return Result.failure(IllegalStateException("宿主机终端未在 12 秒内响应重启指令"))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (commandSent && _state.value.phase != ConnectionPhase.CONNECTED) {
            shouldDisposeTerminal = false
            return Result.success(Unit)
        }
        return Result.failure(e)
    } finally {
        internalTerminalActionSinks.remove(uri)
        pendingExtraActions.remove(uri)
        runCatching { rpcNotify("unsubscribe", buildJsonObject { put("channel", uri) }) }
        if (terminalCreated && shouldDisposeTerminal) {
            runCatching { rpcCall("disposeTerminal", buildJsonObject { put("channel", uri) }, timeoutMs = 5_000) }
        }
    }
}
