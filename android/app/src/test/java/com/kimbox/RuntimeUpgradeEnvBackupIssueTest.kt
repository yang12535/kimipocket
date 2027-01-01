package com.kimbox

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeUpgradeEnvBackupIssueTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val dummyRuntimeBytes = "dummy-runtime-pkg-for-upgrade-backup-tests".toByteArray()
    private val dummyRuntimeSha = sha256Hex(dummyRuntimeBytes)

    @Before
    fun mountDeterministicFixtures() {
        cleanAll()
        val khBytes = buildFixtureKimihomePkg()
        val manifestText = "$dummyRuntimeSha  runtime.pkg\n${sha256Hex(khBytes)}  kimihome.pkg\n"
        val fixtureApk = File(ctx.cacheDir, "env-backup-fixture.apk")
        ZipOutputStream(fixtureApk.outputStream()).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry("assets/$name"))
                zip.write(data)
                zip.closeEntry()
            }
            put("runtime.pkg", dummyRuntimeBytes)
            put("kimihome.pkg", khBytes)
            put(AssetHashVerifier.MANIFEST_ASSET, manifestText.toByteArray())
        }
        val cookie = ctx.assets.javaClass.getMethod("addAssetPath", String::class.java)
            .invoke(ctx.assets, fixtureApk.absolutePath) as Int
        assertTrue(cookie > 0)
    }

    @After
    fun tearDownEnv() {
        cleanAll()
    }

    private fun cleanAll() {
        RuntimeEnvBackup.backupDir(ctx).deleteRecursively()
        File(ctx.filesDir, "usr").deleteRecursively()
        File(ctx.filesDir, "home/.kimi-code").deleteRecursively()
        File(ctx.filesDir, "home/.home_ready").delete()
        ctx.cacheDir.listFiles()?.filter { it.name.startsWith("usr.") }?.forEach { it.deleteRecursively() }
    }

    private fun sha256Hex(b: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun buildFixtureKimihomePkg(): ByteArray {
        val staging = File(System.getProperty("kimipocket.stagingHomeDir")!!)
        val names = listOf(
            ".kimi-code/AGENTS.md",
            ".kimi-code/skills/kimipocket-update/SKILL.md",
            ".kimi-code/skills/memory-init/SKILL.md",
            ".kimi-code/skills/memory-organizer/SKILL.md",
            ".kimi-code/skills/memory-recall/SKILL.md",
            ".kimi-code/work-env.sh",
        )
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                for (n in names) {
                    val data = File(staging, n).readBytes()
                    val e = TarArchiveEntry(n)
                    e.size = data.size.toLong()
                    e.mode = 420
                    tar.putArchiveEntry(e)
                    tar.write(data)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        return bos.toByteArray()
    }

    private fun extractRunnableNewTree(usr: File) {
        File(usr, "bin/node").apply {
            parentFile?.mkdirs()
            writeText("fresh-runtime-node")
            assertTrue(setExecutable(true, true))
        }
        File(usr, "lib/libtermux-exec.so").apply {
            parentFile?.mkdirs()
            writeText("fresh-libtermux-exec")
        }
        File(usr, "var/lib/dpkg").mkdirs()
        File(usr, "var/lib/dpkg/status").writeText(
            "Package: bash\nStatus: install ok installed\nVersion: 5.3.9\n\n"
        )
    }

    private fun seedOldUsr(fromVersion: Int = 9, extraPkgs: Boolean = true): File {
        val usr = File(ctx.filesDir, "usr")
        usr.deleteRecursively()
        extractRunnableNewTree(usr)
        File(usr, ".rt_version").writeText("$fromVersion\n")
        File(usr, "bin/legacy-sentinel").writeText("old-runtime-sentinel")
        if (extraPkgs) {
            File(usr, "bin/user-apt-bin").writeText("user-apt-binary")
            File(usr, "var/lib/dpkg/status").writeText(
                "Package: bash\nStatus: install ok installed\nVersion: 5.3.9\n\n" +
                    "Package: openssh\nStatus: install ok installed\nVersion: 10.6p2-2\n\n"
            )
            File(usr, "etc/ssh").mkdirs()
            File(usr, "etc/ssh/ssh_config").writeText("Host custom\n  Port 2222\n")
            File(usr, "etc/kimbox-selftest.conf").writeText("custom-etc-marker")
        }
        return usr
    }

    private fun opener(): () -> java.io.InputStream = { ByteArrayInputStream(dummyRuntimeBytes) }

    private fun readTarTextEntries(file: File): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        TarArchiveInputStream(java.util.zip.GZIPInputStream(file.inputStream())).use { tar ->
            var e = tar.nextTarEntry
            while (e != null) {
                if (e.isFile) out[e.name] = String(tar.readBytes())
                e = tar.nextTarEntry
            }
        }
        return out
    }

    private fun readV8Agents(): ByteArray = Base64.getDecoder().decode(
        javaClass.getResource("/com/kimbox/seed-v8-AGENTS.md.b64")!!.readText().trim()
    )

    private fun markerCount(bytes: ByteArray): Int {
        val text = String(bytes)
        val marker = "<!-- kimipocket-home-env-rule-v1 -->"
        var count = 0
        var start = 0
        while (true) {
            val index = text.indexOf(marker, start)
            if (index < 0) return count
            count++
            start = index + marker.length
        }
    }

    private fun assertHomeRuleContent(bytes: ByteArray) {
        val text = String(bytes)
        assertTrue(text.contains("`cwd` 指向当前工作区"))
        assertTrue(text.contains("`${'$'}HOME/usr`"))
        assertTrue(text.contains("`${'$'}HOME/path.json`"))
        assertTrue(text.contains("source \"${'$'}HOME/.kimi-code/work-env.sh\""))
    }

    @Test
    fun runtimeUpgradeCreatesDeltaBackupAndLightsDotAfterOldUsrReset() {
        val usr = seedOldUsr(fromVersion = 9, extraPkgs = true)
        RuntimeInstaller.ensureInstalled(
            ctx, 5L * 1024 * 1024 * 1024, opener(), forceReinstall = false,
            extractNewRuntime = { extractRunnableNewTree(usr) },
        )
        assertEquals("10\n", File(usr, ".rt_version").readText())
        assertFalse("old self-installed apt binary must be gone from usr", File(usr, "bin/user-apt-bin").exists())
        assertFalse("home must remain untouched", File(ctx.filesDir, "home/.kimi-code").exists())

        val backups = RuntimeEnvBackup.listBackups(ctx)
        assertEquals(1, backups.size)
        val state = RuntimeEnvBackup.readLatest(ctx)!!
        assertTrue(state.unviewed)
        assertEquals("runtime_upgrade", state.reason)
        assertEquals(1, state.extraPackageCount)
        assertTrue(state.extraPackagesSummary.contains("openssh"))

        val entries = readTarTextEntries(backups.first())
        assertEquals("custom-etc-marker", entries["etc/kimbox-selftest.conf"])
        assertEquals("Host custom\n  Port 2222\n", entries["etc/ssh/ssh_config"])
        assertTrue(entries.getValue("dpkg-status.orig").contains("Package: openssh"))
        val m = JSONObject(entries.getValue("manifest.json"))
        assertEquals(9, m.getInt("fromRuntimeVersion"))
        assertEquals(10, m.getInt("toRuntimeVersion"))
        val extras = m.getJSONArray("extraPackages")
        assertEquals(1, extras.length())
        assertEquals("openssh", extras.getJSONObject(0).getString("name"))

        assertFalse("no cache rollback backup leftovers", ctx.cacheDir.listFiles()?.any {
            it.name.startsWith("usr.backup-") || it.name.startsWith("usr.partial-")
        } == true)
    }

    @Test
    fun failedUpgradeRollbackRestoresOldUsrAndDoesNotLeaveRedDot() {
        val usr = seedOldUsr(fromVersion = 9, extraPkgs = true)
        val err = runCatching {
            RuntimeInstaller.ensureInstalled(
                ctx, 5L * 1024 * 1024 * 1024, opener(), forceReinstall = false,
                extractNewRuntime = {
                    // 部署出一个缺 node 的坏树，触发安装器回滚
                    File(usr, "lib").mkdirs()
                    File(usr, "lib/libtermux-exec.so").writeText("partial")
                },
            )
        }.exceptionOrNull()
        assertTrue(err is IOException)
        assertTrue(err!!.message!!.contains("已恢复原运行环境"))
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertTrue("old self-installed package must survive rollback", File(usr, "bin/user-apt-bin").isFile)
        assertEquals("custom-etc-marker", File(usr, "etc/kimbox-selftest.conf").readText())
        assertFalse("must NOT light red dot when rollback restored old usr", RuntimeEnvBackup.hasUnviewedBackup(ctx))
        assertFalse(ctx.cacheDir.listFiles()?.any { it.name.startsWith("usr.") } == true)
    }

    @Test
    fun backupFailureNeverBlocksRuntimeUpgrade() {
        val usr = seedOldUsr(fromVersion = 9, extraPkgs = true)
        // 在 filesDir/env-backups 路径放一个同名普通文件，使备份目录无法创建从而注入备份写失败
        val blocker = File(ctx.filesDir, "env-backups")
        blocker.deleteRecursively()
        blocker.writeText("not-a-directory")
        try {
            RuntimeInstaller.ensureInstalled(
                ctx, 5L * 1024 * 1024 * 1024, opener(), forceReinstall = false,
                extractNewRuntime = { extractRunnableNewTree(usr) },
            )
            assertEquals("10\n", File(usr, ".rt_version").readText())
            assertFalse(File(usr, "bin/user-apt-bin").exists())
        } finally {
            blocker.delete()
        }
    }

    @Test
    fun sameRuntimeVersionEarlyReturnNeverBacksUpOrReextracts() {
        val usr = seedOldUsr(fromVersion = 10, extraPkgs = true)
        RuntimeInstaller.ensureInstalled(
            ctx, 1024L, null, forceReinstall = false,
            extractNewRuntime = { throw AssertionError("must not extract for same version") },
        )
        assertTrue(File(usr, "bin/user-apt-bin").isFile)
        assertTrue(RuntimeEnvBackup.listBackups(ctx).isEmpty())
        assertFalse(RuntimeEnvBackup.hasUnviewedBackup(ctx))
    }

    @Test
    fun selfHealWithExtraPackagesBacksUpWithSelfHealReasonAndLightsDot() {
        val usr = seedOldUsr(fromVersion = 10, extraPkgs = true)
        RuntimeInstaller.ensureInstalled(
            ctx, 5L * 1024 * 1024 * 1024, opener(), forceReinstall = true,
            extractNewRuntime = { extractRunnableNewTree(usr) },
        )
        assertEquals("10\n", File(usr, ".rt_version").readText())
        val state = RuntimeEnvBackup.readLatest(ctx)!!
        assertEquals("self_heal", state.reason)
        assertEquals(1, state.extraPackageCount)
        assertTrue(state.unviewed)
    }

    @Test
    fun missingSeedIsAlwaysRestoredAndModifiedOfficialSeedsUpgradeSafely() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        // 模拟老装机 SEED_VERSION=8：AGENTS.md 用历史官方 v8 种子内容，work-env.sh 尚未存在
        val repoStaging = File(System.getProperty("kimipocket.stagingHomeDir")!!)
        val newAgents = File(repoStaging, ".kimi-code/AGENTS.md").readBytes()
        val newWorkEnv = File(repoStaging, ".kimi-code/work-env.sh").readBytes()

        // 用 v0.4.0-dev 已知官方哈希不可伪造内容，直接通过替换资产里的 AGENTS.md 内容构造合法哈希场景：
        // 先写入当前新种子并登记缺失的 work-env.sh 场景（老装机最常见路径：work-env.sh 缺失必补种）
        File(seedDir, ".seed_version").writeText("8\n")
        RuntimeInstaller.ensureAgentsMd(ctx)
        assertEquals(String(newAgents), File(seedDir, "AGENTS.md").readText())
        assertArrayEquals(newWorkEnv, File(seedDir, "work-env.sh").readBytes())
        assertTrue(File(seedDir, "skills/memory-organizer/SKILL.md").isFile)
        assertEquals("14\n", File(seedDir, ".seed_version").readText())

        // 用户改过 AGENTS.md 后，即使未来 SEED_VERSION 再变也不覆盖；删掉 work-env.sh 仍应补种
        File(seedDir, "AGENTS.md").writeText("用户自定义提示词，别覆盖我")
        File(seedDir, ".seed_version").writeText("8\n")
        File(seedDir, "work-env.sh").delete()
        RuntimeInstaller.ensureAgentsMd(ctx)
        assertEquals("用户自定义提示词，别覆盖我", File(seedDir, "AGENTS.md").readText())
        assertArrayEquals(newWorkEnv, File(seedDir, "work-env.sh").readBytes())
        assertEquals("14\n", File(seedDir, ".seed_version").readText())
    }

    @Test
    fun officialV9MenuHintsUpgradeButLocalEditsSurvive() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        val current = File(System.getProperty("kimipocket.stagingHomeDir")!!, ".kimi-code")
        val guide = "skills/kimipocket-update/SKILL.md"
        val custom = "# 自定义环境脚本"
        File(seedDir, "work-env.sh").writeText(custom)
        File(seedDir, ".seed_version").writeText("9\n")
        val oldGuide = File(current, guide).readText()
            .replace("设置 → 高级设置 → 导出文件", "设置 → 导出文件")
        assertEquals("9eb40f84f894c3df3af4568ecdbb12136ed768b5fd6f1796885a3402bca89062", sha256Hex(oldGuide.toByteArray()))
        File(seedDir, guide).apply { parentFile!!.mkdirs(); writeText(oldGuide) }

        RuntimeInstaller.ensureAgentsMd(ctx)

        assertEquals(File(current, guide).readText(), File(seedDir, guide).readText())
        assertEquals(custom, File(seedDir, "work-env.sh").readText())
        assertEquals("14\n", File(seedDir, ".seed_version").readText())
    }

    @Test
    fun knownOfficialV8AgentsHashIsRecognizedAndUpgradedToNewSeed() {
        val v8Bytes = readV8Agents()
        assertEquals(
            "d31583448ddf5ddd0a5d97fa877979defec171d2c237f85868f83a9c522b80e2",
            sha256Hex(v8Bytes),
        )
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        File(seedDir, "AGENTS.md").writeBytes(v8Bytes)
        File(seedDir, ".seed_version").writeText("8\n")
        // work-env.sh 预放一个用户自定义文件，验证官方覆盖只针对「已知官方哈希」，用户改过的不覆盖
        val customWorkEnv = "# 用户自己改过的 work-env.sh\n"
        File(seedDir, "work-env.sh").writeText(customWorkEnv)

        RuntimeInstaller.ensureAgentsMd(ctx)

        val repoStaging = File(System.getProperty("kimipocket.stagingHomeDir")!!)
        val upgraded = File(seedDir, "AGENTS.md").readBytes()
        assertArrayEquals(File(repoStaging, ".kimi-code/AGENTS.md").readBytes(), upgraded)
        assertEquals("原厂新版已有完整 HOME 规则，不能再追加短块", 0, markerCount(upgraded))
        assertEquals("官方 v8 AGENTS.md 哈希在 KNOWN_SEED_HASHES 中，必须自动升级为新种子", 14, File(seedDir, ".seed_version").readText().trim().toInt())
        assertEquals("用户改过的 work-env.sh 绝不覆盖", customWorkEnv, File(seedDir, "work-env.sh").readText())
        assertTrue(File(seedDir, "work-env.sh.seedhash").isFile)
    }

    @Test
    fun customizedLegacyAgentsKeepsEveryOriginalByteAndAppendsOnlyOnceAcrossRestarts() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        val original = readV8Agents() + "\n用户自己的规则（文件末尾没有换行）".toByteArray()
        val agents = File(seedDir, "AGENTS.md").apply { writeBytes(original) }
        File(seedDir, ".seed_version").writeText("10\n")
        File(ctx.filesDir, "home/.home_ready").writeText("1\n")

        RuntimeInstaller.ensureHome(ctx)

        val migrated = agents.readBytes()
        assertArrayEquals(original, migrated.copyOfRange(0, original.size))
        assertEquals(1, markerCount(migrated))
        assertHomeRuleContent(migrated)

        RuntimeInstaller.ensureHome(ctx)
        RuntimeInstaller.ensureHome(ctx)
        assertArrayEquals("重复启动必须保持完全相同的文件字节", migrated, agents.readBytes())
        assertEquals(1, markerCount(agents.readBytes()))
    }

    @Test
    fun knownOfficialLegacyAgentsIsProtectedBeforeExistingSeedUpgrade() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        val original = readV8Agents()
        val agents = File(seedDir, "AGENTS.md").apply { writeBytes(original) }
        File(seedDir, ".seed_version").writeText("8\n")
        File(ctx.filesDir, "home/.home_ready").writeText("1\n")

        RuntimeInstaller.ensureHome(ctx)

        val migrated = agents.readBytes()
        assertArrayEquals("旧官方原文必须先追加保护，不能被种子覆盖", original, migrated.copyOfRange(0, original.size))
        assertEquals(1, markerCount(migrated))
        assertHomeRuleContent(migrated)
        assertEquals("14\n", File(seedDir, ".seed_version").readText())
    }

    @Test
    fun factoryHomeRulesFromV055AndV060AreNotDuplicated() {
        val current = File(
            System.getProperty("kimipocket.stagingHomeDir")!!,
            ".kimi-code/AGENTS.md",
        ).readText()
        val v060 = current.lines().filterNot { it.contains("`memory-recall`") }.joinToString("\n")
        assertEquals("b618c59e4b7426da7ba80d191a72399931ea69c99540b7e65b2d0c1062937bd8", sha256Hex(v060.toByteArray()))
        val v055 = v060
            .replace(
                "并在「设置」悬浮钮、「高级设置」和「环境迁移与备份」亮小红点提示",
                "并在「设置」悬浮钮和「维护 → 环境迁移与备份」亮小红点提示",
            )
            .replace("设置 → 高级设置 → 重启引擎", "设置 → 维护 → 重启引擎")
            .toByteArray()
        assertEquals(
            "3b181893eff4e4f8baba4cf2c27c66f0f8969dc37a8d74307cac71321aa6b7dc",
            sha256Hex(v055),
        )

        for (official in listOf(v055, v060.toByteArray(), current.toByteArray())) {
            val agents = File(ctx.filesDir, "home/.kimi-code/AGENTS.md")
            agents.parentFile!!.mkdirs()
            agents.writeBytes(official)
            RuntimeInstaller.ensureHomeEnvRule(ctx)
            assertArrayEquals(official, agents.readBytes())
            assertEquals(0, markerCount(agents.readBytes()))
        }
    }

    @Test
    fun recallSeedUpgradesOfficialInstructionsAndPreservesCustomFiles() {
        val seed = File(ctx.filesDir, "home/.kimi-code").apply { mkdirs() }
        val agents = File(seed, "AGENTS.md")
        val factory = File(System.getProperty("kimipocket.stagingHomeDir")!!, ".kimi-code/AGENTS.md").readText()
        val previous = factory.lines().filterNot { it.contains("`memory-recall`") }.joinToString("\n")
        agents.writeText(previous)
        File(seed, ".seed_version").writeText("13\n")
        RuntimeInstaller.ensureHome(ctx)
        assertEquals(factory, agents.readText())
        assertEquals(1, factory.lines().count { it.contains("`memory-recall`") })
        val skill = File(seed, "skills/memory-recall/SKILL.md")
        val content = skill.readText()
        for (key in listOf("name: memory-recall", "kimipocket-auto-memory-begin", "memory-organizer/drafts/",
                "updatedAt", "并发冲突未合并", "只读")) assertTrue(key, content.contains(key))

        val custom = previous + "\n自定义规则"
        agents.writeText(custom)
        skill.writeText("自己的查阅规则")
        File(seed, ".seed_version").writeText("13\n")
        RuntimeInstaller.ensureHome(ctx)
        assertEquals(custom, agents.readText())
        assertEquals("自己的查阅规则", skill.readText())
        assertTrue(skill.delete())
        RuntimeInstaller.ensureHome(ctx)
        assertEquals(content, skill.readText())
    }

    @Test
    fun freshInstallUsesCompleteFactoryHomeRuleWithoutMigrationBlock() {
        RuntimeInstaller.ensureHome(ctx)

        val agents = File(ctx.filesDir, "home/.kimi-code/AGENTS.md").readBytes()
        val factory = File(
            System.getProperty("kimipocket.stagingHomeDir")!!,
            ".kimi-code/AGENTS.md",
        ).readBytes()
        assertArrayEquals(factory, agents)
        assertEquals(0, markerCount(agents))
        assertEquals("14\n", File(ctx.filesDir, "home/.kimi-code/.seed_version").readText())
    }

    @Test
    fun failedHomeRuleReplacementPreservesOriginalAndCanRetry() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        val original = readV8Agents()
        val agents = File(seedDir, "AGENTS.md").apply { writeBytes(original) }
        File(seedDir, ".seed_version").writeText("8\n")
        File(ctx.filesDir, "home/.home_ready").writeText("1\n")

        val error = runCatching {
            RuntimeInstaller.ensureHome(ctx) { _, _ -> false }
        }.exceptionOrNull()

        assertNull("追加失败不能阻断 ensureHome", error)
        assertArrayEquals(original, agents.readBytes())
        assertEquals(0, markerCount(agents.readBytes()))
        assertEquals("失败本轮必须暂停种子覆盖", "8\n", File(seedDir, ".seed_version").readText())

        RuntimeInstaller.ensureHome(ctx)
        val retried = agents.readBytes()
        assertArrayEquals(original, retried.copyOfRange(0, original.size))
        assertEquals(1, markerCount(retried))
        RuntimeInstaller.ensureHome(ctx)
        assertArrayEquals(retried, agents.readBytes())
    }

    @Test
    fun userEditDuringTemporaryWriteIsPreservedAndRetried() {
        val agents = File(ctx.filesDir, "home/.kimi-code/AGENTS.md")
        agents.parentFile!!.mkdirs()
        val original = readV8Agents()
        agents.writeBytes(original)
        val edited = original + "\n临时写入期间的用户编辑".toByteArray()

        val error = runCatching {
            RuntimeInstaller.ensureHomeEnvRule(
                ctx,
                afterTemporaryWriteForTest = { agents.writeBytes(edited) },
            )
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("已变化"))
        assertArrayEquals(edited, agents.readBytes())
        RuntimeInstaller.ensureHomeEnvRule(ctx)
        val retried = agents.readBytes()
        assertArrayEquals(edited, retried.copyOfRange(0, edited.size))
        assertEquals(1, markerCount(retried))
    }

    @Test
    fun symbolicLinkAgentsIsIgnoredWithoutReplacingLinkOrTarget() {
        val seedDir = File(ctx.filesDir, "home/.kimi-code")
        seedDir.mkdirs()
        val outside = File(ctx.filesDir, "outside-AGENTS.md").apply { writeBytes(readV8Agents()) }
        val original = outside.readBytes()
        val agents = File(seedDir, "AGENTS.md")
        java.nio.file.Files.createSymbolicLink(agents.toPath(), outside.toPath())
        File(seedDir, ".seed_version").writeText("8\n")
        File(ctx.filesDir, "home/.home_ready").writeText("1\n")

        RuntimeInstaller.ensureHome(ctx)

        assertTrue(java.nio.file.Files.isSymbolicLink(agents.toPath()))
        assertArrayEquals(original, outside.readBytes())
        assertEquals("8\n", File(seedDir, ".seed_version").readText())
    }
}
