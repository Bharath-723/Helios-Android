package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.routing.model.AuthorizationSource
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.RoutingReason
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.SensitiveCloudAuthorization
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultCahraRouterTest {

    private val router = DefaultCahraRouter()

    private val localSimpleModel = ModelAvailability.Available(
        modelId = "local-gemma-2b",
        capability = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE),
            maxContextTokens = 2048
        ),
        estimatedLatencyMs = 350L
    )

    private val cloudCapableModel = ModelAvailability.Available(
        modelId = "cloud-frontier",
        capability = ModelCapability(
            supportedComplexities = setOf(
                TaskComplexity.TRIVIAL,
                TaskComplexity.SIMPLE,
                TaskComplexity.COMPLEX
            ),
            maxContextTokens = 32768
        ),
        estimatedLatencyMs = 900L
    )

    @Test
    fun route_matchingDeterministicTool_prefersToolExecutionOverModels() {
        val request = RoutingRequest(
            requestId = "req-tool",
            rawText = "What can you do?",
            complexity = TaskComplexity.TRIVIAL,
            privacyLevel = PrivacyLevel.PUBLIC,
            estimatedContextTokens = 5,
            hasMatchingTool = true,
            matchedToolIds = listOf("capability_info")
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.TOOL_EXECUTION, decision.selectedRoute)
        assertEquals(RoutingReason.TOOL_MATCHES_TASK, decision.primaryReason)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(decision.explanation.contains("capability_info"))
    }

    @Test
    fun route_simpleStandardTaskWithBothModelsAvailable_routesLocalWithCloudFallback() {
        val request = RoutingRequest(
            requestId = "req-simple",
            rawText = "Summarize this note",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 64,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.LOCAL_MODEL, decision.selectedRoute)
        assertEquals(RoutingReason.LOCAL_MODEL_SUITABLE, decision.primaryReason)
        assertEquals(
            ExecutionRoute.CLOUD_MODEL,
            (decision.fallbackEligibility as FallbackEligibility.Eligible).fallbackRoute
        )
        assertEquals(
            listOf(ExecutionRoute.TOOL_EXECUTION),
            decision.rejectedRoutes.map { it.route }
        )
    }

    @Test
    fun route_complexStandardTask_routesToCloudWithoutSimpleLocalFallback() {
        val request = RoutingRequest(
            requestId = "req-complex",
            rawText = "Synthesize a multi-module architecture trade-off analysis",
            complexity = TaskComplexity.COMPLEX,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 512,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.CLOUD_MODEL, decision.selectedRoute)
        assertEquals(RoutingReason.CLOUD_MODEL_SUITABLE, decision.primaryReason)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.LOCAL_MODEL &&
                    it.reason == RoutingReason.LOCAL_MODEL_INSUFFICIENT_CAPABILITY
            }
        )
    }

    @Test
    fun route_complexTaskWhenLocalAlsoCapable_routesToCloudWithLocalFallback() {
        val capableLocal = ModelAvailability.Available(
            modelId = "local-pro",
            capability = ModelCapability(
                supportedComplexities = setOf(TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
                maxContextTokens = 8192
            ),
            estimatedLatencyMs = 1200L
        )
        val request = RoutingRequest(
            requestId = "req-c2l",
            rawText = "Compare storage engines",
            complexity = TaskComplexity.COMPLEX,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 200,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = capableLocal,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.CLOUD_MODEL, decision.selectedRoute)
        assertEquals(
            ExecutionRoute.LOCAL_MODEL,
            (decision.fallbackEligibility as FallbackEligibility.Eligible).fallbackRoute
        )
    }

    @Test
    fun route_sensitiveTaskWithLocalAvailable_routesLocalAndProhibitsCloudFallback() {
        val request = RoutingRequest(
            requestId = "req-sens",
            rawText = "Check my bank account password notes",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.SENSITIVE,
            estimatedContextTokens = 40,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.LOCAL_MODEL, decision.selectedRoute)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.PRIVACY_RESTRICTION
            }
        )
    }

    @Test
    fun route_sensitiveTaskWithNoLocalModel_returnsUnsupportedAndRefusesCloud() {
        val request = RoutingRequest(
            requestId = "req-sens-nolocal",
            rawText = "Summarize my medical diagnosis",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.SENSITIVE,
            estimatedContextTokens = 40,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("No local model installed."),
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.UNSUPPORTED, decision.selectedRoute)
        assertEquals(RoutingReason.NO_ELIGIBLE_ROUTE, decision.primaryReason)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.PRIVACY_RESTRICTION
            }
        )
    }

    @Test
    fun route_unclassifiedRequest_prohibitsCloudByDefault() {
        val request = RoutingRequest(
            requestId = "req-unclassified",
            rawText = "Review this personal note",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.UNCLASSIFIED,
            estimatedContextTokens = 40,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("No local model."),
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.UNSUPPORTED, decision.selectedRoute)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.PRIVACY_RESTRICTION
            }
        )
    }

    @Test
    fun route_sensitiveRequest_requiresMatchingRequestScopedAuthorizationForCloud() {
        val mismatchedAuth = SensitiveCloudAuthorization(
            authorizedRequestId = "some-other-request",
            source = AuthorizationSource.USER_EXPLICIT_CONSENT
        )
        val requestDenied = RoutingRequest(
            requestId = "req-sens-auth",
            rawText = "Check medical note",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.SENSITIVE,
            estimatedContextTokens = 40,
            hasMatchingTool = false,
            sensitiveCloudAuthorization = mismatchedAuth
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("No local model."),
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val deniedDecision = router.route(requestDenied, context)
        assertEquals(ExecutionRoute.UNSUPPORTED, deniedDecision.selectedRoute)

        val validAuth = SensitiveCloudAuthorization(
            authorizedRequestId = "req-sens-auth",
            source = AuthorizationSource.USER_EXPLICIT_CONSENT
        )
        val authorizedDecision = router.route(
            requestDenied.copy(sensitiveCloudAuthorization = validAuth),
            context
        )
        assertEquals(ExecutionRoute.CLOUD_MODEL, authorizedDecision.selectedRoute)
    }

    @Test
    fun route_cloudUnavailableOrOffline_fallsBackOrReportsUnsupported() {
        val request = RoutingRequest(
            requestId = "req-cloud-down",
            rawText = "Complex reasoning task",
            complexity = TaskComplexity.COMPLEX,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 100,
            hasMatchingTool = false
        )
        val offlineContext = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Unavailable("Offline"),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, offlineContext)

        assertEquals(ExecutionRoute.UNSUPPORTED, decision.selectedRoute)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.NETWORK_UNAVAILABLE
            }
        )

        val cloudUnavailableContext = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = ModelAvailability.Unavailable("Cloud disabled"),
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )
        val unavailableDecision = router.route(request, cloudUnavailableContext)
        assertEquals(ExecutionRoute.UNSUPPORTED, unavailableDecision.selectedRoute)
        assertTrue(
            unavailableDecision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.CLOUD_MODEL_UNAVAILABLE
            }
        )
    }

    @Test
    fun route_localModelUnavailableForSimpleStandardTask_routesToCloudWhenPermitted() {
        val request = RoutingRequest(
            requestId = "req-nolocal",
            rawText = "Draft a greeting",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 20,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("Local model missing"),
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.CLOUD_MODEL, decision.selectedRoute)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.LOCAL_MODEL &&
                    it.reason == RoutingReason.LOCAL_MODEL_UNAVAILABLE
            }
        )
    }

    @Test
    fun route_bothModelsAndToolsUnavailable_returnsUnsupportedWithAllRejections() {
        val request = RoutingRequest(
            requestId = "req-none",
            rawText = "Open calendar",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 20,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("Local missing"),
            cloudModel = ModelAvailability.Unavailable("Cloud missing"),
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.UNSUPPORTED, decision.selectedRoute)
        assertEquals(
            setOf(
                ExecutionRoute.TOOL_EXECUTION,
                ExecutionRoute.LOCAL_MODEL,
                ExecutionRoute.CLOUD_MODEL
            ),
            decision.rejectedRoutes.map { it.route }.toSet()
        )
    }

    @Test
    fun route_contextCapacityExceeded_rejectsLocalAndSelectsCloudWhenPermitted() {
        val request = RoutingRequest(
            requestId = "req-tokens",
            rawText = "Long document summary",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 4096,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel, // maxContextTokens = 2048
            cloudModel = cloudCapableModel, // maxContextTokens = 32768
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.CLOUD_MODEL, decision.selectedRoute)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.LOCAL_MODEL &&
                    it.reason == RoutingReason.LOCAL_MODEL_CONTEXT_EXCEEDED
            }
        )
    }

    @Test
    fun route_latencyConstraintExceeded_rejectsSlowModel() {
        val request = RoutingRequest(
            requestId = "req-latency",
            rawText = "Quick check",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 16,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel, // 350ms
            cloudModel = cloudCapableModel, // 900ms
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(
                allowCloudProcessing = true,
                maxAcceptableLatencyMs = 500L
            )
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.LOCAL_MODEL, decision.selectedRoute)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.LATENCY_CONSTRAINT_EXCEEDED
            }
        )
    }

    @Test
    fun route_cloudProcessingDisabledByDefault_rejectsCloudEvenForPublicTask() {
        val request = RoutingRequest(
            requestId = "req-default-cloud",
            rawText = "Public trivia question",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.PUBLIC,
            estimatedContextTokens = 16,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = ModelAvailability.Unavailable("Local missing"),
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints() // allowCloudProcessing = false by default
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.UNSUPPORTED, decision.selectedRoute)
        assertTrue(
            decision.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL &&
                    it.reason == RoutingReason.CLOUD_PROCESSING_NOT_PERMITTED
            }
        )
    }

    @Test
    fun route_fallbackDisabledByConstraints_marksFallbackIneligible() {
        val request = RoutingRequest(
            requestId = "req-nofallback",
            rawText = "Summarize paragraph",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 32,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(
                allowCloudProcessing = true,
                allowFallback = false
            )
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.LOCAL_MODEL, decision.selectedRoute)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
    }

    @Test
    fun route_clarificationRequired_returnsClarificationWithNoFallback() {
        val request = RoutingRequest(
            requestId = "req-clarify",
            rawText = "Do that thing",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.UNCLASSIFIED,
            estimatedContextTokens = 5,
            hasMatchingTool = false,
            needsClarification = true,
            clarificationPrompt = "Which file would you like to summarize?"
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val decision = router.route(request, context)

        assertEquals(ExecutionRoute.CLARIFICATION, decision.selectedRoute)
        assertEquals(RoutingReason.CLARIFICATION_REQUIRED, decision.primaryReason)
        assertEquals("Which file would you like to summarize?", decision.explanation)
        assertTrue(decision.fallbackEligibility is FallbackEligibility.Ineligible)
    }

    @Test
    fun route_repeatedCallsWithSameInputs_areDeterministic() {
        val request = RoutingRequest(
            requestId = "req-det",
            rawText = "Draft short message",
            complexity = TaskComplexity.SIMPLE,
            privacyLevel = PrivacyLevel.STANDARD,
            estimatedContextTokens = 30,
            hasMatchingTool = false
        )
        val context = RoutingContext(
            localModel = localSimpleModel,
            cloudModel = cloudCapableModel,
            network = NetworkAvailability.Available(),
            constraints = RoutingConstraints(allowCloudProcessing = true)
        )

        val first = router.route(request, context)
        val repeat = List(5) { router.route(request, context) }

        for (decision in repeat) {
            assertEquals(first, decision)
        }
    }
}
