package com.kimbox

import android.content.Context
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * 运行时重解压（RUNTIME_VERSION 升级或变砖自愈）前的差量环境备份。
 *
 * 设计取舍：不打包整棵 usr/（几百 MB 旧二进制回灌会污染新引擎），而是备份
 *  1) dpkg 自装包清单（对比内置基线包名，得出非预装的 extraPackages）与 dpkg status 原文；
 *  2) usr/etc 与 usr/local 下的用户配置文件和自定义脚本（有单文件/总量上限）。
 * 产物放在 filesDir/env-backups/（绝不放 cacheDir，也不放会被重解压的 usr 里）。
 * 备份失败绝不阻断运行时升级或自愈；小红点在重解压成功后才展示，用户点开看过即消。
 */
internal object RuntimeEnvBackup {
    private const val TAG = "kimbox"
    const val BACKUP_DIR_NAME = "env-backups"
    const val LATEST_FILE_NAME = "latest.json"
    const val BASELINE_ASSET = "baseline-packages.json"
    const val MAX_BACKUPS_KEPT = 3
    const val MAX_SINGLE_FILE_BYTES = 2L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024

    data class PackageVersion(val name: String, val version: String)

    data class BackupSummary(
        val archiveFile: File,
        val manifestFile: File,
        val promptFile: File,
        val manifestJson: JSONObject,
        val extraPackages: List<PackageVersion>,
        val prompt: String,
    )

    data class LatestState(
        val archiveFile: File,
        val manifestFile: File,
        val promptFile: File,
        val createdAt: String,
        val reason: String,
        val extraPackageCount: Int,
        val extraPackagesSummary: String,
        val archiveBytes: Long,
        val unviewed: Boolean,
        val prompt: String,
    )

    fun backupDir(ctx: Context): File = File(ctx.filesDir, BACKUP_DIR_NAME)

    fun parseInstalledPackages(statusText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var name: String? = null
        var version = ""
        var installed = false
        fun flush() {
            val n = name
            if (installed && n != null) out[n] = version
            name = null
            version = ""
            installed = false
        }
        for (line in statusText.lineSequence()) {
            when {
                line.startsWith("Package:") -> {
                    flush()
                    name = line.substringAfter(':').trim().ifEmpty { null }
                }
                line.startsWith("Version:") -> version = line.substringAfter(':').trim()
                line.startsWith("Status:") -> installed = line.substringAfter(':').trim() == "install ok installed"
                line.isBlank() -> flush()
            }
        }
        flush()
        return out
    }

    fun computeExtraPackages(installed: Map<String, String>, baselineNames: Set<String>): List<PackageVersion> =
        installed.filterKeys { it !in baselineNames }
            .map { (n, v) -> PackageVersion(n, v) }
            .sortedBy { it.name }

    fun computeChangedBaselineVersions(
        installed: Map<String, String>,
        baselineVersions: Map<String, String>,
    ): List<PackageVersion> =
        baselineVersions.mapNotNull { (name, baseVer) ->
            val cur = installed[name]
            if (cur != null && cur != baseVer) PackageVersion(name, cur) else null
        }.sortedBy { it.name }

    fun loadBaselinePackages(ctx: Context): Map<String, String> {
        return try {
            val text = ctx.assets.open(BASELINE_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
            parseBaselineJson(text)
        } catch (t: Throwable) {
            Log.w(TAG, "failed to load baseline packages asset: $t")
            emptyMap()
        }
    }

    fun parseBaselineJson(text: String): Map<String, String> {
        val obj = JSONObject(text)
        val pkgs = obj.optJSONObject("packages") ?: JSONObject()
        val out = LinkedHashMap<String, String>()
        val keys = pkgs.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = pkgs.optString(k, "")
        }
        return out
    }

