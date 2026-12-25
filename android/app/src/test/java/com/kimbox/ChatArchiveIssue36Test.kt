package com.kimbox

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatArchiveIssue36Test {
    private fun unpack(file: File): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(file.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val b = ByteArrayOutputStream()
                z.copyTo(b)
                out[e.name] = b.toByteArray()
                z.closeEntry()
            }
        }
        return out
    }

    @Test fun emptyCardsKeepIndependentRowsAndCorrectAttachments() {
        val app: Context = RuntimeEnvironment.getApplication()
        val bodyText = "某群 微信群上的聊天记录如下，请查收。\n\n" +
            "—————  2026-12-24  —————\n\n\n" +
            "成员A  14:07\n\n\n\n" +
            "成员B  14:08\n\n[图片: photo.jpg(请在附件中查看)]\n\n" +
            "成员C  09:39\n\n\n\n" +
            "成员C  09:39\n\n收到\n\n\n\n"
        val body = File(StagingArea.dir(app), "分享正文-test36.txt").apply { parentFile?.mkdirs(); writeText(bodyText) }
        val photo = File(StagingArea.dir(app), "img-test36.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val files = listOf(body, photo)
        StagingGroups.record(app, "batch-issue36", files, body, "某群的聊天记录", true, listOf("分享正文.txt", "photo.jpg"), true)
        val group = StagingGroups.list(app, files).single()
        val zip = ChatArchive.create(app, group) { false }
        try {
            val entries = unpack(zip)
            assertArrayEquals(bodyText.toByteArray(), entries["original.txt"])
            assertNotNull(entries["attachments/001-photo.jpg"])
            assertArrayEquals(photo.readBytes(), entries["attachments/001-photo.jpg"])
            val rows = entries.getValue("messages.jsonl").toString(Charsets.UTF_8).trim().lines().map { JSONObject(it) }
            val ids = rows.map { it.getInt("id") }
            assertEquals(ids.size, ids.toSet().size)
            val msgs = rows.filter { it.getString("type") == "message" }
            assertEquals(4, msgs.size)
            val cardA = msgs[0]
            assertEquals("成员A", cardA.getString("sender"))
            assertEquals("14:07", cardA.getString("time"))
            assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, cardA.getString("text"))
            assertTrue(cardA.getBoolean("body_missing"))
            assertEquals(0, cardA.getJSONArray("attachments").length())
            assertFalse(cardA.has("attachment"))

            val msgB = msgs[1]
            assertEquals("成员B", msgB.getString("sender"))
            assertEquals("14:08", msgB.getString("time"))
            assertFalse(msgB.has("body_missing"))
            assertEquals("attachments/001-photo.jpg", msgB.getJSONArray("attachments").getString(0))
            assertEquals("attachments/001-photo.jpg", msgB.getString("attachment"))

            val cardC = msgs[2]
            assertEquals("成员C", cardC.getString("sender"))
            assertEquals("09:39", cardC.getString("time"))
            assertTrue(cardC.getBoolean("body_missing"))
            assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, cardC.getString("text"))

            val msgC = msgs[3]
            assertEquals("成员C", msgC.getString("sender"))
            assertEquals("收到", msgC.getString("text"))
            assertFalse(msgC.has("body_missing"))
        } finally {
            zip.delete(); body.delete(); photo.delete()
            StagingGroups.forget(app, listOf(body, photo))
        }
    }

    @Test fun chatArchiveBindsCallerProvidedSnapshotsAgainstSamePathReplacement() {
        val app = RuntimeEnvironment.getApplication()
        val bodyText = "某群 微信群上的聊天记录如下，请查收。\n\n—————  2026-12-24  —————\n\n甲  10:00\n\n看图\n"
        val body = File(StagingArea.dir(app), "zip-snap-body.txt").apply { writeText(bodyText) }
        val photo = File(StagingArea.dir(app), "zip-snap-photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        StagingGroups.record(app, "zip-snap-batch", listOf(body, photo), body, "快照群", true, listOf("分享正文.txt", "p.jpg"), true)
        val group = StagingGroups.list(app, listOf(body, photo)).single()
        val snaps = StagingFiles.snapshot(group.files)

        val goodZip = ChatArchive.create(app, group, expectedSnapshots = snaps) { false }
        assertTrue(ChatArchive.isArchive(app, goodZip))
        goodZip.delete()

        val oldMtime = photo.lastModified()
        assertTrue(photo.delete())
        File(StagingArea.dir(app), photo.name).apply {
            writeBytes(byteArrayOf(9, 8, 7, 6, 5))
            setLastModified(oldMtime)
        }
        val beforeNames = ChatArchive.dir(app).listFiles().orEmpty().map { it.name }.toSet()
        val err = assertThrows(java.io.IOException::class.java) {
            ChatArchive.create(app, group, expectedSnapshots = snaps) { false }
        }
        assertTrue(err.message in setOf("文件已变化", "记录已变化", "读取不完整"))
        assertEquals("失败 ZIP 打包不得残留临时文件", beforeNames, ChatArchive.dir(app).listFiles().orEmpty().map { it.name }.toSet())
        StagingArea.delete(app, body)
    }

}
