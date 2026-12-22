package com.kimbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTranscriptTest {
    @Test fun parsesMailDaysAndMessagesWithoutLosingParagraphs() {
        val input = "群聊记录\r\n\r\n—————  2026-12-22  —————\r\n\r\n" +
            "小 林  09:02\r\n\r\n第一段\r\n\r\n第二段🐱\r\n\r\n" +
            "阿澈  09:03\n\n[图片]\n\n—————  2026-12-23  —————\n\n" +
            "阿澈  12:11\n\n[文件: 报告.pdf]\n\n"
        val lines = ChatTranscript.parse(input)
        assertEquals(6, lines.size)
        assertEquals("群聊记录", (lines[0] as ChatLine.Plain).text)
        assertEquals("2026-12-22", (lines[1] as ChatLine.Day).date)
        val first = lines[2] as ChatLine.Message
        assertEquals("小 林", first.sender)
        assertEquals("09:02", first.time)
        assertEquals("第一段\n\n第二段🐱", first.text)
        assertEquals("[图片]", (lines[3] as ChatLine.Message).text)
        assertEquals("2026-12-23", (lines[4] as ChatLine.Day).date)
        assertEquals("[文件: 报告.pdf]", (lines[5] as ChatLine.Message).text)
    }

    @Test fun repeatedMessagesAndTimeBeforeName() {
        val lines = ChatTranscript.parse("10:00  甲\n收到\n\n10:00  甲\n收到")
        assertEquals(2, lines.size)
        lines.forEach {
            val message = it as ChatLine.Message
            assertEquals("甲", message.sender)
            assertEquals("10:00", message.time)
            assertEquals("收到", message.text)
        }
    }

    @Test fun timeInFirstParagraphIsMessageContent() {
        val line = ChatTranscript.parse("小林  08:00\n\n明天 10:00").single() as ChatLine.Message
        assertEquals("小林", line.sender)
        assertEquals("明天 10:00", line.text)
        assertEquals("明天 10:00", (ChatTranscript.parse("明天 10:00").single() as ChatLine.Plain).text)
    }

    @Test fun plainTextHasNoInventedSender() {
        val raw = "通知\n会议时间 10:00\n\nhttps://example.com/\n张三：明天见"
        assertEquals(raw, (ChatTranscript.parse(raw).single() as ChatLine.Plain).text)
        assertTrue(ChatTranscript.parse("  \n ").isEmpty())
    }

    @Test fun classifiesWeChatExportsWithoutColoringOrdinaryShares() {
        val text = "—————  2026-12-22  —————\n\n甲  15:00\n\n你好"
        assertTrue(ChatTranscript.isWeChatExport("message/rfc822", null, text))
        assertTrue(ChatTranscript.isWeChatExport("message/rfc822", "小组的聊天记录", "未识别格式"))
        assertTrue(!ChatTranscript.isWeChatExport("message/rfc822", "普通邮件", "请查收附件"))
        assertTrue(!ChatTranscript.isWeChatExport("text/plain", null, text))
        assertTrue(!ChatTranscript.isWeChatExport("application/zip", "聊天记录.zip", null))
    }

    @Test fun onlyLinksExplicitFilenamesInThisArchive() {
        val names = mapOf("会议纪要.pdf" to "attachments/001-会议纪要.pdf")
        assertEquals(names.values.single(), ChatTranscript.attachment("[文件：会议纪要.pdf(12.5KB)]", names))
        assertEquals(names.values.single(), ChatTranscript.attachment("[文件: 会议纪要.pdf]", names))
        assertEquals(null, ChatTranscript.attachment("[图片]", names))
        assertEquals(null, ChatTranscript.attachment("[文件: 另一份.pdf]", names))
        assertEquals(null, ChatTranscript.attachment("讨论会议纪要.pdf", names))
    }

    @Test fun displaysImagesByOriginalFilenameRegardlessOfStagingSuffixOrOrder() {
        val first = ChatLine.Message("甲", "10:30", "[图片：设计图.png]")
        val second = ChatLine.Message("乙", "10:32", "[文件: 照片.jpg (1MB)]")
        val files = mapOf("照片.jpg" to "照片.jpg", "设计图 (1).png" to "设计图.png")
        val linked = ChatTranscript.inlineImages(listOf(first, second), files)
        assertEquals("设计图 (1).png", linked[first])
        assertEquals("照片.jpg", linked[second])
        assertTrue(ChatTranscript.inlineImages(listOf(first), files + ("另一张" to "设计图.png")).isEmpty())
    }

    @Test fun anonymousImageHintRequiresExactlyOneImageAndOnePlaceholder() {
        val a = ChatLine.Message("甲", "09:00", "[图片]")
        val b = ChatLine.Message("乙", "09:02", "[图片]")
        val named = ChatLine.Message("乙", "09:03", "[Image: 1.png]")
        val files = mapOf(1 to "1.png")
        assertEquals(1, ChatTranscript.inlineImages(listOf(a), files)[a])
        assertTrue(ChatTranscript.inlineImages(listOf(a, b), files).isEmpty())
        assertTrue(ChatTranscript.inlineImages(listOf(a), files + (2 to "2.png")).isEmpty())
        assertEquals(mapOf(named to 1), ChatTranscript.inlineImages(listOf(a, named), files))
        assertTrue(ChatTranscript.inlineImages(listOf(ChatLine.Plain("[图片]")), files).isEmpty())
        assertEquals(null, ChatTranscript.attachment(a.text, mapOf("1.png" to "path")))
    }
}
