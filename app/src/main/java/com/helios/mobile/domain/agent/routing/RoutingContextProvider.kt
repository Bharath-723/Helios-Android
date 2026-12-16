package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext

/**
 * Provides current network connectivity state without introducing Android network permissions in M5.
 */
interface NetworkStatusProvider {
    fun currentAvailability(): NetworkAvailability
}

/**
 * M5 default network provider reporting unavailable until M6 enables cloud networking.
 */
class UnavailableNetworkStatusProvider : NetworkStatusProvider {
    override fun currentAvailability(): NetworkAvailability =
        NetworkAvailability.Unavailable("Cloud networking is disabled until M6 integration.")
}

/**
 * Assembles the live [RoutingContext] snapshot used by [CahraRouter].
 */
interface RoutingContextProvider {
    fun currentContext(): RoutingContext
}

class DefaultRoutingContextProvider(
    private val localModelExecutor: LocalModelExecutor,
    private val cloudModelExecutor: CloudModelExecutor,
    private val networkStatusProvider: NetworkStatusProvider,
    private val defaultConstraints: RoutingConstraints = RoutingConstraints(),
    private val constraintsProvider: () -> RoutingConstraints = { defaultConstraints },
) : RoutingContextProvider {

    override fun currentContext(): RoutingContext = RoutingContext(
        localModel = localModelExecutor.availability(),
        cloudModel = cloudModelExecutor.availability(),
        network = networkStatusProvider.currentAvailability(),
        constraints = constraintsProvider()
    )
}
