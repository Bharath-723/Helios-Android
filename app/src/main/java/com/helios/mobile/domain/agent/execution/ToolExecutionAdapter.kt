package com.helios.mobile.domain.agent.execution

import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.DurableCompletionReconciliation
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.policy.ConfirmationInputDigest
import com.helios.mobile.domain.agent.policy.ExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.policy.ExecutionApprovalToken
import com.helios.mobile.domain.agent.policy.ExecutionPolicy
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import com.helios.mobile.domain.agent.policy.PolicyDecision
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.tool.ToolRegistry
import com.helios.mobile.domain.agent.tool.ToolResult
import com.helios.mobile.domain.agent.verification.ResultVerifier
import com.helios.mobile.domain.agent.verification.VerificationResult
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

sealed interface ToolExecutionOutcome {
    data class Finished(val result: AgentResult) : ToolExecutionOutcome
    data class AwaitingConfirmation(val confirmation: PendingConfirmation) : ToolExecutionOutcome
}

/**
 * Executes a deterministic [TaskPlan] through M4's policy validation, sequential tool
 * invocation, result verification, and optional two-phase confirmation gates.
 */
interface ToolExecutionAdapter {
    suspend fun executePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult

    suspend fun executePlanOrRequestConfirmation(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): ToolExecutionOutcome = ToolExecutionOutcome.Finished(
        executePlan(request, plan, routingMetadata, onProgress)
    )

