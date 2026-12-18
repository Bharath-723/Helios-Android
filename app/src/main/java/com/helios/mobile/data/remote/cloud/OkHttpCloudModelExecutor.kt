package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.cloud.CloudAccessTokenProvider
import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudEndpointValidation
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/**
 * Production [CloudModelExecutor] powered by a shared singleton [OkHttpClient] and OkHttp
 * `EventSource` SSE streaming against an OpenAI-compatible `POST /v1/chat/completions` proxy.
 *
 * Security & correctness invariants:
 * - Reports [ModelAvailability.Unavailable] until config validation passes and auth is ready.
 * - Transmits only the authorized request prompt (never entire persisted Room history).
 * - Never logs bearer authorization headers, tokens, prompts, or generated text.
 * - Retries at most [maxRetries] times exclusively BEFORE any token chunk is emitted; never
 *   retries partially streamed responses to avoid duplicate/corrupted outputs.
 * - Rejects unexpected EOF without `[DONE]`, invalid JSON, empty output, and model mismatches.
 */
class OkHttpCloudModelExecutor(
    private val baseClient: OkHttpClient,
    private val configStore: CloudConfigStore,
    private val tokenProvider: CloudAccessTokenProvider,
    private val sseParser: OpenAiSseDataParser = OpenAiSseDataParser(),
    private val allowDebugLoopbackHttp: Boolean = false,
    private val includeMetadataInBody: Boolean = false,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val initialRetryDelayMs: Long = DEFAULT_INITIAL_RETRY_DELAY_MS,
    private val maxRetryDelayMs: Long = DEFAULT_MAX_RETRY_DELAY_MS,
    private val delayProvider: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val telemetryLogger: (String) -> Unit = {},
) : CloudModelExecutor {

    override fun availability(): ModelAvailability {
        val config = configStore.currentConfig()
        val validation = config.validateForExecution(allowDebugLoopbackHttp = allowDebugLoopbackHttp)
        if (validation is CloudEndpointValidation.Invalid) {
            return ModelAvailability.Unavailable(validation.reason)
        }

        val tokenStatus = tokenProvider.currentStatus()
        if (tokenStatus.isExpired) {
            return ModelAvailability.Unavailable(tokenStatus.statusSummary)
        }
        if (!tokenStatus.isConfigured) {
            return ModelAvailability.Unavailable(tokenStatus.statusSummary)
        }

        val valid = validation as CloudEndpointValidation.Valid
        return ModelAvailability.Available(
            modelId = valid.modelId,
            capability = ModelCapability(
                supportedComplexities = config.supportedComplexities,
                maxContextTokens = config.maxContextTokens,
                supportsToolGuidance = false,
            ),
            estimatedLatencyMs = config.estimatedLatencyMs,
        )
    }

    override suspend fun execute(request: AgentRequest): ModelExecutionResult {
        var terminalResult: ModelExecutionResult? = null
        executeStream(request).collect { event ->
            when (event) {
                is ModelStreamEvent.TokenChunk -> Unit
                is ModelStreamEvent.Completed -> terminalResult = event.result
                is ModelStreamEvent.Failure -> terminalResult = event.result
            }
        }
        return terminalResult ?: ModelExecutionResult.Failure(
            requestId = request.id,
            modelId = configStore.currentConfig().modelId.takeIf { it.isNotBlank() },
            reason = "Cloud stream ended without completion or failure result.",
        )
    }

    override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
        val trimmedPrompt = request.rawText.trim()
        if (trimmedPrompt.isEmpty()) {
            emit(
                ModelStreamEvent.Failure(
                    ModelExecutionResult.Failure(
                        requestId = request.id,
                        modelId = null,
                        reason = "Cloud request prompt cannot be blank.",
                    )
                )
            )
            return@flow
        }

        val config = configStore.currentConfig()
        val validation = config.validateForExecution(allowDebugLoopbackHttp = allowDebugLoopbackHttp)
        if (validation is CloudEndpointValidation.Invalid) {
            emit(
                ModelStreamEvent.Failure(
                    ModelExecutionResult.Failure(
                        requestId = request.id,
                        modelId = config.modelId.takeIf { it.isNotBlank() },
                        reason = validation.reason,
                    )
                )
            )
            return@flow
        }
        val valid = validation as CloudEndpointValidation.Valid
        val expectedModelId = valid.modelId

        val initialAuth = acquireAuthorizedToken(request.id, expectedModelId)
        if (initialAuth is TokenCheck.Failed) {
            emit(ModelStreamEvent.Failure(initialAuth.failure))
            return@flow
        }

        // Share connection/thread pool via newBuilder(); disable OkHttp implicit retries so our
        // pre-stream boundary strictly guarantees zero retries after partial chunks.
        val streamClient = baseClient.newBuilder()
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(config.streamIdleTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
        val eventSourceFactory = EventSources.createFactory(streamClient)

        val payloadJson = OpenAiJsonCodec.encodeChatCompletionRequest(
            OpenAiChatCompletionRequest(
                model = expectedModelId,
                messages = listOf(OpenAiChatMessage(OpenAiChatRole.USER, trimmedPrompt)),
                stream = true,
                metadata = if (includeMetadataInBody) {
                    mapOf("client_request_id" to request.id)
                } else {
                    emptyMap()
                },
            )
        )

        var currentToken = (initialAuth as TokenCheck.Authorized).tokenValue
        val accumulatedOutput = StringBuilder()
        var emittedChunks = 0
        var firstTokenNs: Long? = null
        val startNs = nanoClock()
        var usedUnauthorizedForceRefresh = false
        var attempt = 0
        val maxAttemptCount = maxRetries.coerceAtLeast(0) + 1

        while (attempt < maxAttemptCount) {
            val httpRequest = Request.Builder()
                .url(valid.chatCompletionsUrl)
                .header("Accept", SSE_MEDIA_TYPE)
                .header("Authorization", "Bearer $currentToken")
                .header("X-Request-Id", request.id)
                .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            var sawDone = false
            var attemptError: StreamStep.Error? = null

            openSseEventStream(
                eventSourceFactory = eventSourceFactory,
                httpRequest = httpRequest,
                expectedModelId = expectedModelId,
                secretTokenToRedact = currentToken,
            ).collect { step ->
                when (step) {
                    is StreamStep.Chunk -> {
                        if (firstTokenNs == null) {
                            firstTokenNs = nanoClock()
                        }
                        emittedChunks++
                        accumulatedOutput.append(step.text)
                        emit(
                            ModelStreamEvent.TokenChunk(
                                requestId = request.id,
                                modelId = expectedModelId,
                                text = step.text,
                            )
                        )
                    }

                    StreamStep.Done -> {
                        sawDone = true
                    }

                    is StreamStep.Error -> {
                        attemptError = step
                    }
                }
            }

            if (sawDone && attemptError == null) {
                val finalOutput = accumulatedOutput.toString()
                if (finalOutput.isBlank()) {
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(
                                requestId = request.id,
                                modelId = expectedModelId,
                                reason = "Cloud model '$expectedModelId' returned empty content.",
                            )
                        )
                    )
                    return@flow
                }

                val endNs = nanoClock()
                val totalMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(0L)
                val ttftMs = firstTokenNs?.let { ((it - startNs) / 1_000_000L).coerceAtLeast(0L) }
                telemetryLogger(
                    "event=cloud_sse_complete requestId=${request.id} model=$expectedModelId " +
                        "ttftMs=$ttftMs totalMs=$totalMs streamedChunks=$emittedChunks attempts=${attempt + 1}"
                )
                emit(
                    ModelStreamEvent.Completed(
                        ModelExecutionResult.Success(
                            requestId = request.id,
                            modelId = expectedModelId,
                            output = finalOutput,
                        )
                    )
                )
                return@flow
            }

            val error = attemptError ?: StreamStep.Error(
                reason = "Cloud stream terminated unexpectedly without [DONE] marker.",
                retryablePreStream = true,
            )

            // Single pre-stream forced-refresh retry if HTTP 401 rejected a cached token.
            if (error.isUnauthorizedPreStream &&
                emittedChunks == 0 &&
                !usedUnauthorizedForceRefresh
            ) {
                val refreshed = forceRefreshAuthorizedToken(request.id, expectedModelId)
                if (refreshed != null) {
                    usedUnauthorizedForceRefresh = true
                    when (refreshed) {
                        is TokenCheck.Authorized -> {
                            currentToken = refreshed.tokenValue
                            continue
                        }
                        is TokenCheck.Failed -> {
                            emit(ModelStreamEvent.Failure(refreshed.failure))
                            return@flow
                        }
                    }
                }
            }

            // Critical streaming invariant: never retry once any content has already reached UI/callers.
            val canRetry = emittedChunks == 0 &&
                error.retryablePreStream &&
                attempt < maxRetries.coerceAtLeast(0)

            if (!canRetry) {
                telemetryLogger(
                    "event=cloud_sse_failed requestId=${request.id} model=$expectedModelId " +
                        "emittedChunks=$emittedChunks attempts=${attempt + 1}"
                )
                emit(
                    ModelStreamEvent.Failure(
                        ModelExecutionResult.Failure(
                            requestId = request.id,
                            modelId = expectedModelId,
                            reason = error.reason,
                            isTimeout = error.isTimeout,
                        )
                    )
                )
                return@flow
            }

            val waitMs = computeRetryDelayMs(attempt = attempt, retryAfterMs = error.retryAfterMs)
            if (waitMs > 0L) {
                delayProvider(waitMs)
            }

            when (val reacquired = acquireAuthorizedToken(request.id, expectedModelId)) {
                is TokenCheck.Authorized -> currentToken = reacquired.tokenValue
                is TokenCheck.Failed -> {
                    emit(ModelStreamEvent.Failure(reacquired.failure))
                    return@flow
                }
            }
            attempt++
        }
    }.flowOn(ioDispatcher)

    private fun openSseEventStream(
        eventSourceFactory: EventSource.Factory,
        httpRequest: Request,
        expectedModelId: String,
        secretTokenToRedact: String,
    ): Flow<StreamStep> = callbackFlow {
        val completedStream = AtomicBoolean(false)
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                if (completedStream.get()) return
                when (val parsed = sseParser.parseEventData(data, expectedModelId)) {
                    OpenAiSseEvent.Ignore -> Unit

                    is OpenAiSseEvent.ContentDelta -> {
                        trySend(StreamStep.Chunk(parsed.text))
                    }

                    OpenAiSseEvent.Done -> {
                        if (completedStream.compareAndSet(false, true)) {
                            trySend(StreamStep.Done)
                            close()
                        }
                    }

                    is OpenAiSseEvent.ServerError -> {
                        if (completedStream.compareAndSet(false, true)) {
                            trySend(
                                StreamStep.Error(
                                    reason = parsed.message,
                                    retryablePreStream = false,
                                )
                            )
                            close()
                        }
                    }

                    is OpenAiSseEvent.ModelMismatch -> {
                        if (completedStream.compareAndSet(false, true)) {
                            trySend(
                                StreamStep.Error(
                                    reason = "Returned model ID '${parsed.actualModelId}' does not match configured '${parsed.expectedModelId}'.",
                                    retryablePreStream = false,
                                )
                            )
                            close()
                        }
                    }

                    is OpenAiSseEvent.InvalidPayload -> {
                        if (completedStream.compareAndSet(false, true)) {
                            trySend(
                                StreamStep.Error(
                                    reason = parsed.reason,
                                    retryablePreStream = false,
                                )
                            )
                            close()
                        }
                    }
                }
            }

            override fun onClosed(eventSource: EventSource) {
                if (completedStream.compareAndSet(false, true)) {
                    trySend(
                        StreamStep.Error(
                            reason = "Cloud stream terminated unexpectedly without [DONE] marker.",
                            retryablePreStream = true,
                        )
                    )
                    close()
                }
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?,
            ) {
                if (completedStream.compareAndSet(false, true)) {
                    trySend(mapHttpOrNetworkFailure(t, response, secretTokenToRedact))
                    close()
                }
            }
        }

        val eventSource = eventSourceFactory.newEventSource(httpRequest, listener)
        awaitClose {
            eventSource.cancel()
        }
    }.buffer(Channel.UNLIMITED)

    private fun mapHttpOrNetworkFailure(
        t: Throwable?,
        response: Response?,
        secretTokenToRedact: String,
    ): StreamStep.Error {
        if (response != null && !response.isSuccessful) {
            val code = response.code
            val retryAfterMs = parseRetryAfterMs(response.header("Retry-After"))
            val rawDetail = runCatching {
                val rawBody = response.peekBody(8_192L).string()
                sseParser.parseHttpErrorBody(rawBody)
            }.getOrNull()
            val sanitizedDetail = rawDetail?.let { detail ->
                sanitizeErrorDetail(detail, secretTokenToRedact)
            }
            val detailSuffix = sanitizedDetail?.let { ": $it" }.orEmpty()

            return when (code) {
                401 -> StreamStep.Error(
                    reason = "Cloud authentication failed (HTTP 401 Unauthorized)$detailSuffix.",
                    retryablePreStream = false,
                    isUnauthorizedPreStream = true,
                )

                403 -> StreamStep.Error(
                    reason = "Cloud access forbidden (HTTP 403 Forbidden)$detailSuffix.",
                    retryablePreStream = false,
                )

                429 -> StreamStep.Error(
                    reason = "Cloud rate limit exceeded (HTTP 429)$detailSuffix.",
                    retryablePreStream = true,
                    retryAfterMs = retryAfterMs,
                )

                400, 404, 422 -> StreamStep.Error(
                    reason = "Cloud request rejected (HTTP $code)$detailSuffix.",
                    retryablePreStream = false,
                )

                408, in 500..599 -> StreamStep.Error(
                    reason = "Cloud server error (HTTP $code)$detailSuffix.",
                    retryablePreStream = true,
                    retryAfterMs = retryAfterMs,
                    isTimeout = code == 408 || code == 504,
                )

                else -> StreamStep.Error(
                    reason = "Cloud HTTP error ($code)$detailSuffix.",
                    retryablePreStream = false,
                )
            }
        }

        return when {
            t is SocketTimeoutException ||
                (t is InterruptedIOException && t.message?.contains("timeout", ignoreCase = true) == true) ->
                StreamStep.Error(
                    reason = "Cloud connection or stream idle timeout: ${sanitizeErrorDetail(t.message ?: "timed out", secretTokenToRedact)}.",
                    retryablePreStream = true,
                    isTimeout = true,
                )

            t is IOException -> StreamStep.Error(
                reason = "Cloud connection interrupted: ${sanitizeErrorDetail(t.message ?: "network I/O failure", secretTokenToRedact)}.",
                retryablePreStream = true,
            )

            else -> StreamStep.Error(
                reason = t?.message?.takeIf { it.isNotBlank() }
                    ?.let { sanitizeErrorDetail(it, secretTokenToRedact) }
                    ?: "Cloud SSE inference failed unexpectedly.",
                retryablePreStream = false,
            )
        }
    }

    private fun sanitizeErrorDetail(detail: String, secretToken: String): String {
        val redacted = if (secretToken.isNotBlank()) {
            detail.replace(secretToken, "[REDACTED]")
        } else {
            detail
        }
        return redacted.take(MAX_ERROR_DETAIL_CHARS)
    }

    private suspend fun acquireAuthorizedToken(requestId: String, expectedModelId: String): TokenCheck =
        mapAuthResult(requestId, expectedModelId) { tokenProvider.acquireAccessToken(requestId) }

    private suspend fun forceRefreshAuthorizedToken(requestId: String, expectedModelId: String): TokenCheck? {
        return try {
            val result = tokenProvider.forceRefreshAccessToken(requestId) ?: return null
            mapAuthResult(requestId, expectedModelId) { result }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            TokenCheck.Failed(
                ModelExecutionResult.Failure(
                    requestId = requestId,
                    modelId = expectedModelId,
                    reason = error.message?.takeIf { it.isNotBlank() }
                        ?: "Failed to refresh cloud authorization token.",
                )
            )
        }
    }

    private suspend inline fun mapAuthResult(
        requestId: String,
        expectedModelId: String,
        block: () -> CloudAuthResult,
    ): TokenCheck {
        return try {
            when (val result = block()) {
                is CloudAuthResult.Authorized -> TokenCheck.Authorized(result.token.accessToken)
                CloudAuthResult.Unconfigured -> TokenCheck.Failed(
                    ModelExecutionResult.Failure(
                        requestId = requestId,
                        modelId = expectedModelId,
                        reason = "Cloud access token is not loaded.",
                    )
                )

                is CloudAuthResult.Expired -> TokenCheck.Failed(
                    ModelExecutionResult.Failure(
                        requestId = requestId,
                        modelId = expectedModelId,
                        reason = result.reason,
                    )
                )

                is CloudAuthResult.Unavailable -> TokenCheck.Failed(
                    ModelExecutionResult.Failure(
                        requestId = requestId,
                        modelId = expectedModelId,
                        reason = result.reason,
                    )
                )

                is CloudAuthResult.Failed -> TokenCheck.Failed(
                    ModelExecutionResult.Failure(
                        requestId = requestId,
                        modelId = expectedModelId,
                        reason = result.reason,
                    )
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            TokenCheck.Failed(
                ModelExecutionResult.Failure(
                    requestId = requestId,
                    modelId = expectedModelId,
                    reason = error.message?.takeIf { it.isNotBlank() }
                        ?: "Failed to acquire cloud authorization token.",
                )
            )
        }
    }

    private fun parseRetryAfterMs(headerValue: String?): Long? {
        val seconds = headerValue?.trim()?.toLongOrNull() ?: return null
        if (seconds < 0L) return null
        return (seconds * 1_000L).coerceAtMost(maxRetryDelayMs)
    }

    private fun computeRetryDelayMs(attempt: Int, retryAfterMs: Long?): Long {
        if (retryAfterMs != null) {
            return retryAfterMs.coerceIn(0L, maxRetryDelayMs)
        }
        val exponential = initialRetryDelayMs shl attempt.coerceAtMost(6)
        return exponential.coerceIn(0L, maxRetryDelayMs)
    }

    private sealed interface TokenCheck {
        data class Authorized(val tokenValue: String) : TokenCheck
        data class Failed(val failure: ModelExecutionResult.Failure) : TokenCheck
    }

    private sealed interface StreamStep {
        data class Chunk(val text: String) : StreamStep
        data object Done : StreamStep
        data class Error(
            val reason: String,
            val retryablePreStream: Boolean,
            val retryAfterMs: Long? = null,
            val isUnauthorizedPreStream: Boolean = false,
            val isTimeout: Boolean = false,
        ) : StreamStep
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 2
        const val DEFAULT_INITIAL_RETRY_DELAY_MS = 250L
        const val DEFAULT_MAX_RETRY_DELAY_MS = 5_000L

        private const val MAX_ERROR_DETAIL_CHARS = 240
        private const val SSE_MEDIA_TYPE = "text/event-stream"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
