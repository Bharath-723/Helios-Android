package com.helios.mobile.presentation.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.cloud.CloudTokenStatus
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.presentation.auth.AuthStatusChip
import com.helios.mobile.presentation.cloud.CloudStatusChip
import com.helios.mobile.presentation.model.LocalModelStatusChip
import com.helios.mobile.ui.theme.HeliosTheme

/**
 * Stateless chat screen displaying the HELIOS header, user/assistant messages,
 * live orchestration progress, unsupported/failure status banners, and input bar.
 */
@Composable
fun HeliosScreen(
    uiState: ChatUiState,
    draftMessage: String,
    onDraftMessageChange: (String) -> Unit,
    onSendMessage: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryFailedMessage: (String) -> Unit = {},
    onRestoreFailedMessage: (ChatMessage) -> Unit = {},
    onDismissFailedMessage: (String) -> Unit = {},
    onDismissStorageError: () -> Unit = {},
    onDismissAgentStatus: () -> Unit = {},
    localModelStatus: LocalModelStatus? = null,
    localRuntimeState: LocalRuntimeState = LocalRuntimeState.Unloaded,
    onOpenModelManager: () -> Unit = {},
    cloudConfig: CloudEndpointConfig? = null,
    cloudTokenStatus: CloudTokenStatus = CloudTokenStatus(),
    allowDebugLoopbackHttp: Boolean = false,
    onOpenCloudSettings: () -> Unit = {},
    authState: AuthState? = null,
    onOpenAuthDialog: () -> Unit = {},
    onCancelProcessing: () -> Unit = {},
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val streaming = uiState.streamingResponse

    var wasFollowingBottom by remember { mutableStateOf(true) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    LaunchedEffect(listState) {
        var wasUserScrolling = false
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
            Triple(
                listState.isScrollInProgress,
                isProgrammaticScroll,
                ScrollViewportSnapshot(
                    canScrollForward = listState.canScrollForward,
                    totalItemsCount = layoutInfo.totalItemsCount,
                    lastVisibleIndex = lastVisible?.index,
                    lastVisibleBottomOffset = lastVisible?.let { it.offset + it.size },
                    viewportEndOffset = layoutInfo.viewportEndOffset,
                ),
            )
        }.collect { (inProgress, programmatic, viewport) ->
            // Capture near-bottom state only from user interaction so layout expansion never flips it.
            if (programmatic) {
                wasUserScrolling = false
            } else if (inProgress) {
                wasUserScrolling = true
                wasFollowingBottom = isViewportNearBottom(viewport)
            } else if (wasUserScrolling) {
                wasUserScrolling = false
                wasFollowingBottom = isViewportNearBottom(viewport)
            }
        }
    }

    LaunchedEffect(uiState.storageError) {
        val error = uiState.storageError
        if (error != null) {
            snackbarHostState.showSnackbar(error)
            onDismissStorageError()
        }
    }

    val totalListItems =
        (if (uiState.messages.isEmpty() && streaming == null) 1 else 0) +
            uiState.messages.size +
            (if (streaming != null) 1 else 0) +
            1 // bottom_anchor

    LaunchedEffect(
        uiState.isLoading,
        uiState.messages.size,
        streaming?.assistantMessageId,
        streaming?.text?.length,
        streaming?.status,
    ) {
        if (!uiState.isLoading && wasFollowingBottom && totalListItems > 1) {
            isProgrammaticScroll = true
            try {
                listState.scrollToItem(totalListItems - 1)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            HeliosHeader(
                localModelStatus = localModelStatus,
                localRuntimeState = localRuntimeState,
                onOpenModelManager = onOpenModelManager,
                cloudConfig = cloudConfig,
                cloudTokenStatus = cloudTokenStatus,
                allowDebugLoopbackHttp = allowDebugLoopbackHttp,
                onOpenCloudSettings = onOpenCloudSettings,
                authState = authState,
                onOpenAuthDialog = onOpenAuthDialog,
            )

            uiState.lastRoutingMetadata?.let { metadata ->
                Spacer(modifier = Modifier.height(8.dp))
                RoutingTransparencyBar(metadata = metadata)
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (uiState.isLoading) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (uiState.messages.isEmpty() && streaming == null) {
                        item(key = "welcome") {
                            WelcomeCard()
                        }
                    }

                    items(
                        items = uiState.messages,
                        key = { it.id }
                    ) { chatMessage ->
                        ChatMessageCard(message = chatMessage)
                    }

                    if (streaming != null && uiState.messages.none { it.id == streaming.assistantMessageId }) {
                        item(key = "streaming_${streaming.assistantMessageId}") {
                            StreamingAssistantBubble(streaming = streaming)
                        }
                    }

                    item(key = "bottom_anchor") {
                        Spacer(modifier = Modifier.height(1.dp))
                    }
                }
            }

            uiState.agentStatus?.let { status ->
                Spacer(modifier = Modifier.height(8.dp))
                AgentStatusBanner(
                    status = status,
                    onDismiss = onDismissAgentStatus,
                    onCancelProcessing = onCancelProcessing,
                )
            }

            if (uiState.failedMessages.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.failedMessages.forEach { failedMessage ->
                        FailedMessageBanner(
                            message = failedMessage,
                            onRetry = { onRetryFailedMessage(failedMessage.id) },
                            onRestore = { onRestoreFailedMessage(failedMessage) },
                            onDismiss = { onDismissFailedMessage(failedMessage.id) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            MessageInputBar(
                draftMessage = draftMessage,
                isProcessing = uiState.isProcessing,
                validationError = uiState.validationError,
                onDraftMessageChange = onDraftMessageChange,
                onSendMessage = onSendMessage
            )
        }
    }
}

@Composable
private fun HeliosHeader(
    localModelStatus: LocalModelStatus? = null,
    localRuntimeState: LocalRuntimeState = LocalRuntimeState.Unloaded,
    onOpenModelManager: () -> Unit = {},
    cloudConfig: CloudEndpointConfig? = null,
    cloudTokenStatus: CloudTokenStatus = CloudTokenStatus(),
    allowDebugLoopbackHttp: Boolean = false,
    onOpenCloudSettings: () -> Unit = {},
    authState: AuthState? = null,
    onOpenAuthDialog: () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "HELIOS",
                style = MaterialTheme.typography.headlineMedium
            )
            Text(
                text = "Hybrid Extensible Language Intelligence Operating System",
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (localModelStatus != null || cloudConfig != null || authState != null) {
            Column(
                modifier = Modifier.padding(start = 8.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (authState != null) {
                    AuthStatusChip(
                        authState = authState,
                        onClick = onOpenAuthDialog,
                    )
                }
                if (localModelStatus != null) {
                    LocalModelStatusChip(
                        status = localModelStatus,
                        runtimeState = localRuntimeState,
                        onClick = onOpenModelManager,
                    )
                }
                if (cloudConfig != null) {
                    CloudStatusChip(
                        config = cloudConfig,
                        tokenStatus = cloudTokenStatus,
                        allowDebugLoopbackHttp = allowDebugLoopbackHttp,
                        onClick = onOpenCloudSettings,
                    )
                }
            }
        }
    }
}

@Composable
private fun RoutingTransparencyBar(metadata: RoutingMetadata) {
    val decision = metadata.decision
    val executorSuffix = metadata.actualExecutorId?.let { " • $it" } ?: ""
    val fallbackTag = if (metadata.fallbackOccurred) " • fallback" else ""
    val summary =
        "CAHRA: ${metadata.actualRoute.name}$executorSuffix$fallbackTag (${decision.primaryReason.name})"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small
    ) {
        Text(
            text = summary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun WelcomeCard() {
    Card(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "How can I help?",
                style = MaterialTheme.typography.headlineSmall
            )
            Text(
                text = "Ask \"What can you do?\" to run the HELIOS agent orchestration pipeline."
            )
            Text(
                text = "Device actions and LLM reasoning will be added in later milestones.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun ChatMessageCard(message: ChatMessage) {
    val isUser = message.role == MessageRole.USER
    val alignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
    val containerColor = if (isUser) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isUser) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    val roleLabel = if (isUser) "You" else "HELIOS"

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = alignment
    ) {
        Card(
            modifier = Modifier.widthIn(max = 310.dp),
            colors = CardDefaults.cardColors(
                containerColor = containerColor,
                contentColor = contentColor
            )
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = roleLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isUser) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
private fun StreamingAssistantBubble(streaming: StreamingResponseState) {
    val fallbackSuffix = if (streaming.isFallback) " • fallback" else ""
    val statusBadge = when (streaming.status) {
        StreamingStatus.STARTING -> "Thinking (${streaming.modelId}$fallbackSuffix)..."
        StreamingStatus.STREAMING -> "Generating (${streaming.modelId}$fallbackSuffix)..."
    }

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterStart,
    ) {
        Card(
            modifier = Modifier.widthIn(max = 310.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "HELIOS",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = statusBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (streaming.text.isNotEmpty()) {
                    Text(
                        text = streaming.text,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(
                        text = "Preparing response...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal data class ScrollViewportSnapshot(
    val canScrollForward: Boolean,
    val totalItemsCount: Int,
    val lastVisibleIndex: Int?,
    val lastVisibleBottomOffset: Int?,
    val viewportEndOffset: Int,
)

internal fun isViewportNearBottom(
    snapshot: ScrollViewportSnapshot,
    thresholdPx: Int = 120,
): Boolean {
    if (!snapshot.canScrollForward || snapshot.totalItemsCount <= 0) {
        return true
    }
    val lastIndex = snapshot.lastVisibleIndex ?: return true
    return when {
        lastIndex >= snapshot.totalItemsCount - 1 -> {
            val bottom = snapshot.lastVisibleBottomOffset ?: return true
            (bottom - snapshot.viewportEndOffset) <= thresholdPx
        }
        lastIndex == snapshot.totalItemsCount - 2 -> {
            val bottom = snapshot.lastVisibleBottomOffset ?: return false
            (bottom - snapshot.viewportEndOffset) <= thresholdPx
        }
        else -> false
    }
}

@Composable
private fun AgentStatusBanner(
    status: AgentUiStatus,
    onDismiss: () -> Unit,
    onCancelProcessing: () -> Unit = {},
) {
    when (status) {
        is AgentUiStatus.Processing -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Text(
                        text = status.stepLabel,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onCancelProcessing) {
                        Text("Cancel")
                    }
                }
            }
        }

        is AgentUiStatus.Unsupported -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "Unsupported request",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = status.message,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                }
            }
        }

        is AgentUiStatus.Failed -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "Execution failed",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = status.errorMessage,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                }
            }
        }
    }
}

@Composable
private fun FailedMessageBanner(
    message: ChatMessage,
    onRetry: () -> Unit,
    onRestore: () -> Unit,
    onDismiss: () -> Unit
) {
    val title = if (message.role == MessageRole.ASSISTANT) {
        "Failed to save HELIOS response"
    } else {
        "Failed to save your message"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium
            )
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Dismiss")
                }
                if (message.role == MessageRole.USER) {
                    TextButton(onClick = onRestore) {
                        Text("Restore")
                    }
                }
                TextButton(onClick = onRetry) {
                    Text("Retry")
                }
            }
        }
    }
}

