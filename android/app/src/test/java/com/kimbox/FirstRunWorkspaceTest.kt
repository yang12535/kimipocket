package com.kimbox

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContextImpl
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FirstRunWorkspaceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var oldStatus: String = ""

    @Before
    fun saveState() {
        oldStatus = KimiState.status
        cleanHomeAndUsr()
    }

    @After
    fun restoreState() {
        KimiState.status = oldStatus
        cleanHomeAndUsr()
        File(app.filesDir, "logs").deleteRecursively()
        File(app.cacheDir, "first-run-fixture.apk").delete()
    }

    private fun cleanHomeAndUsr() {
        File(app.filesDir, "usr").deleteRecursively()
        File(app.filesDir, "home").deleteRecursively()
    }

    private fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun stagingDir(): File =
        File(System.getProperty("kimipocket.stagingHomeDir")!!)

    private fun mountFixtureAssetsFromStaging() {
        val staging = stagingDir()
        val stagingCode = File(staging, ".kimi-code")
        val files = stagingCode.walkTopDown().filter { it.isFile }
            .toList()
            .sortedBy { it.relativeTo(staging).invariantSeparatorsPath }
        assertTrue(files.isNotEmpty())

        val khBytes = ByteArrayOutputStream().also { bos ->
            GZIPOutputStream(bos).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    for (f in files) {
                        val data = f.readBytes()
                        val e = TarArchiveEntry(f.relativeTo(staging).invariantSeparatorsPath)
                        e.size = data.size.toLong()
                        e.mode = 420
                        tar.putArchiveEntry(e)
                        tar.write(data)
                        tar.closeArchiveEntry()
                    }
                    tar.finish()
                }
            }
        }.toByteArray()
        val runtimeBytes = "first-run-workspace-runtime-fixture".toByteArray()
        val manifest = "${sha256Hex(runtimeBytes)}  runtime.pkg\n${sha256Hex(khBytes)}  kimihome.pkg\n"
        val fixtureApk = File(app.cacheDir, "first-run-fixture.apk")
        ZipOutputStream(fixtureApk.outputStream()).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry("assets/$name"))
                zip.write(data)
                zip.closeEntry()
            }
            put("runtime.pkg", runtimeBytes)
            put("kimihome.pkg", khBytes)
            put(AssetHashVerifier.MANIFEST_ASSET, manifest.toByteArray())
        }
        val cookie = app.assets.javaClass.getMethod("addAssetPath", String::class.java)
            .invoke(app.assets, fixtureApk.absolutePath) as Int
        assertTrue(cookie > 0)
    }

    @Test
    fun stagingHomeContainsNoHardcodedWorkspaceCatalog() {
        val codeDir = File(stagingDir(), ".kimi-code")
        assertFalse(File(codeDir, "workspaces.json").exists())
        assertFalse(File(codeDir, "projects.json").exists())
        val catalogSeeds = codeDir.walkTopDown().filter {
            it.isFile && (it.name == "workspaces.json" || it.name == "projects.json")
        }.toList()
        assertEquals("staging-home must not seed a hardcoded workspace catalog", emptyList<File>(), catalogSeeds)
    }

    @Test
    fun freshEnsureHomeUnpacksNoWorkspaceCatalogSeed() {
        mountFixtureAssetsFromStaging()
        RuntimeInstaller.ensureHome(app)

        val codeDir = File(app.filesDir, "home/.kimi-code")
        assertTrue(File(codeDir, "config.toml").isFile)
        assertTrue(File(app.filesDir, "home/.home_ready").isFile)
        assertFalse(File(codeDir, "workspaces.json").exists())
        assertFalse(File(codeDir, "projects.json").exists())
    }

    @Test
    fun existingInstallCatalogIsNeverOverwrittenOrMigratedAwayByEnsureHome() {
        mountFixtureAssetsFromStaging()
        val codeDir = File(app.filesDir, "home/.kimi-code").apply { mkdirs() }
        val legacyCatalog = File(codeDir, "workspaces.json")
        val legacyBytes = "{\"version\":1,\"workspaces\":{\"wd_old\":{\"root\":\"/user/custom/old\"}}}\n"
            .toByteArray()
        val currentCatalog = File(codeDir, "projects.json")
        val currentBytes = "{\"schema_version\":2,\"projects\":{\"wm_user\":{\"root\":\"/user/custom/actual\"}}}\n"
            .toByteArray()
        legacyCatalog.writeBytes(legacyBytes)
        currentCatalog.writeBytes(currentBytes)

        // 两次分别走「有 .kimi-code 无 .home_ready」与「已有 .home_ready 只补种子」分支
        RuntimeInstaller.ensureHome(app)
        RuntimeInstaller.ensureHome(app)

        assertArrayEquals(legacyBytes, legacyCatalog.readBytes())
        assertArrayEquals(currentBytes, currentCatalog.readBytes())
        assertFalse(File(codeDir, "workspaces.json.seedhash").exists())
        assertFalse(File(codeDir, "projects.json.seedhash").exists())
    }

    @Test
    fun engineLaunchCwdUsesActualDefaultWorkspaceWhenExternalStorageAvailable() {
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        val external = svc.getExternalFilesDir(null)
        assertNotNull(external)
        val expected = File(external!!, "workspace")

        assertEquals(expected, workspaceDirOf(svc))
        val cwd = launchFakeNodeAndReadCwd(svc)
        assertEquals(expected.canonicalPath, File(cwd).canonicalPath)
        assertNotEquals(LEGACY_SEED_ROOT, cwd)
    }

    @Test
    @Config(sdk = [34], shadows = [NullExternalFilesShadow::class])
    fun engineLaunchCwdFallsBackToFilesDirWorkspaceWhenExternalStorageUnavailable() {
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        assertNull(svc.getExternalFilesDir(null))
        val expected = File(svc.filesDir, "workspace")

        assertEquals(expected, workspaceDirOf(svc))
        val cwd = launchFakeNodeAndReadCwd(svc)
        assertEquals(expected.canonicalPath, File(cwd).canonicalPath)
        assertNotEquals(LEGACY_SEED_ROOT, cwd)
    }

    private fun workspaceDirOf(svc: KimiService): File {
        val m = KimiService::class.java.getDeclaredMethod("workspaceDir").apply { isAccessible = true }
        return m.invoke(svc) as File
    }

    /** 用真实 ProcessBuilder 分支跑一个临时 node 脚本，读子进程 pwd 与 HOME，不启动完整引擎。 */
    private fun launchFakeNodeAndReadCwd(svc: KimiService): String {
        val node = File(svc.filesDir, "usr/bin/node").apply {
            parentFile!!.mkdirs()
            writeText(
                """
                #!/bin/sh
                /bin/pwd > "${'$'}HOME/child-cwd.txt"
                printf '%s\n' "${'$'}HOME" > "${'$'}HOME/child-home.txt"
                exit 0
                """.trimIndent() + "\n"
            )
            assertTrue(setExecutable(true, true))
        }
        assertTrue(node.isFile && node.canExecute())

        val prepare = KimiService::class.java.getDeclaredMethod("prepareWorkspace").apply { isAccessible = true }
        prepare.invoke(svc)
        val port = ServerSocket(0).use { it.localPort }
        val start = KimiService::class.java.getDeclaredMethod("startKimiProcess", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val proc = start.invoke(svc, port) as Process
        try {
            assertTrue("fake node process timed out", proc.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue())
            val pumpField = KimiService::class.java.getDeclaredField("logPumpThread").apply { isAccessible = true }
            (pumpField.get(svc) as Thread?)?.join(5000)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }

        val home = File(svc.filesDir, "home")
        assertEquals(home.absolutePath, File(home, "child-home.txt").readText().trim())
        val cwdFile = File(home, "child-cwd.txt")
        assertTrue(cwdFile.isFile)
        return cwdFile.readText().trim()
    }

    companion object {
        private const val LEGACY_SEED_ROOT = "/storage/emulated/0/Android/data/com.kimbox/files/workspace"
    }
}

@Implements(className = "android.app.ContextImpl")
class NullExternalFilesShadow : ShadowContextImpl() {
    @Implementation
    override fun getExternalFilesDir(type: String?): File? = null
}
