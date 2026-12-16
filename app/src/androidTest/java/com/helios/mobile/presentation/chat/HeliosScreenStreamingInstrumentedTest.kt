package com.helios.mobile.presentation.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.helios.mobile.MainActivity
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.ui.theme.HeliosTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HeliosScreenStreamingInstrumentedTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun streamingBubbleDisplaysIncrementallyAndNeverDuplicatesPersistedAssistantMessage() {
        val sharedAssistantId = "assistant-msg-123"
        val userMessage = ChatMessage(
            id = "user-msg-1",
            text = "Explain gravity",
            role = MessageRole.USER,
            createdAt = 1L,
        )
        val activeStreaming = StreamingResponseState(
            requestId = "req-1",
            assistantMessageId = sharedAssistantId,
            text = "Gravity is a fundamental interaction",
            status = StreamingStatus.STREAMING,
            route = ExecutionRoute.LOCAL_MODEL,
            modelId = "gemma3-1b-it-int4",
        )

        var currentState by mutableStateOf(
            ChatUiState(
                messages = listOf(userMessage),
                isProcessing = true,
                streamingResponse = activeStreaming,
            )
        )

        composeTestRule.setContent {
            HeliosTheme {
                HeliosScreen(
                    uiState = currentState,
                    draftMessage = "",
                    onDraftMessageChange = {},
                    onSendMessage = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Gravity is a fundamental interaction").assertIsDisplayed()
        composeTestRule.onNodeWithText("Generating (gemma3-1b-it-int4)...").assertIsDisplayed()

        // Even if Room already contains the same assistantMessageId alongside streaming state,
        // only ONE bubble may render in LazyColumn.
        val persistedAssistant = ChatMessage(
            id = sharedAssistantId,
            text = "Gravity is a fundamental interaction.",
            role = MessageRole.ASSISTANT,
            createdAt = 2L,
        )
        composeTestRule.runOnIdle {
            currentState = ChatUiState(
                messages = listOf(userMessage, persistedAssistant),
                isProcessing = false,
                streamingResponse = activeStreaming.copy(text = "Gravity is a fundamental interaction."),
            )
        }

        // Compose keeps only the persisted bubble once persisted message ID matches.
        composeTestRule.onAllNodesWithText("Generating (gemma3-1b-it-int4)...").assertCountEquals(0)
        composeTestRule.onNodeWithText("Gravity is a fundamental interaction.").assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
class MainActivityRecreationInstrumentedTest {

    @get:Rule
    val activityRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityRecreatesCleanlyWithoutCrashingOrLosingHeader() {
        val subtitle = "Hybrid Extensible Language Intelligence Operating System"
        activityRule.onNodeWithText(subtitle).assertIsDisplayed()

        activityRule.activityRule.scenario.recreate()

        activityRule.onNodeWithText(subtitle).assertIsDisplayed()
    }
}
