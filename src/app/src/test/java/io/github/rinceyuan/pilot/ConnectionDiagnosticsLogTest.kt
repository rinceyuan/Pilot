package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ConnectionDiagnosticsLog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class ConnectionDiagnosticsLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun redactSensitive_stripsAllTokenPatterns() {
        val raw = "auth=Bearer eyJhbGciOiJIUzI1NiJ9.abc " +
            "gh=gho_1234567890abcdef pat=github_pat_abcdef123456 " +
            "sealed=copilot-sealed.v1.key1.ABCDEF12345 " +
            "url=wss://host?access_token=secret123&reconnectionToken=rec456 " +
            """body={"access_token":"jsonSecret789","authorization":"tok999"}"""
        val redacted = ConnectionDiagnosticsLog.redactSensitive(raw)

        assertFalse(redacted.contains("eyJhbGci"))
        assertFalse(redacted.contains("gho_1234"))
        assertFalse(redacted.contains("github_pat_"))
        assertFalse(redacted.contains("ABCDEF12345"))
        assertFalse(redacted.contains("secret123"))
        assertFalse(redacted.contains("rec456"))
        assertFalse(redacted.contains("jsonSecret789"))
        assertFalse(redacted.contains("tok999"))
        assertTrue(redacted.contains("[REDACTED_TOKEN]"))
        assertTrue(redacted.contains("Bearer [REDACTED]"))
        assertTrue(redacted.contains("copilot-sealed.v1.[REDACTED]"))
        assertTrue(redacted.contains("access_token=[REDACTED]"))
        assertTrue(redacted.contains("reconnectionToken=[REDACTED]"))
        assertTrue(redacted.contains(""""access_token":"[REDACTED]""""))
        assertTrue(redacted.contains(""""authorization":"[REDACTED]""""))
    }

    @Test
    fun moveLogFiles_carriesTheLogOverOnceAndLeavesOtherFiles() {
        val from = tempFolder.newFolder("internal")
        val to = java.io.File(tempFolder.root, "external")
        java.io.File(from, "pilot-diag.log").writeText("old current\n")
        java.io.File(from, "pilot-diag.log.1").writeText("old archived\n")
        java.io.File(from, "dns_cache.txt").writeText("dns")
        ConnectionDiagnosticsLog.moveLogFiles(from, to)
        val log = ConnectionDiagnosticsLog(to)
        assertTrue(log.exportText("v", 1, "d").contains("old archived\nold current\n"))
        assertFalse(java.io.File(from, "pilot-diag.log").exists())
        assertTrue("other files stay", java.io.File(from, "dns_cache.txt").exists())

        // A later leftover never overwrites the moved log.
        java.io.File(from, "pilot-diag.log").writeText("stale\n")
        ConnectionDiagnosticsLog.moveLogFiles(from, to)
        assertFalse(log.exportText("v", 1, "d").contains("stale"))
    }

    @Test
    fun oneHugeEvent_staysWithinTheFileBound() {
        val dir = tempFolder.newFolder("diag-huge")
        val log = ConnectionDiagnosticsLog(dir)
        log.record("AhpPerf", "x".repeat(1_000_000))
        val size = java.io.File(dir, "pilot-diag.log").length()
        assertTrue("one line of $size bytes", size <= ConnectionDiagnosticsLog.MAX_FILE_BYTES)
    }

    @Test
    fun recordRotateExportAndClear_enforcesBoundedSizeAndPreservesOrder() {
        val dir = tempFolder.newFolder("diag")
        var step = 0L
        val log = ConnectionDiagnosticsLog(
            logDir = dir,
            maxFileBytes = 200L,
            clock = { Instant.ofEpochSecond(1_700_000_000L + step++) }
        )

        repeat(15) { i ->
            log.record("PilotConn", "event-$i detail=Unable to resolve host api.github.com token=gho_secret1234567890")
        }

        val totalSize = dir.listFiles().orEmpty().sumOf { it.length() }
        assertTrue("Expected bounded rolling log <= 512 bytes, got $totalSize", totalSize <= 512L)

        val exported = log.exportText(versionName = "1.0.1", sdkInt = 35, deviceModel = "TestDevice")
        assertTrue(exported.contains("app_version: 1.0.1"))
        assertTrue(exported.contains("event-14"))
        assertFalse(exported.contains("gho_secret"))

        log.clear()
        val afterClear = log.exportText(versionName = "1.0.1", sdkInt = 35, deviceModel = "TestDevice")
        assertTrue(afterClear.contains("no diagnostic events recorded yet"))
    }

    @Test
    fun sessionAttachPerfTracker_emitsTotalAndPerStepBreakdown() {
        var now = 10_000L
        val tracker = io.github.rinceyuan.pilot.data.SessionAttachPerfTracker(clockMs = { now })

        // Step 1 starts with cached turns already visible
        tracker.onState(
            phase = io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTING,
            sessionUri = "ahp-session:/s1",
            activeStepLabel = "申请连接票据: ...",
            turnCount = 12,
            errorMessage = null
        )
        now += 250L
        tracker.onState(
            phase = io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTING,
            sessionUri = "ahp-session:/s1",
            activeStepLabel = "建立实时通道: ...",
            turnCount = 12,
            errorMessage = null
        )
        now += 400L
        val summary = tracker.onState(
            phase = io.github.rinceyuan.pilot.data.ConnectionPhase.CONNECTED,
            sessionUri = "ahp-session:/s1",
            activeStepLabel = null,
            turnCount = 15,
            errorMessage = null
        )
        assertTrue(summary != null)
        assertTrue(summary!!.contains("outcome=CONNECTED"))
        assertTrue(summary.contains("totalMs=650ms"))
        assertTrue(summary.contains("cachedHit=true"))
        assertTrue(summary.contains("turns=15"))
        assertTrue(summary.contains("申请连接票据=250ms"))
        assertTrue(summary.contains("建立实时通道=400ms"))
    }
}
