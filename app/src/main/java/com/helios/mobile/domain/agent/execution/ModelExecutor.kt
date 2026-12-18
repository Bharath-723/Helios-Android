package com.helios.mobile.domain.agent.execution

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Structured output returned by a local or cloud model executor.
 */
sealed interface ModelExecutionResult {
    data class Success(
        val requestId: String,
        val modelId: String,
        val output: String
    ) : ModelExecutionResult

    data class Failure(
        val requestId: String,
        val modelId: String?,
        val reason: String,
        val isTimeout: Boolean = false,
    ) : ModelExecutionResult
}

/**
 * Incremental streaming events emitted during local or cloud model generation.
 */
sealed interface ModelStreamEvent {
    data class TokenChunk(
        val requestId: String,
        val modelId: String,
        val text: String,
    ) : ModelStreamEvent

    data class Completed(
        val result: ModelExecutionResult.Success,
    ) : ModelStreamEvent

    data class Failure(
        val result: ModelExecutionResult.Failure,
    ) : ModelStreamEvent
}

/**
 * Contract for executing requests on an on-device model runtime (integrated in M6).
 */
interface LocalModelExecutor {
    fun availability(): ModelAvailability
    suspend fun execute(request: AgentRequest): ModelExecutionResult

    fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
        when (val result = execute(request)) {
            is ModelExecutionResult.Success -> emit(ModelStreamEvent.Completed(result))
            is ModelExecutionResult.Failure -> emit(ModelStreamEvent.Failure(result))
        }
    }
}

/**
 * Contract for executing requests on a remote cloud model provider (integrated in M6).
 */
interface CloudModelExecutor {
    fun availability(): ModelAvailability
    suspend fun execute(request: AgentRequest): ModelExecutionResult

    fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
        when (val result = execute(request)) {
            is ModelExecutionResult.Success -> emit(ModelStreamEvent.Completed(result))
            is ModelExecutionResult.Failure -> emit(ModelStreamEvent.Failure(result))
        }
    }
}

/**
 * M5 production stub reporting local inference unavailable until M6 runtime integration.
 */
class UnavailableLocalModelExecutor : LocalModelExecutor {
    override fun availability(): ModelAvailability =
        ModelAvailability.Unavailable("Local model runtime is not integrated yet (planned for M6).")

    override suspend fun execute(request: AgentRequest): ModelExecutionResult =
        ModelExecutionResult.Failure(
            requestId = request.id,
            modelId = null,
            reason = "Local model runtime is not integrated yet."
        )
}

/**
 * M5 production stub reporting cloud inference unavailable until M6 networking integration.
 */
class UnavailableCloudModelExecutor : CloudModelExecutor {
    override fun availability(): ModelAvailability =
        ModelAvailability.Unavailable("Cloud model client is not integrated yet (planned for M6).")

    override suspend fun execute(request: AgentRequest): ModelExecutionResult =
        ModelExecutionResult.Failure(
            requestId = request.id,
            modelId = null,
            reason = "Cloud model client is not integrated yet."
        )
}
