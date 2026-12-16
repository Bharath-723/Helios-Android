package com.helios.mobile.domain.cloud

import kotlinx.coroutines.flow.StateFlow

/**
 * Short-lived bearer token obtained from backend auth exchange or volatile debug session state.
 * [toString] redacts [accessToken] so credentials cannot accidentally appear in diagnostics or logs.
 */
data class CloudAuthToken(
    val accessToken: String,
    val expiresAtEpochMs: Long? = null,
) {
    init {
        require(accessToken.isNotBlank()) { "Cloud access token must not be blank." }
    }

    fun isExpired(nowEpochMs: Long): Boolean =
        expiresAtEpochMs != null && nowEpochMs >= expiresAtEpochMs

    override fun toString(): String =
        "CloudAuthToken(accessToken=[REDACTED], expiresAtEpochMs=$expiresAtEpochMs)"
}

/**
 * Result of acquiring an authorization token before issuing a cloud inference HTTP request.
 */
sealed interface CloudAuthResult {
    data class Authorized(val token: CloudAuthToken) : CloudAuthResult {
        override fun toString(): String = "Authorized(token=$token)"
    }

    data object Unconfigured : CloudAuthResult
    data class Expired(val reason: String = "Cloud session access token has expired.") : CloudAuthResult
    data class Unavailable(val reason: String) : CloudAuthResult
    data class Failed(val reason: String) : CloudAuthResult
}

/**
 * Safe non-secret summary of runtime authentication readiness for UI display and CAHRA routing.
 */
data class CloudTokenStatus(
    val isConfigured: Boolean = false,
    val hasActiveToken: Boolean = false,
    val isExpired: Boolean = false,
    val expiresAtEpochMs: Long? = null,
    val statusSummary: String = "No session access token loaded.",
)

/**
 * Abstraction for acquiring short-lived bearer tokens for [OkHttpCloudModelExecutor] without
 * embedding provider credentials in application code or persistent storage.
 */
interface CloudAccessTokenProvider {
    val tokenStatus: StateFlow<CloudTokenStatus>

    fun currentStatus(): CloudTokenStatus

    suspend fun acquireAccessToken(requestId: String): CloudAuthResult

    /**
     * Optional forced refresh hook invoked at most once when a pre-stream HTTP 401 rejects a
     * cached token. Returns `null` when dynamic token refresh is not configured.
     */
    suspend fun forceRefreshAccessToken(requestId: String): CloudAuthResult? = null
}

/**
 * Write-side session control exposed to the settings UI for entering or clearing volatile tokens
 * strictly in process memory.
 */
interface CloudSessionTokenManager : CloudAccessTokenProvider {
    fun setSessionToken(rawToken: String, expiresAtEpochMs: Long? = null)
    fun clearSessionToken()
}
