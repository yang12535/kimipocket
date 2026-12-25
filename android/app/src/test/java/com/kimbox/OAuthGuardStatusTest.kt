package com.kimbox

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OAuthGuardStatusTest {
    @Test fun picksLatestGuardEvent() {
        val log = """
            [kimbox-oauth] {"time":"2026-12-25T00:00:00Z","event":"guard_enabled"}
            engine banner
        """.trimIndent()
        assertEquals(OAuthGuardStatus.State.ENABLED, OAuthGuardStatus.stateFromLog(log))
        val upgraded = log + "\n[kimbox-oauth] {\"time\":\"2026-12-25T01:00:00Z\",\"event\":\"unsupported_engine\"}\n"
        assertEquals(OAuthGuardStatus.State.UNSUPPORTED, OAuthGuardStatus.stateFromLog(upgraded))
        val noDiag = upgraded + "\n[kimbox-oauth] {\"time\":\"2026-12-25T02:00:00Z\",\"event\":\"guard_enabled_no_diag\"}\n"
        assertEquals(OAuthGuardStatus.State.ENABLED_NO_DIAG, OAuthGuardStatus.stateFromLog(noDiag))
        assertEquals(OAuthGuardStatus.State.UNKNOWN, OAuthGuardStatus.stateFromLog("no events"))
    }

    @Test fun readsTailAndFiltersGuardLines() {
        val dir = Files.createTempDirectory("kp-oauth-status").toFile()
        try {
            val f = File(dir, "kimi.log")
            f.writeText("x".repeat(5000) + "\n[kimbox-oauth] {\"event\":\"unsupported_engine\"}\n")
            assertEquals(OAuthGuardStatus.State.UNSUPPORTED, OAuthGuardStatus.stateFromFile(f, maxBytes = 200))
            assertEquals(1, OAuthGuardStatus.recentGuardLines(OAuthGuardStatus.readTail(f)).size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
