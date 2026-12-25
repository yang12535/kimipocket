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

    @Test fun emptyMergedForwardCardDoesNotSwallowNextSenderOrImage() {
        val raw = "某群 微信群上的聊天记录如下，请查收。\n\n" +
            "—————  2026-12-24  —————\n\n\n" +
            "成员A  14:07\n\n\n\n" +
            "成员B  14:08\n\n[图片: photo.jpg(请在附件中查看)]\n\n" +
            "成员A  14:09\n\n正常正文\n\n\n\n"
        val lines = ChatTranscript.parse(raw)
        assertEquals("某群 微信群上的聊天记录如下，请查收。", (lines[0] as ChatLine.Plain).text)
        assertEquals("2026-12-24", (lines[1] as ChatLine.Day).date)
        val card = lines[2] as ChatLine.Message
        assertEquals("成员A", card.sender)
        assertEquals("14:07", card.time)
        assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, card.text)
        assertTrue(card.bodyMissing)
        val next = lines[3] as ChatLine.Message
        assertEquals("成员B", next.sender)
        assertEquals("14:08", next.time)
        assertEquals("[图片: photo.jpg(请在附件中查看)]", next.text)
        assertTrue(!next.bodyMissing)
        assertEquals("正常正文", (lines[4] as ChatLine.Message).text)

        val group = StagingGroup("某群", listOf(java.io.File("photo.jpg")), null, true, true,
            sourceNames = mapOf(java.io.File("photo.jpg") to "photo.jpg"))
        val index = ChatAttachmentIndex(lines.filterIsInstance<ChatLine.Message>(), group)
        assertTrue(index.confirmed[card].isNullOrEmpty())
        assertEquals(listOf(java.io.File("photo.jpg")), index.confirmed[next])
    }

    @Test fun emptyCardThenSameSenderNonEmptyMessageStaySeparate() {
        val raw = "—————  2026-12-24  —————\n\n\n" +
            "成员C  09:39\n\n\n\n" +
            "成员C  09:39\n\n收到\n\n\n\n"
        val messages = ChatTranscript.parse(raw).filterIsInstance<ChatLine.Message>()
        assertEquals(2, messages.size)
        assertTrue(messages[0].bodyMissing)
        assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, messages[0].text)
        assertEquals("09:39", messages[0].time)
        assertEquals("收到", messages[1].text)
        assertTrue(!messages[1].bodyMissing)
    }

    @Test fun twoConsecutiveEmptyCardsFromSameSenderSameMinuteKeepSeparateRows() {
        val raw = "—————  2026-12-24  —————\n\n\n" +
            "成员A  09:39\n\n\n\n" +
            "成员A  09:39\n\n\n\n" +
            "成员B  09:40\n\n正文\n\n\n\n"
        val messages = ChatTranscript.parse(raw).filterIsInstance<ChatLine.Message>()
        assertEquals(3, messages.size)
        assertEquals("成员A", messages[0].sender)
        assertEquals("09:39", messages[0].time)
        assertTrue(messages[0].bodyMissing)
        assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, messages[0].text)
        assertEquals("成员A", messages[1].sender)
        assertEquals("09:39", messages[1].time)
        assertTrue(messages[1].bodyMissing)
        assertEquals("成员B", messages[2].sender)
        assertEquals("09:40", messages[2].time)
        assertEquals("正文", messages[2].text)
        assertTrue(!messages[2].bodyMissing)
    }

    @Test fun singleBlankLineBeforeTimeLikeBodyStillTreatedAsBodyLikeHead() {
        // 头后只有 1 个空行时仍按「头是上一段/正文还没开始」处理，避免把普通首段误判成新发言人；
        // EOF 尾部没有后续消息体证据时保持旧行为；有后续消息体的单空行空卡见下方测试。
        val oneBlank = ChatTranscript.parse("成员A  08:00\n\n成员B  08:01\n")
        assertEquals(1, oneBlank.filterIsInstance<ChatLine.Message>().size)
        assertEquals("成员B  08:01", (oneBlank.single() as ChatLine.Message).text)

        for (blanks in 2..3) {
            val sep = "\n".repeat(blanks + 1)
            val split = ChatTranscript.parse("成员A  08:00" + sep + "成员B  08:01\n\n收到")
            val msgs = split.filterIsInstance<ChatLine.Message>()
            assertEquals("blanks=$blanks", 2, msgs.size)
            assertTrue("blanks=$blanks", msgs[0].bodyMissing)
            assertEquals("08:01", msgs[1].time)
            assertEquals("收到", msgs[1].text)
        }
    }

    @Test fun spaceOnlySeparatorLinesInsideBodyKeepExactBytes() {
        val raw = "成员A  15:59\n\n第一段通知：\n \n1. 第一项\n   \n2. 第二项\n \n结尾提醒\n\n成员B  16:00\n\n收到\n"
        val messages = ChatTranscript.parse(raw).filterIsInstance<ChatLine.Message>()
        assertEquals(2, messages.size)
        assertEquals("第一段通知：\n \n1. 第一项\n   \n2. 第二项\n \n结尾提醒", messages[0].text)
        assertTrue(!messages[0].bodyMissing)
        assertEquals("收到", messages[1].text)
    }

    @Test fun emptyCardBeforeNextTimeFirstHeaderIsSeparateWhileBeforeDayStaysPlain() {
        val raw = "成员A  23:59\n\n\n\n—————  2026-12-25  —————\n\n\n" +
            "00:01  成员B\n\n\n\n00:02  成员C\n\n新年快乐\n"
        val lines = ChatTranscript.parse(raw)
        assertEquals(4, lines.size)
        assertEquals("成员A  23:59", (lines[0] as ChatLine.Plain).text)
        assertEquals("2026-12-25", (lines[1] as ChatLine.Day).date)
        val first = lines[2] as ChatLine.Message
        assertEquals("成员B", first.sender)
        assertEquals("00:01", first.time)
        assertTrue(first.bodyMissing)
        val second = lines[3] as ChatLine.Message
        assertEquals("成员C", second.sender)
        assertEquals("00:02", second.time)
        assertEquals("新年快乐", second.text)
        assertTrue(!second.bodyMissing)
    }

    @Test fun trailingOrStandaloneTimeLikeLineKeepsPlainWithoutBodyMissing() {
        val bare = ChatTranscript.parse("明天 10:00").single()
        assertTrue(bare is ChatLine.Plain)
        assertEquals("明天 10:00", (bare as ChatLine.Plain).text)
        val tail = ChatTranscript.parse("成员A  08:00\n\n正文\n\n\n成员B  08:01\n")
        assertEquals(2, tail.size)
        assertEquals("正文", (tail[0] as ChatLine.Message).text)
        assertTrue(tail[1] is ChatLine.Plain)
        assertEquals("成员B  08:01", (tail[1] as ChatLine.Plain).text)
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

    @Test fun singleBlankLineEmptyCardWithFollowingMessageBodyDoesNotSwallowNextSenderOrAttachment() {
        val photo = java.io.File("z.jpg")
        val raw = "成员A  10:00\n\n成员B  10:01\n\n[图片: z.jpg(请在附件中查看)]\n"
        val lines = ChatTranscript.parse(raw)
        val messages = lines.filterIsInstance<ChatLine.Message>()
        assertEquals(2, messages.size)
        assertEquals("成员A", messages[0].sender)
        assertTrue(messages[0].bodyMissing)
        assertEquals(ChatTranscript.EMPTY_BODY_PLACEHOLDER, messages[0].text)
        assertEquals("成员B", messages[1].sender)
        assertEquals("10:01", messages[1].time)
        assertEquals("[图片: z.jpg(请在附件中查看)]", messages[1].text)
        assertTrue(!messages[1].bodyMissing)

        val group = StagingGroup("群", listOf(photo), null, true, true,
            sourceNames = mapOf(photo to "z.jpg"), attachmentOrder = listOf(photo))
        val index = ChatAttachmentIndex(lines, group)
        assertTrue(index.confirmed[messages[0]].isNullOrEmpty())
        assertEquals(listOf(photo), index.confirmed[messages[1]])

        val appLines = ChatTranscript.parse("甲 10:00\n\n乙 10:01\n\n[应用消息: QQ(请在附件中查看)]")
            .filterIsInstance<ChatLine.Message>()
        assertEquals(2, appLines.size)
        assertTrue(appLines[0].bodyMissing)
        assertEquals("[应用消息: QQ(请在附件中查看)]", appLines[1].text)
    }

    @Test fun consecutiveSingleBlankLineEmptyCardsKeepSeparateRowsForBothHeaderOrders() {
        for (raw in listOf(
            "甲  10:00\n\n乙  10:01\n\n丙  10:02\n\n收到",
            "10:00  甲\n\n10:01  乙\n\n10:02  丙\n\n收到",
        )) {
            val messages = ChatTranscript.parse(raw).filterIsInstance<ChatLine.Message>()
            assertEquals(3, messages.size)
            assertEquals("甲", messages[0].sender)
            assertTrue(messages[0].bodyMissing)
            assertEquals("乙", messages[1].sender)
            assertTrue(messages[1].bodyMissing)
            assertEquals("丙", messages[2].sender)
            assertEquals("收到", messages[2].text)
            assertTrue(!messages[2].bodyMissing)
        }
    }

    @Test fun multilineTimeLikeParagraphWithContinuationLineStaysInBody() {
        val raw = "甲  09:00\n\n第一段\n\n会议 10:00\n地点 A\n\n10:30 集合\n别迟到"
        val messages = ChatTranscript.parse(raw).filterIsInstance<ChatLine.Message>()
        assertEquals(1, messages.size)
        assertEquals("甲", messages[0].sender)
        assertEquals("09:00", messages[0].time)
        assertEquals("第一段\n\n会议 10:00\n地点 A\n\n10:30 集合\n别迟到", messages[0].text)
        assertTrue(!messages[0].bodyMissing)
    }

    @Test fun multilineNamedAttachmentRuleIsSharedByArchiveAndPreview() {
        val photo = java.io.File("z (1).jpg")
        val doc = java.io.File("a.pdf")
        val multi = ChatLine.Message("甲", "10:00",
            "请看这里\n[图片: z.jpg(请在附件中查看)]\n[文件: a.pdf (3 KB)]\n[图片: z.jpg(请在附件中查看)]")
        val group = StagingGroup("群", listOf(photo, doc), null, true, true,
            sourceNames = mapOf(photo to "z.jpg", doc to "a.pdf"),
            attachmentOrder = listOf(photo, doc))
        val index = ChatAttachmentIndex(listOf(multi), group)
        assertEquals(listOf(photo, doc), index.confirmed[multi])
        assertEquals(listOf("p", "d"), ChatTranscript.attachments(multi.text,
            mapOf("z.jpg" to "p", "a.pdf" to "d")))

        val inline = ChatTranscript.inlineImages(listOf(multi), mapOf(photo to "z.jpg"))
        assertEquals(photo, inline[multi])
        assertEquals(index.confirmed[multi]!!.first(), inline[multi])
    }
}
