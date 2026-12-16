package com.helios.mobile.domain.cloud

import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import java.net.URI
import java.util.Locale

/**
 * Non-secret authentication mode configuration for the cloud proxy endpoint.
 *
 * Notice that actual bearer credentials are never stored inside [CloudEndpointConfig]; short-lived
 * access tokens are acquired at request time through [CloudAccessTokenProvider].
 */
sealed interface CloudAuthConfig {
    data object Unconfigured : CloudAuthConfig

    data class BearerSessionAuth(
        val tokenSourceLabel: String = "In-memory session bearer token",
    ) : CloudAuthConfig
}

/**
 * Result of validating [CloudEndpointConfig] prior to advertising CAHRA availability or opening
 * a network connection.
 */
sealed interface CloudEndpointValidation {
    data class Valid(
        val normalizedBaseUrl: String,
        val chatCompletionsUrl: String,
        val modelId: String,
        val isLoopbackHttp: Boolean,
    ) : CloudEndpointValidation

    data class Invalid(val reason: String) : CloudEndpointValidation
}

/**
 * Structured configuration for HELIOS's OpenAI-compatible backend proxy.
 *
 * Fail-closed defaults: [enabled], [allowCloudProcessing], and [allowUnclassifiedInCloud] all
 * default to `false`, and [authConfig] defaults to [CloudAuthConfig.Unconfigured].
 */
data class CloudEndpointConfig(
    val baseUrl: String = "",
    val modelId: String = "",
    val enabled: Boolean = false,
    val allowCloudProcessing: Boolean = false,
    val allowUnclassifiedInCloud: Boolean = false,
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val streamIdleTimeoutMs: Long = DEFAULT_STREAM_IDLE_TIMEOUT_MS,
    val authConfig: CloudAuthConfig = CloudAuthConfig.Unconfigured,
    val maxContextTokens: Int = DEFAULT_MAX_CONTEXT_TOKENS,
    val supportedComplexities: Set<TaskComplexity> = setOf(
        TaskComplexity.TRIVIAL,
        TaskComplexity.SIMPLE,
        TaskComplexity.COMPLEX,
    ),
    val estimatedLatencyMs: Long = DEFAULT_ESTIMATED_LATENCY_MS,
) {
    /**
     * Validates endpoint URL, timeouts, model ID, policy flags, and auth mode without leaking secrets.
     */
    fun validateForExecution(allowDebugLoopbackHttp: Boolean = false): CloudEndpointValidation {
        if (!enabled) {
            return CloudEndpointValidation.Invalid("Cloud endpoint is disabled in settings.")
        }
        if (!allowCloudProcessing) {
            return CloudEndpointValidation.Invalid("Cloud processing permission is disabled.")
        }
        if (modelId.isBlank()) {
            return CloudEndpointValidation.Invalid("Cloud model identifier is not configured.")
        }
        if (connectTimeoutMs <= 0L || streamIdleTimeoutMs <= 0L) {
            return CloudEndpointValidation.Invalid("Cloud timeouts must be positive.")
        }
        if (maxContextTokens <= 0) {
            return CloudEndpointValidation.Invalid("Cloud maxContextTokens must be positive.")
        }
        if (authConfig is CloudAuthConfig.Unconfigured) {
            return CloudEndpointValidation.Invalid("Cloud authentication is not configured.")
        }

        val trimmedUrl = baseUrl.trim().trimEnd('/')
        if (trimmedUrl.isEmpty()) {
            return CloudEndpointValidation.Invalid("Cloud proxy base URL is not configured.")
        }

        val uri = try {
            URI(trimmedUrl)
        } catch (_: Exception) {
            return CloudEndpointValidation.Invalid("Cloud proxy base URL is malformed.")
        }

        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return CloudEndpointValidation.Invalid("Credentials must not be embedded in the cloud base URL.")
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return CloudEndpointValidation.Invalid("Cloud base URL must not contain query parameters or fragments.")
        }

        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)
        if (host.isNullOrBlank()) {
            return CloudEndpointValidation.Invalid("Cloud proxy base URL must include a valid host.")
        }

        val isLoopbackHost = host == "127.0.0.1" || host == "localhost"
        val isLoopbackHttp = when (scheme) {
            "https" -> false
            "http" -> {
                if (!allowDebugLoopbackHttp || !isLoopbackHost) {
                    return CloudEndpointValidation.Invalid(
                        "HTTPS is required for cloud endpoints (HTTP is permitted only for 127.0.0.1/localhost in debug builds)."
                    )
                }
                true
            }
            else -> return CloudEndpointValidation.Invalid("Cloud proxy base URL must use HTTPS.")
        }

        val endpointUrl = buildChatCompletionsUrl(trimmedUrl, uri.path.orEmpty())
        return CloudEndpointValidation.Valid(
            normalizedBaseUrl = trimmedUrl,
            chatCompletionsUrl = endpointUrl,
            modelId = modelId.trim(),
            isLoopbackHttp = isLoopbackHttp,
        )
    }

    override fun toString(): String =
        "CloudEndpointConfig(baseUrl='$baseUrl', modelId='$modelId', enabled=$enabled, " +
            "allowCloudProcessing=$allowCloudProcessing, allowUnclassifiedInCloud=$allowUnclassifiedInCloud, " +
            "connectTimeoutMs=$connectTimeoutMs, streamIdleTimeoutMs=$streamIdleTimeoutMs, authConfig=$authConfig)"

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_STREAM_IDLE_TIMEOUT_MS = 30_000L
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 120_000L
        const val DEFAULT_MAX_CONTEXT_TOKENS = 32_768
        const val DEFAULT_ESTIMATED_LATENCY_MS = 1_200L

        private const val CHAT_COMPLETIONS_PATH = "/v1/chat/completions"

        private fun buildChatCompletionsUrl(normalizedBaseUrl: String, path: String): String {
            val normalizedPath = path.trimEnd('/')
            return when {
                normalizedPath.endsWith(CHAT_COMPLETIONS_PATH) -> normalizedBaseUrl
                normalizedPath.endsWith("/v1") -> "$normalizedBaseUrl/chat/completions"
                else -> "$normalizedBaseUrl$CHAT_COMPLETIONS_PATH"
            }
        }
    }
}
