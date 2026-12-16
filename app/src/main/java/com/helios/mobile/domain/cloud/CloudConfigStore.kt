package com.helios.mobile.domain.cloud

import kotlinx.coroutines.flow.StateFlow

/**
 * Reactive store for non-secret [CloudEndpointConfig] settings.
 * Implementations must never persist bearer tokens, passwords, or provider API keys.
 */
interface CloudConfigStore {
    val config: StateFlow<CloudEndpointConfig>

    fun currentConfig(): CloudEndpointConfig

    fun updateConfig(transform: (CloudEndpointConfig) -> CloudEndpointConfig): CloudEndpointConfig

    fun reset(): CloudEndpointConfig
}
