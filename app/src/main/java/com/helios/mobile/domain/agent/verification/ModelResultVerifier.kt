package com.helios.mobile.domain.agent.verification

import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode

/**
 * Outcome of validating a local or cloud model execution response before returning or
 * deciding whether fallback should run.
 */
sealed interface ModelVerificationResult {
    data class Verified(
        val modelId: String,
        val output: String
    ) : ModelVerificationResult

    data class Rejected(
        val error: AgentError
    ) : ModelVerificationResult
}

/**
 * Validates model execution outputs against request identity, expected model ID, and non-empty text.
 */
interface ModelResultVerifier {
    fun verify(
        expectedRequestId: String,
        expectedModelId: String,
        result: ModelExecutionResult
    ): ModelVerificationResult
}

class DefaultModelResultVerifier : ModelResultVerifier {

    override fun verify(
        expectedRequestId: String,
        expectedModelId: String,
        result: ModelExecutionResult
    ): ModelVerificationResult {
        return when (result) {
            is ModelExecutionResult.Failure -> ModelVerificationResult.Rejected(
                AgentError(
                    code = if (result.isTimeout) AgentErrorCode.TIMEOUT else AgentErrorCode.TOOL_EXECUTION_FAILED,
                    message = result.reason.ifBlank {
                        "Model execution failed without an error message."
                    }
                )
            )

            is ModelExecutionResult.Success -> {
                when {
                    result.requestId != expectedRequestId -> ModelVerificationResult.Rejected(
                        AgentError(
                            code = AgentErrorCode.VERIFICATION_FAILED,
                            message = "Model response request ID '${result.requestId}' does not match '$expectedRequestId'."
                        )
                    )

                    result.modelId != expectedModelId -> ModelVerificationResult.Rejected(
                        AgentError(
                            code = AgentErrorCode.VERIFICATION_FAILED,
                            message = "Returned model ID '${result.modelId}' does not match selected model '$expectedModelId'."
                        )
                    )

                    result.output.isBlank() -> ModelVerificationResult.Rejected(
                        AgentError(
                            code = AgentErrorCode.VERIFICATION_FAILED,
                            message = "Selected model '$expectedModelId' returned an empty output."
                        )
                    )

                    else -> ModelVerificationResult.Verified(
                        modelId = result.modelId,
                        output = result.output.trim()
                    )
                }
            }
        }
    }
}
