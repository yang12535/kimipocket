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
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.Executors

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
        assertEquals(1, StagingFiles.listManagedFiles(dir).size)
        assertFalse(dir.listFiles()!!.any {
            it.name.startsWith(StagingFiles.PART_PREFIX) || it.name.startsWith(StagingFiles.PENDING_PREFIX)
        })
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

    @Test
    fun enforcesFileLimitWhenSizeIsUnknownOrUnderreported() {
        for (declared in listOf(null, 0L, 1L)) {
            val dir = temp.newFolder("limit-${declared ?: "null"}")
            assertThrows(StagingTooLargeException::class.java) {
                StagingFiles.copyAtomically(
                    input = ByteArrayInputStream(ByteArray(256)),
                    dir = dir,
                    desiredName = "oversize.bin",
                    expectedSize = declared,
                    isCancelled = { false },
                    onProgress = { _, _ -> },
                    limits = StagingCopyLimits(
                        maxFileBytes = 128,
                        totalRemainingBytes = 1024,
                        minFreeReserve = 0,
                    ),
                    usableSpace = { 10_000 },
                )
            }
            assertTrue(StagingFiles.listManagedFiles(dir).isEmpty())
        }
    }

    @Test
    fun enforcesTotalLimitAndRealFreeSpaceDuringCopy() {
        val quotaDir = temp.newFolder("quota")
        assertThrows(StagingTooLargeException::class.java) {
            StagingFiles.copyAtomically(
                ByteArrayInputStream(ByteArray(200)), quotaDir, "quota.bin", null,
                { false }, { _, _ -> },
                limits = StagingCopyLimits(maxFileBytes = 1024, totalRemainingBytes = 100, minFreeReserve = 0),
                usableSpace = { 10_000 },
            )
        }

        val spaceDir = temp.newFolder("space")
        assertThrows(StagingNoSpaceException::class.java) {
            StagingFiles.copyAtomically(
                ByteArrayInputStream(ByteArray(100)), spaceDir, "space.bin", null,
                { false }, { _, _ -> },
                limits = StagingCopyLimits(maxFileBytes = 1024, totalRemainingBytes = 1024, minFreeReserve = 50),
                usableSpace = { 100 },
            )
        }
        assertTrue(StagingFiles.listManagedFiles(quotaDir).isEmpty())
        assertTrue(StagingFiles.listManagedFiles(spaceDir).isEmpty())
    }

    @Test
    fun sourceCloseFailureAfterEofDoesNotDiscardCompleteFile() {
        val dir = staging()
        val source = object : ByteArrayInputStream("complete".toByteArray()) {
            override fun close() {
                super.close()
                throw IOException("provider close failed")
            }
        }
        val file = StagingFiles.copyAtomically(
            source, dir, "complete.txt", 8L, { false }, { _, _ -> },
        )
        assertEquals("complete", file.readText())
    }

    @Test
    fun rejectsClearlyTruncatedSourceWithoutRequiringExactSize() {
        val dir = staging()
        assertThrows(IOException::class.java) {
            StagingFiles.copyAtomically(
                ByteArrayInputStream(ByteArray(100)), dir, "truncated.bin", 1_000L,
                { false }, { _, _ -> },
            )
        }
        val approximate = StagingFiles.copyAtomically(
            ByteArrayInputStream(ByteArray(600)), dir, "approximate.bin", 1_000L,
            { false }, { _, _ -> },
        )
        assertEquals(600L, approximate.length())
    }

    @Test
    fun batchFilesStayHiddenUntilPublished() {
        val dir = staging()
        val pending = StagingFiles.copyAtomically(
            ByteArrayInputStream("batch".toByteArray()), dir, "batch.txt", 5L,
            { false }, { _, _ -> }, batchId = "batch-1",
        )
        assertTrue(pending.name.startsWith(StagingFiles.PENDING_PREFIX))
        assertTrue(StagingFiles.listManagedFiles(dir).isEmpty())

        val visible = StagingFiles.publishPending(dir, pending, "batch.txt")
        assertEquals("batch.txt", visible.name)
        assertEquals("batch", visible.readText())
        assertEquals(listOf("batch.txt"), StagingFiles.listManagedFiles(dir).map { it.name })
    }

    @Test
    fun batchCleanupCanRunRepeatedlyWithoutTouchingOtherFiles() {
        val dir = staging()
        val keep = copy("keep", dir, "keep.txt")
        val pending = StagingFiles.copyAtomically(
            ByteArrayInputStream("cancel".toByteArray()), dir, "cancel.txt", 6L,
            { false }, { _, _ -> }, batchId = "batch-cancel",
        )
        StagingFiles.deleteBatch(dir, "batch-cancel")
        StagingFiles.deleteBatch(dir, "batch-cancel")
        assertFalse(pending.exists())
        assertEquals("keep", keep.readText())
    }

    @Test
    fun clearSnapshotDoesNotDeleteLaterFiles() {
        val dir = staging()
        val confirmed = copy("confirmed", dir, "confirmed.txt")
        val later = copy("later", dir, "later.txt")
        val result = StagingFiles.clearManaged(dir, listOf(confirmed))
        assertEquals(1, result.deleted)
        assertFalse(confirmed.exists())
        assertEquals("later", later.readText())
    }

    @Test
    fun concurrentImportsKeepUniqueNames() {
        val dir = staging()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val files = (1..8).map { index ->
                pool.submit(Callable<File> { copy("content-$index", dir) })
            }.map { it.get() }
            assertEquals(8, files.map { it.name }.toSet().size)
            assertEquals(8, StagingFiles.listManagedFiles(dir).size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun clearSnapshotDetectsModificationAndSamePathReplacement() {
        val dir = staging()
        val file = copy("before", dir, "snapshot.txt")
        val snapshot = StagingFiles.snapshot(listOf(file)).single()
        assertTrue(StagingFiles.matchesSnapshot(file, snapshot))

        file.writeText("after-modification")
        assertFalse(StagingFiles.matchesSnapshot(file, snapshot))

        val replacement = File(dir, "replacement.tmp").apply {
            writeText("before")
        }
        Files.setLastModifiedTime(replacement.toPath(), snapshot.modified)
        assertEquals(snapshot.size, replacement.length())
        Files.move(
            replacement.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        assertFalse(StagingFiles.matchesSnapshot(file, snapshot))
    }
}
