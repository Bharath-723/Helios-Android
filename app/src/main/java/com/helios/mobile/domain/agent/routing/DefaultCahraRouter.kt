package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.routing.model.AuthorizationSource
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RejectedRoute
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingReason
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.TaskComplexity

/**
 * Deterministic implementation of [CahraRouter].
 * Evaluates tool preference, privacy rules, context capacity, latency limits, model availability,
 * network connectivity, and authorized fallback eligibility.
 */
class DefaultCahraRouter : CahraRouter {

    override fun route(request: RoutingRequest, context: RoutingContext): RoutingDecision {
        if (request.rawText.isBlank()) {
            return RoutingDecision(
                requestId = request.requestId,
                selectedRoute = ExecutionRoute.UNSUPPORTED,
                primaryReason = RoutingReason.NO_ELIGIBLE_ROUTE,
                explanation = "Blank requests cannot be routed to any execution path.",
                appliedConstraints = context.constraints,
                rejectedRoutes = emptyList(),
                fallbackEligibility = FallbackEligibility.Ineligible("Blank requests cannot use fallback.")
            )
        }

        if (request.needsClarification) {
            return RoutingDecision(
                requestId = request.requestId,
                selectedRoute = ExecutionRoute.CLARIFICATION,
                primaryReason = RoutingReason.CLARIFICATION_REQUIRED,
                explanation = request.clarificationPrompt?.takeIf { it.isNotBlank() }
                    ?: "User clarification is required before selecting an execution path.",
                appliedConstraints = context.constraints,
                rejectedRoutes = emptyList(),
                fallbackEligibility = FallbackEligibility.Ineligible("Clarification must be resolved first.")
            )
        }

        val rejectedRoutes = mutableListOf<RejectedRoute>()

        if (request.hasMatchingTool && request.matchedToolIds.isNotEmpty() &&
            context.constraints.preferDeterministicTools
        ) {
            return RoutingDecision(
                requestId = request.requestId,
                selectedRoute = ExecutionRoute.TOOL_EXECUTION,
                primaryReason = RoutingReason.TOOL_MATCHES_TASK,
                explanation = "Selected deterministic tool execution (${request.matchedToolIds.joinToString()}) over model inference.",
                appliedConstraints = context.constraints,
                rejectedRoutes = rejectedRoutes,
                fallbackEligibility = FallbackEligibility.Ineligible(
                    "Deterministic tool execution does not fall back to model inference."
                )
            )
        } else {
            rejectedRoutes += RejectedRoute(
                route = ExecutionRoute.TOOL_EXECUTION,
                reason = RoutingReason.TOOL_NOT_AVAILABLE,
                detail = if (request.hasMatchingTool && !context.constraints.preferDeterministicTools) {
                    "Tool preference is disabled by routing constraints."
                } else {
                    "No registered deterministic tool satisfies this request."
                }
            )
        }

        val localCheck = evaluateLocalRoute(request, context)
        val cloudCheck = evaluateCloudRoute(request, context)

        if (localCheck is RouteCheck.Rejected) {
            rejectedRoutes += localCheck.rejection
        }
        if (cloudCheck is RouteCheck.Rejected) {
            rejectedRoutes += cloudCheck.rejection
        }

        val localEligible = localCheck is RouteCheck.Eligible
        val cloudEligible = cloudCheck is RouteCheck.Eligible

        // Privacy takes strict precedence: sensitive requests without explicit request-scoped
        // authorization or unclassified requests without explicit allowance cannot use cloud.
        val preferCloud = request.complexity == TaskComplexity.COMPLEX

        return when {
            preferCloud && cloudEligible -> {
                val fallback = buildFallbackEligibility(
                    candidateRoute = ExecutionRoute.LOCAL_MODEL,
                    isCandidateEligible = localEligible,
                    candidateRejection = (localCheck as? RouteCheck.Rejected)?.rejection,
                    allowFallback = context.constraints.allowFallback
                )
                RoutingDecision(
                    requestId = request.requestId,
                    selectedRoute = ExecutionRoute.CLOUD_MODEL,
                    primaryReason = RoutingReason.CLOUD_MODEL_SUITABLE,
                    explanation = "Selected cloud model (${(cloudCheck as RouteCheck.Eligible).modelId}) for ${request.complexity} task.",
                    appliedConstraints = context.constraints,
                    rejectedRoutes = rejectedRoutes,
                    fallbackEligibility = fallback
                )
            }

            !preferCloud && localEligible -> {
                val fallback = buildFallbackEligibility(
                    candidateRoute = ExecutionRoute.CLOUD_MODEL,
                    isCandidateEligible = cloudEligible,
                    candidateRejection = (cloudCheck as? RouteCheck.Rejected)?.rejection,
                    allowFallback = context.constraints.allowFallback
                )
                RoutingDecision(
                    requestId = request.requestId,
                    selectedRoute = ExecutionRoute.LOCAL_MODEL,
                    primaryReason = RoutingReason.LOCAL_MODEL_SUITABLE,
                    explanation = "Selected local on-device model (${(localCheck as RouteCheck.Eligible).modelId}) for ${request.complexity} ${request.privacyLevel} task.",
                    appliedConstraints = context.constraints,
                    rejectedRoutes = rejectedRoutes,
                    fallbackEligibility = fallback
                )
            }

            localEligible -> {
                val fallback = buildFallbackEligibility(
                    candidateRoute = ExecutionRoute.CLOUD_MODEL,
                    isCandidateEligible = cloudEligible,
                    candidateRejection = (cloudCheck as? RouteCheck.Rejected)?.rejection,
                    allowFallback = context.constraints.allowFallback
                )
                RoutingDecision(
                    requestId = request.requestId,
                    selectedRoute = ExecutionRoute.LOCAL_MODEL,
                    primaryReason = RoutingReason.LOCAL_MODEL_SUITABLE,
                    explanation = "Selected local model (${(localCheck as RouteCheck.Eligible).modelId}) because cloud route is unavailable or restricted.",
                    appliedConstraints = context.constraints,
                    rejectedRoutes = rejectedRoutes,
                    fallbackEligibility = fallback
                )
            }

            cloudEligible -> {
                val fallback = buildFallbackEligibility(
                    candidateRoute = ExecutionRoute.LOCAL_MODEL,
                    isCandidateEligible = localEligible,
                    candidateRejection = (localCheck as? RouteCheck.Rejected)?.rejection,
                    allowFallback = context.constraints.allowFallback
                )
                RoutingDecision(
                    requestId = request.requestId,
                    selectedRoute = ExecutionRoute.CLOUD_MODEL,
                    primaryReason = RoutingReason.CLOUD_MODEL_SUITABLE,
                    explanation = "Selected cloud model (${(cloudCheck as RouteCheck.Eligible).modelId}) because local model route is unavailable or insufficient.",
                    appliedConstraints = context.constraints,
                    rejectedRoutes = rejectedRoutes,
                    fallbackEligibility = fallback
                )
            }

            else -> {
                val summary = rejectedRoutes.joinToString("; ") { "${it.route}: ${it.detail}" }
                RoutingDecision(
                    requestId = request.requestId,
                    selectedRoute = ExecutionRoute.UNSUPPORTED,
                    primaryReason = RoutingReason.NO_ELIGIBLE_ROUTE,
                    explanation = "No eligible execution route available. $summary",
                    appliedConstraints = context.constraints,
                    rejectedRoutes = rejectedRoutes,
                    fallbackEligibility = FallbackEligibility.Ineligible("No fallback route is eligible.")
                )
            }
        }
    }

