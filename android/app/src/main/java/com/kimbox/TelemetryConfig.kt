package com.kimbox

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 内置引擎第一方遥测开关：KCC 2.11.0 默认开启（config.get("telemetry") !== false），
 * 根级 `telemetry = false` 或环境变量 `KIMI_DISABLE_TELEMETRY=1` 可关闭。
 * 通过 ConfigToml 只改根级 telemetry 键，其余配置、注释与内联表逐字保留。
 */
object TelemetryConfig {
    fun isEnabled(configText: String): Boolean =
        ConfigToml.parse(configText).get(emptyList(), "telemetry") != false

    /** 开启时删除显式键回到上游默认（开启）；关闭时写 `telemetry = false` */
    fun withEnabled(configText: String, enabled: Boolean): String {
        val toml = ConfigToml.parse(configText)
        toml.set(emptyList(), "telemetry", if (enabled) null else false)
        return toml.toText()
    }

    fun readConfig(file: File): String = if (file.isFile) file.readText() else ""

    fun writeEnabled(file: File, enabled: Boolean) {
        val updated = withEnabled(readConfig(file), enabled)
        writeAtomically(file, updated)
    }

    internal fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeText(content)
            if (target.exists()) {
                try {
                    Files.setPosixFilePermissions(tmp.toPath(), Files.getPosixFilePermissions(target.toPath()))
                } catch (_: Throwable) {}
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
