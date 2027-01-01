package com.kimbox

import android.content.Context
import android.os.StatFs
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * 把 assets 里的 .pkg（gzip 压缩的 tar）解到应用私有目录。
 * runtime.pkg -> filesDir/   (顶层是 usr/)
 * engine.pkg -> usr/lib/node_modules/@moonshot-ai/kimi-code/（由 EngineInstaller 切换）
 * kimihome.pkg -> filesDir/home/  (顶层是 .kimi-code/)
 */
object RuntimeInstaller {

    // 基础 usr/ 升级才 +1。本次仅拆出 KCC，原 v10 直接走独立引擎迁移。
    private const val RUNTIME_VERSION = 10

    // home/ 种子文件版本号：当种子内容变化时 +1，触发已装机型的覆盖更新（仅限用户未修改的文件）。
    // 覆盖决策唯一依据：磁盘文件哈希 ∈ KNOWN_SEED_HASHES（已知官方发布哈希集合）。
    // .seedhash 文件仅作诊断参考，不作为覆盖授权依据。
    private const val SEED_VERSION = 14

    private const val HOME_ENV_RULE_MARKER = "<!-- kimipocket-home-env-rule-v1 -->"
    private val FACTORY_HOME_ENV_RULE_ANCHORS = listOf(
        "### 安装环境（持久保留约定）",
        "`${'$'}HOME/usr/`",
        "`${'$'}HOME/path.json`",
        "`${'$'}HOME/.kimi-code/work-env.sh`",
    )
    private val HOME_ENV_RULE_BLOCK = """
        $HOME_ENV_RULE_MARKER
        ### HOME 环境规则
        - `cwd` 指向当前工作区，`${'$'}HOME` 指向 App 私有 HOME，两者分别使用。
        - 需要跨会话和运行时升级保留的工具、脚本与依赖统一安装到 `${'$'}HOME/usr`。
        - 新路径先读取并合并进 `${'$'}HOME/path.json` 的 `PATH` / `LD_LIBRARY_PATH` 数组，保留并去重已有条目。
        - Bash 命令开头执行 `source "${'$'}HOME/.kimi-code/work-env.sh"` 加载官方环境；持久加载按该脚本说明配置 `.bash_profile` 并重启引擎。
    """.trimIndent()

    /**
     * 已知官方种子哈希表：path → 该文件在所有历史发布版中的 SHA-256 集合。
     * 覆盖决策的唯一依据——磁盘上的文件哈希在此集合中 → 说明是未被修改的官方种子，可安全覆盖；
     * 不在集合中 → 用户改过或来源不明，一律保留不覆盖。
     * 每次发布新种子内容时，把旧哈希和新哈希都保留在集合里。
     */
    /** 种子文件清单（ensureAgentsMd 与 registerSeedHashes 共用，防新增种子漏登记哈希或漏补种） */
    private val SEED_PATHS = listOf(
        ".kimi-code/AGENTS.md",
        ".kimi-code/skills/kimipocket-update/SKILL.md",
        ".kimi-code/skills/memory-init/SKILL.md",
        ".kimi-code/skills/memory-organizer/SKILL.md",
        ".kimi-code/skills/memory-recall/SKILL.md",
        ".kimi-code/work-env.sh",
    )

