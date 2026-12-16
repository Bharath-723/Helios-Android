package com.helios.mobile.data.remote.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiSseParserTest {

    private val parser = OpenAiSseDataParser()

    @Test
    fun `encodeChatCompletionRequest serializes typed payload escaping special characters safely`() {
        val request = OpenAiChatCompletionRequest(
            model = "proxy-gemma-3",
            messages = listOf(
                OpenAiChatMessage(
                    role = OpenAiChatRole.USER,
                    content = "Line 1\n\"Quoted\" \\ backslash",
                )
            ),
            stream = true,
            temperature = 0.25,
            maxTokens = 512,
            metadata = mapOf("client_request_id" to "req-42"),
        )

        val json = OpenAiJsonCodec.encodeChatCompletionRequest(request)
        val decoded = OpenAiJsonCodec.parseObject(json)

        assertEquals("proxy-gemma-3", decoded.stringOrNull("model"))
        assertEquals(OpenAiJsonCodec.JsonValue.Bool(true), decoded["stream"])
        val messages = decoded.arrOrNull("messages")!!
        val firstMessage = messages.items.single() as OpenAiJsonCodec.JsonValue.Obj
        assertEquals("user", firstMessage.stringOrNull("role"))
        assertEquals("Line 1\n\"Quoted\" \\ backslash", firstMessage.stringOrNull("content"))
        val meta = decoded.objOrNull("metadata")!!
        assertEquals("req-42", meta.stringOrNull("client_request_id"))
    }

    @Test
    fun `parseEventData extracts delta content preserves whitespace and honors DONE`() {
        val modelId = "proxy-model"
        val first = parser.parseEventData(
            """{"id":"1","model":"proxy-model","choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":null}]}""",
            expectedModelId = modelId,
        ) as OpenAiSseEvent.ContentDelta
        assertEquals("Hello", first.text)

        val spaceChunk = parser.parseEventData(
            """{"id":"1","model":"proxy-model","choices":[{"index":0,"delta":{"content":" "}}]}""",
            expectedModelId = modelId,
        ) as OpenAiSseEvent.ContentDelta
        assertEquals(" ", spaceChunk.text)

        val multiLineJson = """
            {
              "model": "proxy-model",
              "choices": [
                {
                  "delta": {
                    "content": "world!"
                  }
                }
              ]
            }
        """.trimIndent()
        val third = parser.parseEventData(multiLineJson, expectedModelId = modelId)
            as OpenAiSseEvent.ContentDelta
        assertEquals("world!", third.text)

        assertEquals(OpenAiSseEvent.Done, parser.parseEventData(" [DONE] ", expectedModelId = modelId))
    }

    @Test
    fun `parseEventData ignores empty choices usage frames empty deltas and role-only deltas`() {
        val modelId = "proxy-model"

        // Empty choices usage frame (common at end of OpenAI-compatible streams).
        assertEquals(
            OpenAiSseEvent.Ignore,
            parser.parseEventData(
                """{"id":"chunk-end","model":"proxy-model","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":20}}""",
                expectedModelId = modelId,
            ),
        )

        // Role-only opening chunk with empty delta content.
        assertEquals(
            OpenAiSseEvent.Ignore,
            parser.parseEventData(
                """{"choices":[{"delta":{"role":"assistant","content":""}}]}""",
                expectedModelId = modelId,
            ),
        )

        // Null content finish chunk.
        assertEquals(
            OpenAiSseEvent.Ignore,
            parser.parseEventData(
                """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                expectedModelId = modelId,
            ),
        )
    }

    @Test
    fun `parseEventData handles server error invalid json and model mismatch safely`() {
        val errEvent = parser.parseEventData(
            """{"error":{"message":"Upstream overload","type":"server_error","code":503}}""",
            expectedModelId = "proxy-model",
        ) as OpenAiSseEvent.ServerError
        assertEquals("Upstream overload", errEvent.message)
        assertEquals("503", errEvent.code)
        assertEquals("server_error", errEvent.type)

        val malformed = parser.parseEventData(
            """{"choices":[{"delta":{"content":""",
            expectedModelId = "proxy-model",
        )
        assertTrue(malformed is OpenAiSseEvent.InvalidPayload)

        val mismatch = parser.parseEventData(
            """{"model":"other-model","choices":[{"delta":{"content":"hi"}}]}""",
            expectedModelId = "proxy-model",
        ) as OpenAiSseEvent.ModelMismatch
        assertEquals("proxy-model", mismatch.expectedModelId)
        assertEquals("other-model", mismatch.actualModelId)
    }
}