    /**
     * 在旧 usr 退役前生成差量备份归档。抛异常由调用方 catch（绝不阻断升级/自愈）。
     * [reason] 为 "runtime_upgrade" 或 "self_heal"。
     */
    fun backupBeforeReplace(
        ctx: Context,
        usrDir: File,
        fromRuntimeVersion: Int?,
        toRuntimeVersion: Int,
        reason: String,
        baselinePackages: Map<String, String>? = null,
        markUnviewed: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): BackupSummary {
        if (!usrDir.isDirectory || Files.isSymbolicLink(usrDir.toPath())) {
            throw IOException("旧 usr 不存在或为符号链接，跳过差量备份")
        }
        val dir = backupDir(ctx).apply { mkdirs() }
        val baseline = baselinePackages ?: loadBaselinePackages(ctx)
        val statusFile = File(usrDir, "var/lib/dpkg/status")
        val statusText = if (statusFile.isFile) statusFile.readText() else ""
        val installed = parseInstalledPackages(statusText)
        val extraPackages = computeExtraPackages(installed, baseline.keys)
        val changedBaseline = computeChangedBaselineVersions(installed, baseline)

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        val archiveName = "usr-env-backup-$stamp-${toRuntimeVersion}.tar.gz"
        val finalArchive = File(dir, archiveName)
        val tmpArchive = File(dir, ".$archiveName.part")
        val manifestFile = File(dir, "$archiveName.manifest.json")
        val promptFile = File(dir, "$archiveName.prompt.txt")
        val createdAtIso = isoTime(nowMs)

        var fileCount = 0
        var uncompressedBytes = 0L
        var skippedFiles = 0
        val skippedReasons = mutableListOf<String>()
        var manifest: JSONObject = JSONObject()

        FileOutputStream(tmpArchive).use { fos ->
            GZIPOutputStream(BufferedOutputStream(fos, 64 * 1024)).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    val entriesToWrite = mutableListOf<Triple<String, File, String?>>()
                    if (statusFile.isFile) {
                        entriesToWrite.add(Triple("dpkg-status.orig", statusFile, null))
                    }
                    collectDirFiles(File(usrDir, "etc"), "etc", entriesToWrite, skippedReasons)
                    collectDirFiles(File(usrDir, "local"), "local", entriesToWrite, skippedReasons)

                    val accepted = mutableListOf<Triple<String, File, String?>>()
                    for ((name, f, linkTarget) in entriesToWrite) {
                        if (!isSafeEntryName(name)) {
                            skippedFiles++
                            skippedReasons.add("unsafe-name:$name")
                            continue
                        }
                        val sz = if (linkTarget != null) 0L else f.length()
                        if (sz > MAX_SINGLE_FILE_BYTES) {
                            skippedFiles++
                            skippedReasons.add("too-large:$name")
                            continue
                        }
                        if (uncompressedBytes + sz > MAX_TOTAL_BYTES) {
                            skippedFiles++
                            skippedReasons.add("total-limit:$name")
                            continue
                        }
                        uncompressedBytes += sz
                        fileCount++
                        accepted.add(Triple(name, f, linkTarget))
                    }

                    manifest = buildManifestJson(
                        createdAtIso = createdAtIso,
                        createdAtMs = nowMs,
                        reason = reason,
                        fromRuntimeVersion = fromRuntimeVersion,
                        toRuntimeVersion = toRuntimeVersion,
                        extraPackages = extraPackages,
                        changedBaselineVersions = changedBaseline,
                        totalInstalledCount = installed.size,
                        fileCount = fileCount,
                        uncompressedBytes = uncompressedBytes,
                        skippedFiles = skippedFiles,
                        skippedReasons = skippedReasons,
                    )
                    writeTarTextEntry(tar, "manifest.json", manifest.toString(2).toByteArray(Charsets.UTF_8), nowMs)
                    writeTarTextEntry(tar, "README-迁移必读.txt", README_IN_ARCHIVE.toByteArray(Charsets.UTF_8), nowMs)

                    for ((name, f, linkTarget) in accepted) {
                        if (linkTarget != null) {
                            val e = TarArchiveEntry(name, TarConstants.LF_SYMLINK)
                            e.linkName = linkTarget
                            e.size = 0
                            e.modTime = Date(f.lastModified())
                            tar.putArchiveEntry(e)
                            tar.closeArchiveEntry()
                        } else {
                            val e = TarArchiveEntry(name)
                            e.size = f.length()
                            e.mode = if (f.canExecute()) 493 else 420
                            e.modTime = Date(f.lastModified())
                            tar.putArchiveEntry(e)
                            try {
                                f.inputStream().use { it.copyTo(tar) }
                            } catch (ex: Throwable) {
                                throw IOException("备份条目读取失败：$name", ex)
                            }
                            tar.closeArchiveEntry()
                        }
                    }
                    tar.finish()
                }
            }
        }

        if (finalArchive.exists()) finalArchive.delete()
        if (!tmpArchive.renameTo(finalArchive)) {
            tmpArchive.delete()
            throw IOException("备份归档原子改名失败")
        }
        finalArchive.setReadable(true, true)

        manifest.put("archiveFileName", finalArchive.name)
        manifest.put("archiveBytes", finalArchive.length())
        writeTextAtomic(manifestFile, manifest.toString(2))

        val manifestForPrompt = JSONObject(manifest.toString())
        manifestForPrompt.put("archivePath", finalArchive.absolutePath)
        manifestForPrompt.put("manifestPath", manifestFile.absolutePath)
        val prompt = buildMigrationPrompt(manifestForPrompt)
        writeTextAtomic(promptFile, prompt)

        pruneOldBackups(dir, keep = MAX_BACKUPS_KEPT, protect = setOf(finalArchive))

        val latest = JSONObject()
            .put("version", 1)
            .put("archivePath", finalArchive.absolutePath)
            .put("manifestPath", manifestFile.absolutePath)
            .put("promptPath", promptFile.absolutePath)
            .put("createdAt", createdAtIso)
            .put("createdAtMs", nowMs)
            .put("reason", reason)
            .put("fromRuntimeVersion", fromRuntimeVersion ?: JSONObject.NULL)
            .put("toRuntimeVersion", toRuntimeVersion)
            .put("archiveBytes", finalArchive.length())
            .put("extraPackageCount", extraPackages.size)
            .put("extraPackagesSummary", formatPackageSummary(extraPackages))
            .put("unviewed", markUnviewed)
            .put("prompt", prompt)
        writeTextAtomic(File(dir, LATEST_FILE_NAME), latest.toString(2))

        return BackupSummary(finalArchive, manifestFile, promptFile, manifestForPrompt, extraPackages, prompt)
    }

    private fun buildManifestJson(
        createdAtIso: String,
        createdAtMs: Long,
        reason: String,
        fromRuntimeVersion: Int?,
        toRuntimeVersion: Int,
        extraPackages: List<PackageVersion>,
        changedBaselineVersions: List<PackageVersion>,
        totalInstalledCount: Int,
        fileCount: Int,
        uncompressedBytes: Long,
        skippedFiles: Int,
        skippedReasons: List<String>,
    ): JSONObject {
        val extraArr = JSONArray()
        for (p in extraPackages) extraArr.put(JSONObject().put("name", p.name).put("version", p.version))
        val changedArr = JSONArray()
        for (p in changedBaselineVersions) changedArr.put(JSONObject().put("name", p.name).put("version", p.version))
        val skipArr = JSONArray()
        for (s in skippedReasons.take(200)) skipArr.put(s)
        return JSONObject()
            .put("schema", 1)
            .put("createdAt", createdAtIso)
            .put("createdAtMs", createdAtMs)
            .put("reason", reason)
            .put("fromRuntimeVersion", fromRuntimeVersion ?: JSONObject.NULL)
            .put("toRuntimeVersion", toRuntimeVersion)
            .put("totalInstalledCount", totalInstalledCount)
            .put("extraPackages", extraArr)
            .put("changedBaselineVersions", changedArr)
            .put("fileCount", fileCount)
            .put("uncompressedBytes", uncompressedBytes)
            .put("skippedFiles", skippedFiles)
            .put("skippedReasons", skipArr)
    }

    private fun collectDirFiles(
        root: File,
        archivePrefix: String,
        out: MutableList<Triple<String, File, String?>>,
        skippedReasons: MutableList<String>,
    ) {
        if (!root.exists() && !Files.isSymbolicLink(root.toPath())) return
        if (Files.isSymbolicLink(root.toPath())) return
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles()
            if (children == null) {
                skippedReasons.add("unreadable-dir:${cur.relativeTo(root).path}")
                continue
            }
            for (child in children) {
                val rel = child.relativeTo(root).invariantSeparatorsPath
                val arcName = "$archivePrefix/$rel"
                when {
                    Files.isSymbolicLink(child.toPath()) -> {
                        val target = try { Files.readSymbolicLink(child.toPath()).toString() } catch (_: Exception) { null }
                        if (target != null && target.length < 1024 && !target.contains("\n")) {
                            out.add(Triple(arcName, child, target))
                        } else {
                            skippedReasons.add("bad-symlink:$arcName")
                        }
                    }
                    child.isDirectory -> stack.add(child)
                    child.isFile -> out.add(Triple(arcName, child, null))
                }
            }
        }
    }

    private fun isSafeEntryName(name: String): Boolean {
        if (name.startsWith("/") || name.startsWith("\\") || name.contains("\\") || name.contains("\n")) return false
        return name.split('/').none { it == ".." || it.isEmpty() }
    }

    private fun writeTarTextEntry(tar: TarArchiveOutputStream, name: String, data: ByteArray, nowMs: Long) {
        val e = TarArchiveEntry(name)
        e.size = data.size.toLong()
        e.mode = 420
        e.modTime = Date(nowMs)
        tar.putArchiveEntry(e)
        tar.write(data)
        tar.closeArchiveEntry()
    }

    private fun writeTextAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun pruneOldBackups(dir: File, keep: Int, protect: Set<File>) {
        val all = dir.listFiles { f -> f.isFile && f.name.startsWith("usr-env-backup-") && f.name.endsWith(".tar.gz") }
            ?.sortedByDescending { it.lastModified() } ?: return
        var kept = 0
        for (f in all) {
            if (f in protect) {
                kept++
                continue
            }
            if (kept < keep) {
                kept++
            } else {
                val base = f.name
                if (!f.delete()) Log.w(TAG, "failed to prune old env backup ${f.absolutePath}")
                File(f.parentFile, "$base.manifest.json").delete()
                File(f.parentFile, "$base.prompt.txt").delete()
            }
        }
    }

    fun snapshotLatestJson(ctx: Context): String? {
        val f = File(backupDir(ctx), LATEST_FILE_NAME)
        return if (f.isFile) try { f.readText() } catch (_: Exception) { null } else null
    }

    /** 运行时替换失败并已回滚旧 usr/ 时调用：把 latest.json 恢复到替换前状态，避免对未发生的替换亮小红点。 */
    fun restoreLatestJsonSnapshot(ctx: Context, previousText: String?) {
        val f = File(backupDir(ctx), LATEST_FILE_NAME)
        try {
            if (previousText == null) {
                if (f.exists()) f.delete()
            } else {
                writeTextAtomic(f, previousText)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "failed to restore latest.json snapshot: $t")
        }
    }

    fun readLatest(ctx: Context): LatestState? {
        val f = File(backupDir(ctx), LATEST_FILE_NAME)
        if (!f.isFile) return null
        return try {
            val o = JSONObject(f.readText())
            val archive = File(o.optString("archivePath", ""))
            if (!archive.isFile) return null
            val manifest = File(o.optString("manifestPath", File(archive.parentFile, "${archive.name}.manifest.json").absolutePath))
            val promptF = File(o.optString("promptPath", File(archive.parentFile, "${archive.name}.prompt.txt").absolutePath))
            val prompt = if (promptF.isFile) promptF.readText() else o.optString("prompt", "")
            LatestState(
                archiveFile = archive,
                manifestFile = manifest,
                promptFile = promptF,
                createdAt = o.optString("createdAt", ""),
                reason = o.optString("reason", "runtime_upgrade"),
                extraPackageCount = o.optInt("extraPackageCount", 0),
                extraPackagesSummary = o.optString("extraPackagesSummary", ""),
                archiveBytes = o.optLong("archiveBytes", archive.length()),
                unviewed = o.optBoolean("unviewed", false),
                prompt = prompt,
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun hasUnviewedBackup(ctx: Context): Boolean = readLatest(ctx)?.unviewed == true

    fun markLatestViewed(ctx: Context): Boolean {
        val f = File(backupDir(ctx), LATEST_FILE_NAME)
        if (!f.isFile) return false
        return try {
            val o = JSONObject(f.readText())
            if (o.optBoolean("unviewed", false)) {
                o.put("unviewed", false)
                writeTextAtomic(f, o.toString(2))
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun listBackups(ctx: Context): List<File> {
        val dir = backupDir(ctx)
        return dir.listFiles { f -> f.isFile && f.name.startsWith("usr-env-backup-") && f.name.endsWith(".tar.gz") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    /** 删除指定归档及其附属文件；若 latest.json 指向它则一并移除 latest.json。仅在用户确认后由 UI 调用。 */
    fun deleteBackupFiles(ctx: Context, archive: File): Boolean {
        val dirCanon = try { backupDir(ctx).canonicalPath } catch (_: Exception) { return false }
        val fileCanon = try { archive.canonicalPath } catch (_: Exception) { return false }
        if (!fileCanon.startsWith("$dirCanon${File.separator}") || !archive.name.startsWith("usr-env-backup-")) return false
        val latest = readLatest(ctx)
        var ok = true
        if (archive.exists()) ok = archive.delete() && ok
        File(dirCanon, "${archive.name}.manifest.json").delete()
        File(dirCanon, "${archive.name}.prompt.txt").delete()
        if (latest != null && try { latest.archiveFile.canonicalPath == fileCanon } catch (_: Exception) { false }) {
            File(backupDir(ctx), LATEST_FILE_NAME).delete()
        }
        return ok
    }

    fun formatPackageSummary(pkgs: List<PackageVersion>): String {
        if (pkgs.isEmpty()) return "无额外自装 apt 包（仅含 etc/local 配置与 dpkg 状态）"
        val head = pkgs.take(8).joinToString("、") { "${it.name} ${it.version}" }
        return if (pkgs.size > 8) "$head 等 ${pkgs.size} 个包" else "$head（共 ${pkgs.size} 个包）"
    }

    private fun isoTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(ms))

    private val README_IN_ARCHIVE = """口袋Kimi 运行时环境差量备份
================================
本包在运行时重解压（RUNTIME_VERSION 升级或变砖自愈）前自动生成。
内容：
  manifest.json      非预装自装包列表(extraPackages)、预装包版本变动(changedBaselineVersions)、原因与统计
  dpkg-status.orig   旧运行时 usr/var/lib/dpkg/status 原文（若有）
  etc/...            旧 usr/etc 下的配置与文件（非软链目录）
  local/...          旧 usr/local 下的自定义脚本/文件

安全红线：
1. 禁止把本归档直接解压覆盖 /data/data/com.kimbox/files/usr 或 HOME/usr（旧二进制会污染新运行时）。
2. 只在 HOME/tmp/ 下新建临时目录解开查看：用运行时自带 tar -xzf 归档 -C 临时目录。
3. 使用 App 普通 UID 操作，不要用 root/su；不要把本包上传到外部网络（含你的私有配置）。
4. 详细迁移步骤见同目录 .prompt.txt 或 App「设置 → 高级设置 → 环境迁移与备份」里的提示词。
"""

    fun buildMigrationPrompt(manifest: JSONObject): String {
        val archivePath = manifest.optString("archivePath", "<归档路径>")
        val manifestPath = manifest.optString("manifestPath", "<manifest.json 路径>")
        val reason = manifest.optString("reason", "runtime_upgrade")
        val reasonText = if (reason == "self_heal") "运行时损坏自愈重解压" else "运行时版本升级（RUNTIME_VERSION 变化）"
        val fromV = if (manifest.isNull("fromRuntimeVersion")) "未知" else manifest.optString("fromRuntimeVersion")
        val toV = manifest.optString("toRuntimeVersion", "?")
        val createdAt = manifest.optString("createdAt", "")
        val extraArr = manifest.optJSONArray("extraPackages") ?: JSONArray()
        val extraList = mutableListOf<String>()
        for (i in 0 until extraArr.length()) {
            val o = extraArr.optJSONObject(i) ?: continue
            extraList.add("- `${o.optString("name")}` `${o.optString("version")}`")
        }
        val extraBlock = if (extraList.isEmpty()) "（无：升级前系统 usr 里没有非预装的 dpkg 包）" else extraList.joinToString("\n")
        val changedArr = manifest.optJSONArray("changedBaselineVersions") ?: JSONArray()
        val changedList = mutableListOf<String>()
        for (i in 0 until changedArr.length()) {
            val o = changedArr.optJSONObject(i) ?: continue
            changedList.add("`" + o.optString("name") + " " + o.optString("version") + "`")
        }
        val changedBlock = if (changedList.isEmpty()) "无" else changedList.joinToString("、")
        val dollar = "$"

        val raw = """请帮我迁移口袋Kimi 在运行时升级前自动备份下来的用户环境（不要丢失我自装的命令行工具和配置）。

## 背景与只读资料（本机私有文件，禁止上传外发）
- 触发原因：@REASON@（`fromRuntimeVersion=@FROMV@` → `toRuntimeVersion=@TOV@`，备份时间 `@CREATED@`）。重解压只替换了 `@DOLLAR@PREFIX`（`/data/data/com.kimbox/files/usr`），`@DOLLAR@HOME`（`/data/data/com.kimbox/files/home`）里的登录态、配置、记忆库、会话都没动。
- 差量备份归档（tar.gz，可用系统自带 GNU tar 解开）：`@ARCHIVE@`
- 归档摘要 manifest（与归档内 `manifest.json` 一致，另含归档路径）：`@MANIFEST@`
- 备份说明：与归档同名的 `.prompt.txt` 就是本提示词。

## 备份里记录了什么
备份是自装包清单 + `usr/etc`、`usr/local` 配置/脚本 + `dpkg-status.orig`，**不是整棵 usr 二进制快照**，所以绝不会自动回灌旧二进制。升级前非预装的自装 apt 包（`extraPackages`）共 @COUNT@ 个：
@EXTRA@

预装包中被 apt 升级过版本的包（仅供参考，一般无需处理）：@CHANGED@

## 安全红线（必须先读）
1. **以 App 普通 UID 运行，不要用 `root`/`su`**：所有命令、文件属主都应是 App 普通用户（`u0_aXX`），避免产生 root 属主文件导致引擎后续读不了。不要把备份包或配置上传到外部网络。
2. **严禁直接解压覆盖 `@DOLLAR@PREFIX` 或 `@DOLLAR@HOME/usr`**：绝不能执行 `tar -xzf` 把归档解到 `@DOLLAR@PREFIX` 或 `@DOLLAR@HOME/usr` 根上——旧二进制混进新引擎会导致链接器崩溃或再次触发自愈。只能在 `@DOLLAR@HOME/tmp/` 下新建独立临时目录解开，直接复制执行下面命令（已内嵌本归档绝对路径）：
```bash
TMPD="@DOLLAR@(mktemp -d @DOLLAR@HOME/tmp/env-restore-XXXXXX)" && "@DOLLAR@PREFIX/bin/tar" -xzf "@ARCHIVE@" -C "@DOLLAR@TMPD" && echo "解压目录：@DOLLAR@TMPD"
```
3. **绝不修改或覆盖** `@DOLLAR@HOME/.kimi-code/config.toml`（含模型/密钥配置）、`@DOLLAR@HOME/.kimi-code/credentials/`、OAuth 登录态文件、`@DOLLAR@HOME/.kimi-code/server.token` 和会话数据。
4. 动手改环境前先**一次性向我确认下面的恢复策略**，不要擅自批量后台 `apt install`（镜像可能 429/403，后台装坏 dpkg 很难排查）。

## 建议执行步骤
1. **盘点与对比**：读上面的 `@MANIFEST@`（或解压临时目录里的 `manifest.json` 与 `dpkg-status.orig`），对照当前 `@DOLLAR@PREFIX/var/lib/dpkg/status`（或 `dpkg -l`），确认哪些自装包当前缺失。注意：归档里的 `etc/` 是旧 `@DOLLAR@PREFIX/etc/` 的内容，`local/` 对应旧 `@DOLLAR@PREFIX/local/`。
2. **一次性问我确认恢复方式（给出推荐项）**：
   - **方案 A（默认推荐，永久免疫运行时升级清空）**：按 `@DOLLAR@HOME/.kimi-code/AGENTS.md` 里的「安装环境（持久保留约定）」，把缺失的自装包用 `apt-get download`（连同 `apt-cache depends` 查出的缺失依赖一起下载）→ 在下载目录里执行 `printf '%s\n' "@DOLLAR@PWD"/*.deb | "@DOLLAR@PREFIX/libexec/kimbox-deb-rewrite" 2>&1`（**钩子只从 stdin 读路径列表、不读命令行参数，传参会静默跳过**；确认退出码 0、每个 `.deb` 都有 `完成` 或 `原样放行` 且输出不含 `已中止`）→ `dpkg-deb -x` → 把解出的 `data/data/com.kimbox/files/usr/.` 用 `cp -a` 合并拷到 `@DOLLAR@HOME/usr/`；把 `@DOLLAR@HOME/usr/bin`、`@DOLLAR@HOME/usr/lib` 合并去重写进 `@DOLLAR@HOME/path.json`（JSON 示例（绝对路径以真实 `@DOLLAR@HOME` 为准）：`{"version":1,"PATH":["@DOLLAR@HOME/usr/bin"],"LD_LIBRARY_PATH":["@DOLLAR@HOME/usr/lib"]}`）；对依赖私有 `.so` 的命令在 `@DOLLAR@HOME/usr/bin/<命令>` 放 wrapper 脚本（内容三行：① `#!@DOLLAR@PREFIX/bin/bash` ② `export LD_LIBRARY_PATH=@DOLLAR@HOME/usr/lib:@DOLLAR@{LD_LIBRARY_PATH:-@DOLLAR@PREFIX/lib}` ③ `exec <真身绝对路径> "@DOLLAR@@"`，并 `chmod +x`）。
     若希望我重启引擎后 Bash 工具自动带上 `@DOLLAR@HOME/usr/bin`，把 `[ -f "@DOLLAR@HOME/.kimi-code/work-env.sh" ] && . "@DOLLAR@HOME/.kimi-code/work-env.sh"` 追加到 `@DOLLAR@HOME/.bash_profile`（先读原文件、保留已有内容、不重复追加），并提醒我点「设置 → 高级设置 → 重启引擎」（Kimi Code 只合并 login shell 的 PATH，不合并 LD_LIBRARY_PATH，所以私有 `.so` 必须靠 wrapper）。
   - **方案 B（仅在我明确要求时装回系统 `@DOLLAR@PREFIX`）**：用正常 `apt install` 装回 `@DOLLAR@PREFIX`（在 App 普通 UID 下用运行时自带 apt/dpkg），并明确提醒我：下次 `RUNTIME_VERSION` 升级或自愈重解压还会再重置，除非到时再迁移或改装到 `@DOLLAR@HOME/usr`。
3. **配置对照恢复（不盲盖）**：查看解压临时目录里的 `etc/`、`local/` 和 `dpkg-status.orig`，找出我自定义过的配置（例如 `etc/apt/` 软件源、`etc/ssh/` 配置、自定义脚本）。逐个与当前文件对照：若只是新增文件且目标不存在可拷入；若与系统新配置冲突，先向我展示差异说明，经我确认后再合并。`local/` 下的自定义脚本若与 `@DOLLAR@HOME/usr` 无关，优先装到 `@DOLLAR@HOME/usr/local/` 或 `@DOLLAR@HOME/usr/bin/` 并登记 `path.json`。
4. **验证与收尾**：在当前 Bash 先执行 `. "@DOLLAR@HOME/.kimi-code/work-env.sh"`，然后对每个恢复的工具跑 `command -v <命令>` 和 `<命令> --version` 确认能正常运行（同时确认系统 `node --version`、`bash --version` 未被覆盖异常）。**不要只测 `--version` 就收工**：若工具把辅助库/编解码器/脚本路径写死在 `@DOLLAR@PREFIX/libexec/<包>/` 或 `@DOLLAR@PREFIX/share/<包>/`（例如 `7zip` 的 `7z.so` 写死在 `@DOLLAR@PREFIX/libexec/7zip/7z.so`，缺它会 `Codec Load Error` / `Unsupported archive type` 且压缩解压失败），且新 `@DOLLAR@PREFIX` 对应目录不存在（绝不覆盖系统同名文件），补一条指向 `@DOLLAR@HOME/usr/` 内对应目录的软链，并做一次真实功能冒烟测试（如 `7z a` + `7z x` 往返比对文件内容）确认无误。清理你在 `@DOLLAR@HOME/tmp/` 下解压用的临时目录。最后用简体中文向我报告：已恢复哪些工具/配置、哪些没恢复及原因、怎么使用。**不要主动删除备份归档**——只有在我明确说「可以删除备份」时才删除归档文件（以及旁边的 `.manifest.json`、`.prompt.txt`）。
"""
        return raw
            .replace("@REASON@", reasonText)
            .replace("@FROMV@", fromV)
            .replace("@TOV@", toV)
            .replace("@CREATED@", createdAt)
            .replace("@ARCHIVE@", archivePath)
            .replace("@MANIFEST@", manifestPath)
            .replace("@COUNT@", extraArr.length().toString())
            .replace("@EXTRA@", extraBlock)
            .replace("@CHANGED@", changedBlock)
            .replace("@DOLLAR@", dollar)
    }
}
