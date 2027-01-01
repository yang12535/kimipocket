package com.kimbox

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SelfHealRollbackIssue36Test {
    private companion object {
        // 固定最小 tar.gz 与独立写死的哈希，避免测试用被测实现生成可信基线。
        val SOURCE_ONLY_PACKAGES = mapOf(
            "engine.pkg" to Base64.getDecoder().decode("H4sIAAAAAAACA+3VMQ6CMBSA4R7FCwgFLD1PFaKg1MaWaGK8uw06GDeNwsD/La95S6e/dWazN9s6dY+ZtP5oxY/JSCs1zOh9RvnLOe6zrMwzsZBiBL0P5hSvF/N0vQnM2LP7tGp8SDvT2KRr/fT960LRP/1j1P6Nc3/I/5v+leb/p3+M1v+5Xi+HN6CxVX1JdqE7TNh/IVcl/dM/AAAAAAAAAAAAPnUHf8TgpQAoAAA="),
            "runtime.pkg" to Base64.getDecoder().decode(
                "H4sIAAAAAAAC/+3V3QqCMBiA4R13Fd6AuulmlxNZC4RS2E94+c2OQujQUfg+MDZ2soPx8kXv6sqF09M6P0yj2IJMOq3fe7Lek/bjnO6VPMpGFFJkEH04u6IQO6XkQWC/Yuq/H8Z6nK52qzeWqI/GfO9f6XX/qtX0n8NtmEN0ttzy//Hb/d+HflnBukecSzvbS+WnnPNfred/Y0xH/zn7T/9PDAAAAAAAAAAAAADwx17lNx0IACgAAA==",
            ),
            "kimihome.pkg" to Base64.getDecoder().decode(
                "H4sIAAAAAAAC/+3UywqCQBSA4Vn3FL7AeMNy3SIikjb1AqJTDF7REerts1oI7coQwv/bnOFsD//YmS60TKpUOevt5nA62kUqfsztrYLgOXvv03W9cHg/9p7n+UthuWICXWvixrLETJ311XSNkvFFlaZdCMyLPfTfZjrPW+exqKskU0Z2dRob5Rz3uyga8S983v8yDHz6n7L/16npn/4LVVTNTepSm9Hlf9t/0H8A9D9l/6+r0z8AAAAAAAAAAAAA/Ks7Ob9ZEQAoAAA=",
            ),
        )
        val SOURCE_ONLY_HASHES = mapOf(
            "engine.pkg" to "0efd0c780a48774f27f46f82c85b4cbbdb124067cc8573c571d9f7eb3cbfb15c",
            "runtime.pkg" to "cbeca8225af969dd1b5641ce25dc62fe5cf96a6dd8c6de41a6becdbe81eec89c",
            "kimihome.pkg" to "1262a7d8a247d69a7a06029be9ce2d03d5866dd55aab2eff14bb6144d348e81d",
        )
    }

    // 纯源码 CI 没有三个 .pkg。只为本测试挂载固定的小型 tar.gz 资产和固定哈希清单，
    // 让生产校验逻辑照常执行；带完整构建资产时直接使用原包。
    @Before
    fun supplySourceOnlyFixtures() {
        val app = RuntimeEnvironment.getApplication()
        val existing = app.assets.list("").orEmpty().toSet()
        val missing = SOURCE_ONLY_PACKAGES.keys.filterNot { it in existing }
        if (missing.isEmpty()) return
        val productionManifest = app.assets.open(AssetHashVerifier.MANIFEST_ASSET).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val manifest = SOURCE_ONLY_PACKAGES.keys.joinToString("\n") { name ->
            val digest = if (name in existing) {
                requireNotNull(AssetHashVerifier.parseExpectedHash(productionManifest, name)) {
                    "production manifest is missing $name"
                }
            } else {
                SOURCE_ONLY_HASHES.getValue(name)
            }
            "$digest  $name"
        } + "\n"
        val fixture = File(app.cacheDir, "rollback-fixture.apk")
        ZipOutputStream(fixture.outputStream()).use { zip ->
            fun asset(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry("assets/$name"))
                zip.write(data)
                zip.closeEntry()
            }
            missing.forEach { asset(it, SOURCE_ONLY_PACKAGES.getValue(it)) }
            asset(AssetHashVerifier.MANIFEST_ASSET, manifest.toByteArray())
        }
        val cookie = app.assets.javaClass.getMethod("addAssetPath", String::class.java)
            .invoke(app.assets, fixture.absolutePath) as Int
        assertTrue("test assets must be mounted", cookie > 0)
    }

    private fun extractRunnableTree(usr: File) {
        File(usr, "bin/node").apply {
            parentFile!!.mkdirs()
            writeText("fresh node")
            assertTrue(setExecutable(true, true))
        }
        File(usr, "lib/libtermux-exec.so").apply { parentFile!!.mkdirs(); writeText("fresh lib") }
    }

    private fun seedOldRuntime(s: KimiService): File {
        val usr = File(s.filesDir, "usr")
        File(usr, "bin").mkdirs()
        File(usr, "var/lib/dpkg").mkdirs()
        File(usr, ".rt_version").writeText("9\n")
        File(usr, "bin/legacy-sentinel").writeBytes(byteArrayOf(7, 8, 9))
        File(usr, "var/lib/dpkg/status").writeText(
            "Package: userpkg\nStatus: install ok installed\n\n" +
                "Package: oldlib\nStatus: install ok installed\n\n" +
                "Package: removedpkg\nStatus: deinstall ok config-files\n"
        )
        // home/ 登录态哨兵（自愈全程绝不动）
        File(s.filesDir, "home/.kimi-code").mkdirs()
        File(s.filesDir, "home/.kimi-code/config.toml").writeText("api_key = \"keep-login\"\n")
        return usr
    }

    private fun assertOldRuntimePreserved(s: KimiService, usr: File) {
        assertTrue("old usr must still exist", usr.isDirectory)
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertArrayEquals(byteArrayOf(7, 8, 9), File(usr, "bin/legacy-sentinel").readBytes())
        assertTrue(File(usr, "var/lib/dpkg/status").readText().contains("Package: userpkg"))
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
        assertFalse("no leftover backup dirs in cacheDir",
            s.cacheDir.listFiles()?.any { it.name.startsWith("usr.backup-") } == true)
    }

    @Test
    fun trySelfHealLowSpaceViaStatFsKeepsOldUsrIntact() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        ShadowStatFs.registerStats(s.filesDir.absolutePath, 10, 1, 1)
        val m = KimiService::class.java.getDeclaredMethod("trySelfHeal").apply { isAccessible = true }
        assertEquals(false, m.invoke(s))
        assertTrue("old usr gone, error=" + KimiState.lastError, File(usr, "bin/legacy-sentinel").isFile)
        assertOldRuntimePreserved(s, usr)
    }

    @Test
    fun lowSpacePerformSelfHealKeepsOldUsrAndRecordsPackages() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        assertFalse(s.performSelfHeal(availableBytes = 1024L))
        assertTrue(KimiState.lastError.orEmpty().contains("存储空间不足"))
        assertOldRuntimePreserved(s, usr)
        val recorded = File(s.filesDir, "logs/self-heal-packages.txt").readText()
        assertTrue(recorded.contains("userpkg") && recorded.contains("oldlib"))
        assertFalse(recorded.contains("removedpkg"))
    }

    @Test
    fun missingAssetKeepsOldUsrIntact() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        assertFalse(s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            runtimePkgOpener = { throw FileNotFoundException("injected missing runtime.pkg") },
        ))
        assertOldRuntimePreserved(s, usr)
    }

    @Test
    fun wrongHashAssetKeepsOldUsrIntact() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        assertFalse(s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            runtimePkgOpener = { ByteArrayInputStream("corrupt runtime bytes".toByteArray()) },
        ))
        assertOldRuntimePreserved(s, usr)
    }

    @Test
    fun extractFailureRollsBackAndRestoresExactOldUsr() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        assertFalse(s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            extractNewRuntime = {
                File(s.filesDir, "usr/partial-broken").apply { parentFile?.mkdirs(); writeText("half") }
                throw IOException("injected extract failure")
            },
        ))
        assertFalse("partial half-extracted tree must not survive rollback", File(usr, "partial-broken").exists())
        assertTrue(KimiState.lastError.orEmpty().contains("已恢复原运行环境"))
        assertOldRuntimePreserved(s, usr)
    }

    @Test
    fun forceReinstallSkipsSameVersionEarlyReturnAndReplacesTree() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        extractRunnableTree(usr)
        File(usr, ".rt_version").writeText("10\n") // 与当前 RUNTIME_VERSION 相同，普通路径会提前返回
        File(usr, "bin/stale-old-file").writeText("stale")
        assertTrue(s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            extractNewRuntime = {
                extractRunnableTree(usr)
            },
        ))
        assertEquals("fresh node", File(usr, "bin/node").readText())
        assertFalse("stale files from old usr must be gone", File(usr, "bin/stale-old-file").exists())
        assertFalse(File(usr, "bin/legacy-sentinel").exists())
        assertEquals("10\n", File(usr, ".rt_version").readText())
        assertFalse(s.cacheDir.listFiles()?.any { it.name.startsWith("usr.backup-") } == true)
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
    }

    @Test
    fun rollbackRestoresOldUsrWhenPartialTreeHasUndeletableSubdir() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        val stubborn = File(usr, "stubborn")
        val ok = try {
            s.performSelfHeal(
                availableBytes = 5L * 1024 * 1024 * 1024,
                extractNewRuntime = {
                    val pdir = File(s.filesDir, "usr/partial-new").apply { mkdirs() }
                    File(pdir, "half-written").writeText("partial")
                    val st = File(s.filesDir, "usr/stubborn")
                    st.mkdirs()
                    File(st, "locked-child").writeText("x")
                    st.setWritable(false, true)
                    throw IOException("injected extract failure with undeletable subdir")
                },
            )
        } finally {
            stubborn.setWritable(true, true)
            // 清理测试残留隔离目录中的只读子目录，避免污染后续测试
            s.cacheDir.listFiles()?.filter { it.name.startsWith("usr.partial-") }?.forEach { q ->
                File(q, "stubborn").setWritable(true, true)
                deleteRecursivelyNoFollow(q)
            }
        }
        val restoredSentinel = File(usr, "bin/legacy-sentinel").isFile &&
            File(usr, ".rt_version").readText().trim() == "9"
        assertTrue(
            "selfHeal returned $ok, lastError=${KimiState.lastError}, oldUsrRestored=$restoredSentinel " +
                "usrEntries=${usr.list()?.joinToString()} cacheBackups=${s.cacheDir.listFiles()?.map { it.name }?.filter { it.startsWith("usr.") }}",
            !ok && restoredSentinel,
        )
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
        assertFalse("no leftover backup dirs in cacheDir", s.cacheDir.listFiles()?.any { it.name.startsWith("usr.backup-") } == true)
    }

    @Test
    fun rollbackRestoresOldUsrOnMarkerWriteFailure() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        val ok = s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            extractNewRuntime = {
                extractRunnableTree(usr)
                // .rt_version 预建成目录，使 marker.writeText 必然失败（走 patch/marker 阶段回滚）
                File(s.filesDir, "usr/.rt_version").mkdirs()
            },
        )
        assertFalse(ok)
        assertTrue(File(usr, "bin/legacy-sentinel").isFile)
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertFalse(s.cacheDir.listFiles()?.any { it.name.startsWith("usr.") } == true)
    }

    @Test
    fun partialUsrSymlinkRollbackDoesNotFollowIntoHome() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        val ok = s.performSelfHeal(
            availableBytes = 5L * 1024 * 1024 * 1024,
            extractNewRuntime = {
                File(s.filesDir, "usr").let { if (it.exists()) deleteRecursivelyNoFollow(it) }
                Files.createSymbolicLink(
                    File(s.filesDir, "usr").toPath(),
                    File(s.filesDir, "home").toPath(),
                )
                throw IOException("injected failure after partial usr symlink")
            },
        )
        assertFalse(ok)
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
        assertTrue(File(usr, "bin/legacy-sentinel").isFile)
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertFalse("restored usr must be real directory, not symlink", Files.isSymbolicLink(usr.toPath()))
    }

    @Test
    fun failedRestoreRenameKeepsBothBackupAndQuarantineAndReportsBothPaths() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        seedOldRuntime(s)
        val partialToken = "half-written-quarantine-evidence"
        val e = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = true,
                extractNewRuntime = {
                    File(s.filesDir, "usr/partial-evidence").apply { parentFile?.mkdirs(); writeText(partialToken) }
                    throw IOException("injected extract failure before restore failure")
                },
                beforeRestoreRenameForTest = {
                    // 半成品已被隔离移走后，在原 usr 路径放一个非空目录：
                    // POSIX rename(目录 -> 非空目录) 必然 ENOTEMPTY 失败（确定性复现恢复 rename 失败）
                    File(s.filesDir, "usr/blocker").apply { parentFile?.mkdirs(); writeText("blocker") }
                },
            )
        }.exceptionOrNull()
        try {
            assertTrue(e is IOException)
            val msg = e!!.message.orEmpty()
            val backups = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.backup-") }
            val quarantines = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.partial-") }
            assertEquals("complete backup must be preserved", 1, backups.size)
            assertEquals("quarantined partial tree must be preserved (not deleted)", 1, quarantines.size)
            assertEquals("9\n", File(backups[0], ".rt_version").readText())
            assertTrue(File(backups[0], "bin/legacy-sentinel").isFile)
            assertEquals(partialToken, File(quarantines[0], "partial-evidence").readText())
            assertTrue("error must contain real backup path", msg.contains(backups[0].absolutePath))
            assertTrue("error must contain real quarantine path", msg.contains(quarantines[0].absolutePath))
            assertTrue("home login state must never be touched", File(s.filesDir, "home/.kimi-code/config.toml").isFile)
            assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
        } finally {
            deleteRecursivelyNoFollow(File(s.filesDir, "usr"))
            s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.") }.forEach { deleteRecursivelyNoFollow(it) }
        }
    }

    private fun seedBackupDir(cacheDir: File, name: String, version: String = "9\n", sentinel: String = "GOOD_OLD_TREE"): File {
        val dir = File(cacheDir, name)
        File(dir, "bin").mkdirs()
        if (version.isNotEmpty()) File(dir, ".rt_version").writeText(version)
        File(dir, "bin/legacy-sentinel").writeText(sentinel)
        return dir
    }

    @Test
    fun orphanCompleteBackupRecoveredBeforeLowSpacePreflight() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        seedBackupDir(s.cacheDir, "usr.backup-1700000000000000000")
        val usr = File(s.filesDir, "usr")
        assertFalse(usr.exists())

        val e = runCatching {
            RuntimeInstaller.ensureInstalled(s.applicationContext, 1024L, null, forceReinstall = false)
        }.exceptionOrNull()

        assertTrue("low space preflight must still reject install after recovery: $e", e is IOException)
        assertTrue(e!!.message.orEmpty().contains("存储空间不足"))
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertEquals("GOOD_OLD_TREE", File(usr, "bin/legacy-sentinel").readText())
        assertFalse("orphan backup must be renamed out of cache, not duplicated", File(s.cacheDir, "usr.backup-1700000000000000000").exists())
    }

    @Test
    fun interruptedPartialWithMultipleBackupsRestoresNewestCompleteAndCleansUpOnlyAfterSuccess() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        File(s.filesDir, "home/.kimi-code").mkdirs()
        File(s.filesDir, "home/.kimi-code/config.toml").writeText("api_key = \"keep-login\"\n")
        val usr = File(s.filesDir, "usr")
        File(usr, "partial-from-killed-install").apply { parentFile?.mkdirs(); writeText("killed-half") }
        seedBackupDir(s.cacheDir, "usr.backup-1700000000000000001", version = "9\n", sentinel = "OLDER_BACKUP")
        // 名字更新但内容不完整：绝不能优先选它，更不能把它当完整备份恢复
        seedBackupDir(s.cacheDir, "usr.backup-1700000000000000009", version = "", sentinel = "INCOMPLETE_BACKUP")
        seedBackupDir(s.cacheDir, "usr.backup-1700000000000000005", version = "9\n", sentinel = "NEWEST_COMPLETE")

        // 第一次重试再次解压失败：必须恢复最新完整备份，且不得误删其它现存完整备份或误称恢复成功
        val firstError = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = false,
                extractNewRuntime = {
                    File(usr, "partial-retry").writeText("retry-half")
                    throw IOException("first retry failed")
                },
            )
        }.exceptionOrNull()
        assertTrue(firstError is IOException)
        assertTrue(firstError!!.message.orEmpty().contains("已恢复原运行环境"))
        assertEquals("NEWEST_COMPLETE", File(usr, "bin/legacy-sentinel").readText())
        assertEquals("9\n", File(usr, ".rt_version").readText())
        val quarantinedOriginalPartial = s.cacheDir.listFiles().orEmpty()
            .map { File(it, "partial-from-killed-install") }
            .firstOrNull { it.isFile }
        assertEquals("killed-half", quarantinedOriginalPartial?.readText())
        val remainingCompleteBackups = s.cacheDir.listFiles().orEmpty()
            .filter { it.name.startsWith("usr.backup-") && File(it, ".rt_version").isFile }
        assertEquals("incomplete retry must not delete other complete backups", 1, remainingCompleteBackups.size)
        assertEquals("OLDER_BACKUP", File(remainingCompleteBackups[0], "bin/legacy-sentinel").readText())

        // 第二次重试成功：旧完整备份与历史隔离半成品均已无用，统一清理
        RuntimeInstaller.ensureInstalled(
            s.applicationContext,
            5L * 1024 * 1024 * 1024,
            null,
            forceReinstall = false,
            extractNewRuntime = {
                extractRunnableTree(usr)
            },
        )
        assertEquals("10\n", File(usr, ".rt_version").readText())
        assertEquals("fresh node", File(usr, "bin/node").readText())
        assertFalse(s.cacheDir.listFiles()?.any { it.name.startsWith("usr.backup-") } == true)
        assertFalse(s.cacheDir.listFiles()?.any { it.name.startsWith("usr.partial-") } == true)
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
    }

    @Test
    fun noCompleteBackupDoesNotRestoreInvalidBackupOrClaimOldRuntimeRestored() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val badBackup = seedBackupDir(s.cacheDir, "usr.backup-1700000000000000001", version = "", sentinel = "CORRUPT_BACKUP")
        val usr = File(s.filesDir, "usr")
        File(usr, "partial-only").apply { parentFile?.mkdirs(); writeText("original-half") }

        val e = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = false,
                extractNewRuntime = {
                    File(usr, "new-half").writeText("new-half")
                    throw IOException("extract failed without complete backup")
                },
            )
        }.exceptionOrNull()

        assertTrue(e is IOException)
        assertFalse("must not claim restored old runtime when none complete existed: ${e!!.message}",
            e.message.orEmpty().contains("已恢复原运行环境"))
        assertEquals("CORRUPT_BACKUP", File(badBackup, "bin/legacy-sentinel").readText())
        val preservedOriginalHalf = sequenceOf(File(usr, "partial-only")) +
            s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.partial-") }.map { File(it, "partial-only") }
        assertTrue("original incomplete tree must be preserved somewhere",
            preservedOriginalHalf.any { it.isFile && it.readText() == "original-half" })
    }

    @Test
    fun isolationRenameFailureReportsOnlyExistingUsrAndBackupPaths() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        val partialMarker = File(usr, "partial-before-quarantine-failure")
        val e = try {
            runCatching {
                RuntimeInstaller.ensureInstalled(
                    s.applicationContext,
                    5L * 1024 * 1024 * 1024,
                    null,
                    forceReinstall = true,
                    extractNewRuntime = {
                        partialMarker.apply { parentFile?.mkdirs(); writeText("half") }
                        // 禁止写 cacheDir 使 usr.renameTo(cacheDir/usr.partial-*) 必然失败
                        assertTrue(s.cacheDir.setWritable(false, false))
                        throw IOException("injected extract failure with locked cacheDir")
                    },
                )
            }.exceptionOrNull()
        } finally {
            s.cacheDir.setWritable(true, false)
        }

        assertTrue(e is IOException)
        val msg = e!!.message.orEmpty()
        val backups = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.backup-") }
        assertEquals("complete backup must be preserved exactly once; msg=$msg", 1, backups.size)
        assertFalse("must not report nonexistent quarantine usr.partial-* path: $msg", msg.contains("usr.partial-"))
        assertTrue("must report real filesDir/usr path: $msg", msg.contains(usr.absolutePath))
        assertTrue("must report real backup path: $msg", msg.contains(backups[0].absolutePath))
        assertTrue("partial usr must really remain at original filesDir/usr path", partialMarker.isFile)
        assertEquals("half", partialMarker.readText())
        assertEquals("9\n", File(backups[0], ".rt_version").readText())
        assertArrayEquals(byteArrayOf(7, 8, 9), File(backups[0], "bin/legacy-sentinel").readBytes())
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
    }

    private fun seedRunnableV10Tree(dir: File, sentinel: String): File {
        File(dir, "bin").mkdirs()
        File(dir, "lib").mkdirs()
        File(dir, ".rt_version").writeText("10\n")
        File(dir, "bin/node").apply { writeText("node-binary"); assertTrue(setExecutable(true, true)) }
        File(dir, "lib/libtermux-exec.so").writeText("lib-binary")
        // 已有可运行的自装 KCC，恢复时不应替换它或要求新的解压空间。
        val engine = File(dir, EngineInstaller.RELATIVE)
        File(engine, "dist").mkdirs()
        File(engine, "dist/main.mjs").writeText("custom")
        File(engine, "package.json").writeText("{}")
        File(dir, "bin/legacy-sentinel").writeText(sentinel)
        return dir
    }

    @Test
    fun brokenSameVersionTreeUsesHealthyOrphanBackupOnFailedRetry() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = File(s.filesDir, "usr")
        usr.mkdirs()
        File(usr, ".rt_version").writeText("10\n")
        File(usr, "broken-only-marker").writeText("not-runnable")
        val healthy = seedRunnableV10Tree(File(s.cacheDir, "usr.backup-1700000000000000005"), "HEALTHY_ORPHAN")

        val e = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = true,
                extractNewRuntime = {
                    File(usr, "partial-retry").apply { parentFile?.mkdirs(); writeText("half") }
                    throw IOException("injected retry failure")
                },
            )
        }.exceptionOrNull()

        assertTrue(e is IOException)
        assertTrue(File(usr, "bin/node").isFile && File(usr, "bin/node").canExecute())
        assertTrue(File(usr, "lib/libtermux-exec.so").isFile)
        assertEquals("HEALTHY_ORPHAN", File(usr, "bin/legacy-sentinel").readText())
        assertFalse("healthy backup must be moved, not left duplicated in cache", healthy.exists())
    }

    @Test
    fun markerOnlyNewestBackupDoesNotBeatRunnableOlderBackup() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = File(s.filesDir, "usr")
        File(usr, "partial-killed").apply { parentFile?.mkdirs(); writeText("half") }
        File(s.cacheDir, "usr.backup-300/.rt_version").apply {
            parentFile?.mkdirs(); writeText("10\n")
        }
        seedRunnableV10Tree(File(s.cacheDir, "usr.backup-200"), "OLDER_RUNNABLE")

        // 恢复出的同版本树无需再次解压，低空间也能直接启动。
        RuntimeInstaller.ensureInstalled(s.applicationContext, 1024L, null, forceReinstall = false)
        assertTrue(File(usr, "bin/node").isFile && File(usr, "bin/node").canExecute())
        assertEquals("OLDER_RUNNABLE", File(usr, "bin/legacy-sentinel").readText())
        assertTrue("marker-only unusable backup must not be deleted", File(s.cacheDir, "usr.backup-300").exists())
    }

    @Test
    fun rollbackFailureReportsPriorQuarantineAndCurrentUsrPaths() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = File(s.filesDir, "usr")
        File(usr, "original-half").apply { parentFile?.mkdirs(); writeText("original") }

        val e = try {
            runCatching {
                RuntimeInstaller.ensureInstalled(
                    s.applicationContext,
                    5L * 1024 * 1024 * 1024,
                    null,
                    forceReinstall = false,
                    extractNewRuntime = {
                        File(usr, "new-half").apply { parentFile?.mkdirs(); writeText("new") }
                        assertTrue(s.cacheDir.setWritable(false, false))
                        throw IOException("retry failed with locked cacheDir")
                    },
                )
            }.exceptionOrNull()
        } finally {
            s.cacheDir.setWritable(true, false)
        }

        assertTrue(e is IOException)
        val msg = e!!.message.orEmpty()
        val existingPartials = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.partial-") }
        assertTrue(existingPartials.isNotEmpty())
        assertTrue(existingPartials.any { File(it, "original-half").isFile })
        for (partial in existingPartials) {
            assertTrue("error must contain every existing partial path $partial: $msg", msg.contains(partial.absolutePath))
        }
        assertTrue(msg.contains(usr.absolutePath))
        assertTrue(File(usr, "new-half").isFile)
    }

    @Test
    fun futureMarkerV11OnlyTreesAndBackupsDoNotBypassCriticalFiles() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = File(s.filesDir, "usr")
        usr.mkdirs()
        File(usr, ".rt_version").writeText("11\n")
        File(usr, "marker-only-v11").writeText("not-runnable")
        seedRunnableV10Tree(File(s.cacheDir, "usr.backup-200"), "HEALTHY_V10_BACKUP")

        val e = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = true,
                extractNewRuntime = {
                    File(usr, "retry-half").writeText("half")
                    throw IOException("injected retry failure")
                },
            )
        }.exceptionOrNull()

        assertTrue(e is IOException)
        assertTrue(File(usr, "bin/node").isFile && File(usr, "bin/node").canExecute())
        assertEquals("HEALTHY_V10_BACKUP", File(usr, "bin/legacy-sentinel").readText())
    }

    @Test
    fun futureMarkerV11OnlyBackupDoesNotOutrankRunnableV10Backup() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = File(s.filesDir, "usr")
        File(usr, "partial").apply { parentFile?.mkdirs(); writeText("half") }
        val bad = File(s.cacheDir, "usr.backup-300")
        bad.mkdirs()
        File(bad, ".rt_version").writeText("11\n")
        seedRunnableV10Tree(File(s.cacheDir, "usr.backup-200"), "GOOD_OLDER_V10")

        // 恢复出的同版本树无需再次解压，低空间也能直接启动。
        RuntimeInstaller.ensureInstalled(s.applicationContext, 1024L, null, forceReinstall = false)
        assertTrue(File(usr, "bin/node").isFile && File(usr, "bin/node").canExecute())
        assertEquals("GOOD_OLDER_V10", File(usr, "bin/legacy-sentinel").readText())
        assertTrue(bad.isDirectory)
    }

    @Test
    fun symlinkUsrToHomeWithFakeCurrentRuntimeFailsPreflightAndIsReplaced() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val home = File(s.filesDir, "home").apply { mkdirs() }
        File(home, "bin").mkdirs()
        File(home, "lib").mkdirs()
        File(home, ".rt_version").writeText("10\n")
        File(home, "bin/node").apply { writeText("fake-node"); assertTrue(setExecutable(true, true)) }
        File(home, "lib/libtermux-exec.so").writeText("fake-lib")
        File(home, "bin/legacy-sentinel").writeText("EXTERNAL_HOME")
        File(s.filesDir, "home/.kimi-code").mkdirs()
        File(s.filesDir, "home/.kimi-code/config.toml").writeText("api_key = \"keep-login\"\n")
        val usr = File(s.filesDir, "usr")
        Files.createSymbolicLink(usr.toPath(), home.toPath())
        var extracted = false

        RuntimeInstaller.ensureInstalled(
            s.applicationContext,
            5L * 1024 * 1024 * 1024,
            null,
            forceReinstall = false,
            extractNewRuntime = {
                extracted = true
                File(usr, "bin/node").apply { parentFile?.mkdirs(); writeText("real-node"); setExecutable(true, true) }
                File(usr, "lib/libtermux-exec.so").apply { parentFile?.mkdirs(); writeText("real-lib") }
                File(usr, "bin/legacy-sentinel").writeText("REPAIRED_REAL_USR")
            },
        )

        assertTrue(extracted)
        assertFalse(Files.isSymbolicLink(usr.toPath()))
        assertEquals("REPAIRED_REAL_USR", File(usr, "bin/legacy-sentinel").readText())
        assertEquals("EXTERNAL_HOME", File(home, "bin/legacy-sentinel").readText())
        assertEquals("10\n", File(home, ".rt_version").readText())
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
    }

    @Test
    fun restoreFailureWithBlockerReportsBackupQuarantineAndUsrPaths() {
        val s = Robolectric.buildService(KimiService::class.java).create().get()
        val usr = seedOldRuntime(s)
        val e = runCatching {
            RuntimeInstaller.ensureInstalled(
                s.applicationContext,
                5L * 1024 * 1024 * 1024,
                null,
                forceReinstall = true,
                extractNewRuntime = {
                    File(usr, "partial-new").apply { parentFile?.mkdirs(); writeText("new-half") }
                    throw IOException("injected failure before restore rename")
                },
                beforeRestoreRenameForTest = {
                    File(usr, "blocker").apply { parentFile?.mkdirs(); writeText("blocker") }
                },
            )
        }.exceptionOrNull()

        assertTrue(e is IOException)
        val msg = e!!.message.orEmpty()
        val backups = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.backup-") }
        val partials = s.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("usr.partial-") }
        assertEquals(1, backups.size)
        assertEquals(1, partials.size)
        assertTrue(File(usr, "blocker").isFile)
        assertTrue(msg.contains(backups[0].absolutePath))
        assertTrue(msg.contains(partials[0].absolutePath))
        assertTrue(msg.contains(usr.absolutePath))
        assertEquals("api_key = \"keep-login\"\n", File(s.filesDir, "home/.kimi-code/config.toml").readText())
    }

    @Test
    fun recoveredCurrentRuntimeRetainsInstalledPackagesOnNormalStart() {
        val app = RuntimeEnvironment.getApplication()
        val backup = seedRunnableV10Tree(File(app.cacheDir, "usr.backup-123"), "user-package")
        RuntimeInstaller.ensureInstalled(app, 3_000_000_000L, { error("不应再读取安装包") })
        assertEquals("user-package", File(app.filesDir, "usr/bin/legacy-sentinel").readText())
        assertFalse(backup.exists())
    }

    @Test
    fun unusableNewNodeRollsBackBeforeCommittingVersion() {
        val app = RuntimeEnvironment.getApplication()
        val usr = seedRunnableV10Tree(File(app.filesDir, "usr"), "user-package")
        val failure = runCatching {
            RuntimeInstaller.ensureInstalled(app, 3_000_000_000L, null, forceReinstall = true,
                extractNewRuntime = {
                    extractRunnableTree(usr)
                    assertTrue(File(usr, "bin/node").setExecutable(false, false))
                })
        }.exceptionOrNull()
        assertTrue("$failure", failure is IOException && failure.message.orEmpty().contains("bin/node"))
        assertTrue(File(usr, "bin/node").canExecute())
        assertEquals("user-package", File(usr, "bin/legacy-sentinel").readText())
    }
}