    suspend fun executeConfirmedStep(
        pendingConfirmation: PendingConfirmation,
        approvalToken: ExecutionApprovalToken,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult = AgentResult.Failure(
        requestId = pendingConfirmation.requestId,
        error = AgentError(
            code = AgentErrorCode.CONFIRMATION_REQUIRED,
            message = "Confirmed step execution is unsupported by this adapter.",
            failedStepId = pendingConfirmation.stepId
        ),
        routingMetadata = pendingConfirmation.routingMetadata
    )
}

class DefaultToolExecutionAdapter(
    private val toolRegistry: ToolRegistry,
    private val executionPolicy: ExecutionPolicy,
    private val resultVerifier: ResultVerifier,
    private val maxSteps: Int,
    private val toolTimeoutMs: Long = DEFAULT_TOOL_TIMEOUT_MS,
    private val approvalCoordinator: ExecutionApprovalCoordinator? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val taskExecutionRepository: TaskExecutionRepository? = null,
) : ToolExecutionAdapter {

    init {
        require(maxSteps > 0) { "maxSteps must be positive." }
        require(toolTimeoutMs > 0L) { "toolTimeoutMs must be positive." }
    }

    override suspend fun executePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult = when (
        val outcome = executePlanInternal(
            request = request,
            plan = plan,
            routingMetadata = routingMetadata,
            allowPendingConfirmation = false,
            onProgress = onProgress
        )
    ) {
        is ToolExecutionOutcome.Finished -> outcome.result
        is ToolExecutionOutcome.AwaitingConfirmation -> AgentResult.Failure(
            requestId = request.id,
            error = AgentError(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                message = "Step '${outcome.confirmation.stepId}' requires confirmation.",
                failedStepId = outcome.confirmation.stepId
            ),
            routingMetadata = routingMetadata
        )
    }

    override suspend fun executePlanOrRequestConfirmation(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): ToolExecutionOutcome = executePlanInternal(
        request = request,
        plan = plan,
        routingMetadata = routingMetadata,
        allowPendingConfirmation = approvalCoordinator != null,
        onProgress = onProgress
    )

    override suspend fun executeConfirmedStep(
        pendingConfirmation: PendingConfirmation,
        approvalToken: ExecutionApprovalToken,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult {
        onProgress(AgentProgress.ValidatingPlan)

        val plan = pendingConfirmation.plan
        if (plan.requestId != pendingConfirmation.requestId) {
            return AgentResult.Failure(
                requestId = pendingConfirmation.requestId,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Confirmed plan request ID does not match confirmation.",
                    failedStepId = pendingConfirmation.stepId
                ),
                routingMetadata = pendingConfirmation.routingMetadata
            )
        }

        val step = plan.steps.firstOrNull { it.id == pendingConfirmation.stepId }
            ?: return AgentResult.Failure(
                requestId = pendingConfirmation.requestId,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Confirmed step '${pendingConfirmation.stepId}' was not found in plan.",
                    failedStepId = pendingConfirmation.stepId
                ),
                routingMetadata = pendingConfirmation.routingMetadata
            )

        val tool = toolRegistry.findTool(step.toolId)
        val decision = executionPolicy.validateAuthorizedStep(
            requestId = pendingConfirmation.requestId,
            step = step,
            registeredTool = tool,
            approval = approvalToken,
            approvalCoordinator = approvalCoordinator
        )
        if (decision is PolicyDecision.Denied) {
            return AgentResult.Failure(
                requestId = pendingConfirmation.requestId,
                error = AgentError(
                    code = decision.code,
                    message = decision.reason,
                    failedStepId = step.id
                ),
                routingMetadata = pendingConfirmation.routingMetadata,
                failureContext = FailureContext(
                    code = decision.code,
                    originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                    failedStepId = step.id,
                    retryEligible = false,
                )
            )
        }

        val selectedTool = requireNotNull(tool)
        val writeAheadStep = StepExecutionRecord(
            stepId = step.id,
            requestId = pendingConfirmation.requestId,
            stepIndex = 0,
            toolId = selectedTool.id,
            sideEffectClass = selectedTool.sideEffectClass,
            status = StepExecutionStatus.EXECUTING,
            sanitizedSummary = null,
            errorCode = null,
            updatedAt = clockMs(),
        )
        persistWriteAheadStart(
            requestId = pendingConfirmation.requestId,
            userMessageId = null,
            route = ExecutionRoute.TOOL_EXECUTION.name,
            sideEffectClass = selectedTool.sideEffectClass,
            steps = listOf(writeAheadStep),
            routingMetadata = pendingConfirmation.routingMetadata,
            failedStepId = step.id,
        )?.let { failure ->
            return failure
        }

        onProgress(AgentProgress.ExecutingStep(stepIndex = 1, totalSteps = 1, toolId = step.toolId))
        val toolResult = try {
            invokeToolSafely(stepId = step.id, tool = selectedTool, input = step.input)
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) {
                if (selectedTool.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT) {
                    taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                        requestId = pendingConfirmation.requestId,
                        stepId = step.id,
                        errorSummary = "Cancelled while non-idempotent tool '${selectedTool.id}' was executing.",
                        updatedAt = clockMs(),
                    )
                } else {
                    runCatching {
                        taskExecutionRepository?.commitTerminalStatus(
                            requestId = pendingConfirmation.requestId,
                            targetStatus = ExecutionTaskStatus.CANCELLED,
                            errorCode = "CANCELLED",
                            errorSummary = "Cancelled during confirmed execution.",
                            updatedAt = clockMs(),
                        )
                    }
                }
            }
            throw cancellation
        }
        onProgress(AgentProgress.VerifyingResult(stepIndex = 1, totalSteps = 1, toolId = step.toolId))

        val verification = resultVerifier.verify(step, selectedTool, toolResult)
        val pendingResponseForCommit = (verification as? VerificationResult.Verified)?.let { verified ->
            val now = clockMs()
            PendingAssistantResponseRecord(
                requestId = pendingConfirmation.requestId,
                messageId = AssistantMessageIds.forRequest(pendingConfirmation.requestId),
                userMessageId = null,
                responseText = verified.completedStep.output,
                role = MessageRole.ASSISTANT,
                route = pendingConfirmation.routingMetadata?.actualRoute?.name
                    ?: ExecutionRoute.TOOL_EXECUTION.name,
                toolIds = listOf(selectedTool.id),
                createdAt = now,
                updatedAt = now,
            )
        }
        return try {
            when (verification) {
                is VerificationResult.Verified -> {
                    val canonicalOutput = verification.completedStep.output
                    val pendingResponse = pendingResponseForCommit!!
                    taskExecutionRepository?.commitCompletedWithPendingResponse(
                        requestId = pendingConfirmation.requestId,
                        pendingResponse = pendingResponse,
                        completedStepId = step.id,
                        completedStepSummary = "${selectedTool.id} completed",
                        completedStepCount = 1,
                        updatedAt = pendingResponse.updatedAt,
                    )
                    AgentResult.Success(
                        requestId = pendingConfirmation.requestId,
                        planId = plan.id,
                        output = canonicalOutput,
                        completedSteps = listOf(verification.completedStep),
                        routingMetadata = pendingConfirmation.routingMetadata
                    )
                }

                is VerificationResult.Rejected -> {
                    taskExecutionRepository?.recordStepResult(
                        requestId = pendingConfirmation.requestId,
                        stepId = step.id,
                        status = StepExecutionStatus.FAILED,
                        completedStepCount = 0,
                        sanitizedSummary = "${selectedTool.id} failed",
                        errorCode = verification.error.code.name,
                        updatedAt = clockMs(),
                    )
                    taskExecutionRepository?.commitTerminalStatus(
                        requestId = pendingConfirmation.requestId,
                        targetStatus = ExecutionTaskStatus.FAILED,
                        completedStepCount = 0,
                        errorCode = verification.error.code.name,
                        errorSummary = verification.error.message,
                        updatedAt = clockMs(),
                    )
                    AgentResult.Failure(
                        requestId = pendingConfirmation.requestId,
                        error = verification.error,
                        routingMetadata = pendingConfirmation.routingMetadata,
                        failureContext = FailureContext(
                            code = verification.error.code,
                            originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                            failedStepId = verification.error.failedStepId,
                            retryEligible = false,
                        )
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            val confirmedExactCommit = pendingResponseForCommit != null &&
                reconcileCompletionSafely(pendingConfirmation.requestId, pendingResponseForCommit) is
                    DurableCompletionReconciliation.ExactMatch
            if (!confirmedExactCommit &&
                selectedTool.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT
            ) {
                withContext(NonCancellable) {
                    taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                        requestId = pendingConfirmation.requestId,
                        stepId = step.id,
                        errorSummary = "Cancelled before terminal commit for '${selectedTool.id}'.",
                        updatedAt = clockMs(),
                    )
                }
            }
            throw cancellation
        } catch (conflict: MessageContentConflictException) {
            durableConflictFailure(
                requestId = pendingConfirmation.requestId,
                stepId = step.id,
                reason = conflict.message ?: "Conflicting durable response exists for completed task.",
                completedSteps = emptyList(),
                routingMetadata = pendingConfirmation.routingMetadata,
            )
        } catch (_: Exception) {
            if (verification is VerificationResult.Verified && pendingResponseForCommit != null) {
                reconcileToolCompletionFailure(
                    requestId = pendingConfirmation.requestId,
                    planId = plan.id,
                    stepId = step.id,
                    toolId = selectedTool.id,
                    canonicalOutput = verification.completedStep.output,
                    completedSteps = listOf(verification.completedStep),
                    pendingResponse = pendingResponseForCommit,
                    isNonIdempotent = selectedTool.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                    routingMetadata = pendingConfirmation.routingMetadata,
                )
            } else if (selectedTool.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT) {
                uncertainOutcomeFailure(
                    requestId = pendingConfirmation.requestId,
                    stepId = step.id,
                    toolId = selectedTool.id,
                    completedSteps = emptyList(),
                    routingMetadata = pendingConfirmation.routingMetadata,
                )
            } else {
                durableCompletionFailure(
                    requestId = pendingConfirmation.requestId,
                    stepId = step.id,
                    toolId = selectedTool.id,
                    completedSteps = emptyList(),
                    routingMetadata = pendingConfirmation.routingMetadata,
                )
            }
        }
    }

    private suspend fun executePlanInternal(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        allowPendingConfirmation: Boolean,
        onProgress: suspend (AgentProgress) -> Unit
    ): ToolExecutionOutcome {
        onProgress(AgentProgress.ValidatingPlan)

        validatePlan(
            request = request,
            plan = plan,
            routingMetadata = routingMetadata,
            allowPendingConfirmation = allowPendingConfirmation
        )?.let { failure ->
            runCatching {
                taskExecutionRepository?.commitTerminalStatus(
                    requestId = request.id,
                    targetStatus = ExecutionTaskStatus.FAILED,
                    completedStepCount = 0,
                    errorCode = failure.error.code.name,
                    errorSummary = failure.error.message,
                    updatedAt = clockMs(),
                )
            }
            return ToolExecutionOutcome.Finished(failure)
        }

        val completedSteps = mutableListOf<CompletedStep>()
        val totalSteps = plan.steps.size
        var writeAheadBegun = false
        var hasRanNonIdempotentSideEffect = false

        for ((index, step) in plan.steps.withIndex()) {
            val stepNumber = index + 1
            val tool = toolRegistry.findTool(step.toolId)
            when (val decision = executionPolicy.validateStep(step, tool)) {
                is PolicyDecision.Allowed -> Unit
                is PolicyDecision.Denied -> {
                    val coordinator = approvalCoordinator
                    if (allowPendingConfirmation &&
                        coordinator != null &&
                        tool != null &&
                        tool.riskLevel != RiskLevel.HIGH &&
                        decision.code == AgentErrorCode.CONFIRMATION_REQUIRED &&
                        completedSteps.isEmpty() &&
                        totalSteps == 1
                    ) {
                        val pending = buildPendingConfirmation(
                            request = request,
                            plan = plan,
                            step = step,
                            routingMetadata = routingMetadata
                        )
                        try {
                            taskExecutionRepository?.recordAwaitingConfirmation(
                                requestId = request.id,
                                userMessageId = request.userMessageId,
                                route = routingMetadata?.actualRoute?.name ?: ExecutionRoute.TOOL_EXECUTION.name,
                                sideEffectClass = tool.sideEffectClass,
                                step = StepExecutionRecord(
                                    stepId = step.id,
                                    requestId = request.id,
                                    stepIndex = index,
                                    toolId = tool.id,
                                    sideEffectClass = tool.sideEffectClass,
                                    status = StepExecutionStatus.AWAITING_CONFIRMATION,
                                    sanitizedSummary = "${tool.id} awaiting confirmation",
                                    errorCode = null,
                                    updatedAt = clockMs(),
                                ),
                                updatedAt = clockMs(),
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            runCatching {
                                taskExecutionRepository?.commitTerminalStatus(
                                    requestId = request.id,
                                    targetStatus = ExecutionTaskStatus.FAILED,
                                    completedStepCount = 0,
                                    errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                                    errorSummary = "Durable confirmation state could not be recorded.",
                                    updatedAt = clockMs(),
                                )
                            }
                            return ToolExecutionOutcome.Finished(
                                AgentResult.Failure(
                                    requestId = request.id,
                                    error = AgentError(
                                        code = AgentErrorCode.DURABLE_STATE_FAILURE,
                                        message = "Durable execution state could not be recorded for confirmation.",
                                        failedStepId = step.id,
                                    ),
                                    routingMetadata = routingMetadata,
                                    failureContext = FailureContext(
                                        code = AgentErrorCode.DURABLE_STATE_FAILURE,
                                        originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                                        failedStepId = step.id,
                                        retryEligible = false,
                                    ),
                                )
                            )
                        }
                        coordinator.registerPending(pending)
                        onProgress(AgentProgress.ConfirmationRequired(pending))
                        return ToolExecutionOutcome.AwaitingConfirmation(pending)
                    }

                    if (!hasRanNonIdempotentSideEffect) {
                        runCatching {
                            taskExecutionRepository?.recordStepResult(
                                requestId = request.id,
                                stepId = step.id,
                                status = StepExecutionStatus.FAILED,
                                completedStepCount = completedSteps.size,
                                sanitizedSummary = "${step.toolId} policy denied",
                                errorCode = decision.code.name,
                                updatedAt = clockMs(),
                            )
                            taskExecutionRepository?.commitTerminalStatus(
                                requestId = request.id,
                                targetStatus = if (completedSteps.isEmpty()) {
                                    ExecutionTaskStatus.FAILED
                                } else {
                                    ExecutionTaskStatus.PARTIAL_FAILURE
                                },
                                completedStepCount = completedSteps.size,
                                errorCode = decision.code.name,
                                errorSummary = decision.reason,
                                updatedAt = clockMs(),
                            )
                        }
                    } else {
                        try {
                            taskExecutionRepository?.recordStepResult(
                                requestId = request.id,
                                stepId = step.id,
                                status = StepExecutionStatus.FAILED,
                                completedStepCount = completedSteps.size,
                                sanitizedSummary = "${step.toolId} policy denied",
                                errorCode = decision.code.name,
                                updatedAt = clockMs(),
                            )
                            taskExecutionRepository?.commitTerminalStatus(
                                requestId = request.id,
                                targetStatus = ExecutionTaskStatus.PARTIAL_FAILURE,
                                completedStepCount = completedSteps.size,
                                errorCode = decision.code.name,
                                errorSummary = decision.reason,
                                updatedAt = clockMs(),
                            )
                        } catch (_: Exception) {
                            return ToolExecutionOutcome.Finished(
                                uncertainOutcomeFailure(
                                    requestId = request.id,
                                    stepId = step.id,
                                    toolId = step.toolId,
                                    completedSteps = completedSteps.toList(),
                                    routingMetadata = routingMetadata,
                                )
                            )
                        }
                    }

                    return ToolExecutionOutcome.Finished(
                        AgentResult.Failure(
                            requestId = request.id,
                            error = AgentError(
                                code = decision.code,
                                message = decision.reason,
                                failedStepId = step.id
                            ),
                            completedSteps = completedSteps.toList(),
                            routingMetadata = routingMetadata,
                            failureContext = FailureContext(
                                code = decision.code,
                                originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                                failedStepId = step.id,
                                completedStepsCount = completedSteps.size,
                                retryEligible = false,
                            )
                        )
                    )
                }
            }

            if (!writeAheadBegun) {
                val taskSideEffectClass = if (plan.steps.any { s ->
                        toolRegistry.findTool(s.toolId)?.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT
                    }
                ) {
                    ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT
                } else {
                    ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT
                }
                val initialSteps = plan.steps.mapIndexed { sIdx, plannedStep ->
                    val resolvedSideEffect = toolRegistry.findTool(plannedStep.toolId)?.sideEffectClass
                        ?: ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT
                    StepExecutionRecord(
                        stepId = plannedStep.id,
                        requestId = request.id,
                        stepIndex = sIdx,
                        toolId = plannedStep.toolId,
                        sideEffectClass = resolvedSideEffect,
                        status = if (sIdx == index) {
                            StepExecutionStatus.EXECUTING
                        } else {
                            StepExecutionStatus.PENDING
                        },
                        sanitizedSummary = null,
                        errorCode = null,
                        updatedAt = clockMs(),
                    )
                }
                persistWriteAheadStart(
                    requestId = request.id,
                    userMessageId = request.userMessageId,
                    route = routingMetadata?.actualRoute?.name ?: ExecutionRoute.TOOL_EXECUTION.name,
                    sideEffectClass = taskSideEffectClass,
                    steps = initialSteps,
                    routingMetadata = routingMetadata,
                    failedStepId = step.id,
                )?.let { failure ->
                    return ToolExecutionOutcome.Finished(failure)
                }
                writeAheadBegun = true
            } else {
                try {
                    taskExecutionRepository?.markStepExecuting(
                        requestId = request.id,
                        stepId = step.id,
                        updatedAt = clockMs(),
                    )
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable) {
                        if (hasRanNonIdempotentSideEffect) {
                            taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                                requestId = request.id,
                                stepId = step.id,
                                errorSummary = "Cancelled during multi-step side-effect execution.",
                                updatedAt = clockMs(),
                            )
                        } else {
                            runCatching {
                                taskExecutionRepository?.commitTerminalStatus(
                                    requestId = request.id,
                                    targetStatus = ExecutionTaskStatus.CANCELLED,
                                    completedStepCount = completedSteps.size,
                                    errorCode = "CANCELLED",
                                    errorSummary = "Cancelled before step execution.",
                                    updatedAt = clockMs(),
                                )
                            }
                        }
                    }
                    throw cancellation
                } catch (_: Exception) {
                    if (hasRanNonIdempotentSideEffect) {
                        return ToolExecutionOutcome.Finished(
                            uncertainOutcomeFailure(
                                requestId = request.id,
                                stepId = step.id,
                                toolId = step.toolId,
                                completedSteps = completedSteps.toList(),
                                routingMetadata = routingMetadata,
                            )
                        )
                    }
                    runCatching {
                        taskExecutionRepository?.recordStepResult(
                            requestId = request.id,
                            stepId = step.id,
                            status = StepExecutionStatus.FAILED,
                            completedStepCount = completedSteps.size,
                            sanitizedSummary = "${step.toolId} pre-step persist failed",
                            errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                            updatedAt = clockMs(),
                        )
                        taskExecutionRepository?.commitTerminalStatus(
                            requestId = request.id,
                            targetStatus = if (completedSteps.isEmpty()) {
                                ExecutionTaskStatus.FAILED
                            } else {
                                ExecutionTaskStatus.PARTIAL_FAILURE
                            },
                            completedStepCount = completedSteps.size,
                            errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                            errorSummary = "Durable execution state could not be updated before step ${step.id}.",
                            updatedAt = clockMs(),
                        )
                    }
                    return ToolExecutionOutcome.Finished(
                        AgentResult.Failure(
                            requestId = request.id,
                            error = AgentError(
                                code = AgentErrorCode.DURABLE_STATE_FAILURE,
                                message = "Durable execution state could not be recorded before running ${step.toolId}.",
                                failedStepId = step.id,
                            ),
                            completedSteps = completedSteps.toList(),
                            routingMetadata = routingMetadata,
                            failureContext = FailureContext(
                                code = AgentErrorCode.DURABLE_STATE_FAILURE,
                                originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                                failedStepId = step.id,
                                completedStepsCount = completedSteps.size,
                                retryEligible = false,
                            ),
                        )
                    )
                }
            }

            onProgress(
                AgentProgress.ExecutingStep(
                    stepIndex = stepNumber,
                    totalSteps = totalSteps,
                    toolId = step.toolId
                )
            )

            val selectedTool = requireNotNull(tool)
            if (selectedTool.sideEffectClass == ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT) {
                hasRanNonIdempotentSideEffect = true
            }
            val toolResult = try {
                invokeToolSafely(stepId = step.id, tool = selectedTool, input = step.input)
            } catch (cancellation: CancellationException) {
                withContext(NonCancellable) {
                    if (hasRanNonIdempotentSideEffect) {
                        taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                            requestId = request.id,
                            stepId = step.id,
                            errorSummary = "Cancelled while non-idempotent tool '${selectedTool.id}' was running.",
                            updatedAt = clockMs(),
                        )
                    } else {
                        runCatching {
                            taskExecutionRepository?.commitTerminalStatus(
                                requestId = request.id,
                                targetStatus = ExecutionTaskStatus.CANCELLED,
                                completedStepCount = completedSteps.size,
                                errorCode = "CANCELLED",
                                errorSummary = "Cancelled during tool execution.",
                                updatedAt = clockMs(),
                            )
                        }
                    }
                }
                throw cancellation
            }

            onProgress(
                AgentProgress.VerifyingResult(
                    stepIndex = stepNumber,
                    totalSteps = totalSteps,
                    toolId = step.toolId
                )
            )

            when (val verification = resultVerifier.verify(step, selectedTool, toolResult)) {
                is VerificationResult.Verified -> {
                    completedSteps.add(verification.completedStep)
                    try {
                        taskExecutionRepository?.recordStepResult(
                            requestId = request.id,
                            stepId = step.id,
                            status = StepExecutionStatus.COMPLETED,
                            completedStepCount = completedSteps.size,
                            sanitizedSummary = "${selectedTool.id} completed",
                            errorCode = null,
                            updatedAt = clockMs(),
                        )
                    } catch (cancellation: CancellationException) {
                        if (hasRanNonIdempotentSideEffect) {
                            withContext(NonCancellable) {
                                taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                                    requestId = request.id,
                                    stepId = step.id,
                                    errorSummary = "Cancelled before saving step outcome.",
                                    updatedAt = clockMs(),
                                )
                            }
                        }
                        throw cancellation
                    } catch (_: Exception) {
                        if (hasRanNonIdempotentSideEffect) {
                            return ToolExecutionOutcome.Finished(
                                uncertainOutcomeFailure(
                                    requestId = request.id,
                                    stepId = step.id,
                                    toolId = selectedTool.id,
                                    completedSteps = completedSteps.toList(),
                                    routingMetadata = routingMetadata,
                                )
                            )
                        }
                    }
                }

                is VerificationResult.Rejected -> {
                    val terminalStatus = if (completedSteps.isEmpty()) {
                        ExecutionTaskStatus.FAILED
                    } else {
                        ExecutionTaskStatus.PARTIAL_FAILURE
                    }
                    try {
                        taskExecutionRepository?.recordStepResult(
                            requestId = request.id,
                            stepId = step.id,
                            status = StepExecutionStatus.FAILED,
                            completedStepCount = completedSteps.size,
                            sanitizedSummary = "${selectedTool.id} failed",
                            errorCode = verification.error.code.name,
                            updatedAt = clockMs(),
                        )
                        taskExecutionRepository?.commitTerminalStatus(
                            requestId = request.id,
                            targetStatus = terminalStatus,
                            completedStepCount = completedSteps.size,
                            errorCode = verification.error.code.name,
                            errorSummary = verification.error.message,
                            updatedAt = clockMs(),
                        )
                    } catch (cancellation: CancellationException) {
                        if (hasRanNonIdempotentSideEffect) {
                            withContext(NonCancellable) {
                                taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                                    requestId = request.id,
                                    stepId = step.id,
                                    errorSummary = "Cancelled before recording failure outcome.",
                                    updatedAt = clockMs(),
                                )
                            }
                        }
                        throw cancellation
                    } catch (_: Exception) {
                        if (hasRanNonIdempotentSideEffect) {
                            return ToolExecutionOutcome.Finished(
                                uncertainOutcomeFailure(
                                    requestId = request.id,
                                    stepId = step.id,
                                    toolId = selectedTool.id,
                                    completedSteps = completedSteps.toList(),
                                    routingMetadata = routingMetadata,
                                )
                            )
                        }
                    }
                    val retryable = selectedTool.riskLevel == RiskLevel.READ_ONLY &&
                        !selectedTool.requiresConfirmation &&
                        (verification.error.code == AgentErrorCode.TIMEOUT ||
                            verification.error.code == AgentErrorCode.TOOL_EXECUTION_FAILED)
                    return ToolExecutionOutcome.Finished(
                        AgentResult.Failure(
                            requestId = request.id,
                            error = verification.error,
                            completedSteps = completedSteps.toList(),
                            routingMetadata = routingMetadata,
                            failureContext = FailureContext(
                                code = verification.error.code,
                                originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                                failedStepId = verification.error.failedStepId,
                                completedStepsCount = completedSteps.size,
                                retryEligible = retryable,
                            )
                        )
                    )
                }
            }
        }

        val canonicalOutput = completedSteps.last().output
        val now = clockMs()
        val pendingResponse = PendingAssistantResponseRecord(
            requestId = request.id,
            messageId = AssistantMessageIds.forRequest(request.id),
            userMessageId = request.userMessageId,
            responseText = canonicalOutput,
            role = MessageRole.ASSISTANT,
            route = routingMetadata?.actualRoute?.name ?: ExecutionRoute.TOOL_EXECUTION.name,
            toolIds = plan.steps.map { it.toolId },
            createdAt = now,
            updatedAt = now,
        )
        try {
            taskExecutionRepository?.commitCompletedWithPendingResponse(
                requestId = request.id,
                pendingResponse = pendingResponse,
                completedStepCount = completedSteps.size,
                updatedAt = now,
            )
        } catch (cancellation: CancellationException) {
            val confirmedExactCommit = reconcileCompletionSafely(request.id, pendingResponse) is
                DurableCompletionReconciliation.ExactMatch
            if (hasRanNonIdempotentSideEffect && !confirmedExactCommit) {
                withContext(NonCancellable) {
                    taskExecutionRepository?.recordUncertainOutcomeBestEffort(
                        requestId = request.id,
                        stepId = plan.steps.lastOrNull()?.id,
                        errorSummary = "Cancelled before final completion commit.",
                        updatedAt = clockMs(),
                    )
                }
            }
            throw cancellation
        } catch (conflict: MessageContentConflictException) {
            return ToolExecutionOutcome.Finished(
                durableConflictFailure(
                    requestId = request.id,
                    stepId = plan.steps.lastOrNull()?.id,
                    reason = conflict.message ?: "Conflicting durable response exists for completed task.",
                    completedSteps = completedSteps.toList(),
                    routingMetadata = routingMetadata,
                )
            )
        } catch (_: Exception) {
            val lastStep = plan.steps.lastOrNull()
            return ToolExecutionOutcome.Finished(
                reconcileToolCompletionFailure(
                    requestId = request.id,
                    planId = plan.id,
                    stepId = lastStep?.id,
                    toolId = lastStep?.toolId ?: "tool",
                    canonicalOutput = canonicalOutput,
                    completedSteps = completedSteps.toList(),
                    pendingResponse = pendingResponse,
                    isNonIdempotent = hasRanNonIdempotentSideEffect,
                    routingMetadata = routingMetadata,
                )
            )
        }

        return ToolExecutionOutcome.Finished(
            AgentResult.Success(
                requestId = request.id,
                planId = plan.id,
                output = canonicalOutput,
                completedSteps = completedSteps.toList(),
                routingMetadata = routingMetadata
            )
        )
    }

    private suspend fun reconcileCompletionSafely(
        requestId: String,
        expectedPending: PendingAssistantResponseRecord,
    ): DurableCompletionReconciliation {
        val repository = taskExecutionRepository
            ?: return DurableCompletionReconciliation.MissingDurableResponse(
                requestId = requestId,
                messageId = expectedPending.messageId,
                taskStatus = null,
                reason = "Task execution repository is unavailable.",
            )
        return try {
            repository.reconcileCompletedOutcome(requestId, expectedPending)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            DurableCompletionReconciliation.Inconclusive(
                requestId = requestId,
                messageId = expectedPending.messageId,
                reason = exception.message ?: exception.javaClass.simpleName,
            )
        }
    }

    private suspend fun reconcileToolCompletionFailure(
        requestId: String,
        planId: String,
        stepId: String?,
        toolId: String,
        canonicalOutput: String,
        completedSteps: List<CompletedStep>,
        pendingResponse: PendingAssistantResponseRecord,
        isNonIdempotent: Boolean,
        routingMetadata: RoutingMetadata?,
    ): AgentResult {
        return when (val reconciliation = reconcileCompletionSafely(requestId, pendingResponse)) {
            is DurableCompletionReconciliation.ExactMatch -> AgentResult.Success(
                requestId = requestId,
                planId = planId,
                output = canonicalOutput,
                completedSteps = completedSteps,
                routingMetadata = routingMetadata,
            )

            is DurableCompletionReconciliation.ConflictingDurableRecord -> durableConflictFailure(
                requestId = requestId,
                stepId = stepId,
                reason = reconciliation.reason,
                completedSteps = completedSteps,
                routingMetadata = routingMetadata,
            )

            is DurableCompletionReconciliation.MissingDurableResponse -> {
                if (reconciliation.taskStatus == ExecutionTaskStatus.COMPLETED) {
                    durableConflictFailure(
                        requestId = requestId,
                        stepId = stepId,
                        reason = reconciliation.reason,
                        completedSteps = completedSteps,
                        routingMetadata = routingMetadata,
                    )
                } else if (isNonIdempotent) {
                    uncertainOutcomeFailure(
                        requestId = requestId,
                        stepId = stepId,
                        toolId = toolId,
                        completedSteps = completedSteps,
                        routingMetadata = routingMetadata,
                    )
                } else {
                    durableCompletionFailure(
                        requestId = requestId,
                        stepId = stepId,
                        toolId = toolId,
                        completedSteps = completedSteps,
                        routingMetadata = routingMetadata,
                    )
                }
            }

            is DurableCompletionReconciliation.Inconclusive -> {
                if (isNonIdempotent) {
                    uncertainOutcomeFailure(
                        requestId = requestId,
                        stepId = stepId,
                        toolId = toolId,
                        completedSteps = completedSteps,
                        routingMetadata = routingMetadata,
                    )
                } else {
                    AgentResult.Failure(
                        requestId = requestId,
                        error = AgentError(
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            message = "Action '$toolId' ran, but durable completion verification could not read database state.",
                            failedStepId = stepId,
                        ),
                        completedSteps = completedSteps,
                        routingMetadata = routingMetadata,
                        failureContext = FailureContext(
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                            failedStepId = stepId,
                            completedStepsCount = completedSteps.size,
                            retryEligible = false,
                        ),
                    )
                }
            }
        }
    }

    private fun durableConflictFailure(
        requestId: String,
        stepId: String?,
        reason: String,
        completedSteps: List<CompletedStep>,
        routingMetadata: RoutingMetadata?,
    ): AgentResult.Failure = AgentResult.Failure(
        requestId = requestId,
        error = AgentError(
            code = AgentErrorCode.DURABLE_STATE_FAILURE,
            message = reason,
            failedStepId = stepId,
        ),
        completedSteps = completedSteps,
        routingMetadata = routingMetadata,
        failureContext = FailureContext(
            code = AgentErrorCode.DURABLE_STATE_FAILURE,
            originatingRoute = ExecutionRoute.TOOL_EXECUTION,
            failedStepId = stepId,
            completedStepsCount = completedSteps.size,
            retryEligible = false,
        ),
    )

    private suspend fun durableCompletionFailure(
        requestId: String,
        stepId: String?,
        toolId: String,
        completedSteps: List<CompletedStep>,
        routingMetadata: RoutingMetadata?,
    ): AgentResult.Failure {
        runCatching {
            taskExecutionRepository?.commitTerminalStatus(
                requestId = requestId,
                targetStatus = ExecutionTaskStatus.FAILED,
                completedStepCount = completedSteps.size,
                errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                errorSummary = "Durable completion outbox commit failed for '$toolId'.",
                updatedAt = clockMs(),
            )
        }
        return AgentResult.Failure(
            requestId = requestId,
            error = AgentError(
                code = AgentErrorCode.DURABLE_STATE_FAILURE,
                message = "Action '$toolId' ran, but durable completion persistence failed.",
                failedStepId = stepId,
            ),
            completedSteps = completedSteps,
            routingMetadata = routingMetadata,
            failureContext = FailureContext(
                code = AgentErrorCode.DURABLE_STATE_FAILURE,
                originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                failedStepId = stepId,
                completedStepsCount = completedSteps.size,
                retryEligible = false,
            ),
        )
    }

    private suspend fun persistWriteAheadStart(
        requestId: String,
        userMessageId: String?,
        route: String?,
        sideEffectClass: ExecutionSideEffectClass,
        steps: List<StepExecutionRecord>,
        routingMetadata: RoutingMetadata?,
        failedStepId: String?,
    ): AgentResult.Failure? {
        val repository = taskExecutionRepository ?: return null
        return try {
            repository.beginWriteAheadExecution(
                requestId = requestId,
                userMessageId = userMessageId,
                route = route,
                sideEffectClass = sideEffectClass,
                steps = steps,
                updatedAt = clockMs(),
            )
            null
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    repository.commitTerminalStatus(
                        requestId = requestId,
                        targetStatus = ExecutionTaskStatus.CANCELLED,
                        completedStepCount = 0,
                        errorCode = "CANCELLED",
                        errorSummary = "Cancelled before execution started.",
                        updatedAt = clockMs(),
                    )
                }
            }
            throw cancellation
        } catch (_: Exception) {
            runCatching {
                repository.commitTerminalStatus(
                    requestId = requestId,
                    targetStatus = ExecutionTaskStatus.FAILED,
                    completedStepCount = 0,
                    errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                    errorSummary = "Durable execution state could not be recorded before running tool.",
                    updatedAt = clockMs(),
                )
            }
            AgentResult.Failure(
                requestId = requestId,
                error = AgentError(
                    code = AgentErrorCode.DURABLE_STATE_FAILURE,
                    message = "Durable execution state could not be recorded before running tool.",
                    failedStepId = failedStepId,
                ),
                routingMetadata = routingMetadata,
                failureContext = FailureContext(
                    code = AgentErrorCode.DURABLE_STATE_FAILURE,
                    originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                    failedStepId = failedStepId,
                    retryEligible = false,
                ),
            )
        }
    }

    private suspend fun uncertainOutcomeFailure(
        requestId: String,
        stepId: String?,
        toolId: String,
        completedSteps: List<CompletedStep>,
        routingMetadata: RoutingMetadata?,
    ): AgentResult.Failure {
        taskExecutionRepository?.recordUncertainOutcomeBestEffort(
            requestId = requestId,
            stepId = stepId,
            errorSummary = "Action '$toolId' ran, but saving terminal completion status failed. Automatic retry is disabled.",
            updatedAt = clockMs(),
        )
        return AgentResult.Failure(
            requestId = requestId,
            error = AgentError(
                code = AgentErrorCode.UNCERTAIN_OUTCOME,
                message = "Action '$toolId' ran (or may have executed), but saving final execution status failed. Automatic retry is disabled to prevent duplicate side effects.",
                failedStepId = stepId,
            ),
            completedSteps = completedSteps,
            routingMetadata = routingMetadata,
            failureContext = FailureContext(
                code = AgentErrorCode.UNCERTAIN_OUTCOME,
                originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                failedStepId = stepId,
                completedStepsCount = completedSteps.size,
                retryEligible = false,
            ),
        )
    }

    private suspend fun invokeToolSafely(
        stepId: String,
        tool: com.helios.mobile.domain.agent.tool.AgentTool,
        input: ToolInput,
    ): ToolResult = try {
        withTimeout(toolTimeoutMs) {
            tool.execute(stepId = stepId, input = input)
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        ToolResult.Failure(
            stepId = stepId,
            toolId = tool.id,
            reason = "Tool '${tool.id}' timed out after ${toolTimeoutMs}ms.",
            isTimeout = true,
        )
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (exception: Exception) {
        ToolResult.Failure(
            stepId = stepId,
            toolId = tool.id,
            reason = exception.message?.takeIf { it.isNotBlank() }
                ?: "Tool '${tool.id}' threw an unexpected exception."
        )
    }

    private fun buildPendingConfirmation(
        request: AgentRequest,
        plan: TaskPlan,
        step: com.helios.mobile.domain.agent.model.PlanStep,
        routingMetadata: RoutingMetadata?,
    ): PendingConfirmation {
        val digest = ConfirmationInputDigest.compute(step.toolId, step.input)
        return when (val input = step.input) {
            is ToolInput.LaunchApp -> PendingConfirmation(
                confirmationId = UUID.randomUUID().toString(),
                requestId = request.id,
                stepId = step.id,
                toolId = step.toolId,
                actionSummary = "Open application ${input.displayName} (${input.packageName})",
                targetDisplayName = input.displayName,
                targetPackageName = input.packageName,
                targetActivityName = input.activityName,
                plan = plan,
                routingMetadata = routingMetadata,
                createdAtMs = clockMs(),
                warningNote = null,
                approveButtonLabel = "Approve & Launch",
                inputDigest = digest,
            )

            is ToolInput.ClipboardWrite -> PendingConfirmation(
                confirmationId = UUID.randomUUID().toString(),
                requestId = request.id,
                stepId = step.id,
                toolId = step.toolId,
                actionSummary = "Copy requested text (${input.text.length} chars) to clipboard.",
                targetDisplayName = "Clipboard (${input.text.length} chars)",
                targetPackageName = "",
                targetActivityName = "",
                plan = plan,
                routingMetadata = routingMetadata,
                createdAtMs = clockMs(),
                warningNote = "This action will replace the current clipboard contents.",
                approveButtonLabel = "Approve & Copy",
                inputDigest = digest,
            )

            else -> PendingConfirmation(
                confirmationId = UUID.randomUUID().toString(),
                requestId = request.id,
                stepId = step.id,
                toolId = step.toolId,
                actionSummary = "Execute tool ${step.toolId}",
                targetDisplayName = step.toolId,
                targetPackageName = "",
                targetActivityName = "",
                plan = plan,
                routingMetadata = routingMetadata,
                createdAtMs = clockMs(),
                warningNote = null,
                approveButtonLabel = "Approve",
                inputDigest = digest,
            )
        }
    }

    private fun validatePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        allowPendingConfirmation: Boolean,
    ): AgentResult.Failure? {
        if (plan.requestId != request.id) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Task plan request ID does not match the active request."
                ),
                routingMetadata = routingMetadata
            )
        }

        if (plan.steps.isEmpty()) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.EMPTY_PLAN,
                    message = "Task plan contains no executable steps."
                ),
                routingMetadata = routingMetadata
            )
        }

        if (plan.steps.size > maxSteps) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.STEP_LIMIT_EXCEEDED,
                    message = "Task plan has ${plan.steps.size} steps, exceeding the maximum of $maxSteps."
                ),
                routingMetadata = routingMetadata
            )
        }

        val uniqueStepIds = plan.steps.map { it.id }.toSet()
        if (uniqueStepIds.size != plan.steps.size) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Task plan contains duplicate step IDs."
                ),
                routingMetadata = routingMetadata
            )
        }

        for (step in plan.steps) {
            val tool = toolRegistry.findTool(step.toolId)
            val decision = executionPolicy.validateStep(step, tool)
            if (decision is PolicyDecision.Denied) {
                val isConfirmableSingleStep = allowPendingConfirmation &&
                    tool != null &&
                    tool.riskLevel != RiskLevel.HIGH &&
                    decision.code == AgentErrorCode.CONFIRMATION_REQUIRED &&
                    plan.steps.size == 1
                if (!isConfirmableSingleStep) {
                    return AgentResult.Failure(
                        requestId = request.id,
                        error = AgentError(
                            code = decision.code,
                            message = decision.reason,
                            failedStepId = step.id
                        ),
                        routingMetadata = routingMetadata
                    )
                }
            }
        }

        return null
    }

    companion object {
        const val DEFAULT_TOOL_TIMEOUT_MS: Long = 5_000L
    }
}
