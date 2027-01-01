package com.kimbox

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/** 独立升级 KCC。调用方持有 RuntimeInstaller 锁，启动引擎之前执行。 */
internal object EngineInstaller {
    const val RELATIVE = "lib/node_modules/@moonshot-ai/kimi-code"
    const val MIN_FREE = 96L * 1024 * 1024
    private const val MARKER = ".kimbox-engine"
    // v0.6.0 / CI3 的原装文件树。旧包无 marker，不能仅凭版本号覆盖 npm 自装版。
    private const val LEGACY = "c4be912f0b2a5ff55577e6dc1fed690adfbe02d875298f1f9b5391c82f22727d"

    private fun complete(dir: File): Boolean =
        listOf("package.json", "dist/main.mjs", "dist/app.mjs", "web-dist/index.html").all {
            val f = File(dir, it)
            f.isFile && f.length() > 0 && f.canonicalFile == f.absoluteFile
        } && File(dir, "dist/main.mjs").canExecute()

    // 仅迁移旧版本时遍历，避免每次启动都读取几十 MB。
    internal fun fingerprint(dir: File): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val names = ArrayList<String>()
        Files.walk(dir.toPath()).use { paths ->
            val iter = paths.iterator()
            while (iter.hasNext()) {
                val path = iter.next()
                if (Files.isSymbolicLink(path)) return null
                if (Files.isDirectory(path)) continue
                if (!Files.isRegularFile(path)) return null
                val name = dir.toPath().relativize(path).toString()
                if (name != MARKER) names.add(name)
            }
        }
        val buffer = ByteArray(64 * 1024)
        for (name in names.sorted()) {
            digest.update(name.toByteArray())
            digest.update(0.toByte())
            val hash = MessageDigest.getInstance("SHA-256")
            File(dir, name).inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            digest.update(hash.digest())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun ensure(ctx: Context, usr: File, free: Long, verified: Boolean = false) {
        val manifest = ctx.assets.open(AssetHashVerifier.MANIFEST_ASSET).bufferedReader().use { it.readText() }
        val sha = AssetHashVerifier.parseExpectedHash(manifest, "engine.pkg")
            ?: throw IOException("缺少 engine.pkg 哈希")
        install(usr, free, sha) { stage ->
            RuntimeInstaller.extractTarGz(ctx, "engine.pkg", stage, verified)
        }
    }

    internal fun install(usr: File, free: Long, sha: String, unpack: (File) -> Unit) {
        val live = File(usr.canonicalFile, RELATIVE)
        val parent = live.parentFile!!
        if (parent.canonicalFile != parent) throw IOException("引擎目录经过符号链接，停止自动升级")
        val old = File(parent, ".kimbox-engine-previous")
        val stage = File(parent, ".kimbox-engine-staging")
        fun move(from: File, to: File) {
            if (to.exists() || !from.renameTo(to)) throw IOException("引擎切换失败：$from → $to")
        }
        if (Files.isSymbolicLink(old.toPath()) || Files.isSymbolicLink(stage.toPath()))
            throw IOException("引擎临时目录异常")
        if (Files.isSymbolicLink(live.toPath())) return // npm link
        if (old.exists()) {
            // 进程在两次改名之间退出，或新目录已就位但备份还未清理。
            if (!live.exists()) move(old, live)
            else if (complete(live) && File(live, MARKER).isFile) {
                if (!deleteRecursivelyNoFollow(old)) throw IOException("无法清理旧引擎备份")
            } else throw IOException("保留引擎备份，请检查 $old")
        }
        if (stage.exists() && !deleteRecursivelyNoFollow(stage)) throw IOException("无法清理引擎临时目录")
        var backup = old
        if (live.exists()) {
            val marker = File(live, MARKER)
            if (Files.isSymbolicLink(marker.toPath())) return
            val info = if (marker.isFile) marker.readLines() else emptyList()
            if (info.firstOrNull() == sha) {
                if (complete(live)) return
                // 本版管理的引擎损坏，仅修复引擎，另存原目录以保留可能的本地修改。
                backup = File(parent, ".kimbox-engine-damaged-" + java.util.UUID.randomUUID())
            } else {
                // 未知目录即使没有 main.mjs 也可能是自装版，不能直接覆盖。
                if (info.isEmpty() && File(live, "dist/main.mjs").length() != 24740137L) return
                if (fingerprint(live) != (info.getOrNull(1) ?: LEGACY)) return
            }
        }
        if (free < MIN_FREE) throw IOException("引擎升级空间不足，至少需要 96 MB")
        if (!stage.mkdirs()) throw IOException("无法创建引擎临时目录")
        try {
            unpack(stage)
            val next = File(stage, "package")
            if (!complete(next)) throw IOException("新引擎缺少启动文件或 Web 资源")
            val hash = fingerprint(next) ?: throw IOException("引擎含有异常链接")
            File(next, MARKER).writeText("$sha\n$hash\n")
            if (live.exists()) move(live, backup)
            try {
                move(next, live)
            } catch (failure: IOException) {
                if (backup.exists() && !live.exists()) move(backup, live)
                throw failure
            }
            if (old.exists()) deleteRecursivelyNoFollow(old)
        } finally {
            deleteRecursivelyNoFollow(stage)
        }
    }
}