    private val KNOWN_SEED_HASHES: Map<String, Set<String>> = mapOf(
        ".kimi-code/AGENTS.md" to setOf(
            // v0.1.1（v0.1.0 尚无此文件）
            "72d892a1d77a46850404b086e39310f7a8e45bf9d484d085073616a9039a40a7",
            // v0.2.0 ~ v0.2.4（五版内容相同）
            "211e9e4317c4b5137883415199ecc6e265b7fcefedaa2913dc9ddca3d7fb2a97",
            // v0.3.0（少打扰；初始化步骤拆进 memory-init skill）
            "d2c9c91025a6e2d161acb9626b7e5f22fff2106f6ff1566cbedf9ae6cf1b60a1",
            // v0.4.0-dev 后续（国产 ROM 通知限制与手动排查）
            "d31583448ddf5ddd0a5d97fa877979defec171d2c237f85868f83a9c522b80e2",
            // v0.5.5-spdev.6 内部验证构建（发布前订正 deb 钩子 stdin 契约说明，保留哈希兼容中间态）
            "019beb702e0f5d777c1a2d52bdd62340a6c1cd8ace478d23ce32f119fc206014",
            // v0.5.5-spdev.6（SEED_VERSION=9，正式版：订正 deb 钩子必须走 stdin 列表说明）
            "e1334e6c85bd973e8c9e9f34ae88aaf34dadc760c724513a0169d3444fe5a770",
            // v0.5.5-spdev.6（SEED_VERSION=9，正式版：补充硬编码 libexec 辅助文件软链与真实冒烟测试）
            "3b181893eff4e4f8baba4cf2c27c66f0f8969dc37a8d74307cac71321aa6b7dc",
            // v0.6.0（菜单路径更新）
            "b618c59e4b7426da7ba80d191a72399931ea69c99540b7e65b2d0c1062937bd8",
            // 自动记忆查阅入口
            "0d5a3f583972db8bfe0811a81e5d1ddddbe58073a3bdb5bb99feacae0c7e1875",
        ),
        ".kimi-code/work-env.sh" to setOf(
            // v0.5.5-spdev.6（首发：配合 $HOME/path.json 的持久环境加载脚本）
            "e64a0a70d01a0b753ad17fa442d438afd7337ad4e204b9fee2609190efd77e93",
            // v0.6.0（菜单路径更新）
            "eb46fb9c78897af3ad467d356fc37b6fd62143c47e57810fd7f9ce356e263907",
        ),
        ".kimi-code/skills/memory-init/SKILL.md" to setOf(
            // v0.3.0（首发）
            "037e8f8e96813974ee993cefaa854d0ebbf1848bbeefa6769fae11b78cc1f3c3",
        ),
        ".kimi-code/skills/memory-recall/SKILL.md" to setOf(
            "a98870c23afd3171c0e31b5ea66cb7170dbf2198bf2e1fbb75a5b275c3f26e08",
        ),
        ".kimi-code/skills/memory-organizer/SKILL.md" to setOf(
            // v0.6.0 后续（自动记忆分批草稿首发）
            "9368c880cc904e58057af74d98441891e822c07502bd0cbf9046ae973f89d21a",
            // v0.6.0 后续（会话版本追踪与主记忆去重合并）
            "7ed9c27fa319b5bbc51c9c7540a38154eb5d9beef277fc9941673b089c701257",
            // v0.6.0 后续（整理中更新的来源单独留到下一批）
            "6a351fabefe8a6d242b94645609b8f3c1379c6b1fc54742cd54bf4bd17b8dba7",
        ),
        ".kimi-code/skills/kimipocket-update/SKILL.md" to setOf(
            // v0.2.0
            "9aea19e0503bbc6c0d5a5fda7b59f6de60908e1b1c5be798e0ac23be30a0416a",
            // v0.2.1
            "384fc5775e2637d73b23a877fd396ead5b3971468afca3d72c3f7e2cdb386e5a",
            // v0.2.2
            "eceb4163251f46a35d3a410f1bfac2b2316c9427f883cadcf7be0f53001c470d",
            // v0.2.3
            "34e04579e56ee956eeca44ec6c02b1347e6972fdce6dff2cc5a1bff85840aa12",
            // v0.2.4
            "ca8f690b4b65003bfa54a89125b6136825ac1a2059d1f23e3cda806639fbbcde",
            // v0.3.0（设置入口改成悬浮按钮）
            "fb67fb8ebf99de0a9d2ac792370ed9a7d4bc3b268c7291352fbd369262db1561",
            // v0.4.0-dev 后续（curl 动态库故障自救）
            "9eb40f84f894c3df3af4568ecdbb12136ed768b5fd6f1796885a3402bca89062",
            // v0.6.0（菜单路径更新）
            "0cfbc8a901a32637518773f15f6da696c8ee94e8c8b537ce9858c69aee84ede0",
        ),
    )

    // 解压后约 350MB（usr/ ~233MB + 缓存增长余量），低于这个值宁可报错也别解一半
    private const val MIN_FREE_BYTES = 700L * 1024 * 1024

    /** 运行时关键文件（相对 usr 根目录）：marker 正确但这些文件损坏时，视为运行时损坏需重解压。
     *  second = 是否要求可执行。libtermux-exec.so 作为 LD_PRELOAD 共享库只需存在且可读，
     *  打包不保证 +x 位，要求可执行会把完好运行时误判成损坏（误触发重解压）。 */
    private val RUNTIME_CRITICAL_FILES = listOf(
        "bin/node" to true,
        "lib/libtermux-exec.so" to false,
    )

