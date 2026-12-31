package com.supernova.launcher.features

import org.junit.Assert.assertEquals
import org.junit.Test

// The curated Gemini tier table: Google's models API carries no
// pricing, so which models a free key may use is decided here — free
// first in the picker, paid-only warned about, the rest unknown and
// never guessed at.
class GeminiTierTest {

    @Test
    fun `known free models are free`() {
        listOf(
            "gemini-3.5-flash-lite", "gemini-3.6-flash",
            "gemini-4-hydrogen", "gemini-2.5-flash-lite"
        ).forEach { model ->
            assertEquals(model, ModelTier.FREE, AiClient.geminiTier(model))
        }
    }

    @Test
    fun `known paid-only models are paid`() {
        listOf("gemini-4-carbon", "gemini-4-neon").forEach { model ->
            assertEquals(model, ModelTier.PAID, AiClient.geminiTier(model))
        }
    }

    @Test
    fun `anything unlisted is unknown, never guessed`() {
        assertEquals(ModelTier.UNKNOWN, AiClient.geminiTier("gemini-9-ultra"))
        assertEquals(ModelTier.UNKNOWN, AiClient.geminiTier("gpt-4o-mini"))
        assertEquals("Unknown tier", AiClient.geminiTierLabel("gemini-9-ultra"))
    }

    @Test
    fun `picker order is free then unknown then paid`() {
        assertEquals(0, AiClient.geminiTierRank("gemini-3.6-flash"))
        assertEquals(1, AiClient.geminiTierRank("gemini-9-ultra"))
        assertEquals(2, AiClient.geminiTierRank("gemini-4-carbon"))
    }
}
