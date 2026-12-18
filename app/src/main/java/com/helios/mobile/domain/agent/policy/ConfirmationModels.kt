package com.helios.mobile.domain.agent.policy

import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.tool.AgentTool
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * UI-visible description of a planned tool action awaiting explicit user approval.
 * Intentionally excludes executable approval authority; approval must originate from
 * [ExecutionApprovalCoordinator.approveFromUser].
 */
data class PendingConfirmation(
    val confirmationId: String,
    val requestId: String,
    val stepId: String,
    val toolId: String,
    val actionSummary: String,
    val targetDisplayName: String,
    val targetPackageName: String,
    val targetActivityName: String,
    val plan: TaskPlan,
    val routingMetadata: RoutingMetadata?,
    val createdAtMs: Long,
    val warningNote: String? = null,
    val approveButtonLabel: String = "Approve",
    val inputDigest: String = ConfirmationInputDigest.compute(
        toolId = toolId,
        input = plan.steps.firstOrNull { it.id == stepId }?.input ?: ToolInput.None
    ),
)

/**
 * Single-use, request/step/tool/target-bound approval issued exclusively after explicit UI interaction.
 */
data class ExecutionApprovalToken(
    val approvalId: String,
    val confirmationId: String,
    val requestId: String,
    val stepId: String,
    val toolId: String,
    val targetPackageName: String,
    val approvedAtMs: Long,
    val inputDigest: String = "",
)

object ConfirmationInputDigest {
    fun compute(toolId: String, input: ToolInput): String {
        val canonical = when (input) {
            ToolInput.None -> "$toolId:none"
            is ToolInput.CapabilityQuery -> "$toolId:cap:${input.queryText}"
            is ToolInput.DeviceInfoQuery -> "$toolId:dev:${input.aspect.name}"
            is ToolInput.BatteryQuery -> "$toolId:bat:${input.aspect.name}"
            is ToolInput.NetworkQuery -> "$toolId:net:${input.aspect.name}"
            is ToolInput.InstalledAppsQuery -> "$toolId:apps:${input.filter.orEmpty()}"
            is ToolInput.LaunchApp -> "$toolId:launch:${input.packageName}:${input.activityName}"
            is ToolInput.ClipboardWrite -> "$toolId:clip:${input.text.length}:${input.text}"
            is ToolInput.KeyValue -> "$toolId:kv:${input.parameters.toSortedMap()}"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString(separator = "") { "%02x".format(it) }
    }
}

sealed interface ApprovalIssueResult {
    data class Approved(val token: ExecutionApprovalToken) : ApprovalIssueResult
    data class Rejected(val reason: String) : ApprovalIssueResult
}

interface ExecutionApprovalCoordinator {
    fun registerPending(pending: PendingConfirmation)

    fun approveFromUser(
        confirmationId: String,
        expectedRequestId: String,
        expectedStepId: String,
        expectedToolId: String,
    ): ApprovalIssueResult

    fun cancel(confirmationId: String)

    fun cancelAll()

