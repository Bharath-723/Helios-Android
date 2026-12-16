package com.helios.mobile.data.remote.cloud

/**
 * Structured outcome of parsing an assembled SSE `data` payload delivered by OkHttp `EventSource`.
 *
 * HELIOS delegates low-level SSE frame tokenization (including multi-line `data:` concatenation and
 * `:comment` heartbeats) to OkHttp's `okhttp-sse` `EventSource`, rather than duplicating SSE framing.
 */
sealed interface OpenAiSseEvent {
    data class ContentDelta(
        val text: String,
        val modelId: String?,
        val finishReason: String? = null,
    ) : OpenAiSseEvent

    data object Done : OpenAiSseEvent

    data object Ignore : OpenAiSseEvent

    data class ServerError(
        val message: String,
        val code: String? = null,
        val type: String? = null,
    ) : OpenAiSseEvent

    data class ModelMismatch(
        val expectedModelId: String,
        val actualModelId: String,
    ) : OpenAiSseEvent

    data class InvalidPayload(val reason: String) : OpenAiSseEvent
}

/**
 * Provider-independent OpenAI-compatible SSE payload interpreter invoked on every `EventSource` event.
 */
class OpenAiSseDataParser {

    fun parseEventData(
        rawData: String,
        expectedModelId: String,
    ): OpenAiSseEvent {
        val trimmed = rawData.trim()
        if (trimmed.isEmpty()) {
            return OpenAiSseEvent.Ignore
        }
        if (trimmed == DONE_SENTINEL) {
            return OpenAiSseEvent.Done
        }

        val root = try {
            OpenAiJsonCodec.parseObject(trimmed)
        } catch (parseError: OpenAiJsonCodec.JsonParseException) {
            return OpenAiSseEvent.InvalidPayload(
                "Malformed JSON event payload from cloud proxy: ${parseError.message ?: "parse error"}"
            )
        }

        val errorValue = root["error"]
        if (errorValue != null && errorValue !is OpenAiJsonCodec.JsonValue.Null) {
            return parseServerError(errorValue)
        }

        val returnedModel = root.stringOrNull("model")?.takeIf { it.isNotBlank() }
        if (returnedModel != null && returnedModel != expectedModelId) {
            return OpenAiSseEvent.ModelMismatch(
                expectedModelId = expectedModelId,
                actualModelId = returnedModel,
            )
        }

        val choicesField = root["choices"]
            ?: return OpenAiSseEvent.Ignore
        if (choicesField is OpenAiJsonCodec.JsonValue.Null) {
            return OpenAiSseEvent.Ignore
        }
        val choices = choicesField as? OpenAiJsonCodec.JsonValue.Arr
            ?: return OpenAiSseEvent.InvalidPayload("Cloud response field 'choices' must be an array.")

        // Usage-only trailing chunks or metadata frames legitimately carry choices = [].
        if (choices.items.isEmpty()) {
            return OpenAiSseEvent.Ignore
        }

        val firstChoice = choices.items.first() as? OpenAiJsonCodec.JsonValue.Obj
            ?: return OpenAiSseEvent.InvalidPayload("Cloud response 'choices[0]' must be a JSON object.")

        val finishReason = firstChoice.stringOrNull("finish_reason")
        val deltaField = firstChoice["delta"]
        if (deltaField == null || deltaField is OpenAiJsonCodec.JsonValue.Null) {
            return OpenAiSseEvent.Ignore
        }
        val delta = deltaField as? OpenAiJsonCodec.JsonValue.Obj
            ?: return OpenAiSseEvent.InvalidPayload("Cloud response 'choices[0].delta' must be a JSON object.")

        // Never trim token deltas: single spaces/newlines preserve exact word spacing across chunks.
        val content = delta.stringOrNull("content")
        if (content.isNullOrEmpty()) {
            return OpenAiSseEvent.Ignore
        }

        return OpenAiSseEvent.ContentDelta(
            text = content,
            modelId = returnedModel,
            finishReason = finishReason,
        )
    }

    /**
     * Extracts a non-secret summary message from HTTP non-2xx JSON error bodies when present.
     */
    fun parseHttpErrorBody(rawBody: String?): String? {
        if (rawBody.isNullOrBlank()) return null
        val root = runCatching { OpenAiJsonCodec.parseObject(rawBody.trim()) }.getOrNull() ?: return null
        val errorValue = root["error"] ?: return null
        if (errorValue is OpenAiJsonCodec.JsonValue.Null) return null
        return parseServerError(errorValue).message
    }

    private fun parseServerError(errorValue: OpenAiJsonCodec.JsonValue): OpenAiSseEvent.ServerError {
        return when (errorValue) {
            is OpenAiJsonCodec.JsonValue.Str -> OpenAiSseEvent.ServerError(
                message = errorValue.value.ifBlank { "Cloud server returned an error." }
            )

            is OpenAiJsonCodec.JsonValue.Obj -> {
                val message = errorValue.stringOrNull("message")?.takeIf { it.isNotBlank() }
                    ?: "Cloud server reported an unspecified error."
                val code = when (val c = errorValue["code"]) {
                    is OpenAiJsonCodec.JsonValue.Str -> c.value
                    is OpenAiJsonCodec.JsonValue.Num -> c.raw
                    else -> null
                }
                val type = errorValue.stringOrNull("type")
                OpenAiSseEvent.ServerError(message = message, code = code, type = type)
            }

            else -> OpenAiSseEvent.ServerError(message = "Cloud server returned an error payload.")
        }
    }

    private companion object {
        const val DONE_SENTINEL = "[DONE]"
    }
}
