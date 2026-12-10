package com.kimbox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

class StagingFilesTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun staging(): File = temp.newFolder("staging")

    private fun copy(text: String, dir: File, name: String = "a.txt"): File =
        StagingFiles.copyAtomically(
            input = ByteArrayInputStream(text.toByteArray()),
            dir = dir,
            desiredName = name,
            expectedSize = text.toByteArray().size.toLong(),
            isCancelled = { false },
            onProgress = { _, _ -> },
        )

    @Test
    fun sanitizesNamesWithoutLosingExtension() {
        assertEquals("config.toml", StagingFiles.sanitizeName("../../home/.kimi-code/config.toml"))
        assertEquals("a.jpg", StagingFiles.sanitizeName("/sdcard/DCIM/a.jpg"))
        assertEquals("照片 1.png", StagingFiles.sanitizeName("照片 1.png"))
        assertEquals(StagingFiles.FALLBACK_NAME, StagingFiles.sanitizeName(""))
        assertEquals(StagingFiles.FALLBACK_NAME, StagingFiles.sanitizeName(".."))
        assertEquals("_.hidden", StagingFiles.sanitizeName(".hidden"))
        assertEquals("bad_name.txt", StagingFiles.sanitizeName("bad\nname.txt"))

        val longName = StagingFiles.sanitizeName("长".repeat(200) + ".png")
        assertTrue(longName.endsWith(".png"))
        assertTrue(longName.toByteArray(Charsets.UTF_8).size <= 180)
    }

    @Test
    fun numbersDuplicateNamesBeforeExtension() {
        assertEquals("a.txt", StagingFiles.numberedName("a.txt", 0))
        assertEquals("a (1).txt", StagingFiles.numberedName("a.txt", 1))
        assertEquals("a (12).txt", StagingFiles.numberedName("a.txt", 12))
        assertEquals("README (1)", StagingFiles.numberedName("README", 1))
        assertEquals("归档.tar (2).gz", StagingFiles.numberedName("归档.tar.gz", 2))
    }

    @Test
    fun copiesContentAndKeepsOriginalName() {
        val dir = staging()
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        var lastProgress = -1L
        val file = StagingFiles.copyAtomically(
            input = ByteArrayInputStream(bytes),
            dir = dir,
            desiredName = "照片.png",
            expectedSize = bytes.size.toLong(),
            isCancelled = { false },
            onProgress = { copied, _ -> lastProgress = copied },
        )
        assertEquals("照片.png", file.name)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(bytes.size.toLong(), lastProgress)
        assertEquals(1, dir.listFiles()!!.size)
        assertFalse(dir.listFiles()!!.any { it.name.startsWith(".") })
    }

    @Test
    fun neverOverwritesDuplicateNames() {
        val dir = staging()
        val first = copy("one", dir)
        val second = copy("two", dir)
        val third = copy("three", dir)
        assertEquals("a.txt", first.name)
        assertEquals("a (1).txt", second.name)
        assertEquals("a (2).txt", third.name)
        assertEquals("one", first.readText())
        assertEquals("two", second.readText())
        assertEquals("three", third.readText())
    }

    @Test
    fun createsStagingDirectoryOnDemand() {
        val dir = File(temp.root, "not-there/staging")
        val file = copy("data", dir)
        assertTrue(dir.isDirectory)
        assertEquals("data", file.readText())
    }

    @Test
    fun cancellationLeavesNoPartialFile() {
        val dir = staging()
        var checks = 0
        assertThrows(StagingCancelledException::class.java) {
            StagingFiles.copyAtomically(
                input = ByteArrayInputStream(ByteArray(200_000)),
                dir = dir,
                desiredName = "big.bin",
                expectedSize = 200_000,
                isCancelled = { checks++; checks > 1 },
                onProgress = { _, _ -> },
            )
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun cancellationAfterLastReadLeavesNoVisibleFile() {
        val dir = staging()
        var checks = 0
        assertThrows(StagingCancelledException::class.java) {
            StagingFiles.copyAtomically(
                input = ByteArrayInputStream("last".toByteArray()),
                dir = dir,
                desiredName = "last.txt",
                expectedSize = 4,
                isCancelled = { checks++; checks > 2 },
                onProgress = { _, _ -> },
            )
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun readFailureLeavesNoPartialFile() {
        val dir = staging()
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
        }
        assertThrows(IOException::class.java) {
            StagingFiles.copyAtomically(
                input = broken,
                dir = dir,
                desiredName = "broken.bin",
                expectedSize = null,
                isCancelled = { false },
                onProgress = { _, _ -> },
            )
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun refusesToDeleteOutsideFiles() {
        val dir = staging()
        val outsideDir = temp.newFolder("outside")
        val outside = File(outsideDir, "secret.txt").apply { writeText("secret") }

        assertFalse(StagingFiles.isManaged(dir, outside))
        assertFalse(StagingFiles.deleteManaged(dir, outside))
        assertTrue(outside.exists())

        val relative = File(dir, "../outside/secret.txt")
        assertFalse(StagingFiles.deleteManaged(dir, relative))
        assertTrue(outside.exists())
    }

    @Test
    fun refusesSymlinkedStagingDirectory() {
        val real = temp.newFolder("real-staging")
        val secret = File(real, "secret.txt").apply { writeText("secret") }
        val linkDir = File(temp.root, "staging-link")
        Files.createSymbolicLink(linkDir.toPath(), real.toPath())

        assertTrue(StagingFiles.listManagedFiles(linkDir).isEmpty())
        assertFalse(StagingFiles.deleteManaged(linkDir, secret))
        assertEquals(1, StagingFiles.clearManaged(linkDir).failed)
        assertThrows(IOException::class.java) { copy("new", linkDir) }
        assertTrue(secret.exists())
        assertEquals("secret", secret.readText())
    }

    @Test
    fun ignoresAndClearsSymlinksWithoutTouchingTargets() {
        val dir = staging()
        val outsideDir = temp.newFolder("outside")
        val secret = File(outsideDir, "secret.txt").apply { writeText("secret") }
        val staged = File(dir, "keep.txt").apply { writeText("keep") }
        val link = File(dir, "link.txt")
        Files.createSymbolicLink(link.toPath(), secret.toPath())

        assertEquals(listOf("keep.txt"), StagingFiles.listManagedFiles(dir).map { it.name })
        assertFalse(StagingFiles.deleteManaged(dir, link))

        val result = StagingFiles.clearManaged(dir)
        assertEquals(2, result.deleted) // keep.txt 和符号链接本身
        assertTrue(secret.exists())
        assertFalse(staged.exists())
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun clearSkipsSubdirectoriesAndHiddenParts() {
        val dir = staging()
        val sub = File(dir, "sub").apply { mkdirs() }
        File(sub, "nested.txt").writeText("nested")
        File(dir, "shown.txt").writeText("shown")
        val part = File(dir, ".part-active.tmp").apply { writeText("part") }

        val result = StagingFiles.clearManaged(dir)
        assertEquals(1, result.deleted)
        assertEquals(1, result.skippedDirectories)
        assertTrue(File(sub, "nested.txt").exists())
        assertTrue(part.exists())
        assertFalse(File(dir, "shown.txt").exists())
    }

    @Test
    fun purgesOnlyOldPartFiles() {
        val dir = staging()
        val now = 100_000L
        val oldPart = File(dir, ".part-old.tmp").apply { writeText("old") }
        val freshPart = File(dir, ".part-new.tmp").apply { writeText("new") }
        val normal = File(dir, "keep.txt").apply { writeText("keep") }
        oldPart.setLastModified(now - 10_000)
        freshPart.setLastModified(now - 500)

        StagingFiles.purgeStaleParts(dir, now = now, maxAgeMs = 1_000)
        assertFalse(oldPart.exists())
        assertTrue(freshPart.exists())
        assertTrue(normal.exists())
    }
}
