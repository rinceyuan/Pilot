package io.github.rinceyuan.pilot.data

import android.content.Context
import android.os.Process
import android.util.Log
import io.github.rinceyuan.pilot.BuildConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug and lite builds only (BuildConfig.DEV_TOOLS): streams this process's own logcat into rolling files so connection problems can be
 * inspected after the fact, even when the device logcat buffer was cleared or rotated.
 *
 * Files: `<external files>/logs/pilot.log` (+ `.1`, `.2`). Pull with
 * `adb pull /sdcard/Android/data/io.github.rinceyuan.pilot/files/logs`.
 */
object DebugLogRecorder {
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val KEEP_FILES = 3
    private val started = AtomicBoolean(false)

    fun startIfDebug(context: Context) {
        if (!BuildConfig.DEV_TOOLS || !started.compareAndSet(false, true)) return
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply { mkdirs() }
        Thread({ record(dir) }, "pilot-log-recorder").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun record(dir: File) {
        val pid = Process.myPid()
        val current = File(dir, "pilot.log")
        try {
            current.appendText("===== process $pid started (versionName=${BuildConfig.VERSION_NAME}) =====\n")
            // An app may always read its own process's logs; -T 1 starts from now instead of replaying the buffer.
            val proc = ProcessBuilder("logcat", "-v", "threadtime", "--pid=$pid", "-T", "1")
                .redirectErrorStream(true)
                .start()
            var out: java.io.BufferedWriter? = null
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    out = java.io.FileOutputStream(current, true).bufferedWriter()
                    var written = current.length()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (isNoise(line)) continue
                        val writer = out ?: break
                        // Same redaction as the diagnostics log: these files can be pulled or shared too.
                        writer.write(ConnectionDiagnosticsLog.redactSensitive(line))
                        writer.newLine()
                        written += line.toByteArray(Charsets.UTF_8).size + 1
                        // Flush whenever logcat has nothing more queued so the latest lines are always on disk
                        if (!reader.ready()) writer.flush()
                        if (written >= MAX_FILE_BYTES) {
                            writer.close()
                            out = null
                            rotate(dir)
                            out = java.io.FileOutputStream(current, true).bufferedWriter()
                            written = 0L
                        }
                    }
                }
            } finally {
                runCatching { out?.close() }
                runCatching { proc.destroy() }
            }
        } catch (t: Throwable) {
            Log.w("DebugLogRecorder", "log recorder stopped: ${t.message}")
        }
    }

    private fun rotate(dir: File) {
        for (i in KEEP_FILES - 1 downTo 1) {
            val src = if (i == 1) File(dir, "pilot.log") else File(dir, "pilot.log.${i - 1}")
            val dst = File(dir, "pilot.log.$i")
            if (src.exists()) {
                dst.delete()
                src.renameTo(dst)
            }
        }
    }

    // Framework / MIUI window, IME and animation chatter: over a third of the file and never useful for
    // connection problems; dropping it keeps several times more history within the same rotation budget.
    private val noiseTags = listOf(
        " ViewRootImplStubImpl:", " MIUIInput:", " VRI[", " InsetsController:", " ImeTracker:",
        " ViewRootImpl:", " WindowOnBackDispatcher:", " InterceptorProxy", " Surface :", " BLASTBufferQueue",
        " InputMethodManager", " HandWritingStubImpl", " ScrollerOptimizationManager", " ForceDarkHelper"
    )

    private fun isNoise(line: String): Boolean =
        line.contains("IAccessibilityInteractionConnectionCallback") ||
            line.contains("BufferQueue") ||
            line.contains("Choreographer") ||
            noiseTags.any { line.contains(it) }
}
