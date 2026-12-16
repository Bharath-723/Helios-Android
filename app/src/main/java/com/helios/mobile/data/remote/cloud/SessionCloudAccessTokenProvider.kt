package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudAuthToken
import com.helios.mobile.domain.cloud.CloudSessionTokenManager
import com.helios.mobile.domain.cloud.CloudTokenStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Volatile in-memory authentication provider holding short-lived bearer tokens strictly in process
 * memory (or acquiring them dynamically via an optional backend exchange callback).
 *
 * Tokens vanish cleanly when the app process stops and are never written to disk preferences, Room,
 * SavedStateHandle, WorkManager data, or logs.
 */
class SessionCloudAccessTokenProvider(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val backendTokenExchanger: (suspend (requestId: String) -> CloudAuthResult)? = null,
    private val backendTokenRefresher: (suspend (requestId: String) -> CloudAuthResult)? = null,
    private val isBackendAuthReady: () -> Boolean = { true },
) : CloudSessionTokenManager {

    private val lock = Any()

    @Volatile
    private var sessionToken: CloudAuthToken? = null

    @Volatile
    private var lastExpiredEpochMs: Long? = null

    private val _tokenStatus = MutableStateFlow(computeStatus(null))
    override val tokenStatus: StateFlow<CloudTokenStatus> = _tokenStatus.asStateFlow()

    override fun currentStatus(): CloudTokenStatus {
        val status = synchronized(lock) {
            val token = sessionToken
            if (token != null && token.isExpired(clockMs())) {
                lastExpiredEpochMs = token.expiresAtEpochMs
                sessionToken = null
            }
            computeStatus(sessionToken)
        }
        _tokenStatus.value = status
        return status
    }

    override fun setSessionToken(rawToken: String, expiresAtEpochMs: Long?) {
        val trimmed = rawToken.trim()
        synchronized(lock) {
            lastExpiredEpochMs = null
            sessionToken = if (trimmed.isEmpty()) {
                null
            } else {
                CloudAuthToken(
                    accessToken = trimmed,
                    expiresAtEpochMs = expiresAtEpochMs,
                )
            }
            if (sessionToken?.isExpired(clockMs()) == true) {
                lastExpiredEpochMs = sessionToken?.expiresAtEpochMs
                sessionToken = null
            }
            _tokenStatus.value = computeStatus(sessionToken)
        }
    }

    override fun clearSessionToken() {
        synchronized(lock) {
            lastExpiredEpochMs = null
            sessionToken = null
            _tokenStatus.value = computeStatus(null)
        }
    }

    override suspend fun acquireAccessToken(requestId: String): CloudAuthResult {
        val nowMs = clockMs()
        val existing = synchronized(lock) {
            val token = sessionToken
            if (token != null && token.isExpired(nowMs)) {
                lastExpiredEpochMs = token.expiresAtEpochMs
                sessionToken = null
                _tokenStatus.value = computeStatus(null)
                return@synchronized CloudAuthResult.Expired(
                    "In-memory cloud session token has expired. Load a fresh short-lived token."
                )
            }
            if (token != null) {
                _tokenStatus.value = computeStatus(token)
                return@synchronized CloudAuthResult.Authorized(token)
            }
            null
        }
        if (existing != null) {
            return existing
        }

        val exchanger = backendTokenExchanger
            ?: return if (lastExpiredEpochMs != null) {
                CloudAuthResult.Expired(
                    "In-memory cloud session token has expired. Load a fresh short-lived token."
                )
            } else {
                CloudAuthResult.Unconfigured
            }
        val exchanged = exchanger(requestId)
        synchronized(lock) {
            when (exchanged) {
                is CloudAuthResult.Authorized -> {
                    if (exchanged.token.isExpired(clockMs())) {
                        lastExpiredEpochMs = exchanged.token.expiresAtEpochMs
                        sessionToken = null
                        _tokenStatus.value = computeStatus(null)
                        return CloudAuthResult.Expired(
                            "Backend authentication returned an already-expired access token."
                        )
                    }
                    lastExpiredEpochMs = null
                    sessionToken = exchanged.token
                    _tokenStatus.value = computeStatus(exchanged.token)
                }

                is CloudAuthResult.Expired -> {
                    lastExpiredEpochMs = clockMs()
                    sessionToken = null
                    _tokenStatus.value = computeStatus(null)
                }

                CloudAuthResult.Unconfigured,
                is CloudAuthResult.Unavailable,
                is CloudAuthResult.Failed -> Unit
            }
        }
        return exchanged
    }

    override suspend fun forceRefreshAccessToken(requestId: String): CloudAuthResult? {
        val refresher = backendTokenRefresher ?: backendTokenExchanger ?: return null
        synchronized(lock) {
            sessionToken = null
            lastExpiredEpochMs = null
        }
        val refreshed = refresher(requestId)
        synchronized(lock) {
            when (refreshed) {
                is CloudAuthResult.Authorized -> {
                    if (refreshed.token.isExpired(clockMs())) {
                        lastExpiredEpochMs = refreshed.token.expiresAtEpochMs
                        sessionToken = null
                        _tokenStatus.value = computeStatus(null)
                        return CloudAuthResult.Expired(
                            "Backend authentication returned an already-expired access token."
                        )
                    }
                    lastExpiredEpochMs = null
                    sessionToken = refreshed.token
                    _tokenStatus.value = computeStatus(refreshed.token)
                }

                is CloudAuthResult.Expired -> {
                    lastExpiredEpochMs = clockMs()
                    sessionToken = null
                    _tokenStatus.value = computeStatus(null)
                }

                CloudAuthResult.Unconfigured,
                is CloudAuthResult.Unavailable,
                is CloudAuthResult.Failed -> {
                    _tokenStatus.value = computeStatus(null)
                }
            }
        }
        return refreshed
    }

    private fun computeStatus(
        token: CloudAuthToken?,
    ): CloudTokenStatus {
        val hasExchanger = backendTokenExchanger != null
        val authReady = !hasExchanger || isBackendAuthReady()
        val expiredTimestamp = lastExpiredEpochMs
        if (token == null) {
            return when {
                hasExchanger && !authReady -> CloudTokenStatus(
                    isConfigured = false,
                    hasActiveToken = false,
                    isExpired = false,
                    expiresAtEpochMs = null,
                    statusSummary = "Firebase sign-in required for Cloud AI.",
                )

                expiredTimestamp != null -> CloudTokenStatus(
                    isConfigured = hasExchanger,
                    hasActiveToken = false,
                    isExpired = true,
                    expiresAtEpochMs = expiredTimestamp,
                    statusSummary = "Session access token expired (cleared from memory).",
                )

                hasExchanger -> CloudTokenStatus(
                    isConfigured = true,
                    hasActiveToken = false,
                    isExpired = false,
                    expiresAtEpochMs = null,
                    statusSummary = "Firebase session ready; ID token fetched on demand.",
                )

                else -> CloudTokenStatus(
                    isConfigured = false,
                    hasActiveToken = false,
                    isExpired = false,
                    expiresAtEpochMs = null,
                    statusSummary = "No session access token loaded in memory.",
                )
            }
        }

        val expired = token.isExpired(clockMs())
        return if (expired) {
            CloudTokenStatus(
                isConfigured = hasExchanger,
                hasActiveToken = false,
                isExpired = true,
                expiresAtEpochMs = token.expiresAtEpochMs,
                statusSummary = "Session access token expired (cleared from memory).",
            )
        } else {
            CloudTokenStatus(
                isConfigured = true,
                hasActiveToken = true,
                isExpired = false,
                expiresAtEpochMs = token.expiresAtEpochMs,
                statusSummary = if (token.expiresAtEpochMs != null) {
                    "Short-lived session token active in RAM (with expiration)."
                } else {
                    "Session token active in RAM only (cleared on app restart)."
                },
            )
        }
    }
}
