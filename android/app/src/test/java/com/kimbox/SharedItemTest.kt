package com.kimbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedItemTest {
    private fun body(plain: Any?, html: Any? = null, clip: List<String> = emptyList()) =
        shareBody(plain, html, clip) { it.removePrefix("<b>").removeSuffix("</b>") }

    @Test
    fun emailTextKeepsWhitespaceEmojiAndRepeatedLines() {
        val text = "  甲 10:00\r\n你好 🐱\n\n乙\n收到\n收到\n"
        assertEquals(text, body(StringBuilder(text), "<b>备用格式</b>", listOf(text)))
    }

    @Test
    fun multipleKeepsOrderAndDoesNotDuplicateAndroidClipMirror() {
        val texts = listOf("甲", "乙", "乙")
        assertEquals("甲\n乙\n乙", body(texts, clip = texts))
        assertEquals("甲\n乙\n乙\n丙", body(texts.toTypedArray(), clip = texts + "丙"))
    }

    @Test
    fun usesHtmlForMissingPositionsOnly() {
        assertEquals("一\n二\n三", body(listOf("一", null, "三"), arrayOf("x", "<b>二</b>", "y")))
        assertEquals("正文", body("   ", "<b>正文</b>"))
    }

    @Test
    fun clipOnlyAndNoBody() {
        assertEquals("重复\n重复", body(null, clip = listOf("重复", "重复")))
        assertNull(body(null))
        assertNull(body(listOf(null, 123, " \n\t"), arrayOf(null, false)))
    }
}