    private fun evaluateLocalRoute(
        request: RoutingRequest,
        context: RoutingContext
    ): RouteCheck {
        val local = context.localModel
        if (local !is ModelAvailability.Available) {
            val reason = (local as ModelAvailability.Unavailable).reason
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.LOCAL_MODEL,
                    reason = RoutingReason.LOCAL_MODEL_UNAVAILABLE,
                    detail = reason
                )
            )
        }

        if (!local.capability.supports(request.complexity)) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.LOCAL_MODEL,
                    reason = RoutingReason.LOCAL_MODEL_INSUFFICIENT_CAPABILITY,
                    detail = "Local model '${local.modelId}' does not support ${request.complexity} complexity."
                )
            )
        }

        if (request.estimatedContextTokens > local.capability.maxContextTokens) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.LOCAL_MODEL,
                    reason = RoutingReason.LOCAL_MODEL_CONTEXT_EXCEEDED,
                    detail = "Estimated ${request.estimatedContextTokens} tokens exceeds local limit of ${local.capability.maxContextTokens}."
                )
            )
        }

        val maxLatency = context.constraints.maxAcceptableLatencyMs
        if (maxLatency != null && local.estimatedLatencyMs > maxLatency) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.LOCAL_MODEL,
                    reason = RoutingReason.LATENCY_CONSTRAINT_EXCEEDED,
                    detail = "Local latency ${local.estimatedLatencyMs}ms exceeds limit ${maxLatency}ms."
                )
            )
        }

        return RouteCheck.Eligible(local.modelId)
    }

    private fun evaluateCloudRoute(
        request: RoutingRequest,
        context: RoutingContext
    ): RouteCheck {
        // Enforce privacy before availability/network so sensitive or unclassified content
        // never relies on runtime conditions to stay off cloud.
        when (request.privacyLevel) {
            PrivacyLevel.SENSITIVE -> {
                val auth = request.sensitiveCloudAuthorization
                val authorizedForThisRequest = auth != null &&
                    auth.authorizedRequestId == request.requestId &&
                    auth.source == AuthorizationSource.USER_EXPLICIT_CONSENT
                if (!authorizedForThisRequest) {
                    return RouteCheck.Rejected(
                        RejectedRoute(
                            route = ExecutionRoute.CLOUD_MODEL,
                            reason = RoutingReason.PRIVACY_RESTRICTION,
                            detail = "Sensitive content requires explicit request-scoped user authorization for cloud routing."
                        )
                    )
                }
            }

            PrivacyLevel.UNCLASSIFIED -> {
                if (!context.constraints.allowUnclassifiedInCloud) {
                    return RouteCheck.Rejected(
                        RejectedRoute(
                            route = ExecutionRoute.CLOUD_MODEL,
                            reason = RoutingReason.PRIVACY_RESTRICTION,
                            detail = "Unclassified content is conservatively blocked from cloud processing by default."
                        )
                    )
                }
            }

            PrivacyLevel.PUBLIC, PrivacyLevel.STANDARD -> Unit
        }

        if (request.explicitOfflineOnly) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.EXPLICIT_OFFLINE_DIRECTIVE,
                    detail = "Explicit offline directive prohibits cloud execution and fallback."
                )
            )
        }

        if (!context.constraints.allowCloudProcessing) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.CLOUD_PROCESSING_NOT_PERMITTED,
                    detail = "Cloud processing is disabled by routing policy."
                )
            )
        }

        if (context.network is NetworkAvailability.Unavailable) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.NETWORK_UNAVAILABLE,
                    detail = context.network.reason
                )
            )
        }

        val cloud = context.cloudModel
        if (cloud !is ModelAvailability.Available) {
            val reason = (cloud as ModelAvailability.Unavailable).reason
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.CLOUD_MODEL_UNAVAILABLE,
                    detail = reason
                )
            )
        }

        if (!cloud.capability.supports(request.complexity)) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.CLOUD_MODEL_INSUFFICIENT_CAPABILITY,
                    detail = "Cloud model '${cloud.modelId}' does not support ${request.complexity} complexity."
                )
            )
        }

        if (request.estimatedContextTokens > cloud.capability.maxContextTokens) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.CLOUD_MODEL_CONTEXT_EXCEEDED,
                    detail = "Estimated ${request.estimatedContextTokens} tokens exceeds cloud limit of ${cloud.capability.maxContextTokens}."
                )
            )
        }

        val maxLatency = context.constraints.maxAcceptableLatencyMs
        if (maxLatency != null && cloud.estimatedLatencyMs > maxLatency) {
            return RouteCheck.Rejected(
                RejectedRoute(
                    route = ExecutionRoute.CLOUD_MODEL,
                    reason = RoutingReason.LATENCY_CONSTRAINT_EXCEEDED,
                    detail = "Cloud latency ${cloud.estimatedLatencyMs}ms exceeds limit ${maxLatency}ms."
                )
            )
        }

        return RouteCheck.Eligible(cloud.modelId)
    }

    private fun buildFallbackEligibility(
        candidateRoute: ExecutionRoute,
        isCandidateEligible: Boolean,
        candidateRejection: RejectedRoute?,
        allowFallback: Boolean
    ): FallbackEligibility {
        if (!allowFallback) {
            return FallbackEligibility.Ineligible("Fallback is disabled by routing constraints.")
        }
        if (!isCandidateEligible) {
            val detail = candidateRejection?.detail ?: "Fallback route is not eligible."
            return FallbackEligibility.Ineligible(detail)
        }
        return FallbackEligibility.Eligible(
            fallbackRoute = candidateRoute,
            reason = "$candidateRoute satisfies privacy, capability, context, and availability policies."
        )
    }

    private sealed interface RouteCheck {
        data class Eligible(val modelId: String) : RouteCheck
        data class Rejected(val rejection: RejectedRoute) : RouteCheck
    }
}
