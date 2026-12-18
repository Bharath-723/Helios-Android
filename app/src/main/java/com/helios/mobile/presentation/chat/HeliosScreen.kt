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
import androidx.compose.material3.OutlinedButton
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
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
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
import java.text.DateFormat
import java.util.Date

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
    onDismissRecoveryTask: (String) -> Unit = {},
    onRetryPendingResponse: (String) -> Unit = {},
    onDismissLegacyMissingReply: (String) -> Unit = {},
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
    onApprovePendingConfirmation: (String) -> Unit = {},
    onDenyPendingConfirmation: (String) -> Unit = {},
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

            uiState.pendingConfirmation?.let { pending ->
                Spacer(modifier = Modifier.height(8.dp))
                PendingConfirmationCard(
                    confirmation = pending,
                    isProcessing = uiState.isProcessing,
                    onApprove = { onApprovePendingConfirmation(pending.confirmationId) },
                    onDeny = { onDenyPendingConfirmation(pending.confirmationId) },
                )
            }

            if (uiState.pendingAssistantResponses.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.pendingAssistantResponses.forEach { pendingResponse ->
                        PendingResponseBanner(
                            pending = pendingResponse,
                            onRetrySave = { onRetryPendingResponse(pendingResponse.requestId) },
                        )
                    }
                }
            }

            if (uiState.legacyMissingReplies.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.legacyMissingReplies.forEach { legacy ->
                        LegacyMissingReplyBanner(
                            legacy = legacy,
                            onDismiss = { onDismissLegacyMissingReply(legacy.requestId) },
                        )
                    }
                }
            }

            if (uiState.recoveryTasks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.recoveryTasks.forEach { recoveryTask ->
                        RecoveryTaskBanner(
                            task = recoveryTask,
                            onDismiss = { onDismissRecoveryTask(recoveryTask.requestId) },
                        )
                    }
                }
            }

            if (uiState.acknowledgedAttentionTasks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                AcknowledgedAttentionDrawer(tasks = uiState.acknowledgedAttentionTasks)
            }

            uiState.agentStatus?.let { status ->
                Spacer(modifier = Modifier.height(8.dp))
                AgentStatusBanner(
                    status = status,
                    failureContext = uiState.lastFailureContext,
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
                            executionContext = uiState.failedMessageDetails[failedMessage.id],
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
    failureContext: FailureContext? = null,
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
            val context = failureContext
            val headerTitle = when {
                context?.code == AgentErrorCode.UNCERTAIN_OUTCOME -> "Uncertain side-effect outcome"
                (context?.completedStepsCount ?: 0) > 0 -> "Partial execution failure"
                context?.code == AgentErrorCode.TIMEOUT -> "Request timed out"
                context?.code == AgentErrorCode.VERIFICATION_FAILED -> "Verification failed"
                context?.code == AgentErrorCode.CONFIRMATION_REQUIRED -> "Confirmation required"
                context?.code == AgentErrorCode.DURABLE_STATE_FAILURE -> "Execution state not saved"
                context?.originatingRoute == ExecutionRoute.LOCAL_MODEL -> "Local model failed"
                context?.originatingRoute == ExecutionRoute.CLOUD_MODEL -> "Cloud model failed"
                context?.originatingRoute == ExecutionRoute.TOOL_EXECUTION -> "Tool execution failed"
                else -> "Terminal execution failure"
            }
            val metadataParts = buildList {
                context?.originatingRoute?.let { add("Route: ${it.name}") }
                if (context?.fallbackAttempted == true) add("Fallback attempted")
                if ((context?.completedStepsCount ?: 0) > 0) {
                    add("${context?.completedStepsCount} prior step(s) completed")
                }
                context?.failedStepId?.let { add("Failed: $it") }
                context?.code?.let { add(it.name) }
            }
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
                            text = headerTitle,
                            style = MaterialTheme.typography.labelMedium
                        )
                        if (metadataParts.isNotEmpty()) {
                            Text(
                                text = metadataParts.joinToString(" • "),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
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
private fun RecoveryTaskBanner(
    task: RecoveryTaskUi,
    onDismiss: () -> Unit,
) {
    val isUncertain = task.status == ExecutionTaskStatus.UNCERTAIN_OUTCOME
    val isPartial = task.status == ExecutionTaskStatus.PARTIAL_FAILURE
    val containerColor = when {
        isUncertain -> MaterialTheme.colorScheme.errorContainer
        isPartial -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = when {
        isUncertain -> MaterialTheme.colorScheme.onErrorContainer
        isPartial -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val kindLabel = when (task.status) {
        ExecutionTaskStatus.UNCERTAIN_OUTCOME -> "UNCERTAIN SIDE EFFECT"
        ExecutionTaskStatus.PARTIAL_FAILURE -> "PARTIAL FAILURE"
        ExecutionTaskStatus.INTERRUPTED -> "INTERRUPTED (READ-ONLY)"
        else -> task.status.name
    }
    val formattedTime = remember(task.updatedAt) {
        formatLedgerTimestamp(task.updatedAt)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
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
                    text = "$kindLabel • $formattedTime",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    text = task.message,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (isUncertain) {
                    Text(
                        text = "Dismissing hides this banner only; outcome stays UNCERTAIN_OUTCOME in ledger.",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            TextButton(onClick = onDismiss) {
                Text("Dismiss")
            }
        }
    }
}

@Composable
private fun AcknowledgedAttentionDrawer(
    tasks: List<RecoveryTaskUi>,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${tasks.size} dismissed uncertain side-effect notice(s) preserved in ledger",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Hide" else "Inspect")
                }
            }
            if (expanded) {
                tasks.forEach { item ->
                    val timeLabel = formatLedgerTimestamp(item.updatedAt)
                    Text(
                        text = "• ${item.title} ($timeLabel) — ${item.message}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

private fun formatLedgerTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "Unknown time"
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(epochMs))
}

@Composable
private fun PendingResponseBanner(
    pending: PendingAssistantResponseUi,
    onRetrySave: () -> Unit,
) {
    val isConflict = pending.isContentConflict
    val isSaveFailure = pending.attemptCount > 0 && !isConflict
    val containerColor = if (isConflict || isSaveFailure) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isConflict || isSaveFailure) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    val headerLabel = when {
        isConflict -> "MESSAGE ID CONFLICT • BOTH COPIES KEPT"
        isSaveFailure -> "RESPONSE SAVE FAILED • OUTBOX DURABLE"
        else -> "EXECUTION COMPLETED • REPLY PENDING SAVE"
    }
    val timeLabel = remember(pending.updatedAt) {
        formatLedgerTimestamp(pending.updatedAt)
    }
    val subtitle = buildString {
        pending.route?.let { append("Route: ${it.name}") }
        if (pending.toolIds.isNotEmpty()) {
            if (isNotEmpty()) append(" • ")
            append("Tools: ${pending.toolIds.joinToString(", ")}")
        }
        if (isNotEmpty()) append(" • ")
        append(timeLabel)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = headerLabel,
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
            )
            if (isConflict) {
                Text(
                    text = pending.errorSummary
                        ?: "Existing message '${pending.messageId}' differs from pending reply. Neither record was overwritten.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                pending.errorSummary?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = pending.responsePreview,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onRetrySave) {
                        Text("Retry Save")
                    }
                }
            }
        }
    }
}

@Composable
private fun LegacyMissingReplyBanner(
    legacy: LegacyMissingReplyUi,
    onDismiss: () -> Unit,
) {
    val timeLabel = remember(legacy.updatedAt) {
        formatLedgerTimestamp(legacy.updatedAt)
    }
    val toolsLabel = legacy.toolIds.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "completed task"
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "LEGACY COMPLETION • ORIGINAL REPLY UNAVAILABLE • $timeLabel",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = "Completed before response-outbox durability ($toolsLabel). The original reply is unavailable and will not be re-run automatically.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = onDismiss) {
                Text("Dismiss")
            }
        }
    }
}

