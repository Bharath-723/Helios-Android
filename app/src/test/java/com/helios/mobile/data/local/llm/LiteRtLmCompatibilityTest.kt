package com.helios.mobile.data.local.llm

import com.google.ai.edge.litertlm.Backend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtLmCompatibilityTest {

    @Test
    fun `createEngineConfig configures CPU backend cleanly`() {
        val config = LiteRtLmCompatibility.createEngineConfig(
            modelPath = "/data/user/0/com.helios.mobile/files/models/gemma3-1b-it-int4.litertlm",
            backendChoice = LiteRtLmBackendChoice.CPU,
            cpuThreads = 4,
            maxNumTokens = 2048,
            cacheDir = "/data/user/0/com.helios.mobile/cache/litertlm",
        )

        assertEquals(
            "/data/user/0/com.helios.mobile/files/models/gemma3-1b-it-int4.litertlm",
            config.modelPath,
        )
        assertTrue(config.backend is Backend.CPU)
        assertEquals(4, (config.backend as Backend.CPU).threadCount)
        assertEquals(2048, config.maxNumTokens)
        assertEquals("/data/user/0/com.helios.mobile/cache/litertlm", config.cacheDir)
    }

    @Test
    fun `createEngineConfig supports GPU backend selection`() {
        val config = LiteRtLmCompatibility.createEngineConfig(
            modelPath = "/data/user/0/com.helios.mobile/files/models/gemma3-1b-it-int4.litertlm",
            backendChoice = LiteRtLmBackendChoice.GPU,
        )

        assertTrue(config.backend is Backend.GPU)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `createEngineConfig rejects blank model path`() {
        LiteRtLmCompatibility.createEngineConfig(modelPath = "   ")
    }

    @Test
    fun `createEngine constructs uninitialized handle without loading native library`() {
        val config = LiteRtLmCompatibility.createEngineConfig(
            modelPath = "/tmp/fake-model.litertlm",
        )
        val engine = LiteRtLmCompatibility.createEngine(config)

        assertFalse(engine.isInitialized())
        assertEquals(config, engine.engineConfig)
    }

    @Test
    fun `createConversationConfig maps optional system prompt and token budget`() {
        val withPrompt = LiteRtLmCompatibility.createConversationConfig(
            systemPrompt = "You are HELIOS.",
            maxOutputTokens = 512,
        )
        val blankPrompt = LiteRtLmCompatibility.createConversationConfig(
            systemPrompt = "   ",
            maxOutputTokens = null,
        )

        assertNotNull(withPrompt.systemInstruction)
        assertEquals(512, withPrompt.maxOutputToken)
        assertNull(blankPrompt.systemInstruction)
        assertNull(blankPrompt.maxOutputToken)
    }

    @Test
    fun `createUserMessage builds typed LiteRT-LM message`() {
        val message = LiteRtLmCompatibility.createUserMessage("Hello HELIOS")

        assertEquals("Hello HELIOS", message.contents.toString())
    }
}
