package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Confirmation-gated clipboard writer.
 * Requires explicit single-use user approval, rejects empty or oversized text without
 * silent truncation, and never echoes clipboard contents in results or logs.
 */
class ClipboardWriteTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Copies user-supplied text to the Android clipboard after explicit confirmation."

    override val riskLevel: RiskLevel = RiskLevel.MEDIUM

    override val requiresConfirmation: Boolean = true

    override val sideEffectClass: ExecutionSideEffectClass =
        ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        if (input !is ToolInput.ClipboardWrite) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        if (input.text.isBlank()) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Clipboard text must not be blank.",
            )
        }

        if (input.text.length > MAX_TEXT_LENGTH) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Clipboard text exceeds the maximum allowed length of $MAX_TEXT_LENGTH characters.",
            )
        }

        return when (val outcome = gateway.writeToClipboard(input.text)) {
            is ClipboardWriteOutcome.Copied -> ToolResult.Success(
                stepId = stepId,
                toolId = id,
                output = "Copied ${outcome.characterCount} character(s) to the Android clipboard (previous clipboard contents replaced).",
                metadata = ToolResultMetadata.ClipboardWrite(characterCount = outcome.characterCount),
            )

            is ClipboardWriteOutcome.Failed -> ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = outcome.reason,
            )
        }
    }

    companion object {
        const val TOOL_ID = "clipboard_write"
        const val MAX_TEXT_LENGTH = 4_000
    }
}
