package io.github.rinceyuan.pilot.data

import android.content.Context
import android.os.Build
import io.github.rinceyuan.pilot.BuildConfig
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Release-safe, strictly bounded, privacy-redacted connection diagnostics ring log.
 *
 * Stores structured network/lifecycle/connection events under `noBackupFilesDir/diag/` so users can
 * export a `.log` file from Release builds without needing `adb`. Builds with [BuildConfig.DEV_TOOLS] keep it in
 * `<external files>/diag/` instead, readable over adb without `run-as` (lite is not debuggable).
 * Never records chat contents or prompts, and strips tokens/secrets before writing and on export.
 */
class ConnectionDiagnosticsLog internal constructor(
    private val logDir: File,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val clock: () -> Instant = Instant::now
) {
    private val lock = Any()

    fun record(tag: String, message: String) {
        val fullMsg = redactSensitive(message).replace('\n', ' ').replace('\r', ' ').trim()
        if (fullMsg.isEmpty()) return
        // One line larger than a file would overflow the two-file bound (a long RPC error, a huge list).
        val cleanMsg = if (fullMsg.length > MAX_LINE_CHARS) fullMsg.take(MAX_LINE_CHARS) + "…(+${fullMsg.length - MAX_LINE_CHARS})" else fullMsg
        val ts = TIME_FMT.format(clock())
        val line = "$ts [$tag] $cleanMsg\n"
        val lineByteSize = line.toByteArray(Charsets.UTF_8).size
        synchronized(lock) {
            runCatching {
                if (!logDir.exists()) logDir.mkdirs()
                val current = File(logDir, CURRENT_FILE)
                if (current.exists() && current.length() + lineByteSize > maxFileBytes) {
                    rotateLocked()
                }
                current.appendText(line, Charsets.UTF_8)
            }
        }
    }

    fun exportText(
        versionName: String = BuildConfig.VERSION_NAME,
        sdkInt: Int = Build.VERSION.SDK_INT,
        deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    ): String {
        val exportedAt = TIME_FMT.format(clock())
        val body = synchronized(lock) {
            buildString {
                val archived = File(logDir, ARCHIVED_FILE)
                if (archived.isFile) {
                    runCatching { append(archived.readText(Charsets.UTF_8)) }
                }
                val current = File(logDir, CURRENT_FILE)
                if (current.isFile) {
                    runCatching { append(current.readText(Charsets.UTF_8)) }
                }
            }
        }
        val header = buildString {
            appendLine("=== Pilot Connection Diagnostics ===")
            appendLine("exported_at: $exportedAt")
            appendLine("app_version: $versionName")
            appendLine("android_sdk: $sdkInt")
            appendLine("device: $deviceModel")
            appendLine("====================================")
        }
        return if (body.isBlank()) {
            header + "(no diagnostic events recorded yet)\n"
        } else {
            header + redactSensitive(body)
        }
    }

    fun clear() {
        synchronized(lock) {
            runCatching {
                File(logDir, CURRENT_FILE).delete()
                File(logDir, ARCHIVED_FILE).delete()
            }
        }
    }

    private fun rotateLocked() {
        val archived = File(logDir, ARCHIVED_FILE)
        val current = File(logDir, CURRENT_FILE)
        if (archived.exists()) archived.delete()
        if (current.exists() && !current.renameTo(archived)) {
            runCatching { current.copyTo(archived, overwrite = true) }
            runCatching { current.delete() }
        }
    }

    companion object {
        private const val DIR_NAME = "diag"
        private const val CURRENT_FILE = "pilot-diag.log"
        private const val ARCHIVED_FILE = "pilot-diag.log.1"
        internal const val MAX_FILE_BYTES = 256L * 1024L // 2 files * 256 KB = 512 KB total cap
        internal const val MAX_LINE_CHARS = 4000
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

        private val GITHUB_TOKEN_REGEX = Regex("""\b(gh[opusr]_[A-Za-z0-9_]{8,}|github_pat_[A-Za-z0-9_]{8,})\b""")
        private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{8,}""")
        private val HPKE_SEALED_REGEX = Regex("""copilot-sealed\.v1\.[^\s,"'}]+""")
        private val QUERY_SECRET_REGEX = Regex("""(?i)(access_token|reconnectionToken|token)=[^&\s,"'}]+""")
        private val JSON_SECRET_REGEX = Regex("""(?i)"(access_token|reconnectionToken|token|authorization)"\s*:\s*"[^"]+"""")

        fun create(context: Context): ConnectionDiagnosticsLog {
            val appCtx = context.applicationContext
            val internal = File(appCtx.noBackupFilesDir, DIR_NAME)
            val external = if (BuildConfig.DEV_TOOLS) appCtx.getExternalFilesDir(DIR_NAME) else null
            if (external != null) moveLogFiles(internal, external)
            return ConnectionDiagnosticsLog(external ?: internal)
        }

        /** Carries the log over once when it moves to [to] (e.g. the first start of a build with DEV_TOOLS). */
        internal fun moveLogFiles(from: File, to: File) {
            for (name in listOf(ARCHIVED_FILE, CURRENT_FILE)) {
                val old = File(from, name)
                if (!old.isFile) continue
                runCatching {
                    to.mkdirs()
                    val target = File(to, name)
                    if (!target.exists()) old.copyTo(target)
                    old.delete()
                }
            }
        }

        internal fun redactSensitive(input: String): String {
            var out = GITHUB_TOKEN_REGEX.replace(input, "[REDACTED_TOKEN]")
            out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
            out = HPKE_SEALED_REGEX.replace(out, "copilot-sealed.v1.[REDACTED]")
            out = QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}=[REDACTED]" }
            out = JSON_SECRET_REGEX.replace(out) { m -> "\"${m.groupValues[1]}\":\"[REDACTED]\"" }
            return out
        }
    }
}

