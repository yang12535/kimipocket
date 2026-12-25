package com.kimbox

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeEnvBackupTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun cleanEnvDir() {
        RuntimeEnvBackup.backupDir(ctx).deleteRecursively()
    }

    private fun readTarEntries(file: File): Map<String, Pair<ByteArray?, String?>> {
        val out = LinkedHashMap<String, Pair<ByteArray?, String?>>()
        TarArchiveInputStream(GZIPInputStream(file.inputStream())).use { tar ->
            var e = tar.nextTarEntry
            while (e != null) {
                if (e.isSymbolicLink) {
                    out[e.name] = Pair(null, e.linkName)
                } else if (e.isFile) {
                    out[e.name] = Pair(tar.readBytes(), null)
                }
                e = tar.nextTarEntry
            }
        }
        return out
    }

    private fun seedUsrWithExtras(): File {
        val usr = File(ctx.filesDir, "usr")
        usr.deleteRecursively()
        File(usr, "bin").mkdirs()
        File(usr, "bin/node").writeText("system-node-binary-should-not-be-in-backup")
        File(usr, ".rt_version").writeText("9\n")
        File(usr, "var/lib/dpkg").mkdirs()
        File(usr, "var/lib/dpkg/status").writeText(
            """
            Package: bash
            Status: install ok installed
            Version: 5.3.9

            Package: openssh
            Status: install ok installed
            Version: 10.6p2-2

            Package: 7zip
            Status: install ok installed
            Version: 26.06

            Package: removedpkg
            Status: deinstall ok config-files
            Version: 1.0

            Package: halfpkg
            Status: install ok half-installed
            Version: 2.0
            """.trimIndent() + "\n",
        )
        File(usr, "etc/apt/sources.list.d").mkdirs()
        File(usr, "etc/apt/sources.list.d/custom.list").writeText("deb https://example.invalid/apt termux main\n")
        File(usr, "etc/ssh").mkdirs()
        File(usr, "etc/ssh/ssh_config").writeText("Host *\n  ServerAliveInterval 30\n")
        symlinkSafe("ssh/ssh_config", File(usr, "etc/link-ssh").path)
        File(usr, "local/bin").mkdirs()
        File(usr, "local/bin/mytool").writeText("#!/bin/sh\necho hi\n")
        File(usr, "local/bin/mytool").setExecutable(true, true)
        File(usr, "local/big.bin").writeBytes(ByteArray(3 * 1024 * 1024) { 1 })
        return usr
    }

    private fun symlinkSafe(target: String, linkPath: String) {
        try {
            Files.createSymbolicLink(File(linkPath).toPath(), File(target).toPath())
        } catch (_: Throwable) {
            // 某些受限环境不支持 symlink 时跳过软链断言（Linux CI/桌面均支持）
        }
    }

    private val baseline = mapOf("bash" to "5.3.9", "node" to "26.2.0")

    @Test
    fun parseInstalledPackagesOnlyKeepsFullyInstalledEntries() {
        val m = RuntimeEnvBackup.parseInstalledPackages(
            "Package: a\nStatus: install ok installed\nVersion: 1.0\n\n" +
                "Package: b\nStatus: deinstall ok config-files\nVersion: 2.0\n\n" +
                "Package: c\nStatus: install ok unpacked\nVersion: 3.0\n\n" +
                "Package: d\nStatus: install ok installed\nVersion: 4.2\n"
        )
        assertEquals(mapOf("a" to "1.0", "d" to "4.2"), m)
        assertTrue(RuntimeEnvBackup.parseInstalledPackages("").isEmpty())
    }

    @Test
    fun baselineAssetMatchesRuntimeBuildInputSnapshot() {
        val assetProp = System.getProperty("kimipocket.baselinePackagesAsset")
        val snapProp = System.getProperty("kimipocket.runtimeBuildSnapshot")
        assertNotNull(assetProp)
        assertNotNull(snapProp)
        val assetText = File(assetProp!!).readText()
        val parsed = RuntimeEnvBackup.parseBaselineJson(assetText)
        val snap = JSONObject(File(snapProp!!).readText())
        val installedArr = snap.getJSONObject("apt").getJSONArray("installed_packages")
        val expected = mutableMapOf<String, String>()
        for (i in 0 until installedArr.length()) {
            val o = installedArr.getJSONObject(i)
            expected[o.getString("name")] = o.getString("version")
        }
        assertEquals(81, expected.size)
        assertEquals(expected, parsed)
    }

    @Test
    fun extraAndChangedBaselinePackagesComputedCorrectly() {
        val installed = mapOf("bash" to "5.4", "openssh" to "10.6", "7zip" to "26.06")
        val extra = RuntimeEnvBackup.computeExtraPackages(installed, setOf("bash"))
        assertEquals(listOf("7zip", "openssh"), extra.map { it.name })
        val changed = RuntimeEnvBackup.computeChangedBaselineVersions(installed, mapOf("bash" to "5.3", "node" to "26"))
        assertEquals(listOf(RuntimeEnvBackup.PackageVersion("bash", "5.4")), changed)
    }

    @Test
    fun backupCreatesDeltaArchiveOutsideCacheAndBuildsSafeAgentPrompt() {
        cleanEnvDir()
        try {
            val usr = seedUsrWithExtras()
            val summary = RuntimeEnvBackup.backupBeforeReplace(
                ctx, usr, fromRuntimeVersion = 9, toRuntimeVersion = 10,
                reason = "runtime_upgrade", baselinePackages = baseline, nowMs = 1_800_000_000_000L,
            )
            assertTrue(summary.archiveFile.isFile)
            assertTrue(summary.archiveFile.canonicalPath.startsWith(RuntimeEnvBackup.backupDir(ctx).canonicalPath))
            assertEquals(usr.canonicalPath, File(ctx.filesDir, "usr").canonicalPath)
            assertEquals("9\n", File(usr, ".rt_version").readText())
            assertTrue("env-backups must not be in cacheDir", !summary.archiveFile.absolutePath.startsWith(ctx.cacheDir.absolutePath))

            val entries = readTarEntries(summary.archiveFile)
            assertTrue(entries.containsKey("manifest.json"))
            assertTrue(entries.containsKey("dpkg-status.orig"))
            assertTrue(entries.containsKey("etc/apt/sources.list.d/custom.list"))
            assertTrue(entries.containsKey("etc/ssh/ssh_config"))
            assertTrue(entries.containsKey("local/bin/mytool"))
            assertFalse("usr/bin/node binary must NOT be packed", entries.containsKey("bin/node"))
            assertFalse("files >2MiB must be skipped", entries.containsKey("local/big.bin"))
            val linkEntry = entries["etc/link-ssh"]
            if (linkEntry != null) {
                assertEquals("ssh/ssh_config", linkEntry.second)
            }

            val manifestInTar = JSONObject(String(entries.getValue("manifest.json").first!!))
            assertEquals("runtime_upgrade", manifestInTar.getString("reason"))
            assertEquals(9, manifestInTar.getInt("fromRuntimeVersion"))
            assertEquals(10, manifestInTar.getInt("toRuntimeVersion"))
            val extraArr = manifestInTar.getJSONArray("extraPackages")
            assertEquals(2, extraArr.length())
            assertEquals("7zip", extraArr.getJSONObject(0).getString("name"))
            assertEquals("openssh", extraArr.getJSONObject(1).getString("name"))
            assertTrue(manifestInTar.getInt("skippedFiles") >= 1)
            val skipArr = manifestInTar.getJSONArray("skippedReasons")
            val skipList = (0 until skipArr.length()).map { skipArr.getString(it) }
            assertTrue("expected too-large reason in $skipList", skipList.contains("too-large:local/big.bin"))

            val sidecar = JSONObject(summary.manifestFile.readText())
            assertEquals(summary.archiveFile.name, sidecar.getString("archiveFileName"))
            assertEquals(summary.archiveFile.length(), sidecar.getLong("archiveBytes"))

            val prompt = summary.prompt
            assertTrue(summary.promptFile.isFile && summary.promptFile.readText() == prompt)
            assertTrue(prompt.contains(summary.archiveFile.absolutePath))
            assertTrue(prompt.contains("7zip") && prompt.contains("openssh"))
            assertTrue(prompt.contains("普通 UID") && prompt.contains("root"))
            assertTrue(prompt.contains("严禁直接解压覆盖"))
            assertTrue(prompt.contains("config.toml") && prompt.contains("server.token"))
            assertTrue(prompt.contains("一次性向我确认"))
            assertTrue(prompt.contains("kimbox-deb-rewrite"))
            assertTrue("deb rewrite hook must be invoked via stdin pipe", prompt.contains("printf '%s\\n'") && prompt.contains("| \"\$PREFIX/libexec/kimbox-deb-rewrite\"") && prompt.contains("只从 stdin 读路径列表"))
            assertTrue(prompt.contains("path.json"))
            assertTrue("prompt must warn about hardcoded libexec codec path (e.g. 7z.so) and real smoke test", prompt.contains("Codec Load Error") && prompt.contains("真实功能冒烟测试"))
            assertFalse(prompt.contains("@DOLLAR@") || prompt.contains("@ARCHIVE@") || prompt.contains("@REASON@"))
            for (tok in listOf("@FROMV@", "@TOV@", "@CREATED@", "@MANIFEST@", "@COUNT@", "@EXTRA@", "@CHANGED@")) assertFalse("unreplaced token $tok", prompt.contains(tok))
            assertTrue("literal shell variables rendered with $", prompt.contains("\$PREFIX") && prompt.contains("\$HOME/usr"))

            val latest = RuntimeEnvBackup.readLatest(ctx)
            assertNotNull(latest)
            assertTrue(latest!!.unviewed)
            assertTrue(RuntimeEnvBackup.hasUnviewedBackup(ctx))
            assertTrue(RuntimeEnvBackup.markLatestViewed(ctx))
            assertFalse(RuntimeEnvBackup.hasUnviewedBackup(ctx))
            assertNotNull("viewed backup metadata remains readable in settings", RuntimeEnvBackup.readLatest(ctx))
        } finally {
            cleanEnvDir()
            File(ctx.filesDir, "usr").deleteRecursively()
        }
    }

    @Test
    fun snapshotRestoreKeepsRedDotConsistentOnRollback() {
        cleanEnvDir()
        try {
            assertNull(RuntimeEnvBackup.snapshotLatestJson(ctx))
            val snap = RuntimeEnvBackup.snapshotLatestJson(ctx)
            val usr = seedUsrWithExtras()
            RuntimeEnvBackup.backupBeforeReplace(ctx, usr, 9, 10, "runtime_upgrade", baseline)
            assertTrue(RuntimeEnvBackup.hasUnviewedBackup(ctx))
            RuntimeEnvBackup.restoreLatestJsonSnapshot(ctx, snap)
            assertFalse(RuntimeEnvBackup.hasUnviewedBackup(ctx))
            assertFalse(File(RuntimeEnvBackup.backupDir(ctx), RuntimeEnvBackup.LATEST_FILE_NAME).exists())
        } finally {
            cleanEnvDir()
            File(ctx.filesDir, "usr").deleteRecursively()
        }
    }

    @Test
    fun keepsAtMostThreeNewestBackupsAndPrunesSidecars() {
        cleanEnvDir()
        try {
            val usr = seedUsrWithExtras()
            File(usr, "local/big.bin").delete()
            for (i in 0 until 5) {
                RuntimeEnvBackup.backupBeforeReplace(
                    ctx, usr, 9, 10, "runtime_upgrade", baseline, nowMs = 1_800_000_000_000L + i * 60_000L,
                )
            }
            val archives = RuntimeEnvBackup.listBackups(ctx)
            assertEquals(RuntimeEnvBackup.MAX_BACKUPS_KEPT, archives.size)
            val sidecars = RuntimeEnvBackup.backupDir(ctx).listFiles { f -> f.name.endsWith(".manifest.json") }
            assertEquals(3, sidecars?.size)
            assertTrue(archives.first().lastModified() >= archives.last().lastModified())
        } finally {
            cleanEnvDir()
            File(ctx.filesDir, "usr").deleteRecursively()
        }
    }

    @Test
    fun deleteBackupFilesRejectsOutsidePathsAndClearsLatestPointer() {
        cleanEnvDir()
        try {
            val outside = File(ctx.filesDir, "do-not-delete.txt").apply { writeText("safe") }
            assertFalse(RuntimeEnvBackup.deleteBackupFiles(ctx, outside))
            assertTrue(outside.isFile)
            outside.delete()

            val usr = seedUsrWithExtras()
            File(usr, "local/big.bin").delete()
            val s = RuntimeEnvBackup.backupBeforeReplace(ctx, usr, 9, 10, "runtime_upgrade", baseline)
            assertTrue(RuntimeEnvBackup.deleteBackupFiles(ctx, s.archiveFile))
            assertFalse(s.archiveFile.exists())
            assertFalse(s.manifestFile.exists())
            assertFalse(s.promptFile.exists())
            assertNull(RuntimeEnvBackup.readLatest(ctx))
        } finally {
            cleanEnvDir()
            File(ctx.filesDir, "usr").deleteRecursively()
        }
    }

    @Test
    fun selfHealWithoutExtraPackagesDoesNotLightRedDotButKeepsArchive() {
        cleanEnvDir()
        try {
            val usr = seedUsrWithExtras()
            File(usr, "var/lib/dpkg/status").writeText(
                "Package: bash\nStatus: install ok installed\nVersion: 5.3.9\n\n"
            )
            RuntimeEnvBackup.backupBeforeReplace(
                ctx, usr, 10, 10, "self_heal", baseline, markUnviewed = false,
            )
            assertFalse(RuntimeEnvBackup.hasUnviewedBackup(ctx))
            assertEquals(1, RuntimeEnvBackup.listBackups(ctx).size)
            assertEquals("self_heal", RuntimeEnvBackup.readLatest(ctx)?.reason)
        } finally {
            cleanEnvDir()
            File(ctx.filesDir, "usr").deleteRecursively()
        }
    }
}
