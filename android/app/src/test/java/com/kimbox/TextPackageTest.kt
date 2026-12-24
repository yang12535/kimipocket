package com.kimbox

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPackageTest {
    @Test fun singleTextKeepsExactBytesAndWhitespace() {
        val text = "  第一行\r\n第二行 😀\n\n"
        assertEquals(String(text.toByteArray(Charsets.UTF_8), Charsets.UTF_8), String(TextPackage.mergeUtf8(listOf(text)), Charsets.UTF_8))
        assertTrue(text.toByteArray(Charsets.UTF_8).contentEquals(TextPackage.mergeUtf8(listOf(text))))
    }

    @Test fun multipleTextsJoinWithBlankLineAndKeepInnerBytes() {
        val parts = listOf("甲：一\n二", "  乙：带前导空格\n", "丙🐱")
        val merged = TextPackage.mergeUtf8(parts)
        assertEquals("甲：一\n二\n\n  乙：带前导空格\n\n\n丙🐱", merged.toString(Charsets.UTF_8))
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyMergeRejected() {
        TextPackage.mergeUtf8(emptyList())
    }

    @Test fun snippetTitlePicksFirstNonBlankLineAndStripsControlChars() {
        assertEquals("第一条 笔记", TextPackage.snippetTitle("\n \t\r\n  第一条\t 笔记  \n第二行"))
        assertEquals("abc def", TextPackage.snippetTitle("abc\u0007\u0000 def", 32))
        assertEquals("12345", TextPackage.snippetTitle("123456789", 5))
        assertNull(TextPackage.snippetTitle("\n   \t\n"))
        assertNull(TextPackage.snippetTitle("有效标题", 0))
    }

    @Test fun strictUtf8DecodeRoundTripsBomEmojiAndCrlfBytesExactly() {
        val raw = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "  标题行\r\n正文 😀 带空格 \n".toByteArray(Charsets.UTF_8)
        val decoded = TextPackage.decodeUtf8Strict(raw)
        assertTrue(raw.contentEquals(TextPackage.mergeUtf8(listOf(decoded))))
    }

    @Test fun malformedUtf8RejectedInsteadOfSilentReplacement() {
        val badInputs = listOf(
            byteArrayOf(0xFF.toByte()),
            byteArrayOf(0xE4.toByte(), 0xB8.toByte()),
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf('a'.code.toByte(), 0x80.toByte()),
        )
        for (bytes in badInputs) {
            val err = runCatching { TextPackage.decodeUtf8Strict(bytes) }.exceptionOrNull()
            assertTrue("expected TextEncodingException, got $err", err is TextEncodingException)
        }
    }

    @Test fun onlyTxtExtensionCountsAsPackableTextFile() {
        assertTrue(TextPackage.isTextFile(File("/tmp/a.txt")))
        assertTrue(TextPackage.isTextFile(File("分享正文.TXT")))
        assertFalse(TextPackage.isTextFile(File("a.txt.jpg")))
        assertFalse(TextPackage.isTextFile(File("a.md")))
        assertFalse(TextPackage.isTextFile(File("noext")))
    }

    @Test fun textPackFilesUsesPersistedShareOrderAndFallsBackSafely() {
        val body = File("分享正文.txt")
        val a = File("摘抄A.txt")
        val b = File("摘抄B.txt")
        val legacy = StagingGroup("旧批次", listOf(body, b, a), body, true, shareOrder = null)
        assertEquals(listOf(body, b, a), legacy.textPackFiles())
        assertFalse("未记录 batchSize 的旧批次不视为可证明完整的整组批次", legacy.completeBatch)
        val ordered = StagingGroup("新批次", listOf(body, b, a), body, true, shareOrder = listOf(body, a, b))
        assertEquals(listOf(body, a, b), ordered.textPackFiles())
        val complete = StagingGroup("完整批次", listOf(body, a), body, true, batchSize = 2)
        assertTrue(complete.completeBatch)
        val shrunk = StagingGroup("删减后残缺批次", listOf(body), body, true, batchSize = 2)
        assertFalse(shrunk.completeBatch)
    }

    @Test fun selectionKeepsFirstSnapshotAndRejectsMixedGenerationReselect() {
        val dir = java.nio.file.Files.createTempDirectory("kp-selection-").toFile()
        try {
            val a = File(dir, "a.txt").apply { writeText("AAAA", Charsets.UTF_8) }
            val b = File(dir, "b.txt").apply { writeText("BB", Charsets.UTF_8) }
            val render0 = StagingFiles.snapshot(listOf(a)).associateBy { it.file.absolutePath }
            val selection = StagingSelection()
            assertTrue(selection.select(listOf(a), render0, dir))
            assertEquals(1, selection.size)
            assertTrue(a in selection)

            // 同一路径换内容后，旧勾选仍绑定首次快照；不能用新页面的快照把同名新文件认领进旧选择。
            val oldModified = a.lastModified()
            assertTrue(a.delete())
            val replacement = File(dir, "a.txt").apply {
                writeText("CCCCCCCC", Charsets.UTF_8)
                setLastModified(oldModified)
            }
            val render1 = StagingFiles.snapshot(listOf(replacement, b)).associateBy { it.file.absolutePath }
            assertFalse(selection.select(listOf(replacement, b), render1, dir))
            assertEquals(1, selection.size)
            assertEquals(4L, selection.snapshotMapFor(listOf(a)).getValue(a.absolutePath).size)
            assertEquals(1, selection.prune(dir))
            assertTrue(selection.isEmpty)
            assertFalse(a in selection)

            // 未变化的已选项跨页保持首次快照，新勾选项记录本屏快照。
            val freshA = File(dir, "a.txt").apply { writeText("AAAA", Charsets.UTF_8) }
            val freshRender = StagingFiles.snapshot(listOf(freshA, b)).associateBy { it.file.absolutePath }
            assertTrue(selection.select(listOf(freshA), freshRender, dir))
            val firstFreshSnap = selection.snapshotMapFor(listOf(freshA)).getValue(freshA.absolutePath)
            val nextRender = StagingFiles.snapshot(listOf(freshA, b)).associateBy { it.file.absolutePath }
            assertTrue(selection.select(listOf(freshA, b), nextRender, dir))
            assertEquals(listOf(freshA, b), selection.files)
            assertEquals(firstFreshSnap, selection.snapshotMapFor(listOf(freshA)).getValue(freshA.absolutePath))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun selectionRetainAndClearStayConsistent() {
        val dir = java.nio.file.Files.createTempDirectory("kp-selection-keep-").toFile()
        try {
            val a = File(dir, "a.txt").apply { writeText("a") }
            val b = File(dir, "b.txt").apply { writeText("b") }
            val snaps = StagingFiles.snapshot(listOf(a, b)).associateBy { it.file.absolutePath }
            val selection = StagingSelection()
            assertTrue(selection.select(listOf(a, b), snaps, dir))
            assertTrue(selection.containsAll(listOf(a, b)))

            selection.deselect(listOf(b))
            selection.retainOnly(listOf(a))
            assertEquals(listOf(a), selection.files)
            selection.clear()
            assertTrue(selection.isEmpty)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun packingTempNameMatchesOnlyGeneratedUuidShape() {
        assertTrue(TextPackage.isPackingTempName(".packing-123e4567-e89b-12d3-a456-426614174000.tmp"))
        assertFalse(TextPackage.isPackingTempName(".packing-deadbeef-stale.tmp"))
        assertFalse(TextPackage.isPackingTempName(".packing-123E4567-E89B-12D3-A456-426614174000.tmp"))
        assertFalse(TextPackage.isPackingTempName(".packing-123e4567-e89b-12d3-a456-426614174000.tmp.bak"))
        assertFalse(TextPackage.isPackingTempName("packing-123e4567-e89b-12d3-a456-426614174000.tmp"))
    }
}
