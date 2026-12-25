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

/**
 * 公开脱敏的最小微信导出回归夹具（纯虚构昵称/文件名/时间，不含任何现场样本字节）。
 * 覆盖真实回放中的关键不变量：连续同发送人空卡、[未导出正文] 占位与 body_missing、
 * 正文内 HH:MM 行不被误判为发言人、[图片: 文件名] 与 attachments 一致绑定、original.txt 字节保留。
 * 注意：本测试不代表私有 12 包全量回放；真实 12 包回放仅通过本地挂载入口单独执行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WeChatSyntheticRegressionTest {
    private fun unpack(file: File): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(file.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val b = ByteArrayOutputStream()
                z.copyTo(b)
                if (!e.isDirectory) out[e.name] = b.toByteArray()
                z.closeEntry()
            }
        }
        return out
    }

    @Test fun publicSyntheticBundlePreservesRowsAndBindsOnlyNamedImages() {
        val app: Context = RuntimeEnvironment.getApplication()
        val bodyText = "测试群 微信群上的聊天记录如下，请查收。\n\n" +
            "—————  2026-12-23  —————\n\n" +
            "成员甲  09:10\n\n第一段正文\n明天 10:30 在楼下集合\n\n" +
            "成员乙  09:39\n\n\n\n" +
            "成员乙  09:40\n\n\n\n" +
            "成员丙  09:41\n\n[图片: photo1.jpg(请在附件中查看)]\n\n" +
            "—————  2026-12-24  —————\n\n" +
            "成员丙  10:05\n\n[图片: photo2.jpg]\n\n"
        val suffix = System.nanoTime().toString()
        val body = File(StagingArea.dir(app), "synthetic-body-$suffix.txt").apply { parentFile?.mkdirs(); writeText(bodyText) }
        val p1 = File(StagingArea.dir(app), "synthetic-img1-$suffix.bin").apply { writeBytes(byteArrayOf(11, 22, 33)) }
        val p2 = File(StagingArea.dir(app), "synthetic-img2-$suffix.bin").apply { writeBytes(byteArrayOf(44, 55, 66, 77)) }
        val files = listOf(body, p1, p2)
        StagingGroups.record(app, "batch-synthetic-$suffix", files, body, "测试群的聊天记录", true,
            listOf("original.txt", "photo1.jpg", "photo2.jpg"), true)
        val group = StagingGroups.list(app, files).single { it.body?.absolutePath == body.absolutePath }
        val zip = ChatArchive.create(app, group) { false }
        try {
            val entries = unpack(zip)
            assertArrayEquals("原始正文逐字节保留", bodyText.toByteArray(Charsets.UTF_8), entries["original.txt"])
            val rows = entries.getValue("messages.jsonl").toString(Charsets.UTF_8).trim().lines().map { JSONObject(it) }
            val ids = rows.map { it.getInt("id") }
            assertEquals("行 id 不重复且连续", (ids.first()..ids.last()).toList(), ids)
            val msgs = rows.filter { it.getString("type") == "message" }
            assertEquals(5, msgs.size)
            assertEquals(2, rows.count { it.getString("type") == "date" })

            val m0 = msgs[0]
            assertEquals("成员甲", m0.getString("sender"))
            assertEquals("09:10", m0.getString("time"))
            assertTrue(m0.getString("text").contains("明天 10:30 在楼下集合"))
            assertFalse(m0.has("body_missing"))

            for ((i, expectedTime) in listOf(1 to "09:39", 2 to "09:40")) {
                val card = msgs[i]
                assertEquals("成员乙", card.getString("sender"))
                assertEquals(expectedTime, card.getString("time"))
                assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, card.getString("text"))
                assertTrue(card.getBoolean("body_missing"))
                assertEquals(0, card.getJSONArray("attachments").length())
                assertFalse(card.has("attachment"))
            }

            val m3 = msgs[3]
            assertEquals("成员丙", m3.getString("sender"))
            assertEquals("09:41", m3.getString("time"))
            assertFalse(m3.has("body_missing"))
            val m3Att = m3.getJSONArray("attachments")
            assertEquals(1, m3Att.length())
            val m3Path = m3Att.getString(0)
            assertArrayEquals(p1.readBytes(), entries[m3Path])
            assertEquals(m3Path, m3.getString("attachment"))

            val m4 = msgs[4]
            assertEquals("成员丙", m4.getString("sender"))
            assertEquals("10:05", m4.getString("time"))
            assertFalse(m4.has("body_missing"))
            val m4Path = m4.getJSONArray("attachments").getString(0)
            assertTrue(m4Path != m3Path)
            assertArrayEquals(p2.readBytes(), entries[m4Path])

            val attachmentEntries = entries.keys.filter { it.startsWith("attachments/") }
            assertEquals(2, attachmentEntries.size)
            assertEquals(setOf(m3Path, m4Path), attachmentEntries.toSet())
        } finally {
            zip.delete(); body.delete(); p1.delete(); p2.delete()
            StagingGroups.forget(app, listOf(body, p1, p2))
        }
    }

    @Test fun bareImageMarkerNeverInventsSenderOrAttachmentByOrder() {
        val lines = ChatTranscript.parse("成员甲  08:00\n\n[图片]\n\n成员乙  08:01\n\n正文")
        val messages = lines.filterIsInstance<ChatLine.Message>()
        assertEquals(2, messages.size)
        assertEquals("[图片]", messages[0].text)
        assertFalse(messages[0].bodyMissing)
        assertEquals("成员乙", messages[1].sender)
        val f1 = File("unused-a.jpg")
        val f2 = File("unused-b.jpg")
        val group = StagingGroup("聊天记录", listOf(f1, f2), null, true, true,
            sourceNames = mapOf(f1 to "a.jpg", f2 to "b.jpg"), attachmentOrder = listOf(f1, f2))
        val index = ChatAttachmentIndex(lines, group)
        assertTrue(index.confirmed.isEmpty())
        assertTrue("存在无文件名裸标记时不按顺序猜候选附件", index.candidates.isEmpty())
    }
}