/**
 * Tracks per-session attach latency and per-step timing breakdown from [ConnectionPhase] transitions,
 * emitting a single structured `attachPerf` line when an attach completes or fails.
 */
internal class SessionAttachPerfTracker(
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private var trackingSession: String? = null
    private var startedAtMs: Long = 0L
    @Volatile private var cachedHit: Boolean = false
    // The session whose attach started from cached turns: they reach the state only after its first CONNECTING,
    // so "turns > 0 at the start" counted 37 of 104 cached attaches as misses.
    @Volatile private var cachedTurnsFor: String? = null
    private var currentStepLabel: String? = null
    private var currentStepStartedMs: Long = 0L
    private val completedSteps = mutableListOf<Pair<String, Long>>()

    fun onState(
        phase: ConnectionPhase,
        sessionUri: String?,
        activeStepLabel: String?,
        turnCount: Int,
        errorMessage: String?
    ): String? {
        val now = clockMs()
        when (phase) {
            ConnectionPhase.CONNECTING -> {
                val isNewAttempt = startedAtMs == 0L ||
                    (sessionUri != null && trackingSession != null && sessionUri != trackingSession)
                if (isNewAttempt) {
                    trackingSession = sessionUri
                    startedAtMs = now
                    cachedHit = turnCount > 0 || cachedTurnsFor == sessionUri
                    currentStepLabel = null
                    currentStepStartedMs = now
                    completedSteps.clear()
                } else if (trackingSession == null && sessionUri != null) {
                    trackingSession = sessionUri
                }
                val cleanStep = activeStepLabel?.substringBefore(':')?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanStep != null && cleanStep != currentStepLabel) {
                    flushCurrentStep(now)
                    currentStepLabel = cleanStep
                    currentStepStartedMs = now
                }
                return null
            }
            ConnectionPhase.CONNECTED,
            ConnectionPhase.READ_ONLY_HISTORY,
            ConnectionPhase.ERROR -> {
                if (startedAtMs == 0L) return null
                flushCurrentStep(now)
                val totalMs = (now - startedAtMs).coerceAtLeast(0L)
                val session = sessionUri ?: trackingSession ?: "<unknown>"
                val stepsSummary = completedSteps.joinToString(", ") { (label, ms) -> "$label=${ms}ms" }
                val errSuffix = if (phase == ConnectionPhase.ERROR && !errorMessage.isNullOrBlank()) {
                    " error=${errorMessage.take(120)}"
                } else ""
                val wasCached = cachedHit
                reset()
                return "attachPerf outcome=$phase session=$session totalMs=${totalMs}ms " +
                    "cachedHit=$wasCached turns=$turnCount steps=[$stepsSummary]$errSuffix"
            }
            ConnectionPhase.DISCONNECTED -> {
                reset()
                return null
            }
        }
    }

    /** The client began attaching [sessionUri] with [cachedTurns] cached turns. */
    fun noteAttachStart(sessionUri: String, cachedTurns: Int) {
        cachedTurnsFor = sessionUri.takeIf { cachedTurns > 0 }
        if (cachedTurns > 0 && trackingSession == sessionUri) cachedHit = true
    }

    private fun flushCurrentStep(now: Long) {
        val label = currentStepLabel ?: return
        val elapsed = (now - currentStepStartedMs).coerceAtLeast(0L)
        completedSteps.add(label to elapsed)
        currentStepLabel = null
    }

    private fun reset() {
        trackingSession = null
        startedAtMs = 0L
        cachedHit = false
        currentStepLabel = null
        currentStepStartedMs = 0L
        completedSteps.clear()
    }
}
