package com.helios.mobile.domain.agent.orchestrator

import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.policy.ExecutionApprovalToken
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Executes HELIOS's end-to-end request pipeline (planning, policy validation,
 * sequential tool execution, result verification, and explicit confirmed steps) and streams progress events.
 */
interface AgentOrchestrator {
    fun execute(request: AgentRequest): Flow<AgentProgress>

    fun executeConfirmed(
        pendingConfirmation: PendingConfirmation,
        approvalToken: ExecutionApprovalToken,
    ): Flow<AgentProgress> = flow {
        emit(
            AgentProgress.Failed(
                AgentResult.Failure(
                    requestId = pendingConfirmation.requestId,
                    error = AgentError(
                        code = AgentErrorCode.CONFIRMATION_REQUIRED,
                        message = "Confirmed execution is not supported by this orchestrator.",
                        failedStepId = pendingConfirmation.stepId,
                    ),
                    routingMetadata = pendingConfirmation.routingMetadata,
                )
            )
        )
    }
}
