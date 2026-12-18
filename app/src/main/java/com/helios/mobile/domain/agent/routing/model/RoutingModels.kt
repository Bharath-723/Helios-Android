package com.helios.mobile.domain.agent.routing.model

/**
 * Estimated reasoning complexity used by CAHRA when evaluating local vs cloud models.
 */
enum class TaskComplexity {
    TRIVIAL,
    SIMPLE,
    COMPLEX
}

/**
 * Privacy classification assigned to an incoming request.
 * Note: [UNCLASSIFIED] is treated conservatively and prohibited from cloud routing by default.
 */
enum class PrivacyLevel {
    PUBLIC,
    STANDARD,
    UNCLASSIFIED,
    SENSITIVE
}

/**
 * Candidate execution paths evaluated by [com.helios.mobile.domain.agent.routing.CahraRouter].
 */
enum class ExecutionRoute {
    LOCAL_MODEL,
    CLOUD_MODEL,
    TOOL_EXECUTION,
    UNSUPPORTED,
    CLARIFICATION
}

/**
 * Advertised capabilities and context limits of a model executor.
 */
data class ModelCapability(
    val supportedComplexities: Set<TaskComplexity>,
    val maxContextTokens: Int,
    val supportsToolGuidance: Boolean = false
) {
    init {
        require(maxContextTokens > 0) { "maxContextTokens must be positive." }
    }

    fun supports(complexity: TaskComplexity): Boolean = complexity in supportedComplexities
}

/**
 * Current runtime availability of a model executor.
 * Production executors report [Unavailable] until real model runtimes are integrated in M6.
 */
sealed interface ModelAvailability {
    data class Available(
        val modelId: String,
        val capability: ModelCapability,
        val estimatedLatencyMs: Long
    ) : ModelAvailability {
        init {
            require(modelId.isNotBlank()) { "Available modelId must not be blank." }
            require(estimatedLatencyMs >= 0L) { "estimatedLatencyMs must not be negative." }
        }
    }

    data class Unavailable(val reason: String) : ModelAvailability
}

/**
 * Network connectivity state evaluated before considering cloud routes.
 */
sealed interface NetworkAvailability {
    data class Available(val isMetered: Boolean = false) : NetworkAvailability
    data class Unavailable(val reason: String = "No active network connection.") : NetworkAvailability
}

/**
 * Origin of an explicit request-scoped approval for sensitive cloud processing.
 * Planners and LLMs must never construct or supply this authorization.
 */
enum class AuthorizationSource {
    USER_EXPLICIT_CONSENT
}

/**
 * Independent, request-scoped authorization permitting a single sensitive request to use cloud.
 * Must match the exact [RoutingRequest.requestId]. Never present in M5 production.
 */
data class SensitiveCloudAuthorization(
    val authorizedRequestId: String,
    val source: AuthorizationSource
)

/**
 * Policy and resource constraints governing a routing evaluation.
 * Notice [allowCloudProcessing] defaults to `false` (fail-closed) and there is no
 * application-wide flag permitting sensitive data in the cloud.
 */
data class RoutingConstraints(
    val allowCloudProcessing: Boolean = false,
    val allowUnclassifiedInCloud: Boolean = false,
    val maxAcceptableLatencyMs: Long? = null,
    val preferDeterministicTools: Boolean = true,
    val allowFallback: Boolean = true
)

/**
 * Immutable input evaluated by [com.helios.mobile.domain.agent.routing.CahraRouter].
 */
data class RoutingRequest(
    val requestId: String,
    val rawText: String,
    val complexity: TaskComplexity,
    val privacyLevel: PrivacyLevel,
    val estimatedContextTokens: Int,
    val hasMatchingTool: Boolean,
    val matchedToolIds: List<String> = emptyList(),
    val needsClarification: Boolean = false,
    val clarificationPrompt: String? = null,
    val sensitiveCloudAuthorization: SensitiveCloudAuthorization? = null,
    val explicitOfflineOnly: Boolean = false,
) {
    init {
        require(estimatedContextTokens >= 0) { "estimatedContextTokens must not be negative." }
    }
}

/**
 * Live environment snapshot supplied to CAHRA for deterministic evaluation.
 */
data class RoutingContext(
    val localModel: ModelAvailability,
    val cloudModel: ModelAvailability,
    val network: NetworkAvailability,
    val constraints: RoutingConstraints
)

/**
 * Structured reason explaining why a route was selected or rejected.
 */
enum class RoutingReason {
    TOOL_MATCHES_TASK,
    TOOL_NOT_AVAILABLE,
    LOCAL_MODEL_SUITABLE,
    LOCAL_MODEL_UNAVAILABLE,
    LOCAL_MODEL_INSUFFICIENT_CAPABILITY,
    LOCAL_MODEL_CONTEXT_EXCEEDED,
    CLOUD_MODEL_SUITABLE,
    CLOUD_MODEL_UNAVAILABLE,
    CLOUD_MODEL_INSUFFICIENT_CAPABILITY,
    CLOUD_MODEL_CONTEXT_EXCEEDED,
    CLOUD_PROCESSING_NOT_PERMITTED,
    EXPLICIT_OFFLINE_DIRECTIVE,
    PRIVACY_RESTRICTION,
    NETWORK_UNAVAILABLE,
    LATENCY_CONSTRAINT_EXCEEDED,
    CLARIFICATION_REQUIRED,
    NO_ELIGIBLE_ROUTE,
    FALLBACK_NOT_PERMITTED
}

/**
 * Explains why a candidate [ExecutionRoute] was not selected.
 */
data class RejectedRoute(
    val route: ExecutionRoute,
    val reason: RoutingReason,
    val detail: String
)

/**
 * Determines whether a secondary route may be attempted if the primary route fails.
 */
sealed interface FallbackEligibility {
    data class Eligible(
        val fallbackRoute: ExecutionRoute,
        val reason: String
    ) : FallbackEligibility

    data class Ineligible(val reason: String) : FallbackEligibility
}

/**
 * Complete audit record of CAHRA's deterministic route selection.
 */
data class RoutingDecision(
    val requestId: String,
    val selectedRoute: ExecutionRoute,
    val primaryReason: RoutingReason,
    val explanation: String,
    val appliedConstraints: RoutingConstraints,
    val rejectedRoutes: List<RejectedRoute>,
    val fallbackEligibility: FallbackEligibility
)

/**
 * Execution transparency summary combining CAHRA's initial decision with the actual outcome.
 */
data class RoutingMetadata(
    val decision: RoutingDecision,
    val actualRoute: ExecutionRoute,
    val actualExecutorId: String?,
    val fallbackOccurred: Boolean
)