    fun consumeAuthorizedApproval(
        token: ExecutionApprovalToken?,
        requestId: String,
        step: PlanStep,
        registeredTool: AgentTool,
    ): PolicyDecision
}

/**
 * In-memory, single-use, replay-safe store binding approvals strictly to exact request, step,
 * tool, target package, and expiry window. Cleared across process death.
 */
class InMemoryExecutionApprovalCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val approvalTtlMs: Long = DEFAULT_APPROVAL_TTL_MS,
) : ExecutionApprovalCoordinator {

    private enum class ApprovalState {
        PENDING,
        APPROVED,
        CONSUMED,
        CANCELLED,
    }

    private data class Entry(
        val pending: PendingConfirmation,
        var state: ApprovalState,
        var issuedToken: ExecutionApprovalToken? = null,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    override fun registerPending(pending: PendingConfirmation) {
        synchronized(lock) {
            pruneOldConsumedOrCancelledLocked()
            entries[pending.confirmationId] = Entry(
                pending = pending,
                state = ApprovalState.PENDING,
            )
        }
    }

    override fun approveFromUser(
        confirmationId: String,
        expectedRequestId: String,
        expectedStepId: String,
        expectedToolId: String,
    ): ApprovalIssueResult {
        synchronized(lock) {
            val entry = entries[confirmationId]
                ?: return ApprovalIssueResult.Rejected("Pending confirmation no longer exists.")

            val nowMs = clockMs()
            if (isExpiredLocked(entry.pending.createdAtMs, nowMs)) {
                entry.state = ApprovalState.CANCELLED
                return ApprovalIssueResult.Rejected("Confirmation request has expired.")
            }

            if (entry.state != ApprovalState.PENDING) {
                return ApprovalIssueResult.Rejected(
                    "Confirmation is no longer pending (current state: ${entry.state})."
                )
            }

            if (entry.pending.requestId != expectedRequestId ||
                entry.pending.stepId != expectedStepId ||
                entry.pending.toolId != expectedToolId
            ) {
                return ApprovalIssueResult.Rejected("Approval binding did not match pending action.")
            }

            val token = ExecutionApprovalToken(
                approvalId = UUID.randomUUID().toString(),
                confirmationId = confirmationId,
                requestId = entry.pending.requestId,
                stepId = entry.pending.stepId,
                toolId = entry.pending.toolId,
                targetPackageName = entry.pending.targetPackageName,
                approvedAtMs = nowMs,
                inputDigest = entry.pending.inputDigest,
            )
            entry.state = ApprovalState.APPROVED
            entry.issuedToken = token
            return ApprovalIssueResult.Approved(token)
        }
    }

    override fun cancel(confirmationId: String) {
        synchronized(lock) {
            val entry = entries[confirmationId] ?: return
            if (entry.state == ApprovalState.PENDING || entry.state == ApprovalState.APPROVED) {
                entry.state = ApprovalState.CANCELLED
            }
        }
    }

    override fun cancelAll() {
        synchronized(lock) {
            entries.values.forEach { entry ->
                if (entry.state == ApprovalState.PENDING || entry.state == ApprovalState.APPROVED) {
                    entry.state = ApprovalState.CANCELLED
                }
            }
        }
    }

    override fun consumeAuthorizedApproval(
        token: ExecutionApprovalToken?,
        requestId: String,
        step: PlanStep,
        registeredTool: AgentTool,
    ): PolicyDecision {
        if (token == null) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                reason = "Explicit user approval is required before executing '${registeredTool.id}'."
            )
        }

        synchronized(lock) {
            val entry = entries[token.confirmationId]
                ?: return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval references an unknown or expired confirmation."
                )

            if (entry.state == ApprovalState.CANCELLED) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Confirmation was cancelled before execution."
                )
            }

            if (entry.state == ApprovalState.CONSUMED) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval has already been consumed and cannot be replayed."
                )
            }

            if (entry.state != ApprovalState.APPROVED || entry.issuedToken != token) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval token is invalid or not in approved state."
                )
            }

            val nowMs = clockMs()
            if (isExpiredLocked(entry.pending.createdAtMs, nowMs) || isExpiredLocked(token.approvedAtMs, nowMs)) {
                entry.state = ApprovalState.CANCELLED
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval token has expired."
                )
            }

            if (token.requestId != requestId ||
                token.stepId != step.id ||
                token.toolId != registeredTool.id ||
                step.toolId != registeredTool.id
            ) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval does not match request, step, or registered tool."
                )
            }

            val input = step.input
            if (input is ToolInput.LaunchApp &&
                (input.packageName != token.targetPackageName ||
                    input.packageName != entry.pending.targetPackageName)
            ) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval target package does not match requested launch target."
                )
            }

            val actualDigest = ConfirmationInputDigest.compute(registeredTool.id, input)
            if (entry.pending.inputDigest.isNotEmpty() &&
                (token.inputDigest != entry.pending.inputDigest || token.inputDigest != actualDigest)
            ) {
                return PolicyDecision.Denied(
                    code = AgentErrorCode.CONFIRMATION_REQUIRED,
                    reason = "Approval payload did not match the approved action."
                )
            }

            entry.state = ApprovalState.CONSUMED
            return PolicyDecision.Allowed
        }
    }

    private fun isExpiredLocked(timestampMs: Long, nowMs: Long): Boolean =
        (nowMs - timestampMs) > approvalTtlMs

    private fun pruneOldConsumedOrCancelledLocked() {
        if (entries.size < MAX_TRACKED_ENTRIES) return
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && entries.size >= MAX_TRACKED_ENTRIES) {
            val state = iterator.next().value.state
            if (state == ApprovalState.CONSUMED || state == ApprovalState.CANCELLED) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_APPROVAL_TTL_MS: Long = 120_000L
        private const val MAX_TRACKED_ENTRIES = 64
    }
}
