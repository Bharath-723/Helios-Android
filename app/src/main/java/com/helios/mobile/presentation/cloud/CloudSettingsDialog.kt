package com.helios.mobile.presentation.cloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.cloud.CloudEndpointValidation
import com.helios.mobile.domain.cloud.CloudTokenStatus

/**
 * Compact header pill surfacing cloud proxy configuration and in-memory session token status.
 */
@Composable
fun CloudStatusChip(
    config: CloudEndpointConfig,
    tokenStatus: CloudTokenStatus,
    allowDebugLoopbackHttp: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when {
        !config.enabled || !config.allowCloudProcessing -> "Cloud: Off"
        config.validateForExecution(allowDebugLoopbackHttp) is CloudEndpointValidation.Invalid ->
            "Cloud: Setup needed"
        tokenStatus.isExpired -> "Cloud: Token expired"
        !tokenStatus.isConfigured -> "Cloud: No token"
        else -> "Cloud: Ready"
    }

    AssistChip(
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
            )
        },
        modifier = modifier,
    )
}

/**
 * Modal settings dialog for configuring an OpenAI-compatible backend proxy and an ephemeral
 * in-memory bearer session token.
 *
 * Security rules enforced here:
 * - Token fields use `remember` (never `rememberSaveable`), are visually masked, and are cleared
 *   on submission and dialog dismissal.
 * - Permanent provider API keys must never be embedded or stored in preferences.
 */
@Composable
fun CloudSettingsDialog(
    uiState: CloudSettingsUiState,
    onDismiss: () -> Unit,
    onSaveSettings: (
        baseUrlInput: String,
        modelIdInput: String,
        enabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        connectTimeoutMsInput: String,
        streamIdleTimeoutMsInput: String,
        rawSessionToken: String,
        tokenTtlMinutesInput: String,
    ) -> Boolean,
    onClearToken: () -> Unit,
    onResetSettings: () -> Unit,
    onClearMessages: () -> Unit,
) {
    val currentConfig = uiState.config

    var baseUrlInput by remember(currentConfig) { mutableStateOf(currentConfig.baseUrl) }
    var modelIdInput by remember(currentConfig) { mutableStateOf(currentConfig.modelId) }
    var enabled by remember(currentConfig) { mutableStateOf(currentConfig.enabled) }
    var allowCloudProcessing by remember(currentConfig) { mutableStateOf(currentConfig.allowCloudProcessing) }
    var allowUnclassifiedInCloud by remember(currentConfig) {
        mutableStateOf(currentConfig.allowUnclassifiedInCloud)
    }
    var connectTimeoutInput by remember(currentConfig) {
        mutableStateOf(currentConfig.connectTimeoutMs.toString())
    }
    var idleTimeoutInput by remember(currentConfig) {
        mutableStateOf(currentConfig.streamIdleTimeoutMs.toString())
    }

    // Volatile RAM-only token state: intentionally plain remember {} (NOT rememberSaveable / rememberTextFieldState).
    val bearerTokenState = remember { TextFieldState() }
    var tokenTtlMinutesInput by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose {
            bearerTokenState.clearText()
            tokenTtlMinutesInput = ""
        }
    }

    val handleClose = {
        bearerTokenState.clearText()
        tokenTtlMinutesInput = ""
        onClearMessages()
        onDismiss()
    }

    Dialog(
        onDismissRequest = handleClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Cloud Backend Proxy",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = handleClose) {
                        Text("Close")
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (uiState.isReadyForInference) "Configured & Ready" else "Cloud Unavailable",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = uiState.tokenStatus.statusSummary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = if (uiState.allowDebugLoopbackHttp) {
                                "Security: HTTPS required for remote hosts; debug builds permit http://127.0.0.1 or http://localhost (e.g., USB adb reverse)."
                            } else {
                                "Security: Release build enforces HTTPS-only endpoints."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = {
                        baseUrlInput = it
                        onClearMessages()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(
                            if (uiState.allowDebugLoopbackHttp) {
                                "Proxy Base URL (https://... or http://127.0.0.1:port)"
                            } else {
                                "Proxy Base URL (https://...)"
                            }
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
                )

                OutlinedTextField(
                    value = modelIdInput,
                    onValueChange = {
                        modelIdInput = it
                        onClearMessages()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Cloud Model ID") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = connectTimeoutInput,
                        onValueChange = {
                            connectTimeoutInput = it
                            onClearMessages()
                        },
                        modifier = Modifier.weight(1f),
                        label = { Text("Connect (ms)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    OutlinedTextField(
                        value = idleTimeoutInput,
                        onValueChange = {
                            idleTimeoutInput = it
                            onClearMessages()
                        },
                        modifier = Modifier.weight(1f),
                        label = { Text("Stream idle (ms)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }

                HorizontalDivider()

                PolicySwitchRow(
                    title = "Enable Cloud Endpoint",
                    subtitle = "Master switch for enabling remote OpenAI-compatible proxy settings.",
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        onClearMessages()
                    },
                )

                PolicySwitchRow(
                    title = "Allow Cloud Processing (CAHRA)",
                    subtitle = "Permits CAHRA to choose cloud when network & privacy policies permit. Disabled by default.",
                    checked = allowCloudProcessing,
                    onCheckedChange = {
                        allowCloudProcessing = it
                        onClearMessages()
                    },
                )

                PolicySwitchRow(
                    title = "Allow UNCLASSIFIED prompts in cloud",
                    subtitle = "Off by default (M5 conservative rule). Enable only if you opt in to routing non-sensitive general prompts that lack sensitivity markers. SENSITIVE prompts stay blocked without per-request consent.",
                    checked = allowUnclassifiedInCloud,
                    onCheckedChange = {
                        allowUnclassifiedInCloud = it
                        onClearMessages()
                    },
                )

                HorizontalDivider()

                Text(
                    text = "Short-Lived Session Authentication (RAM Only)",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = "Never embed permanent API keys in Android apps. Tokens entered below stay only in volatile process memory and are cleared when saved, dismissed, or restarted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedSecureTextField(
                    state = bearerTokenState,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Short-lived Bearer Token (optional unless updating)") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                    ),
                )

                OutlinedTextField(
                    value = tokenTtlMinutesInput,
                    onValueChange = {
                        tokenTtlMinutesInput = it
                        onClearMessages()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Optional Session Token TTL (minutes)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )

                uiState.validationError?.let { error ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(
                            text = error,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                uiState.statusMessage?.let { status ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        Text(
                            text = status,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val tokenText = bearerTokenState.text.toString()
                            val saved = onSaveSettings(
                                baseUrlInput,
                                modelIdInput,
                                enabled,
                                allowCloudProcessing,
                                allowUnclassifiedInCloud,
                                connectTimeoutInput,
                                idleTimeoutInput,
                                tokenText,
                                tokenTtlMinutesInput,
                            )
                            if (saved) {
                                bearerTokenState.clearText()
                                tokenTtlMinutesInput = ""
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Save Settings")
                    }

                    OutlinedButton(
                        onClick = {
                            bearerTokenState.clearText()
                            tokenTtlMinutesInput = ""
                            onClearToken()
                        },
                        enabled = uiState.tokenStatus.hasActiveToken || bearerTokenState.text.isNotEmpty(),
                    ) {
                        Text("Clear Token")
                    }
                }

                TextButton(
                    onClick = {
                        bearerTokenState.clearText()
                        tokenTtlMinutesInput = ""
                        onResetSettings()
                    },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Reset Cloud Settings")
                }
            }
        }
    }
}

@Composable
private fun PolicySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
