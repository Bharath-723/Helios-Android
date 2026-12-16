package com.helios.mobile.data.local.llm

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.flow.Flow

/**
 * Hardware backend targets evaluated for local LiteRT-LM inference on HELIOS.
 */
enum class LiteRtLmBackendChoice {
    CPU,
    GPU,
}

/**
 * Minimal Phase 1 bridge verifying that LiteRT-LM 0.16.1 Kotlin metadata and APIs compile
 * and construct configuration objects cleanly under HELIOS's Kotlin 2.2.10 + AGP 9.2.1 toolchain.
 */
object LiteRtLmCompatibility {

    fun createBackend(
        choice: LiteRtLmBackendChoice,
        cpuThreads: Int? = null,
    ): Backend = when (choice) {
        LiteRtLmBackendChoice.CPU -> Backend.CPU(threadCount = cpuThreads)
        LiteRtLmBackendChoice.GPU -> Backend.GPU()
    }

    fun createEngineConfig(
        modelPath: String,
        backendChoice: LiteRtLmBackendChoice = LiteRtLmBackendChoice.CPU,
        cpuThreads: Int? = null,
        maxNumTokens: Int? = null,
        cacheDir: String? = null,
    ): EngineConfig {
        require(modelPath.isNotBlank()) { "Model path must not be blank." }
        return EngineConfig(
            modelPath = modelPath,
            backend = createBackend(choice = backendChoice, cpuThreads = cpuThreads),
            maxNumTokens = maxNumTokens,
            cacheDir = cacheDir,
        )
    }

    fun createEngine(config: EngineConfig): Engine = Engine(config)

    fun createConversationConfig(
        systemPrompt: String? = null,
        maxOutputTokens: Int? = null,
    ): ConversationConfig {
        val systemInstruction = systemPrompt
            ?.takeIf { it.isNotBlank() }
            ?.let { Contents.of(it) }
        return ConversationConfig(
            systemInstruction = systemInstruction,
            maxOutputToken = maxOutputTokens,
        )
    }

    fun createUserMessage(text: String): Message {
        require(text.isNotBlank()) { "User message must not be blank." }
        return Message.user(text)
    }

    fun streamPrompt(conversation: Conversation, prompt: String): Flow<Message> =
        conversation.sendMessageAsync(prompt)
}
