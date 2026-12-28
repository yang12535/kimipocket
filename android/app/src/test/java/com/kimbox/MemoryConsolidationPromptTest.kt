package com.kimbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryConsolidationPromptTest {
    @Test fun promptPinsBatchAndExactlyFiveReadScopes() {
        val sources = (1..5).map {
            MemorySourcePaths("session_$it", "/sessions/w/session_$it/state.json",
                "/sessions/w/session_$it/agents/main/wire.jsonl")
        }
        val prompt = MemoryConsolidationPrompt.build("mb_0123456789abcdef", sources)
        assertTrue(prompt.contains("kimbox_batch_id: mb_0123456789abcdef"))
        assertTrue(prompt.contains("memory-organizer"))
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
