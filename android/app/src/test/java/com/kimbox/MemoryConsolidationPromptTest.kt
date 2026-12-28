package com.kimbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryConsolidationPromptTest {
    @Test fun promptPinsBatchAndExactlyFiveReadScopes() {
        val sources = (1..5).map {
            MemorySourcePaths("session_$it", "/sessions/w/session_$it/state.json",
                "/sessions/w/session_$it/agents/main/wire.jsonl", revision = 100L + it,
                previouslyOrganized = it == 2 || it == 4)
        }
        val prompt = MemoryConsolidationPrompt.build("mb_0123456789abcdef", sources)
        assertTrue(prompt.contains("kimbox_batch_id: mb_0123456789abcdef"))
        assertTrue(prompt.contains("memory-organizer"))
        assertTrue(prompt.contains("需要整理的会话"))
        assertTrue(prompt.contains("整理过但后续又唤起更新的会话"))
        val reactivated = prompt.substringAfter("## 整理过但后续又唤起更新的会话")
        assertTrue(reactivated.contains("session_2"))
        assertTrue(reactivated.contains("session_4"))
        assertFalse(reactivated.contains("session_1"))
        assertTrue(prompt.contains("~/memory/MEMORY.md"))
        assertTrue(prompt.contains("版本 updatedAt: 102"))
        assertEquals(5, Regex("session ID:").findAll(prompt).count())
        assertEquals(5, Regex("state\\.json:").findAll(prompt).count())
        assertEquals(5, Regex("wire\\.jsonl:").findAll(prompt).count())
        assertFalse(prompt.contains("session_6"))
    }

    @Test fun promptRejectsWrongBatchSize() {
        val sources = (1..4).map {
            MemorySourcePaths("session_$it", "/$it/state.json", "/$it/wire.jsonl")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            MemoryConsolidationPrompt.build("mb_0123456789abcdef", sources)
        }
    }
}
