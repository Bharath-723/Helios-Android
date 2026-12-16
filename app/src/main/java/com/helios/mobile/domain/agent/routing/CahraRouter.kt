package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingRequest

/**
 * Context-Aware Hybrid Routing Agent (CAHRA) contract.
 * Implementations must be deterministic for identical [RoutingRequest] and [RoutingContext] inputs.
 */
interface CahraRouter {
    fun route(request: RoutingRequest, context: RoutingContext): RoutingDecision
}