@Composable
private fun PendingConfirmationCard(
    confirmation: PendingConfirmationUi,
    isProcessing: Boolean,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Confirm action",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = confirmation.actionSummary,
                style = MaterialTheme.typography.bodyMedium,
            )
            confirmation.warningNote?.let { note ->
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = "Tool: ${confirmation.toolId}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(
                    onClick = onDeny,
                    enabled = !isProcessing,
                ) {
                    Text("Deny")
                }
                Button(
                    onClick = onApprove,
                    enabled = !isProcessing,
                ) {
                    Text(confirmation.approveButtonLabel)
                }
            }
        }
    }
}

@Composable
private fun FailedMessageBanner(
    message: ChatMessage,
    executionContext: FailedMessageExecutionContext? = null,
    onRetry: () -> Unit,
    onRestore: () -> Unit,
    onDismiss: () -> Unit
) {
    val title = when {
        message.role == MessageRole.ASSISTANT && executionContext?.executionCompleted == true ->
            "Execution completed (ledger: ${executionContext.ledgerStatus.name}) • Reply not saved"
        message.role == MessageRole.ASSISTANT ->
            "Failed to save HELIOS response"
        else ->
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
            if (executionContext?.executionCompleted == true) {
                val contextLine = buildString {
                    append("Saved in execution ledger")
                    executionContext.route?.let { append(" • Route: ${it.name}") }
                    if (executionContext.toolIds.isNotEmpty()) {
                        append(" • Tools: ${executionContext.toolIds.joinToString(", ")}")
                    }
                    if (executionContext.recordedAtMs > 0L) {
                        append(" • ${formatLedgerTimestamp(executionContext.recordedAtMs)}")
                    }
                    append(". Retrying saves the reply without re-running tools.")
                }
                Text(
                    text = contextLine,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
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
                    Text(if (executionContext?.executionCompleted == true) "Retry Save" else "Retry")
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
