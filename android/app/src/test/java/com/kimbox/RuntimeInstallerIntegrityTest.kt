package com.kimbox

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeInstallerIntegrityTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun seedFakeOldRuntime(): File {
        val usr = File(ctx.filesDir, "usr")
        File(usr, "bin").mkdirs()
        File(usr, ".rt_version").writeText("9\n")
        File(usr, "bin/legacy-sentinel").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        return usr
    }

    private fun assertOldRuntimeIntact(usr: File) {
        assertTrue(usr.isDirectory)
        assertEquals("9\n", File(usr, ".rt_version").readText())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), File(usr, "bin/legacy-sentinel").readBytes())
    }

    @Test
    fun lowDiskSpaceFailsBeforeRetiringExistingUsr() {
        val usr = seedFakeOldRuntime()
        try {
            val e = runCatching { RuntimeInstaller.ensureInstalled(ctx, 1024L, null) }.exceptionOrNull()
            assertTrue(e is IOException)
            assertTrue(e!!.message!!.contains("存储空间不足"))
            assertOldRuntimeIntact(usr)
        } finally {
            usr.deleteRecursively()
        }
    }

    @Test
    fun wrongRuntimeHashFailsBeforeRetiringExistingUsr() {
        val usr = seedFakeOldRuntime()
        try {
            val opener: () -> java.io.InputStream = {
                ByteArrayInputStream("definitely wrong runtime bytes".toByteArray())
            }
            val e = runCatching { RuntimeInstaller.ensureInstalled(ctx, 5L * 1024 * 1024 * 1024, opener) }.exceptionOrNull()
            assertTrue(e is IOException)
            assertTrue(e!!.message!!.contains("SHA-256"))
            assertOldRuntimeIntact(usr)
        } finally {
            usr.deleteRecursively()
        }
    }

    @Test
    fun unreadableRuntimePackageFailsBeforeRetiringExistingUsr() {
        val usr = seedFakeOldRuntime()
        try {
            val opener: () -> java.io.InputStream = { throw FileNotFoundException("injected missing runtime.pkg") }
            val e = runCatching { RuntimeInstaller.ensureInstalled(ctx, 5L * 1024 * 1024 * 1024, opener) }.exceptionOrNull()
            assertTrue(e is IOException)
            assertOldRuntimeIntact(usr)
        } finally {
            usr.deleteRecursively()
        }
    }
}
