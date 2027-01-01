package com.kimbox

import android.system.Os
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineInstallerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val usr get() = File(app.filesDir, "usr")
    private val live get() = File(usr, EngineInstaller.RELATIVE)
    private val previous get() = File(live.parentFile, ".kimbox-engine-previous")
    private val staging get() = File(live.parentFile, ".kimbox-engine-staging")
    private fun pkg(stage: File, value: String = "first") {
        for (name in listOf("package.json", "dist/main.mjs", "dist/app.mjs", "web-dist/index.html")) {
            val f = File(stage, "package/$name")
            f.parentFile!!.mkdirs()
            f.writeText(value)
            if (name == "dist/main.mjs") assertTrue(f.setExecutable(true))
        }
    }

    private fun install(value: String = "first", free: Long = Long.MAX_VALUE) {
        EngineInstaller.install(usr, free, value) { pkg(it, value) }
    }

    @Test fun firstInstallUpdateAndNoOp() {
        install()
        EngineInstaller.install(usr, 0, "first") { fail("already current") }
        install("second")
        assertEquals("second", File(live, "dist/app.mjs").readText())
        assertFalse(previous.exists() || staging.exists())
    }

    @Test fun repairManagedFilesWithoutDiscardingUnknownTrees() {
        install()
        val bundle = File(live, "dist/app.mjs")
        assertTrue(bundle.delete())
        val edited = File(live, "extra").apply { writeText("preserve") }
        install()
        assertTrue(bundle.isFile)
        val backup = live.parentFile!!.listFiles()!!.single { it.name.startsWith(".kimbox-engine-damaged-") }
        assertEquals("preserve", File(backup, edited.name).readText())
        assertTrue(File(live, ".kimbox-engine").delete())
        assertTrue(File(live, "dist/main.mjs").delete())
        EngineInstaller.install(usr, 0, "next") { fail("do not overwrite an unknown layout") }
        assertTrue(bundle.isFile)
    }

    @Test fun recoverEitherSideOfRenameAndRejectBadUpgrade() {
        install()
        assertTrue(live.renameTo(previous))
        pkg(staging, "half")
        install(free = 0)
        assertFalse(previous.exists() || staging.exists())
        assertThrows(IOException::class.java) { install("new", free = 1) }
        assertThrows(IOException::class.java) {
            EngineInstaller.install(usr, Long.MAX_VALUE, "new") { it.mkdirs() }
        }
        assertThrows(IOException::class.java) {
            EngineInstaller.install(usr, Long.MAX_VALUE, "new") { throw IOException("bad digest") }
        }
        assertEquals("first", File(live, "dist/app.mjs").readText())
        assertTrue(live.copyRecursively(previous))
        install(free = 0)
        assertFalse(previous.exists() || staging.exists())
    }

    @Test fun preserveCustomInstallAndRejectSymlinkEscape() {
        install()
        val modified = File(live, "dist/app.mjs")
        modified.writeText("local edits")
        install("next")
        assertEquals("local edits", modified.readText())
        assertTrue(File(live, ".kimbox-engine").delete())
        install("next")
        assertEquals("local edits", modified.readText())
        val outside = File(app.filesDir, "home").apply { mkdirs() }
        Files.createSymbolicLink(staging.toPath(), outside.toPath())
        assertThrows(IOException::class.java) { install("next") }
        assertTrue(outside.exists())
    }

    @Test fun actualCi3MigrationKeepsToolsAndHome() {
        // 可选实包测试：放入 CI3 的 staging-final，再用带 engine.pkg 的 APK 资产运行。
        val source = System.getenv("KIMBOX_CI3_USR")
        assumeTrue(!source.isNullOrBlank())
        val from = File(requireNotNull(source))
        val old = File(from, EngineInstaller.RELATIVE)
        assertTrue(old.copyRecursively(live))
        for (name in listOf("bin/node", "lib/libtermux-exec.so", "var/lib/dpkg/status")) {
            File(from, name).copyTo(File(usr, name))
        }
        File(usr, "bin/node").setExecutable(true)
        Files.createSymbolicLink(File(usr, "bin/kimi").toPath(), Files.readSymbolicLink(File(from, "bin/kimi").toPath()))
        File(usr, ".rt_version").writeText("10\n")
        val files = listOf("usr/bin/extra", "usr/etc/custom", "home/.kimi-code/config.toml",
            "home/.kimi-code/sessions/example/wire.jsonl", "home/.kimi-code/credentials/kimi-code.json")
            .map { File(app.filesDir, it).apply { parentFile!!.mkdirs(); writeText("synthetic-$it") } }
        val protected = files + listOf("bin/node", "lib/libtermux-exec.so", "var/lib/dpkg/status", ".rt_version").map { File(usr, it) }
        val before = protected.associateWith { it.inputStream().use(AssetHashVerifier::sha256Hex) }
        assertFalse(File(live, "dist/app.mjs").exists())
        repeat(2) {
            RuntimeInstaller.ensureInstalled(app, if (it == 0) 200_000_000L else 1L, { error("不能重装基础包") })
            assertTrue(File(live, "package.json").readText().contains("\"2.12.0\""))
            assertTrue(File(live, "dist/app.mjs").length() > 20_000_000)
            assertEquals(File(live, "dist/main.mjs").canonicalPath, File(usr, "bin/kimi").canonicalPath)
            assertTrue(File(usr, "bin/kimi").canExecute())
            before.forEach { (f, sum) -> assertEquals(sum, f.inputStream().use(AssetHashVerifier::sha256Hex)) }
        }
        assertFalse(previous.exists() || staging.exists())
    }

    // Robolectric 的 Os.symlink 默认为空实现。实包中的 libtermux-exec.so 和 bin/kimi
    // 必须像设备上一样真正落盘，不能仅靠文件名判断解压成功。
    @Implements(Os::class)
    class HostSymlinks {
        companion object {
            @JvmStatic @Implementation fun symlink(target: String, link: String) {
                Files.createSymbolicLink(File(link).toPath(), File(target).toPath())
            }
        }
    }

    @Config(shadows = [HostSymlinks::class])
    @Test fun actualFreshInstall() {
        assumeTrue(System.getenv("KIMBOX_CI3_USR") != null)
        RuntimeInstaller.ensureInstalled(app, 2_000_000_000L, null)
        assertEquals("10", File(usr, ".rt_version").readText().trim())
        assertTrue(File(usr, "bin/kimi").canExecute())
        assertTrue(File(live, "dist/app.mjs").length() > 20_000_000)
    }
}
