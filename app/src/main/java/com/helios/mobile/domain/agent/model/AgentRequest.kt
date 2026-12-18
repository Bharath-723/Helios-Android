package com.helios.mobile.domain.agent.model

/**
 * Immutable representation of a user request entering the HELIOS orchestration pipeline.
 */
data class AgentRequest(
    val id: String,
    val rawText: String,
    val createdAt: Long = System.currentTimeMillis(),
    val userMessageId: String? = null,
    val explicitOfflineOnly: Boolean = false,
)