@Composable
private fun MessageInputBar(
    draftMessage: String,
    isProcessing: Boolean,
    validationError: String?,
    onDraftMessageChange: (String) -> Unit,
    onSendMessage: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            value = draftMessage,
            onValueChange = onDraftMessageChange,
            modifier = Modifier.weight(1f),
            placeholder = {
                Text("Ask HELIOS...")
            },
            singleLine = true,
            isError = validationError != null,
            supportingText = validationError?.let { error ->
                { Text(text = error) }
            },
            keyboardOptions = KeyboardOptions(
                imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(
                onSend = {
                    if (!isProcessing) {
                        onSendMessage()
                    }
                }
            )
        )

        Button(
            onClick = onSendMessage,
            enabled = draftMessage.isNotBlank() && !isProcessing
        ) {
            Text("Send")
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HeliosEmptyPreview() {
    HeliosTheme {
        Surface {
            HeliosScreen(
                uiState = ChatUiState(),
                draftMessage = "",
                onDraftMessageChange = {},
                onSendMessage = {}
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HeliosConversationPreview() {
    HeliosTheme {
        Surface {
            HeliosScreen(
                uiState = ChatUiState(
                    messages = listOf(
                        ChatMessage(
                            id = "preview-1",
                            text = "What can you do?",
                            role = MessageRole.USER
                        ),
                        ChatMessage(
                            id = "preview-2",
                            text = "I can answer capability inquiries and persist our conversation locally.",
                            role = MessageRole.ASSISTANT
                        )
                    ),
                    agentStatus = AgentUiStatus.Processing("Verifying result (capability_info)...")
                ),
                draftMessage = "",
                onDraftMessageChange = {},
                onSendMessage = {}
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HeliosStatusPreview() {
    HeliosTheme {
        Surface {
            HeliosScreen(
                uiState = ChatUiState(
                    agentStatus = AgentUiStatus.Unsupported(
                        message = "No execution tools are available for \"Open YouTube\" yet.",
                        guidance = "Try asking \"What can you do?\"."
                    ),
                    failedMessages = listOf(
                        ChatMessage(
                            id = "failed-1",
                            text = "Assistant response that failed to save",
                            role = MessageRole.ASSISTANT
                        )
                    )
                ),
                draftMessage = "",
                onDraftMessageChange = {},
                onSendMessage = {}
            )
        }
    }
}
