package com.kimbox

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentIndexTest {
    private val photo = File("z (1).jpg")
    private val doc = File("a.pdf")
    private val image = message("[图片: z.jpg(请在附件中查看)]")
    private val app = message("[应用消息: QQ(请在附件中查看)]")
    private fun message(text: String) = ChatLine.Message("甲", "10:00", text)

    private fun group(order: List<File>? = null) = StagingGroup(
        "聊天记录", listOf(doc, photo), null, true, true,
        sourceNames = mapOf(photo to "z.jpg"), attachmentOrder = order,
    )

    @Test fun mailHintWorksForPreviewAndLegacyGroupsWithoutChangingText() {
        val index = ChatAttachmentIndex(listOf(image, app), group())
        assertEquals(listOf(photo), index.confirmed[image])
        assertEquals("attachments/001-z.jpg", index.paths[photo])
        assertEquals("attachments/002-a.pdf", index.paths[doc])
        assertTrue(index.candidates.isEmpty())
        assertEquals(photo, ChatTranscript.inlineImages(listOf(image), group().sourceNames)[image])
        assertEquals("[图片: z.jpg(请在附件中查看)]", image.text)
    }

    @Test fun confirmedPathsFollowMessageOrderAndDoNotDuplicateFiles() {
        val both = message("[图片：z.jpg（请在附件中查看）]\n[文件: a.pdf (3 KB)]")
        val index = ChatAttachmentIndex(listOf(both, image), group(listOf(doc, photo)))
        assertEquals(listOf(photo, doc), index.confirmed[both])
        assertEquals(listOf(photo, doc), index.paths.keys.toList())
        assertEquals(listOf(photo), index.confirmed[image])
    }

    @Test fun candidateRequiresMatchingNamedAnchorAndConsistentOrder() {
        val ordered = group(listOf(doc, photo))
        val index = ChatAttachmentIndex(listOf(app, image), ordered)
        assertEquals(doc, index.candidates[app])
        assertTrue(app !in index.confirmed)
        assertEquals("attachments/001-a.pdf", index.paths[doc])
        for (lines in listOf(listOf(image, app), listOf(app, app), listOf(app, image, app),
                listOf(app, image, message("[文件: missing.pdf]")))) {
            assertTrue(ChatAttachmentIndex(lines, ordered).candidates.isEmpty())
        }
    }

    @Test fun duplicateNamesAndUnknownFilesNeverBecomeConfirmed() {
        val duplicate = group(listOf(doc, photo)).copy(sourceNames = mapOf(photo to "z.jpg", doc to "z.jpg"))
        val index = ChatAttachmentIndex(listOf(app, image), duplicate)
        assertTrue(index.confirmed.isEmpty())
        assertTrue(index.candidates.isEmpty())
        assertEquals(2, index.paths.values.toSet().size)
        assertEquals(null, ChatTranscript.attachment("[应用消息: QQ(请在附件中查看)]", mapOf("QQ" to doc)))
    }

    @Test fun embeddedOrTrailingMarkersAndBareVideoVoicePlaceholdersDisableCandidates() {
        val ordered = group(listOf(photo, doc))
        val bypasses = listOf(
            message("看这个 [文件: a.pdf(请在附件中查看)]"),
            message("[文件: a.pdf(请在附件中查看)] 请查收"),
            message("[应用消息: QQ(请在附件中查看)] 请查收"),
            message("请查收 [应用消息: QQ(请在附件中查看)]"),
            message("[视频]"),
            message("[语音]"),
            message("[视频] 请查收"),
            message("[文件]"),
        )
        for (bypass in bypasses) {
            val lines = listOf(image, bypass, app)
            val index = ChatAttachmentIndex(lines, ordered)
            assertTrue("bypass=$bypass text=${bypass.text}", index.candidates.isEmpty())
            assertEquals(listOf(photo), index.confirmed[image])
            assertTrue("unanchored marker must not become confirmed: ${bypass.text}",
                index.confirmed[bypass].isNullOrEmpty())
        }
    }

    @Test fun appPlaceholderWithoutMailHintKeepsExistingUnmatchedAndCandidateBehavior() {
        val wps = message("[应用消息: WPS Office]")
        val index = ChatAttachmentIndex(listOf(app, wps, image), group(listOf(doc, photo)))
        assertTrue(wps !in index.confirmed)
        assertEquals(doc, index.candidates[app])
        assertEquals(listOf(photo), index.confirmed[image])
    }
}
