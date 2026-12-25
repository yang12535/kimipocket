package com.kimbox

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class TelemetryConfigTest {
    private val sample = """
        # user comment with api secret note
        default_model = "my-model"
        telemetry = true

        [providers.kimi]
        type = "kimi"
        api_key = "sk-plaintext-should-stay"

        [models.my-model]
        provider = "kimi"
        model = "kimi-for-coding"
    """.trimIndent() + "\n"

    @Test fun defaultIsEnabledWhenKeyMissingOrTrue() {
        assertTrue(TelemetryConfig.isEnabled(""))
        assertTrue(TelemetryConfig.isEnabled("default_model = \"x\"\n"))
        assertTrue(TelemetryConfig.isEnabled(sample))
        assertFalse(TelemetryConfig.isEnabled("telemetry = false\ndefault_model = \"x\"\n"))
    }

    @Test fun disableAndReenablePreserveOtherKeysCommentsAndTables() {
        val disabled = TelemetryConfig.withEnabled(sample, false)
        assertFalse(TelemetryConfig.isEnabled(disabled))
        val parsed = ConfigToml.parse(disabled)
        assertEquals("my-model", parsed.get(emptyList(), "default_model"))
        assertEquals("sk-plaintext-should-stay", parsed.get(listOf("providers", "kimi"), "api_key"))
        assertEquals("kimi-for-coding", parsed.get(listOf("models", "my-model"), "model"))
        assertTrue(disabled.contains("# user comment with api secret note"))
        assertEquals(1, Regex("(?m)^telemetry\\s*=").findAll(disabled).count())

        val reenabled = TelemetryConfig.withEnabled(disabled, true)
        assertTrue(TelemetryConfig.isEnabled(reenabled))
        assertEquals(0, Regex("(?m)^telemetry\\s*=").findAll(reenabled).count())
        assertEquals("sk-plaintext-should-stay", ConfigToml.parse(reenabled).get(listOf("providers", "kimi"), "api_key"))
    }

    @Test fun writeEnabledCreatesFileAtomicallyAndLeavesNoTempFiles() {
        val dir = Files.createTempDirectory("kp-telemetry").toFile()
        try {
            val f = File(dir, ".kimi-code/config.toml")
            TelemetryConfig.writeEnabled(f, false)
            assertFalse(TelemetryConfig.isEnabled(f.readText()))
            assertEquals(listOf("config.toml"), f.parentFile!!.list()!!.toList())
            Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
            TelemetryConfig.writeEnabled(f, true)
            assertTrue(TelemetryConfig.isEnabled(f.readText()))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(f.toPath()))
        } finally {
            dir.deleteRecursively()
        }
    }
}