    /** 正常同版本预检与恢复完整性共用的关键文件检查：返回首个不合格项（相对 usr 路径 → 是否需可执行），null 表示完好。 */
    private fun missingRuntimeCriticalFile(usrDir: File): Pair<String, Boolean>? {
        // usr 本体为符号链接（如指向 home）时一律判坏，绝不以链接目标作为基线目录早退
        if (java.nio.file.Files.isSymbolicLink(usrDir.toPath())) return "usr" to true
        val baseCanonical = try { usrDir.canonicalPath } catch (_: Exception) { return "usr" to true }
        return RUNTIME_CRITICAL_FILES.firstOrNull { (relPath, needExec) ->
            val f = File(usrDir, relPath)
            // 符号链接目标必须落在该 usr 树内部，绝不穿透到 home 或其它任意路径
            val outsideTree = try {
                !f.canonicalPath.startsWith(baseCanonical + File.separator)
            } catch (_: Exception) { true }
            outsideTree || !f.isFile || !f.canRead() || (needExec && !f.canExecute())
        }
    }

    /** 可回滚旧树的完整性底线：真实目录（非符号链接）+ 合法正整数版本 marker；
     *  当前及未来版本（marker >= RUNTIME_VERSION）必须与正常预检共用同一关键文件契约；
     *  仅明确旧版本（marker < RUNTIME_VERSION，如升级前的 v9 树）保留 marker 判据以兼容跨版本回滚。 */
    private fun isCompleteRuntimeTree(dir: File): Boolean {
        if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory) return false
        val marker = File(dir, ".rt_version")
        if (!marker.isFile) return false
        val v = try { marker.readText().trim().toIntOrNull() } catch (_: Exception) { null } ?: return false
        if (v <= 0) return false
        if (v < RUNTIME_VERSION) return true
        return missingRuntimeCriticalFile(dir) == null
    }

    private fun pathExistsNoFollow(f: File): Boolean =
        java.nio.file.Files.exists(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    private fun cacheEntriesWithPrefix(cacheDir: File, prefix: String): List<File> =
        cacheDir.listFiles()?.filter { it.name.startsWith(prefix) } ?: emptyList()

    private fun backupSortKey(name: String): Long =
        name.removePrefix("usr.backup-").toLongOrNull() ?: Long.MIN_VALUE

    private fun uniqueCacheTarget(cacheDir: File, prefix: String): File {
        cacheDir.mkdirs()
        var candidate: File
        do {
            candidate = File(cacheDir, "$prefix${System.nanoTime()}")
        } while (pathExistsNoFollow(candidate))
        return candidate
    }

    @Synchronized
    fun ensureInstalled(ctx: Context) {
        ensureInstalled(ctx, StatFs(ctx.filesDir.absolutePath).availableBytes, null, false)
    }

    /**
     * 部署运行环境；[availableBytes] 供单测注入磁盘剩余空间，[runtimePkgOpener] 供单测注入故障包流。
     * [forceReinstall] 只跳过同版本提前返回（用于运行时损坏自愈），空间/哈希预检照常执行。
     * 顺序硬约束：先查剩余空间、再校验 runtime.pkg 哈希（任何旧树变更之前完成），
     * 然后把旧 usr/ 原子改名到备份目录而非删除；新树解压/marker 写入失败时删除半成品并回滚旧树，
     * 只有新树完整就绪后才清理备份（防低空间/坏包/解压失败先毁旧环境）。
     */
    @Synchronized
    internal fun ensureInstalled(
        ctx: Context,
        availableBytes: Long,
        runtimePkgOpener: (() -> java.io.InputStream)?,
        forceReinstall: Boolean = false,
        extractNewRuntime: (() -> Unit)? = null,
        beforeRestoreRenameForTest: (() -> Unit)? = null,
    ) {
        val usr = File(ctx.filesDir, "usr")
        val marker = File(usr, ".rt_version")
        // 先收敛中断现场，再按恢复后的实际版本判断是否需要重装。
        // 进程可能在「usr -> cacheDir/usr.backup-* 改名后、try 回滚前」或解压中途被杀。
        // 在低空间/资产预检前先收敛中断现场：usr 缺失或不完整且存在完整孤儿备份时，
        // 先把不完整 usr 隔离（不删除），再把完整备份原子改回 usr；没有完整备份时不动当前路径，保留真实现场。
        if (!isCompleteRuntimeTree(usr)) {
            val completeBackups = cacheEntriesWithPrefix(ctx.cacheDir, "usr.backup-")
                .filter { isCompleteRuntimeTree(it) }
                .sortedByDescending { backupSortKey(it.name) }
            if (completeBackups.isNotEmpty()) {
                var isolatedOriginal: File? = null
                if (pathExistsNoFollow(usr)) {
                    val q = uniqueCacheTarget(ctx.cacheDir, "usr.partial-")
                    if (!usr.renameTo(q) || pathExistsNoFollow(usr)) {
                        val backupPaths = completeBackups.filter { pathExistsNoFollow(it) }
                            .map { it.absolutePath }.joinToString("、")
                        throw IOException(
                            "检测到中断的运行环境安装，但不完整环境隔离失败，现场未改动：" +
                                "半成品保留在原路径 ${usr.absolutePath}，完整备份保留在 $backupPaths，请勿删除",
                        )
                    }
                    isolatedOriginal = q
                }
                var recoveredFrom: File? = null
                for (candidate in completeBackups) {
                    if (candidate.renameTo(usr) && pathExistsNoFollow(usr) && isCompleteRuntimeTree(usr)) {
                        recoveredFrom = candidate
                        break
                    }
                }
                if (recoveredFrom == null) {
                    val remainingBackups = completeBackups.filter { pathExistsNoFollow(it) }
                    val backupText = remainingBackups.map { it.absolutePath }.joinToString("、").ifEmpty { "无现存完整备份" }
                    val partialText = when {
                        isolatedOriginal != null && pathExistsNoFollow(isolatedOriginal) ->
                            "，原半成品隔离路径 ${isolatedOriginal.absolutePath}"
                        pathExistsNoFollow(usr) -> "，原半成品路径 ${usr.absolutePath}"
                        else -> ""
                    }
                    throw IOException("检测到中断的运行环境安装，但完整备份恢复失败$partialText；现存完整备份路径：$backupText，请勿删除")
                }
                android.util.Log.w("kimbox", "recovered interrupted runtime from complete backup ${recoveredFrom.absolutePath} before preflight")
            }
        }

        val installed = try {
            marker.readText().trim().toIntOrNull()
        } catch (_: IOException) { null }
        if (!forceReinstall && installed == RUNTIME_VERSION && missingRuntimeCriticalFile(usr) == null) {
            if (extractNewRuntime == null) EngineInstaller.ensure(ctx, usr, availableBytes)
            RuntimePatches.install(ctx)
            return
        }

        val free = availableBytes
        if (free < MIN_FREE_BYTES) {
            throw IOException("存储空间不足：需要约 ${MIN_FREE_BYTES / 1024 / 1024}MB，当前可用 ${free / 1024 / 1024}MB")
        }

        // 在退役旧 usr/ 之前先验证 APK 内 runtime.pkg 的 SHA-256，避免坏包导致旧环境被清掉后新环境也解不出
        AssetHashVerifier.verifyAsset(ctx, "runtime.pkg", runtimePkgOpener)
        if (extractNewRuntime == null) AssetHashVerifier.verifyAsset(ctx, "engine.pkg")

        // 只有完整旧树才作为可回滚备份（usr.backup-*）；不完整 usr 只隔离保留到 usr.partial-*，绝不当作旧环境恢复。
        val usrExistsAtSwap = pathExistsNoFollow(usr)
        val hasOldUsr = usrExistsAtSwap && isCompleteRuntimeTree(usr)

        // 差量环境备份：只在存在完整旧环境时执行；写 filesDir/env-backups/（不进 cacheDir、不进 usr）。
        // 备份异常只记 warning，绝不阻断运行时升级或自愈；若后续部署失败回滚旧 usr/，恢复替换前的 latest.json 小红点状态。
        val previousLatestJson = RuntimeEnvBackup.snapshotLatestJson(ctx)
        var envBackupCreated = false
        if (hasOldUsr) {
            val reason = if (forceReinstall && installed == RUNTIME_VERSION) "self_heal" else "runtime_upgrade"
            val baseline = RuntimeEnvBackup.loadBaselinePackages(ctx)
            val extraCount = try {
                val st = File(usr, "var/lib/dpkg/status")
                if (st.isFile) RuntimeEnvBackup.computeExtraPackages(
                    RuntimeEnvBackup.parseInstalledPackages(st.readText()), baseline.keys
                ).size else 0
            } catch (_: Throwable) { 1 }
            val notifyUser = reason == "runtime_upgrade" || extraCount > 0
            try {
                RuntimeEnvBackup.backupBeforeReplace(
                    ctx = ctx,
                    usrDir = usr,
                    fromRuntimeVersion = installed,
                    toRuntimeVersion = RUNTIME_VERSION,
                    reason = reason,
                    baselinePackages = baseline,
                    markUnviewed = notifyUser,
                )
                envBackupCreated = true
                android.util.Log.i("kimbox", "created delta environment backup before $reason (extraPackages=$extraCount)")
            } catch (t: Throwable) {
                android.util.Log.w("kimbox", "delta environment backup failed (non-fatal, continuing install)", t)
            }
        }
        var priorPartialQuarantine: File? = null
        val backupDir: File? = if (hasOldUsr) {
            val b = uniqueCacheTarget(ctx.cacheDir, "usr.backup-")
            KimiState.status = "正在备份当前运行环境以便安全替换…"
            if (!usr.renameTo(b) || pathExistsNoFollow(usr)) {
                throw IOException("旧环境备份改名失败，已中止安装（原环境未改动）")
            }
            b
        } else {
            if (usrExistsAtSwap) {
                val q = uniqueCacheTarget(ctx.cacheDir, "usr.partial-")
                if (!usr.renameTo(q) || pathExistsNoFollow(usr)) {
                    throw IOException("原运行环境不完整且隔离失败，已中止安装；半成品保留在原路径 ${usr.absolutePath}，请勿删除")
                }
                priorPartialQuarantine = q
            }
            null
        }

        KimiState.status = if (installed == null) "首次运行：正在部署运行环境…" else "运行环境升级：正在部署新环境…"
        try {
            if (extractNewRuntime != null) extractNewRuntime()
            else {
                extractTarGz(ctx, "runtime.pkg", ctx.filesDir, verifiedAlready = true)
                EngineInstaller.ensure(ctx, usr, free, verified = true)
            }
            missingRuntimeCriticalFile(usr)?.let { (path, _) ->
                throw IOException("新运行环境关键文件不可用：usr/$path")
            }
            RuntimePatches.install(ctx)
            marker.writeText("$RUNTIME_VERSION\n")
        } catch (t: Throwable) {
            // 回滚不能依赖递归删除成功：半成品内可能有 root/SELinux 权限不可删子目录。
            // 先把半成品 usr/（目录或符号链接本身，不跟随链接）整体原子改名隔离，再立即把完整备份改回 filesDir/usr。
            val hasPartial = pathExistsNoFollow(usr)
            val partialQuarantine = if (hasPartial) uniqueCacheTarget(ctx.cacheDir, "usr.partial-") else null
            val isolated = partialQuarantine == null ||
                (usr.renameTo(partialQuarantine) && !pathExistsNoFollow(usr))
            if (beforeRestoreRenameForTest != null && isolated) beforeRestoreRenameForTest.invoke()
            val restored = isolated && if (backupDir != null) {
                backupDir.renameTo(usr) && pathExistsNoFollow(usr)
            } else {
                // 原本没有完整旧 usr/：本次新解压的半成品已整体隔离移走，原路径回到干净状态
                true
            }
            // 只有旧树恢复成功后才清理隔离树（清理失败只记 warning）；
            // 恢复失败时完整备份与半成品隔离现场都必须原样保留，供人工恢复核对
            if (partialQuarantine != null && restored &&
                pathExistsNoFollow(partialQuarantine)
            ) {
                if (!deleteRecursivelyNoFollow(partialQuarantine)) {
                    android.util.Log.w("kimbox", "partial runtime quarantine remains in cache (old runtime restored unaffected): ${partialQuarantine.absolutePath}")
                }
            }
            if (!restored) {
                // 只报告此刻真实存在的路径：隔离 rename 失败时 partialQuarantine 并不存在，半成品仍在 usr 原路径。
                val locations = LinkedHashSet<String>()
                if (backupDir != null && pathExistsNoFollow(backupDir)) {
                    locations.add("旧环境完整备份保留在 ${backupDir.absolutePath}")
                }
                if (partialQuarantine != null && pathExistsNoFollow(partialQuarantine)) {
                    locations.add("半成品隔离路径 ${partialQuarantine.absolutePath}")
                }
                if (pathExistsNoFollow(usr)) {
                    locations.add("半成品保留在原路径 ${usr.absolutePath}")
                }
                if (priorPartialQuarantine != null && pathExistsNoFollow(priorPartialQuarantine)) {
                    locations.add("先前不完整环境隔离路径 ${priorPartialQuarantine.absolutePath}")
                }
                if (locations.isEmpty()) locations.add("无现存完整旧环境备份")
                throw IOException(
                    "部署失败且自动回滚未完成；${locations.joinToString("，")}，请勿删除",
                    t,
                )
            }
            if (backupDir != null) {
                if (envBackupCreated) RuntimeEnvBackup.restoreLatestJsonSnapshot(ctx, previousLatestJson)
                android.util.Log.w("kimbox", "runtime install failed; restored previous usr/ tree", t)
                throw IOException("运行环境部署失败，已恢复原运行环境：${t.message}", t)
            }
            if (envBackupCreated) RuntimeEnvBackup.restoreLatestJsonSnapshot(ctx, previousLatestJson)
            val preservedPrior = priorPartialQuarantine?.takeIf { pathExistsNoFollow(it) }
            throw IOException(
                if (preservedPrior != null) {
                    "运行环境部署失败，无完整旧运行环境可恢复；原不完整环境已隔离保留在 ${preservedPrior.absolutePath}"
                } else {
                    "运行环境部署失败，无完整旧运行环境可恢复"
                },
                t,
            )
        }

        // 新树完整就绪后，才清理所有已确认无用的旧备份与历史隔离树；任何失败路径都不会走到这里。
        for (stale in (cacheEntriesWithPrefix(ctx.cacheDir, "usr.backup-") +
            cacheEntriesWithPrefix(ctx.cacheDir, "usr.partial-"))) {
            if (!pathExistsNoFollow(stale)) continue
            if (!deleteRecursivelyNoFollow(stale)) {
                android.util.Log.w("kimbox", "stale runtime backup/quarantine remains in cache: ${stale.absolutePath}")
            }
        }
    }

    /** 初始配置只在缺失时写入，避免升级覆盖设备上已登录的状态 */
    fun ensureHome(ctx: Context) {
        ensureHome(ctx, null)
    }

    @Synchronized
    internal fun ensureHome(
        ctx: Context,
        homeEnvReplaceForTest: ((temporary: File, target: File) -> Boolean)?,
    ) {
        val home = File(ctx.filesDir, "home")
        val ready = File(home, ".home_ready")
        if (ready.exists()) {
            if (!tryEnsureHomeEnvRule(ctx, homeEnvReplaceForTest)) return
            ensureAgentsMd(ctx)
            return
        }
        // 兼容旧版/异常状态：.kimi-code 目录在就说明初始化过，只补 marker 和缺失的注入文件，
        // 绝不整包覆盖（agent 可能删过个别文件如 config.toml，覆盖会把用户定制重置回出厂）
        if (File(home, ".kimi-code").isDirectory) {
            if (!tryEnsureHomeEnvRule(ctx, homeEnvReplaceForTest)) return
            home.mkdirs()
            ready.writeText("1\n")
            ensureAgentsMd(ctx)
            return
        }
        KimiState.status = "正在写入初始配置…"
        extractTarGz(ctx, "kimihome.pkg", home)
        ready.writeText("1\n")
        // 首次解压后立即登记种子哈希和版本：此时文件确定是官方种子，
        // 避免后续 SEED_VERSION 变化时因缺哈希而无法识别官方文件
        registerSeedHashes(ctx)
        tryEnsureHomeEnvRule(ctx, homeEnvReplaceForTest)
    }

    /** 追加失败不阻断启动，也暂停本轮种子覆盖，防止已知官方旧哈希随后被替换。 */
    private fun tryEnsureHomeEnvRule(
        ctx: Context,
        replaceForTest: ((temporary: File, target: File) -> Boolean)?,
    ): Boolean {
        val target = File(ctx.filesDir, "home/.kimi-code/AGENTS.md")
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
            android.util.Log.w("kimbox", "AGENTS.md is a symbolic link; HOME rule migration and seed update skipped")
            return false
        }
        return try {
            ensureHomeEnvRule(ctx, replaceForTest)
            true
        } catch (t: Exception) {
            android.util.Log.w("kimbox", "HOME rule append failed; original AGENTS.md retained for next launch retry", t)
            false
        }
    }

    /**
     * KimiPocket 1.1 独立迁移：只给缺少完整原厂 HOME 规则的旧 AGENTS.md 追加一次短块。
     * 原文逐字节保留；同目录临时文件写完并同步后才替换，失败时原路径内容不变，下次启动可重试。
     */
    @Synchronized
    internal fun ensureHomeEnvRule(
        ctx: Context,
        replaceForTest: ((temporary: File, target: File) -> Boolean)? = null,
        afterTemporaryWriteForTest: (() -> Unit)? = null,
    ) {
        val target = File(ctx.filesDir, "home/.kimi-code/AGENTS.md")
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) return
        if (!target.isFile) return
        val original = target.readBytes()
        val text = String(original, Charsets.UTF_8)
        if (text.contains(HOME_ENV_RULE_MARKER) ||
            FACTORY_HOME_ENV_RULE_ANCHORS.all(text::contains)
        ) return

        val separator = when {
            original.isEmpty() -> ""
            original.last() == '\n'.code.toByte() -> "\n"
            else -> "\n\n"
        }
        val updated = original + separator.toByteArray(Charsets.UTF_8) +
            HOME_ENV_RULE_BLOCK.toByteArray(Charsets.UTF_8) + "\n".toByteArray()
        val temporary = File.createTempFile(".${target.name}.home-env-", ".tmp", target.parentFile)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(updated)
                output.fd.sync()
            }
            afterTemporaryWriteForTest?.invoke()
            if (java.nio.file.Files.isSymbolicLink(target.toPath()) ||
                !target.isFile || !target.readBytes().contentEquals(original)
            ) {
                throw IOException("AGENTS.md 在 HOME 环境规则写入期间已变化，本次未替换")
            }
            val replaced = replaceForTest?.invoke(temporary, target) ?: temporary.renameTo(target)
            if (!replaced) throw IOException("HOME 环境规则写入失败，原 AGENTS.md 未改动")
            android.util.Log.i("kimbox", "appended KimiPocket 1.1 HOME environment rule to AGENTS.md")
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    /**
     * 老装机补偿 + 版本更新：记忆模块的注入文件缺失时单独补种（不整包重解压）。
     * 当 SEED_VERSION 增加时，仅覆盖已知官方种子（通过 KNOWN_SEED_HASHES 判定）：
     * - 文件不存在 → 写入新种子
     * - 文件存在且哈希 ∈ KNOWN_SEED_HASHES → 未修改的官方种子 → 覆盖为新版本
     * - 文件存在且哈希 ∉ KNOWN_SEED_HASHES → 用户改过或来源不明 → 保留不覆盖
     *
     * .seedhash 仅作诊断记录（写入当前文件的实际哈希），不作为覆盖授权依据。
     * 兼容旧版写错基线的设备：错误基线不再被信任，天然自愈。
     */
    @Synchronized
    fun ensureAgentsMd(ctx: Context) {
        // 读取/补种前同样校验一次种子包（单次哈希覆盖全部种子条目读取，避免逐条目重复校验）
        AssetHashVerifier.verifyAsset(ctx, "kimihome.pkg")
        val seeds = SEED_PATHS

        val versionFile = File(ctx.filesDir, "home/.kimi-code/.seed_version")
        val installedVersion = try {
            if (versionFile.exists()) versionFile.readText().trim().toIntOrNull() else null
        } catch (_: Exception) { null }
        val needsUpdate = installedVersion != SEED_VERSION

        for (name in seeds) {
            val target = File(ctx.filesDir, "home/$name")
            val data = readAssetEntry(ctx, "kimihome.pkg", name) ?: continue
            val hashFile = File(target.parentFile, "${target.name}.seedhash")

            if (!target.exists()) {
                // 文件缺失：始终补种
                target.parentFile?.mkdirs()
                target.writeBytes(data)
                hashFile.writeText(sha256hex(data))
                android.util.Log.i("kimbox", "seeded home/$name (missing)")
            } else if (needsUpdate) {
                val currentHash = sha256hex(target.readBytes())
                val knownHashes = KNOWN_SEED_HASHES[name]
                if (knownHashes == null) {
                    // 表里没有这个 key = 开发者新增种子文件时忘了登记哈希表。
                    // 按「来源不明」保留不覆盖，但必须打 warning 暴露配置缺陷，
                    // 否则会被误当成用户自定义而难以排查。
                    android.util.Log.w("kimbox", "KNOWN_SEED_HASHES has no entry for $name; treating as user-customized (did you forget to register official hashes?)")
                }
                if (currentHash in (knownHashes ?: emptySet())) {
                    // 磁盘文件是已知官方种子 → 安全覆盖
                    target.writeBytes(data)
                    hashFile.writeText(sha256hex(data))
                    android.util.Log.i("kimbox", "updated seed home/$name (v$SEED_VERSION)")
                } else {
                    // 哈希不在已知官方集合中 → 用户改过或来源不明 → 保留
                    hashFile.writeText(currentHash)
                    android.util.Log.i("kimbox", "skipping seed home/$name: not a known official seed hash")
                }
            }
            // else: 版本相同且文件存在 → 不动
        }

        if (needsUpdate) {
            if ((installedVersion ?: 0) < 6) migrateThinkingEffortMax(ctx)
            versionFile.parentFile?.mkdirs()
            versionFile.writeText("$SEED_VERSION\n")
        }
    }

    /**
     * v0.3.0（SEED_VERSION 6）起默认思考档位改为 max。config.toml 不在种子覆盖范围内
     * （登录后引擎和 agent 都会改它），这里只在种子版本从 <6 升上来时迁移一次：
     * [thinking] 段里仍是出厂值 effort = "high" 才改成 "max"，其他值一律不动。
     */
    private fun migrateThinkingEffortMax(ctx: Context) {
        val f = File(ctx.filesDir, "home/.kimi-code/config.toml")
        if (!f.isFile) return
        try {
            var inThinking = false
            var changed = false
            val out = f.readLines().map { line ->
                val t = line.trim()
                if (t.startsWith("[")) inThinking = t == "[thinking]"
                if (inThinking && t == "effort = \"high\"") {
                    changed = true
                    line.replace("\"high\"", "\"max\"")
                } else line
            }
            if (changed) {
                f.writeText(out.joinToString("\n", postfix = "\n"))
                android.util.Log.i("kimbox", "migrated config.toml [thinking] effort high -> max")
            }
        } catch (t: Throwable) {
            android.util.Log.w("kimbox", "thinking effort migration skipped: $t")
        }
    }

    /**
     * 首次解压 home 后立即登记种子信息：写入实际解压出来的文件哈希 + 当前 SEED_VERSION。
     * 此时内容确定是官方种子，可安全登记。与 Fix #1 共用 KNOWN_SEED_HASHES 做缺哈希设备的识别迁移。
     */
    internal fun registerSeedHashes(ctx: Context) {
        val seeds = SEED_PATHS
        for (name in seeds) {
            val target = File(ctx.filesDir, "home/$name")
            if (!target.isFile) continue
            val hashFile = File(target.parentFile, "${target.name}.seedhash")
            hashFile.writeText(sha256hex(target.readBytes()))
        }
        val versionFile = File(ctx.filesDir, "home/.kimi-code/.seed_version")
        versionFile.parentFile?.mkdirs()
        versionFile.writeText("$SEED_VERSION\n")
    }

    /** SHA-256 哈希（十六进制字符串） */
    private fun sha256hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun readAssetEntry(ctx: Context, asset: String, wantName: String): ByteArray? {
        ctx.assets.open(asset).use { raw ->
            TarArchiveInputStream(GZIPInputStream(BufferedInputStream(raw, 64 * 1024))).use { tar ->
                var entry = tar.nextTarEntry
                while (entry != null) {
                    if (entry.isFile && entry.name.removePrefix("./") == wantName) {
                        return tar.readBytes()
                    }
                    entry = tar.nextTarEntry
                }
            }
        }
        return null
    }

    internal fun extractTarGz(ctx: Context, asset: String, dest: File, verifiedAlready: Boolean = false) {
        if (!verifiedAlready) AssetHashVerifier.verifyAsset(ctx, asset)
        val destCanon = dest.canonicalPath
        ctx.assets.open(asset).use { raw ->
            TarArchiveInputStream(GZIPInputStream(BufferedInputStream(raw, 128 * 1024))).use { tar ->
                var entry: TarArchiveEntry? = tar.nextTarEntry
                var count = 0
                while (entry != null) {
                    val e = entry!!
                    val name = e.name.removePrefix("./")
                    if (name.isNotEmpty()) {
                        val out = File(dest, name)
                        // 防路径逃逸：canonicalPath 会解析已存在的中间符号链接，
                        // "usr/lib/evil -> /sdcard" 之后再解 "usr/lib/evil/x" 会被这里拦下
                        if (!out.canonicalPath.startsWith(destCanon + File.separator)) {
                            throw IOException("tar 条目越界：$name")
                        }
                        when {
                            e.isDirectory -> out.mkdirs()
                            e.isSymbolicLink -> {
                                val link = e.linkName
                                val resolved = if (File(link).isAbsolute) {
                                    File(link).canonicalPath
                                } else {
                                    File(out.parentFile, link).canonicalPath
                                }
                                if (!resolved.startsWith(destCanon + File.separator)) {
                                    throw IOException("tar 符号链接越界：$name -> $link")
                                }
                                out.parentFile?.mkdirs()
                                out.delete()
                                Os.symlink(link, out.path)
                            }
                            e.isFile -> {
                                out.parentFile?.mkdirs()
                                // 先删再写：若同名符号链接已存在，直接写会穿透到链接目标
                                if (out.exists() || out.isDirectory) out.delete()
                                FileOutputStream(out).use { fos ->
                                    val buf = ByteArray(128 * 1024)
                                    var n = tar.read(buf)
                                    while (n > 0) {
                                        fos.write(buf, 0, n)
                                        n = tar.read(buf)
                                    }
                                }
                                if (e.mode and 64 != 0 && !out.setExecutable(true, true)) {
                                    throw IOException("无法设置执行权限：$name")
                                }
                            }
                        }
                        count++
                        if (count % 300 == 0) KimiState.status = "正在部署运行环境…($count)"
                    }
                    entry = tar.nextTarEntry
                }
            }
        }
    }
}
